package dev.streamshelf.app

import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/** In-app floating player. The parent excludes the bottom navigation bar. */
internal class FloatingMiniPlayer(
    private val parent: FrameLayout,
    private val player: View,
    private val touchArea: View,
    private val handle: TextView,
    private val close: () -> Unit,
    private val open: () -> Unit
) {
    private val density = parent.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(parent.context).scaledTouchSlop
    private val flingSpeed = ViewConfiguration.get(parent.context).scaledMinimumFlingVelocity * 3
    private var active = false
    private var inPip = false
    private var savedWidth = 0
    private var savedHeight = 0
    private var savedX = 0f
    private var savedY = 0f
    private var savedMargins = intArrayOf(0, 0, 0, 0)
    private var hidden = false
    private var hiddenOnLeft = false
    private var initialized = false
    private var dragging = false
    private var multiTouch = false
    private var downX = 0f
    private var downY = 0f
    private var playerX = 0f
    private var playerY = 0f
    private var handleDownX = 0f
    private var handleMoved = false
    private var velocity: VelocityTracker? = null

    private val gestures = GestureDetector(parent.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (!multiTouch) touchArea.performClick()
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!multiTouch) {
                val max = maxWidth()
                val min = minWidth(max)
                resize(if (player.width < (min + max) / 2) max.toFloat() else min.toFloat())
            }
            return true
        }
    })
    private val scale = ScaleGestureDetector(parent.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean { multiTouch = true; return true }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            resize(player.layoutParams.width * detector.scaleFactor)
            return true
        }
    })

    init {
        touchArea.setOnClickListener { open() }
        touchArea.setOnTouchListener { _, event -> onTouch(event) }
        handle.setOnClickListener { showFromEdge() }
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { handleDownX = event.rawX; handleMoved = false }
                MotionEvent.ACTION_MOVE -> if (!handleMoved && abs(event.rawX - handleDownX) > touchSlop) {
                    handleMoved = true
                    showFromEdge()
                }
                MotionEvent.ACTION_UP -> if (!handleMoved) view.performClick()
            }
            true
        }
        parent.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (active && !inPip && !dragging && !scale.isInProgress && parent.width > 0 && parent.height > 0) {
                if (!initialized) player.post { placeInitially() }
                else player.post { if (!dragging && !scale.isInProgress) clampToParent() }
            }
        }
    }

    fun setPictureInPicture(value: Boolean) {
        if (inPip == value) return
        inPip = value
        player.animate().cancel()
        if (value) {
            savedWidth = player.layoutParams.width
            savedHeight = player.layoutParams.height
            savedX = player.x
            savedY = player.y
            val params = player.layoutParams as FrameLayout.LayoutParams
            savedMargins = intArrayOf(params.leftMargin, params.topMargin, params.rightMargin, params.bottomMargin)
            player.layoutParams = params.apply { width = -1; height = -1; setMargins(0, 0, 0, 0) }
            player.translationX = 0f; player.translationY = 0f
            player.visibility = View.VISIBLE
            handle.visibility = View.GONE
        } else {
            player.layoutParams = (player.layoutParams as FrameLayout.LayoutParams).apply {
                width = savedWidth; height = savedHeight
                setMargins(savedMargins[0], savedMargins[1], savedMargins[2], savedMargins[3])
            }
            player.visibility = if (active && !hidden) View.VISIBLE else View.GONE
            handle.visibility = if (active && hidden) View.VISIBLE else View.GONE
            player.post {
                if (!inPip && active) {
                    player.x = savedX; player.y = savedY
                    clampToParent()
                }
            }
        }
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        if (!value) {
            player.animate().cancel()
            hidden = false
            initialized = false
            player.visibility = View.GONE
            handle.visibility = View.GONE
        } else if (hidden) {
            player.visibility = View.GONE
            handle.visibility = View.VISIBLE
            handle.post { placeHandle() }
        } else {
            player.visibility = View.VISIBLE
            if (!initialized) player.post { placeInitially() } else player.post { clampToParent() }
        }
    }

    private fun onTouch(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            player.animate().cancel()
            multiTouch = false
            dragging = false
            downX = event.rawX; downY = event.rawY
            playerX = player.x; playerY = player.y
            velocity?.recycle()
            velocity = VelocityTracker.obtain()
        }
        velocity?.addMovement(event)
        scale.onTouchEvent(event)
        gestures.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> { multiTouch = true; dragging = false }
            MotionEvent.ACTION_MOVE -> if (!multiTouch && event.pointerCount == 1) {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) dragging = true
                if (dragging) {
                    player.x = (playerX + dx).coerceIn(-player.width * .6f, parent.width - player.width * .4f)
                    player.y = (playerY + dy).coerceIn(0f, (parent.height - player.height * .2f).coerceAtLeast(0f))
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging && !multiTouch) {
                    velocity?.computeCurrentVelocity(1000)
                    val vx = velocity?.xVelocity ?: 0f
                    val dy = event.rawY - downY
                    val dismiss = MiniPlayerGestures.dismiss(event.rawX - downX, dy, player.y, parent.height, player.height, density)
                    val edge = MiniPlayerGestures.hiddenEdge(player.x, player.width, parent.width, vx, flingSpeed)
                    if (dismiss) close() else if (edge != 0) hideAtEdge(edge < 0) else snapToEdge()
                }
                dragging = false
                velocity?.recycle(); velocity = null
            }
            MotionEvent.ACTION_CANCEL -> {
                velocity?.recycle(); velocity = null
                if (dragging) snapToEdge()
                dragging = false
            }
        }
        return true
    }

    private fun maxWidth(): Int = minOf((parent.width * .92f).roundToInt(),
        (parent.height * 16f / 9f).roundToInt(), (360 * density).roundToInt()).coerceAtLeast(1)
    private fun minWidth(max: Int): Int = minOf((140 * density).roundToInt(), max)

    private fun resize(requested: Float) {
        player.animate().cancel()
        val max = maxWidth()
        val width = requested.roundToInt().coerceIn(minWidth(max), max)
        val x = player.x
        val y = player.y
        player.layoutParams = player.layoutParams.apply { this.width = width; height = (width * 9f / 16f).roundToInt() }
        player.post { player.x = x; player.y = y; clampToParent() }
    }

    private fun placeInitially() {
        if (inPip || !active || initialized || parent.width == 0 || parent.height == 0 || player.width == 0) return
        val margin = 12 * density
        player.x = (parent.width - player.width - margin).coerceAtLeast(0f)
        player.y = (parent.height - player.height - margin).coerceAtLeast(0f)
        initialized = true
        clampToParent()
    }

    private fun clampToParent() {
        if (inPip || !active || !initialized || parent.width == 0 || parent.height == 0) return
        val max = maxWidth()
        if (player.layoutParams.width > max) { resize(max.toFloat()); return }
        player.x = player.x.coerceIn(0f, (parent.width - player.width).coerceAtLeast(0).toFloat())
        player.y = player.y.coerceIn(0f, (parent.height - player.height).coerceAtLeast(0).toFloat())
        if (hidden) placeHandle()
    }

    private fun snapToEdge() {
        val x = if (player.x + player.width / 2f < parent.width / 2f) 0f
            else (parent.width - player.width).coerceAtLeast(0).toFloat()
        val y = player.y.coerceIn(0f, (parent.height - player.height).coerceAtLeast(0).toFloat())
        player.animate().cancel()
        player.animate().x(x).y(y).setDuration(260).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun hideAtEdge(left: Boolean) {
        player.animate().cancel()
        hidden = true; hiddenOnLeft = left
        player.visibility = View.GONE
        handle.visibility = View.VISIBLE
        handle.post { placeHandle() }
    }

    private fun placeHandle() {
        if (!hidden || !active || handle.width == 0) return
        handle.text = if (hiddenOnLeft) "›" else "‹"
        handle.x = if (hiddenOnLeft) 0f else (parent.width - handle.width).coerceAtLeast(0).toFloat()
        handle.y = (player.y + player.height / 2f - handle.height / 2f)
            .coerceIn(0f, (parent.height - handle.height).coerceAtLeast(0).toFloat())
    }

    private fun showFromEdge() {
        hidden = false
        handle.visibility = View.GONE
        player.visibility = View.VISIBLE
        player.post {
            player.x = if (hiddenOnLeft) 0f else (parent.width - player.width).coerceAtLeast(0).toFloat()
            clampToParent()
        }
    }
}
