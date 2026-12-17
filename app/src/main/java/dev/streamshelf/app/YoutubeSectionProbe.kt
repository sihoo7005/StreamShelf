package dev.streamshelf.app

import android.content.Context
import android.os.SystemClock

/** Only records local timings and sanitized status messages. */
internal class YoutubeSectionProbe(private val context: Context) {
    companion object {
        fun prefs(context: Context) = context.getSharedPreferences("youtube_probe", Context.MODE_PRIVATE)
    }

    private val started = SystemClock.elapsedRealtime()
    private val report = StringBuilder()

    fun record(text: String) {
        report.appendLine("+${SystemClock.elapsedRealtime() - started}  $text")
        prefs(context).edit().putString("last", report.toString()).apply()
    }
}
