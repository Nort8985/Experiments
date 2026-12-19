package com.spiderswing.game.config

/**
 * Central configuration for the game update system.
 *
 * The game content (index.html plus the assets folder) lives in this repository.
 * The app fetches version.json and game files from GitHub Raw over HTTPS.
 * No personal access token is required for a public repository.
 */
object AppConfig {
    const val GITHUB_OWNER = "Nort8985"
    const val GITHUB_REPO = "Experiments"
    const val GITHUB_BRANCH = "main"

    const val VERSION_JSON_URL =
        "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/$GITHUB_BRANCH/version.json"

    const val RAW_BASE_URL =
        "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/$GITHUB_BRANCH/"

    /** Version of the game copy bundled into the APK (assets/game). */
    const val BUNDLED_VERSION = "1.0.0"

    /** URL the WebView loads. Served locally from filesDir/game/current via WebViewAssetLoader. */
    const val GAME_URL = "https://appassets.androidplatform.net/assets/index.html"

    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 20_000
    const val MAX_RETRIES = 3
    const val RETRY_BASE_DELAY_MS = 1_000L
}
