package dev.streamshelf.app

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.util.Rational
import android.view.View
import android.view.Gravity
import android.widget.FrameLayout
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import dev.streamshelf.app.databinding.ActivityPlayerBinding
import java.io.File
import java.util.Locale

@UnstableApi
class PlayerActivity : ComponentActivity() {
    private lateinit var binding: ActivityPlayerBinding
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var controllerVisible = false
    private var portraitFullscreen = false
    private val hideSeekFeedback = Runnable { binding.seekFeedback.visibility = View.GONE }
    private var speedBoosting = false
    private var suppressAutoPip = false
    private var pipWasVisible = false
    private var exportCandidate: File? = null

    private val exportFile = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")) { uri ->
        suppressAutoPip = false
        updateAutoPip()
        val source = exportCandidate
        exportCandidate = null
        if (uri != null && source != null) {
            Thread {
                val result = runCatching {
                    check(source !is LinkedMedia || source.uri != uri) { "다른 저장 위치를 선택하세요." }
                    contentResolver.openOutputStream(uri)?.use { out ->
                        MediaExport.write(this, source, out)
                    } ?: error("파일 저장 실패")
                }
                runOnUiThread {
                    Toast.makeText(this,
                        if (result.isSuccess) "내보내기 완료"
                        else "내보내기 실패: " + result.exceptionOrNull()?.localizedMessage,
                        Toast.LENGTH_LONG).show()
                }
            }.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.install(this, binding.playerRoot) { isFullscreen() }

        binding.speedButton.setOnClickListener { openSpeedControls() }
        binding.landscapeSpeedButton.setOnClickListener { openSpeedControls() }
        binding.pipButton.setOnClickListener { enterManualPip() }
        binding.landscapePipButton.setOnClickListener { enterManualPip() }
        binding.orientationButton.setOnClickListener {
            if (isLandscape()) {
                portraitFullscreen = true
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                portraitFullscreen = false
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }
        binding.playerView.setFullscreenButtonClickListener { enter ->
            if (enter) {
                portraitFullscreen = true
                applyOrientation()
            } else exitFullscreen()
        }
        updateSpeedButtons()

        binding.playerView.setControllerShowTimeoutMs(2_500)
        binding.playerView.findViewById<View>(androidx.media3.ui.R.id.exo_controls_background)
            ?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        binding.playerView.findViewById<View>(androidx.media3.ui.R.id.exo_bottom_bar)
            ?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        binding.playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                controllerVisible = visibility == View.VISIBLE
                updateLandscapeTitle()
            }
        )
        binding.playerView.onBoostChanged = { active ->
            speedBoosting = active
            binding.holdSpeedHint.visibility = if (active) View.VISIBLE else View.GONE
            PlaybackSession.current()?.setPlaybackSpeed(
                if (active) 2f else PlaybackSession.speed)
        }
        binding.playerView.onVerticalDrag = { distance ->
            binding.videoFrame.animate().cancel()
            val limit = 120f * resources.displayMetrics.density
            binding.videoFrame.translationZ = 8f * resources.displayMetrics.density
            binding.videoFrame.translationY = (distance * 0.7f).coerceIn(-limit, limit)
        }
        binding.playerView.onVerticalDragEnd = { commit, up ->
            val frame = binding.videoFrame
            frame.animate().cancel()
            if (commit) {
                val target = (if (up) -1 else 1) * 120f * resources.displayMetrics.density
                frame.animate().translationY(target).setDuration(140).withEndAction {
                    frame.translationY = 0f
                    frame.translationZ = 0f
                    binding.playerView.onVerticalSwipe?.invoke(up)
                }.start()
            } else {
                frame.animate().translationY(0f).setDuration(180).withEndAction {
                    frame.translationZ = 0f
                }.start()
            }
        }
        binding.playerView.onVerticalSwipe = { up ->
            if (isFullscreen()) {
                if (!up) exitFullscreen()
            } else if (up) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                minimize()
            }
        }
        binding.playerView.onPinch = { ratio ->
            if (isFullscreen() && !isInPictureInPictureMode) {
                val content = binding.playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)
                val fillZoom = if (content != null && content.width > 0)
                    binding.playerView.width.toFloat() / content.width else 1f
                zoom = (zoom * ratio).coerceIn(1f, maxOf(3.5f, fillZoom.coerceAtMost(8f)))
                applyVideoTransform()
            }
        }
        binding.playerView.onPan = { dx, dy ->
            if (isFullscreen() && !isInPictureInPictureMode && zoom > 1.01f) {
                panX += dx
                panY += dy
                applyVideoTransform()
            }
        }
        binding.playerView.onDoubleTapSeek = { forward ->
            val player = PlaybackSession.current()
            if (player != null && player.isCurrentMediaItemSeekable) {
                val seconds = PlaybackPreferences.skipSeconds(this)
                player.seekTo(PlayerGestureMath.seekTarget(
                    player.currentPosition, player.duration,
                    if (forward) seconds else -seconds))
                showSeekFeedback(forward, seconds)
            } else {
                Toast.makeText(this, "이 영상에서는 이동할 수 없어요", Toast.LENGTH_SHORT).show()
            }
        }
        binding.backButton.setOnClickListener { minimize() }
        binding.exportButton.setOnClickListener {
            val file = PlaybackSession.file
            if (file == null) {
                Toast.makeText(this, "로컬 저장 영상에서만 내보낼 수 있어요",
                    Toast.LENGTH_SHORT).show()
            } else {
                exportCandidate = file
                suppressAutoPip = true
                updateAutoPip()
                exportFile.launch(MediaFiles.exportName(file))
            }
        }
        binding.deleteButton.setOnClickListener {
            val file = PlaybackSession.file
            if (file == null) {
                Toast.makeText(this, "로컬 저장 영상에서만 삭제할 수 있어요",
                    Toast.LENGTH_SHORT).show()
            } else confirmDelete(file)
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isFullscreen()) exitFullscreen() else minimize()
            }
        })
        applyOrientation()
    }

    override fun onStart() {
        super.onStart()
        if (PlaybackSession.current() == null) {
            val uri = intent.data ?: run { finish(); return }
            val source = intent.getStringExtra(EXTRA_SOURCE_PATH)?.let { path -> runCatching {
                val file = LibraryImport.resolve(this, path) ?: File(path).canonicalFile
                val root = MediaFiles.directory(this).canonicalFile
                file.takeIf { (it is LinkedMedia || it.isFile && it.path.startsWith(root.path + File.separator)) &&
                    LibraryImport.playbackUri(this, it) == uri }
            }.getOrNull() }
            PlaybackSession.open(this, uri,
                intent.getStringExtra(EXTRA_TITLE) ?: "영상 재생", source)
        }
        PlaybackSession.current()?.addListener(playbackListener)
        PlaybackSession.attach(binding.playerView)
        updateAutoPip()
        updateDetails()
    }

    private val playbackListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) { updateAutoPip() }
        override fun onPlayerError(error: PlaybackException) {
            Toast.makeText(this@PlayerActivity,
                "재생 실패: " + error.errorCodeName, Toast.LENGTH_LONG).show()
        }
    }

    private fun isLandscape() =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun isFullscreen() = isLandscape() || portraitFullscreen

    private fun exitFullscreen() {
        portraitFullscreen = false
        if (isLandscape()) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        else applyOrientation()
    }

    private fun applyVideoTransform() {
        val surface = binding.playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        if (zoom <= 1.01f) {
            zoom = 1f
            panX = 0f
            panY = 0f
        }
        panX = PlayerGestureMath.clampPan(panX, surface.width, zoom)
        panY = PlayerGestureMath.clampPan(panY, surface.height, zoom)
        surface.scaleX = zoom
        surface.scaleY = zoom
        surface.translationX = panX
        surface.translationY = panY
        binding.playerView.enablePan = isFullscreen() && !isInPictureInPictureMode && zoom > 1.01f
    }

    private fun updateLandscapeTitle() {
        binding.landscapeTitle.text = PlaybackSession.title.ifBlank { "영상 재생" }
        val showActions = isFullscreen() && controllerVisible && !isInPictureInPictureMode
        binding.orientationButton.contentDescription = if (isLandscape()) "세로 전체화면" else "가로 전체화면"
        binding.landscapeTitle.visibility = if (showActions) View.VISIBLE else View.GONE
        binding.landscapeActions.visibility = if (showActions) View.VISIBLE else View.GONE
    }

    private fun updateSpeedButtons() {
        val label = String.format(Locale.US, "%.2f×", PlaybackSession.speed)
        binding.speedButton.text = label
        binding.landscapeSpeedButton.text = label
    }

    private fun openSpeedControls() {
        if (isInPictureInPictureMode) return
        binding.playerView.cancelSpeedBoost()
        PlaybackSpeedDialog.show(this, PlaybackSession.speed) { speed ->
            PlaybackSession.setSpeed(speed)
            updateSpeedButtons()
        }
    }

    private fun updateAutoPip() {
        if (Build.VERSION.SDK_INT < 31) return
        val enabled = !suppressAutoPip && PlaybackPreferences.autoPip(this) &&
            PlaybackSession.current()?.isPlaying == true
        runCatching {
            setPictureInPictureParams(PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9)).setAutoEnterEnabled(enabled).build())
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && !suppressAutoPip &&
            PlaybackPreferences.autoPip(this) && PlaybackSession.current()?.isPlaying == true) {
            enterManualPip()
        }
    }

    private fun enterManualPip() {
        if (isInPictureInPictureMode) return
        val player = PlaybackSession.current()
        if (player == null || player.currentMediaItem == null) {
            Toast.makeText(this, "먼저 영상을 재생해 주세요", Toast.LENGTH_SHORT).show()
            return
        }
        binding.playerView.cancelSpeedBoost()
        // The activity behind PiP can resume before the PiP callback runs.
        // Keep it from taking the shared player's video surface during entry.
        PlaybackSession.pictureInPictureActive = true
        PlaybackSession.attach(binding.playerView)
        val success = runCatching {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }.getOrDefault(false)
        if (!success) {
            PlaybackSession.pictureInPictureActive = false
            Toast.makeText(this, "화면 속 화면을 사용할 수 없어요", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyPipUi() {
        binding.playerView.cancelSpeedBoost()
        binding.playerView.useController = false
        binding.playerView.enablePinch = false
        binding.playerView.enablePan = false
        binding.playerView.enableVerticalSwipes = false
        binding.landscapeActions.visibility = View.GONE
        binding.landscapeTitle.visibility = View.GONE
        binding.holdSpeedHint.visibility = View.GONE
        binding.seekFeedback.visibility = View.GONE
        binding.portraitDetails.visibility = View.GONE
        binding.videoFrame.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onPictureInPictureModeChanged(inPictureInPictureMode: Boolean,
                                              newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPictureMode, newConfig)
        PlaybackSession.pictureInPictureActive = inPictureInPictureMode
        if (inPictureInPictureMode) pipWasVisible = true
        if (inPictureInPictureMode) {
            PlaybackSession.attach(binding.playerView)
            applyPipUi()
        } else {
            PlaybackSession.attach(binding.playerView)
            binding.playerView.useController = true
            binding.playerView.enableVerticalSwipes = true
            applyOrientation()
            updateAutoPip()
        }
    }


    private fun showSeekFeedback(forward: Boolean, seconds: Int) {
        val label = binding.seekFeedback
        label.text = if (forward) "+${seconds}초 ▶" else "◀ -${seconds}초"
        val layout = label.layoutParams as FrameLayout.LayoutParams
        layout.gravity = Gravity.CENTER_VERTICAL or if (forward) Gravity.END else Gravity.START
        val inset = (22 * resources.displayMetrics.density).toInt()
        layout.setMargins(inset, 0, inset, 0)
        label.layoutParams = layout
        label.visibility = View.VISIBLE
        label.removeCallbacks(hideSeekFeedback)
        label.postDelayed(hideSeekFeedback, 850L)
    }

    private fun applyOrientation() {
        if (isInPictureInPictureMode) {
            applyPipUi()
            return
        }
        val fullscreen = isFullscreen()
        binding.portraitDetails.visibility = if (fullscreen) View.GONE else View.VISIBLE
        val frameParams = binding.videoFrame.layoutParams as LinearLayout.LayoutParams
        if (fullscreen) {
            frameParams.height = 0
            frameParams.weight = 1f
            binding.playerView.enablePinch = true
            binding.playerView.enablePan = zoom > 1.01f
            binding.playerView.hideController()
        } else {
            frameParams.height = (resources.displayMetrics.widthPixels * 9f / 16f).toInt()
            frameParams.weight = 0f
            binding.playerView.enablePinch = false
            binding.playerView.enablePan = false
            zoom = 1f
            panX = 0f
            panY = 0f
            applyVideoTransform()
        }
        binding.videoFrame.layoutParams = frameParams
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        binding.playerView.setFullscreenButtonState(fullscreen)
        if (fullscreen) bars.hide(WindowInsetsCompat.Type.systemBars())
        else bars.show(WindowInsetsCompat.Type.systemBars())
        updateLandscapeTitle()
        UiInsets.refresh(binding.playerRoot)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        binding.playerView.cancelSpeedBoost()
        applyOrientation()
    }

    private fun updateDetails() {
        binding.playerTitle.text = PlaybackSession.title
        updateLandscapeTitle()
        val local = PlaybackSession.file != null
        binding.exportButton.isEnabled = local
        binding.deleteButton.text = if (PlaybackSession.file is LinkedMedia) "연결 해제" else "삭제"
        binding.deleteButton.isEnabled = local && PlaybackSession.file?.let { !MediaFiles.isCheckpointVideo(it) && !MediaFiles.isCimeSegmentPreview(it) && !MediaFiles.isChzzkResumePreview(it) } == true
        updateSpeedButtons()
        LibraryViews.populate(this, binding.relatedItems, MediaFiles.list(this),
            onPlay = { switchTo(it) },
            onExport = {
                exportCandidate = it
                suppressAutoPip = true
                updateAutoPip()
                exportFile.launch(MediaFiles.exportName(it))
            },
            onDelete = { confirmDelete(it) },
            compact = true)
    }

    private fun switchTo(file: File) {
        val uri = LibraryImport.playbackUri(this, file)
        intent.data = uri
        intent.putExtra(EXTRA_SOURCE_PATH, file.absolutePath)
        intent.putExtra(EXTRA_TITLE, MediaFiles.displayName(file))
        PlaybackSession.open(this, uri, MediaFiles.displayName(file), file)
        binding.portraitDetails.smoothScrollTo(0, 0)
        updateDetails()
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this).setTitle(if (file is LinkedMedia) "연결 해제" else "영상 삭제")
            .setMessage(if (file is LinkedMedia) "원본을 유지하고 보관함에서만 제거할까요?" else file.name + "\n파일을 삭제할까요?")
            .setNegativeButton("취소", null)
            .setPositiveButton(if (file is LinkedMedia) "연결 해제" else "삭제") { _, _ ->
                if (LibraryImport.remove(this, file)) {
                    if (PlaybackSession.file?.absolutePath == file.absolutePath) {
                        PlaybackSession.close()
                        minimize()
                    } else {
                        updateDetails()
                    }
                } else Toast.makeText(this, "삭제 실패", Toast.LENGTH_SHORT).show()
            }.show()
    }

    private fun minimize() {
        suppressAutoPip = true
        updateAutoPip()
        binding.playerView.cancelSpeedBoost()
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (!isInPictureInPictureMode) pipWasVisible = false
    }

    override fun onStop() {
        if (pipWasVisible && !isChangingConfigurations) {
            pipWasVisible = false
            PlaybackSession.close()
        } else PlaybackSession.savePosition()
        PlaybackSession.pictureInPictureActive = false
        binding.seekFeedback.removeCallbacks(hideSeekFeedback)
        binding.playerView.cancelSpeedBoost()
        PlaybackSession.current()?.removeListener(playbackListener)
        PlaybackSession.detach(binding.playerView)
        super.onStop()
    }

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_SOURCE_PATH = "source_path"
    }
}
