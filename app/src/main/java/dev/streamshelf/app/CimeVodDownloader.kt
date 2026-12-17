package dev.streamshelf.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Public non-DRM CI.ME HLS downloader; no account cookies or login bypass. */
class CimeVodDownloader(private val context: Context, private val canceled: AtomicBoolean) {
    data class Catalog(
        val title: String, val id: String, val height: Int,
        val playlist: CimeHls.Playlist?, val directUrl: String?, val bytes: Long?,
        val mediaUrl: String? = null
    )
    data class OfflineCompression(val selection: ChzzkVodResolver.Selection,
                                  val directory: File, val durations: List<Double>)
    @Volatile var offlineCompression: OfflineCompression? = null
        private set
    private val http = Http()
    @Volatile private var transcoder: Process? = null
    @Volatile private var compressionBuffer: CimeCompressionBuffer? = null
    @Volatile var partialVideoSaved = false
    @Volatile var partialSaveError: String? = null
        private set

    fun cancel() {
        compressionBuffer?.cancel()
        http.cancel()
        transcoder?.destroy()
    }

    fun preview(url: String, quality: Int): String {
        val catalog = resolve(url, quality)
        val size = catalog.bytes?.let { MediaFiles.readableSize(it) } ?: "정보 없음"
        val qualityLabel = if (catalog.height > 0) "${catalog.height}p" else "원본"
        return "씨미 $qualityLabel · 예상 용량: $size"
    }

    fun download(
        url: String, quality: Int, folder: File, sections: List<String>, fullCompressionMode: Int? = null,
        onTitle: (String) -> Unit, onProgress: (Int, Int, String) -> Unit
    ): File {
        checkCanceled()
        val catalog = resolve(url, quality)
        checkCanceled()
        onTitle(catalog.title)
        folder.mkdirs()
        val clean = MediaFiles.safeName(catalog.title, 90, "씨미 영상")
        val basename = "$clean-${catalog.id}" + if (catalog.height > 0) "-${catalog.height}p" else ""
        if (sections.isNotEmpty()) {
            return try { downloadSections(catalog, sections, folder, basename, onProgress) }
            finally { cancel() }
        }
        var target = File(folder, "$basename.mp4")
        var suffix = 2
        while (target.exists()) {
            target = File(folder, "$basename-$suffix.mp4")
            suffix++
        }
        val raw = File.createTempFile(".cime-", ".part", folder)
        var resumeDir: File? = null
        var completeBytes = 0L
        var completedParts = 0
        var previousPrefix: CimePrefixStore.Prefix? = null
        val partLengths = mutableListOf<Long>()
        var canIndex = true
        var processed: File? = null
        try {
            if (catalog.directUrl != null) {
                raw.outputStream().buffered().use { output ->
                    transfer(catalog.directUrl, output) { transferred ->
                        val precise = catalog.bytes?.takeIf { it > 0 }?.let {
                            (transferred.toDouble() * 10_000 / it).toInt()
                                .coerceIn(0, 9_999)
                        } ?: 0
                        onProgress(precise / 100, precise,
                            "씨미 수신 중 · ${MediaFiles.readableSize(transferred)}")
                    }
                }
                checkCanceled()
                if (raw.length() < 1024 || !raw.renameTo(target))
                    error("씨미 MP4 파일 저장에 실패했습니다.")
                return target
            }
            val playlist = catalog.playlist ?: error("HLS 재생목록이 없습니다.")
            val numberOfSegments = playlist.segments.size
            if (numberOfSegments > 100_000) error("영상 조각이 너무 많습니다.")
            val parts = listOfNotNull(playlist.initialization) + playlist.segments.map { it.uri }
            resumeDir = resumeDirectory(folder, url, catalog, parts)
            previousPrefix = try {
                CimePrefixStore.load(resumeDir, folder, parts.size)
            } catch (_: CimePrefixStore.MissingPrefix) {
                CimePrefixStore.setAsideMissingPrefix(resumeDir)
                onProgress(0, 0, "기존 미완성 영상이 없거나 변경되어 필요한 조각을 다시 받습니다.")
                null
            }
            if (previousPrefix == null) {
                return downloadSegmented(playlist, parts, resumeDir, folder, target, catalog, fullCompressionMode, onProgress)
            }
            CimePrefixStore.copyTo(previousPrefix, raw)
            completedParts = previousPrefix.count
            completeBytes = previousPrefix.bytes
            partLengths.addAll(previousPrefix.lengths)
            canIndex = partLengths.size == completedParts
            val existingParts = completedParts
            val existingBytes = completeBytes
            var lastIndexBytes = completeBytes
            val total = existingBytes + java.io.FileOutputStream(raw, existingParts > 0).buffered().use { output ->
                val initializationCount = if (playlist.initialization == null) 0 else 1
                CimeParallelTransfer.copy(parts.drop(existingParts), folder, output,
                    transfer = { segment, partOutput -> transfer(segment, partOutput) { } },
                    checkCanceled = ::checkCanceled,
                    abort = http::cancel, cacheDir = resumeDir, indexOffset = existingParts) { partCount, received ->
                    val completed = (existingParts + partCount - initializationCount).coerceIn(0, numberOfSegments)
                    output.flush()
                    val end = raw.length()
                    if (canIndex) {
                        val length = end - lastIndexBytes
                        if (length > 0) partLengths.add(length) else canIndex = false
                    }
                    lastIndexBytes = end
                    if (completed > 0) {
                        completeBytes = end
                        completedParts = existingParts + partCount
                    }
                    val precise = (completed * 9500.0 / numberOfSegments)
                        .toInt().coerceIn(0, 9500)
                    onProgress(precise / 100, precise,
                        "씨미 ${catalog.height}p · 최대 5개 병렬 · $completed/$numberOfSegments 조각 · ${MediaFiles.readableSize(existingBytes + received)}")
                }
            }
            checkCanceled()
            if (total < 1024L) error("씨미 영상 데이터가 비어 있습니다.")
            onProgress(96, 9600, "영상과 소리를 MP4로 정리하는 중...")
            processed = File.createTempFile(".cime-ready-", ".mp4", folder)
            remux(raw, processed)
            checkCanceled()
            if (processed.length() < 1024 || !processed.renameTo(target))
                error("씨미 MP4 병합 결과를 저장하지 못했습니다.")
            resumeDir?.deleteRecursively()
            CimePrefixStore.removeOld(previousPrefix)
            return target
        } finally {
            if (canceled.get() && resumeDir != null && completeBytes >= 1024L) {
                // The writer may have stopped midway through the next segment.
                // Only the complete prefix is safe to remux for playback.
                val wasInterrupted = Thread.interrupted()
                try {
                    java.io.RandomAccessFile(raw, "rw").use {
                        it.setLength(completeBytes)
                        it.fd.sync()
                    }
                    run {
                        val extractor = MediaExtractor()
                        try {
                            extractor.setDataSource(raw.absolutePath)
                            val video = (0 until extractor.trackCount).firstOrNull {
                                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                            } ?: throw IllegalStateException("미완성 영상 트랙이 없습니다.")
                            extractor.selectTrack(video)
                            if (extractor.sampleTime < 0) throw IllegalStateException("미완성 영상 프레임이 없습니다.")
                        } finally { extractor.release() }
                        var output = File(folder, "$basename-미완성.mp4")
                        var number = 2
                        while (output.exists()) output = File(folder, "$basename-미완성-${number++}.mp4")
                        if (!raw.renameTo(output)) throw IllegalStateException("미완성 영상 저장 실패")
                        val durations = if (canIndex && completedParts > 1)
                            catalog.playlist!!.segments.take(completedParts - 1).map { it.duration } else emptyList()
                        CimePrefixStore.save(resumeDir, output, completedParts, previousPrefix,
                            if (canIndex) partLengths else emptyList(), durations)
                        partialVideoSaved = true
                    }
                } catch (error: Exception) {
                    // Keep the resumable segments even if a playable preview cannot be made.
                    partialSaveError = error.localizedMessage ?: "알 수 없는 오류"
                } finally {
                    if (wasInterrupted) Thread.currentThread().interrupt()
                }
            }
            cancel()
            raw.delete()
            processed?.delete()
        }
    }

    private fun downloadSegmented(
        playlist: CimeHls.Playlist, parts: List<String>, dir: File, folder: File, target: File,
        catalog: Catalog, fullCompressionMode: Int?, onProgress: (Int, Int, String) -> Unit
    ): File {
        val durations = playlist.segments.map { it.duration }
        CimeSegmentStore.restoreHeld(dir)
        CimeSegmentStore.saveTitle(dir, catalog.title)
        fun prepareOffline(manifest: File) {
            val bandwidth = catalog.bytes?.let { (it.toDouble() * 8 / playlist.durationSeconds).toLong() }
            val variant = ChzzkVodResolver.Variant(catalog.height, Uri.fromFile(manifest).toString(),
                bandwidth, ChzzkVodResolver.Transport.MP4)
            val key = dir.name.removePrefix(".cime-resume-").take(24)
            val selection = ChzzkVodResolver.Selection(catalog.title, "cime-full-$key", variant,
                catalog.bytes, false, listOf(catalog.height), playlist.durationSeconds)
            offlineCompression = OfflineCompression(selection, dir, durations)
        }
        val existingManifest = File(dir, CimeSegmentStore.PLAYLIST)
        if (fullCompressionMode != null && CimeSegmentStore.compressionMode(dir) == fullCompressionMode && existingManifest.isFile) {
            checkCanceled()
            prepareOffline(existingManifest)
            onProgress(95, 9500, "다운로드한 원본과 압축 기록을 확인했어요.")
            return existingManifest
        }
        val protectExistingManifest = CimeSegmentStore.compressionMode(dir) != null
        parts.indices.forEach { index ->
            val old = File(dir, "segment-${index.toString().padStart(6, '0')}")
            val current = File(dir, CimeSegmentStore.partName(index))
            if (old.isFile && !current.exists() && !old.renameTo(current))
                throw java.io.IOException("기존 씨미 조각을 이어받기 저장소로 옮기지 못했습니다.")
        }
        var completed = parts.indices.takeWhile { File(dir, CimeSegmentStore.partName(it)).let { part -> part.isFile && part.length() > 0 } }.count()
        if (completed > 1 && !protectExistingManifest) CimeSegmentStore.publish(dir, durations, completed)
        var lastPublished = 0L
        var finished = false
        var processed: File? = null
        try {
            CimeParallelTransfer.copy(parts, folder, null,
                transfer = { segment, output -> transfer(segment, output) { } },
                checkCanceled = ::checkCanceled, abort = http::cancel, cacheDir = dir, cacheSuffix = ".m4s") { count, received ->
                completed = maxOf(completed, count)
                val segmentCount = (completed - 1).coerceIn(0, durations.size)
                val now = android.os.SystemClock.elapsedRealtime()
                if (!protectExistingManifest && segmentCount > 0 && (lastPublished == 0L || now - lastPublished >= 3_000L)) {
                    CimeSegmentStore.publish(dir, durations, completed)
                    lastPublished = now
                }
                val precise = (segmentCount * 9500.0 / durations.size).toInt().coerceIn(0, 9500)
                onProgress(precise / 100, precise,
                    "씨미 ${catalog.height}p · 최대 5개 병렬 · $segmentCount/${durations.size} 조각 · ${MediaFiles.readableSize(received)}")
            }
            checkCanceled()
            val manifest = CimeSegmentStore.publish(dir, durations, completed)
                ?: error("씨미 영상 조각이 없습니다.")
            if (fullCompressionMode != null) {
                CimeSegmentStore.markCompression(dir, fullCompressionMode)
                prepareOffline(manifest)
                finished = true
                return manifest
            }
            onProgress(96, 9600, "영상과 소리를 MP4로 정리하는 중...")
            processed = File.createTempFile(".cime-ready-", ".mp4", folder)
            remux(manifest, processed)
            checkCanceled()
            if (processed.length() < 1024 || !processed.renameTo(target))
                error("씨미 MP4 병합 결과를 저장하지 못했습니다.")
            finished = true
            dir.deleteRecursively()
            return target
        } finally {
            if (!finished) {
                if (!protectExistingManifest) runCatching { CimeSegmentStore.publish(dir, durations, completed) }
                partialVideoSaved = File(dir, CimeSegmentStore.PLAYLIST).isFile
            }
            processed?.delete()
        }
    }

    private fun resumeDirectory(folder: File, url: String, catalog: Catalog, parts: List<String>): File {
        val key = resumeKey(url, catalog, parts)
        val dir = File(folder, ".cime-resume-$key")
        if (!dir.isDirectory && !dir.mkdirs()) error("씨미 이어받기 저장소를 만들지 못했습니다.")
        WorkSessionInfo.record(dir)
        return dir
    }

    private fun resumeKey(url: String, catalog: Catalog, parts: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            digest.update(':'.code.toByte())
            digest.update(bytes)
        }
        val link = PlatformRouter.cimeMediaLink(url) ?: error("씨미 주소가 올바르지 않습니다.")
        add(link.kind)
        add(link.id.toString())
        add(catalog.height.toString())
        for (part in parts) {
            val uri = URI(part)
            add(uri.scheme.orEmpty())
            add(uri.host.orEmpty())
            add(uri.port.toString())
            add(uri.rawPath.orEmpty())
            // Ignore only CloudFront credentials; other query parameters may identify content.
            val signatureNames = setOf("policy", "signature", "expires", "key-pair-id", "hash-algorithm")
            val query = uri.rawQuery.orEmpty().split('&').filter { entry ->
                entry.isNotEmpty() && entry.substringBefore('=').lowercase(Locale.ROOT) !in signatureNames
            }.joinToString("&")
            add(query)
        }
        catalog.playlist?.segments?.forEach { add(it.duration.toString()) }
        return digest.digest().hexKey()
    }

    private fun downloadSections(
        catalog: Catalog, sections: List<String>, folder: File, basename: String,
        onProgress: (Int, Int, String) -> Unit
    ): File {
        val playlist = catalog.playlist
        val direct = catalog.directUrl
        val source = if (direct != null) File.createTempFile(".cime-", ".mp4", folder) else null
        try {
            if (source != null && direct != null) {
                onProgress(0, 0, "씨미 MP4 전체 수신 후 지정 구간을 추출합니다.")
                source.outputStream().buffered().use { output ->
                    transfer(direct, output) { received ->
                        val precise = catalog.bytes?.takeIf { it > 0 }?.let {
                            (received.toDouble() * 8000 / it).toInt().coerceIn(0, 8000)
                        } ?: 0
                        onProgress(precise / 100, precise, "씨미 MP4 수신 중 · ${MediaFiles.readableSize(received)}")
                    }
                }
            }
            val duration = if (playlist != null) playlist.durationSeconds else {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(source!!.absolutePath)
                    (0 until extractor.trackCount).mapNotNull { index ->
                        val format = extractor.getTrackFormat(index)
                        if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else null
                    }.maxOrNull()?.div(1_000_000.0) ?: error("씨미 영상 길이를 확인하지 못했습니다.")
                } finally { extractor.release() }
            }
            val windows = ChzzkSectionPlan.parseAll(sections, duration)
            if (playlist != null && playlist.segments.size > 100_000) error("영상 조각이 너무 많습니다.")
            var last: File? = null
            windows.forEachIndexed { index, window ->
                checkCanceled()
                val start = TimeRanges.format(window.startSeconds).replace(':', '-')
                val end = TimeRanges.format(window.endSeconds).replace(':', '-')
                val name = "$basename-$start-$end"
                var target = File(folder, "$name.mp4")
                var suffix = 2
                while (target.exists()) target = File(folder, "$name-${suffix++}.mp4")
                val raw = if (playlist != null) File.createTempFile(".cime-", ".part", folder) else source!!
                var ready: File? = null
                try {
                    var offset = window.startSeconds.toDouble()
                    if (playlist != null) {
                        var position = 0.0
                        var firstStart = -1.0
                        val selected = playlist.segments.filter { segment ->
                            val segmentStart = position
                            position += segment.duration
                            val include = position > window.startSeconds && segmentStart < window.endSeconds
                            if (include && firstStart < 0) firstStart = segmentStart
                            include
                        }
                        if (selected.isEmpty()) error("선택한 구간에 영상 조각이 없습니다.")
                        offset -= firstStart
                        val initCount = if (playlist.initialization == null) 0 else 1
                        val parts = listOfNotNull(playlist.initialization) + selected.map { it.uri }
                        val total = raw.outputStream().buffered().use { output ->
                            CimeParallelTransfer.copy(parts, folder, output,
                                transfer = { segment, partOutput -> transfer(segment, partOutput) { } },
                                checkCanceled = ::checkCanceled, abort = http::cancel) { count, received ->
                                val completed = (count - initCount).coerceIn(0, selected.size)
                                val local = completed * 9500 / selected.size
                                val precise = ((index * 10000L + local) / windows.size).toInt().coerceIn(0, 9999)
                                onProgress(precise / 100, precise,
                                    "씨미 구간 ${index + 1}/${windows.size} · 최대 5개 병렬 · $completed/${selected.size} 조각 · ${MediaFiles.readableSize(received)}")
                            }
                        }
                        if (total < 1024) error("씨미 영상 데이터가 비어 있습니다.")
                    }
                    val precise = if (playlist != null) ((index * 10000L + 9600) / windows.size).toInt()
                        else 8000 + index * 1900 / windows.size
                    onProgress(precise / 100, precise, "씨미 구간 ${index + 1}/${windows.size} MP4 저장 중...")
                    ready = File.createTempFile(".cime-ready-", ".mp4", folder)
                    remux(raw, ready, offset, window.durationSeconds.toDouble())
                    checkCanceled()
                    if (ready.length() < 1024 || !ready.renameTo(target)) error("씨미 구간 MP4 저장에 실패했습니다.")
                    last = target
                } finally {
                    if (playlist != null) raw.delete()
                    ready?.delete()
                }
            }
            return last ?: error("저장할 구간이 없습니다.")
        } finally { source?.delete() }
    }

    private fun resolve(url: String, quality: Int): Catalog {
        val link = PlatformRouter.cimeMediaLink(url)
            ?: throw IllegalArgumentException("씨미 개별 VOD/클립 주소를 입력해 주세요.")
        http.signPlaybackCookie(link)
        checkCanceled()
        val endpoint = if (link.kind == "VIDEO") "videos" else "clips"
        val json = JSONObject(http.text("https://ci.me/api/app/$endpoint/${link.id}"))
        val data = json.optJSONObject("data")
        if (json.optInt("code", -1) != 200 || data == null)
            error("씨미 영상 정보를 조회하지 못했습니다.")
        if (listOf("isPrivate", "isAdult", "isSubscriberOnly", "drm").any { data.optBoolean(it) })
            error("시청 권한이 제한된 영상은 지원하지 않습니다.")
        val title = data.optString("title").ifBlank { "씨미 영상 ${link.id}" }
        val playback = data.optJSONObject("playback")
            ?: error("씨미 재생 정보가 없습니다.")
        val stream = if (link.kind == "CLIP") playback.optString("url")
            else playback.optString("file").ifBlank {
                playback.optString("url").ifBlank { data.optString("playbackUrl") }
            }
        if (stream.isBlank()) error("다운로드 가능한 공개 영상 주소가 없습니다.")
        var current = safeUrl(stream)
        http.applySigningCookies(current)
        if (URI(current).path.endsWith(".mp4", ignoreCase = true)) {
            val length = http.length(current)
            return Catalog(title, link.id, 0, null, current, length)
        }
        var height = 0
        var bandwidth = 0L
        repeat(4) {
            checkCanceled()
            val playlistText = http.text(current)
            val variants = CimeHls.master(playlistText, current)
            if (variants.isEmpty()) {
                val media = CimeHls.media(playlistText, current)
                return Catalog(title, link.id, height, media, null,
                    CimeHls.estimateBytes(media, bandwidth), current)
            }
            val selected = CimeHls.choose(variants, quality)
                ?: error("선택한 화질 이하의 씨미 영상이 없습니다.")
            height = selected.height
            bandwidth = selected.bandwidth
            current = safeUrl(selected.uri)
        }
        error("씨미 재생목록이 너무 깊습니다.")
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    internal fun compressionSource(url: String, quality: Int): Pair<ChzzkVodResolver.Selection, DataSource.Factory> {
        val catalog = resolve(url, quality)
        val playlist = catalog.playlist ?: throw IllegalArgumentException(
            "이 씨미 영상 형식은 동시 구간 압축을 지원하지 않습니다. 전체 압축을 선택해 주세요.")
        val address = catalog.mediaUrl ?: error("씨미 재생목록 주소가 없습니다.")
        if (catalog.height <= 0) error("씨미 영상의 해상도를 확인하지 못했습니다.")
        val parts = listOfNotNull(playlist.initialization) + playlist.segments.map { it.uri }
        val key = "cime-" + resumeKey(url, catalog, parts).take(24)
        val duration = playlist.durationSeconds
        val bandwidth = catalog.bytes?.let { (it.toDouble() * 8 / duration).toLong() }
        val variant = ChzzkVodResolver.Variant(catalog.height, address, bandwidth, ChzzkVodResolver.Transport.MP4)
        val selection = ChzzkVodResolver.Selection(catalog.title, key, variant, catalog.bytes, false,
            listOf(catalog.height), duration)
        val buffer = CimeCompressionBuffer(context, playlist.segments.map { it.uri },
            DataSource.Factory { CimeMediaSource() })
        compressionBuffer = buffer
        return selection to buffer.sourceFactory()
    }

    internal fun compressionBufferBytes(): Long = compressionBuffer?.bufferedBytes() ?: 0L

    internal fun makeSeekablePreview(input: File, output: File) = remux(input, output, allowCanceled = true)
    internal fun compressionBufferSlots(): List<Pair<Long, Long>> = compressionBuffer?.bufferSlots().orEmpty()

    internal fun closeCompressionSource() {
        val buffer = compressionBuffer ?: return
        compressionBuffer = null
        // Transformer cancellation is posted to the main looper by the chunker.
        // Wait for that post before releasing its data source cache.
        val done = java.util.concurrent.CountDownLatch(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post { done.countDown() }
        val interrupted = Thread.interrupted()
        try {
            if (try { done.await(10, java.util.concurrent.TimeUnit.SECONDS) } catch (_: InterruptedException) { false }) {
                buffer.close()
            } else {
                buffer.cancel()
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private inner class CimeMediaSource : BaseDataSource(true) {
        private var connection: HttpURLConnection? = null
        private var input: java.io.InputStream? = null
        private var remaining = C.LENGTH_UNSET.toLong()
        private var started = false

        override fun open(spec: DataSpec): Long {
            transferInitializing(spec)
            checkCanceled()
            val range = if (spec.position > 0 || spec.length != C.LENGTH_UNSET.toLong()) {
                val end = if (spec.length == C.LENGTH_UNSET.toLong()) "" else {
                    if (spec.length <= 0 || spec.position > Long.MAX_VALUE - spec.length)
                        throw java.io.IOException("씨미 영상 범위가 올바르지 않습니다.")
                    (spec.position + spec.length - 1).toString()
                }
                "bytes=${spec.position}-$end"
            } else null
            val conn = http.open(spec.uri.toString(), range = range)
            connection = conn
            try {
                if (range != null && conn.responseCode != HttpURLConnection.HTTP_PARTIAL)
                    throw java.io.IOException("씨미 서버가 영상 범위 요청을 거부했습니다.")
                if (range != null) {
                    val header = conn.getHeaderField("Content-Range").orEmpty()
                    val match = Regex("^bytes (\\d+)-(\\d+)/(?:\\d+|\\*)$", RegexOption.IGNORE_CASE).matchEntire(header)
                    if (match?.groupValues?.get(1)?.toLongOrNull() != spec.position)
                        throw java.io.IOException("씨미 서버의 영상 범위 응답이 올바르지 않습니다.")
                }
                input = conn.inputStream
                val length = conn.getHeaderFieldLong("Content-Length", -1L)
                remaining = if (spec.length != C.LENGTH_UNSET.toLong()) spec.length
                    else if (length >= 0) length else C.LENGTH_UNSET.toLong()
                started = true
                transferStarted(spec)
                return remaining
            } catch (error: Exception) {
                http.close(conn)
                connection = null
                throw error
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            checkCanceled()
            val limit = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
            val count = input?.read(buffer, offset, limit) ?: C.RESULT_END_OF_INPUT
            if (count < 0) {
                if (remaining > 0) throw java.io.EOFException("씨미 영상 조각이 중간에 끊겼습니다.")
                return C.RESULT_END_OF_INPUT
            }
            if (remaining != C.LENGTH_UNSET.toLong()) remaining -= count
            bytesTransferred(count)
            return count
        }

        override fun getUri(): Uri? = connection?.url?.toString()?.let(Uri::parse)

        override fun close() {
            try { input?.close() } finally {
                input = null
                connection?.let { http.close(it) }
                connection = null
                if (started) { started = false; transferEnded() }
            }
        }
    }

    private fun transfer(url: String, output: OutputStream, progress: (Long) -> Unit): Long {
        checkCanceled()
        val conn = http.open(url)
        try {
            var received = 0L
            conn.inputStream.use { input ->
                val chunk = ByteArray(128 * 1024)
                while (true) {
                    checkCanceled()
                    val count = input.read(chunk)
                    if (count < 0) break
                    output.write(chunk, 0, count)
                    received += count
                    progress(received)
                }
            }
            checkCanceled()
            if (received <= 0) error("씨미 영상 조각이 비어 있습니다.")
            val length = conn.getHeaderFieldLong("Content-Length", -1)
            if (length > 0 && length != received)
                error("씨미 서버에서 영상 일부만 수신했습니다.")
            return received
        } finally {
            http.close(conn)
        }
    }

    internal fun extractAudio(source: File): File {
        checkCanceled()
        val folder = source.parentFile ?: error("오디오 저장 경로가 없습니다.")
        var target = File(folder, "${source.nameWithoutExtension}.m4a")
        var suffix = 2
        while (target.exists()) target = File(folder, "${source.nameWithoutExtension}-${suffix++}.m4a")
        val temp = File.createTempFile(".cime-audio-", ".m4a", folder)
        try {
            remux(source, temp, audioOnly = true)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(temp.absolutePath)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: error("추출한 오디오 트랙이 없습니다.")
                extractor.selectTrack(track)
                if (extractor.sampleTime < 0) error("추출한 오디오가 비어 있습니다.")
            } finally { extractor.release() }
            checkCanceled()
            if (!temp.renameTo(target)) error("오디오 파일을 저장하지 못했습니다.")
            if (!canceled.get()) source.delete()
            return target
        } finally { temp.delete() }
    }

    private fun remux(input: File, output: File, start: Double? = null, duration: Double? = null,
                      allowCanceled: Boolean = false, audioOnly: Boolean = false) {
        val binary = FfmpegRuntime.prepare(context)
        if (!binary.isFile) error("앱에 FFmpeg 실행 파일이 없습니다.")
        val libraries = FfmpegRuntime.libraryPath(context)
        val args = mutableListOf(binary.absolutePath, "-hide_banner", "-loglevel", "error",
            "-nostdin", "-y", "-fflags", "+genpts")
        if (input.extension.equals("m3u8", true))
            args += listOf("-protocol_whitelist", "file,crypto,data", "-allowed_extensions", "ALL")
        if (start != null) args += listOf("-ss", String.format(Locale.US, "%.3f", start))
        args += listOf("-i", input.absolutePath)
        if (duration != null) args += listOf("-t", String.format(Locale.US, "%.3f", duration))
        args += if (audioOnly) listOf("-map", "0:a:0", "-vn", "-c", "copy")
            else listOf("-map", "0:v:0", "-map", "0:a?", "-c", "copy")
        args += listOf(
            "-avoid_negative_ts", "make_zero", "-movflags", "+faststart", output.absolutePath)
        val builder = ProcessBuilder(args).redirectErrorStream(true)
        builder.environment().apply {
            put("LD_LIBRARY_PATH", libraries)
            put("TMPDIR", context.cacheDir.absolutePath)
            put("PATH", (get("PATH") ?: "") + ":" + context.applicationInfo.nativeLibraryDir)
        }
        val process = builder.start()
        transcoder = process
        try {
            val log = StringBuilder()
            process.inputStream.bufferedReader().use { reader ->
                reader.forEachLine { line ->
                    if (log.length < 4096) log.append(line.take(250)).append('\n')
                }
            }
            val exit = process.waitFor()
            if (!allowCanceled) checkCanceled()
            if (exit != 0) error("FFmpeg MP4 병합 실패($exit): ${log.takeLast(450)}")
        } finally {
            transcoder = null
            process.destroy()
        }
    }

    private fun checkCanceled() {
        if (canceled.get() || Thread.currentThread().isInterrupted)
            throw InterruptedException("씨미 다운로드 취소됨")
    }

    private fun safeUrl(value: String): String {
        val uri = runCatching { URI(value) }.getOrNull()
            ?: throw IllegalArgumentException("씨미 영상 주소가 잘못되었습니다.")
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() ||
            uri.userInfo != null || uri.port !in listOf(-1, 443))
            throw IllegalArgumentException("HTTPS 공개 영상 주소만 허용합니다.")
        val host = uri.host.lowercase(Locale.ROOT)
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".localhost") ||
            host.matches(Regex("[0-9.]+")) || host.contains(":"))
            throw IllegalArgumentException("비공개 네트워크 미디어 주소는 허용하지 않습니다.")
        return uri.toString()
    }

    /** Isolated session cookies, scoped by domain; never persists browser/account cookies. */
    private inner class Http {
        private val cookies = CookieManager(null, CookiePolicy.ACCEPT_ALL)
        private var signingCookies: List<String> = emptyList()
        private val connections = Collections.synchronizedSet(mutableSetOf<HttpURLConnection>())

        fun cancel() {
            val active = synchronized(connections) { connections.toList() }
            active.forEach { runCatching { it.disconnect() } }
        }

        fun close(conn: HttpURLConnection) {
            connections.remove(conn)
            conn.disconnect()
        }

        fun signPlaybackCookie(link: PlatformRouter.CimeLink) {
            synchronized(cookies) { cookies.cookieStore.removeAll() }
            signingCookies = emptyList()
            val json = JSONObject().put("type", link.kind)
                .put(if (link.kind == "VIDEO") "videoId" else "clipId", link.id).toString()
            try {
                val conn = open("https://ci.me/api/app/streams/sign-cookie", "POST", json)
                try {
                    conn.inputStream.use { it.readBytes() }
                    signingCookies = conn.headerFields.entries
                        .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                        .flatMap { it.value.orEmpty() }
                }
                finally { close(conn) }
            } catch (_: Exception) {
                // No bypass: an anonymously denied session is only usable if the public
                // metadata/media endpoints themselves accept subsequent requests.
            }
        }

        fun applySigningCookies(url: String) {
            try {
                val media = URI(url)
                if (media.host.equals("streaming.cf.ci.me", ignoreCase = true)) {
                    synchronized(cookies) {
                        CimeSignedCookieStore.install(
                            cookies, URI("https://ci.me/api/app/streams/sign-cookie"),
                            media, signingCookies
                        )
                    }
                }
            } finally {
                signingCookies = emptyList()
            }
        }

        fun length(url: String): Long? = runCatching {
            val conn = open(url, "HEAD")
            try { conn.getHeaderFieldLong("Content-Length", -1).takeIf { it > 0 } }
            finally { close(conn) }
        }.getOrNull()

        fun text(url: String): String {
            val conn = open(url)
            try {
                val body = ByteArrayOutputStream()
                conn.inputStream.use { stream ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        checkCanceled()
                        val count = stream.read(buffer)
                        if (count < 0) break
                        if (body.size() + count > 3 * 1024 * 1024)
                            error("씨미 재생정보 크기가 제한을 넘었습니다.")
                        body.write(buffer, 0, count)
                    }
                }
                return body.toString("UTF-8")
            } finally { close(conn) }
        }

        fun open(url: String, method: String = "GET", payload: String? = null,
                 range: String? = null): HttpURLConnection {
            var next = safeUrl(url)
            repeat(5) {
                checkCanceled()
                val uri = URI(next)
                val conn = URL(next).openConnection() as HttpURLConnection
                connections.add(conn)
                try {
                    checkCanceled()
                    conn.apply {
                        requestMethod = method
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "StreamShelf-CIME-Download-Probe/0.1 (public content only)")
                        setRequestProperty("Accept", "*/*")
                        if (range != null) setRequestProperty("Range", range)
                        synchronized(cookies) { cookies.get(uri, emptyMap()) }.forEach { (key, values) ->
                            if (key.equals("Cookie", ignoreCase = true))
                                setRequestProperty("Cookie", values.joinToString("; "))
                        }
                        if (payload != null) {
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json")
                            outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                        }
                    }
                    val status = conn.responseCode
                    synchronized(cookies) { cookies.put(uri, conn.headerFields) }
                    if (status in 300..399) {
                        val redirect = conn.getHeaderField("Location")
                        close(conn)
                        if (method != "GET" || redirect.isNullOrBlank())
                            error("씨미에서 예상하지 못한 리다이렉트가 발생했습니다.")
                        next = safeUrl(uri.resolve(redirect).toString())
                    } else {
                        if (status !in 200..299) error("씨미 서버 응답 HTTP $status")
                        return conn
                    }
                } catch (error: Throwable) {
                    close(conn)
                    throw error
                }
            }
            error("씨미 서버 리다이렉트가 너무 많습니다.")
        }
    }
}
