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
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var storage: GameStorage
    private lateinit var updateManager: UpdateManager
    private var gameLoaded = false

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
        lifecycleScope.launch { updateManager.run() }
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
        binding.btnRetry.setOnClickListener {
            binding.updateError.visibility = View.GONE
            binding.btnRetry.visibility = View.GONE
            lifecycleScope.launch { updateManager.run() }
        }
        binding.btnPlayOffline.setOnClickListener { loadGame() }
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
            }
            is UpdateState.UpToDate -> loadGame()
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
            is UpdateState.Done -> loadGame()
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
    }
}
