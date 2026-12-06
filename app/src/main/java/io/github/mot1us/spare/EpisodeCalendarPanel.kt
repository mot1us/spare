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
    private val entries = mutableMapOf<LocalDate, List<Entry>>()
    private val order = compareBy<Entry>({ it.airs }, { it.series }, { it.episode.season }, { it.episode.episode })
    val episodeCount get() = entries.values.sumOf { it.size }
    private var focusEpoch = 0
    private var returnId: String? = null
    private var shown = emptyList<Entry>()
    private var http = false
    private val heading = label(13f).apply { tag = "episode-calendar-heading"; setTextColor(Color.LTGRAY) }
    private val fillStatus = label(12f).apply { tag = "episode-calendar-status"; setTextColor(Color.LTGRAY); gravity = Gravity.CENTER_VERTICAL or Gravity.END; maxLines = 1 }
    private val monthTitle = label(23f).apply { tag = "episode-calendar-month"; gravity = Gravity.CENTER; typeface = AppFont.face(true) }
    private val previous = button("‹") { changeMonth(-1) }.apply { tag = "episode-calendar-previous"; contentDescription = "Previous month" }
    private val next = button("›") { changeMonth(1) }.apply { tag = "episode-calendar-next"; contentDescription = "Next month" }
    private val today = button("Today") { showMonth(LocalDate.now(), focus = true) }.apply { tag = "episode-calendar-today" }
    private val close = button("Close", cancel).apply { tag = "episode-calendar-close" }
    private val grid = CalendarMonthGrid(context, "episode-calendar", "episode", ::choose, ::openEpisodes) { previous.requestFocus() }
    var retryAction: () -> Unit = {}
    private val retry = button("Retry missing shows") { grid.focusDay(); retryAction() }.apply {
        tag = "episode-calendar-retry"; visibility = GONE
        setOnKeyListener { _, key, event ->
            when (key) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (event.action == KeyEvent.ACTION_DOWN) grid.focusDay(); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) focusRow(0); true }
                else -> false
            }
        }
    }
    private val dayTitle = label(17f).apply { typeface = AppFont.face(true); tag = "episode-calendar-date" }
    private val dayStatus = label(11f).apply { setTextColor(Color.LTGRAY); maxLines = 2; tag = "episode-calendar-day-status" }
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true; visibility = INVISIBLE }
    private val list = RecyclerView(context).apply { layoutManager = TvFocus.Layout(context); itemAnimator = null; overScrollMode = OVER_SCROLL_NEVER; tag = "episode-calendar-list" }
    private val posters = LogoLoader(180, 3 * 1024 * 1024)
    private class Row(val box: LinearLayout, val poster: ImageView, val title: TextView, val detail: TextView) : RecyclerView.ViewHolder(box)
    private val adapter = object : RecyclerView.Adapter<Row>() {
        init { setHasStableIds(true) }
        override fun getItemCount() = shown.size
        override fun getItemId(position: Int) = Channel.stableLongId(shown[position].episode.id)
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
            fun ink(active: Boolean) { holder.title.setTextColor(if (active) GuideTheme.focusText else Color.WHITE); holder.detail.setTextColor(if (active) GuideTheme.focusText else Color.LTGRAY) }
            ink(holder.box.hasFocus()); holder.box.setOnFocusChangeListener { _, active -> ink(active); if (active) TvFocus.center(list, holder.box) }
            holder.box.setOnClickListener { shown.getOrNull(holder.bindingAdapterPosition)?.let(chosen) }
            holder.box.setOnKeyListener { _, key, event ->
                if (key !in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) false else {
                    if (event.action == KeyEvent.ACTION_DOWN) when (key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> grid.focusDay()
                        KeyEvent.KEYCODE_DPAD_UP -> if (holder.bindingAdapterPosition > 0) focusRow(holder.bindingAdapterPosition - 1) else if (retry.isVisible) retry.requestFocus()
                        else -> focusRow((holder.bindingAdapterPosition + 1).coerceAtMost(shown.lastIndex))
                    }; true
                }
            }
        }
    }
    val opened get() = isVisible
    private var loading = false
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
        dayArea.addView(retry, LinearLayout.LayoutParams(-1, dp(36)).apply { bottomMargin = dp(8) })
        list.adapter = adapter; dayArea.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        val body = LinearLayout(context)
        body.addView(monthArea, LinearLayout.LayoutParams(0, -1, 3f)); body.addView(dayArea, LinearLayout.LayoutParams(0, -1, 2f))
        content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        content.addView(label(10f).apply { text = "OK  Episodes     ·  Right at edge  Episodes     ·  Left  Calendar     ·  OK on an episode  Open show     ·  Back  Close"; setTextColor(Color.LTGRAY) }, LinearLayout.LayoutParams(-1, dp(20)))
        addView(content, LayoutParams(-1, -1))
        listOf(previous, next, today, close).forEach { control -> control.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_DPAD_DOWN) { if (event.action == KeyEvent.ACTION_DOWN) grid.focusDay(); true } else false
        } }
    }
    fun open(server: String, allowHttp: Boolean, restore: Entry? = null) {
        http = allowHttp; visibility = VISIBLE; posters.resume()
        heading.text = "EPISODES · ${server.uppercase()}"
        // A spillover day can belong to either month's grid. Preserve the month the viewer was browsing.
        val date = restore?.let { EpisodeAirs.day(it.airs) } ?: LocalDate.now()
        showMonth(date, focus = true, keepMonth = restore != null && date == activeDate)
        returnId = restore?.episode?.id
        restoreRow()
    }
    fun close() { cancelFocus(); visibility = GONE; posters.pause() }
    fun closeImages() = posters.close()
    fun clearEntries() {
        cancelFocus(); entries.clear()
        val count = shown.size
        shown = emptyList()
        if (count > 0) adapter.notifyItemRangeRemoved(0, count)
    }
    /** A worker grouped just the newly fetched show. Only its air dates need sorting and new labels. */
    fun submit(added: Map<LocalDate, List<Entry>>, done: Int, total: Int, failed: Int, missingLists: Boolean = false) {
        for ((date, batch) in added) {
            val combined = (entries[date].orEmpty() + batch).distinctBy { it.episode.id }.sortedWith(order)
            entries[date] = combined
            if (opened) grid.setCount(date, combined.size)
        }
        val wasLoading = loading
        loading = done < total
        retry.isVisible = !loading && (failed > 0 || missingLists)
        fillStatus.text = when {
            loading -> "Reading your shows… $done of $total"
            failed > 0 -> "$failed ${if (failed == 1) "show" else "shows"} couldn't load"
            missingLists -> if (total == 0) "Show lists unavailable" else "Some lists unavailable"
            total == 0 -> "No shows yet · Add some to Favorites"
            else -> "$total ${if (total == 1) "show" else "shows"}"
        }
        if (opened && (activeDate in added || !loading || !wasLoading)) { showDay(); restoreRow() }
    }
    private fun changeMonth(amount: Long) = showMonth(month.plusMonths(amount).atDay(1), focus = false)
    private fun showMonth(date: LocalDate, focus: Boolean, keepMonth: Boolean = false) {
        if (!keepMonth) month = YearMonth.from(date)
        monthTitle.text = month.format(DateTimeFormatter.ofPattern("MMMM yyyy"))
        grid.show(month, date) { entries[it]?.size }
        choose(date)
        if (focus) grid.focusDay()
    }
    private fun choose(day: LocalDate) { cancelFocus(); activeDate = day; showDay() }
    private fun openEpisodes() { if (shown.isEmpty() && retry.isVisible) retry.requestFocus() else focusRow(0) }
    @SuppressLint("NotifyDataSetChanged")
    private fun showDay() {
        val next = entries[activeDate].orEmpty()
        if (next !== shown) { shown = next; adapter.notifyDataSetChanged() }
        dayTitle.text = activeDate.format(DateTimeFormatter.ofPattern("EEE, MMM d"))
        progress.visibility = if (loading) VISIBLE else INVISIBLE
        val noun = if (shown.size == 1) "episode" else "episodes"
        dayStatus.text = when {
            shown.isNotEmpty() -> "${shown.size} $noun · OK opens the show"
            loading -> "Looking for episodes…"
            retry.isVisible -> "Schedule incomplete · OK for Retry"
            else -> "No episodes of your shows this day."
        }
    }
    /** A warm return can focus the episode immediately. After a refresh, wait for that show only until the next key. */
    private fun restoreRow() {
        val id = returnId ?: return
        val position = shown.indexOfFirst { it.episode.id == id }
        if (position >= 0 || !loading) returnId = null
        if (position >= 0) focusRow(position)
    }
    private fun cancelFocus() { ++focusEpoch; returnId = null }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) cancelFocus()
        return super.dispatchKeyEvent(event)
    }
    private fun focusRow(position: Int) {
        val id = shown.getOrNull(position)?.episode?.id ?: return
        val token = ++focusEpoch
        list.scrollToPosition(position)
        fun attempt(left: Int) {
            if (!opened || token != focusEpoch || !hasFocus()) return
            val current = if (shown.getOrNull(position)?.episode?.id == id) position else shown.indexOfFirst { it.episode.id == id }
            if (current < 0) return
            val row = list.findViewHolderForAdapterPosition(current)?.itemView
            if (row?.tag == "episode-calendar-item:$id") row.requestFocus()
            else if (left > 0) { if (current != position) list.scrollToPosition(current); list.postOnAnimation { attempt(left - 1) } }
        }
        attempt(12)
    }
}
