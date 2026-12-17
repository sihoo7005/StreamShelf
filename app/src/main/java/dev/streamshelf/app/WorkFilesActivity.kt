package dev.streamshelf.app

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Lists work files without exposing or deleting arbitrary app files. */
class WorkFilesActivity : ComponentActivity() {
    private lateinit var items: LinearLayout
    private var generation = 0
    private val qualities = arrayOf("최고 화질", "1080p 이하", "720p 이하", "480p 이하", "360p 이하")
    private val modes = arrayOf("원본 다운로드", "H.265 구간 압축", "H.265 전체 압축", "오디오만 다운로드", "H.264 빠른 구간 압축", "H.264 빠른 전체 압축")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(getColor(R.color.background)) }
        UiInsets.install(this, root)
        root.addView(Button(this).apply { text = "‹  설정으로"; setOnClickListener { finish() } })
        root.addView(TextView(this).apply {
            text = "숨겨진 작업 파일"; textSize = 24f; setTextColor(getColor(R.color.primary_text)); setPadding(24, 12, 24, 8)
        })
        root.addView(TextView(this).apply {
            text = "이어받기 설정과 사용 공간을 확인하고, 작업을 다시 시작하거나 삭제할 수 있어요."
            textSize = 14f; setTextColor(getColor(R.color.secondary_text)); setPadding(24, 0, 24, 14)
        })
        items = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20, 0, 20, 20) }
        root.addView(ScrollView(this).apply { addView(items) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val ticket = ++generation
        items.removeAllViews()
        items.addView(label("작업 파일을 확인하는 중...", 14f))
        val root = MediaFiles.directory(this)
        Thread {
            val entries = TemporaryFileCleanup.managedEntries(root) +
                TemporaryFileCleanup.managedCacheEntries(cacheDir).filterNot { PlaybackSession.isPreviewFileInUse(it.first) }
            runOnUiThread {
                if (isDestroyed || ticket != generation) return@runOnUiThread
                items.removeAllViews()
                if (entries.isEmpty()) items.addView(label("관리할 작업 파일이 없어요.", 15f))
                entries.forEach { (file, bytes) -> addEntry(file, bytes) }
            }
        }.start()
    }

    private fun label(value: String, size: Float) = TextView(this).apply {
        text = value; textSize = size; setTextColor(getColor(R.color.primary_text))
    }

    private fun addEntry(file: File, bytes: Long) {
        val settings = WorkSessionInfo.load(settingsDir(file))
        val type = when {
            file.name.startsWith(".cime-resume-") -> "씨미 이어받기"
            file.name.startsWith(".chzzk-resume-") -> "치지직 이어받기"
            file.name.startsWith(".chzzk-hevc-") -> "압축 이어받기"
            file.name.startsWith(".audio-work-") -> "오디오 이어받기"
            else -> "임시 작업 파일"
        }
        val title = when {
            file.name.startsWith(".cime-resume-") -> CimeSegmentStore.title(file)
            file.name.startsWith(".chzzk-resume-") -> ChzzkResumePreview.title(File(file, ChzzkResumePreview.VIDEO))
            file.name.startsWith(".chzzk-hevc-") -> runCatching { JSONObject(File(file, "resume.json").readText()).optString("title") }.getOrDefault("")
            else -> ""
        }
        val resumable = file.isDirectory && (file.name.startsWith(".cime-resume-") || file.name.startsWith(".chzzk-resume-") || file.name.startsWith(".chzzk-hevc-") || file.name.startsWith(".audio-work-")) ||
            file.isFile && !file.name.startsWith(".") && (file.name.endsWith(".part") || file.name.endsWith(".ytdl"))
        val missingSource = settings?.localPath?.isNotBlank() == true && LibraryImport.resolve(this, settings.localPath) == null
        val status = when {
            !resumable -> "임시 파일 · 이어가기 지원 안 됨"
            settings == null -> "설정 연결 필요"
            missingSource -> "원본 파일 없음 · 압축 이어가기 불가"
            settings.localPath.isNotBlank() || file.name.startsWith(".chzzk-hevc-") -> "압축 이어가기 가능"
            else -> "다운로드 이어받기 시도 가능"
        }
        val preview = when {
            file.name.startsWith(".cime-resume-") -> File(file, CimeSegmentStore.PLAYLIST).isFile &&
                (CimeSegmentStore.compressionMode(file) == null || CimeSegmentStore.allPlaylistPartsPresent(file))
            file.name.startsWith(".chzzk-resume-") -> MediaFiles.isChzzkResumePreview(File(file, ChzzkResumePreview.VIDEO))
            file.name.startsWith(".chzzk-hevc-") -> MediaFiles.checkpointVideos(file).isNotEmpty()
            file.isFile -> MediaFiles.isPartialVideo(file)
            else -> false
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(20, 16, 20, 16); setBackgroundResource(R.drawable.bg_card)
        }
        card.addView(label(title.ifBlank { type }, 17f))
        val description = buildString {
            append(status)
            if (preview) append(" · 보관함에서 재생 시도 가능")
            append("\n").append(type).append(" · ").append(MediaFiles.readableSize(bytes))
            if (file.name.startsWith(".chzzk-hevc-")) runCatching {
                val checkpoint = JSONObject(File(file, "resume.json").readText())
                val height = checkpoint.optInt("height")
                val bitrate = checkpoint.optInt("bitrate")
                if (height > 0) append("\n저장된 영상 화질: ").append(height).append("p")
                if (bitrate > 0) append(" · 압축 비트레이트: ").append(bitrate / 1000).append(" kbps")
            }
            if (settings == null) append("\n저장된 설정 정보 없음") else {
                append("\n").append(qualities[settings.quality]).append(" · ").append(modes[settings.mode])
                if (settings.mode in listOf(1, 2, 4, 5)) append("\n압축 해상도: ").append(if (settings.outputHeight == 0) "원본 유지" else "최대 ${settings.outputHeight}p")
                if (settings.sections.isNotEmpty()) append("\n시간 지정: ").append(settings.sections.joinToString(", "))
                if (settings.localPath.isNotBlank()) append("\n원본: ").append(File(settings.localPath).name)
                else append("\n주소: ").append(settings.url.substringBefore('?'))
            }
            append("\n파일: ").append(file.name)
        }
        card.addView(label(description, 13f).apply { setTextColor(getColor(R.color.secondary_text)); setPadding(0, 8, 0, 4) })
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (resumable) controls.addView(Button(this).apply {
            text = when {
                settings == null -> "설정 연결"
                settings.localPath.isNotBlank() || file.name.startsWith(".chzzk-hevc-") -> "압축 이어가기"
                else -> "다운로드 이어받기"
            }
            isEnabled = !missingSource
            setOnClickListener { if (settings == null) linkSettings(file) else resume(settings) }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(Button(this).apply {
            text = "삭제"; setOnClickListener { confirmDelete(file) }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(controls)
        items.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 12 })
    }

    private fun linkSettings(file: File) {
        val candidates = DownloadQueue.list(this).filter { it.status == "failed" }
        if (candidates.isEmpty()) { manualSettings(file); return }
        val labels = candidates.map { "${it.title.ifBlank { it.url.substringBefore('?') }}\n${qualities[it.quality.coerceIn(0, 4)]} · ${modes[it.mode.coerceIn(0, 5)]}" } + "직접 입력"
        AlertDialog.Builder(this).setTitle("같은 영상의 작업 선택")
            .setMessage("이전 파일에는 설정이 없어요. 같은 영상과 설정을 선택해야 이어받을 수 있어요.")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == candidates.size) manualSettings(file) else {
                    val item = candidates[which]
                    saveLinked(file, WorkSessionInfo.Settings(item.url, item.quality, item.mode, item.sections, outputHeight = item.outputHeight))
                }
            }.setNegativeButton("취소", null).show()
    }

    private fun manualSettings(file: File) {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 0, 32, 0) }
        val url = EditText(this).apply { hint = "원래 영상 주소"; inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI }
        val quality = Spinner(this).apply { adapter = ArrayAdapter(this@WorkFilesActivity, android.R.layout.simple_spinner_dropdown_item, qualities) }
        val mode = Spinner(this).apply { adapter = ArrayAdapter(this@WorkFilesActivity, android.R.layout.simple_spinner_dropdown_item, modes) }
        val outputHeight = Spinner(this).apply { adapter = ArrayAdapter(this@WorkFilesActivity, android.R.layout.simple_spinner_dropdown_item, arrayOf("원본 해상도 유지", "최대 1080p", "최대 720p", "최대 480p", "최대 360p")) }
        panel.addView(url); panel.addView(quality); panel.addView(mode); panel.addView(outputHeight)
        AlertDialog.Builder(this).setTitle("이어받기 설정 연결")
            .setMessage("같은 영상 주소, 화질, 방식을 입력해 주세요. 시간 지정 작업은 대기열 항목으로 연결해 주세요.")
            .setView(panel).setNegativeButton("취소", null).setPositiveButton("연결") { _, _ ->
                val address = url.text.toString().trim()
                val error = PlatformRouter.downloadValidationError(address)
                if (error != null) Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                else saveLinked(file, WorkSessionInfo.Settings(address, quality.selectedItemPosition, mode.selectedItemPosition, emptyList(), outputHeight = intArrayOf(0, 1080, 720, 480, 360)[outputHeight.selectedItemPosition]))
            }.show()
    }

    private fun saveLinked(file: File, settings: WorkSessionInfo.Settings) {
        if (!DownloadWorkGate.beginCleanup()) { toast("진행 중인 작업이 끝난 뒤 연결해 주세요"); return }
        val saved = runCatching {
            check(file.exists()) { "작업 파일을 찾을 수 없습니다." }
            val dir = settingsDir(file)
            check(dir.isDirectory || dir.mkdirs()) { "설정 저장소를 만들지 못했습니다." }
            WorkSessionInfo.save(dir, settings)
        }
        DownloadWorkGate.endCleanup()
        wakeQueue()
        saved.onSuccess {
            toast("설정을 연결했어요. 이어받기를 눌러 주세요."); refresh()
        }.onFailure { toast("설정 저장 실패: ${it.localizedMessage}") }
    }

    private fun settingsDir(file: File): File {
        if (file.isDirectory) return file
        val key = MessageDigest.getInstance("SHA-256").digest(file.absolutePath.toByteArray())
            .hexKey()
        return File(filesDir, "work-settings/$key")
    }

    private fun resume(settings: WorkSessionInfo.Settings) {
        if (settings.localPath.isNotBlank()) {
            if (DownloadWorkGate.isBusy()) { toast("진행 중인 작업이 끝난 뒤 압축을 이어가 주세요"); return }
            val source = LibraryImport.resolve(this, settings.localPath)
            if (source == null) {
                toast("압축할 원본 영상을 찾을 수 없어요"); return
            }
            val intent = Intent(this, DownloadService::class.java).apply {
                action = DownloadService.ACTION_COMPRESS_LOCAL
                putExtra(DownloadService.EXTRA_LOCAL_PATH, source.absolutePath)
                putExtra(DownloadService.EXTRA_MODE, settings.mode)
                putExtra(DownloadService.EXTRA_OUTPUT_HEIGHT, settings.outputHeight)
            }
            runCatching { ContextCompat.startForegroundService(this, intent) }
                .onSuccess { toast("압축을 이어가요"); finish() }.onFailure { toast("시작 실패: ${it.localizedMessage}") }
            return
        }
        val error = PlatformRouter.downloadValidationError(settings.url)
        if (error != null) { toast(error); return }
        val existing = DownloadQueue.list(this).firstOrNull {
            it.url == settings.url && it.quality == settings.quality && it.mode == settings.mode && it.sections == settings.sections && it.outputHeight == settings.outputHeight
        }
        if (existing != null && existing.status != "failed") { toast("이미 대기열에 있어요"); return }
        try {
            if (existing != null) DownloadQueue.update(this, existing.id) { it.copy(status = "waiting", message = "") }
            else DownloadQueue.add(this, settings.url, settings.quality, settings.mode, settings.sections, settings.outputHeight)
            if (!DownloadWorkGate.isBusy()) ContextCompat.startForegroundService(this, Intent(this, DownloadService::class.java).apply {
                action = DownloadService.ACTION_QUEUE_WAKE
            })
            toast("이어받기를 대기열에 추가했어요"); finish()
        } catch (error: Exception) { toast("이어받기 시작 실패: ${error.localizedMessage}") }
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this).setTitle("작업 파일 삭제")
            .setMessage("${file.name}\n\n삭제하면 이 작업의 이어받기 자료와 저장된 구간이 사라질 수 있어요.")
            .setNegativeButton("취소", null).setPositiveButton("삭제") { _, _ ->
                if (!DownloadWorkGate.beginCleanup()) { toast("진행 중인 작업을 마쳐 주세요"); return@setPositiveButton }
                Thread {
                    val removed = try {
                        if (file.parentFile == cacheDir) !PlaybackSession.isPreviewFileInUse(file) && TemporaryFileCleanup.removeManagedCache(cacheDir, file)
                        else TemporaryFileCleanup.removeManaged(MediaFiles.directory(this), file)
                    } catch (_: Exception) { false } finally { DownloadWorkGate.endCleanup() }
                    if (removed && !file.isDirectory) settingsDir(file).deleteRecursively()
                    runOnUiThread { if (!isDestroyed) { wakeQueue(); toast(if (removed) "삭제했어요" else "삭제하지 못했어요"); refresh() } }
                }.start()
            }.show()
    }

    private fun wakeQueue() {
        if (!DownloadWorkGate.isBusy() && DownloadQueue.list(this).any { it.status == "waiting" })
            runCatching { ContextCompat.startForegroundService(this, Intent(this, DownloadService::class.java).apply {
                action = DownloadService.ACTION_QUEUE_WAKE
            }) }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
