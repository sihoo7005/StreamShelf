package dev.streamshelf.app

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

internal class LiveError(val reason: String) : IOException(reason)

/** Read only completed DVR segments. Never follow the live edge. */
internal class YoutubeLive(
    private val cancelled: () -> Boolean,
    private val connect: (URL) -> HttpURLConnection
) : Closeable {
    constructor(cancelled: () -> Boolean) : this(cancelled, { it.openConnection() as HttpURLConnection })
    data class Track(val url: String, val agent: String, val seconds: Int)
    private val open = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    @Volatile private var closed = false

    companion object {
        fun plan(w: ChzzkSectionPlan.Window, seconds: Int, head: Long): LongRange {
            if (seconds !in 1..30 || head < 0) throw LiveError("라이브 구간 정보를 확인할 수 없어요.")
            if (w.endSeconds > head * seconds) throw LiveError(
                "아직 끝나지 않은 구간이에요. 종료 시간을 ${TimeRanges.format(head * seconds)} 이내로 지정하세요.")
            return w.startSeconds / seconds..(w.endSeconds - 1) / seconds
        }

        // Each YouTube DASH fragment has its own initialization boxes. Preserve only the first.
        fun append(data: ByteArray, first: Boolean, expected: Long, output: java.io.OutputStream) {
            val buf = ByteBuffer.wrap(data)
            var scale = 0
            var timed = false
            var media = false
            var pos = 0
            fun invalid(): Nothing = throw LiveError("라이브 조각의 시간이나 형식이 맞지 않아요.")
            while (pos < data.size) {
                if (data.size - pos < 8) invalid()
                val size = buf.getInt(pos)
                if (size !in 8..data.size - pos) invalid()
                val type = String(data, pos+4, 4, Charsets.US_ASCII)
                val end = pos + size
                if (type == "moov" || type == "moof") {
                    val name = if (type == "moov") "mdhd" else "tfdt"
                    val at = String(data, pos, size, Charsets.ISO_8859_1).indexOf(name)
                    if (at < 4) invalid()
                    val base = pos + at + 4
                    if (base + 12 > end) invalid()
                    val wide = data[base].toInt() == 1
                    if (type == "moov") {
                        val field = base + if (wide) 20 else 12
                        if (field + 4 > end) invalid()
                        scale = buf.getInt(field)
                    } else {
                        val ticks = if (wide) buf.getLong(base+4) else buf.getInt(base+4).toLong() and 0xffffffffL
                        if (scale <= 0 || abs(ticks.toDouble()/scale - expected) > 0.08) invalid()
                        timed = true
                    }
                }
                if (type == "mdat") media = true
                if (type == "moof" || type == "mdat" || first && (type == "ftyp" || type == "moov"))
                    output.write(data, pos, size)
                pos = end
            }
            if (!timed || !media) invalid()
        }
    }

    private fun checkActive() {
        if (closed || cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    internal fun <T> request(track: Track, seq: Long?, read: (HttpURLConnection) -> T): T {
        var url = URL(track.url + if (seq == null) "" else "&sq=$seq")
        for (hop in 0..5) {
            checkActive()
            if (url.protocol != "https" || !url.host.endsWith(".googlevideo.com", true) ||
                url.userInfo != null || url.port !in listOf(-1, 443) || (hop == 0 && url.query == null))
                throw LiveError("지원하지 않는 라이브 서버 주소예요.")
            val conn = connect(url)
            open.add(conn)
            try {
                checkActive()
                conn.requestMethod = if (seq == null) "HEAD" else "GET"
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                if (track.agent.isNotBlank()) conn.setRequestProperty("User-Agent", track.agent)
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val next = conn.getHeaderField("Location")?.trim()
                    if (next.isNullOrEmpty()) throw LiveError("라이브 서버가 이동 주소를 보내지 않았어요 (HTTP $code).")
                    url = try { URL(url, next) } catch (_: java.net.MalformedURLException) {
                        throw LiveError("라이브 서버의 이동 주소가 올바르지 않아요.")
                    }
                    continue
                }
                if (code !in 200..299) throw LiveError("해당 라이브 구간을 받을 수 없어요 (HTTP $code).")
                if (seq != null && conn.getHeaderField("X-Sequence-Num")?.toLongOrNull() != seq)
                    throw LiveError("요청한 과거 구간이 제공되지 않아요.")
                return read(conn)
            } finally {
                open.remove(conn)
                conn.disconnect()
            }
        }
        throw LiveError("라이브 서버 이동이 5회를 초과했어요.")
    }

    fun save(tracks: List<Track>, windows: List<ChzzkSectionPlan.Window>, dir: File, cut: YoutubeCut,
             progress: (Int, String) -> Unit): List<File> {
        if (tracks.size != 2 || tracks[0].seconds != tracks[1].seconds)
            throw LiveError("영상과 음성이 분리된 DVR 방송만 지원해요.")
        val seconds = tracks.first().seconds
        val head = tracks.minOf { t -> request(t, null) {
            it.getHeaderField("X-Head-Seqnum")?.toLongOrNull() ?: throw LiveError("DVR 범위를 확인할 수 없어요.")
        } }
        val plans = windows.map { plan(it, seconds, head) }
        val pool = Executors.newFixedThreadPool(5)
        try {
            return windows.mapIndexed { i, window ->
                val range = plans[i]
                val inputs = listOf(File(dir,"video.mp4"), File(dir,"audio.mp4"))
                val label = "라이브 구간 ${i+1}/${windows.size}"
                val count = (range.last-range.first+1)*2
                inputs[0].outputStream().buffered().use { video ->
                    inputs[1].outputStream().buffered().use { audio ->
                        for (batch in 0L until count step 5) {
                            checkActive()
                            val jobs = (batch until minOf(count,batch+5)).map { n ->
                                pool.submit<File> {
                                    val part = File(dir,"$n.part")
                                    request(tracks[(n%2).toInt()], range.first+n/2) { conn ->
                                        conn.inputStream.use { input -> part.outputStream().use { out ->
                                            val buffer = ByteArray(65536)
                                            var bytes = 0L
                                            while (true) {
                                                checkActive()
                                                val read = input.read(buffer)
                                                if (read < 0) break
                                                bytes += read
                                                if (bytes > (32L shl 20)) throw LiveError("라이브 조각이 너무 커요.")
                                                out.write(buffer, 0, read)
                                            }
                                            if (bytes == 0L || conn.contentLengthLong > 0 && bytes != conn.contentLengthLong)
                                                throw LiveError("라이브 조각 크기가 맞지 않아요.")
                                        } }
                                    }
                                    part
                                }
                            }
                            jobs.forEachIndexed { j, job ->
                                val n = batch+j
                                val part = try { job.get() } catch (e: java.util.concurrent.ExecutionException) {
                                    throw (e.cause as? LiveError ?: LiveError("라이브 조각을 받지 못했어요. 연결을 확인하세요."))
                                }
                                checkActive()
                                append(part.readBytes(), n<2, (range.first+n/2)*seconds, if (n%2==0L) video else audio)
                                part.delete()
                            }
                            val done = batch+jobs.size
                            progress(((i*10000+done*9500/count)/windows.size).toInt(), "$label · 조각 $done/$count")
                        }
                    }
                }
                val offset = range.first*seconds
                val local = ChzzkSectionPlan.Window(window.startSeconds-offset, window.endSeconds-offset)
                val file = File(dir,"$i.mp4")
                progress((i*10000+9500)/windows.size, "$label · 원본 병합 및 시간 확인 중")
                val reference = cut.reference(inputs[0].absolutePath,local)
                cut.copy(inputs[0].absolutePath,inputs[1].absolutePath,local,file) {}
                cut.verify(reference,local,file)
                inputs.forEach { it.delete() }
                file
            }
        } finally {
            pool.shutdownNow()
            close()
            pool.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    override fun close() {
        closed = true
        open.forEach { runCatching { it.disconnect() } }
    }
}
