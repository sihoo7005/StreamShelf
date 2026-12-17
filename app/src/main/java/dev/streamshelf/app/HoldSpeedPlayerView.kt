package dev.streamshelf.app

import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.os.SystemClock
import androidx.media3.ui.PlayerView
import kotlin.math.abs

/**
 * Media3 controller taps remain intact. In video space:
 * double-tap left/right seeks, long-press temporarily plays at 2x,
 * pinch zooms and a single finger pans the enlarged video.
 */
class HoldSpeedPlayerView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : PlayerView(context, attrs) {
    var onBoostChanged: ((Boolean) -> Unit)? = null
    var onVerticalSwipe: ((Boolean) -> Unit)? = null
    var onVerticalDrag: ((Float) -> Unit)? = null
    var onVerticalDragEnd: ((Boolean, Boolean) -> Unit)? = null
    var onPinch: ((Float) -> Unit)? = null
    var onPan: ((Float, Float) -> Unit)? = null
    var onDoubleTapSeek: ((Boolean) -> Unit)? = null // true = forward, false = backward
    var enableVerticalSwipes = true
    var enablePinch = false
    var enablePan = false

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val swipeThreshold = 90f * resources.displayMetrics.density
    private var firstX = 0f
    private var firstY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var eligibleForHold = false
    private var boosted = false
    private var holdHandled = false
    private var multitouch = false
    private var panStarted = false
    private var maySwipe = true
    private var dragStarted = false
    private var firstRawX = 0f
    private var firstRawY = 0f

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (multitouch || e.y >= height * 0.78f) return false
            val forward = when {
                e.x < width * 0.42f -> false
                e.x > width * 0.58f -> true
                else -> return false
            }
            cancelSpeedBoost()
            maySwipe = false
            onDoubleTapSeek?.invoke(forward)
            hideController()
            return true
        }
    })

    private val scaleDetector = ScaleGestureDetector(
        context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (enablePinch) onPinch?.invoke(detector.scaleFactor)
                return true
            }
        })

    private val boostTask = Runnable {
        if (eligibleForHold && !panStarted && player?.isPlaying == true) {
            boosted = true
            holdHandled = true
            val now = SystemClock.uptimeMillis()
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, firstX, firstY, 0)
            try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            onBoostChanged?.invoke(true)
            hideController()
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (enablePinch) scaleDetector.onTouchEvent(event)
        if (event.pointerCount == 1 && !multitouch) gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelSpeedBoost()
                holdHandled = false
                multitouch = false
                maySwipe = true
                panStarted = false
                dragStarted = false
                firstRawX = event.rawX
                firstRawY = event.rawY
                firstX = event.x
                firstY = event.y
                lastX = firstX
                lastY = firstY
                eligibleForHold = event.y < height * 0.78f &&
                    player?.isPlaying == true && !enablePan
                if (eligibleForHold) postDelayed(boostTask, 450L)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (dragStarted) { onVerticalDragEnd?.invoke(false, false); dragStarted = false }
                multitouch = true
                maySwipe = false
                cancelSpeedBoost()
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    if (!boosted && (abs(event.x - firstX) > slop || abs(event.y - firstY) > slop)) {
                        cancelSpeedBoost()
                        if (enablePan && firstY < height * 0.78f) panStarted = true
                    }
                    val dragX = event.rawX - firstRawX
                    val dragY = event.rawY - firstRawY
                    if (!dragStarted && maySwipe && !multitouch && !panStarted && !boosted &&
                        enableVerticalSwipes && firstY < height * 0.78f &&
                        abs(dragY) > slop * 2 && abs(dragY) > abs(dragX) * 1.5f) {
                        dragStarted = true
                        cancelSpeedBoost()
                        val now = SystemClock.uptimeMillis()
                        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, firstX, firstY, 0)
                        try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                    }
                    if (dragStarted) onVerticalDrag?.invoke(dragY)
                    if (enablePan && panStarted) {
                        onPan?.invoke(dx, dy)
                        maySwipe = false
                    }
                    lastX = event.x
                    lastY = event.y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                cancelSpeedBoost()
                if (event.pointerCount == 2) {
                    val remaining = if (event.actionIndex == 0) 1 else 0
                    firstX = event.getX(remaining)
                    firstY = event.getY(remaining)
                    lastX = firstX
                    lastY = firstY
                    multitouch = false
                    panStarted = false
                    maySwipe = false
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragStarted) {
                    val dx = event.rawX - firstRawX
                    val dy = event.rawY - firstRawY
                    val commit = maySwipe && !multitouch && !panStarted && enableVerticalSwipes &&
                        !boosted && abs(dy) >= swipeThreshold && abs(dy) > abs(dx) * 1.5f
                    onVerticalDragEnd?.invoke(commit, dy < 0f)
                    dragStarted = false
                    cancelSpeedBoost()
                    return true
                }
                cancelSpeedBoost()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragStarted) onVerticalDragEnd?.invoke(false, false)
                dragStarted = false
                cancelSpeedBoost()
            }
        }
        if (holdHandled || dragStarted) return true
        return super.dispatchTouchEvent(event)
    }

    fun cancelSpeedBoost() {
        eligibleForHold = false
        removeCallbacks(boostTask)
        if (boosted) {
            boosted = false
            onBoostChanged?.invoke(false)
        }
    }

    override fun onDetachedFromWindow() {
        cancelSpeedBoost()
        super.onDetachedFromWindow()
    }
}
