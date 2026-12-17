package dev.streamshelf.app

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * A compact HH:MM:SS editor. The two ':' characters are labels, not editable
 * text. Tapping an individual number selects both digits for instant overwrite.
 */
object TimeRangeDialog {
    private data class TimeInput(val root: LinearLayout, val digits: List<EditText>) {
        fun value(): String = digits.joinToString(":") {
            it.text.toString().ifBlank { "0" }.padStart(2, '0')
        }

        fun invalidField(): EditText? {
            for (i in 1..2) {
                val n = digits[i].text.toString().toIntOrNull()
                if (n == null || n !in 0..59) return digits[i]
            }
            return null
        }
    }

    fun show(activity: Activity, youtube: Boolean = false, confirm: (ArrayList<String>) -> Unit) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        fun makeTimeInput(label: String): TimeInput {
            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val fields = mutableListOf<EditText>()
            for (i in 0..2) {
                if (i > 0) {
                    root.addView(TextView(activity).apply {
                        text = ":"
                        textSize = 17f
                        gravity = Gravity.CENTER
                        setTextColor(Color.DKGRAY)
                    }, LinearLayout.LayoutParams(dp(7), dp(48)))
                }
                val segment = arrayOf("시", "분", "초")[i]
                val input = EditText(activity).apply {
                    setSingleLine(true)
                    inputType = InputType.TYPE_CLASS_NUMBER
                    imeOptions = EditorInfo.IME_ACTION_NEXT
                    filters = arrayOf(InputFilter.LengthFilter(if (youtube && i == 0) 5 else 2))
                    gravity = Gravity.CENTER
                    textSize = 16f
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(0, 0, 0, 0)
                    setText("00")
                    contentDescription = "$label $segment"
                    setSelectAllOnFocus(true)
                    // On an already focused field, tapping still selects both
                    // digits. Android's regular caret placement is inconvenient
                    // for this fixed-width time editor.
                    setOnClickListener { selectAll() }
                    setOnFocusChangeListener { _, focused ->
                        if (!focused && text.length < 2) {
                            setText(text.toString().ifBlank { "0" }.padStart(2, '0'))
                        }
                    }
                }
                root.addView(input, LinearLayout.LayoutParams(
                    0, dp(48), 1f
                ))
                fields.add(input)
            }
            return TimeInput(root, fields)
        }

        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
            isFocusableInTouchMode = true
        }
        wrap.addView(TextView(activity).apply {
            text = if (youtube) "라이브는 방송 시작을 00:00:00으로 보고 이미 지난 구간을 입력하세요."
                else "시 : 분 : 초를 누르면 숫자 전체가 선택됩니다."
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setPadding(0, 0, 0, dp(10))
        })

        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val ranges = mutableListOf<Pair<TimeInput, TimeInput>>()
        val headers = mutableListOf<TextView>()

        fun updateHeaders() {
            headers.forEachIndexed { index, title ->
                title.text = "구간 ${index + 1}"
            }
        }

        fun addRow() {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(2), 0, dp(9))
            }
            val bar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val caption = TextView(activity).apply {
                textSize = 13f
                setTextColor(Color.DKGRAY)
            }
            headers.add(caption)
            bar.addView(caption, LinearLayout.LayoutParams(
                0, dp(34), 1f
            ))
            val start = makeTimeInput("시작")
            val end = makeTimeInput("종료")
            ranges.add(start to end)

            val remove = Button(activity).apply {
                text = "−"
                contentDescription = "구간 삭제"
                minWidth = 0
                minimumWidth = 0
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    if (ranges.size > 1) {
                        ranges.remove(start to end)
                        headers.remove(caption)
                        rows.removeView(row)
                        updateHeaders()
                    }
                }
            }
            bar.addView(remove, LinearLayout.LayoutParams(dp(40), dp(34)))
            row.addView(bar)

            val times = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            times.addView(start.root, LinearLayout.LayoutParams(
                0, dp(48), 1f
            ))
            times.addView(TextView(activity).apply {
                text = " ~ "
                textSize = 16f
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(24), dp(48)))
            times.addView(end.root, LinearLayout.LayoutParams(
                0, dp(48), 1f
            ))
            row.addView(times)
            rows.addView(row)
            updateHeaders()
        }

        addRow()
        wrap.addView(rows)
        wrap.addView(Button(activity).apply {
            text = "+ 구간 추가"
            setOnClickListener {
                if (ranges.size < 12) addRow()
            }
        })

        val scroll = ScrollView(activity).apply {
            addView(wrap)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("시간 지정 다운로드")
            .setView(scroll)
            .setNegativeButton("취소", null)
            .setPositiveButton("다운로드", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val sections = arrayListOf<String>()
                var error: EditText? = null
                var reason = ""
                for ((start, end) in ranges) {
                    val a = TimeRanges.parse(start.value())
                    val b = TimeRanges.parse(end.value())
                    val bad = start.invalidField() ?: end.invalidField()
                    if (bad != null || a == null || b == null || b <= a) {
                        error = bad ?: end.digits.last()
                        reason = if (bad != null) "분과 초는 00~59만 입력할 수 있어요."
                            else "종료 시간은 시작 시간보다 늦어야 해요."
                        break
                    }
                    sections.add("*" + TimeRanges.format(a) + "-" + TimeRanges.format(b))
                }
                if (error != null) {
                    error?.error = reason
                    error?.requestFocus()
                } else {
                    dialog.dismiss()
                    confirm(sections)
                }
            }
        }
        dialog.show()
    }
}
