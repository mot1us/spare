package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ProgressBar
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.isVisible
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter

object SportsCalendar {
    fun days(month: YearMonth): List<LocalDate> {
        val first = month.atDay(1)
        val start = first.minusDays((first.dayOfWeek.value % 7).toLong())
        return List(42) { start.plusDays(it.toLong()) }
    }
}

/** A real month grid on the same translucent full-screen surface as TV settings. */
@SuppressLint("ViewConstructor", "SetTextI18n")
class SportsCalendarPanel(context: Context, button: (String, () -> Unit) -> Button,
    private val choose: (LocalDate) -> Unit, private val preview: (LocalDate, Boolean) -> Unit,
    private val gameSelected: (LocalDate, SportsGame) -> Unit, private val cancel: () -> Unit) : FrameLayout(context) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun label(size: Float) = TextView(context).apply { textSize = size; typeface = AppFont.face(); setTextColor(Color.WHITE); gravity = Gravity.CENTER_VERTICAL }
    private var month = YearMonth.now()
    var activeDate: LocalDate = LocalDate.now()
        private set
    private var inputEpoch = 0
    private var focusEpoch = 0
    private var pendingGames: Int? = null
    private var games = emptyList<SportsGame>()
    private var spoilers = SportsSpoilers()
    var scorePresentation: (SportsGame) -> SportsGame = { it }
    private val counts = linkedMapOf<LocalDate, Int>()
    /** A month went on screen: its days, for loading their games in the background (issue #16). */
    var monthShown: (List<LocalDate>) -> Unit = {}
    /** Loads the shown month again, after the leagues changed. */
    fun refill() = monthShown((1..month.lengthOfMonth()).map(month::atDay))
    /** A day's game count, loaded in the background: shown under the day number. */
    fun setCount(day: LocalDate, games: Int) {
        if (!opened || counts[day] == games) return
        counts.remove(day); counts[day] = games; while (counts.size > 93) counts.remove(counts.keys.first())
        grid.setCount(day, games)
    }
    /** The month fill began: the heading says the days are still being counted until [setCounts] reports them all. */
    fun fillStarted(total: Int) { fill = 0 to total; missingDays = 0; showHeading() }
    private var missingDays = 0
    /** A batch of day counts from the month fill: how many of its [total] days are done, and how many it gave up on ([missing]). */
    fun setCounts(batch: Map<LocalDate, Int>, done: Int, total: Int, missing: Int = 0) {
        if (!opened) return
        batch.forEach { (day, games) -> setCount(day, games) }
        fill = done to total; missingDays = missing; showHeading()
    }
    private var fill: Pair<Int, Int>? = null
    private fun showHeading() {
        heading.text = "${league.uppercase()} CALENDAR"
        val (done, total) = fill ?: (0 to 0)
        fillStatus.text = if (missingDays > 0) "$missingDays ${if (missingDays == 1) "day" else "days"} couldn't load · Refresh to retry" else if (total > 0 && done < total) "Finding each day's games… $done of $total days" else ""
    }
    private val monthTitle = label(23f).apply { tag = "sports-calendar-month"; gravity = Gravity.CENTER; typeface = AppFont.face(true) }
    private val previous = button("‹") { changeMonth(-1) }.apply { tag = "calendar-previous"; contentDescription = "Previous month" }
    private val next = button("›") { changeMonth(1) }.apply { tag = "calendar-next"; contentDescription = "Next month" }
    private val today = button("Today") { showMonth(LocalDate.now(), focus = true) }.apply { tag = "calendar-today" }
    private val agendaTitle = label(17f).apply { typeface = AppFont.face(true); tag = "calendar-games-date" }
    private val agendaStatus = label(11f).apply { setTextColor(Color.LTGRAY); maxLines = 2; tag = "calendar-games-status" }
    private val agendaProgress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true; visibility = INVISIBLE; tag = "calendar-games-loading" }
    private val openDate = button("Open in Sports") { choose(activeDate) }.apply { tag = "calendar-open-date"; setPadding(dp(6), 0, dp(6), 0) }
    private val refresh = button("Refresh") { preview(activeDate, true); if (missingDays > 0) refill() }.apply { tag = "calendar-refresh"; setPadding(dp(6), 0, dp(6), 0) }
    private val grid = CalendarMonthGrid(context, "calendar", "game", ::previewDate, ::openGames) { previous.requestFocus() }
        .apply { tag = "sports-calendar-grid" }
    private val agenda = RecyclerView(context).apply { layoutManager = TvFocus.Layout(context); itemAnimator = null; overScrollMode = OVER_SCROLL_NEVER; tag = "calendar-games" }
    private class GameRow(val box: LinearLayout, val title: TextView, val detail: TextView, val logos: List<android.widget.ImageView>) : RecyclerView.ViewHolder(box)
    // The teams' logos, as on the Sports cards (same disk copies; decoded small for these rows).
    private val logos = LogoLoader(96, 2 * 1024 * 1024, ArtworkFiles(context))
    fun closeImages() = logos.close()
    private fun renderScore(holder: GameRow, game: SportsGame) {
        val display = scorePresentation(game); val hidden = spoilers.hides(display)
        holder.title.text = if (hidden) game.title else SportsText.score(display, false)
        val now = System.currentTimeMillis()
        holder.detail.text = SportsLeagues.label(game.leagueId) + " · " + when { hidden && display.state == "post" -> "Completed"; display.status == SportsScoreDelay.WAITING -> display.status; display.live(now) -> "● LIVE · ${SportsText.clock(display, hidden).ifBlank { GuideClock.time(game.start) }}"; display.state == "pre" -> GuideClock.time(game.start); else -> SportsText.status(display, hidden, now) }
        holder.box.contentDescription = holder.title.text.toString() + ". " + holder.detail.text
    }
    fun refreshScores() { for (i in 0 until agenda.childCount) { val holder = agenda.getChildViewHolder(agenda.getChildAt(i)) as? GameRow ?: continue; games.getOrNull(holder.bindingAdapterPosition)?.let { renderScore(holder, it) } } }
    private val gameAdapter = object : RecyclerView.Adapter<GameRow>() {
        init { setHasStableIds(true) }
        override fun getItemCount() = games.size
        override fun getItemId(position: Int) = Channel.stableLongId(games[position].key)
        override fun onCreateViewHolder(parent: android.view.ViewGroup, type: Int): GameRow {
            val box = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; isFocusableInTouchMode = true; isClickable = true; setPadding(dp(8), dp(8), dp(12), dp(8)); background = GuideTheme.background(resources.displayMetrics.density, 0x66323D4B); minimumHeight = dp(80); layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(7) } }
            val crests = List(2) { android.widget.ImageView(context).apply { scaleType = android.widget.ImageView.ScaleType.FIT_CENTER; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO } }
            crests.forEach { box.addView(it, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(4) }) }
            val text = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(6), 0, 0, 0) }
            val title = label(13f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = AppFont.face(true); tag = "calendar-game-title" }
            val info = label(11f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            text.addView(title); text.addView(info, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            box.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
            return GameRow(box, title, info, crests)
        }
        override fun onBindViewHolder(holder: GameRow, position: Int) {
            val game = games[position]
            holder.box.tag = "calendar-game:${game.key}"
            renderScore(holder, game)
            // A race or tournament has one "team" (the event): its logo alone, and no empty second slot.
            holder.logos.forEachIndexed { index, view ->
                val team = game.teams.getOrNull(index)
                view.isVisible = team != null
                logos.bind(view, team?.let { game.logos[it.id].orEmpty().ifBlank { it.logo } }.orEmpty())
                view.tag = "calendar-logo:${team?.id.orEmpty()}"
            }
            fun ink(active: Boolean) { holder.title.setTextColor(if (active) GuideTheme.focusText else Color.WHITE); holder.detail.setTextColor(if (active) GuideTheme.focusText else Color.LTGRAY) }
            ink(holder.box.hasFocus()); holder.box.setOnFocusChangeListener { _, active -> ink(active); if (active) TvFocus.center(agenda, holder.box) }
            holder.box.setOnClickListener { gameSelected(activeDate, game) }
            holder.box.setOnKeyListener { _, key, event ->
                if (key !in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) false else {
                    if (event.action == KeyEvent.ACTION_DOWN) when (key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> focusDay()
                        KeyEvent.KEYCODE_DPAD_UP -> if (holder.bindingAdapterPosition <= 0) openDate.requestFocus() else focusGame(holder.bindingAdapterPosition - 1)
                        else -> focusGame((holder.bindingAdapterPosition + 1).coerceAtMost(games.lastIndex))
                    }; true
                }
            }
        }
    }
    val opened get() = isVisible
    private val heading = label(13f).apply { tag = "sports-calendar-league"; setTextColor(Color.LTGRAY) }
    // Fixed size, so its text changing while the month fills redraws only this line.
    private val fillStatus = label(12f).apply { tag = "calendar-fill-status"; setTextColor(Color.LTGRAY); gravity = Gravity.CENTER_VERTICAL or Gravity.END; maxLines = 1 }
    private val close = button("Close", cancel).apply { tag = "calendar-close" }
    private val controls = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val headingRow = LinearLayout(context)
    private val gameArea = LinearLayout(context)
    /** Up from the top controls: back to the Sports bar. */
    var up: () -> Unit = {}
    /** Names the league the calendar lists, since it lists one league at a time. */
    private var league = ""
    fun setLeague(name: String) {
        // Each day's game count belongs to the league it was counted for.
        if (name != league && league.isNotEmpty()) { counts.keys.forEach { grid.setCount(it, null) }; counts.clear() }
        league = name; showHeading()
    }
    fun focusDay() = grid.focusDay()
    /**
     * Keeps the controls and the games list out from under the small video preview in the top-right corner
     * ([area] in this view's coordinates; null without a preview).
     */
    fun keepClearOf(area: android.graphics.Rect?) {
        val clear = if (area == null) 0 else (width - area.left + dp(8)).coerceAtLeast(0)
        controls.setPadding(0, 0, clear, 0); headingRow.setPadding(0, 0, clear, 0)
        val games = android.graphics.Rect(0, 0, gameArea.width, gameArea.height)
        if (gameArea.parent != null) offsetDescendantRectToMyCoords(gameArea, games)
        val top = if (area == null || area.left >= games.right) 0 else (area.bottom - games.top + dp(6)).coerceIn(0, gameArea.height / 2)
        gameArea.setPadding(dp(18), top, 0, 0)
    }
    init {
        tag = "sports-calendar"; visibility = GONE
        // It opens under the Sports bar, on the guide's own background.
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(6), dp(4), dp(8)) }
        headingRow.addView(heading, LinearLayout.LayoutParams(0, dp(26), 1f)); headingRow.addView(fillStatus, LinearLayout.LayoutParams(0, dp(26), 1f))
        content.addView(headingRow, LinearLayout.LayoutParams(-1, dp(26)))
        controls.addView(previous, LinearLayout.LayoutParams(dp(46), dp(38)))
        controls.addView(monthTitle, LinearLayout.LayoutParams(0, dp(44), 1f))
        controls.addView(next, LinearLayout.LayoutParams(dp(46), dp(38)))
        controls.addView(today, LinearLayout.LayoutParams(dp(94), dp(38)).apply { marginStart = dp(12) })
        controls.addView(close, LinearLayout.LayoutParams(dp(94), dp(38)).apply { marginStart = dp(8) })
        listOf(previous, next, today, close).forEach { control -> control.setOnKeyListener { _, key, event ->
            when (key) {
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) focusDay(); true }
                KeyEvent.KEYCODE_DPAD_UP -> { if (event.action == KeyEvent.ACTION_DOWN) up(); true }
                else -> false
            }
        } }
        content.addView(controls, LinearLayout.LayoutParams(-1, dp(50)))
        val weekdays = LinearLayout(context)
        listOf("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT").forEach { name -> weekdays.addView(label(10f).apply { text = name; gravity = Gravity.CENTER; setTextColor(Color.LTGRAY) }, LinearLayout.LayoutParams(0, dp(30), 1f)) }
        val monthArea = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(weekdays); addView(grid, LinearLayout.LayoutParams(-1, 0, 1f)) }
        gameArea.apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), 0, 0, 0) }
        gameArea.addView(agendaTitle, LinearLayout.LayoutParams(-1, dp(30)))
        gameArea.addView(agendaStatus, LinearLayout.LayoutParams(-1, dp(34)))
        gameArea.addView(agendaProgress, LinearLayout.LayoutParams(-1, dp(3)).apply { bottomMargin = dp(7) })
        val gameControls = LinearLayout(context).apply { isBaselineAligned = false }
        gameControls.addView(openDate, LinearLayout.LayoutParams(0, dp(36), 2f).apply { marginEnd = dp(6) }); gameControls.addView(refresh, LinearLayout.LayoutParams(0, dp(36), 1f))
        gameArea.addView(gameControls, LinearLayout.LayoutParams(-1, dp(44)))
        agenda.adapter = gameAdapter; gameArea.addView(agenda, LinearLayout.LayoutParams(-1, 0, 1f))
        val body = LinearLayout(context)
        body.addView(monthArea, LinearLayout.LayoutParams(0, -1, 3f)); body.addView(gameArea, LinearLayout.LayoutParams(0, -1, 2f))
        content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        listOf(openDate, refresh).forEach { control -> control.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_DPAD_LEFT) { if (event.action == KeyEvent.ACTION_DOWN) { if (key == KeyEvent.KEYCODE_DPAD_LEFT) focusDay() else focusGame(0) }; true } else false
        } }
        content.addView(label(10f).apply { text = "OK  Games     ·  OK on a game  Options     ·  Left  Calendar     ·  Up  Sports bar     ·  Back  Close"; setTextColor(Color.LTGRAY) }, LinearLayout.LayoutParams(-1, dp(20)))
        addView(content, LayoutParams(-1, -1))
    }
    fun open(date: LocalDate) {
        pendingGames = null; ++focusEpoch; visibility = VISIBLE
        showMonth(date, focus = true)
    }
    private fun changeMonth(amount: Long) = showMonth(month.plusMonths(amount).atDay(1), focus = false)
    private fun showMonth(date: LocalDate, focus: Boolean) {
        month = YearMonth.from(date)
        monthTitle.text = month.format(DateTimeFormatter.ofPattern("MMMM yyyy"))
        grid.show(month, date, counts::get)
        previewDate(date)
        refill()
        if (focus) focusDay()
    }
    private fun openGames() {
        if (games.isNotEmpty()) focusGame(0) else { pendingGames = inputEpoch; openDate.requestFocus() }
    }
    private fun previewDate(day: LocalDate) {
        if (day != activeDate) { val count = games.size; games = emptyList(); if (count > 0) gameAdapter.notifyItemRangeRemoved(0, count); pendingGames = null; ++focusEpoch }
        activeDate = day; agendaTitle.text = day.format(DateTimeFormatter.ofPattern("EEE, MMM d"))
        preview(day, false)
    }
    fun submit(day: LocalDate, next: List<SportsGame>, loading: Boolean, failed: Boolean, hidden: SportsSpoilers) {
        if (!opened || day != activeDate) return
        val before = games; val previousSpoilers = spoilers; val changed = before != next || previousSpoilers != hidden; spoilers = hidden
        if (changed) {
            val diff = androidx.recyclerview.widget.DiffUtil.calculateDiff(object : androidx.recyclerview.widget.DiffUtil.Callback() {
                override fun getOldListSize() = before.size
                override fun getNewListSize() = next.size
                override fun areItemsTheSame(a: Int, b: Int) = before[a].key == next[b].key
                override fun areContentsTheSame(a: Int, b: Int) = before[a] == next[b] && previousSpoilers == hidden
            })
            games = next; diff.dispatchUpdatesTo(gameAdapter)
        }
        if (!loading && !failed) setCount(day, next.size)
        agendaProgress.visibility = if (loading) VISIBLE else INVISIBLE
        val noun = if (next.size == 1) "game" else "games"
        agendaStatus.text = when { loading && next.isEmpty() -> "Loading games…"; loading -> "${next.size} saved $noun · Updating…"; failed && next.isEmpty() -> "Games unavailable · Refresh to retry"; failed -> "${next.size} saved $noun · Some leagues unavailable"; next.isEmpty() -> "No ${league.ifEmpty { "games" }} games on this date".replace("games games", "games"); else -> "${next.size} $noun" + league.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty() }
        if (!loading && next.isNotEmpty() && pendingGames == inputEpoch) { pendingGames = null; focusGame(0) }
    }
    private fun focusGame(position: Int) {
        if (position !in games.indices) return
        val token = ++focusEpoch; val input = inputEpoch; val key = games[position].key
        agenda.scrollToPosition(position)
        fun attempt(left: Int) {
            if (!opened || token != focusEpoch || input != inputEpoch || games.getOrNull(position)?.key != key) return
            val row = agenda.findViewHolderForAdapterPosition(position)?.itemView
            if (row != null) row.requestFocus() else if (left > 0) agenda.postOnAnimation { attempt(left - 1) }
        }; attempt(12)
    }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) ++inputEpoch
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_MENU) { if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) cancel(); return true }
        return super.dispatchKeyEvent(event)
    }
}
