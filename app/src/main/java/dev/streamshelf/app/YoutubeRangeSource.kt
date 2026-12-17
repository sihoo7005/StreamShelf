package dev.streamshelf.app

import java.io.Closeable
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/** FFmpeg seeks using the original container index. Only this process knows the random paths. */
internal class YoutubeRangeSource(
    private val tracks: List<Track>, private val cancelled: () -> Boolean
) : Closeable {
    data class Track(val size: Long, val fetch: (Long, Long) -> ByteArray)

    private val workers = Executors.newFixedThreadPool(5)
    private val clients = Executors.newFixedThreadPool(8)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val server = ServerSocket(0, 12, InetAddress.getByName("127.0.0.1"))
    private val token = UUID.randomUUID()
    // Audio reads many smaller pages. Preserve a separate video working set for seeks.
    private val caches = tracks.map { LinkedHashMap<Long, Future<ByteArray>>(10, .75f, true) }
    private fun blockSize(i: Int) = if (i == 0) 524288L else 131072L
    @Volatile var prefetch = true
    @Volatile var failure = ""
        private set
    val received = AtomicLong()
    fun address(i: Int) = "http://127.0.0.1:${server.localPort}/$token/$i"

    init {
        Thread({
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                sockets.add(socket)
                if (server.isClosed || sockets.size > 12) {
                    sockets.remove(socket)
                    socket.close()
                    continue
                }
                try {
                    clients.execute {
                        try { socket.use { serve(it) } }
                        catch (_: Exception) { /* Normal on seek. Short responses fail FFmpeg's read. */ }
                        finally { sockets.remove(socket) }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) { socket.close() }
            }
        }, "youtube-local-reader").apply { isDaemon = true; start() }
    }

    @Synchronized private fun page(i: Int, index: Long): Future<ByteArray> {
        val track = tracks[i]
        val ahead = if (!prefetch || index == 0L) 0 else if (i == 0) 3 else 1
        val block = blockSize(i)
        val pages = caches[i]
        fun load(n: Long) = pages.getOrPut(n) {
            workers.submit<ByteArray> {
                check(!cancelled() && !server.isClosed)
                val start = n * block
                val end = minOf(track.size - 1, start + block - 1)
                val bytes = fetch(track, start, end)
                received.addAndGet(bytes.size.toLong())
                bytes
            }
        }
        val result = load(index)
        for (n in index + 1..minOf(index + ahead, (track.size - 1) / block)) load(n)
        while (pages.size > 10) {
            val old = pages.entries.firstOrNull { it.value.isDone && it.value !== result } ?: break
            pages.remove(old.key)
        }
        return result
    }

    private fun fetch(track: Track, start: Long, end: Long): ByteArray {
        for (attempt in 0..2) {
            check(!cancelled() && !server.isClosed)
            try {
                val bytes = track.fetch(start, end)
                if (bytes.size.toLong() != end - start + 1) throw RangeError("길이 불일치")
                return bytes
            } catch (e: IOException) {
                if (attempt == 2 || cancelled() || server.isClosed) throw e
                Thread.sleep(200L * (attempt + 1))
            }
        }
        error("재시도 종료")
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        socket.sendBufferSize = 65536
        val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        val path = input.readLine()?.split(' ') ?: return
        if (path.size != 3 || path[0] != "GET") return
        val i = tracks.indices.firstOrNull { path[1] == "/$token/$it" } ?: return
        val size = tracks[i].size
        var pos = 0L
        var end = size - 1
        var range = false
        var budget = 16384
        while (true) {
            val line = input.readLine() ?: return
            if (line.isEmpty()) break
            budget -= line.length
            if (budget < 0) return
            if (line.startsWith("Range:", true)) {
                val value = line.substringAfter("bytes=")
                pos = value.substringBefore('-').toLongOrNull() ?: return
                end = minOf(end, value.substringAfter('-').toLongOrNull() ?: end)
                range = true
            }
        }
        if (pos !in 0..end) return
        val out = socket.getOutputStream()
        val status = if (range) "206 Partial Content\r\nContent-Range: bytes $pos-$end/$size" else "200 OK"
        out.write(("HTTP/1.1 $status\r\nAccept-Ranges: bytes\r\nContent-Length: ${end-pos+1}\r\nConnection: close\r\n\r\n").toByteArray())
        val block = blockSize(i)
        while (!cancelled() && pos <= end && !server.isClosed) {
            val index = pos / block
            val pending = page(i, index)
            val bytes = try { pending.get() } catch (e: java.util.concurrent.ExecutionException) {
                synchronized(this) { caches[i].remove(index, pending) }
                val cause = e.cause
                val reason = if (cause is RangeError) cause.message else cause?.javaClass?.simpleName
                failure = "${if (i == 0) "영상" else "오디오"} $pos B · $reason"
                throw e
            }
            val offset = (pos % block).toInt()
            val count = minOf(end - pos + 1, (bytes.size - offset).toLong()).toInt()
            out.write(bytes, offset, count)
            pos += count
        }
    }

    override fun close() {
        server.close()
        sockets.forEach { runCatching { it.close() } }
        clients.shutdownNow()
        workers.shutdownNow()
    }
}

private class RangeError(reason: String) : IOException(reason)

internal class YoutubeRanges(private val cancelled: () -> Boolean) : Closeable {
    private val connections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    @Volatile private var closed = false

    fun track(url: URL, agent: String): YoutubeRangeSource.Track {
        require(url.protocol == "https" && url.host.endsWith(".googlevideo.com", true)
            && url.userInfo == null && url.port in listOf(-1, 443))
        fun read(start: Long, end: Long, total: Long?): Pair<Long, ByteArray> {
            val conn = url.openConnection() as HttpURLConnection
            connections.add(conn)
            try {
                check(!closed && !cancelled())
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                conn.setRequestProperty("Accept-Encoding", "identity")
                conn.setRequestProperty("Range", "bytes=$start-$end")
                if (agent.isNotBlank()) conn.setRequestProperty("User-Agent", agent)
                val status = conn.responseCode
                if (status != 206) throw RangeError("HTTP $status")
                val range = ChzzkDownloadMath.parseContentRange(conn.getHeaderField("Content-Range"))
                if (range == null || range.start != start || range.end != end || total != null && range.total != total)
                    throw RangeError("범위 불일치")
                val bytes = ByteArray((end - start + 1).toInt())
                java.io.DataInputStream(conn.inputStream).use { it.readFully(bytes) }
                return range.total to bytes
            } finally {
                connections.remove(conn)
                conn.disconnect()
            }
        }
        val size = read(0, 0, null).first
        return YoutubeRangeSource.Track(size) { a, b -> read(a, b, size).second }
    }

    override fun close() {
        closed = true
        connections.forEach { runCatching { it.disconnect() } }
    }
}
