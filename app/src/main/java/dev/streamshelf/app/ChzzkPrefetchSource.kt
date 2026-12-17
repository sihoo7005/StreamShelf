package dev.streamshelf.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Ten bounded, disk-backed source-byte buffers for Media3 Transformer.
 *
 * Buffers use average source bitrate but each is capped at 8 MiB.
 * ExoPlayer determines real MP4 byte offsets; timestamps are not offsets.
 * Five workers fetch on demand and up to four pages ahead, so distant MP4
 * metadata seeks cannot queue six full-minute downloads before decoding.
 *
 * At most ten byte pages are cached (<=80MiB), and temporary files are deleted
 * on closure.
 */
@UnstableApi
class ChzzkPrefetchSource private constructor(
    private val store: Store,
    private val mediaUrl: String
) : BaseDataSource(true) {
    private var position = 0L
    private var remaining = 0L
    private var active = false
    private var reader: RandomAccessFile? = null
    private var openedFile: File? = null

    override fun open(dataSpec: DataSpec): Long {
        close()
        if (dataSpec.uri.toString() != mediaUrl)
            throw IOException("다른 동영상 주소의 원격 읽기는 허용하지 않습니다.")
        transferInitializing(dataSpec)
        if (dataSpec.position < 0 || dataSpec.position >= store.total)
            throw IOException("동영상 바이트 위치가 올바르지 않습니다.")
        position = dataSpec.position
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) store.total - position
            else min(dataSpec.length, store.total - position)
        if (remaining < 0) throw IOException("요청한 바이트 길이가 올바르지 않습니다.")
        active = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!active || remaining == 0L) return C.RESULT_END_OF_INPUT
        val index = position / store.pageBytes
        val within = position % store.pageBytes
        val (file, available) = store.awaitData(index, within)
        // A seek can evict and recreate the same byte index. The new page
        // gets a unique filename; never read a stale handle from the old page.
        if (openedFile != file) {
            reader?.close()
            reader = RandomAccessFile(file, "r")
            openedFile = file
        }
        val count = min(length.toLong(), min(remaining, available - within)).toInt()
        if (count <= 0) throw IOException("원격 버퍼에 데이터가 없습니다.")
        reader!!.seek(within)
        reader!!.readFully(buffer, offset, count)
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = if (active) Uri.parse(mediaUrl) else null

    override fun close() {
        reader?.close()
        reader = null
        openedFile = null
        if (active) {
            active = false
            transferEnded()
        }
    }

    class Factory(
        private val videoUrl: String,
        private val canceled: AtomicBoolean,
        directory: File,
        durationMs: Long
    ) : DataSource.Factory, AutoCloseable {
        private val store = Store(videoUrl, canceled, directory, durationMs)
        override fun createDataSource(): DataSource = ChzzkPrefetchSource(store, videoUrl)
        fun bufferedCount(): Int = store.bufferedCount()
        fun bufferedBytes(): Long = store.bufferedBytes()
        fun capacityBytes(): Long = minOf(store.total, store.pageBytes * HevcChunkPlan.BUFFER_SLOTS)
        fun bufferSlots(): List<Pair<Long, Long>> = store.bufferSlots()
        fun bytesReceived(): Long = store.networkBytes.get()
        fun pageSize(): Long = store.pageBytes
        override fun close() = store.close()
    }

    private class Store(
        private val url: String,
        private val canceled: AtomicBoolean,
        private val directory: File,
        private val durationMs: Long
    ) {
        private class Page(val index: Long, val file: File) {
            val available = AtomicLong(0L)
            val finished = AtomicBoolean(false)
            @Volatile var failure: Throwable? = null
            @Volatile var connection: HttpURLConnection? = null
            @Volatile var future: Future<*>? = null
        }

        private val stopped = AtomicBoolean(false)
        private val connections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
        private val workers = Executors.newFixedThreadPool(5) { r ->
            Thread(r, "chzzk-hevc-buffer").apply { isDaemon = true }
        }
        private val cached = LinkedHashMap<Long, Page>(8, 0.75f, true)
        private val generations = AtomicLong(0L)
        val networkBytes = AtomicLong(0)
        val total: Long = probe()
        val pageBytes = HevcChunkPlan.bufferPageBytes(total, durationMs)
        private val pageCount = (total - 1) / pageBytes + 1
        private var requestedIndex = -1L

        init {
            if (directory.exists()) directory.deleteRecursively()
            if (!directory.mkdirs())
                throw IOException("임시 영상 버퍼 디렉터리를 생성할 수 없습니다.")
        }

        private fun check() {
            if (stopped.get() || canceled.get() || Thread.currentThread().isInterrupted)
                throw IOException("영상 버퍼 다운로드가 중단됐습니다.")
        }

        private fun probe(): Long {
            if (!ChzzkVodResolver.isAllowedMediaUrl(url))
                throw IOException("치지직에서 허용되지 않은 MP4 주소입니다.")
            check()
            val conn = ChzzkVodResolver.open(url, range = "bytes=0-0", check = { check() })
            connections.add(conn)
            try {
                if (conn.responseCode != HttpURLConnection.HTTP_PARTIAL)
                    throw IOException("영상 서버가 Range 병렬 수신을 지원하지 않습니다.")
                val range = ChzzkDownloadMath.parseContentRange(
                    conn.getHeaderField("Content-Range"))
                    ?: throw IOException("치지직 서버에서 원본 크기를 확인하지 못했습니다.")
                if (range.start != 0L || range.end != 0L)
                    throw IOException("Range 검증에 실패했습니다.")
                conn.inputStream.use { if (it.read() < 0) throw IOException("빈 Range 응답") }
                return range.total
            } finally {
                connections.remove(conn)
                conn.disconnect()
            }
        }

        @Synchronized private fun ensure(index: Long): Page {
            check()
            if (index < 0 || index >= pageCount) throw IOException("잘못된 MP4 버퍼 위치")
            // Seek to a distant byte position (typically MP4 sample tables):
            // cancel speculative work, but preserve already received pages.
            if (requestedIndex >= 0 &&
                kotlin.math.abs(requestedIndex - index) > HevcChunkPlan.PREFETCH_AHEAD + 1) {
                cached.values.filter { it.index != index && !it.finished.get() }
                    .toList().forEach { stale ->
                        cached.remove(stale.index)
                        cancelPage(stale)
                    }
            }
            requestedIndex = index
            val needed = cached[index] ?: allocate(index)
            for (next in index + 1..min(
                pageCount - 1, index + HevcChunkPlan.PREFETCH_AHEAD
            )) {
                if (!cached.containsKey(next)) allocate(next)
            }
            while (cached.size > HevcChunkPlan.BUFFER_SLOTS) {
                val old = cached.entries.firstOrNull { it.key != index } ?: break
                cached.remove(old.key)
                cancelPage(old.value)
            }
            return needed
        }

        private fun allocate(index: Long): Page {
            val page = Page(index, File(
                directory, "range-" + index.toString() + "-" +
                    generations.incrementAndGet() + ".part"
            ))
            cached[index] = page
            page.future = workers.submit { fetchPage(page) }
            return page
        }

        private fun cancelPage(page: Page) {
            page.future?.cancel(true)
            runCatching { page.connection?.disconnect() }
            page.file.delete()
        }

        fun awaitData(index: Long, position: Long): Pair<File, Long> {
            val page = ensure(index)
            while (true) {
                check()
                val available = page.available.get()
                if (available > position) return page.file to available
                page.failure?.let { throw IOException("원격 MP4 버퍼 수신 실패: ${it.message}", it) }
                if (page.finished.get())
                    throw IOException("원격 MP4 버퍼가 예상보다 짧습니다.")
                try {
                    Thread.sleep(25L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("버퍼 대기 중 중단", e)
                }
            }
        }

        @Synchronized fun bufferedCount(): Int =
            cached.values.count { it.available.get() > 0L }

        @Synchronized fun bufferedBytes(): Long = cached.values.sumOf { it.available.get() }

        @Synchronized fun bufferSlots(): List<Pair<Long, Long>> {
            val pages = cached.values.sortedBy { it.index }.map {
                it.available.get() to minOf(pageBytes, total - it.index * pageBytes)
            }
            return pages + List(HevcChunkPlan.BUFFER_SLOTS - pages.size) { 0L to 0L }
        }

        fun bytesReceived(): Long = networkBytes.get()

        private fun fetchPage(page: Page) {
            val start = page.index * pageBytes
            val end = min(total - 1L, start + pageBytes - 1L)
            val expected = end - start + 1L
            var problem: Throwable? = null
            try {
                repeat(3) { attempt ->
                    check()
                    var conn: HttpURLConnection? = null
                    try {
                        page.available.set(0L)
                        conn = ChzzkVodResolver.open(url, range = "bytes=$start-$end", check = { check() })
                        page.connection = conn
                        connections.add(conn)
                        if (conn.responseCode != HttpURLConnection.HTTP_PARTIAL)
                            throw IOException("서버가 Range를 거절했습니다. HTTP ${conn.responseCode}")
                        val range = ChzzkDownloadMath.parseContentRange(
                            conn.getHeaderField("Content-Range"))
                        if (range == null || range.start != start ||
                            range.end != end || range.total != total)
                            throw IOException("요청 범위와 응답이 일치하지 않습니다.")
                        val claimed = conn.getHeaderFieldLong("Content-Length", -1L)
                        if (claimed > 0 && claimed != expected)
                            throw IOException("버퍼 다운로드 길이가 일치하지 않습니다.")
                        RandomAccessFile(page.file, "rw").use { out ->
                            out.setLength(0)
                            conn.inputStream.use { input ->
                                val block = ByteArray(128 * 1024)
                                var done = 0L
                                while (done < expected) {
                                    check()
                                    val size = min(block.size.toLong(), expected - done).toInt()
                                    val read = input.read(block, 0, size)
                                    if (read < 0) throw IOException("원격 동영상 버퍼가 끊어졌습니다.")
                                    if (read == 0) continue
                                    out.write(block, 0, read)
                                    done += read
                                    // Atomic publishes bytes after they are written to disk.
                                    page.available.set(done)
                                    networkBytes.addAndGet(read.toLong())
                                }
                            }
                        }
                        problem = null
                        page.finished.set(true)
                        return
                    } catch (e: Exception) {
                        problem = e
                        if (stopped.get() || canceled.get() ||
                            Thread.currentThread().isInterrupted) return
                        // Never truncate and retry a page after a consumer may
                        // already have read part of it. Restart the export safely.
                        if (page.available.get() > 0L) return
                        if (attempt < 2) Thread.sleep(400L * (attempt + 1))
                    } finally {
                        conn?.let { connections.remove(it); it.disconnect() }
                        page.connection = null
                    }
                }
            } catch (e: Exception) {
                problem = e
            } finally {
                page.failure = problem
                page.finished.set(true)
            }
        }

        fun close() {
            stopped.set(true)
            connections.forEach { runCatching { it.disconnect() } }
            synchronized(this) {
                cached.values.forEach { cancelPage(it) }
                cached.clear()
            }
            workers.shutdownNow()
            runCatching { workers.awaitTermination(1L, TimeUnit.SECONDS) }
            directory.deleteRecursively()
        }
    }
}
