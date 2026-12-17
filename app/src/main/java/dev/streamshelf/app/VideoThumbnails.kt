package dev.streamshelf.app

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.File

/** Thumbnails are extracted from already downloaded local video files. */
object VideoThumbnails {
    fun fromFile(file: File, context: android.content.Context): Bitmap? {
        if (file !is LinkedMedia && !file.isFile) return null
        val retriever = MediaMetadataRetriever()
        return try {
            if (file is LinkedMedia) retriever.setDataSource(context, file.uri) else retriever.setDataSource(file.absolutePath)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 260, 148)
            } else {
                val source = retriever.getFrameAtTime(
                    1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
                val result = Bitmap.createScaledBitmap(source, 260, 148, true)
                if (result !== source) source.recycle()
                result
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}
