package dev.streamshelf.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.util.AttributeSet
import android.widget.TextView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.DefaultTimeBar

private class Outline(context: Context) {
    private val offset = context.resources.displayMetrics.density * 0.08f
    private val paint = Paint().apply {
        colorFilter = PorterDuffColorFilter(Color.BLACK, PorterDuff.Mode.SRC_IN)
    }

    fun draw(canvas: Canvas, width: Int, height: Int, content: () -> Unit) {
        val layer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), paint)
        for (x in -1..1) for (y in -1..1) {
            if (x == 0 && y == 0) continue
            val saved = canvas.save()
            canvas.translate(x * offset, y * offset)
            content()
            canvas.restoreToCount(saved)
        }
        canvas.restoreToCount(layer)
        content()
    }
}

class OutlinedTimeText @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    TextView(context, attrs) {
    private val outline = Outline(context)
    init { setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT) }
    override fun onDraw(canvas: Canvas) = outline.draw(canvas, width, height) { super.onDraw(canvas) }
}

@UnstableApi
class OutlinedTimeBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    DefaultTimeBar(context, attrs) {
    private val outline = Outline(context)
    override fun onDraw(canvas: Canvas) = outline.draw(canvas, width, height) { super.onDraw(canvas) }
}
