package dev.streamshelf.app

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.util.LruCache
import java.io.File
import java.util.concurrent.Executors

/** Shared YouTube-style library list for the Library tab and the player queue. */
object LibraryViews {
    private val executor = Executors.newFixedThreadPool(2)
    private val images = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun populate(
        activity: Activity, container: LinearLayout, files: List<File>,
        onPlay: (File) -> Unit, onExport: (File) -> Unit, onDelete: (File) -> Unit,
        compact: Boolean = false, onCompress: ((File) -> Unit)? = null
    ) {
        container.removeAllViews()
        if (files.isEmpty()) {
            container.addView(TextView(activity).apply {
                text = "저장한 영상이 없어요."
                textSize = 15f
                setTextColor(activity.getColor(R.color.secondary_text))
                setPadding(dp(activity, 14), dp(activity, 28), 0, dp(activity, 28))
            })
        }
        for (file in files) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(activity, 8), dp(activity, 9), dp(activity, 7), dp(activity, 9))
                setOnClickListener { onPlay(file) }
            }
            val thumb = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(activity.getColor(R.color.card_stroke))
                setImageResource(android.R.drawable.ic_media_play)
                contentDescription = "영상 미리보기"
            }
            val imgLp = LinearLayout.LayoutParams(
                dp(activity, if (compact) 110 else 137),
                dp(activity, if (compact) 66 else 79))
            imgLp.marginEnd = dp(activity, 12)
            card.addView(thumb, imgLp)
            loadThumbnail(activity, thumb, file)

            val info = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            info.addView(TextView(activity).apply {
                text = MediaFiles.displayName(file)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                textSize = 14f
                setTextColor(activity.getColor(R.color.primary_text))
            })
            info.addView(TextView(activity).apply {
                text = (if (file is LinkedMedia) "연결됨 · " else if (MediaFiles.isCheckpointVideo(file)) "미완성 · 완료 구간 이어 재생 · "
                    else if (MediaFiles.isCimeSegmentPreview(file) || MediaFiles.isChzzkResumePreview(file)) "미완성 · 이어받기 가능 · "
                    else if (MediaFiles.isPartialVideo(file)) "미완성 · 재생 불가 또는 소리 없음 가능 · " else "저장됨 · ") +
                    MediaFiles.readableSize(MediaFiles.displaySize(file))
                textSize = 12f
                setTextColor(activity.getColor(R.color.secondary_text))
                setPadding(0, dp(activity, 7), 0, 0)
            })
            card.addView(info, LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val more = TextView(activity).apply {
                text = "⋮"
                textSize = 27f
                gravity = Gravity.CENTER
                setTextColor(activity.getColor(R.color.primary_text))
                contentDescription = "영상 메뉴"
                setOnClickListener { anchor ->
                    PopupMenu(activity, anchor).apply {
                        menu.add(0, 1, 0, "재생")
                        if (!MediaFiles.isPartialVideo(file) || MediaFiles.isCheckpointVideo(file) || MediaFiles.isCimeSegmentPreview(file) || MediaFiles.isChzzkResumePreview(file)) menu.add(0, 2, 1, "내보내기")
                        if (!MediaFiles.isCheckpointVideo(file) && !MediaFiles.isCimeSegmentPreview(file) && !MediaFiles.isChzzkResumePreview(file)) menu.add(0, 3, 2, if (file is LinkedMedia) "연결 해제" else "삭제")
                        if (onCompress != null && !MediaFiles.isPartialVideo(file) && !MediaFiles.isAudio(file))
                            menu.add(0, 4, 2, "영상 압축")
                        setOnMenuItemClickListener {
                            when (it.itemId) {
                                1 -> onPlay(file)
                                2 -> onExport(file)
                                3 -> onDelete(file)
                                4 -> onCompress?.invoke(file)
                            }
                            true
                        }
                        show()
                    }
                }
            }
            card.addView(more, LinearLayout.LayoutParams(dp(activity, 40), dp(activity, 52)))
            container.addView(card)
            val line = View(activity).apply {
                setBackgroundColor(activity.getColor(R.color.card_stroke))
            }
            container.addView(line, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 1)))
        }
    }

    private fun loadThumbnail(activity: Activity, image: ImageView, file: File) {
        val key = file.absolutePath + ":" + file.length() + ":" + file.lastModified()
        image.tag = key
        images.get(key)?.let { image.setImageBitmap(it); return }
        executor.execute {
            val thumbnail = VideoThumbnails.fromFile(file, activity)
            if (thumbnail != null) images.put(key, thumbnail)
            activity.runOnUiThread {
                if (!activity.isDestroyed && image.tag == key && thumbnail != null) {
                    image.setImageBitmap(thumbnail)
                }
            }
        }
    }

    private fun dp(a: Activity, v: Int) = (v * a.resources.displayMetrics.density).toInt()
}
