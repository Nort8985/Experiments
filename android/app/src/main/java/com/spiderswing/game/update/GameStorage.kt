package com.spiderswing.game.update

import android.content.Context
import android.content.SharedPreferences
import com.spiderswing.game.config.AppConfig
import java.io.File

/**
 * On-device layout for game content. The updater only ever touches these
 * directories, so user saves (WebView localStorage / app data) are never
 * affected by game updates.
 *
 *   filesDir/game/current/   - active game version served to the WebView
 *   filesDir/game/staging/   - temporary directory for the next version
 *   filesDir/game/backup/    - previous version kept until the next update
 *
 * The atomic switch is: rename current -> backup, rename staging -> current.
 * Both renames happen inside the same parent directory (same filesystem).
 */
class GameStorage(context: Context) {
    private val appContext: Context = context.applicationContext

    val root: File = File(appContext.filesDir, "game")
    val currentDir: File = File(root, "current")
    val stagingDir: File = File(root, "staging")
    val backupDir: File = File(root, "backup")

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("game_meta", Context.MODE_PRIVATE)

    fun getCurrentVersion(): String? =
        prefs.getString(KEY_VERSION, null)?.takeIf { it.isNotBlank() }

    fun setCurrentVersion(version: String) {
        prefs.edit().putString(KEY_VERSION, version).apply()
    }

    fun hasGame(): Boolean = File(currentDir, "index.html").isFile

    /**
     * Recovers from a crash in the middle of the atomic switch and seeds the
     * bundled game copy on first launch. Must be called before any update.
     */
    fun prepare() {
        root.mkdirs()
        // Crash recovery: if current is missing but a valid backup exists, restore it.
        if (!hasGame() && File(backupDir, "index.html").isFile) {
            backupDir.renameTo(currentDir)
        }
        // First launch: copy the bundled game (assets/game) into current/.
        if (!hasGame()) {
            seedBundled()
        }
        // Staging from an interrupted update is always discarded.
        clearStaging()
    }

    private fun seedBundled() {
        try {
            val assetFiles = appContext.assets.list("game") ?: return
            for (name in assetFiles) {
                copyAssetRecursive("game/$name", File(currentDir, name))
            }
            if (hasGame()) {
                setCurrentVersion(AppConfig.BUNDLED_VERSION)
            }
        } catch (_: Exception) {
            // Bundled seed failed; the updater will download the game instead.
        }
    }

    private fun copyAssetRecursive(assetPath: String, dest: File) {
        val children = try {
            appContext.assets.list(assetPath)
        } catch (_: Exception) {
            null
        }
        if (children != null && children.isNotEmpty()) {
            dest.mkdirs()
            for (child in children) {
                copyAssetRecursive("$assetPath/$child", File(dest, child))
            }
        } else {
            dest.parentFile?.mkdirs()
            appContext.assets.open(assetPath).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
        }
    }

    fun clearStaging() {
        stagingDir.deleteRecursively()
        stagingDir.mkdirs()
    }

    /**
     * Atomically promotes the verified staging directory to current.
     * The previous current version is kept in backup/ until the next update.
     * Returns false (and restores the old version) when the switch fails.
     */
    fun swapStagingToCurrent(): Boolean {
        backupDir.deleteRecursively()
        val hadCurrent = currentDir.exists()
        if (hadCurrent && !currentDir.renameTo(backupDir)) {
            return false
        }
        if (!stagingDir.renameTo(currentDir)) {
            if (hadCurrent) {
                backupDir.renameTo(currentDir)
            }
            return false
        }
        return true
    }

    companion object {
        private const val KEY_VERSION = "current_version"
    }
}
