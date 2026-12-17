package dev.streamshelf.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the actual Android linker, not just the APK's file list. */
@RunWith(AndroidJUnit4::class)
class FfmpegRuntimeSmokeTest {
    @Test fun bundledFfmpegCanStartWithoutMissingNativeLibraries() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        YoutubeDL.getInstance().init(context)
        FFmpeg.getInstance().init(context)

        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val executable = File(nativeDir, "libffmpeg.so")
        val cppRuntime = File(nativeDir, "libc++_shared.so")
        assertTrue("FFmpeg executable is missing", executable.isFile)
        assertTrue("FFmpeg C++ runtime is missing", cppRuntime.isFile)

        val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
        val ffmpegLibs = File(packages, "ffmpeg/usr/lib")
        val pythonLibs = File(packages, "python/usr/lib")
        assertTrue("FFmpeg media libraries missing",
            File(ffmpegLibs, "libavcodec.so.61").isFile)
        assertTrue("Python OpenSSL libraries missing",
            File(pythonLibs, "libcrypto.so.3").isFile)
        assertTrue("Android support library missing",
            File(pythonLibs, "libandroid-support.so").isFile)
        for (libPaths in listOf(
            FfmpegRuntime.libraryPath(context),
            FfmpegRuntime.libraryPath(context, includeAria = true),
            FfmpegRuntime.libraryPath(context, nativeFirst = true)
        )) {
            val process = ProcessBuilder(executable.absolutePath, "-version")
                .redirectErrorStream(true)
                .apply {
                    environment()["LD_LIBRARY_PATH"] = libPaths
                    environment()["TMPDIR"] = context.cacheDir.absolutePath
                }
                .start()
            try {
                assertTrue("FFmpeg did not exit within 20 seconds",
                    process.waitFor(20, TimeUnit.SECONDS))
                val message = process.inputStream.bufferedReader().readText().take(1800)
                assertEquals("FFmpeg could not link or start: $message", 0, process.exitValue())
                assertTrue("Unexpected FFmpeg version output: $message",
                    message.contains("ffmpeg version", ignoreCase = true))
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }
}
