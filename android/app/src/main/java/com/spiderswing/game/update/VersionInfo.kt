package com.spiderswing.game.update

import org.json.JSONArray
import org.json.JSONObject

/** A single game file listed in version.json. */
data class GameFile(val path: String, val sha256: String)

/** Parsed content of version.json from the repository root. */
data class VersionInfo(
    val version: String,
    val minAppVersion: Int,
    val files: List<GameFile>
)

object VersionParser {
    fun parse(json: String): VersionInfo {
        val root = JSONObject(json)
        val version = root.optString("version", "").trim()
        require(version.isNotEmpty()) { "version.json: missing 'version'" }
        val minAppVersion = root.optInt("minAppVersion", 1)
        val filesArray: JSONArray = root.optJSONArray("files")
            ?: throw IllegalArgumentException("version.json: missing 'files'")
        val files = ArrayList<GameFile>(filesArray.length())
        for (i in 0 until filesArray.length()) {
            val obj = filesArray.optJSONObject(i) ?: continue
            val path = obj.optString("path", "").trim()
            val sha = obj.optString("sha256", "").trim().lowercase()
            if (path.isEmpty() || sha.isEmpty()) continue
            files.add(GameFile(path, sha))
        }
        require(files.isNotEmpty()) { "version.json: 'files' is empty" }
        require(files.any { it.path == "index.html" }) { "version.json: 'index.html' not listed" }
        return VersionInfo(version, minAppVersion, files)
    }
}

/**
 * Compares two dotted versions ("1.0.0" vs "1.0.1").
 * Returns negative if [a] < [b], zero if equal, positive if [a] > [b].
 * Non-numeric segments are compared as integers when possible, else lexicographically.
 */
fun compareVersions(a: String, b: String): Int {
    val pa = a.trim().split(".")
    val pb = b.trim().split(".")
    val n = maxOf(pa.size, pb.size)
    for (i in 0 until n) {
        val sa = pa.getOrNull(i) ?: "0"
        val sb = pb.getOrNull(i) ?: "0"
        val ia = sa.toIntOrNull()
        val ib = sb.toIntOrNull()
        val cmp = if (ia != null && ib != null) ia.compareTo(ib) else sa.compareTo(sb)
        if (cmp != 0) return cmp
    }
    return 0
}
