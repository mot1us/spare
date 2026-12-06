package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.KeyEvent
import android.widget.Button
import android.widget.LinearLayout
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter

/** The day under the cursor drives the agenda. It stays marked when the cursor leaves the grid. */
@SuppressLint("ViewConstructor", "SetTextI18n")
internal class CalendarMonthGrid(
    context: Context, private val prefix: String, private val noun: String,
    private val preview: (LocalDate) -> Unit, private val openList: () -> Unit, private val up: () -> Unit,
) : LinearLayout(context) {
    private val days = mutableListOf<Button>()
    private var dates = emptyList<LocalDate>()
    private var selectedIndex = -1
    private var theme: List<Any>? = null
    private var today = LocalDate.now()
    private val longDate = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy")

    init { orientation = VERTICAL }

    fun show(month: YearMonth, active: LocalDate, count: (LocalDate) -> Int?) {
        today = LocalDate.now()
        dates = SportsCalendar.days(month)
        selectedIndex = dates.indexOf(active)
        val signature = GuideTheme.signature
        if (theme != signature) { buildCells(); theme = signature }
        val states = arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_selected), intArrayOf())
        fun ink(resting: Int) = ColorStateList(states, intArrayOf(GuideTheme.focusText, Color.WHITE, resting))
        val regular = ink(Color.WHITE)
        val adjacent = ink(0xFFB2BBC6.toInt())
        dates.forEachIndexed { index, date ->
            val day = days[index]
            day.tag = "$prefix-day:$date"
            day.typeface = AppFont.face(date == today)
            day.isSelected = index == selectedIndex
            day.setTextColor(if (YearMonth.from(date) == month) regular else adjacent)
            label(day, date, count(date))
        }
    }

    /** Every month uses six weeks. Only a new theme needs new buttons and focus backgrounds. */
    private fun buildCells() {
        val density = resources.displayMetrics.density
        val gap = (3 * density).toInt()
        removeAllViews(); days.clear()
        repeat(6) {
            val row = LinearLayout(context)
            repeat(7) {
                val index = days.size
                val day = Button(context).apply {
                    isAllCaps = false
                    isFocusableInTouchMode = true; stateListAnimator = null
                    minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                    setPadding(0, 0, 0, gap); includeFontPadding = false; maxLines = 2
                    setAutoSizeTextTypeUniformWithConfiguration(11, 16, 1, TypedValue.COMPLEX_UNIT_SP)
                    background = GuideTheme.background(density, 0x44323D4B, 0xFF3D5066.toInt(), marker = true)
                    setOnFocusChangeListener { _, focused -> if (focused) select(index) }
                    setOnClickListener { select(index); openList() }
                    setOnKeyListener { _, key, event -> move(index, key, event) }
                }
                days.add(day)
                row.addView(day, LayoutParams(0, -1, 1f).apply { setMargins(gap, gap, gap, gap) })
            }
            addView(row, LayoutParams(-1, 0, 1f))
        }
    }

    private fun select(index: Int) {
        if (index == selectedIndex) return
        days.getOrNull(selectedIndex)?.isSelected = false
        selectedIndex = index
        days[index].isSelected = true
        preview(dates[index])
    }

    fun focusDay() { days.getOrNull(selectedIndex)?.requestFocus() }

    fun setCount(date: LocalDate, count: Int?) {
        val tile = days.getOrNull(dates.indexOf(date)) ?: return
        label(tile, date, count)
    }

    /** Reserve the second line before any results arrive. Keep the full count in the spoken label. */
    private fun label(tile: Button, date: LocalDate, count: Int?) {
        val number = date.dayOfMonth.toString()
        val total = count?.takeIf { it > 0 }?.let { "$it $noun" + if (it == 1) "" else "s" }
        val caption = when {
            date != today -> total.orEmpty()
            total == null -> "Today"
            else -> "Today · $count"
        }
        tile.text = SpannableString("$number\n${caption.ifEmpty { "\u00A0" }}").apply {
            setSpan(RelativeSizeSpan(.62f), number.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        tile.contentDescription = date.format(longDate) + (if (date == today) ", today" else "") + total?.let { ", $it" }.orEmpty()
    }

    private fun move(index: Int, key: Int, event: KeyEvent): Boolean {
        val target = when (key) {
            KeyEvent.KEYCODE_DPAD_LEFT -> index - 1
            KeyEvent.KEYCODE_DPAD_RIGHT -> index + 1
            KeyEvent.KEYCODE_DPAD_UP -> index - 7
            KeyEvent.KEYCODE_DPAD_DOWN -> index + 7
            else -> return false
        }
        // Holding Down at the bottom should never wrap into the toolbar.
        if (event.action == KeyEvent.ACTION_DOWN) when {
            key == KeyEvent.KEYCODE_DPAD_RIGHT && index % 7 == 6 -> openList()
            target < 0 -> up()
            target < days.size -> days[target].requestFocus()
        }
        return true
    }
}
