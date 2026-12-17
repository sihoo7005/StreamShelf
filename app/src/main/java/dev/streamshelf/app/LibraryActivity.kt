package dev.streamshelf.app

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.LruCache
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import dev.streamshelf.app.databinding.ActivityLibraryBinding
import java.io.File
import java.util.concurrent.Executors

class LibraryActivity : ComponentActivity() {
    private lateinit var binding: ActivityLibraryBinding
    private val io = Executors.newSingleThreadExecutor()
    private var exportCandidate: File? = null

    private val thumbnailCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val createDocument =
        registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { target ->
            val source = exportCandidate
            exportCandidate = null
            if (source != null && target != null) {
                io.execute {
                    val result = runCatching {
                        check(source !is LinkedMedia || source.uri != target) { "다른 저장 위치를 선택하세요." }
                    contentResolver.openOutputStream(target)?.use { output ->
                            MediaExport.write(this, source, output)
                        } ?: error("출력 파일을 만들지 못했습니다")
                    }
                    runOnUiThread {
                        Toast.makeText(this,
                            if (result.isSuccess) "내보내기 완료"
                            else "내보내기 실패: ${result.exceptionOrNull()?.message}",
                            Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLibraryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.install(this, binding.root)
        binding.closeButton.setOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        refreshFiles()
    }

    private fun refreshFiles() {
        binding.fileContainer.removeAllViews()
        val files = MediaFiles.list(this)
        binding.countLabel.text = "${files.size}개 파일 · 앱 내부 저장소"
        if (files.isEmpty()) {
            val empty = TextView(this).apply {
                text = "저장한 영상이 없어요. 링크를 다운로드하면 여기에 나타나요."
                setTextColor(getColor(R.color.secondary_text))
                textSize = 14f
                setPadding(dp(6), dp(20), dp(6), dp(20))
            }
            binding.fileContainer.addView(empty)
        }
        for (file in files) addFileRow(file)
    }

    private fun addFileRow(file: File) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(14), dp(14), dp(12))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(android.R.drawable.ic_media_play)
            setBackgroundColor(getColor(R.color.card_stroke))
            contentDescription = "영상 썸네일"
        }
        val imgParams = LinearLayout.LayoutParams(dp(130), dp(74))
        imgParams.marginEnd = dp(12)
        header.addView(image, imgParams)
        loadThumbnail(file, image)

        val captions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val name = TextView(this).apply {
            text = MediaFiles.displayName(file)
            textSize = 14f
            setTextColor(getColor(R.color.primary_text))
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val size = TextView(this).apply {
            text = (if (MediaFiles.isCheckpointVideo(file)) "미완성 · 완료 구간 이어 재생 · "
                else if (MediaFiles.isCimeSegmentPreview(file) || MediaFiles.isChzzkResumePreview(file)) "미완성 · 이어받기 가능 · " else "") + MediaFiles.readableSize(MediaFiles.displaySize(file))
            textSize = 12f
            setTextColor(getColor(R.color.secondary_text))
            setPadding(0, dp(5), 0, dp(8))
        }
        captions.addView(name)
        captions.addView(size)
        header.addView(captions, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(header)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        actions.addView(actionButton("재생") { play(file) })
        actions.addView(actionButton("내보내기") {
            exportCandidate = file
            createDocument.launch(MediaFiles.exportName(file))
        })
        if (!MediaFiles.isCheckpointVideo(file) && !MediaFiles.isCimeSegmentPreview(file) && !MediaFiles.isChzzkResumePreview(file)) actions.addView(actionButton(if (file is LinkedMedia) "연결 해제" else "삭제") {
            AlertDialog.Builder(this)
                .setTitle(if (file is LinkedMedia) "연결 해제" else "파일 삭제")
                .setMessage(if (file is LinkedMedia) "원본을 유지하고 보관함에서만 제거할까요?" else "${file.name}\n이 파일을 삭제할까요?")
                .setNegativeButton("취소", null)
                .setPositiveButton(if (file is LinkedMedia) "연결 해제" else "삭제") { _, _ ->
                    if (LibraryImport.remove(this, file)) refreshFiles()
                    else Toast.makeText(this, "삭제하지 못했습니다", Toast.LENGTH_SHORT).show()
                }.show()
        })
        card.addView(actions)

        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        params.bottomMargin = dp(12)
        binding.fileContainer.addView(card, params)
    }

    private fun loadThumbnail(file: File, image: ImageView) {
        val key = "${file.absolutePath}:${file.length()}:${file.lastModified()}"
        image.tag = key
        val cached = thumbnailCache.get(key)
        if (cached != null) {
            image.setImageBitmap(cached)
            return
        }
        io.execute {
            val thumbnail = VideoThumbnails.fromFile(file, this)
            if (thumbnail != null) thumbnailCache.put(key, thumbnail)
            runOnUiThread {
                if (!isDestroyed && image.tag == key && thumbnail != null) {
                    image.setImageBitmap(thumbnail)
                }
            }
        }
    }

    private fun actionButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        setTextColor(getColor(R.color.primary_text))
        backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.card_stroke))
        val params = LinearLayout.LayoutParams(0, dp(43), 1f)
        params.marginEnd = dp(5)
        layoutParams = params
        setOnClickListener { onClick() }
    }

    private fun play(file: File) {
        val uri: Uri = LibraryImport.playbackUri(this, file)
        PlaybackSession.open(this, uri, MediaFiles.displayName(file), file)
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            data = uri
            putExtra(PlayerActivity.EXTRA_TITLE, file.name)
            putExtra(PlayerActivity.EXTRA_SOURCE_PATH, file.absolutePath)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }
}
