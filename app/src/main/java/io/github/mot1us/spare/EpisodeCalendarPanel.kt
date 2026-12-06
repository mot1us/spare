package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** When an episode airs, from a server's premiere time. */
object EpisodeAirs {
    /**
     * A time at exactly midnight UTC is a date without a time (most guides list only the day): it is that day everywhere,
     * not the evening before west of Greenwich. Any other time is shown in this TV's time zone.
     */
    fun dateOnly(at: Long) = at % 86_400_000L == 0L
    fun day(at: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
        Instant.ofEpochMilli(at).atZone(if (dateOnly(at)) ZoneOffset.UTC else zone).toLocalDate()
    /** A recently aired, unstarted Next up episode. Midnight UTC means a local calendar day. */
    fun newlyAired(at: Long, now: Long, played: Boolean, progress: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        if (played || progress > 0L || at <= 0L || !dateOnly(at) && at > now) return false
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val age = today.toEpochDay() - day(at, zone).toEpochDay()
        return age in 0L..6L
    }
    fun time(at: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        if (dateOnly(at)) "" else Instant.ofEpochMilli(at).atZone(zone).format(DateTimeFormatter.ofPattern("h:mm a"))
    /** "Mon, Dec 7" for the rows that name the day. */
    fun label(at: Long, zone: ZoneId = ZoneId.systemDefault()): String = day(at, zone).format(DateTimeFormatter.ofPattern("EEE, MMM d"))
}

/**
 * The episodes of the shows a media server follows for the user, on a month grid like the Sports calendar: each day counts
 * its episodes, and the chosen day lists them. OK on an episode opens its show.
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class EpisodeCalendarPanel(context: Context, button: (String, () -> Unit) -> Button, private val chosen: (Entry) -> Unit, private val cancel: () -> Unit) : FrameLayout(context) {
    /** One episode: [series] names its show, [airs] is its premiere time (epoch milliseconds). */
    data class Entry(val episode: OnDemand, val series: String, val airs: Long, val watched: Boolean)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun label(size: Float) = TextView(context).apply { textSize = size; typeface = AppFont.face(); setTextColor(Color.WHITE); gravity = Gravity.CENTER_VERTICAL }
    private var month = YearMonth.now()
    var activeDate: LocalDate = LocalDate.now()
        private set
    private var entries = emptyMap<LocalDate, List<Entry>>()
    private var shown = emptyList<Entry>()
    private var http = false
    private var dates = emptyList<LocalDate>()
    private val days = mutableListOf<Button>()
    private val heading = label(13f).apply { tag = "episode-calendar-heading"; setTextColor(Color.LTGRAY) }
    private val fillStatus = label(12f).apply { tag = "episode-calendar-status"; setTextColor(Color.LTGRAY); gravity = Gravity.CENTER_VERTICAL or Gravity.END; maxLines = 1 }
    private val monthTitle = label(23f).apply { tag = "episode-calendar-month"; gravity = Gravity.CENTER; typeface = AppFont.face(true) }
    private val previous = button("‹") { changeMonth(-1) }.apply { tag = "episode-calendar-previous"; contentDescription = "Previous month" }
    private val next = button("›") { changeMonth(1) }.apply { tag = "episode-calendar-next"; contentDescription = "Next month" }
    private val today = button("Today") { month = YearMonth.now(); render(); choose(LocalDate.now()); focusDate(LocalDate.now()) }.apply { tag = "episode-calendar-today" }
    private val close = button("Close", cancel).apply { tag = "episode-calendar-close" }
    private val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val dayTitle = label(17f).apply { typeface = AppFont.face(true); tag = "episode-calendar-date" }
    private val dayStatus = label(11f).apply { setTextColor(Color.LTGRAY); maxLines = 2; tag = "episode-calendar-day-status" }
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true; visibility = INVISIBLE }
    private val list = RecyclerView(context).apply { layoutManager = TvFocus.Layout(context); itemAnimator = null; overScrollMode = OVER_SCROLL_NEVER; tag = "episode-calendar-list" }
    private val posters = LogoLoader(180, 3 * 1024 * 1024)
    private class Row(val box: LinearLayout, val poster: ImageView, val title: TextView, val detail: TextView) : RecyclerView.ViewHolder(box)
    private val adapter = object : RecyclerView.Adapter<Row>() {
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(parent: android.view.ViewGroup, type: Int): Row {
            val box = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; isFocusableInTouchMode = true; isClickable = true; setPadding(dp(8), dp(6), dp(12), dp(6))
                background = GuideTheme.background(resources.displayMetrics.density, 0x66323D4B); layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(6) } }
            val poster = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
            box.addView(poster, LinearLayout.LayoutParams(dp(40), dp(60)))
            val text = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
            val title = label(13f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = AppFont.face(true) }
            val detail = label(11f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            text.addView(title); text.addView(detail)
            box.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
            return Row(box, poster, title, detail)
        }
        override fun onBindViewHolder(holder: Row, position: Int) {
            val entry = shown[position]; val episode = entry.episode
            holder.box.tag = "episode-calendar-item:${episode.id}"
            holder.title.text = entry.series
            val code = if (episode.season > 0) "S${episode.season} E${episode.episode}" else ""
            holder.detail.text = listOf(code, episode.title, EpisodeAirs.time(entry.airs), if (entry.watched) "Watched" else "").filter { it.isNotBlank() }.joinToString(" · ")
            holder.box.contentDescription = "${holder.title.text}. ${holder.detail.text}"
            posters.bind(holder.poster, episode.poster, http)
            fun ink(active: Boolean) { holder.title.setTextColor(if (active) Color.BLACK else Color.WHITE); holder.detail.setTextColor(if (active) Color.BLACK else Color.LTGRAY) }
            ink(holder.box.hasFocus()); holder.box.setOnFocusChangeListener { _, active -> ink(active); if (active) TvFocus.center(list, holder.box) }
            holder.box.setOnClickListener { shown.getOrNull(holder.bindingAdapterPosition)?.let(chosen) }
            holder.box.setOnKeyListener { _, key, event ->
                if (key !in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) false else {
                    if (event.action == KeyEvent.ACTION_DOWN) when (key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> focusDate(activeDate)
                        KeyEvent.KEYCODE_DPAD_UP -> if (holder.bindingAdapterPosition > 0) focusRow(holder.bindingAdapterPosition - 1)
                        else -> focusRow((holder.bindingAdapterPosition + 1).coerceAtMost(shown.lastIndex))
                    }; true
                }
            }
        }
    }
    val opened get() = isVisible
    private var loading = false
    private var serverName = ""
    init {
        // Solid underneath the theme's (translucent) surface: Library's rows must not show through the grid.
        tag = "episode-calendar"; visibility = GONE; isClickable = true
        background = android.graphics.drawable.LayerDrawable(arrayOf(Color.BLACK.toDrawable(), GuideTheme.guideBackground()))
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(88), dp(18), dp(24), dp(14)) }
        val headingRow = LinearLayout(context)
        headingRow.addView(heading, LinearLayout.LayoutParams(0, dp(26), 1f)); headingRow.addView(fillStatus, LinearLayout.LayoutParams(0, dp(26), 1f))
        content.addView(headingRow, LinearLayout.LayoutParams(-1, dp(26)))
        val controls = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        controls.addView(previous, LinearLayout.LayoutParams(dp(46), dp(38)))
        controls.addView(monthTitle, LinearLayout.LayoutParams(0, dp(44), 1f))
        controls.addView(next, LinearLayout.LayoutParams(dp(46), dp(38)))
        controls.addView(today, LinearLayout.LayoutParams(dp(94), dp(38)).apply { marginStart = dp(12) })
        controls.addView(close, LinearLayout.LayoutParams(dp(94), dp(38)).apply { marginStart = dp(8) })
        content.addView(controls, LinearLayout.LayoutParams(-1, dp(50)))
        val weekdays = LinearLayout(context)
        listOf("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT").forEach { name -> weekdays.addView(label(10f).apply { text = name; gravity = Gravity.CENTER; setTextColor(Color.LTGRAY) }, LinearLayout.LayoutParams(0, dp(30), 1f)) }
        val monthArea = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(weekdays); addView(grid, LinearLayout.LayoutParams(-1, 0, 1f)) }
        val dayArea = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), 0, 0, 0) }
        dayArea.addView(dayTitle, LinearLayout.LayoutParams(-1, dp(30)))
        dayArea.addView(dayStatus, LinearLayout.LayoutParams(-1, dp(34)))
        dayArea.addView(progress, LinearLayout.LayoutParams(-1, dp(3)).apply { bottomMargin = dp(7) })
        list.adapter = adapter; dayArea.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        val body = LinearLayout(context)
        body.addView(monthArea, LinearLayout.LayoutParams(0, -1, 3f)); body.addView(dayArea, LinearLayout.LayoutParams(0, -1, 2f))
        content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        content.addView(label(10f).apply { text = "OK  Episodes     ·  Right at edge  Episodes     ·  Left  Calendar     ·  OK on an episode  Open show     ·  Back  Close"; setTextColor(Color.LTGRAY) }, LinearLayout.LayoutParams(-1, dp(20)))
        addView(content, LayoutParams(-1, -1))
        listOf(previous, next, today, close).forEach { control -> control.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_DPAD_DOWN) { if (event.action == KeyEvent.ACTION_DOWN) focusDate(if (YearMonth.from(activeDate) == month) activeDate else month.atDay(1)); true } else false
        } }
    }
    fun open(server: String, allowHttp: Boolean, date: LocalDate = activeDate.takeIf { opened } ?: LocalDate.now()) {
        serverName = server; http = allowHttp; activeDate = date; month = YearMonth.from(date); visibility = VISIBLE; posters.resume()
        render(); choose(date); focusDate(date)
    }
    fun close() { visibility = GONE; posters.pause() }
    fun closeImages() = posters.close()
    /** Every episode read so far; [done] of [total] shows have answered. */
    fun submit(values: List<Entry>, done: Int, total: Int, failed: Int) {
        entries = values.groupBy { EpisodeAirs.day(it.airs) }.mapValues { (_, day) -> day.sortedWith(compareBy({ it.airs }, { it.series }, { it.episode.season }, { it.episode.episode })) }
        loading = done < total
        heading.text = "EPISODES · ${serverName.uppercase()}"
        fillStatus.text = when { loading -> "Reading your shows… $done of $total"; failed > 0 -> "$failed ${if (failed == 1) "show" else "shows"} couldn't load"; total == 0 -> "No shows yet: add some to Favorites"; else -> "$total ${if (total == 1) "show" else "shows"}" }
        if (!opened) return
        days.forEachIndexed { index, day -> day.text = dayText(dates[index]) }
        showDay()
    }
    private fun changeMonth(amount: Long) { month = month.plusMonths(amount); render() }
    private fun render() {
        monthTitle.text = month.format(DateTimeFormatter.ofPattern("MMMM yyyy"))
        dates = SportsCalendar.days(month); grid.removeAllViews(); days.clear()
        val now = LocalDate.now()
        dates.chunked(7).forEachIndexed { week, values ->
            val row = LinearLayout(context)
            values.forEachIndexed { column, date ->
                val index = week * 7 + column
                val day = Button(context).apply {
                    tag = "episode-calendar-day:$date"; isAllCaps = false; text = dayText(date, now)
                    typeface = AppFont.face(date == now); textSize = 16f
                    isFocusableInTouchMode = true; minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                    setPadding(0, 0, 0, 0); stateListAnimator = null
                    background = GuideTheme.background(resources.displayMetrics.density, 0x44323D4B)
                    val resting = if (YearMonth.from(date) == month) Color.WHITE else Color.GRAY
                    setTextColor(resting)
                    contentDescription = date.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy")) + if (date == now) ", today" else ""
                    setOnFocusChangeListener { _, active -> setTextColor(if (active) Color.BLACK else resting); if (active && date != activeDate) choose(date) }
                    setOnClickListener { if (date != activeDate) choose(date); focusRow(0) }
                    setOnKeyListener { _, key, event ->
                        val shift = when (key) { KeyEvent.KEYCODE_DPAD_LEFT -> -1; KeyEvent.KEYCODE_DPAD_RIGHT -> 1; KeyEvent.KEYCODE_DPAD_UP -> -7; KeyEvent.KEYCODE_DPAD_DOWN -> 7; else -> 0 }
                        if (shift == 0) false else {
                            if (event.action == KeyEvent.ACTION_DOWN) {
                                val target = index + shift
                                when {
                                    key == KeyEvent.KEYCODE_DPAD_RIGHT && column == 6 -> focusRow(0)
                                    target < 0 -> previous.requestFocus()
                                    target >= days.size -> today.requestFocus()
                                    else -> days[target].requestFocus()
                                }
                            }; true
                        }
                    }
                }
                days.add(day); row.addView(day, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
            }
            grid.addView(row, LinearLayout.LayoutParams(-1, 0, 1f))
        }
    }
    /** Day number at full size; "Today" or the episode count on a smaller second line, always present so tiles keep their height. */
    private fun dayText(day: LocalDate, today: LocalDate = LocalDate.now()): CharSequence {
        val count = entries[day]?.size ?: 0
        // "Today · 1 episode" does not fit a tile on one line: today keeps just the number.
        val note = when { day == today && count > 0 -> "Today · $count"; day == today -> "Today"; count > 0 -> "$count ${if (count == 1) "episode" else "episodes"}"; else -> "" }
        val number = day.dayOfMonth.toString()
        return android.text.SpannableString("$number\n${note.ifEmpty { " " }}").apply {
            setSpan(android.text.style.RelativeSizeSpan(.62f), number.length + 1, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
    private fun choose(day: LocalDate) { activeDate = day; showDay() }
    @SuppressLint("NotifyDataSetChanged")
    private fun showDay() {
        val next = entries[activeDate].orEmpty()
        if (next != shown) { shown = next; adapter.notifyDataSetChanged() }
        dayTitle.text = activeDate.format(DateTimeFormatter.ofPattern("EEE, MMM d"))
        progress.visibility = if (loading) VISIBLE else INVISIBLE
        val noun = if (shown.size == 1) "episode" else "episodes"
        dayStatus.text = when { shown.isNotEmpty() -> "${shown.size} $noun · OK opens the show"; loading -> "Looking for episodes…"; else -> "No episodes of your shows this day." }
    }
    private fun focusRow(position: Int) {
        if (position !in shown.indices) return
        list.scrollToPosition(position)
        fun attempt(left: Int) {
            if (!opened) return
            val row = list.findViewHolderForAdapterPosition(position)?.itemView
            if (row != null) row.requestFocus() else if (left > 0) list.postOnAnimation { attempt(left - 1) }
        }; attempt(12)
    }
    private fun focusDate(date: LocalDate) { dates.indexOf(date).takeIf { it >= 0 }?.let { days[it].requestFocus() } }
    fun focusDay() = focusDate(activeDate)
}
