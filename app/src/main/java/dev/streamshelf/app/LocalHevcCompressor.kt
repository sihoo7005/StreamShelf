package dev.streamshelf.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Compresses a completed local download while preserving the original. */
@androidx.annotation.OptIn(UnstableApi::class)
class LocalHevcCompressor(private val context: Context, private val canceled: AtomicBoolean,
                          private val fast: Boolean = false) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active: Transformer? = null
    @Volatile private var waiting: CountDownLatch? = null

    fun cancel() {
        main.post { active?.cancel(); waiting?.countDown() }
    }

    fun compress(input: File, progress: (Int) -> Unit): File {
        val source = videoInfo(input)
        val bitrate = if (fast) FastCompression.bitrate(source.bitrate, minOf(source.width, source.height))
            else HevcChunkPlan.targetBitrate(source.bitrate, minOf(source.width, source.height))
        val codec = if (fast) "H264" else "H265"
        val mime = if (fast) FastCompression.MIME else MimeTypes.VIDEO_H265
        var target = File(input.parentFile, "${input.nameWithoutExtension}-$codec.mp4")
        var suffix = 2
        while (target.exists()) target = File(input.parentFile, "${input.nameWithoutExtension}-$codec-${suffix++}.mp4")
        val temp = File.createTempFile(".hevc-output-", ".mp4", input.parentFile)
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val resultRef = AtomicReference<ExportResult?>()
        waiting = done
        try {
            if (canceled.get()) throw InterruptedException("압축 취소됨")
            main.post {
                if (canceled.get()) {
                    done.countDown()
                } else try {
                    val encoderBuilder = DefaultEncoderFactory.Builder(context)
                        .setEnableFallback(false)
                        .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                    if (fast) FastCompression.configure(encoderBuilder)
                    val encoder = encoderBuilder.build()
                    val transformer = Transformer.Builder(context)
                        .setVideoMimeType(mime)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoder)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, result: ExportResult) {
                                resultRef.set(result)
                                active = null
                                done.countDown()
                            }
                            override fun onError(composition: Composition, result: ExportResult, exception: ExportException) {
                                failure.set(exception)
                                active = null
                                done.countDown()
                            }
                        }).build()
                    active = transformer
                    val edited = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
                    if (fast) FastCompression.forceEncode(edited)
                    transformer.start(edited.build(), temp.absolutePath)
                } catch (error: Exception) {
                    failure.set(error)
                    active = null
                    done.countDown()
                }
            }
            val pending = AtomicBoolean(false)
            while (!done.await(500, TimeUnit.MILLISECONDS)) {
                if (canceled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("압축 취소됨")
                if (pending.compareAndSet(false, true)) main.post {
                    try {
                        active?.let {
                            val holder = ProgressHolder()
                            if (it.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE)
                                progress(holder.progress.coerceIn(0, 99))
                        }
                    } finally { pending.set(false) }
                }
            }
            if (canceled.get()) throw InterruptedException("압축 취소됨")
            failure.get()?.let { throw IOException("$codec 압축 실패: ${it.localizedMessage}", it) }
            if (fast && resultRef.get()?.videoEncoderName.isNullOrBlank())
                throw IOException("H.264 하드웨어 인코딩이 실행되지 않았습니다.")
            val result = videoInfo(temp)
            if (result.mime != mime ||
                setOf(result.width, result.height) != setOf(source.width, source.height) ||
                source.hasAudio && !result.hasAudio ||
                source.durationUs > 0 && result.durationUs > 0 &&
                kotlin.math.abs(source.durationUs - result.durationUs) > maxOf(2_000_000L, source.durationUs / 100))
                throw IOException("압축 결과의 영상 정보가 원본과 다릅니다.")
            if (!temp.renameTo(target)) throw IOException("압축 파일을 저장하지 못했습니다.")
            return target
        } finally {
            waiting = null
            main.post { active?.cancel(); active = null }
            temp.delete()
        }
    }

    internal data class VideoInfo(val mime: String, val width: Int, val height: Int,
        val durationUs: Long, val bitrate: Long?, val hasAudio: Boolean)

    internal fun videoInfo(file: File): VideoInfo {
        if (file !is LinkedMedia && (!file.isFile || file.length() < 1024)) throw IOException("영상 파일이 비어 있습니다.")
        val extractor = MediaExtractor()
        try {
            if (file is LinkedMedia) extractor.setDataSource(context, file.uri, null) else extractor.setDataSource(file.absolutePath)
            var video: MediaFormat? = null
            var videoIndex = -1
            var hasAudio = false
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && video == null) { video = format; videoIndex = i }
                if (mime.startsWith("audio/")) hasAudio = true
            }
            val v = video ?: throw IOException("영상 트랙을 찾지 못했습니다.")
            extractor.selectTrack(videoIndex)
            if (extractor.sampleTime < 0) throw IOException("영상 프레임을 읽지 못했습니다.")
            return VideoInfo(v.getString(MediaFormat.KEY_MIME).orEmpty(), v.getInteger(MediaFormat.KEY_WIDTH),
                v.getInteger(MediaFormat.KEY_HEIGHT),
                if (v.containsKey(MediaFormat.KEY_DURATION)) v.getLong(MediaFormat.KEY_DURATION) else 0,
                if (v.containsKey(MediaFormat.KEY_BIT_RATE)) v.getInteger(MediaFormat.KEY_BIT_RATE).toLong() else null,
                hasAudio)
        } finally { extractor.release() }
    }
}
