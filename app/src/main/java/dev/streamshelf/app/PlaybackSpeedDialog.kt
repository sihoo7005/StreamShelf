package dev.streamshelf.app

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale

/** YouTube-like speed sheet: precise +/- controls, slider and immediate presets. */
object PlaybackSpeedDialog {
    private val white = Color.WHITE
    private val sheetBackground = Color.rgb(33, 33, 33)
    private val control = Color.rgb(64, 64, 64)
    private val selected = Color.rgb(95, 95, 95)

    fun show(context: Context, initialSpeed: Float, onChange: (Float) -> Unit) {
        val dialog = Dialog(context)
        val d = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * d + 0.5f).toInt()
        fun rounded(color: Int, radius: Int): GradientDrawable =
            GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(radius).toFloat()
            }
        fun makeText(label: String, textSizeSp: Float): TextView =
            TextView(context).apply {
                text = label
                textSize = textSizeSp
                setTextColor(white)
                gravity = Gravity.CENTER
            }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(sheetBackground, 18)
            setPadding(dp(14), dp(18), dp(14), dp(24))
        }
        val speedLabel = makeText("1.00x", 29f)
        root.addView(speedLabel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(53)))

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun roundButton(symbol: String): TextView = makeText(symbol, 31f).apply {
            background = rounded(control, 100)
            minWidth = dp(52)
            contentDescription = if (symbol == "−") "0.05배속 낮추기" else "0.05배속 높이기"
        }
        val minus = roundButton("−")
        val plus = roundButton("+")
        val slider = SeekBar(context).apply {
            max = PlaybackSpeedSteps.PROGRESS_MAX
            splitTrack = false
            progressTintList = android.content.res.ColorStateList.valueOf(white)
            thumbTintList = android.content.res.ColorStateList.valueOf(white)
            progressBackgroundTintList =
                android.content.res.ColorStateList.valueOf(Color.DKGRAY)
            contentDescription = "재생 속도 슬라이더"
        }
        controls.addView(minus, LinearLayout.LayoutParams(dp(52), dp(52)))
        controls.addView(slider, LinearLayout.LayoutParams(0, dp(56), 1f).apply {
            setMargins(dp(7), 0, dp(7), 0)
        })
        controls.addView(plus, LinearLayout.LayoutParams(dp(52), dp(52)))
        root.addView(controls, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(86)))

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val buttons = mutableMapOf<Int, TextView>()
        PlaybackSpeedSteps.presets.forEach { value ->
            val label = when (value) {
                100 -> "1.0"
                125 -> "1.25"
                150 -> "1.5"
                200 -> "2.0"
                else -> "3.0"
            }
            val button = makeText(label, 16f).apply {
                background = rounded(control, 28)
                isClickable = true
                contentDescription = "${label}배속으로 변경"
            }
            row.addView(button, LinearLayout.LayoutParams(0, dp(54), 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            })
            buttons[value] = button
        }
        root.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(58)).apply {
            topMargin = dp(10)
        })
        val normalLabel = makeText("Normal", 12f).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, 0, 0)
            setTextColor(Color.LTGRAY)
        }
        root.addView(normalLabel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(24)))

        var hundredths = PlaybackSpeedSteps.asHundredths(initialSpeed)
        fun apply(value: Int) {
            hundredths = PlaybackSpeedSteps.clampHundredths(value)
            speedLabel.text = String.format(Locale.US, "%.2fx", hundredths / 100.0)
            val expectedProgress = PlaybackSpeedSteps.toProgress(hundredths)
            if (slider.progress != expectedProgress) slider.progress = expectedProgress
            buttons.forEach { (speed, button) ->
                button.background = rounded(if (speed == hundredths) selected else control, 28)
                button.alpha = if (speed == hundredths) 1f else 0.85f
            }
            normalLabel.visibility = if (hundredths == 100) View.VISIBLE else View.INVISIBLE
            onChange(PlaybackSpeedSteps.asSpeed(hundredths))
        }
        minus.setOnClickListener { apply(PlaybackSpeedSteps.step(hundredths, -1)) }
        plus.setOnClickListener { apply(PlaybackSpeedSteps.step(hundredths, 1)) }
        buttons.forEach { (value, button) -> button.setOnClickListener { apply(value) } }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) apply(PlaybackSpeedSteps.fromProgress(progress))
            }
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
        // Display current setting, without causing a spurious playback speed change.
        speedLabel.text = String.format(Locale.US, "%.2fx", hundredths / 100.0)
        slider.progress = PlaybackSpeedSteps.toProgress(hundredths)
        buttons.forEach { (speed, button) ->
            button.background = rounded(if (speed == hundredths) selected else control, 28)
        }
        normalLabel.visibility = if (hundredths == 100) View.VISIBLE else View.INVISIBLE

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply { dimAmount = 0.6f; gravity = Gravity.BOTTOM }
            setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
    }
}
