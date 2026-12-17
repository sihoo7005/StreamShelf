package dev.streamshelf.app

import java.io.File
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Downloads a public progressive MP4 without transcoding.
 * Prefer up to five bounded HTTP Range workers if the server confirms 206 and the
 * exact total size; use one ordinary GET if byte ranges are unsupported.
 */
class ChzzkFileDownloader {
    private val connections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    private val stopped = AtomicBoolean(false)
    private val received = AtomicLong(0)
    private val lastByteTime = AtomicLong(System.nanoTime())
    private val reportInterval = 1L // seconds
    private val chunkSize = ChzzkResumePreview.CHUNK_SIZE
    @Volatile private var rangesQuiesced = true
    private data class RangeProbe(val length: Long, val strongEtag: String?)
    @Volatile var resumeAvailable = false
        private set
    @Volatile var partialVideoSaved = false
        private set

    fun cancel() {
        stopped.set(true)
        disconnectAll()
    }

    private fun disconnectAll() {
        for (connection in connections) runCatching { connection.disconnect() }
    }

    private fun checkRunning(canceled: AtomicBoolean) {
        if (stopped.get() || canceled.get() || Thread.currentThread().isInterrupted)
            throw InterruptedException("다운로드 취소됨")
    }

    fun download(
        selection: ChzzkVodResolver.Selection,
        folder: File,
        canceled: AtomicBoolean,
        progress: (Int, Int, String) -> Unit
    ): File {
        require(selection.variant.transport == ChzzkVodResolver.Transport.MP4)
        folder.mkdirs()
        val safe = MediaFiles.safeName(selection.title, 90, "치지직 영상")
        val base = "$safe-${selection.videoNo}-${selection.variant.height}p"
        var target = File(folder, "$base.mp4")
        var count = 2
        while (target.exists()) target = File(folder, "$base-${count++}.mp4")
        var partial: File? = null
        var resumeDir: File? = null
        var exactLength: Long? = null
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            checkRunning(canceled)
            // This one-byte probe also obtains exact size when HEAD lacks Content-Length.
            val probe = probeRange(selection.variant.url, canceled)
            val actualLength = probe?.length
            exactLength = actualLength
            val parallel = actualLength != null && actualLength >= chunkSize
            if (parallel && probe?.strongEtag != null) {
                val uri = URI(selection.variant.url)
                val identity = listOf(selection.videoNo, selection.variant.height.toString(),
                    uri.host.orEmpty(), uri.rawPath.orEmpty(), probe.length.toString(),
                    probe.strongEtag).joinToString("\n")
                val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
                    .hexKey()
                resumeDir = File(folder, ".chzzk-resume-$key")
                if (!resumeDir.isDirectory && !resumeDir.mkdirs())
                    throw IOException("치지직 이어받기 저장소를 만들지 못했습니다.")
                WorkSessionInfo.record(resumeDir)
            }
            partial = resumeDir?.let { File(it, "video.part") }
                ?: File.createTempFile(".chzzk-", ".part", folder)
            if (resumeDir != null && !partial.exists()) ResumablePrefix.restore(resumeDir, partial, folder)
            val expected: Long? = actualLength ?: selection.estimatedBytes
            val exactSize = actualLength != null || selection.exactSize
            received.set(0)
            lastByteTime.set(System.nanoTime())

            var previousBytes = 0L
            var previousNano = System.nanoTime()
            scheduler.scheduleAtFixedRate({
                if (!canceled.get() && !stopped.get()) {
                    try {
                        val now = System.nanoTime()
                        val total = received.get().coerceAtLeast(0)
                        val deltaSeconds = (now - previousNano) / 1e9
                        val deltaBytes = (total - previousBytes).coerceAtLeast(0)
                        val bytesPerSecond = if (deltaSeconds > 0) deltaBytes / deltaSeconds else 0.0
                        previousBytes = total
                        previousNano = now
                        val secondsIdle = ((now - lastByteTime.get()) / 1_000_000_000L)
                            .coerceAtLeast(0L)
                        val precise = ChzzkDownloadMath.percentHundredths(total, expected)
                        val percent = precise / 100
                        val message = ChzzkProgressText.transferStatus(
                            percent, total, bytesPerSecond, expected, exactSize,
                            secondsIdle, parallel, precisePercent = precise)
                        progress(percent, precise, message)
                    } catch (_: Exception) {
                        // Never abort downloading because a UI update failed.
                    }
                }
            }, 0L, reportInterval, TimeUnit.SECONDS)

            if (parallel) {
                downloadRanges(selection.variant.url, partial, actualLength!!, canceled, resumeDir,
                    if (resumeDir != null) probe?.strongEtag else null)
            } else {
                downloadSequential(selection.variant.url, partial, canceled, actualLength)
            }
            checkRunning(canceled)
            if (partial.length() <= 12 || (actualLength != null && partial.length() != actualLength))
                throw ChzzkVodResolver.Unavailable("영상 파일 길이가 올바르지 않습니다.")
            if (!isMp4(partial)) throw ChzzkVodResolver.Unavailable("영상 파일이 MP4 형식이 아닙니다.")
            if (!partial.renameTo(target))
                throw ChzzkVodResolver.Unavailable("다운로드 완료 파일을 저장하지 못했습니다.")
            resumeDir?.deleteRecursively()
            return target
        } finally {
            scheduler.shutdownNow()
            disconnectAll()
            connections.clear()
            if ((canceled.get() || stopped.get()) && rangesQuiesced && resumeDir != null && partial != null && exactLength != null) {
                val wasInterrupted = Thread.interrupted()
                try { savePreview(resumeDir, partial, exactLength, base) }
                catch (_: Exception) { /* Completed ranges remain available for resume. */ }
                finally { if (wasInterrupted) Thread.currentThread().interrupt() }
            }
            if (resumeDir == null) partial?.delete()
        }
    }

    private fun savePreview(dir: File, source: File, total: Long, base: String) {
        var prefix = 0L
        var index = 0L
        while (prefix < total && File(dir, "$index.done").isFile) {
            prefix = min(total, prefix + chunkSize)
            index++
        }
        if (prefix < 1024L || source.length() < prefix) return
        java.io.FileInputStream(source).use { input ->
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(input.fd, 0L, prefix)
                val video = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                } ?: return
                extractor.selectTrack(video)
                if (extractor.sampleTime < 0) return
            } finally { extractor.release() }
            ChzzkResumePreview.publish(dir, base, prefix)
            partialVideoSaved = true
        }
    }


    private fun probeRange(url: String, canceled: AtomicBoolean): RangeProbe? {
        checkRunning(canceled)
        val conn = ChzzkVodResolver.open(url, range = "bytes=0-0", check = { checkRunning(canceled) })
        connections.add(conn)
        try {
            return when (conn.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    val range = ChzzkDownloadMath.parseContentRange(
                        conn.getHeaderField("Content-Range"))
                    if (range == null || range.start != 0L || range.end != 0L)
                        throw ChzzkVodResolver.Unavailable("영상 서버의 Range 응답이 잘못되었습니다.")
                    conn.inputStream.use {
                        if (it.read() < 0) throw IOException("영상 서버가 빈 Range 응답을 보냈습니다.")
                    }
                    val etag = conn.getHeaderField("ETag")?.trim()
                        ?.takeIf { it.startsWith("\"") && it.endsWith("\"") && !it.startsWith("W/") }
                    RangeProbe(range.total, etag)
                }
                HttpURLConnection.HTTP_OK -> null // Server ignores Range. Sequential fallback.
                else -> throw ChzzkVodResolver.Unavailable(
                    "영상 서버 연결 실패 (HTTP ${conn.responseCode})")
            }
        } finally {
            connections.remove(conn)
            conn.disconnect()
        }
    }

    private fun downloadRanges(url: String, file: File, total: Long, canceled: AtomicBoolean,
                               resumeDir: File?, expectedEtag: String?) {
        val chunkCount = (total - 1) / chunkSize + 1
        val workers = min(5, chunkCount.coerceAtMost(5).toInt().coerceAtLeast(1))
        val pool = Executors.newFixedThreadPool(workers)
        rangesQuiesced = false
        val next = AtomicLong(0)
        val failure = AtomicReference<Throwable?>(null)
        if (resumeDir != null) {
            for (index in 0 until chunkCount) {
                val end = min(total, (index + 1) * chunkSize)
                if (File(resumeDir, "$index.done").isFile && file.length() >= end)
                    received.addAndGet(end - index * chunkSize)
            }
            resumeAvailable = received.get() > 0
        }
        try {
            val futures = (0 until workers).map {
                pool.submit {
                    while (true) {
                        checkRunning(canceled)
                        failure.get()?.let { throw IOException("다른 다운로드 연결에서 오류가 발생했습니다.", it) }
                        val index = next.getAndIncrement()
                        if (index >= chunkCount) break
                        val start = index * chunkSize
                        val end = min(total - 1, start + chunkSize - 1)
                        val marker = resumeDir?.let { File(it, "$index.done") }
                        if (marker != null && marker.isFile && file.length() > end) continue
                        marker?.delete()
                        try {
                            fetchRange(url, file, start, end, total, canceled, resumeDir != null, expectedEtag)
                            if (marker != null) {
                                if (!marker.createNewFile()) throw IOException("이어받기 기록 저장 실패")
                                resumeAvailable = true
                            }
                        } catch (e: Exception) {
                            if (failure.compareAndSet(null, e)) disconnectAll()
                            throw e
                        }
                    }
                }
            }
            for (future in futures) {
                try {
                    future.get()
                } catch (e: ExecutionException) {
                    val cause = failure.get() ?: e.cause ?: e
                    if (canceled.get() || stopped.get()) throw InterruptedException("다운로드 취소됨")
                    throw ChzzkVodResolver.Unavailable(
                        "치지직 병렬 다운로드 실패: ${cause.localizedMessage ?: "연결 오류"}")
                }
            }
        } finally {
            pool.shutdownNow()
            disconnectAll()
            val interrupted = Thread.interrupted()
            try {
                rangesQuiesced = try { pool.awaitTermination(10, TimeUnit.SECONDS) }
                    catch (_: InterruptedException) { false }
            } finally { if (interrupted) Thread.currentThread().interrupt() }
        }
        if (received.get() != total)
            throw ChzzkVodResolver.Unavailable("영상 수신 크기가 일치하지 않습니다.")
    }

    private fun fetchRange(
        url: String, file: File, start: Long, end: Long, total: Long,
        canceled: AtomicBoolean, sync: Boolean, expectedEtag: String?
    ) {
        val wanted = end - start + 1
        var lastProblem: Exception? = null
        for (attempt in 0 until 3) {
            checkRunning(canceled)
            var thisAttempt = 0L
            var conn: HttpURLConnection? = null
            try {
                conn = ChzzkVodResolver.open(url, range = "bytes=$start-$end", check = { checkRunning(canceled) })
                connections.add(conn)
                if (conn.responseCode != HttpURLConnection.HTTP_PARTIAL)
                    throw IOException("Range 요청 거절: HTTP ${conn.responseCode}")
                if (expectedEtag != null && conn.getHeaderField("ETag")?.trim() != expectedEtag)
                    throw IOException("영상 파일이 변경되어 이어받기를 중단했습니다.")
                val parsed = ChzzkDownloadMath.parseContentRange(
                    conn.getHeaderField("Content-Range"))
                if (parsed == null || parsed.start != start || parsed.end != end ||
                    parsed.total != total) throw IOException("서버의 Range 구간 정보가 일치하지 않습니다.")
                val advertised = conn.getHeaderFieldLong("Content-Length", -1)
                if (advertised > 0 && advertised != wanted)
                    throw IOException("서버의 영상 조각 크기가 일치하지 않습니다.")
                RandomAccessFile(file, "rw").use { output ->
                    output.seek(start)
                    conn.inputStream.use { input ->
                        val buffer = ByteArray(128 * 1024)
                        while (thisAttempt < wanted) {
                            checkRunning(canceled)
                            val limit = min(buffer.size.toLong(), wanted - thisAttempt).toInt()
                            val n = input.read(buffer, 0, limit)
                            if (n < 0) throw IOException("영상 구간 데이터가 중간에 끊겼습니다.")
                            output.write(buffer, 0, n)
                            thisAttempt += n
                            received.addAndGet(n.toLong())
                            lastByteTime.set(System.nanoTime())
                        }
                    }
                    if (sync) output.fd.sync()
                }
                return
            } catch (e: Exception) {
                if (e is InterruptedException || canceled.get() || stopped.get()) throw e
                lastProblem = e
                // Repeated ranges overwrite the same bytes; don't double-count retries.
                received.addAndGet(-thisAttempt)
                if (attempt < 2) Thread.sleep(600L * (attempt + 1))
            } finally {
                conn?.let {
                    connections.remove(it)
                    it.disconnect()
                }
            }
        }
        throw IOException("구간 $start-$end 수신 실패 (3회 시도): ${lastProblem?.message}")
    }

    private fun downloadSequential(
        url: String, file: File, canceled: AtomicBoolean, probedLength: Long?
    ) {
        checkRunning(canceled)
        val conn = ChzzkVodResolver.open(url, check = { checkRunning(canceled) })
        connections.add(conn)
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK)
                throw ChzzkVodResolver.Unavailable("영상 다운로드 HTTP ${conn.responseCode}")
            if (conn.contentType.orEmpty().contains("text/html", ignoreCase = true))
                throw ChzzkVodResolver.Unavailable("영상 데이터 대신 웹페이지가 반환됐습니다.")
            val expected = conn.getHeaderFieldLong("Content-Length", -1)
                .takeIf { it > 0 } ?: probedLength
            val buffer = ByteArray(128 * 1024)
            conn.inputStream.use { input ->
                file.outputStream().buffered().use { output ->
                    while (true) {
                        checkRunning(canceled)
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        received.addAndGet(n.toLong())
                        lastByteTime.set(System.nanoTime())
                    }
                }
            }
            if (expected != null && received.get() != expected)
                throw ChzzkVodResolver.Unavailable("영상 다운로드가 중간에 끊겼습니다.")
        } finally {
            connections.remove(conn)
            conn.disconnect()
        }
    }

    private fun isMp4(file: File): Boolean =
        file.inputStream().use {
            val header = ByteArray(8)
            it.read(header) == 8 && String(header, 4, 4, Charsets.US_ASCII) == "ftyp"
        }
}
