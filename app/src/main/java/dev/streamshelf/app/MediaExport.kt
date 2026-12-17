package dev.streamshelf.app

import android.content.Context
import java.io.File
import java.io.OutputStream

/** Export interrupted compression as one MP4 without duplicating resume files. */
internal object MediaExport {
    fun write(context: Context, source: File, output: OutputStream) {
        if (source is LinkedMedia) {
            LibraryImport.input(context, source).use { it.copyTo(output) }
            return
        }
        val chzzkBytes = ChzzkResumePreview.bytes(source)
        if (chzzkBytes != null) {
            if (!DownloadWorkGate.beginCleanup()) error("다운로드가 끝난 뒤 미완성 영상을 내보내 주세요.")
            try {
                source.inputStream().buffered().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    var remaining = chzzkBytes
                    while (remaining > 0) {
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (n < 0) error("미완성 영상이 변경되었습니다.")
                        output.write(buffer, 0, n)
                        remaining -= n
                    }
                }
            } finally { DownloadWorkGate.endCleanup() }
            return
        }
        val cimePrefix = source.takeIf { it.name.contains("-미완성") }
            ?.let { CimePrefixStore.findForPlayback(it) }
        if (cimePrefix != null || MediaFiles.isCimeSegmentPreview(source)) {
            if (!DownloadWorkGate.beginCleanup()) error("다운로드가 끝난 뒤 미완성 영상을 내보내 주세요.")
            var temp: File? = null
            try {
                val remuxed = File.createTempFile("cime-seekable-", ".mp4", context.cacheDir)
                temp = remuxed
                CimeVodDownloader(context.applicationContext, java.util.concurrent.atomic.AtomicBoolean(false))
                    .makeSeekablePreview(source, remuxed)
                if (remuxed.length() < 1024L) error("미완성 영상을 만들지 못했습니다.")
                remuxed.inputStream().use { it.copyTo(output) }
            } finally {
                temp?.delete()
                DownloadWorkGate.endCleanup()
            }
            return
        }
        if (!MediaFiles.isCheckpointVideo(source)) {
            source.inputStream().use { it.copyTo(output) }
            return
        }
        if (!DownloadWorkGate.beginCleanup()) error("다운로드가 끝난 뒤 미완성 영상을 내보내 주세요.")
        var process: Process? = null
        var list: File? = null
        try {
            val parts = MediaFiles.checkpointParts(source)
            if (parts.isEmpty()) error("저장된 압축 구간이 없습니다.")
            if (parts.size == 1) { parts[0].inputStream().use { it.copyTo(output) }; return }
            val ffmpeg = FfmpegRuntime.prepare(context)
            if (!ffmpeg.isFile) error("영상 병합 도구를 찾지 못했습니다.")
            list = File.createTempFile("streamshelf-concat-", ".txt", context.cacheDir)
            list.writeText(parts.joinToString("\n", postfix = "\n") {
                "file '" + it.absolutePath.replace("'", "'\\''") + "'"
            })
            val libs = FfmpegRuntime.libraryPath(context, includeAria = true)
            val command = listOf(ffmpeg.absolutePath, "-hide_banner", "-loglevel", "error", "-nostdin",
                "-f", "concat", "-safe", "0", "-i", list.absolutePath, "-map", "0:v:0", "-map", "0:a?",
                "-c", "copy", "-avoid_negative_ts", "make_zero", "-movflags", "+frag_keyframe+empty_moov",
                "-f", "mp4", "pipe:1")
            val running = ProcessBuilder(command).apply {
                environment()["LD_LIBRARY_PATH"] = libs
                environment()["TMPDIR"] = context.cacheDir.absolutePath
            }.start()
            process = running
            val log = StringBuilder()
            val reader = Thread {
                runCatching { running.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { if (log.length < 2000) log.append(it.take(160)).append('\n') }
                } }
            }
            reader.start()
            running.inputStream.use { it.copyTo(output) }
            val result = running.waitFor()
            reader.join(2000)
            if (result != 0) error("미완성 영상 병합 실패: ${log.takeLast(400)}")
        } finally {
            process?.destroy()
            list?.delete()
            DownloadWorkGate.endCleanup()
        }
    }
}
