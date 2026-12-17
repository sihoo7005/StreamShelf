package dev.streamshelf.app

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File

internal object FfmpegRuntime {
    fun prepare(context: Context): File {
        YoutubeDL.getInstance().init(context.applicationContext)
        FFmpeg.getInstance().init(context.applicationContext)
        return File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
    }

    fun libraryPath(context: Context, nativeFirst: Boolean = false, includeAria: Boolean = false): String {
        val native = context.applicationInfo.nativeLibraryDir
        val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
        val libraries = mutableListOf("ffmpeg/usr/lib", "python/usr/lib")
        if (includeAria) libraries.add("aria2c/usr/lib")
        val paths = libraries.map { File(packages, it).absolutePath }
        return (if (nativeFirst) listOf(native) + paths else paths + native).joinToString(":")
    }
}
