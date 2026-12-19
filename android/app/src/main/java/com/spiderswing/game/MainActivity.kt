package com.spiderswing.game

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import com.spiderswing.game.config.AppConfig
import com.spiderswing.game.databinding.ActivityMainBinding
import com.spiderswing.game.update.FileHashes
import com.spiderswing.game.update.GameStorage
import com.spiderswing.game.update.UpdateManager
import com.spiderswing.game.update.UpdateState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var storage: GameStorage
    private lateinit var updateManager: UpdateManager
    private var gameLoaded = false
    private var updateJob: Job? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        storage = GameStorage(this)
        storage.prepare()

        setupWebView()
        setupUpdateUi()
        setupBackHandling()

        updateManager = UpdateManager(this, storage) { state ->
            runOnUiThread { renderState(state) }
        }
        // Updates are manual only: the game starts instantly from the local
        // copy, and the check runs when the player presses "Обновить игру"
        // in the main menu. The sole exception is a device with no local
        // game at all (bundled seed failed) — then one auto update is the
        // only way to get the game.
        if (storage.hasGame()) {
            loadGame()
        } else {
            runUpdateCheck()
        }
    }

    /** Starts an update check unless one is already running. */
    private fun runUpdateCheck() {
        if (updateJob?.isActive == true) return
        updateJob = lifecycleScope.launch { updateManager.run() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webView: WebView = binding.webview
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        webView.settings.allowFileAccessFromFileURLs = false
        webView.settings.allowUniversalAccessFromFileURLs = false
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        webView.settings.builtInZoomControls = false
        webView.settings.displayZoomControls = false
        webView.settings.setSupportZoom(false)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", object : WebViewAssetLoader.PathHandler {
                override fun handle(path: String): WebResourceResponse? {
                    // path is the request path or its suffix after "/assets/".
                    val relative = path.removePrefix("/assets/").removePrefix("/")
                    val file = FileHashes.resolveWithin(storage.currentDir, relative)
                        ?: return null
                    if (!file.isFile) return null
                    val mime = mimeTypeFor(file.name)
                    return try {
                        WebResourceResponse(mime, "UTF-8", file.inputStream())
                    } catch (_: Exception) {
                        null
                    }
                }
            })
            .build()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: android.webkit.WebResourceRequest
            ): WebResourceResponse? {
                val url = request.url
                if (url.scheme == "https" && url.host == "appassets.androidplatform.net") {
                    return assetLoader.shouldInterceptRequest(url)
                }
                return null
            }

            // The game's main-menu button "Обновить игру" navigates to this
            // special URL; the navigation is swallowed here and turned into
            // an update check (no JS bridge into the WebView).
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: android.webkit.WebResourceRequest?
            ): Boolean {
                val url = request?.url
                if (url != null &&
                    url.scheme == "https" &&
                    url.host == "appassets.androidplatform.net" &&
                    url.path == UPDATE_REQUEST_PATH
                ) {
                    runUpdateCheck()
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                Log.d(TAG, "Page started: $url")
            }

            override fun onReceivedError(
                view: WebView,
                request: android.webkit.WebResourceRequest,
                error: android.webkit.WebResourceError
            ) {
                Log.w(TAG, "WebView error ${error.errorCode}: ${error.description} at ${request.url}")
            }
        }
        webView.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage): Boolean {
                Log.d(TAG, "Console: ${consoleMessage.message()}")
                return true
            }
        }
        webView.visibility = View.GONE
    }

    private fun setupUpdateUi() {
        binding.btnRetry.setOnClickListener { runUpdateCheck() }
        binding.btnPlayOffline.setOnClickListener {
            if (gameLoaded) hideOverlay() else loadGame()
        }
        binding.appVersion.text = getString(
            R.string.app_version_footer,
            storage.getCurrentVersion() ?: AppConfig.BUNDLED_VERSION,
            BuildConfig.VERSION_NAME
        )
    }

    private fun setupBackHandling() {
        // Object expression instead of the addCallback { } extension so the
        // code only needs androidx.activity (Java), not activity-ktx.
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val webView = binding.webview
                    if (webView.visibility == View.VISIBLE && webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        finish()
                    }
                }
            }
        )
    }

    private fun renderState(state: UpdateState) {
        when (state) {
            is UpdateState.Checking -> {
                showOverlay()
                binding.updateStatus.text = getString(R.string.update_checking)
                binding.updateVersions.text = ""
                binding.updateProgress.progress = 0
                binding.updatePercent.text = ""
                binding.updateFiles.text = ""
                binding.updateError.visibility = View.GONE
                binding.btnRetry.visibility = View.GONE
                binding.btnPlayOffline.visibility = View.GONE
            }
            is UpdateState.UpToDate -> {
                if (gameLoaded) {
                    hideOverlay()
                    toast(getString(R.string.update_up_to_date, state.version))
                } else {
                    loadGame()
                }
            }
            is UpdateState.UpdateAvailable -> {
                showOverlay()
                binding.updateStatus.text = getString(R.string.update_available)
                binding.updateVersions.text = getString(
                    R.string.update_versions,
                    state.current,
                    state.remote
                )
            }
            is UpdateState.Downloading -> {
                showOverlay()
                binding.updateStatus.text = getString(R.string.update_downloading)
                binding.updateProgress.progress = state.percent
                binding.updatePercent.text = getString(R.string.update_percent, state.percent)
                binding.updateFiles.text = getString(
                    R.string.update_files,
                    state.filesDone + 1,
                    state.filesTotal,
                    state.currentFile
                )
            }
            is UpdateState.Verifying -> {
                showOverlay()
                binding.updateStatus.text = getString(R.string.update_verifying)
            }
            is UpdateState.Switching -> {
                showOverlay()
                binding.updateStatus.text = getString(R.string.update_switching)
            }
            is UpdateState.Done -> {
                if (gameLoaded) {
                    hideOverlay()
                    toast(getString(R.string.update_applied, state.version))
                    binding.webview.reload()
                } else {
                    loadGame()
                }
            }
            is UpdateState.Error -> {
                showOverlay()
                binding.updateStatus.text = getString(R.string.update_error_title)
                binding.updateError.text = state.message
                binding.updateError.visibility = View.VISIBLE
                binding.btnRetry.visibility = View.VISIBLE
                binding.btnPlayOffline.visibility =
                    if (state.hasLocalGame) View.VISIBLE else View.GONE
            }
            is UpdateState.AppUpdateRequired -> {
                showOverlay()
                binding.updateStatus.text = getString(R.string.update_error_title)
                binding.updateError.text = getString(
                    R.string.update_app_required,
                    state.requiredMin,
                    state.currentAppVersionCode
                )
                binding.updateError.visibility = View.VISIBLE
                binding.btnRetry.visibility = View.GONE
                binding.btnPlayOffline.visibility =
                    if (state.hasLocalGame) View.VISIBLE else View.GONE
            }
        }
    }

    private fun showOverlay() {
        binding.updateOverlay.visibility = View.VISIBLE
        binding.webview.visibility = View.GONE
    }

    /** Hides the update overlay and brings the running game back, if any. */
    private fun hideOverlay() {
        binding.updateOverlay.visibility = View.GONE
        binding.updateError.visibility = View.GONE
        binding.btnRetry.visibility = View.GONE
        binding.btnPlayOffline.visibility = View.GONE
        if (gameLoaded) binding.webview.visibility = View.VISIBLE
    }

    private fun toast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun loadGame() {
        if (gameLoaded) return
        if (!storage.hasGame()) {
            binding.updateStatus.text = getString(R.string.update_error_title)
            binding.updateError.text = getString(R.string.update_no_game)
            binding.updateError.visibility = View.VISIBLE
            binding.btnRetry.visibility = View.VISIBLE
            return
        }
        gameLoaded = true
        binding.updateOverlay.visibility = View.GONE
        binding.webview.visibility = View.VISIBLE
        binding.webview.loadUrl(AppConfig.GAME_URL)
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onPause() {
        super.onPause()
        binding.webview.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.webview.onResume()
    }

    override fun onDestroy() {
        binding.webview.destroy()
        super.onDestroy()
    }

    private fun mimeTypeFor(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js", "mjs" -> "text/javascript"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    companion object {
        private const val TAG = "MainActivity"

        /** Path the game navigates to when the player requests an update. */
        private const val UPDATE_REQUEST_PATH = "/assets/__update"
    }
}
