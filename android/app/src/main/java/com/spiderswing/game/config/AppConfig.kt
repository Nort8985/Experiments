package com.spiderswing.game.config

/**
 * Central configuration for the game update system.
 *
 * The game is downloaded directly from GitHub Raw over HTTPS — a single
 * index.html file, no manifest. No personal access token is required for
 * a public repository.
 */
object AppConfig {
    const val GITHUB_OWNER = "Nort8985"
    const val GITHUB_REPO = "Experiments"
    const val GITHUB_BRANCH = "main"

    /** Direct URL of the game file — the only update source. */
    const val GAME_INDEX_URL =
        "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/$GITHUB_BRANCH/index.html"

    /** Version of the game copy bundled into the APK (assets/game). */
    const val BUNDLED_VERSION = "1.1.11"

    /** URL the WebView loads. Served locally from filesDir/game/current via WebViewAssetLoader. */
    const val GAME_URL = "https://appassets.androidplatform.net/assets/index.html"

    // Generous timeouts: GitHub Raw can be slow on mobile networks.
    const val CONNECT_TIMEOUT_MS = 20_000
    const val READ_TIMEOUT_MS = 60_000
    const val MAX_RETRIES = 3
    const val RETRY_BASE_DELAY_MS = 1_000L
}
