package dev.streamshelf.app

import android.content.Context
import android.media.MediaExtractor
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Stream-copy selected public Chzzk MP4 intervals through bundled FFmpeg.
 * Unlike the old yt-dlp path, this does not request forced keyframes/re-encoding.
 *
 * Accurate sub-keyframe trimming is not possible with -c copy; starts may
 * differ from the requested timestamps by a nearby GOP/keyframe interval.
 */
class ChzzkSectionDownloader(private val context: Context) {
    private val stopped = AtomicBoolean(false)
    @Volatile private var current: Process? = null
    @Volatile private var parallelEngine: ChzzkParallelCutEngine? = null

    fun cancel() {
        stopped.set(true)
        current?.destroyForcibly()
        parallelEngine?.cancel()
    }

    fun download(
        selection: ChzzkVodResolver.Selection,
        sections: List<String>,
        folder: File,
        canceled: AtomicBoolean,
        progress: (Int, Int, String) -> Unit
    ): List<File> {
        require(selection.variant.transport == ChzzkVodResolver.Transport.MP4) {
            "시간 지정 원본 추출은 치지직 MP4 영상만 지원합니다."
        }
        if (!ChzzkVodResolver.isAllowedMediaUrl(selection.variant.url))
            throw IOException("허용되지 않은 치지직 영상 주소입니다.")
        val windows = ChzzkSectionPlan.parseAll(sections, selection.durationSeconds)
        check(canceled)
        folder.mkdirs()
        if (!folder.isDirectory) throw IOException("영상 저장 폴더를 열 수 없습니다.")

        progress(0, 0, "원본 구간 추출 준비 · FFmpeg 라이브러리 초기화 중")
        check(canceled)
        // FFmpeg ships the media libraries, but libcrypto.so.3 and other
        // transitive dependencies are in youtubedl-android's Python archive.
        // Chzzk originals bypass the yt-dlp code path, so initialize both
        // packages explicitly before launching the FFmpeg executable.
        val binary = FfmpegRuntime.prepare(context)
        val nativeDirectory = File(context.applicationInfo.nativeLibraryDir)
        if (!binary.isFile) throw IOException("원본 구간 추출에 필요한 FFmpeg를 찾을 수 없습니다.")
        if (!File(nativeDirectory, "libc++_shared.so").isFile)
            throw IOException("앱에 FFmpeg C++ 실행 라이브러리가 누락됐습니다.")
        val packagesDir = File(context.noBackupFilesDir, "youtubedl-android/packages")
        val ffmpegLibraries = File(packagesDir, "ffmpeg/usr/lib")
        val pythonLibraries = File(packagesDir, "python/usr/lib")
        for (dependency in listOf(
            File(ffmpegLibraries, "libavcodec.so.61"),
            File(pythonLibraries, "libcrypto.so.3"),
            File(pythonLibraries, "libandroid-support.so")
        )) {
            if (!dependency.isFile) throw IOException(
                "FFmpeg 실행 의존성 누락: ${dependency.name} (앱 패키지 초기화 실패)"
            )
        }

        val tempDir = File(folder, ".section-${System.nanoTime()}")
        if (!tempDir.mkdirs()) throw IOException("구간 작업 폴더를 만들지 못했습니다.")
        val staging = mutableListOf<File>()
        val committed = mutableListOf<File>()
        val safeTitle = MediaFiles.safeName(selection.title, 75, "치지직 영상")
        val prefix = "$safeTitle-${selection.videoNo}-${selection.variant.height}p"
        val nativeLibraries = FfmpegRuntime.libraryPath(context, nativeFirst = true)
        try {
            for ((index, window) in windows.withIndex()) {
                check(canceled)
                val startText = TimeRanges.format(window.startSeconds).replace(':', '-')
                val endText = TimeRanges.format(window.endSeconds).replace(':', '-')
                val part = File(tempDir, "part-${index + 1}.mp4")
                staging.add(part)
                val slices = ChzzkSectionPlan.parallelSlices(window)
                if (slices.size > 1) {
                    check(canceled)
                    val engine = ChzzkParallelCutEngine(
                        binary, nativeLibraries, context.cacheDir
                    ) { stopped.get() || canceled.get() }
                    parallelEngine = engine
                    val parallelWorked = try {
                        engine.tryCut(selection.variant.url, window, part, tempDir) {
                                localPrecise, message ->
                            val aggregate = ((index * 10_000L + localPrecise) / windows.size)
                                .toInt().coerceIn(0, 9_999)
                            progress(aggregate / 100, aggregate,
                                "구간 ${index + 1}/${windows.size} · $message")
                        }
                    } finally {
                        parallelEngine = null
                    }
                    if (parallelWorked) {
                        verify(part)
                        val aggregate = ((index + 1) * 10_000 / windows.size)
                            .coerceIn(0, 9_999)
                        progress(aggregate / 100, aggregate,
                            "원본 구간 ${index + 1}/${windows.size} · 병렬 ${slices.size}개 완료")
                        continue
                    }
                    check(canceled)
                }
                val start = System.nanoTime()
                val lastOutUs = AtomicLong(0L)
                val log = StringBuilder()
                val libraryPath = nativeLibraries

                val args = listOf(binary.absolutePath) +
                    ChzzkSectionPlan.ffmpegArgs(
                        selection.variant.url, window, part.absolutePath
                    )
                val process = ProcessBuilder(args).redirectErrorStream(true).apply {
                    environment()["LD_LIBRARY_PATH"] = libraryPath
                    environment()["TMPDIR"] = context.cacheDir.absolutePath
                }.start()
                current = process
                val reader = Thread({
                    runCatching {
                        process.inputStream.bufferedReader().forEachLine { line ->
                            if (line.startsWith("out_time_us=")) {
                                line.substringAfter('=').toLongOrNull()?.let { lastOutUs.set(it) }
                            } else if (line.startsWith("out_time_ms=")) {
                                line.substringAfter('=').toLongOrNull()?.let { lastOutUs.set(it) }
                            } else if (line.isNotBlank() && !line.startsWith("progress=")) {
                                synchronized(log) {
                                    if (log.length < 1600) log.append(
                                        redact(line).take(160)
                                    ).append('\n')
                                }
                            }
                        }
                    }
                }, "chzzk-section-ffmpeg-output").apply {
                    isDaemon = true
                    start()
                }
                try {
                    while (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                        check(canceled)
                        val localPrecise = (lastOutUs.get().toDouble() * 10_000 /
                            (window.durationSeconds * 1_000_000.0))
                            .toInt().coerceIn(0, 9_999)
                        val precise = ((index * 10_000L + localPrecise.toLong()) /
                            windows.size).toInt().coerceIn(0, 9_999)
                        val elapsed = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)
                        progress(precise / 100, precise,
                            "원본 구간 ${index + 1}/${windows.size} · " +
                                "${DownloadProgressText.format(localPrecise)} · ${elapsed}초 · 재인코딩 없음")
                    }
                    reader.join(1500)
                    check(canceled)
                    if (process.exitValue() != 0)
                        throw IOException("원본 구간 추출 실패 (${index + 1}/${windows.size}): " +
                            synchronized(log) { log.takeLast(350) }.ifBlank {
                                "FFmpeg 종료 코드 ${process.exitValue()}"
                            })
                } finally {
                    current = null
                    if (process.isAlive) process.destroyForcibly()
                    reader.join(1000)
                }
                verify(part)
                val precise = ((index + 1) * 10_000 / windows.size)
                    .coerceIn(0, 9_999)
                progress(precise / 100, precise,
                    "구간 ${index + 1}/${windows.size} 원본 저장 완료 (재인코딩 없음)")
            }

            for ((index, window) in windows.withIndex()) {
                check(canceled)
                val startText = TimeRanges.format(window.startSeconds).replace(':', '-')
                val endText = TimeRanges.format(window.endSeconds).replace(':', '-')
                val base = "$prefix-${startText}_${endText}"
                var target = File(folder, "$base.mp4")
                var suffix = 2
                while (target.exists()) target = File(folder, "$base-${suffix++}.mp4")
                if (!staging[index].renameTo(target))
                    throw IOException("구간 ${index + 1} 파일을 저장하지 못했습니다.")
                committed.add(target)
            }
            progress(100, 10_000, "시간 지정 원본 다운로드 완료 (${committed.size}개)")
            return committed
        } catch (t: Exception) {
            committed.forEach { it.delete() }
            throw t
        } finally {
            current?.destroyForcibly()
            parallelEngine?.cancel()
            parallelEngine = null
            current = null
            tempDir.deleteRecursively()
        }
    }

    private fun verify(file: File) {
        if (!file.isFile || file.length() < 1024L)
            throw IOException("선택한 시간에 영상 데이터가 없습니다.")
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val video = (0 until extractor.trackCount).firstOrNull { track ->
                extractor.getTrackFormat(track)
                    .getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IOException("구간 파일에 영상 트랙이 없습니다.")
            extractor.selectTrack(video)
            if (extractor.readSampleData(ByteBuffer.allocate(1024 * 1024), 0) <= 0)
                throw IOException("구간 파일에 읽을 수 있는 영상 프레임이 없습니다.")
        } finally {
            extractor.release()
        }
    }

    private fun check(canceled: AtomicBoolean) {
        if (stopped.get() || canceled.get() || Thread.currentThread().isInterrupted)
            throw InterruptedException("원본 구간 다운로드 취소됨")
    }

    private fun redact(message: String): String =
        message.replace(Regex("https?://\\S+", RegexOption.IGNORE_CASE), "[media URL]")
            .replace(Regex("(?i)(key|token|signature)=[^&\\s]+"), "$1=[redacted]")
}
