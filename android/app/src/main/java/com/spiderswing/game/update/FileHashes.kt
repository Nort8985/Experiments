package com.spiderswing.game.update

import java.io.File
import java.security.MessageDigest

object FileHashes {
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256Hex(digest: MessageDigest): String =
        digest.digest().joinToString("") { "%02x".format(it) }

    /**
     * Validates a relative path coming from version.json (untrusted input).
     * Rejects absolute paths, parent traversal and backslashes.
     */
    fun isSafeRelativePath(path: String): Boolean {
        if (path.isBlank()) return false
        if (path.startsWith("/") || path.startsWith("\\")) return false
        if (path.contains('\\')) return false
        val segments = path.split("/")
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        return true
    }

    /**
     * Resolves [relative] inside [base] and verifies the canonical result
     * stays within [base]. Returns null when the path escapes the base dir.
     */
    fun resolveWithin(base: File, relative: String): File? {
        if (!isSafeRelativePath(relative)) return null
        val baseCanonical = base.canonicalFile
        val target = File(baseCanonical, relative).canonicalFile
        val basePath = baseCanonical.path
        val targetPath = target.path
        return if (targetPath == basePath || targetPath.startsWith(basePath + File.separator)) {
            target
        } else {
            null
        }
    }
}
