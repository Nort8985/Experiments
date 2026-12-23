package com.spiderswing.game.mp

import android.net.Uri
import android.webkit.WebResourceResponse
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Релей мультиплеера для WebView: игра шлёт fetch на
 * https://appassets.androidplatform.net/assets/__mp/?op=..., а здесь запрос
 * перехватывается и выполняется нативным HttpURLConnection к хосту-комнате
 * (desktop/multiplayer.js, LAN). Это тот же паттерн «взаимодействие только
 * через URL-перехват», что и у обновлений: без JS-мостов и без добавления
 * зависимостей (обычный HTTP, long-poll).
 *
 * Операции (query): op=connect&code=&name=, op=send&d=, op=poll&since=&wait=,
 * op=close. Ответ хоста возвращается в игру как есть (JSON).
 */
object MpRelay {

    private const val CONNECT_TIMEOUT_MS = 4000
    private const val MAX_WAIT_MS = 10_000
    private const val B32 = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    private val lock = Any()
    @Volatile private var hostIp: String? = null
    @Volatile private var hostPort: Int = 0
    @Volatile private var sid: String? = null

    /** Маршрутизация запроса игры. Вызывается из shouldInterceptRequest (worker). */
    fun handle(uri: Uri): WebResourceResponse {
        val result = try {
            when (uri.getQueryParameter("op")) {
                "connect" -> opConnect(
                    uri.getQueryParameter("code") ?: "",
                    uri.getQueryParameter("name") ?: "Игрок",
                    uri.getQueryParameter("sk") ?: ""
                )
                "send" -> opSend(uri.getQueryParameter("d") ?: "")
                "poll" -> opPoll(
                    uri.getQueryParameter("since") ?: "0",
                    uri.getQueryParameter("wait") ?: "0"
                )
                "close" -> opClose()
                else -> """{"ok":false,"err":"unknown op"}"""
            }
        } catch (e: Exception) {
            val msg = (e.message ?: "Ошибка связи").replace('"', '\'')
            """{"ok":false,"err":"$msg"}"""
        }
        return jsonResponse(result, 200)
    }

    private fun jsonResponse(body: String, status: Int): WebResourceResponse {
        val headers = mapOf(
            "Cache-Control" to "no-store, no-cache, must-revalidate",
            "Content-Type" to "application/json; charset=utf-8"
        )
        // Порядок6-аргументного конструктора: mimeType, encoding,
        // statusCode, reasonPhrase, responseHeaders, data.
        return WebResourceResponse(
            "application/json", "UTF-8",
            status, "OK",
            headers,
            ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        )
    }

    private fun opConnect(code: String, name: String, sk: String): String {
        val (ip, port) = decodeCode(code)
        synchronized(lock) {
            closeQuietly()
            // Хост (desktop/multiplayer.js) принимает op=join — операция релея
        // «connect» на этом шаге называется именно «join».
        val resp = httpGet(ip, port, mapOf("op" to "join", "name" to name, "sk" to sk), CONNECT_TIMEOUT_MS)
            val json = JSONObject(resp.body)
            if (json.optBoolean("ok", false)) {
                hostIp = ip
                hostPort = port
                sid = json.optString("sid").ifEmpty { null }
            }
            return resp.body
        }
    }

    private fun opSend(d: String): String {
        val ip = hostIp ?: return """{"ok":false,"err":"Нет подключения к комнате"}"""
        val s = sid ?: return """{"ok":false,"err":"Нет подключения к комнате"}"""
        val resp = httpGet(
            ip, hostPort,
            mapOf("op" to "send", "sid" to s, "d" to d),
            CONNECT_TIMEOUT_MS
        )
        return resp.body
    }

    private fun opPoll(since: String, wait: String): String {
        val ip = hostIp ?: return """{"ok":false,"err":"Нет подключения к комнате"}"""
        val s = sid ?: return """{"ok":false,"err":"Нет подключения к комнате"}"""
        val waitMs = (wait.toLongOrNull() ?: 0L).coerceIn(0L, MAX_WAIT_MS.toLong())
        val resp = httpGet(
            ip, hostPort,
            mapOf("op" to "poll", "sid" to s, "since" to since, "wait" to waitMs.toString()),
            (waitMs + 4000).toInt()
        )
        return resp.body
    }

    private fun opClose(): String {
        val out = synchronized(lock) {
            val ip = hostIp
            val s = sid
            if (ip != null && s != null) {
                runCatching {
                    httpGet(ip, hostPort, mapOf("op" to "bye", "sid" to s), 2000)
                }
            }
            closeQuietly()
            """{"ok":true}"""
        }
        return out
    }

    private fun closeQuietly() {
        hostIp = null
        sid = null
        hostPort = 0
    }

    /** Прогон к хосту. Тело возвращается как есть; статус пробрасывается. */
    private class HostResp(val status: Int, val body: String)

    private fun httpGet(ip: String, port: Int, params: Map<String, String>, readTimeoutMs: Int): HostResp {
        val qs = params.entries.joinToString("&") { (k, v) ->
            URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
        }
        val conn = URL("http://$ip:$port/mp?$qs").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = readTimeoutMs
            conn.requestMethod = "GET"
            conn.setRequestProperty("Cache-Control", "no-store")
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return HostResp(status, if (body.isBlank()) """{"ok":false,"err":"Пустой ответ хоста"}""" else body)
        } finally {
            conn.disconnect()
        }
    }

    // ---- Код комнаты: зеркало encodeCode/decodeCode из desktop/multiplayer.js ----

    /** Глиф-двойники кириллицы -> латиница (русская раскладка на телефоне). */
    private val CYR_TO_LATIN = mapOf(
        'А' to 'A', 'В' to 'B', 'Е' to 'E', 'К' to 'K', 'М' to 'M', 'Н' to 'H',
        'О' to 'O', 'Р' to 'P', 'С' to 'C', 'Т' to 'T', 'Х' to 'X', 'У' to 'Y',
        'І' to 'I'
    )

    private fun decodeCode(code: String): Pair<String, Int> {
        val normalized = buildString {
            for (ch in code.uppercase()) {
                val mapped = CYR_TO_LATIN[ch]
                when {
                    mapped != null -> append(mapped)
                    ch in '0'..'9' || ch in 'A'..'Z' -> append(ch)
                    // прочие символы (дефисы, пробелы) отбрасываются
                }
            }
        }
        val raw = normalized.replace('O', '0').replace('I', '1').replace('L', '1')
        require(raw.length == 13) {
            "Код комнаты должен содержать 13 символов (XXXX-XXXX-XXXXX), получено: ${raw.length}"
        }
        var bits = 0
        var value = 0
        val out = ArrayList<Byte>(8)
        for (ch in raw) {
            val v = B32.indexOf(ch)
            require(v >= 0) { "Недопустимый символ в коде комнаты: $ch" }
            value = (value shl 5) or v
            bits += 5
            if (bits >= 8) {
                out.add(((value shr (bits - 8)) and 0xFF).toByte())
                bits -= 8
            }
        }
        require(out.size >= 8) { "Код комнаты повреждён" }
        val b = ByteArray(8) { out[it] }
        require(b[0].toInt() == 1) { "Неизвестная версия кода комнаты" }
        var sum = 0
        for (i in 0..6) sum = (sum + (b[i].toInt() and 0xFF)) and 0xFF
        require(sum == (b[7].toInt() and 0xFF)) { "Код комнаты неверен — проверьте раскладку" }
        val ip = "${b[1].toInt() and 0xFF}.${b[2].toInt() and 0xFF}.${b[3].toInt() and 0xFF}.${b[4].toInt() and 0xFF}"
        val port = ((b[5].toInt() and 0xFF) shl 8) or (b[6].toInt() and 0xFF)
        require(port >= 1) { "Код комнаты неверен — проверьте раскладку" }
        return ip to port
    }

    /** Освобождение ресурсов при уничтожении активности (best-effort bye). */
    fun shutdown() {
        runCatching { opClose() }
    }
}
