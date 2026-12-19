package com.spiderswing.game.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.spiderswing.game.BuildConfig
import com.spiderswing.game.config.AppConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** UI states emitted by [UpdateManager]. Rendered by MainActivity. */
sealed interface UpdateState {
    data object Checking : UpdateState
    data class UpToDate(val version: String) : UpdateState
    data class UpdateAvailable(val current: String, val remote: String) : UpdateState
    data class Downloading(
        val currentFile: String,
        val filesDone: Int,
        val filesTotal: Int,
        val percent: Int
    ) : UpdateState
    data object Verifying : UpdateState
    data object Switching : UpdateState
    data class Done(val version: String) : UpdateState
    data class Error(
        val message: String,
        val hasLocalGame: Boolean
    ) : UpdateState
    data class AppUpdateRequired(
        val requiredMin: Int,
        val currentAppVersionCode: Int,
        val hasLocalGame: Boolean
    ) : UpdateState
}

/**
 * Checks GitHub for a new game version and atomically installs it.
 *
 * Flow:
 *  1. Fetch version.json (with retries/timeouts).
 *  2. Compare with the local version. Equal or older -> play local.
 *  3. Newer -> build the new version in staging/ (copy unchanged files,
 *     download changed ones, verify SHA-256 of every file).
 *  4. Verify the complete staging directory, then atomically swap it
 *     into current/. On any failure the previous version stays active.
 *
 * The updater never touches user saves: it only reads/writes filesDir/game.
 */
class UpdateManager(
    private val context: Context,
    private val storage: GameStorage,
    private val onState: (UpdateState) -> Unit
) {
    suspend fun run() {
        withContext(Dispatchers.IO) {
            onState(UpdateState.Checking)

            if (!isOnline()) {
                if (storage.hasGame()) {
                    onState(UpdateState.UpToDate(storage.getCurrentVersion() ?: AppConfig.BUNDLED_VERSION))
                } else {
                    onState(UpdateState.Error("Нет соединения с интернетом", hasLocalGame = false))
                }
                return@withContext
            }

            val remote: VersionInfo = try {
                fetchVersionInfo()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to fetch version.json", e)
                if (storage.hasGame()) {
                    onState(
                        UpdateState.Error(
                            "Не удалось проверить обновления. Проверьте соединение.",
                            hasLocalGame = true
                        )
                    )
                } else {
                    onState(
                        UpdateState.Error(
                            "Не удалось загрузить игру. Проверьте соединение.",
                            hasLocalGame = false
                        )
                    )
                }
                return@withContext
            }

            // Validate every path in the manifest before touching the disk.
            for (file in remote.files) {
                if (!FileHashes.isSafeRelativePath(file.path)) {
                    onState(UpdateState.Error("Некорректный путь файла в version.json: ${file.path}", storage.hasGame()))
                    return@withContext
                }
            }

            if (BuildConfig.VERSION_CODE < remote.minAppVersion) {
                onState(
                    UpdateState.AppUpdateRequired(
                        requiredMin = remote.minAppVersion,
                        currentAppVersionCode = BuildConfig.VERSION_CODE,
                        hasLocalGame = storage.hasGame()
                    )
                )
                return@withContext
            }

            val localVersion = storage.getCurrentVersion() ?: "0.0.0"
            if (compareVersions(remote.version, localVersion) <= 0) {
                onState(UpdateState.UpToDate(localVersion))
                return@withContext
            }

            onState(UpdateState.UpdateAvailable(localVersion, remote.version))

            // Build the new version in staging/.
            storage.clearStaging()
            val total = remote.files.size
            var done = 0
            try {
                for (file in remote.files) {
                    onState(
                        UpdateState.Downloading(
                            currentFile = file.path,
                            filesDone = done,
                            filesTotal = total,
                            percent = if (total > 0) (done * 100 / total) else 0
                        )
                    )
                    installFile(file)
                    done++
                }
            } catch (e: Exception) {
                Log.w(TAG, "Update failed during download", e)
                storage.clearStaging()
                onState(
                    UpdateState.Error(
                        "Ошибка загрузки обновления: ${e.message ?: "неизвестная ошибка"}",
                        hasLocalGame = storage.hasGame()
                    )
                )
                return@withContext
            }

            // Verify the complete staging directory before switching.
            onState(UpdateState.Verifying)
            try {
                for (file in remote.files) {
                    val staged = FileHashes.resolveWithin(storage.stagingDir, file.path)
                        ?: throw IllegalStateException("unsafe path: ${file.path}")
                    if (!staged.isFile) throw IllegalStateException("missing file: ${file.path}")
                    val actual = FileHashes.sha256(staged)
                    if (!actual.equals(file.sha256, ignoreCase = true)) {
                        throw IllegalStateException("hash mismatch: ${file.path}")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Update failed verification", e)
                storage.clearStaging()
                onState(
                    UpdateState.Error(
                        "Проверка файлов не пройдена: ${e.message ?: ""}",
                        hasLocalGame = storage.hasGame()
                    )
                )
                return@withContext
            }

            // Atomic switch to the new version.
            onState(UpdateState.Switching)
            val switched = storage.swapStagingToCurrent()
            if (!switched) {
                onState(UpdateState.Error("Не удалось установить обновление", storage.hasGame()))
                return@withContext
            }
            storage.setCurrentVersion(remote.version)
            onState(UpdateState.Done(remote.version))
        }
    }

    /** Copies the unchanged file from current/ or downloads it into staging/. */
    private fun installFile(file: GameFile) {
        val dest = FileHashes.resolveWithin(storage.stagingDir, file.path)
            ?: throw IllegalStateException("unsafe path: ${file.path}")
        val current = FileHashes.resolveWithin(storage.currentDir, file.path)
        if (current != null && current.isFile) {
            try {
                if (FileHashes.sha256(current).equals(file.sha256, ignoreCase = true)) {
                    dest.parentFile?.mkdirs()
                    current.copyTo(dest, overwrite = true)
                    return
                }
            } catch (_: Exception) {
                // Fall through to download.
            }
        }
        downloadWithRetries(file, dest)
    }

    private fun downloadWithRetries(file: GameFile, dest: File) {
        var lastError: Exception? = null
        for (attempt in 1..AppConfig.MAX_RETRIES) {
            try {
                downloadOnce(file, dest)
                return
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Download attempt $attempt failed for ${file.path}: ${e.message}")
                dest.delete()
                if (attempt < AppConfig.MAX_RETRIES) {
                    Thread.sleep(AppConfig.RETRY_BASE_DELAY_MS * attempt)
                }
            }
        }
        throw IllegalStateException(
            "Не удалось скачать ${file.path} после ${AppConfig.MAX_RETRIES} попыток",
            lastError
        )
    }

    private fun downloadOnce(file: GameFile, dest: File) {
        val url = URL(AppConfig.RAW_BASE_URL + file.path.replace(" ", "%20"))
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = AppConfig.CONNECT_TIMEOUT_MS
            connection.readTimeout = AppConfig.READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "SpiderSwing-Android/${BuildConfig.VERSION_NAME}")
            connection.setRequestProperty("Accept", "*/*")
            connection.connect()
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("HTTP $code for ${file.path}")
            }
            dest.parentFile?.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            connection.inputStream.use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                }
            }
            val actual = FileHashes.sha256Hex(digest)
            if (!actual.equals(file.sha256, ignoreCase = true)) {
                dest.delete()
                throw IllegalStateException("SHA-256 mismatch for ${file.path}")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchVersionInfo(): VersionInfo {
        var lastError: Exception? = null
        for (attempt in 1..AppConfig.MAX_RETRIES) {
            try {
                val json = httpGet(AppConfig.VERSION_JSON_URL)
                return VersionParser.parse(json)
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "version.json attempt $attempt failed: ${e.message}")
                if (attempt < AppConfig.MAX_RETRIES) {
                    Thread.sleep(AppConfig.RETRY_BASE_DELAY_MS * attempt)
                }
            }
        }
        throw IllegalStateException("Не удалось получить version.json", lastError)
    }

    private fun httpGet(urlString: String): String {
        val connection = URL(urlString).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = AppConfig.CONNECT_TIMEOUT_MS
            connection.readTimeout = AppConfig.READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "SpiderSwing-Android/${BuildConfig.VERSION_NAME}")
            connection.setRequestProperty("Accept", "application/json")
            connection.connect()
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("HTTP $code")
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    companion object {
        private const val TAG = "UpdateManager"
    }
}
