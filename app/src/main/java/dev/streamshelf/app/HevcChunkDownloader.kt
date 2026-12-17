package dev.streamshelf.app

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.ExoPlayerAssetLoader
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import java.util.Locale
import androidx.media3.transformer.ProgressHolder

/**
 * Network MP4 -> up to 3-minute HEVC batches -> stream-copy concatenation.
 * Bounded network buffers; no complete H264 original on disk.
 * Preserves complete previous one-minute checkpoints and new three-minute batches.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class HevcChunkDownloader(
    private val context: Context,
    private val canceled: AtomicBoolean,
    private val fast: Boolean = false
) {
    private val codecLabel get() = if (fast) "H.264" else "H.265"
    private val outputMime get() = if (fast) FastCompression.MIME else MimeTypes.VIDEO_H265
    private var outputHeight = 0
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active: Transformer? = null
    @Volatile private var mux: Process? = null
    private val stopped = AtomicBoolean(false)

    private data class EncodingStats(
        val wallMs: Long,
        val firstProgressMs: Long?,
        val encoder: String?,
        val frames: Int,
        val outputBytes: Long
    )

    fun cancel() {
        stopped.set(true)
        main.post { active?.cancel() }
        mux?.destroy()
    }

    fun download(
        url: String, quality: Int, selection: ChzzkVodResolver.Selection,
        durationSeconds: Double, folder: File, sourceFile: File? = null,
        remoteSource: DataSource.Factory? = null, requireAudio: Boolean = false,
        remoteBufferBytes: (() -> Long)? = null,
        remoteBufferSlots: (() -> List<Pair<Long, Long>>)? = null,
        onGroupCommitted: ((Long) -> Unit)? = null,
        canReencodeInvalid: ((Long, Long) -> Boolean)? = null,
        onInputRetry: (() -> Unit)? = null,
        requireDurableOutput: Boolean = false,
        progress: (Int, Int, String) -> Unit
    ): File {
        if (selection.variant.transport != ChzzkVodResolver.Transport.MP4)
            throw IOException("$codecLabel 압축은 지원되는 영상에서만 사용할 수 있습니다.")
        if (!durationSeconds.isFinite() || durationSeconds <= 0)
            throw IOException("영상 길이를 확인할 수 없습니다.")
        val totalMs = (durationSeconds * 1000).toLong()
        val requested = WorkSessionInfo.current?.outputHeight ?: 0
        outputHeight = if (requested > 0 && requested < selection.variant.height) requested else 0
        val sourceBitrate = if (fast) FastCompression.bitrate(selection.variant.bandwidth, selection.variant.height)
            else HevcChunkPlan.targetBitrate(selection.variant.bandwidth, selection.variant.height)
        val bitrate = if (outputHeight == 0) sourceBitrate else
            (sourceBitrate * (outputHeight.toDouble() / selection.variant.height).let { it * it }).toInt().coerceAtLeast(500_000)
        val resultHeight = if (outputHeight == 0) selection.variant.height else outputHeight
        HevcDiagnosticReport.begin(context, selection.variant.height, bitrate, codecLabel)
        if (!MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c ->
                c.isEncoder && (!fast || FastCompression.hardware(c)) && c.supportedTypes.any { it.equals(outputMime, true) }
            }) throw IOException("$codecLabel 인코더를 사용할 수 없습니다.")
        folder.mkdirs()
        val session = File(folder, ".chzzk-hevc-${selection.videoNo}-${selection.variant.height}${if (fast) "-h264" else ""}${if (outputHeight > 0) "-out$outputHeight" else ""}")
        if (!session.exists() && !session.mkdirs())
            throw IOException("압축 작업 디렉터리를 생성하지 못했습니다.")
        WorkSessionInfo.record(session)
        val checkpoint = File(session, "resume.json")
        // Existing 0.8.x one-minute checkpoints remain usable.
        val completedSingles = loadCheckpoint(checkpoint, selection, totalMs, bitrate)
        val completedBatches = loadBatches(checkpoint)
        val groups = HevcChunkPlan.exports(totalMs, completedSingles, completedBatches)
        val cleaned = MediaFiles.safeName(selection.title, 85, "치지직 영상")
        val base = "$cleaned-${selection.videoNo}-${resultHeight}p-${if (fast) "H264" else "H265"}"
        var target = File(folder, "$base.mp4")
        var suffix = 2
        while (target.exists()) target = File(folder, "$base-${suffix++}.mp4")
        val merged = File(session, "joined.part")
        var mediaUrl = sourceFile?.let { if (it is LinkedMedia) it.uri.toString() else Uri.fromFile(it).toString() } ?: selection.variant.url
        var lastRefresh = android.os.SystemClock.elapsedRealtime()
        var prefetch: ChzzkPrefetchSource.Factory? = null
        var localEncoder = "인코더 확인 중"

        fun status(precise: Int, detail: String) {
            val safe = precise.coerceIn(0, 9900)
            val display = String.format(Locale.US, "%.2f", safe / 100.0)
            progress(safe / 100, safe, "$display% · $detail")
        }

        fun createPrefetch(): ChzzkPrefetchSource.Factory? =
            try {
                ChzzkPrefetchSource.Factory(
                    mediaUrl, canceled, File(session, "source-buffer"), totalMs
                )
            } catch (e: IOException) {
                // Some CDN variants reject Range: keep streaming instead of failing.
                null
            }

        try {
            for ((groupNumber, group) in groups.withIndex()) {
                check()
                val part = File(session, group.filename())
                if (group.previouslyCompleted && part.length() >= 1024L &&
                    runCatching { verify(part, resultHeight, requireAudio,
                        if (onGroupCommitted != null) group.durationMs else null) }.isSuccess) {
                    val at = group.endMs * 9400L / totalMs
                    status(at.toInt(), "$codecLabel 재개 · 완료된 구간 ${groupNumber + 1}/${groups.size} 재사용")
                    onGroupCommitted?.invoke(group.endMs)
                    HevcDiagnosticReport.record(context,
                        "Batch ${groupNumber + 1}/${groups.size}: reused completed output (no performance data)")
                    continue
                }
                if (group.previouslyCompleted) {
                    if (onGroupCommitted != null && canReencodeInvalid?.invoke(group.startMs, group.endMs) != true)
                        throw IOException("이전에 압축한 구간을 검증하지 못했습니다. 저장된 구간은 보존했습니다.")
                    if (group.endExclusive == group.startIndex + 1 &&
                        group.filename().startsWith("segment-"))
                        completedSingles.remove(group.startIndex)
                    else completedBatches.remove(group.startIndex to group.endExclusive)
                }
                part.delete()
                // Three-minute HEVC output and source buffers can exhaust
                // storage after a successful first batch. Fail with a useful
                // message before MP4 muxing reports a generic error.
                val expectedBatchBytes = bitrate.toLong() * group.durationMs / 8_000L
                val minimumFree = expectedBatchBytes + 80L * 1024 * 1024
                if (session.usableSpace in 1 until minimumFree)
                    throw IOException(
                        "저장공간 부족: 다음 압축 구간에 약 " +
                            (minimumFree / (1024 * 1024)) +
                            "MiB 이상 필요합니다. 공간을 확보하고 같은 링크로 재개해 주세요.")
                val working = File(session, "working-${group.startIndex}.mp4")
                working.delete()
                if (sourceFile == null && remoteSource == null && android.os.SystemClock.elapsedRealtime() - lastRefresh > 600_000L) {
                    val latest = ChzzkVodResolver.resolve(url, quality) { check() }
                    if (latest.variant.height != selection.variant.height ||
                        latest.variant.transport != ChzzkVodResolver.Transport.MP4)
                        throw IOException("영상 화질 구성이 변경되어 압축을 재개할 수 없습니다.")
                    mediaUrl = latest.variant.url
                    lastRefresh = android.os.SystemClock.elapsedRealtime()
                    prefetch?.close()
                    prefetch = null
                }
                if (sourceFile == null && remoteSource == null && prefetch == null) prefetch = createPrefetch()
                val groupCaption = "묶음 ${groupNumber + 1}/${groups.size} " +
                    "(${group.startMs / 1000}~${group.endMs / 1000}초)"
                val startPercent = (group.startMs * 9400L / totalMs).toInt()
                status(startPercent, "$codecLabel 준비 · $groupCaption")

                fun encodeGroup(): EncodingStats {
                    return encode(mediaUrl, HevcChunkPlan.Window(
                        group.startIndex, group.startMs, group.endMs
                    ), working, bitrate, prefetch, remoteSource) { localPercent, seconds ->
                        val buffer = prefetch?.let {
                            bufferCaption(it.bufferedBytes(), it.capacityBytes())
                        } ?: remoteBufferBytes?.let {
                            bufferCaption(it(), 128L * 1024 * 1024)
                        } ?: if (sourceFile != null) " · 저장된 원본" else " · 순차 수신"
                        val encoderLabel = if (sourceFile != null) "$localEncoder · " else ""
                        val slots = prefetch?.bufferSlots() ?: remoteBufferSlots?.invoke().orEmpty()
                        val slotData = if (slots.isEmpty()) "" else " §버퍼:" +
                            slots.joinToString(";") { "${it.first},${it.second}" }
                        if (localPercent <= 0) {
                            status(startPercent,
                                "${encoderLabel}원본 탐색·인코더 준비 ${seconds}초 · $groupCaption$buffer$slotData")
                        } else {
                            val positionMs = group.startMs +
                                group.durationMs * localPercent / 100L
                            val precise = (positionMs * 9400L / totalMs).toInt()
                            val speed = if (seconds > 0L) String.format(
                                Locale.US, "%.2fx",
                                (group.durationMs * localPercent / 100.0) / (seconds * 1000.0)
                            ) else "측정 중"
                            status(precise,
                                "${encoderLabel}$codecLabel 변환 $localPercent% · 평균 $speed · $groupCaption$buffer$slotData")
                        }
                    }
                }
                val beforeNetwork = prefetch?.bytesReceived() ?: 0L
                val stats = try {
                    encodeGroup()
                } catch (first: Exception) {
                    HevcDiagnosticReport.record(context,
                        "Batch ${groupNumber + 1}: first attempt FAILED: " +
                            (first.localizedMessage ?: first.javaClass.simpleName).take(400))
                    check()
                    working.delete()
                    if (onInputRetry != null) {
                        onInputRetry()
                        working.delete()
                        encodeGroup()
                    } else {
                    if (sourceFile != null || remoteSource != null) throw first
                    val latest = ChzzkVodResolver.resolve(url, quality) { check() }
                    if (latest.variant.height != selection.variant.height ||
                        latest.variant.transport != ChzzkVodResolver.Transport.MP4) throw first
                    mediaUrl = latest.variant.url
                    lastRefresh = android.os.SystemClock.elapsedRealtime()
                    prefetch?.close()
                    prefetch = createPrefetch()
                    try {
                        encodeGroup()
                    } catch (second: Exception) {
                        HevcDiagnosticReport.record(context,
                            "Batch ${groupNumber + 1}: retry FAILED: " +
                                (second.localizedMessage ?: second.javaClass.simpleName).take(400))
                        throw second
                    }
                    }
                }
                val networkMiB = ((prefetch?.bytesReceived() ?: 0L) -
                    beforeNetwork).coerceAtLeast(0L) / (1024.0 * 1024.0)
                val encodingKind = HevcDiagnosticReport.encoderKind(stats.encoder)
                if (sourceFile != null) localEncoder = "인코더 $encodingKind · ${stats.encoder ?: "unknown"}"
                val fps = if (stats.wallMs > 0L)
                    String.format(Locale.US, "%.1f", stats.frames * 1000.0 / stats.wallMs)
                else "unknown"
                val durationLabel = String.format(Locale.US, "%.1fs", stats.wallMs / 1000.0)
                val startupLabel = stats.firstProgressMs?.let {
                    String.format(Locale.US, "%.1fs", it / 1000.0)
                } ?: "unavailable"
                val networkLabel = String.format(Locale.US, "%.1fMiB", networkMiB)
                val encoderName = stats.encoder ?: "not reported"
                HevcDiagnosticReport.record(context,
                    "Batch ${groupNumber + 1}/${groups.size} ${group.startMs / 1000}-${group.endMs / 1000}s: " +
                        "wall=$durationLabel, speed=${HevcDiagnosticReport.ratio(group.durationMs, stats.wallMs)}, " +
                        "first 1%=$startupLabel, frames=${stats.frames}, fps=$fps, " +
                        "encoder=$encoderName ($encodingKind), network=$networkLabel, " +
                        "output=${stats.outputBytes / (1024L * 1024L)}MiB")
                check()
                verify(working, resultHeight, requireAudio,
                    if (onGroupCommitted != null) group.durationMs else null)
                if (!working.renameTo(part)) throw IOException("압축 완료 구간 저장 실패")
                if (onGroupCommitted != null) java.io.RandomAccessFile(part, "rw").use { it.fd.sync() }
                if (group.endExclusive == group.startIndex + 1 &&
                    group.filename().startsWith("segment-"))
                    completedSingles.add(group.startIndex)
                else
                    completedBatches.add(group.startIndex to group.endExclusive)
                saveCheckpoint(checkpoint, selection, totalMs, bitrate,
                    completedSingles, completedBatches)
                onGroupCommitted?.invoke(group.endMs)
                status((group.endMs * 9400L / totalMs).toInt(),
                    "$codecLabel 완료 · ${HevcDiagnosticReport.ratio(group.durationMs, stats.wallMs)} · " +
                    "$encodingKind · ${stats.encoder ?: "unknown"} · $groupCaption")
                if (sourceFile != null && groupNumber < groups.lastIndex) {
                    // Let the encoder cool between local-file batches. The original stays intact.
                    val power = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                    val started = SystemClock.elapsedRealtime()
                    while (true) {
                        check()
                        val elapsed = SystemClock.elapsedRealtime() - started
                        val hot = android.os.Build.VERSION.SDK_INT >= 29 &&
                            power.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE
                        if (elapsed >= 5_000L && (!hot || elapsed >= 30_000L)) break
                        status((group.endMs * 9400L / totalMs).toInt(),
                            "인코더 $encodingKind · ${stats.encoder ?: "unknown"} · 발열 완화 대기 중")
                        Thread.sleep(1_000L)
                    }
                }
            }
            check()
            status(9500, "압축 구간 병합 중 · 완성본 크기만큼 임시 공간 필요")
            // Close background fetchers before deleting their temporary files.
            prefetch?.close()
            prefetch = null
            merged.delete()
            val parts = groups.map { File(session, it.filename()) }
            val joinedBytes = parts.sumOf { it.length() }
            if (session.usableSpace in 1 until joinedBytes + 16L * 1024 * 1024)
                throw IOException("병합할 저장공간이 부족합니다. 완성본 크기만큼 여유 공간이 필요합니다.")
            concatenate(session, parts, merged)
            check()
            verify(merged, resultHeight, requireAudio,
                if (requireDurableOutput || onGroupCommitted != null) totalMs else null)
            if (requireDurableOutput || onGroupCommitted != null)
                java.io.RandomAccessFile(merged, "rw").use { it.fd.sync() }
            if (!merged.renameTo(target)) throw IOException("완성된 MP4 저장 실패")
            if (requireDurableOutput || onGroupCommitted != null) runCatching {
                val fd = android.system.Os.open(folder.absolutePath, android.system.OsConstants.O_RDONLY, 0)
                try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
            }
            session.listFiles()?.forEach {
                if (it.isDirectory) it.deleteRecursively() else it.delete()
            }
            session.delete()
            HevcDiagnosticReport.record(context, "Completed: output saved successfully.")
            return target
        } finally {
            main.post { active?.cancel() }
            prefetch?.close()
            mux?.destroy()
            // Completed checkpoint files are playable directly from the library.
            merged.delete()
            session.listFiles()?.filter { it.name.startsWith("working-") }?.forEach { it.delete() }
        }
    }

    private fun bufferCaption(bytes: Long, capacity: Long): String = String.format(
        Locale.US, " · 임시 버퍼 %.1f/%.1f MiB", bytes / 1048576.0, capacity / 1048576.0)

    /**
     * ExoPlayer determines the required MP4 byte ranges; five fetch workers
     * prefetch bounded windows while one H.265 encoder works.
     * Servers without HTTP Range support retain ordinary sequential streaming.
     */
    private fun encode(
        url: String, clip: HevcChunkPlan.Window, output: File, bitrate: Int,
        prefetch: ChzzkPrefetchSource.Factory?, remoteSource: DataSource.Factory?,
        onProgress: (Int, Long) -> Unit
    ): EncodingStats {
        check()
        val factory: DataSource.Factory = remoteSource ?: prefetch ?: if (Uri.parse(url).scheme in listOf("file", "content"))
            DefaultDataSource.Factory(context) else DefaultHttpDataSource.Factory()
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val resultRef = AtomicReference<ExportResult?>()
        val latest = AtomicInteger(-1)
        val queryPending = AtomicBoolean(false)
        main.post {
            if (stopped.get() || canceled.get()) {
                done.countDown()
                return@post
            }
            try {
                val item = MediaItem.Builder().setUri(Uri.parse(url))
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(clip.startMs)
                            .setEndPositionMs(clip.endMs).build()
                    ).build()
                val encoderBuilder = DefaultEncoderFactory.Builder(context)
                    .setEnableFallback(false)
                    .setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder().setBitrate(bitrate).build()
                    )
                if (fast) FastCompression.configure(encoderBuilder)
                val encoder = encoderBuilder.build()
                val sourceFactory = DefaultMediaSourceFactory(factory)
                val decoder = DefaultDecoderFactory.Builder(context).build()
                val loader = ExoPlayerAssetLoader.Factory(
                    context, decoder, Clock.DEFAULT, sourceFactory)
                val transformer = Transformer.Builder(context)
                    // Remote MP4 seeking and codec startup can pause sample
                    // production. Media3's default muxer watchdog is too short
                    // for slow CDN responses; keep a bounded 2-minute timeout.
                    .setMaxDelayBetweenMuxerSamplesMs(120_000L)
                    .setVideoMimeType(outputMime)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setAssetLoaderFactory(loader)
                    .setEncoderFactory(encoder)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, result: ExportResult) {
                            resultRef.set(result)
                            active = null
                            done.countDown()
                        }
                        override fun onError(
                            composition: Composition, result: ExportResult,
                            exception: ExportException
                        ) {
                            failure.set(exception)
                            active = null
                            done.countDown()
                        }
                    }).build()
                active = transformer
                val edited = EditedMediaItem.Builder(item)
                FastCompression.configureEffects(edited, fast, outputHeight)
                transformer.start(edited.build(), output.absolutePath)
            } catch (e: Exception) {
                failure.set(e)
                active = null
                done.countDown()
            }
        }
        var previous = -1
        val startedAt = SystemClock.elapsedRealtime()
        var lastHeartbeat = -1L
        var firstPositiveMs: Long? = null
        // getProgress must run on the same application looper as Transformer.
        while (!done.await(500L, TimeUnit.MILLISECONDS)) {
            check()
            if (queryPending.compareAndSet(false, true)) {
                main.post {
                    try {
                        active?.let { transformer ->
                            val holder = ProgressHolder()
                            if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE)
                                latest.set(holder.progress.coerceIn(0, 99))
                        }
                    } catch (_: Exception) {
                        // Progress failures must never stop a valid export.
                    } finally {
                        queryPending.set(false)
                    }
                }
            }
            val percent = latest.get()
            val elapsedSeconds = (SystemClock.elapsedRealtime() - startedAt) / 1000L
            if (percent > 0 && firstPositiveMs == null)
                firstPositiveMs = SystemClock.elapsedRealtime() - startedAt
            if (percent >= 0 && percent != previous) {
                previous = percent
                onProgress(percent, elapsedSeconds)
            } else if (elapsedSeconds != lastHeartbeat &&
                elapsedSeconds % 2L == 0L) {
                lastHeartbeat = elapsedSeconds
                onProgress(percent, elapsedSeconds)
            }
        }
        check()
        failure.get()?.let { err ->
            Log.e("StreamShelf-HEVC", "Export failed: ${clip.startMs}-${clip.endMs}ms")
            throw IOException("$codecLabel 구간 인코딩 실패: ${exportErrorDetail(err)}", err)
        }
        if (output.length() < 1024L) throw IOException("$codecLabel 압축 결과가 비어 있습니다.")
        val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
        onProgress(100, elapsedMs / 1000L)
        val result = resultRef.get()
        if (fast && result?.videoEncoderName.isNullOrBlank())
            throw IOException("H.264 하드웨어 인코딩이 실행되지 않았습니다.")
        return EncodingStats(
            elapsedMs, firstPositiveMs,
            result?.videoEncoderName, result?.videoFrameCount ?: 0,
            output.length()
        )
    }

    /** Convert a generic Muxer error into a diagnosable cause + Media3 code. */
    private fun exportErrorDetail(error: Throwable): String {
        val code = (error as? ExportException)?.errorCode
        val root = generateSequence(error) { it.cause }.take(5).toList()
        val descriptions = root.mapNotNull { it.localizedMessage?.takeIf(String::isNotBlank) }
            .distinct()
        val causeText = descriptions.take(3).joinToString(" → ")
            .replace(Regex("https?://\\S+", RegexOption.IGNORE_CASE), "[영상 주소]").take(380)
        val hint = when (code) {
            ExportException.ERROR_CODE_MUXING_TIMEOUT ->
                "원격 버퍼링/코덱 처리 중 출력이 오래 멈췄습니다."
            ExportException.ERROR_CODE_MUXING_FAILED ->
                "MP4 출력 실패. 저장공간·코덱·타임스탬프를 점검해 주세요."
            else -> ""
        }
        return buildString {
            if (code != null) append("Media3 ${code} · ")
            append(causeText.ifBlank { error.javaClass.simpleName })
            if (hint.isNotBlank()) append(" · ").append(hint)
        }.take(470)
    }

    /** Reject silent H264 or resolution fallback. */
    private fun verify(file: File, height: Int, requireAudio: Boolean, expectedMs: Long? = null) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var hevc = false
            var audio = false
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    audio = audio || extractor.sampleTime >= 0
                    extractor.unselectTrack(i)
                }
                if (mime == outputMime) {
                    val h = minOf(fmt.getInteger(MediaFormat.KEY_WIDTH),
                        fmt.getInteger(MediaFormat.KEY_HEIGHT))
                    if (h != height) throw IOException("압축 과정에서 해상도가 변경됐습니다.")
                    extractor.selectTrack(i)
                    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    hevc = extractor.sampleTime >= 0
                    extractor.unselectTrack(i)
                    if (expectedMs != null) {
                        val actualMs = if (fmt.containsKey(MediaFormat.KEY_DURATION))
                            fmt.getLong(MediaFormat.KEY_DURATION) / 1000L else 0L
                        if (actualMs <= 0 || kotlin.math.abs(actualMs - expectedMs) > maxOf(5_000L, expectedMs / 20))
                            throw IOException("압축 구간의 재생시간을 검증하지 못했습니다.")
                    }
                }
            }
            if (!hevc) throw IOException("출력 영상이 $codecLabel 형식이 아닙니다.")
            if (requireAudio && !audio) throw IOException("압축 결과에 소리가 없습니다.")
        } finally { extractor.release() }
    }

    private fun concatenate(dir: File, parts: List<File>, output: File) {
        val ffmpeg = FfmpegRuntime.prepare(context)
        if (!ffmpeg.isFile) throw IOException("병합할 FFmpeg가 없습니다.")
        val list = File(dir, "concat.txt")
        list.writeText(parts.joinToString("\n", postfix = "\n") {
            if (!it.isFile) throw IOException("압축 구간이 누락됐습니다: ${it.name}")
            "file '${it.name}'"
        })
        val libs = FfmpegRuntime.libraryPath(context, includeAria = true)
        val argv = listOf(ffmpeg.absolutePath, "-hide_banner", "-loglevel", "error",
            "-nostdin", "-y", "-f", "concat", "-safe", "0",
            "-i", list.absolutePath, "-map", "0:v:0", "-map", "0:a?",
            "-c", "copy", "-avoid_negative_ts", "make_zero",
            "-movflags", "+faststart", "-f", "mp4", output.absolutePath)
        val process = ProcessBuilder(argv).redirectErrorStream(true).apply {
            environment()["LD_LIBRARY_PATH"] = libs
            environment()["TMPDIR"] = context.cacheDir.absolutePath
        }.start()
        mux = process
        val log = StringBuilder()
        val logger = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine {
                    if (log.length < 2000) log.append(it.take(160)).append('\n')
                }
            }
        }
        logger.start()
        try {
            while (process.isAlive) {
                check()
                Thread.sleep(300)
            }
            logger.join(2000)
            if (process.exitValue() != 0)
                throw IOException("MP4 병합 실패: ${log.takeLast(400)}")
        } finally {
            mux = null
            process.destroy()
            list.delete()
        }
    }

    private fun loadCheckpoint(
        file: File, selection: ChzzkVodResolver.Selection, duration: Long, bitrate: Int
    ): MutableSet<Int> {
        if (!file.isFile) return mutableSetOf()
        val json = JSONObject(file.readText())
        if (json.optInt("version") != 1 || json.optString("video") != selection.videoNo ||
            json.optInt("height") != selection.variant.height ||
            json.optLong("duration") != duration || json.optInt("bitrate") != bitrate)
            throw IOException("이전 압축 기록의 영상 설정이 현재 선택과 다릅니다.")
        val list = json.optJSONArray("done") ?: JSONArray()
        return (0 until list.length()).map { list.optInt(it, -1) }
            .filter { it >= 0 }.toMutableSet()
    }

    private fun saveCheckpoint(
        file: File, selection: ChzzkVodResolver.Selection,
        duration: Long, bitrate: Int, completed: Set<Int>,
        batches: Set<Pair<Int, Int>>
    ) {
        val json = JSONObject().put("version", 1)
            .put("video", selection.videoNo).put("height", selection.variant.height)
            .put("title", selection.title)
            .put("duration", duration).put("bitrate", bitrate)
            .put("done", JSONArray(completed.sorted()))
            .put("batches", JSONArray().apply {
                batches.sortedWith(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
                    .forEach { (start, end) -> put(JSONArray().put(start).put(end)) }
            })
        val temporary = File(file.parentFile, "resume.json.tmp")
        temporary.outputStream().use { stream ->
            stream.write(json.toString().toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        if (!temporary.renameTo(file)) throw IOException("압축 이어받기 기록 저장 실패")
        runCatching {
            val fd = android.system.Os.open(file.parentFile!!.absolutePath, android.system.OsConstants.O_RDONLY, 0)
            try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
        }
    }

    private fun loadBatches(file: File): MutableSet<Pair<Int, Int>> {
        if (!file.isFile) return mutableSetOf()
        val json = JSONObject(file.readText())
        val batches = json.optJSONArray("batches") ?: return mutableSetOf()
        return (0 until batches.length()).mapNotNull { i ->
            val value = batches.optJSONArray(i) ?: return@mapNotNull null
            if (value.length() != 2) return@mapNotNull null
            val first = value.optInt(0, -1)
            val after = value.optInt(1, -1)
            if (first < 0 || after <= first || after - first > HevcChunkPlan.EXPORT_BATCH_MINUTES)
                return@mapNotNull null
            first to after
        }.toMutableSet()
    }


    private fun check() {
        if (stopped.get() || canceled.get() || Thread.currentThread().isInterrupted)
            throw InterruptedException("압축 중단됨. 완료한 구간은 보관했습니다.")
    }
}
