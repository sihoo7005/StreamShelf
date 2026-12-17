package dev.streamshelf.app

import android.content.Context

/** Persisted player controls; the default double-tap step is ten seconds. */
object PlaybackPreferences {
    val skipChoices = intArrayOf(5, 10, 15, 20, 30, 60)
    private const val PREFS = "player_controls"
    private const val SKIP_SECONDS = "double_tap_skip_seconds"
    private const val AUTO_PIP = "auto_pip"

    fun autoPip(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(AUTO_PIP, false)

    fun setAutoPip(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AUTO_PIP, enabled).apply()
    }

    fun skipSeconds(context: Context): Int {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(SKIP_SECONDS, 10)
        return saved.takeIf { it in skipChoices } ?: 10
    }

    fun setSkipSeconds(context: Context, seconds: Int) {
        require(seconds in skipChoices)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(SKIP_SECONDS, seconds).apply()
    }
}
