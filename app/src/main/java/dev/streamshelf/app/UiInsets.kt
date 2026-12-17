package dev.streamshelf.app

import android.app.Activity
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import kotlin.math.max

/** Add system-bar and cutout insets without losing existing layout padding. */
object UiInsets {
    fun install(activity: Activity, root: View, avoidIme: Boolean = false, immersive: () -> Boolean = { false }) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        val l = root.paddingLeft
        val t = root.paddingTop
        val r = root.paddingRight
        val b = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val safe = if (immersive()) cutout else {
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                val keyboardBottom = if (avoidIme) insets.getInsets(WindowInsetsCompat.Type.ime()).bottom else 0
                androidx.core.graphics.Insets.of(
                    max(bars.left, cutout.left), max(bars.top, cutout.top),
                    max(bars.right, cutout.right), max(max(bars.bottom, cutout.bottom), keyboardBottom))
            }
            view.updatePadding(l + safe.left, t + safe.top, r + safe.right, b + safe.bottom)
            insets
        }
        refresh(root)
    }
    fun refresh(root: View) = ViewCompat.requestApplyInsets(root)
}
