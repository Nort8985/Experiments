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
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import javax.net.ssl.SSLException

/** UI states emitted by [UpdateManager]. Rendered by MainActivity. */
sealed interface UpdateState {
    data object Checking : UpdateState
    data class UpToDate(val version: String) : UpdateState
    data class Downloading(val percent: Int) : UpdateState
    data class Done(val version: String) : UpdateState
    data class Error(val message: String, val hasLocalGame: Boolean) : UpdateState
}

/**
 * Checks GitHub for a new game file and atomically installs it.
 *
 * Flow (button-triggered, no version.json):
 *  1. Download index.html directly from raw.githubusercontent.com with a
 *     `Cache-Control: no-cache` request header, long timeouts and up to
 *     [AppConfig.MAX_RETRIES] attempts separated by a short delay.
 *  2. Sanity-check that the response really is the game page.
 *  3. Re-read the staged file and verify its SHA-256 matches the bytes that
 *     were downloaded — only after this check may the working copy change.
 *  4. If that SHA-256 equals the local file's, there is nothing to do.
 *  5. Otherwise atomically swap staging/ into current/ (the old version
 *     stays in backup/). On any failure the previous version stays active.
 *
 * On failure the error message carries the real cause (HTTP code, timeout,
 * DNS, TLS...), not just the attempt count.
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

            val localVersion = storage.getCurrentVersion() ?: AppConfig.BUNDLED_VERSION

            if (!isOnline()) {
                if (storage.hasGame()) {
                    onState(UpdateState.UpToDate(localVersion))
                } else {
                    onState(UpdateState.Error("Нет соединения с интернетом", hasLocalGame = false))
                }
                return@withContext
            }

            // 1) Download the game file with retries.
            storage.clearStaging()
            val staged = File(storage.stagingDir, "index.html")
            var downloadedSha: String? = null
            var lastError: Exception? = null
            for (attempt in 1..AppConfig.MAX_RETRIES) {
                try {
                    downloadedSha = downloadOnce(staged)
                    break
                } catch (e: Exception) {
                    lastError = e
                    Log.w(TAG, "Download attempt $attempt failed: ${e.message}")
                    staged.delete()
                    if (attempt < AppConfig.MAX_RETRIES) {
                        Thread.sleep(AppConfig.RETRY_BASE_DELAY_MS * attempt)
                    }
                }
            }
            val sha = downloadedSha
            if (sha == null) {
                storage.clearStaging()
                val message = describeError(lastError) +
                    " (попыток: ${AppConfig.MAX_RETRIES})"
                onState(UpdateState.Error(message, hasLocalGame = storage.hasGame()))
                return@withContext
            }

            // 2) The response must actually be the game page.
            val html = try {
                staged.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                storage.clearStaging()
                onState(
                    UpdateState.Error(
                        "Не удалось прочитать загруженный файл: ${e.message ?: "ошибка чтения"}",
                        hasLocalGame = storage.hasGame()
                    )
                )
                return@withContext
            }
            if (!looksLikeGame(html)) {
                storage.clearStaging()
                onState(
                    UpdateState.Error(
                        "Сервер вернул не игровую страницу — обновление отменено",
                        hasLocalGame = storage.hasGame()
                    )
                )
                return@withContext
            }

            // 3) SHA-256 of the staged file must match the downloaded bytes.
            val stagedSha = FileHashes.sha256(staged)
            if (!stagedSha.equals(sha, ignoreCase = true)) {
                storage.clearStaging()
                onState(
                    UpdateState.Error(
                        "Файл повреждён при записи (SHA-256 не совпал) — обновление отменено",
                        hasLocalGame = storage.hasGame()
                    )
                )
                return@withContext
            }

            // 4) Nothing new?
            val localFile = File(storage.currentDir, "index.html")
            if (localFile.isFile &&
                FileHashes.sha256(localFile).equals(stagedSha, ignoreCase = true)
            ) {
                storage.clearStaging()
                onState(UpdateState.UpToDate(localVersion))
                return@withContext
            }

            // 5) Atomic switch — only now the working HTML is replaced.
            val remoteVersion = parseVersion(html) ?: stagedSha.take(8)
            if (!storage.swapStagingToCurrent()) {
                storage.clearStaging()
                onState(
                    UpdateState.Error(
                        "Не удалось установить обновление",
                        hasLocalGame = storage.hasGame()
                    )
                )
                return@withContext
            }
            storage.setCurrentVersion(remoteVersion)
            onState(UpdateState.Done(remoteVersion))
        }
    }

    /** One download attempt: streams index.html into [dest] with progress. Returns its SHA-256. */
    private fun downloadOnce(dest: File): String {
        val connection = URL(AppConfig.GAME_INDEX_URL).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = AppConfig.CONNECT_TIMEOUT_MS
            connection.readTimeout = AppConfig.READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            // Ask every cache in between not to serve a stale copy.
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("Pragma", "no-cache")
            connection.setRequestProperty("User-Agent", "SpiderSwing-Android/${BuildConfig.VERSION_NAME}")
            connection.setRequestProperty("Accept", "text/html,*/*")
            connection.connect()

            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw HttpStatusException(code, connection.responseMessage)
            }

            val total = connection.contentLengthLong
            dest.parentFile?.mkdirs()
            onState(UpdateState.Downloading(0))
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            var lastPercent = -1
            connection.inputStream.use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        received += read
                        if (total > 0) {
                            val percent = (received * 100 / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onState(UpdateState.Downloading(percent))
                            }
                        }
                    }
                }
            }
            return FileHashes.sha256Hex(digest)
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

        /** Version badge inside the game page: `class="game-version">v1.2.3<`. */
        private val VERSION_BADGE = Regex("game-version[^>]*>v([0-9][^<]*)<")

        private fun parseVersion(html: String): String? =
            VERSION_BADGE.find(html)?.groupValues?.get(1)

        /** Rejects non-game responses (captive portals, error pages). */
        private fun looksLikeGame(html: String): Boolean =
            html.contains("<html", ignoreCase = true) && VERSION_BADGE.containsMatchIn(html)

        /** Turns an exception into a human-readable reason with the real cause. */
        private fun describeError(e: Throwable?): String = when (e) {
            null -> "Неизвестная ошибка"
            is HttpStatusException -> e.message ?: "Ошибка HTTP"
            is UnknownHostException ->
                "Не удалось подключиться к raw.githubusercontent.com — проверьте доступ в интернет"
            is SocketTimeoutException -> "Таймаут: сервер не ответил вовремя"
            is SSLException -> "Ошибка защищённого соединения (TLS): ${e.message ?: "сертификат"}"
            is ConnectException -> "Не удалось подключиться к серверу: ${e.message ?: "соединение отклонено"}"
            is IOException -> "Ошибка сети: ${e.message ?: e.javaClass.simpleName}"
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}

/** Non-200 HTTP response, carrying the code and reason for the error message. */
private class HttpStatusException(code: Int, reason: String?) :
    Exception(httpErrorMessage(code, reason))

private fun httpErrorMessage(code: Int, reason: String?): String {
    val base = "HTTP $code" + (reason?.takeIf { it.isNotBlank() }?.let { " $it" } ?: "")
    return base + when (code) {
        404 -> " — файл не найден в репозитории"
        403, 429 -> " — превышен лимит запросов GitHub Raw, попробуйте позже"
        in 500..599 -> " — сервер GitHub недоступен, попробуйте позже"
        else -> ""
    }
}
