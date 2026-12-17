package dev.streamshelf.app

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.math.abs

/**
 * Parallel FFmpeg stream-copy of the requested interval, followed by stream-copy concat.
 * Workers use independent remote input connections, never a complete MP4 download.
 * If a CDN denies concurrency or a join looks incorrect, caller falls back to
 * its original single-process cutter.
 */
class ChzzkParallelCutEngine(
    private val ffmpeg: File,
    private val libraryPath: String,
    private val temporaryDirectory: File,
    private val canceled: () -> Boolean
) {
    private val processes = ConcurrentHashMap.newKeySet<Process>()

    fun cancel() {
        for (process in processes) process.destroyForcibly()
    }

    fun tryCut(
        url: String, window: ChzzkSectionPlan.Window, output: File,
        working: File, onProgress: (Int, String) -> Unit
    ): Boolean {
        val slices = ChzzkSectionPlan.parallelSlices(window)
        if (slices.size < 2) return false
        val chunks = slices.indices.map { File(working, "parallel-${System.nanoTime()}-$it.mp4") }
        val listFile = File(working, "parallel-${System.nanoTime()}.txt")
        val amounts = AtomicIntegerArray(slices.size)
        val pool = Executors.newFixedThreadPool(slices.size)
        var success = false
        try {
            val jobs = slices.mapIndexed { index, slice ->
                pool.submit {
                    val args = ChzzkSectionPlan.ffmpegArgs(url, slice, chunks[index].absolutePath)
                    runFfmpeg(args, slice.durationSeconds) { value ->
                        amounts.set(index, value)
                    }
                    check()
                    verifyVideo(chunks[index])
                    amounts.set(index, 10_000)
                }
            }
            while (true) {
                check()
                val finished = jobs.count { it.isDone }
                for (job in jobs) {
                    if (job.isDone) try {
                        job.get()
                    } catch (e: ExecutionException) {
                        throw IOException("병렬 구간 작업 실패", e.cause ?: e)
                    }
                }
                val processed = slices.indices.sumOf { i ->
                    slices[i].durationSeconds * amounts.get(i).toLong()
                }
                val percent = ((processed * 9200L) /
                    (window.durationSeconds * 10_000L)).toInt().coerceIn(0, 9200)
                onProgress(percent, "원본 구간 병렬 수신 ${slices.size}개 연결 · ${DownloadProgressText.format(percent)}")
                if (finished == jobs.size) break
                Thread.sleep(300)
            }
            check()
            listFile.writeText(chunks.joinToString("\n") { file ->
                "file '" + file.absolutePath.replace("'", "'\\''") + "'"
            } + "\n")
            onProgress(9200, "병렬 구간 결합 · 재인코딩 없음")
            runFfmpeg(ChzzkSectionPlan.concatArgs(listFile.absolutePath, output.absolutePath),
                window.durationSeconds) { value ->
                onProgress((9200L + value * 800L / 10_000L).toInt().coerceIn(9200, 9999),
                    "병렬 구간 결합 · ${DownloadProgressText.format(value)}")
            }
            check()
            verifyVideo(output)
            // Stream copying cannot cut at arbitrary sample boundaries. Reject
            // overlaps / gaps (more than 0.75s) and retry sequentially.
            val retriever = MediaMetadataRetriever()
            val outputDuration = try {
                retriever.setDataSource(output.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            } finally {
                retriever.release()
            }
            val toleranceMs = 750L
            if (outputDuration == null ||
                abs(outputDuration - window.durationSeconds * 1000L) > toleranceMs)
                throw IOException("병렬 결합 결과의 재생 시간이 일치하지 않습니다.")
            success = true
            return true
        } catch (e: InterruptedException) {
            cancel()
            Thread.currentThread().interrupt()
            throw e
        } catch (e: Exception) {
            check()
            onProgress(0, "병렬 구간을 처리하지 못해 단일 연결로 재시도합니다")
            return false
        } finally {
            cancel()
            pool.shutdownNow()
            chunks.forEach { it.delete() }
            listFile.delete()
            if (!success) output.delete()
        }
    }

    private fun runFfmpeg(args: List<String>, seconds: Long, onProgress: (Int) -> Unit) {
        check()
        val proc = ProcessBuilder(listOf(ffmpeg.absolutePath) + args)
            .redirectErrorStream(true)
            .apply {
                environment()["LD_LIBRARY_PATH"] = libraryPath
                environment()["TMPDIR"] = temporaryDirectory.absolutePath
            }.start()
        processes.add(proc)
        val progressUs = java.util.concurrent.atomic.AtomicLong(0L)
        val log = StringBuilder()
        val reader = Thread({
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    when {
                        line.startsWith("out_time_us=") ||
                            line.startsWith("out_time_ms=") -> {
                            line.substringAfter('=').toLongOrNull()?.let { progressUs.set(it) }
                        }
                        line.isNotBlank() && !line.startsWith("progress=") -> {
                            synchronized(log) {
                                if (log.length < 1400) log.append(line.take(130)).append('\n')
                            }
                        }
                    }
                }
            }
        }, "section-parallel-ffmpeg-log").apply {
            isDaemon = true
            start()
        }
        try {
            while (!proc.waitFor(250, TimeUnit.MILLISECONDS)) {
                check()
                onProgress((progressUs.get().toDouble() * 10_000 /
                    (seconds * 1_000_000.0)).toInt().coerceIn(0, 9999))
            }
            reader.join(1000)
            check()
            if (proc.exitValue() != 0) {
                throw IOException("FFmpeg 종료 코드 ${proc.exitValue()}")
            }
            onProgress(10_000)
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
            processes.remove(proc)
            reader.join(1000)
        }
    }

    private fun verifyVideo(file: File) {
        if (!file.isFile || file.length() < 1024L) throw IOException("병렬 영상이 비어 있습니다.")
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val video = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            } ?: throw IOException("병렬 영상에 비디오 트랙이 없습니다.")
            extractor.selectTrack(video)
            if (extractor.readSampleData(ByteBuffer.allocate(1024 * 1024), 0) <= 0)
                throw IOException("병렬 영상의 프레임을 읽을 수 없습니다.")
        } finally {
            extractor.release()
        }
    }

    private fun check() {
        if (canceled() || Thread.currentThread().isInterrupted)
            throw InterruptedException("병렬 원본 구간 다운로드 취소됨")
    }
}
