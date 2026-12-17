package dev.streamshelf.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.common.C
import androidx.media3.ui.PlayerView
import java.io.File
import java.security.MessageDigest

/**
 * One in-process player, shared by full screen and the mini player.
 * Switching Activities never restarts the media.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object PlaybackSession {
    private var exo: ExoPlayer? = null
    private var attached: PlayerView? = null
    private var appContext: Context? = null
    private var openedUri: Uri? = null
    @Volatile private var previewTemp: File? = null
    @Volatile private var pendingPreviewTemp: File? = null
    private var generation = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val saveTask = object : Runnable {
        override fun run() {
            if (exo == null) return
            savePosition()
            handler.postDelayed(this, 5_000L)
        }
    }
    var pictureInPictureActive = false
    var title: String = ""
        private set
    var file: File? = null
        private set
    var speed: Float = 1f
        private set

    fun current() = exo
    fun isPreviewFileInUse(file: File): Boolean =
        file.absolutePath == previewTemp?.absolutePath || file.absolutePath == pendingPreviewTemp?.absolutePath

    fun open(context: Context, uri: Uri, displayTitle: String, source: File? = null) {
        appContext = context.applicationContext
        if (exo == null) {
            exo = ExoPlayer.Builder(context.applicationContext).build()
            handler.removeCallbacks(saveTask)
            handler.postDelayed(saveTask, 5_000L)
        }
        val player = exo ?: return
        if (openedUri != uri) {
            savePosition()
            generation++
            val ticket = generation
            val position = appContext!!.getSharedPreferences("playback_positions", Context.MODE_PRIVATE)
                .getLong(key(uri), 0L).coerceAtLeast(0L)
            player.stop()
            player.clearMediaItems()
            previewTemp?.delete()
            previewTemp = null
            openedUri = uri
            val parts = source?.let { MediaFiles.checkpointParts(it) }.orEmpty()
            val prefix = source?.takeIf { it.name.contains("-미완성") }
                ?.let { CimePrefixStore.findForPlayback(it) }
            val manifest = if (prefix != null && prefix.lengths.isNotEmpty()) runCatching {
                val temp = File.createTempFile("cime-preview-", ".m3u8", context.cacheDir)
                try {
                    temp.writeText(CimePreviewPlaylist.build(Uri.fromFile(prefix.file).toString(), prefix.lengths, prefix.durations))
                    temp
                } catch (e: Exception) { temp.delete(); throw e }
            }.getOrNull() else null
            val chzzkBytes = source?.let { ChzzkResumePreview.bytes(it) }
            if (source != null && chzzkBytes != null) {
                val factory = DataSource.Factory {
                    val upstream = DefaultDataSource.Factory(context.applicationContext).createDataSource()
                    object : DataSource by upstream {
                        override fun open(spec: DataSpec): Long {
                            if (spec.position >= chzzkBytes) throw DataSourceException(DataSourceException.POSITION_OUT_OF_RANGE)
                            val remaining = chzzkBytes - spec.position
                            val length = if (spec.length == C.LENGTH_UNSET.toLong()) remaining else minOf(spec.length, remaining)
                            return upstream.open(spec.buildUpon().setLength(length).build())
                        }
                    }
                }
                val item = MediaItem.fromUri(Uri.fromFile(source))
                player.setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(item), position)
                player.prepare()
            } else if (source != null && MediaFiles.isCimeSegmentPreview(source)) {
                player.setMediaItem(MediaItem.fromUri(Uri.fromFile(source)), position)
                player.prepare()
            } else if (parts.isNotEmpty()) {
                val builder = ConcatenatingMediaSource2.Builder().useDefaultMediaSourceFactory(context.applicationContext)
                    .setMediaItem(MediaItem.fromUri(uri))
                parts.forEach { builder.add(MediaItem.fromUri(Uri.fromFile(it)), MediaFiles.checkpointDurationMs(it)) }
                player.setMediaSource(builder.build(), position)
                player.prepare()
            } else if (manifest != null) {
                previewTemp = manifest
                player.setMediaItem(MediaItem.fromUri(Uri.fromFile(manifest)), position)
                player.prepare()
            } else if (prefix != null) {
                val application = context.applicationContext
                android.widget.Toast.makeText(application, "기존 미완성 영상의 이동 정보를 만드는 중이에요.", android.widget.Toast.LENGTH_LONG).show()
                Thread {
                    var temp: File? = null
                    val result = runCatching {
                        val output = File.createTempFile("cime-seekable-", ".mp4", application.cacheDir)
                        temp = output
                        pendingPreviewTemp = output
                        CimeVodDownloader(application, java.util.concurrent.atomic.AtomicBoolean(false))
                            .makeSeekablePreview(prefix.file, output)
                        if (output.length() < 1024L) error("영상 파일이 비어 있습니다.")
                        output
                    }
                    handler.post {
                        if (pendingPreviewTemp == temp) pendingPreviewTemp = null
                        if (generation != ticket || exo !== player) { temp?.delete(); return@post }
                        if (result.isSuccess) {
                            previewTemp = result.getOrThrow()
                            player.setMediaItem(MediaItem.fromUri(Uri.fromFile(result.getOrThrow())), position)
                        } else {
                            temp?.delete()
                            android.widget.Toast.makeText(application, "이동 정보 생성 실패 · 저장 공간을 확인해 주세요.", android.widget.Toast.LENGTH_LONG).show()
                            player.setMediaItem(MediaItem.fromUri(uri), position)
                        }
                        player.prepare()
                    }
                }.start()
            } else {
                player.setMediaItem(MediaItem.fromUri(uri), position)
                player.prepare()
            }
            player.playWhenReady = true
            speed = 1f
            player.setPlaybackSpeed(speed)
        }
        title = displayTitle
        file = source
    }

    fun attach(view: PlayerView) {
        val player = exo ?: return
        if (attached !== view) {
            PlayerView.switchTargetView(player, attached, view)
            attached = view
        }
    }

    fun detach(view: PlayerView) {
        if (attached === view) {
            view.player = null
            attached = null
        }
    }

    fun setSpeed(value: Float) {
        speed = PlaybackSpeedSteps.asSpeed(PlaybackSpeedSteps.asHundredths(value))
        exo?.setPlaybackSpeed(speed)
    }

    fun pauseOrResume() {
        exo?.let { it.playWhenReady = !it.playWhenReady }
    }

    fun savePosition() {
        val player = exo ?: return
        if (player.currentMediaItem == null) return
        val uri = openedUri ?: return
        val context = appContext ?: return
        if (player.isCurrentMediaItemLive) return
        val prefs = context.getSharedPreferences("playback_positions", Context.MODE_PRIVATE)
        val edit = prefs.edit()
        if (player.playbackState == Player.STATE_ENDED) edit.remove(key(uri))
        else if (player.currentPosition > 0L) edit.putLong(key(uri), player.currentPosition)
        else edit.remove(key(uri))
        edit.apply()
    }

    private fun key(uri: Uri): String = MessageDigest.getInstance("SHA-256")
        .digest(uri.toString().toByteArray(Charsets.UTF_8))
        .hexKey()

    fun close() {
        savePosition()
        handler.removeCallbacks(saveTask)
        attached?.player = null
        attached = null
        exo?.release()
        exo = null
        generation++
        openedUri = null
        previewTemp?.delete()
        previewTemp = null
        file = null
        title = ""
        speed = 1f
    }
}
