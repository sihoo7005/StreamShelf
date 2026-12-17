package dev.streamshelf.app

import android.content.Context
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Keeps the Python script portion of yt-dlp fresh without replacing the
 * bundled Python/FFmpeg runtime. A version probe and a rollback protect
 * installations when upstream requires a newer Python runtime.
 */
object YtDlpUpdateManager {
    private const val PREFS = "ytdlp_update"
    private const val LAST_ATTEMPT = "last_attempt"
    private val retryDelay = TimeUnit.HOURS.toMillis(12)

    /** Return a nonfatal warning when updating fails; downloads can still run. */
    fun ensureCurrent(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(LAST_ATTEMPT, 0L) < retryDelay) return null

        prefs.edit().putLong(LAST_ATTEMPT, now).apply()
        val binary = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp")
        val backup = File(context.cacheDir, "yt-dlp-rollback.tmp")
        return try {
            if (binary.isFile) binary.copyTo(backup, overwrite = true)
            val dl = YoutubeDL.getInstance()
            dl.updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)

            // --version terminates before the example URL is accessed.
            val check = YoutubeDLRequest("https://example.invalid/")
            check.addOption("--version")
            val result = dl.execute(check)
            val version = result.out.trim()
            require(Regex("""\d{4}\.\d{2}\.\d{2}""").containsMatchIn(version)) {
                "업데이트한 yt-dlp의 실행 검사에 실패했습니다"
            }
            null
        } catch (e: Exception) {
            // Updates can introduce an unsupported minimum Python version.
            runCatching { if (backup.isFile) backup.copyTo(binary, overwrite = true) }
                .onFailure { Log.e("StreamShelf", "Failed to restore yt-dlp backup", it) }
            Log.w("StreamShelf", "Unable to update yt-dlp; using previously installed copy", e)
            e.localizedMessage ?: "업데이트에 실패했습니다"
        } finally {
            backup.delete()
        }
    }
}
