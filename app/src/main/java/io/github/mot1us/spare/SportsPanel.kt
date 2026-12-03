package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** Fixed-size Sports home. Asset/score updates never rebuild navigation or open streams on focus. */
@SuppressLint("SetTextI18n", "ViewConstructor")
class SportsPanel(context: Context, private val button: (String, () -> Unit) -> Button, chooseTeams: () -> Unit,
    private val chooseTeam: (String?) -> Unit, private val select: (SportsGame) -> Unit,
    private val focused: (SportsGame) -> Unit, filters: () -> Unit, private val leave: () -> Unit) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun label(size: Float) = TextView(context).apply { textSize = size; typeface = AppFont.face(); setTextColor(Color.WHITE) }
    /** The cog at the end of the bar: every Sports setting, leagues and teams included. */
    val settingsButton = android.widget.ImageButton(context).apply {
        tag = "sports-settings"; contentDescription = "Sports settings"; setImageResource(R.drawable.ic_settings)
        scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE; isFocusableInTouchMode = true; stateListAnimator = null
        setPadding(dp(8), dp(8), dp(8), dp(8)); setOnClickListener { chooseTeams() }
    }
    /** The cog's colors, like the buttons beside it. */
    fun themeSettingsButton() {
        settingsButton.background = GuideTheme.background(resources.displayMetrics.density, Color.rgb(30, 30, 30)); settingsButton.imageTintList = GuideTheme.ink()
    }
    private val liveButton = button("Top games") { selectSchedule("live") }.apply { tag = "sports-live"; isSelected = true }
    private val todayButton = button("Today") { selectSchedule("today") }.apply { tag = "sports-today" }
    /** Followed teams' games across every league: this past week's results, live now, and the coming week. */
    private val myTeamsButton = button("My teams") { selectSchedule("followed") }.apply { tag = "sports-my-teams" }
    private val dateButton = button("Calendar") { chooseDate() }.apply { tag = "sports-date" }
    private val scheduleOptions = listOf(liveButton, todayButton, myTeamsButton, dateButton)
    /** The single filter row: when (schedule), which league, then settings. Left/Right walk it in order. */
    private val filterBar = LinearLayout(context).apply { tag = "sports-filter-bar"; gravity = Gravity.CENTER_VERTICAL }
    private val leagueChoices = LinearLayout(context).apply { tag = "sports-league-rail"; gravity = Gravity.CENTER_VERTICAL }
    private val leagueScroll = object : android.widget.HorizontalScrollView(context) {
        // Keep a focused league clear of the edge cues so its neighbour peeks in, showing there is more.
        override fun computeScrollDeltaToGetChildRectOnScreen(rect: android.graphics.Rect): Int {
            val room = android.graphics.Rect(rect); room.inset(-dp(44), 0); return super.computeScrollDeltaToGetChildRectOnScreen(room)
        }
    }.apply {
        isFocusable = false; isHorizontalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER; addView(leagueChoices)
        setOnScrollChangeListener { _, _, _, _, _ -> updateLeagueEdges() }
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateLeagueEdges() }
    }
    /** Edge cues that appear only when more leagues are hidden off that side of the row. */
    private fun leagueEdge(start: Boolean) = TextView(context).apply {
        tag = if (start) "sports-league-more-left" else "sports-league-more-right"
        text = if (start) "‹" else "›"; textSize = 26f; typeface = AppFont.face(true); setTextColor(Color.WHITE); includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL or if (start) Gravity.START else Gravity.END
        setPadding(dp(if (start) 2 else 0), 0, dp(if (start) 0 else 2), dp(2)); isFocusable = false; visibility = INVISIBLE
        contentDescription = if (start) "More leagues to the left" else "More leagues to the right"
        background = GradientDrawable(if (start) GradientDrawable.Orientation.LEFT_RIGHT else GradientDrawable.Orientation.RIGHT_LEFT, intArrayOf(0xFF0E1622.toInt(), 0xE60E1622.toInt(), 0x000E1622))
    }
    private val leagueMoreLeft = leagueEdge(true)
    private val leagueMoreRight = leagueEdge(false)
    private val leagueArea = FrameLayout(context).apply {
        addView(leagueScroll, FrameLayout.LayoutParams(-1, -1))
        addView(leagueMoreLeft, FrameLayout.LayoutParams(dp(36), -1, Gravity.START))
        addView(leagueMoreRight, FrameLayout.LayoutParams(dp(36), -1, Gravity.END))
    }
    private fun updateLeagueEdges() {
        leagueMoreLeft.visibility = if (leagueScroll.canScrollHorizontally(-1)) VISIBLE else INVISIBLE
        leagueMoreRight.visibility = if (leagueScroll.canScrollHorizontally(1)) VISIBLE else INVISIBLE
    }
    private val leagueControls = linkedMapOf<String, Button>()
    private var availableLeagues = emptySet<String>()
    private var selectedLeague: String? = null
    private val leaguePositions = mutableMapOf<String, Pair<String?, android.os.Parcelable?>>()
    private var restoreLeagueLayout: android.os.Parcelable? = null
    private var restoringLeague = false
    var leagueSelected: (String) -> Unit = {}
    private val filtersButton = button("Stream quality", filters).apply { tag = "sports-filters"; visibility = GONE }
    private val actionRow = LinearLayout(context).apply { tag = "sports-actions"; visibility = GONE }
    private val hero = FrameLayout(context).apply { tag = "sports-hero"; clipToOutline = true }
    private val heroSkeleton = SportsLoadingView(context).apply { hero = true; visibility = GONE }
    private val backdrop = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = .65f; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val heroBadge = label(9f).apply { tag = "sports-hero-badge"; typeface = AppFont.face(true); includeFontPadding = false }
    private val heroTitle = label(17f).apply { tag = "sports-hero-title"; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = AppFont.face(true); includeFontPadding = false }
    private val heroRecords = label(11f).apply { tag = "sports-hero-records"; maxLines = 1; visibility = GONE }
    private val heroScore = label(18f).apply { tag = "sports-hero-score"; typeface = AppFont.face(true); includeFontPadding = false }
    private val heroDetail = label(10f).apply { tag = "sports-hero-detail"; maxLines = 2; setTextColor(Color.LTGRAY); includeFontPadding = false; ellipsize = android.text.TextUtils.TruncateAt.END }
    private val credit = label(8f).apply { maxLines = 1; gravity = Gravity.END; setTextColor(Color.LTGRAY) }
    private val heroContent = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(5), dp(182), dp(5)) }
    private val crests = FrameLayout(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0x002E4060, 0x8845688F.toInt(), 0xAA122136.toInt())) }
    private val crestViews = List(2) { index -> ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER; alpha = .88f; rotation = if (index == 0) -8f else 8f
        crests.addView(this, FrameLayout.LayoutParams(dp(125), dp(125), if (index == 0) Gravity.TOP or Gravity.START else Gravity.BOTTOM or Gravity.END).apply { topMargin = dp(if (index == 0) -12 else 0); bottomMargin = dp(if (index == 1) -12 else 0) })
    } }
    private val findStreams = button("Find streams") { focusedCoverage()?.let { watchCoverage(it); return@button }; if (remembered == REDZONE) watchRedZone() else featured?.let { if (it.live(System.currentTimeMillis())) watchBest(it) else select(it) } }.apply { tag = "sports-watch" }
    private val reminder = button("Remind me") { featured?.takeIf { it.state == "pre" }?.let { toggleReminder(it); updateReminder(it) } }.apply { tag = "sports-reminder"; isEnabled = false }
    var findRedZone: () -> Unit = {}
    var watchRedZone: () -> Unit = { findRedZone() }
    val redZoneResults get() = watchMode && matchingKey == REDZONE
    val redZoneFocused get() = remembered == REDZONE
    private val chooseStreams = button("Choose stream") { focusedCoverage()?.let { chooseCoverage(it); return@button }; if (remembered == REDZONE) findRedZone() else featured?.let(select) }.apply { tag = "sports-choose-stream" }
    /** Live golf, tennis, racing and fights found in the guide, shown after the games on Live now. */
    private var displayedCoverage = emptyList<SportsCoverage>()
    var watchCoverage: (SportsCoverage) -> Unit = {}
    var chooseCoverage: (SportsCoverage) -> Unit = {}
    private fun focusedCoverage() = displayedCoverage.firstOrNull { it.key == remembered }
    private var actionsOpen = false
    var hasReminder: (SportsGame) -> Boolean = { false }
    var toggleReminder: (SportsGame) -> Unit = {}
    var watchBest: (SportsGame) -> Unit = {}
    var playOnSelection: () -> Boolean = { false }
    private var streamSummaries = emptyMap<String, String>()
    private var cardReplays = emptyMap<String, SportsReplay>()
    private var replayChecking: String? = null
    private var replayChecked = emptySet<String>()
    private var replayTried = emptySet<String>()
    /** The game on the playing channel (its two teams) and that channel's label, when Spare knows it. */
    var playingStream: () -> Pair<Set<String>, String>? = { null }
    var returnToPlaying: () -> Unit = {}
    fun refreshStreams() = refreshCardStreams()
    private fun cardStream(game: SportsGame): String = if (scorePresentation(game).state != "post")
        SportsBrowseWork.withPlaying(streamSummaries[game.key].orEmpty(), game, playingStream(), System.currentTimeMillis())
        else if (hasReplay(game)) cardReplays.getValue(game.key).let { "▶ Play replay · ${it.channel.name}\nCatch-up confirmed" }
        else if (replayChecking == game.key) CHECKING_CATCHUP
        else if (game.key in replayChecked) "Replay not found"
        else if (game.key in replayTried) "No replay found yet"
        else if (SportsReplays.eligible(game, archiveWindowDays, System.currentTimeMillis())) CATCHUP_PENDING
        else "No catch-up available"
    /** Text that only says a card's game is still being looked up: the card shows its loading bar instead. */
    private fun streamLooking(game: SportsGame, text: String): Boolean =
        if (scorePresentation(game).state == "post") text == CHECKING_CATCHUP || text == CATCHUP_PENDING
        else game.live(System.currentTimeMillis()) && (text.isEmpty() || text == FIND_STREAM || text.startsWith("Finding stream") || text == CHECKING_NAMES)
    fun updateReplayDiscovery(checkingKey: String?, checked: Set<String>, tried: Set<String> = emptySet()) {
        if (replayChecking == checkingKey && replayChecked == checked && replayTried == tried) return
        replayChecking = checkingKey; replayChecked = checked.toSet(); replayTried = tried.toSet()
        refreshCardStreams(); featured?.let(::refreshHeroBadge)
    }
    fun updateCardReplays(replays: Map<String, SportsReplay>) {
        if (cardReplays == replays) return
        cardReplays = replays.toMap(); refreshCardStreams(); featured?.let(::refreshHeroBadge)
    }
    fun confirmReplay(game: SportsGame, replay: SportsReplay) = updateCardReplays(cardReplays + (game.key to replay))
    private fun refreshCardStreams() {
        for (i in 0 until rows.childCount) {
            val holder = rows.getChildViewHolder(rows.getChildAt(i)) as? GameCard ?: continue
            val game = games.getOrNull(holder.bindingAdapterPosition) ?: continue
            val next = cardStream(game)
            holder.stream.show(next, streamLooking(game, next))
            styleBadge(holder.badge, game, holder.box.hasFocus())
            describeCard(holder, game)
        }
    }
    private fun updateReminder(game: SportsGame) {
        reminder.isVisible = actionsOpen && game.state == "pre"
        reminder.isEnabled = game.state == "pre"
        reminder.text = if (hasReminder(game)) "Reminder set" else "Remind me"
    }
    private var nostalgiaLoading = false
    private val progress = TuningBar(context).apply { isIndeterminate = true; tag = "sports-loading"; visibility = INVISIBLE }
    private val headerTitle = label(13f).apply { typeface = AppFont.face(true); text = "Sports" }
    private val contextLine = label(10f).apply { tag = "sports-context"; setTextColor(Color.LTGRAY); maxLines = 1 }
    private val streamsHeader = LinearLayout(context).apply { tag = "sports-stream-header"; gravity = Gravity.CENTER_VERTICAL; visibility = GONE }
    private val status = label(10f).apply { tag = "sports-status"; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(Color.LTGRAY) }
    private val matchNotice = label(13f).apply { tag = "sports-match-notice"; visibility = GONE; maxLines = 2; setPadding(dp(10), dp(6), dp(10), dp(6)); background = GuideTheme.glass(resources.displayMetrics.density) }
    private val empty = label(13f).apply { tag = "sports-empty"; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(8), dp(4), dp(8), dp(4)) }
    private var scrolling = false
    private val rows = RecyclerView(context).apply { layoutManager = object : GridLayoutManager(context, COLUMNS) {
        override fun requestChildRectangleOnScreen(parent: RecyclerView, child: View, rect: android.graphics.Rect, immediate: Boolean, focusedChildVisible: Boolean) = false
        override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
            // Pre-build half a screen of cards only while scrolling. When a league or date
            // replaces every card, laying out the extra rows doubled the work of that frame.
            val extra = if (scrolling) height / 2 else 0
            extraLayoutSpace[0] = extra; extraLayoutSpace[1] = extra
        }
    }; itemAnimator = null; preserveFocusAfterLayout = false; overScrollMode = OVER_SCROLL_NEVER; tag = "sports-games"; setItemViewCacheSize(8); isFocusableInTouchMode = true
        setHasFixedSize(true)
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) { scrolling = newState != RecyclerView.SCROLL_STATE_IDLE }
        })
    }
    private val gridFocus = SportsGridFocus(rows)
    private val gridArea = FrameLayout(context)
    private val skeleton = SportsLoadingView(context).apply { tag = "sports-skeleton"; visibility = GONE }
    private val scrollHint = label(10f).apply { tag = "sports-scroll-hint"; gravity = Gravity.CENTER; setTextColor(Color.LTGRAY); importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES; visibility = INVISIBLE }
    private fun updateScrollHint() {
        val layout = rows.layoutManager as GridLayoutManager
        val up = rows.canScrollVertically(-1); val down = rows.canScrollVertically(1)
        scrollHint.visibility = if (!watchMode && !initialReveal && rows.isVisible && (up || down)) VISIBLE else INVISIBLE
        val first = layout.findFirstVisibleItemPosition().coerceAtLeast(0) + 1
        val last = (layout.findLastVisibleItemPosition() + 1).coerceAtLeast(first).coerceAtMost(cards.itemCount)
        scrollHint.text = listOfNotNull(if (up) "↑ Scroll up" else null, "$first–$last of ${cards.itemCount}", if (down) "Scroll down ↓" else null).joinToString("    ·    ")
    }
    private val streams = RecyclerView(context).apply { layoutManager = TvFocus.Layout(context); itemAnimator = null; preserveFocusAfterLayout = false; overScrollMode = OVER_SCROLL_NEVER; tag = "sports-streams"; visibility = GONE }
    /** Calm stand-in rows while channels are searched, instead of an empty list under a jumping counter. */
    private val streamsSkeleton = SportsLoadingView(context).apply { streamRows = true; tag = "sports-streams-skeleton"; visibility = GONE }
    private val streamsArea = FrameLayout(context).apply { visibility = GONE }
    private val sections = LinearLayout(context).apply { orientation = VERTICAL; clipChildren = false }
    private val body = FrameLayout(context).apply { clipChildren = false }
    private var calendar: View? = null
    private var calendarLeagues: Set<String> = emptySet()
    /** Leagues added to the selected one with Hold OK (issue #8): Today and the calendar list them together. */
    private var mixLeagues: Set<String> = emptySet()
    /** Hold OK on a league button: add it to the selected league, or take it out again. */
    var leagueHeld: (String) -> Unit = {}
    fun setLeagueMix(extra: Set<String>) { mixLeagues = extra; markLeagues(); setTextChanged(headerTitle, leagueTitle()) }
    private fun shownLeagues(): Set<String> = selectedLeague?.let { setOf(it) + mixLeagues }.orEmpty()
    private fun leagueTitle() = shownLeagues().takeIf { it.isNotEmpty() }?.let(SportsLeagues::names) ?: "Sports"
    /** Down from the bar while the calendar is open goes into it. */
    var calendarFocus: () -> Unit = {}
    val calendarOpen get() = calendar?.isVisible == true
    /**
     * The calendar opens under the bar, over the cards, so the bar stays on screen: it shows Calendar and the league the
     * calendar lists, and switching league or view works from there as on the other views.
     */
    fun showCalendar(view: View, leagues: Set<String>) {
        if (calendar !== view) { calendar?.let(body::removeView); (view.parent as? ViewGroup)?.removeView(view); body.addView(view, FrameLayout.LayoutParams(-1, -1)); calendar = view }
        view.visibility = VISIBLE
        sections.visibility = INVISIBLE; calendarLeagues = leagues; markSchedule(); markLeagues()
    }
    fun hideCalendar() {
        calendar?.visibility = GONE; calendarLeagues = emptySet()
        sections.visibility = VISIBLE; markSchedule(); markLeagues()
    }
    fun focusDateButton() { gridFocus.cancel(); ++focusEpoch; dateButton.requestFocus() }
    private var searchProgress = 0
    private fun setSearching(on: Boolean) { streamsSkeleton.isVisible = on; if (!on) searchProgress = 0 }
    private val artworkFiles = ArtworkFiles(context)
    // Decoded at about the size they are shown (crests 125 dp, card logos about 75 dp, the banner photo behind text at
    // 65%): every new picture is copied to the video chip, and oversized ones made Sports browsing miss most frames
    // on an onn 4K Pro.
    private val logos = LogoLoader(256, 6 * 1024 * 1024, artworkFiles)
    private val cardLogos = LogoLoader(160, 6 * 1024 * 1024, artworkFiles).apply { trace = "Crest" }
    private val pictures = LogoLoader(960, 8 * 1024 * 1024, artworkFiles)
    private val artwork = SportsArtwork(context) { key, url, attribution -> showArtwork(key, url, attribution) }
    var archiveWindowDays = 0
        set(value) { if (field != value) { field = value; refreshCardStreams() } }
    private var spoilers = SportsSpoilers()
    var scorePresentation: (SportsGame) -> SportsGame = { it }
    // Only a finished game's picture can give the result away; a live game's is its preview.
    private fun artworkHidden(game: SportsGame) = spoilers.completed && game.state == "post"
    fun scoresHidden(game: SportsGame) = spoilers.hides(scorePresentation(game))
    fun scoreText(game: SportsGame) = if (scoresHidden(game)) game.title else SportsText.score(scorePresentation(game), false)
    fun statusText(game: SportsGame) = SportsText.status(scorePresentation(game), scoresHidden(game), System.currentTimeMillis())
    fun refreshScores() {
        for (i in 0 until rows.childCount) {
            val holder = rows.getChildViewHolder(rows.getChildAt(i)) as? GameCard ?: continue
            val game = games.getOrNull(holder.bindingAdapterPosition) ?: continue
            holder.game = game; renderCardText(holder, game, holder.box.hasFocus())
        }
        featured?.let(::refreshHeroScores)
    }
    fun setSpoilers(hidden: SportsSpoilers) {
        if (spoilers == hidden) return
        spoilers = hidden; cards.notifyItemRangeChanged(0, cards.itemCount); featured?.let { showHero(it); if (!artworkHidden(it)) artwork.request(it) }
    }
    private var replayMode = false
    private var replays = emptyList<SportsReplay>()
    var watchReplay: (SportsReplay) -> Unit = {}
    private var games = emptyList<SportsGame>()
    private var gameKeys = emptyList<String>()
    private var gameIds = LongArray(0)
    private var gamePositions = emptyMap<String, Int>()
    private var cardsClosed = false
    @Volatile private var cardsRequest = 0
    var cardsReady: () -> Unit = {}
    private data class CardUpdate(val request: Int, val before: List<SportsGame>, val beforeKeys: List<String>, val next: List<SportsGame>, val redZone: Boolean, val first: Boolean, val hadFocus: Boolean, val input: Int, val focus: Int, val anchor: String?,
        val beforeCoverage: List<SportsCoverage> = emptyList(), val coverage: List<SportsCoverage> = emptyList(), val focusedKey: String? = null)
    private val cardDiffWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task -> Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "spare-card-diff") }
    private val cardUpdates by lazy { LatestTask<CardUpdate>(cardDiffWorker) { update ->
        if (update.request == cardsRequest) {
            val keys = update.next.map { it.key } + update.coverage.map { it.key } + if (update.redZone) listOf(REDZONE) else emptyList()
            fun before(i: Int): Any? = update.before.getOrNull(i) ?: update.beforeCoverage.getOrNull(i - update.before.size)
            fun next(i: Int): Any? = update.next.getOrNull(i) ?: update.coverage.getOrNull(i - update.next.size)
            val ids = LongArray(keys.size) { Channel.stableLongId(keys[it]) }
            val positions = keys.withIndex().associate { it.value to it.index }
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = update.beforeKeys.size
                override fun getNewListSize() = keys.size
                override fun areItemsTheSame(a: Int, b: Int) = update.beforeKeys[a] == keys[b]
                override fun areContentsTheSame(a: Int, b: Int) = before(a) == next(b)
                override fun getChangePayload(a: Int, b: Int): Any? {
                    val before = update.before.getOrNull(a); val next = update.next.getOrNull(b)
                    return if (before != null && next != null && before.teams == next.teams && before.logos == next.logos) SCORE_PAYLOAD else null
                }
            })
            post { if (!cardsClosed && update.request == cardsRequest) publishCards(update, keys, ids, positions, diff) }
        }
    } }
    private var featured: SportsGame? = null
    private var remembered: String? = null
    private var followed = emptySet<String>()
    private var enabledLeagues = SportsLeagues.byId.keys
    private val loadHeroArt = Runnable { featured?.takeUnless(::artworkHidden)?.let { game ->
        artwork.request(game)
    } }
    fun setLeagues(leagues: Set<String>) { enabledLeagues = leagues }
    fun setAvailableLeagues(leagues: Set<String>) {
        if (availableLeagues == leagues) return
        val focus = leagueChoices.findFocus()?.tag
        availableLeagues = leagues.toSet(); leagueChoices.removeAllViews(); leagueControls.clear()
        SportsLeagues.all.filter { it.id in leagues }.forEach { league ->
            val control = button(league.name) { leagueSelected(league.id) }.apply {
                // Hold OK adds or removes the league; the button pops so the change shows while the cursor is still on it.
                setOnLongClickListener { leagueHeld(league.id); pop(this); true }
                tag = "sports-league:${league.id}"; textSize = 11f; isSelected = league.id in (if (calendarOpen) calendarLeagues else shownLeagues())
                text = league.name
                contentDescription = league.name + if (isSelected) ", selected" else ""
                leagueChoices.addView(this, LayoutParams(-2, dp(34)).apply { marginEnd = dp(6) })
            }
            leagueControls[league.id] = control
        }
        leagueControls.values.forEach(::barKeys)
        if (focus != null) leagueChoices.findViewWithTag<View>(focus)?.requestFocus()
    }
    @SuppressLint("NotifyDataSetChanged")
    fun setLeagueFilter(league: String?) {
        if (selectedLeague == league) return
        selectedLeague?.let { leaguePositions[it] = remembered to rows.layoutManager?.onSaveInstanceState() }
        val hadFocus = rows.hasFocus()
        gridFocus.cancel(); ++focusEpoch; ++cardsRequest; removeCallbacks(settleGameFocus); removeCallbacks(loadHeroArt)
        selectedLeague = league; remembered = leaguePositions[league]?.first; restoreLeagueLayout = leaguePositions[league]?.second; restoringLeague = true
        games = emptyList(); gameKeys = emptyList(); gameIds = LongArray(0); gamePositions = emptyMap(); displayedRedZone = false; displayedCoverage = emptyList(); cards.notifyDataSetChanged()
        featured = null; initialReveal = true; loadingGames = true; pendingEnter = false
        showGames(); loading(league?.let { "Loading ${SportsLeagues.label(it)}…" } ?: "Finding live games…")
        markLeagues()
        if (hadFocus) focusLeagueFilter()
    }
    private fun pop(view: View) {
        view.animate().cancel(); view.scaleX = 1f; view.scaleY = 1f
        view.animate().scaleX(1.12f).scaleY(1.12f).setDuration(110).withEndAction { view.animate().scaleX(1f).scaleY(1f).setDuration(160).start() }.start()
    }
    /** The selected league's button is marked (an accent line, not a tick); with the calendar open, the league it lists. */
    private fun markLeagues() {
        val marked = if (calendarOpen) calendarLeagues else shownLeagues()
        leagueControls.forEach { (id, control) ->
            control.isSelected = id in marked; control.text = SportsLeagues.label(id)
            control.contentDescription = SportsLeagues.label(id) + if (control.isSelected) ", selected" else ""
        }
    }
    private fun focusSelectedLeague() {
        // Live now and My teams have no league selected: the cursor rests on that button itself.
        val target = leagueControls[selectedLeague] ?: (if (selectedLeague == null) listOf(liveButton, myTeamsButton).firstOrNull { it.isSelected } else null) ?: leagueControls.values.firstOrNull() ?: settingsButton
        target.requestFocus(); leagueScroll.post { leagueScroll.requestChildRectangleOnScreen(target, android.graphics.Rect(0, 0, target.width, target.height), false) }
    }
    private fun barControls(): List<View> = scheduleOptions + leagueControls.values + settingsButton
    /** Bar: Left/Right move along the row (Left at the start leaves to app navigation), Down enters the games. */
    private fun barKeys(view: View) = view.setOnKeyListener { _, key, event ->
        if (key !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) return@setOnKeyListener false
        if (event.action == KeyEvent.ACTION_DOWN) {
            val row = barControls(); val index = row.indexOf(view)
            when (key) {
                KeyEvent.KEYCODE_DPAD_LEFT -> if (index <= 0) leave() else row[index - 1].requestFocus()
                KeyEvent.KEYCODE_DPAD_RIGHT -> row.getOrNull(index + 1)?.requestFocus()
                KeyEvent.KEYCODE_DPAD_DOWN -> if (calendarOpen) calendarFocus() else if (watchMode && filtersButton.isShown) filtersButton.requestFocus() else focusGames()
            }
        }
        true
    }
    fun focusLeagueFilter() { gridFocus.cancel(); ++focusEpoch; focusSelectedLeague() }
    private fun selectSchedule(value: String) {
        showGames()
        chooseTeam(value)
    }
    fun resetLeagueBrowse() { leaguePositions.clear(); restoreLeagueLayout = null; remembered = null; pendingEnter = false; showGames(); focusLeagueFilter() }
    private var focusedGame: SportsGame? = null
    private val settleGameFocus = Runnable {
        val key = focusedGame?.key
        val current = gamePositions[key]?.let(games::getOrNull)
        current?.takeIf { rows.findFocus()?.tag == it.key && browsingGames && isShown }?.let {
            focusedGame = it; showHero(it); focused(it)
        }
    }
    private fun focusGame(game: SportsGame, position: Int) {
        // A card Spare put the cursor on is not the viewer's place; see [placeAt].
        if (chosenByViewer(position)) remembered = game.key
        focusedGame = game
        removeCallbacks(settleGameFocus); removeCallbacks(loadHeroArt)
        // Highlight immediately; only refresh hero/metadata once remote repeats settle.
        postDelayed(settleGameFocus, 90)
    }
    fun visibleGameKeys(): Set<String> {
        val layout = rows.layoutManager as GridLayoutManager
        val first = layout.findFirstVisibleItemPosition(); val last = layout.findLastVisibleItemPosition()
        if (first < 0 || last < first) return games.take(COLUMNS).mapTo(hashSetOf()) { it.key }
        return (first..last.coerceAtMost(first + COLUMNS * 2 - 1)).mapNotNull { games.getOrNull(it)?.key }.toSet()
    }
    private var displayedRedZone = false
    private var redZoneSummary = "Finding RedZone…"
    fun updateRedZone(channels: List<Channel>, quality: Map<String, VideoInfo>) {
        val summary = channels.firstOrNull()?.let { it.name + it.qualityTag(quality[it.id]).takeIf { tag -> tag.isNotEmpty() }?.let { tag -> "  ·  $tag" }.orEmpty() } ?: "Select to check provider guide"
        if (summary == redZoneSummary) return
        redZoneSummary = summary
        for (i in 0 until rows.childCount) (rows.getChildViewHolder(rows.getChildAt(i)) as? GameCard)?.takeIf { it.box.tag == REDZONE }?.let { it.stream.show(summary, false) }
        if (remembered == REDZONE) heroDetail.text = summary
    }
    private var initialReveal = true
    private var scope: String? = null
    private var focusEpoch = 0
    private var pendingEnter = false
    private var pendingInput = 0
    private var loadingGames = true
    private var inputEpoch = 0
    private var streamEntry = false
    private var streamInput = 0
    var chooseDate: () -> Unit = {}
    override fun dispatchKeyEvent(event: KeyEvent): Boolean { if (event.action == KeyEvent.ACTION_DOWN) ++inputEpoch; return super.dispatchKeyEvent(event) }
    private var matchingKey: String? = null
    private var preview = false
    private var streamsList = emptyList<Channel>()
    private var streamLabels: (Channel) -> String = { it.name }
    private var watchMode = false
    val watching get() = watchMode
    val browsingGames get() = !watchMode && !actionsOpen
    fun showingStreams(game: SportsGame) = watchMode && matchingKey == game.key
    var watchChannel: (Channel) -> Unit = {}
    var secondChannel: (Channel) -> Unit = {}
    var presentationChanged: (() -> Unit)? = null
    private val cards = object : RecyclerView.Adapter<GameCard>() {
        init { setHasStableIds(true) }
        override fun getItemCount() = games.size + displayedCoverage.size + if (displayedRedZone) 1 else 0
        override fun getItemId(position: Int) = gameIds[position]
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GameCard {
            val cardHeight = dp(CARD_HEIGHT_DP)
            val box = LinearLayout(context).apply { orientation = VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(4)); isFocusableInTouchMode = true; isClickable = true; layoutParams = RecyclerView.LayoutParams(-1, cardHeight).apply { marginEnd = dp(8); bottomMargin = dp(8) } }
            val badge = label(8f).apply { typeface = AppFont.face(true); gravity = Gravity.CENTER; includeFontPadding = false; setSingleLine() }
            val title = LinearLayout(context).apply { orientation = VERTICAL }
            val teamNames = List(2) { label(12f).apply { setSingleLine(); includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = AppFont.face(true) } }
            val teamRecords = List(2) { label(9f).apply { setSingleLine(); includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), 0, 0, 0) } }
            repeat(2) { index -> title.addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(teamNames[index], LayoutParams(0, -1, 1f)); addView(teamRecords[index], LayoutParams(-2, -1))
            }, LayoutParams(-1, dp(17))) }
            val detail = label(9f).apply { setSingleLine(); includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL; ellipsize = android.text.TextUtils.TruncateAt.END }
            val date = label(9f).apply { setSingleLine(); includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL; ellipsize = android.text.TextUtils.TruncateAt.END }
            val stream = CardStreamLine(context).apply { textSize = 9f; typeface = AppFont.face(); setTextColor(Color.WHITE); setSingleLine(); includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL; ellipsize = android.text.TextUtils.TruncateAt.END }
            val poster = FrameLayout(context).apply { background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF172B40.toInt(), 0xFF344258.toInt())); clipChildren = true }
            val scoreLine = LinearLayout(context).apply { gravity = Gravity.CENTER }
            val scoreValues = List(2) { label(12f).apply { gravity = Gravity.CENTER; setSingleLine(); includeFontPadding = false; typeface = AppFont.face(true) } }
            scoreLine.addView(scoreValues[0], LayoutParams(dp(28), -1)); scoreLine.addView(label(10f).apply { text = "–"; gravity = Gravity.CENTER; setTextColor(0xFFB6C6D6.toInt()) }, LayoutParams(dp(8), -1)); scoreLine.addView(scoreValues[1], LayoutParams(dp(28), -1))
            val scoreMessage = label(9f).apply { gravity = Gravity.CENTER; setSingleLine(); typeface = AppFont.face(true); visibility = GONE }
            // Scores keep a fixed slot; a message such as "Score unavailable" widens it instead of clipping.
            val scoreboard = FrameLayout(context).apply { minimumWidth = dp(64); addView(scoreLine, FrameLayout.LayoutParams(-1, -1)); addView(scoreMessage, FrameLayout.LayoutParams(-2, -1, Gravity.CENTER).apply { marginStart = dp(4); marginEnd = dp(4) }) }
            val logos = List(2) { ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(dp(7), dp(3), dp(7), dp(3)) } }
            val crests = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                addView(logos[0], LayoutParams(0, -1, 1f)); addView(logos[1], LayoutParams(0, -1, 1f))
            }
            poster.addView(crests, FrameLayout.LayoutParams(-1, -1))
            val footer = LinearLayout(context).apply {
                tag = "sports-card-footer"; gravity = Gravity.CENTER_VERTICAL
                addView(badge, LayoutParams(dp(54), -1)); addView(scoreboard, LayoutParams(-2, -1)); addView(detail, LayoutParams(0, -1, 1f).apply { marginStart = dp(3) })
            }
            // The banner runs to the card's edges (inside its 1 dp border), not inside the card's padding.
            box.clipToPadding = false
            box.addView(poster, LayoutParams(-1, dp(57)).apply { marginStart = -dp(7); marginEnd = -dp(7); topMargin = -dp(3); bottomMargin = dp(2) })
            box.addView(title, LayoutParams(-1, dp(34)))
            box.addView(date, LayoutParams(-1, dp(11)))
            box.addView(stream, LayoutParams(-1, dp(14)))
            box.addView(footer, LayoutParams(-1, dp(15)))
            val special = label(24f).apply { text = "REDZONE"; typeface = AppFont.face(true); gravity = Gravity.CENTER; visibility = GONE; setTextColor(0xFFF2D9D9.toInt()) }; poster.addView(special, FrameLayout.LayoutParams(-1, -1))
            return GameCard(box, badge, title, teamNames, teamRecords, scoreValues, scoreLine, scoreMessage, detail, date, stream, logos, special, poster)
        }
        override fun onBindViewHolder(holder: GameCard, position: Int) {
            val game = games.getOrNull(position)
            holder.game = game; holder.textState = null; holder.dateStart = Long.MIN_VALUE; holder.palette = 0; holder.posterPalette = 0
            if (game == null) { displayedCoverage.getOrNull(position - games.size)?.let { bindCoverage(holder, it) } ?: bindRedZone(holder); return }
            holder.special.visibility = GONE; holder.box.tag = game.key; holder.badge.tag = "sports-badge:${game.key}"; holder.title.tag = "sports-card-teams:${game.key}"
            holder.poster.tag = "sports-card-banner:${game.key}"; holder.detail.tag = "sports-card-live-detail:${game.key}"; holder.scoreMessage.tag = "sports-card-score-message:${game.key}"; holder.date.tag = "sports-card-date:${game.key}"
            repeat(2) { index -> holder.teamNames[index].tag = "sports-card-team-name:${game.key}:$index"; holder.teamRecords[index].tag = "sports-card-team-record:${game.key}:$index"; holder.scoreValues[index].tag = "sports-card-score:${game.key}:$index" }
            drawCard(holder, game)
            holder.stream.tag = "sports-coverage:${game.key}"
            renderCardText(holder, game, holder.box.hasFocus())
            holder.box.setOnFocusChangeListener { box, active -> lift(box, active); currentCardGame(holder)?.let { current -> renderCardText(holder, current, active); if (active) focusGame(current, holder.bindingAdapterPosition) } }
            holder.box.setOnClickListener { currentCardGame(holder)?.let { openGame(it) } }; holder.box.setOnLongClickListener { currentCardGame(holder)?.let(::openGameActions); true }
            cardKeys(holder)
        }
        override fun onBindViewHolder(holder: GameCard, position: Int, payloads: MutableList<Any>) {
            val game = games.getOrNull(position)
            if (payloads.isEmpty() || game == null) onBindViewHolder(holder, position)
            else { holder.game = game; renderCardText(holder, game, holder.box.hasFocus()) }
        }
    }
    var streamSource: (Channel) -> Source? = { null }
    var streamFavorites: () -> Set<String> = { emptySet() }
    private val channelLogos = LogoLoader(96, 1024 * 1024, artworkFiles)
    // Use the Guide's actual row renderer so themes, spacing, logos and focus stay consistent.
    private val streamRows = GuideAdapter(context, channelLogos, { streamSource(it) }, { Guide.EMPTY }, { streamFavorites() },
        { GuideTimeline.live(System.currentTimeMillis()) },
        { channel -> if (replayMode) replays.firstOrNull { it.channel.id == channel.id }?.let(watchReplay) else watchChannel(channel) },
        { channel -> if (!replayMode) secondChannel(channel) }, {}, { _, _ -> }, ::focusLeagueFilter,
        { id, direction, _ -> val next = streamsList.indexOfFirst { it.id == id } + direction; if (next < 0) focusStreamsHeader() else if (next in streamsList.indices) focusStream(next) },
        { channel ->
            val title = replays.firstOrNull { replayMode && it.channel.id == channel.id }?.programme?.title ?: featured?.title ?: "NFL RedZone"
            title to streamLabels(channel).replace(channel.name, "").split('·', '\n').map { it.trim().removePrefix("★").trim() }.filter { it.isNotEmpty() }.joinToString(" · ")
        })
    private val streamAdapter = object : RecyclerView.Adapter<StreamCard>() {
        init { setHasStableIds(true) }
        override fun getItemCount() = streamsList.size
        override fun getItemId(position: Int) = streamsList[position].rowId
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = StreamCard(streamRows.Row(context))
        override fun onBindViewHolder(holder: StreamCard, position: Int) {
            val channel = streamsList[position]
            holder.play.channel = channel; holder.play.tag = "sports-stream:${channel.id}"; holder.play.appearance()
        }
    }
    init {
        // Cards scrolled past the top must not be drawn over the spotlight above them.
        rows.clipToPadding = false
        orientation = VERTICAL; tag = "sports-panel"; visibility = GONE
        // Rail: Up/Down between leagues and Settings, stay at the ends, Left app navigation, Right content.
        // Schedule: only Down moves to content. Picker: Up/Down options, Left or Back closes, Right stays.
        // Cards: adjacent rows/columns, Up from the top row goes to Schedule, Left edge to selected league.
        // Hero actions: horizontal, Left edge returns to scope, Up to Schedule, Down stays.
        // Stream quality: Up Schedule, Down first stream, Left scope. Streams use vertical
        // rows, Up from the first goes to Quality or Schedule, Left scope, Right stays.
        scheduleOptions.forEach { filterBar.addView(it, LayoutParams(-2, dp(34)).apply { marginEnd = dp(6) }) }
        filterBar.addView(View(context).apply { setBackgroundColor(0x40FFFFFF) }, LayoutParams(dp(1), dp(22)).apply { marginStart = dp(4); marginEnd = dp(10) })
        filterBar.addView(leagueArea, LayoutParams(0, dp(36), 1f))
        filterBar.addView(settingsButton, LayoutParams(dp(36), dp(34)).apply { marginStart = dp(8) })
        scheduleOptions.forEach(::barKeys); barKeys(settingsButton); themeSettingsButton()
        addView(filterBar, LayoutParams(-1, dp(40)))
        // Below the bar: the cards, streams and their headers, or the calendar over them (see [showCalendar]).
        body.addView(sections, FrameLayout.LayoutParams(-1, -1)); addView(body, LayoutParams(-1, 0, 1f))
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(headerTitle, LayoutParams(-2, -2).apply { marginEnd = dp(10) })
        header.addView(contextLine, LayoutParams(0, -2, 1f))
        sections.addView(header, LayoutParams(-1, dp(20)))
        hero.background = GuideTheme.glass(resources.displayMetrics.density); hero.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        hero.addView(crests, FrameLayout.LayoutParams(dp(205), -1, Gravity.END))
        hero.addView(View(context).apply { background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xF5091019.toInt(), 0xB0091019.toInt(), 0x00091019)) }, FrameLayout.LayoutParams(-1, -1))
        heroContent.addView(heroBadge); heroContent.addView(heroTitle); heroContent.addView(heroRecords); heroContent.addView(heroScore); heroContent.addView(heroDetail)
        hero.addView(heroContent, FrameLayout.LayoutParams(-1, -1)); hero.addView(credit, FrameLayout.LayoutParams(-1, dp(16), Gravity.BOTTOM).apply { marginEnd = dp(8) })
        hero.addView(heroSkeleton, FrameLayout.LayoutParams(-1, -1))
        sections.addView(hero, LayoutParams(-1, dp(104)).apply { bottomMargin = dp(5) })
        listOf(findStreams, chooseStreams, reminder).forEach { actionRow.addView(it, LayoutParams(-2, dp(30)).apply { marginEnd = dp(8) }) }
        hero.addView(actionRow, FrameLayout.LayoutParams(-1, dp(30), Gravity.BOTTOM).apply {
            marginStart = dp(12); bottomMargin = dp(3)
        })
        val actions = listOf(findStreams, chooseStreams, reminder)
        actions.forEach { view -> view.setOnKeyListener { _, key, event ->
            val visible = actions.filter { it.isShown && it.isEnabled }; val index = visible.indexOf(view)
            when (key) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (event.action == KeyEvent.ACTION_DOWN) { if (index > 0) visible[index - 1].requestFocus() else leave() }; true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (event.action == KeyEvent.ACTION_DOWN && index < visible.lastIndex) visible[index + 1].requestFocus(); true }
                KeyEvent.KEYCODE_DPAD_UP -> { if (event.action == KeyEvent.ACTION_DOWN) focusLeagueFilter(); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> true
                else -> false
            }
        } }
        streamsHeader.addView(LinearLayout(context).apply {
            orientation = VERTICAL; gravity = Gravity.CENTER_VERTICAL
            addView(status, LayoutParams(-1, dp(22)))
            addView(progress, LayoutParams(-1, dp(3)))
        }, LayoutParams(0, -1, 1f))
        streamsHeader.addView(filtersButton, LayoutParams(dp(132), dp(32)).apply { marginStart = dp(8) })
        sections.addView(streamsHeader, LayoutParams(-1, dp(36)))
        filtersButton.setOnKeyListener { _, key, event ->
            if (key in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (event.action == KeyEvent.ACTION_DOWN) when (key) {
                    KeyEvent.KEYCODE_DPAD_UP -> focusLeagueFilter()
                    KeyEvent.KEYCODE_DPAD_DOWN -> if (streamsList.isNotEmpty()) focusStream(0)
                    KeyEvent.KEYCODE_DPAD_LEFT -> leave()
                }
                true
            } else false
        }
        sections.addView(matchNotice, LayoutParams(-1, -2))
        sections.addView(empty, LayoutParams(-1, dp(32))); empty.visibility = GONE
        rows.adapter = cards; streams.adapter = streamAdapter
        // A league switch clears every card; keep enough spare cards that the next league
        // rebinds existing views instead of building ~15 new view trees in one frame.
        rows.recycledViewPool.setMaxRecycledViews(0, 24)
        gridArea.addView(rows, FrameLayout.LayoutParams(-1, -1)); gridArea.addView(skeleton, FrameLayout.LayoutParams(-1, -1)); sections.addView(gridArea, LayoutParams(-1, 0, 1f)); streamsArea.addView(streams, FrameLayout.LayoutParams(-1, -1)); streamsArea.addView(streamsSkeleton, FrameLayout.LayoutParams(-1, -1)); sections.addView(streamsArea, LayoutParams(-1, 0, 1f))
        sections.addView(scrollHint, LayoutParams(-1, dp(16)))
        rows.addOnScrollListener(object : RecyclerView.OnScrollListener() { override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) { updateScrollHint() } })
        rows.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateScrollHint() }
        rows.setOnKeyListener { _, key, event ->
            if (rows.isFocused && key in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
                if (event.action == KeyEvent.ACTION_DOWN) moveCard(gridFocus.targetPosition ?: gamePositions[remembered] ?: 0, key)
                true
            } else false
        }

        heroTitle.text = "Your sports"; heroDetail.text = "Live games, final scores and upcoming matchups."; findStreams.isEnabled = false
    }
    private fun focusStreamsHeader() {
        if (filtersButton.isShown) filtersButton.requestFocus() else focusLeagueFilter()
    }
    private fun heroActions(visible: Boolean) {
        actionRow.isVisible = visible
        heroContent.setPadding(dp(14), dp(5), dp(if (preview) 330 else 182), dp(if (visible) 34 else 5))
        heroDetail.maxLines = 1
        heroTitle.maxLines = if (visible) 1 else 2
    }
    private fun cardKeys(holder: GameCard) { holder.box.setOnKeyListener { _, key, event ->
        if (key !in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) false else {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val at = gridFocus.targetPosition ?: holder.bindingAdapterPosition
                if (at != RecyclerView.NO_POSITION) moveCard(at, key)
            }; true
        }
    } }
    private fun moveCard(at: Int, key: Int) {
        when (key) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (at % COLUMNS == 0) { gridFocus.cancel(); leave() } else focusAt(at - 1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (at % COLUMNS < COLUMNS - 1 && at + 1 < cards.itemCount) focusAt(at + 1)
            KeyEvent.KEYCODE_DPAD_UP -> if (at < COLUMNS) { gridFocus.cancel(); focusLeagueFilter() } else focusAt(at - COLUMNS)
            KeyEvent.KEYCODE_DPAD_DOWN -> if (at + COLUMNS < cards.itemCount) focusAt(at + COLUMNS)
        }
    }
    fun openGameActions(game: SportsGame) { showGames(); openGame(game, direct = false) }
    private fun openGame(game: SportsGame, direct: Boolean = true) {
        remembered = game.key
        if (direct && game.state == "post") {
            cardReplays[game.key]?.takeIf { Catchup.available(it.channel, it.programme, System.currentTimeMillis()) }?.let { focused(game); watchReplay(it); return }
            if (SportsReplays.eligible(game, archiveWindowDays, System.currentTimeMillis())) { focused(game); select(game); return }
        }
        if (direct && playOnSelection() && game.live(System.currentTimeMillis())) {
            focused(game)
            if (cardStream(game).startsWith(SportsBrowseWork.PLAYING_NOW)) returnToPlaying() else watchBest(game)
            return
        }
        actionsOpen = true; showHero(game); focused(game)
        heroActions(true)
        status.text = if (game.state == "post" && !findStreams.isEnabled) "No catch-up available for this game." else "Back returns to games"
        if (!findStreams.requestFocus()) focusLeagueFilter()
    }
    private fun bindRedZone(holder: GameCard) {
        holder.palette = 0; holder.posterPalette = 0
        holder.poster.background = GuideTheme.banner(intArrayOf(0xFF472936.toInt(), 0xFF241C2B.toInt()), resources.displayMetrics.density)
        holder.stream.show(redZoneSummary, false); holder.stream.tag = "sports-redzone-coverage"; holder.title.tag = null; holder.badge.tag = null; holder.badge.background = null; holder.badge.setPadding(0, 0, 0, 0)
        holder.poster.tag = "sports-card-banner:$REDZONE"; holder.detail.tag = null; holder.scoreMessage.tag = null; holder.date.tag = null
        holder.special.text = "REDZONE"; holder.special.isVisible = true; holder.box.contentDescription = "NFL RedZone. OK watches the best feed. Hold OK for stream options"; holder.box.tag = REDZONE; holder.badge.text = "NFL"; holder.detail.text = ""
        holder.scoreLine.visibility = INVISIBLE; holder.scoreMessage.visibility = GONE; holder.scoreMessage.text = ""
        repeat(2) { index ->
            holder.scoreValues[index].text = ""; holder.scoreValues[index].tag = null
            holder.teamNames[index].text = if (index == 0) "NFL RedZone" else "Every touchdown"
            holder.teamNames[index].tag = null; holder.teamRecords[index].text = ""; holder.teamRecords[index].tag = null; holder.teamRecords[index].visibility = GONE
        }
        holder.date.text = "One destination · Every game"
        holder.logos.forEach { cardLogos.bind(it, "") }
        holder.box.background = GuideTheme.background(resources.displayMetrics.density, 0x88303943.toInt())
        fun ink(active: Boolean) { holder.teamNames.forEach { it.setTextColor(if(active) GuideTheme.focusText else Color.WHITE) }; holder.date.setTextColor(if(active) GuideTheme.focusText else Color.LTGRAY); holder.stream.setTextColor(if(active) GuideTheme.focusText else Color.LTGRAY); holder.badge.setTextColor(if(active) GuideTheme.focusText else 0xFFF2D9D9.toInt()) }
        ink(holder.box.hasFocus()); holder.box.setOnFocusChangeListener { box, active -> lift(box, active); ink(active); if (active) { if (chosenByViewer(holder.bindingAdapterPosition)) remembered = REDZONE; showRedZoneHero() } }
        holder.box.setOnClickListener { remembered = REDZONE; watchRedZone() }
        holder.box.setOnLongClickListener { remembered = REDZONE; actionsOpen = true; showRedZoneHero(); heroActions(true); chooseStreams.requestFocus(); true }
        cardKeys(holder)
    }
    private fun bindCoverage(holder: GameCard, item: SportsCoverage) {
        holder.palette = 0; holder.posterPalette = 0
        holder.poster.background = GuideTheme.banner(intArrayOf(0xFF1D3A2E.toInt(), 0xFF1A2430.toInt()), resources.displayMetrics.density)
        val count = counted(item.channels.size, "channel")
        holder.stream.show("$count · in your guide", false); holder.stream.tag = "sports-coverage-channels:${item.key}"; holder.title.tag = null; holder.badge.tag = null; holder.badge.background = null; holder.badge.setPadding(0, 0, 0, 0)
        holder.poster.tag = "sports-card-banner:${item.key}"; holder.detail.tag = null; holder.scoreMessage.tag = null; holder.date.tag = null
        holder.special.isVisible = true; holder.special.text = item.sport.uppercase()
        holder.box.contentDescription = "${item.sport}. ${item.title}. Live, $count. OK watches the best channel. Hold OK for channel options"
        holder.box.tag = item.key; holder.badge.text = "● LIVE"; holder.detail.text = item.sport
        holder.scoreLine.visibility = INVISIBLE; holder.scoreMessage.visibility = GONE; holder.scoreMessage.text = ""
        repeat(2) { index ->
            holder.scoreValues[index].text = ""; holder.scoreValues[index].tag = null
            holder.teamNames[index].text = if (index == 0) item.title else ""
            holder.teamNames[index].tag = if (index == 0) "sports-coverage-title:${item.key}" else null
            holder.teamRecords[index].text = ""; holder.teamRecords[index].tag = null; holder.teamRecords[index].visibility = GONE
        }
        holder.date.text = "Until ${GuideClock.time(item.end)}"
        holder.logos.forEach { cardLogos.bind(it, "") }
        holder.box.background = GuideTheme.background(resources.displayMetrics.density, 0x88303943.toInt())
        fun ink(active: Boolean) { holder.teamNames.forEach { it.setTextColor(if (active) GuideTheme.focusText else Color.WHITE) }; listOf(holder.date, holder.stream, holder.detail).forEach { it.setTextColor(if (active) GuideTheme.focusText else Color.LTGRAY) }; holder.badge.setTextColor(if (active) GuideTheme.focusText else Color.WHITE) }
        ink(holder.box.hasFocus()); holder.box.setOnFocusChangeListener { box, active -> lift(box, active); ink(active); if (active) { if (chosenByViewer(holder.bindingAdapterPosition)) remembered = item.key; showCoverageHero(item) } }
        holder.box.setOnClickListener { remembered = item.key; watchCoverage(item) }
        holder.box.setOnLongClickListener { remembered = item.key; actionsOpen = true; showCoverageHero(item); heroActions(true); chooseStreams.requestFocus(); true }
        cardKeys(holder)
    }
    private fun showCoverageHero(item: SportsCoverage) {
        removeCallbacks(settleGameFocus)
        featured = null; removeCallbacks(loadHeroArt); pictures.bind(backdrop, ""); credit.text = ""; crestViews.forEach { logos.bind(it, "") }; crests.isVisible = false
        heroBadge.text = "${item.sport.uppercase()} · LIVE IN YOUR GUIDE"; heroTitle.text = item.title; heroRecords.visibility = GONE
        heroScore.text = "Until ${GuideClock.time(item.end)}"; heroDetail.text = counted(item.channels.size, "channel") + " listing it live now"
        findStreams.text = "Watch"; findStreams.isEnabled = item.channels.isNotEmpty(); chooseStreams.isVisible = true; reminder.visibility = GONE
    }
    /** The channels listing a guide event, best first, in the same list RedZone uses. */
    fun showCoverageStreams(item: SportsCoverage, channels: List<Channel>, label: (Channel) -> String) {
        scrollHint.visibility = INVISIBLE; streamEntry = true; streamInput = inputEpoch
        remembered = item.key; actionsOpen = false; heroActions(false); replayMode = false; replays = emptyList(); watchMode = true; matchingKey = item.key
        showCoverageHero(item); val oldCount = streamsList.size; streamsList = emptyList(); streamAdapter.notifyItemRangeRemoved(0, oldCount)
        streamsList = channels; streamLabels = label; streamAdapter.notifyItemRangeInserted(0, channels.size); refreshStreamLabels()
        rows.isVisible = false; gridArea.isVisible = false; streams.isVisible = true; streamsArea.isVisible = true; streamsHeader.isVisible = true; filtersButton.isVisible = true
        setSearching(false); progress.visibility = INVISIBLE
        status.text = "${counted(channels.size, "channel")} listing ${item.title} live · Availability follows your provider"
        empty.text = "None of these channels can be played right now."; empty.visibility = if (channels.isEmpty()) VISIBLE else GONE
        presentationChanged?.invoke()
        streamEntry = false; if (channels.isEmpty()) focusStreamsHeader() else focusStream(0)
    }
    private fun showRedZoneHero() {
        removeCallbacks(settleGameFocus)
        featured = null; removeCallbacks(loadHeroArt); pictures.bind(backdrop, ""); credit.text = ""; crestViews.forEach { logos.bind(it, "") }; crests.isVisible = false
        heroBadge.text = "NFL COVERAGE"; heroTitle.text = "NFL RedZone"; heroRecords.visibility = GONE; heroScore.text = "Every touchdown"; heroDetail.text = redZoneSummary
        findStreams.text = "Watch RedZone"; findStreams.isEnabled = true; chooseStreams.isVisible = true; reminder.visibility = GONE
    }
    private fun hasReplay(game: SportsGame) = game.state == "post" && cardReplays[game.key]?.let { Catchup.available(it.channel, it.programme, System.currentTimeMillis()) } == true
    private fun badge(game: SportsGame, display: SportsGame = scorePresentation(game)): String {
        return when { display.live(System.currentTimeMillis()) -> "● LIVE"; display.status == SportsScoreDelay.WAITING -> "SCORE DELAY"; display.state == "post" && hasReplay(game) -> "REPLAY"; display.state == "post" -> "FINAL"; display.state == "pre" -> "UPCOMING"; else -> "SAVED SCORE" }
    }
    private fun describeCard(holder: GameCard, game: SportsGame, display: SportsGame = scorePresentation(game)) {
        val names = holder.teamNames.indices.joinToString(". ") { index -> holder.teamNames[index].text.toString() + " " + holder.teamRecords[index].text }
        val scores = if (holder.scoreMessage.isVisible) holder.scoreMessage.text.toString() else holder.scoreValues.joinToString(" to ") { it.text.toString().replace("▸ ", "Possession ") }
        holder.box.contentDescription = badge(game, display) + ". " + names + ". " + scores + ". " + holder.detail.text + ". " + holder.date.text + ". " + holder.stream.text
    }
    private fun styleBadge(view: TextView, game: SportsGame, focused: Boolean, display: SportsGame = scorePresentation(game)) {
        val next = badge(game, display)
        val live = display.live(System.currentTimeMillis()); val replay = display.state == "post" && hasReplay(game)
        val color = when { live -> 0xFF07572E.toInt(); replay -> 0xFF123D68.toInt(); focused -> GuideTheme.focusText; display.status == SportsScoreDelay.WAITING -> 0xFFF1D39A.toInt(); else -> 0xFFC9D6E3.toInt() }
        if (view.text.toString() == next && view.currentTextColor == color) return
        view.text = next
        view.setPadding(if (live || replay) dp(6) else 0, 0, if (live || replay) dp(6) else 0, 0)
        view.background = if (live || replay) GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setColor(if (live) 0xFFB6F3CE.toInt() else 0xFFC3E2FF.toInt()) } else null
        view.setTextColor(color)
    }
    private fun refreshHeroBadge(game: SportsGame) {
        val discovery = if (scorePresentation(game).state != "post" || hasReplay(game)) "" else when {
            replayChecking == game.key -> " · CHECKING CATCH-UP"
            game.key in replayChecked -> " · REPLAY NOT FOUND"
            game.key in replayTried -> " · NO REPLAY FOUND YET"
            else -> ""
        }
        heroBadge.text = SportsLeagues.label(game).uppercase() + "  ·  " + badge(game) + discovery
        heroBadge.setTextColor(if (scorePresentation(game).live(System.currentTimeMillis())) 0xFF8CE5C1.toInt() else if (hasReplay(game)) 0xFFC3E2FF.toInt() else GuideTheme.current.accent)
    }
    private fun refreshHeroScores(game: SportsGame) {
        val display = scorePresentation(game)
        val hidden = spoilers.hides(display)
        refreshHeroBadge(game)
        val teams = SportsCardContent.teams(display, hidden)
        setTextChanged(heroTitle, styledTeams(teams, false, false, if (actionsOpen) "  vs  " else "\n"))
        setTextChanged(heroScore, if (hidden) "Score hidden" else if (display.state == "pre") (display.status.takeIf { SportsLeagues.field(game.leagueId) && it.isNotBlank() } ?: GuideClock.time(game.start)) else if (display.scores.isEmpty() && SportsLeagues.field(game.leagueId)) (if (display.state == "post") "Final" else "Live") else if (display.status == SportsScoreDelay.WAITING) "Score delayed" else if (display.scores.isEmpty() && SportsLeagues.fights(game.leagueId)) (if (display.state == "post") "Final" else "Fight night") else if (display.scores.isEmpty()) "Score unavailable" else display.teams.joinToString("   :   ") { display.scores[it.id] ?: "–" })
        heroScore.setTextColor(if (!hidden && display.live(System.currentTimeMillis())) 0xFFB6F3CE.toInt() else Color.WHITE)
        heroRecords.visibility = GONE
        val situation = SportsCardContent.situation(display, hidden)
        // An upcoming game's status is its date; say it once.
        val date = SportsEvents.date(game); val status = SportsText.status(display, hidden, System.currentTimeMillis())
        val schedule = if (status == date || display.state == "pre" && date != GuideClock.sportsDate(game.start)) date else "$date · $status"
        val network = game.networks.joinToString(" · ").ifBlank { "Broadcast to be announced" }
        setTextChanged(heroDetail, "$schedule\n" + if (situation.isNotBlank()) "$network · $situation" else network)
    }
    private fun showHero(game: SportsGame) {
        val changed = featured?.key != game.key; featured = game
        refreshHeroScores(game)
        findStreams.isEnabled = game.state != "post" || SportsReplays.eligible(game, archiveWindowDays, System.currentTimeMillis()); findStreams.text = when { game.state == "pre" -> "Find coverage"; game.state == "post" -> "Find replay"; game.live(System.currentTimeMillis()) -> "Watch live"; else -> "Find streams" }
        chooseStreams.isVisible = actionsOpen && game.live(System.currentTimeMillis())
        updateReminder(game)
        if (changed || artworkHidden(game)) { pictures.bind(backdrop, ""); credit.text = ""; crests.isVisible = !preview }
        crestViews.forEachIndexed { i, view -> val team = game.teams.getOrNull(i); bindCrest(logos, view, team?.let { game.logos[it.id].orEmpty().ifBlank { it.logo } }.orEmpty(), .88f) }
        if (changed || artworkHidden(game)) removeCallbacks(loadHeroArt); if (changed && !scoresHidden(game)) postDelayed(loadHeroArt, 150)
    }
    private fun showArtwork(key: String, url: String, attribution: String) {
        if (url.isBlank()) return
        if (preview || featured?.key != key || featured?.let(::artworkHidden) == true) return
        pictures.bind(backdrop, url) { image ->
            if (featured?.key == key && !preview) {
                crests.isVisible = image == null
                if (image != null) fadeArtwork(backdrop, .65f)
                credit.text = if (image != null && attribution.isNotBlank()) "Photo: $attribution" else ""
            }
        }
    }
    fun previewMode(enabled: Boolean) {
        if (preview == enabled) return
        preview = enabled; heroActions(actionsOpen); crests.isVisible = !enabled && backdrop.drawable == null
        // The 320 dp preview sits over the top-right corner: keep every control out from under it.
        filterBar.setPadding(0, 0, dp(if (enabled) 340 else 0), 0)
        streamsHeader.setPadding(0, 0, dp(if (enabled) 340 else 0), 0)
        if (enabled) pictures.bind(backdrop, "")
        if (!enabled) featured?.takeUnless(::artworkHidden)?.let { artwork.request(it) }
    }
    /** Only show placeholders when loading is noticeable: a fast league switch goes straight to its cards. */
    private val revealSkeleton = Runnable { if (loadingGames) showSkeletonNow() }
    private fun showSkeleton() {
        if (skeleton.isVisible) return
        removeCallbacks(revealSkeleton); postDelayed(revealSkeleton, SKELETON_DELAY_MS)
    }
    fun nostalgiaLoading(enabled: Boolean) {
        nostalgiaLoading = enabled
        progress.useNostalgia(enabled && skeleton.isVisible, GuideTheme.current.accent)
    }
    private fun showSkeletonNow() {
        scrollHint.visibility = INVISIBLE; Diagnostics.sports("Placeholders shown")
        skeleton.isVisible = true; progress.useNostalgia(nostalgiaLoading, GuideTheme.current.accent); heroSkeleton.isVisible = true; rows.visibility = INVISIBLE; gridArea.isVisible = true
        heroContent.visibility = INVISIBLE; crests.visibility = INVISIBLE; backdrop.visibility = INVISIBLE; credit.visibility = INVISIBLE
        empty.text = "Loading Sports…"; empty.isVisible = true
    }
    private fun revealContent() {
        removeCallbacks(revealSkeleton)
        if (skeleton.visibility != VISIBLE) return
        Diagnostics.sports("Cards shown · ${games.size} games")
        skeleton.visibility = GONE; progress.useNostalgia(false, GuideTheme.current.accent); heroSkeleton.visibility = GONE; rows.isVisible = !watchMode; heroContent.isVisible = true; backdrop.isVisible = true; credit.isVisible = true
        crests.isVisible = !preview && backdrop.drawable == null
        val duration = Motion.panel
        heroContent.animate().cancel()
        gridArea.alpha = 1f
        if (duration == 0L) {
            heroContent.alpha = 1f
            return
        }
        heroContent.alpha = 0f
        heroContent.animate().alpha(1f).setDuration(duration).start()
        rows.post {
            for (i in 0 until rows.childCount) rows.getChildAt(i).apply {
                alpha = 0f; translationY = dp(10).toFloat()
                animate().alpha(1f).translationY(0f).setStartDelay(minOf(i, 8) * duration / 6).setDuration(duration)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(1.5f)).start()
            }
        }
    }
    fun loading(message: String) { contextLine.text = message; loadingGames = games.isEmpty(); progress.isVisible = true; status.text = message; if (games.isEmpty()) { empty.text = "Loading scores and schedules…"; empty.isVisible = true; if (initialReveal) showSkeleton() } }
    /** [hidden] counts games left out by "Show only my teams", so an empty-looking screen says why. */
    /** [latest] has games that ended and left Live now, so a card held in place before the cursor shows its final score. */
    private var scheduleValue: String? = null
    /** Marks the selected view in the bar (Calendar while the calendar is open) and returns the view's name. */
    private fun markSchedule(): String {
        val selected = scheduleValue
        todayButton.isSelected = !calendarOpen && selected == "today"
        liveButton.isSelected = !calendarOpen && selected == "live"
        myTeamsButton.isSelected = !calendarOpen && selected == "followed"
        dateButton.isSelected = calendarOpen || selected?.startsWith("date:") == true
        // A fight promotion's Today lists its recent and next fight nights, which are rarely today.
        val fightLeague = selectedLeague?.let(SportsLeagues::events) == true
        val schedule = when (selected) {
            "live" -> "Top games"
            "followed" -> "My teams"
            "today" -> if (fightLeague) "Upcoming and recent" else "Today"
            else -> SportsSchedule.selectedDate(selected)?.format(java.time.format.DateTimeFormatter.ofPattern("MMM d")) ?: "Today"
        }
        dateButton.text = if (calendarOpen) "Calendar" else if (dateButton.isSelected) "$schedule ▾" else "Calendar"
        scheduleOptions.forEach { it.contentDescription = it.text.toString() + if (it.isSelected) ", selected" else "" }
        return schedule
    }
    fun submit(next: List<SportsGame>, followed: Set<String>, selected: String?, message: String, scanning: Boolean, hidden: Int = 0, coverage: List<SportsCoverage> = emptyList(),
        latest: Map<String, SportsGame> = emptyMap()) {
        val shownCoverage = if (selected == "live" && selectedLeague == null) coverage else emptyList()
        if (cardsClosed) return
        val request = ++cardsRequest
        this.followed = followed
        val changedScope = scope != selected
        if (changedScope) {
            scope = selected
            // A date refresh can finish after the viewer has already moved to a card.
            // Keep that visible focus and its hero in agreement when it still exists.
            if (browsingGames) {
                if (!restoringLeague) remembered = if (rows.hasFocus()) rows.findFocus()?.tag as? String else null
                showGames()
            }
        }
        restoringLeague = false
        scheduleValue = selected
        val schedule = markSchedule()
        val fightLeague = selectedLeague?.let(SportsLeagues::events) == true
        val noun = if (selectedLeague?.let(SportsLeagues::fights) == true) "fight night" else if (fightLeague) "event" else "game"
        setTextChanged(headerTitle, leagueTitle())
        val now = System.currentTimeMillis()
        setTextChanged(contextLine, if (scanning && next.isEmpty()) "$schedule · Checking games…"
            else if (hidden > 0) "$schedule · Showing only your teams · ${counted(hidden, "other game")} hidden"
            else "$schedule · ${counted(next.size, noun)} · ${next.count { it.live(now) }} live")
        if (scanning && next.isEmpty() && (initialReveal || !changedScope)) {
            if (!watchMode && !actionsOpen) { progress.isIndeterminate = true; progress.isVisible = true; status.text = "Updating sports…" }
            if (initialReveal && browsingGames) { loadingGames = true; showSkeleton() }
            return
        }
        val first = initialReveal; initialReveal = false; loadingGames = false
        val showRedZone = "NFL" in enabledLeagues && SportsDestinations.redZoneDay(now) && selected != "followed"
        if (!watchMode && !actionsOpen) { progress.visibility = if(scanning) VISIBLE else INVISIBLE; status.text = message }
        empty.text = if (scanning) "Checking games…" else if (hidden > 0) "None of your teams play here. Turn off Show only my teams in Sports settings to see all ${counted(hidden, "game")}." else if (selected == "live") "No games today in your leagues. Choose a league, or Calendar, for other days."
            else if (selected == "followed") (if (followed.isEmpty()) "Follow your teams in Sports settings to see their games here." else "None of your teams played this past week or play in the coming week.")
            else if (fightLeague && selected == "today") "No fight nights listed right now."
            else "No games on this date. Try another date or league."
        empty.visibility = if(next.isEmpty() && shownCoverage.isEmpty() && !showRedZone && !watchMode && !actionsOpen) VISIBLE else GONE
        // While the viewer's cursor rests on a card, that card and the cards before it keep their places.
        val anchor = remembered
        val held = if (!changedScope && browsingGames && !watchMode && !actionsOpen && anchor != null && rows.hasFocus()) SportsBrowseWork.hold(games, next, anchor, latest) else next
        if (games != held || displayedRedZone != showRedZone || displayedCoverage != shownCoverage) {
            val focusedKey = rows.findFocus()?.let(rows::findContainingItemView)?.tag as? String
            cardUpdates.submit(CardUpdate(request, games, gameKeys, held.toList(), showRedZone, first, rows.hasFocus(), inputEpoch, focusEpoch, remembered, displayedCoverage, shownCoverage, focusedKey))
            return
        }
        if (first || skeleton.isVisible) revealContent()
        if (browsingGames && remembered != REDZONE) featured?.let { current -> gamePositions[current.key]?.let(games::getOrNull)?.let(::refreshHeroScores) }
        // A league with no games today, chosen after a view that had some: the banner must not keep the other view's game.
        if (browsingGames && games.isEmpty() && !showRedZone && shownCoverage.isEmpty() && !scanning) showEmptyHero()
        finishCardUpdate()
    }
    /** The banner with no game to feature: what the empty page says, or where to choose leagues. */
    private fun showEmptyHero() {
        featured = null; heroRecords.visibility = GONE; pictures.bind(backdrop, ""); crestViews.forEach { logos.bind(it, "") }
        heroTitle.text = leagueTitle().takeIf { it != "Sports" } ?: "Your sports"; heroScore.text = ""; heroBadge.text = "SCORES & SCHEDULES"
        // The page's own message ("No games on this date…") sits right under the banner; the banner does not repeat it.
        heroDetail.text = if (empty.isVisible && empty.text.isNotBlank()) "" else "Choose your leagues and teams in Sports settings."
        findStreams.isEnabled = false
    }
    private fun publishCards(update: CardUpdate, keys: List<String>, ids: LongArray, positions: Map<String, Int>, diff: DiffUtil.DiffResult) {
        if (rows.isComputingLayout) { postOnAnimation { if (!cardsClosed && update.request == cardsRequest) publishCards(update, keys, ids, positions, diff) }; return }
        if (update.before !== games) return
        // Only when the highlighted card is leaving does the grid hold the focus meanwhile. Taking it on every update (the
        // cursor Spare placed has no remembered card) made the top card lose and regain its highlight with each scoreboard
        // reply: the first card blinked while Sports loaded.
        val leaving = (rows.findFocus()?.let(rows::findContainingItemView)?.tag as? String ?: update.focusedKey)?.let { it !in positions } == true
        if (update.hadFocus && leaving && rows.hasFocus()) {
            val before = rows.descendantFocusability; rows.descendantFocusability = FOCUS_BEFORE_DESCENDANTS; rows.requestFocus(); rows.descendantFocusability = before
        }
        games = update.next; gameKeys = keys; gameIds = ids; gamePositions = positions; displayedRedZone = update.redZone; displayedCoverage = update.coverage
        diff.dispatchUpdatesTo(cards)
        restoreLeagueLayout?.let { rows.layoutManager?.onRestoreInstanceState(it); restoreLeagueLayout = null }
        if (update.first || skeleton.isVisible) revealContent()
        if (browsingGames) {
            // Top games is already in its order (live first, then next games, then results): the banner shows its top card.
            val chosen = positions[remembered]?.let(games::getOrNull) ?: if (scope == "live") games.firstOrNull() else featured(games, followed, System.currentTimeMillis())
            val coverageFocus = update.coverage.firstOrNull { it.key == remembered }
            if (coverageFocus != null) showCoverageHero(coverageFocus)
            else if (update.redZone && (remembered == REDZONE || chosen == null)) showRedZoneHero()
            else if (chosen != null) showHero(chosen)
            else showEmptyHero()
        }
        if (update.hadFocus && cards.itemCount > 0) rows.postOnAnimation {
            // A cursor Spare placed, with no key pressed since and no card of the viewer's own, stays on the top card as
            // games arrive and reorder (a saved copy shows first, then the fresh scoreboard).
            val untouched = placedInput == inputEpoch && remembered == null && rows.hasFocus()
            if (isShown && update.input == inputEpoch && browsingGames && (untouched || update.focus == focusEpoch && !rows.hasFocus()))
                placeAt((remembered ?: update.anchor)?.let(positions::get) ?: 0)
        }
        finishCardUpdate(); cardsReady()
    }
    private fun finishCardUpdate() {
        rows.post { updateScrollHint() }
        if (pendingEnter && cards.itemCount > 0 && !watchMode && !actionsOpen) { pendingEnter = false; val input = pendingInput; post { if (input == inputEpoch && isShown) focusGames() } }
    }
    @SuppressLint("NotifyDataSetChanged")
    fun matching(game: SportsGame) { scrollHint.visibility = INVISIBLE; matchNotice.visibility = GONE; actionsOpen = false; heroActions(false); replayMode = game.state == "post"; replays = emptyList(); streamEntry = true; streamInput = inputEpoch; streamsList = emptyList(); streamAdapter.notifyDataSetChanged(); empty.visibility = GONE; showHero(game); watchMode = true; matchingKey = game.key; rows.isVisible = false; gridArea.isVisible = false; streams.isVisible = true; streamsArea.isVisible = true; streamsHeader.isVisible = true; filtersButton.isVisible = !replayMode
        setSearching(true); progress.isIndeterminate = false; progress.max = PROGRESS_MAX; progress.progress = 0; progress.isVisible = true
        status.text = if (replayMode) CHECKING_ARCHIVES else SEARCHING; presentationChanged?.invoke() }
    fun matchingProgress(game: SportsGame, message: String, checked: Int = 0, total: Int = 0) {
        if (!watchMode || matchingKey != game.key) return
        status.text = message; progress.isVisible = true
        // One bar for the whole search: local scan fills the first part, provider checks the rest.
        // It only moves forward and animates, so phases never reset or jump back to empty.
        val span = when (message) { SEARCHING -> 0 to 600; CONFIRMING, CHECKING_SCHEDULES -> 600 to 1000; CHECKING_ARCHIVES -> 0 to 1000; else -> null }
        if (span == null) { progress.isIndeterminate = true; return }
        val fraction = if (total > 0) checked.coerceIn(0, total).toFloat() / total else 0f
        val next = (span.first + (span.second - span.first) * fraction).toInt().coerceAtLeast(searchProgress)
        if (progress.isIndeterminate) { progress.isIndeterminate = false; progress.max = PROGRESS_MAX }
        if (next != searchProgress) { searchProgress = next; progress.setProgress(next, true) }
    }
    fun finishTuning() { progress.visibility = INVISIBLE; setSearching(false) }
    fun refreshStreamLabels() {
        if (replayMode) return
        for (i in 0 until streams.childCount) {
            val holder = streams.getChildViewHolder(streams.getChildAt(i)) as? StreamCard ?: continue
            streamsList.getOrNull(holder.bindingAdapterPosition)?.let { holder.play.invalidate() }
        }
    }
    fun showMatchNotice(message: String) { matchNotice.text = message; matchNotice.isVisible = true; progress.visibility = INVISIBLE; setSearching(false) }
    fun updateStreamSummaries(summaries: Map<String, String>) {
        if (streamSummaries == summaries) return
        val before = streamSummaries
        streamSummaries = summaries.toMap()
        refreshCardStreams()
        // Cards kept just off screen are not children of the grid: tell the grid, so one scrolled back in shows what its
        // game found meanwhile instead of the text it had when it left the screen.
        val shown = (0 until rows.childCount).mapTo(hashSetOf()) { rows.getChildAdapterPosition(rows.getChildAt(it)) }
        val changed = streamSummaries.mapNotNull { (key, text) -> gamePositions[key]?.takeIf { before[key] != text && it !in shown } }
        if (changed.isEmpty()) return
        val notify = { val count = cards.itemCount; changed.forEach { if (it < count) cards.notifyItemChanged(it, STREAM_PAYLOAD) } }
        if (rows.isComputingLayout) rows.post { notify() } else notify()
    }
    @SuppressLint("NotifyDataSetChanged")
    fun showStreams(game: SportsGame, channels: List<Channel>, message: String? = null, label: (Channel) -> String) {
        if (!watchMode || matchingKey != game.key) return
        matchNotice.isVisible = message != null; matchNotice.text = message.orEmpty(); setSearching(false)
        val same = streamsList == channels; val hadFocus = streams.hasFocus(); streamsList = channels; streamLabels = label
        if (!same) streamAdapter.notifyDataSetChanged() else refreshStreamLabels()
        progress.visibility = INVISIBLE; status.text = message ?: if (game.state == "pre") "${channels.size} scheduled EPG matches · OK previews the channel · Starts ${GuideClock.sportsDate(game.start)}" else "${channels.size} streams${if (game.coverageComplete) "" else " · More coverage may be available"} · OK Watch · Hold OK Add screen"
        empty.text = when (game.state) { "post" -> "This game has ended."; "pre" -> "No scheduled EPG match yet. The provider may not have listings this far ahead."; else -> "No matching streams. Try Stream quality." }
        empty.visibility = if(channels.isEmpty()) VISIBLE else GONE; val enter = streamEntry && streamInput == inputEpoch; streamEntry = false; if (enter && !hadFocus) { if (channels.isNotEmpty()) focusStream(0) else filtersButton.requestFocus() }
    }
    @SuppressLint("NotifyDataSetChanged")
    fun showReplays(game: SportsGame, choices: List<SportsReplay>) {
        if (!watchMode || matchingKey != game.key) return
        matchNotice.visibility = GONE; setSearching(false)
        replays = choices; streamsList = choices.map { it.channel }
        streamLabels = { channel -> choices.first { it.channel.id == channel.id }.let { "${channel.name} · Watch replay\nExpires ${GuideClock.dayTime(it.expires)}" } }
        streamAdapter.notifyDataSetChanged(); progress.visibility = INVISIBLE
        status.text = "${choices.size} replays · Back returns to games"
        empty.text = "No catch-up available. The provider may not archive this game."
        empty.visibility = if(choices.isEmpty()) VISIBLE else GONE
        val enter = streamEntry && streamInput == inputEpoch; streamEntry = false
        if (enter && !streams.hasFocus()) { if (choices.isNotEmpty()) focusStream(0) else focusStreamsHeader() }
    }
    private fun showGames() { removeCallbacks(settleGameFocus); setSearching(false); rows.post { updateScrollHint() }; matchNotice.visibility = GONE; gridArea.animate().cancel(); heroContent.animate().cancel(); gridArea.alpha = 1f; heroContent.alpha = 1f; actionsOpen = false; heroActions(false); progress.visibility = INVISIBLE; empty.visibility = GONE; replayMode = false; replays = emptyList(); watchMode = false; matchingKey = null; streams.isVisible = false; streamsArea.isVisible = false; rows.isVisible = true; gridArea.isVisible = true; streamsHeader.isVisible = false; filtersButton.isVisible = false; presentationChanged?.invoke() }
    /**
     * Build game cards ahead of time, one per frame while Sports is closed, and keep them ready in the grid's pool.
     * Building the first screenful at once when Sports opened froze the screen for about 0.3 s on an onn 4K Pro. Twenty
     * cover the first screen and a scroll down the list.
     */
    fun prewarmCards(count: Int = 20) {
        fun step() {
            if (isShown || rows.adapter == null) return
            if (rows.recycledViewPool.getRecycledViewCount(0) >= count) { warmCardFill(); return }
            rows.recycledViewPool.putRecycledView(cards.createViewHolder(rows, 0))
            postOnAnimation(::step)
        }
        post(::step)
    }
    private var cardFillWarmed = false
    /**
     * Fill and draw one spare card off screen with a sample game, once. The first real fill then finds its fonts, text
     * layouts and code warm: after an update, the first opening of Sports still paused for 0.2–0.6 s while the cards
     * filled in, although they were already built.
     */
    private fun warmCardFill() {
        if (cardFillWarmed || isShown) return
        val holder = rows.recycledViewPool.getRecycledView(0) as? GameCard ?: return
        cardFillWarmed = true
        runCatching {
            val teams = SportsCatalog.teams.filter { it.league == "NBA" }.take(2)
            val now = System.currentTimeMillis()
            val sample = SportsGame(teams, now - 3600000, now + 3600000, emptyList(), "card-warmup", "in", scores = teams.associate { it.id to "88" },
                status = "4th", competition = "NBA", records = teams.associate { it.id to "10-4" })
            renderCardText(holder, sample, false); holder.stream.show("NBA 01: ${sample.title}", false)
            val width = maxOf(1, (rows.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) / COLUMNS); val height = dp(CARD_HEIGHT_DP)
            holder.itemView.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            holder.itemView.layout(0, 0, width, height)
            val bitmap = androidx.core.graphics.createBitmap(width, height)
            holder.itemView.draw(android.graphics.Canvas(bitmap)); bitmap.recycle()
        }
        holder.textState = null; holder.dateStart = Long.MIN_VALUE; holder.game = null
        rows.recycledViewPool.putRecycledView(holder)
    }
    fun home() { showGames(); pendingEnter = true; pendingInput = inputEpoch }
    fun back(): Boolean {
        if (watchMode || actionsOpen) { showGames(); focusGames(); return true }
        if (!filterBar.hasFocus()) {
            gridFocus.cancel(); ++focusEpoch; pendingEnter = false
            focusLeagueFilter()
            return true
        }
        return false
    }
    fun focusCalendar() { gridFocus.cancel(); ++focusEpoch; (scheduleOptions.firstOrNull { it.isSelected } ?: todayButton).requestFocus() }
    fun focusHero() = focusGames()
    /**
     * The focused card gets a border in the theme's accent colour. It no longer grows: a grown card in the first
     * column ran under the main menu and was cut off.
     */
    private fun lift(view: View, active: Boolean) {
        view.animate().cancel(); view.scaleX = 1f; view.scaleY = 1f; view.translationZ = 0f; view.alpha = 1f; view.translationY = 0f
        view.foreground = if (active) GradientDrawable().apply {
            setStroke(dp(3), GuideTheme.current.accent); cornerRadius = GuideTheme.cornerRadiusDp * resources.displayMetrics.density
        } else null
    }
    /**
     * [entering] is true when the viewer has just moved into Sports (from the main menu or the guide): while games load,
     * the cursor then rests on the filter row instead of staying in the menu, which looked as if OK had done nothing.
     */
    fun focusGames(entering: Boolean = false) {
        when {
            // Wait for the first game instead of parking the cursor on a league chip while loading.
            loadingGames && games.isEmpty() && !watchMode -> { pendingEnter = true; pendingInput = inputEpoch; if (!hasFocus() && !entering) return; focusLeagueFilter() }
            watchMode -> { pendingEnter = false; if (streamsList.isNotEmpty()) focusStream(0) else focusStreamsHeader() }
            actionsOpen -> findStreams.takeIf { it.isEnabled }?.requestFocus() ?: focusLeagueFilter()
            // With no card of the viewer's own, start at the top. Falling back to RedZone, the last card, sent the cursor
            // to the bottom of Live now whenever the hero had last shown RedZone.
            cards.itemCount > 0 -> { pendingEnter = false; placeAt(remembered?.let(gamePositions::get) ?: 0) }
            else -> { pendingEnter = true; pendingInput = inputEpoch; focusLeagueFilter() }
        }
    }
    fun tuningRedZone(message: String) { progress.isIndeterminate = true; progress.isVisible = true; status.text = message }
    fun matchingRedZone() {
        scrollHint.visibility = INVISIBLE
        streamEntry = true; streamInput = inputEpoch
        remembered = REDZONE; actionsOpen = false; heroActions(false); replayMode = false; replays = emptyList(); watchMode = true; matchingKey = REDZONE
        showRedZoneHero(); rows.isVisible = false; gridArea.isVisible = false; streams.isVisible = true; streamsArea.isVisible = true; val oldCount = streamsList.size; streamsList = emptyList(); streamAdapter.notifyItemRangeRemoved(0, oldCount)
        streamsHeader.isVisible = true; filtersButton.isVisible = false; empty.visibility = GONE; progress.isIndeterminate = true; progress.isVisible = true
        setSearching(true); status.text = "Finding RedZone in your playlist…"; presentationChanged?.invoke(); focusStreamsHeader()
    }
    fun showRedZoneStreams(channels: List<Channel>, checking: Boolean = false, label: (Channel) -> String) {
        if (!watchMode || matchingKey != REDZONE) return
        val previous = streamsList; val hadFocus = streams.hasFocus()
        val anchor = streams.findFocus()?.let(streams::findContainingViewHolder)?.bindingAdapterPosition?.let { previous.getOrNull(it)?.id }
        val input = inputEpoch
        showRedZoneHero(); streamsList = channels; streamLabels = label
        if (previous != channels) {
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = previous.size
                override fun getNewListSize() = channels.size
                override fun areItemsTheSame(old: Int, new: Int) = previous[old].id == channels[new].id
                override fun areContentsTheSame(old: Int, new: Int) = previous[old] == channels[new]
            })
            diff.dispatchUpdatesTo(streamAdapter)
        }
        refreshStreamLabels(); setSearching(checking && channels.isEmpty())
        rows.isVisible = false; gridArea.isVisible = false; streams.isVisible = true; streamsArea.isVisible = true; streamsHeader.isVisible = true; filtersButton.isVisible = true; progress.visibility = if (checking) VISIBLE else INVISIBLE
        status.text = "${channels.size} RedZone channels · " + if (checking) "Checking provider guide for more…" else "Availability follows your provider"
        empty.text = "No RedZone channel was found in this playlist’s names or current guide."; empty.visibility = if(channels.isEmpty()) VISIBLE else GONE
        presentationChanged?.invoke()
        val enter = streamEntry && streamInput == inputEpoch; streamEntry = false
        if (enter && !hadFocus) { if (channels.isEmpty()) focusStreamsHeader() else focusStream(0) }
        else if (hadFocus && anchor != null) post { if (input == inputEpoch && !streams.hasFocus()) channels.indexOfFirst { it.id == anchor }.takeIf { it >= 0 }?.let(::focusStream) }
    }
    /**
     * [placeAt] is Spare choosing the card, [focusAt] the viewer moving. A card Spare put the cursor on is not
     * remembered as the viewer's place: RedZone, the last card, took the cursor while it was the only card and kept it
     * as games loaded in front of it. Until a key is pressed, the cursor follows the top card instead.
     */
    private fun focusAt(position: Int) { ++focusEpoch; placedInput = -1; gridFocus.move(position) }
    private fun placeAt(position: Int) { ++focusEpoch; placedInput = inputEpoch; placedPosition = position; gridFocus.move(position) }
    private var placedInput = -1
    private var placedPosition = -1
    /** Any card but the one Spare just placed the cursor on, or any card after a key press, is the viewer's choice. */
    private fun chosenByViewer(position: Int) = placedInput != inputEpoch || position != placedPosition
    private fun focusStream(position: Int) { focusRow(streams, position) }
    private fun focusRow(list: RecyclerView, position: Int) {
        val adapter = list.adapter ?: return
        if (position !in 0 until adapter.itemCount) return
        val token = ++focusEpoch; val input = inputEpoch; val targetId = adapter.getItemId(position)
        if (list.findViewHolderForAdapterPosition(position) == null) { list.isFocusableInTouchMode = true; list.descendantFocusability = FOCUS_BEFORE_DESCENDANTS; list.requestFocus(); list.descendantFocusability = FOCUS_AFTER_DESCENDANTS; list.scrollToPosition(position) }
        fun attempt(left: Int) {
            // A delayed layout must never reclaim focus after newer remote input or
            // target a different card when a score/stream refresh changes the list.
            if (!list.isShown || token != focusEpoch || input != inputEpoch || position !in 0 until adapter.itemCount || adapter.getItemId(position) != targetId) return
            val holder = list.findViewHolderForAdapterPosition(position)
            if (holder != null) {
                val target = if (holder is StreamCard) holder.play else holder.itemView
                if (target.requestFocus()) TvFocus.center(list, holder.itemView)
            } else if (left > 0) list.postOnAnimation { attempt(left - 1) }
        }; attempt(15)
    }
    @SuppressLint("NotifyDataSetChanged") fun refreshTheme() { hero.background = GuideTheme.glass(resources.displayMetrics.density); cards.notifyDataSetChanged(); streamAdapter.notifyDataSetChanged(); featured?.let(::showHero) }
    fun pauseImages() { ++cardsRequest; removeCallbacks(settleGameFocus); gridFocus.cancel(); channelLogos.pause(); ++focusEpoch; removeCallbacks(loadHeroArt); artwork.pause(); logos.pause(); pictures.pause(); cardLogos.pause() }
    fun resumeImages() { channelLogos.resume(); refreshStreamLabels(); artwork.resume(); logos.resume(); pictures.resume(); cardLogos.resume(); redrawVisiblePosters(); featured?.let { showHero(it); if (!artworkHidden(it)) artwork.request(it) } }
    fun trimImages() {
        logos.trim()
        cardLogos.trim()
        pictures.trim()
        channelLogos.trim()
    }
    fun closeImages() { cardsClosed = true; ++cardsRequest; cardDiffWorker.shutdownNow(); removeCallbacks(settleGameFocus); gridFocus.cancel(); channelLogos.close(); removeCallbacks(loadHeroArt); artwork.close(); logos.close(); pictures.close(); cardLogos.close() }
    private fun fadeArtwork(view: ImageView, opacity: Float = 1f) {
        view.animate().cancel()
        val duration = Motion.panel
        if (duration == 0L) view.alpha = opacity
        else {
            view.alpha = 0f
            view.animate().alpha(opacity).setDuration(duration).start()
        }
    }
    private fun bindCrest(loader: LogoLoader, view: ImageView, url: String, opacity: Float = 1f, loaded: (android.graphics.Bitmap) -> Unit = {}) {
        val before = (view.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
        loader.bind(view, url) { bitmap -> if (bitmap != null) {
            loaded(bitmap)
            (view.drawable as? android.graphics.drawable.BitmapDrawable)?.isFilterBitmap = true
            if (bitmap !== before) fadeArtwork(view, opacity) else { view.animate().cancel(); view.alpha = opacity }
        } }
    }
    private fun drawCard(holder: GameCard, game: SportsGame) {
        if (holder.box.tag != game.key) return
        holder.logos.forEachIndexed { index, view ->
            val url = crestUrl(game, index)
            bindCrest(cardLogos, view, url) { bitmap ->
                // A logo's color is read once; the card's banner then takes it.
                if (url.isNotEmpty() && url !in crestColors) { crestColors[url] = TeamColors.main(bitmap); if (crestColors.size > 512) crestColors.remove(crestColors.keys.first()) }
                if (holder.box.tag == game.key) paintPoster(holder, game)
            }
        }
    }
    private fun currentCardGame(holder: GameCard): SportsGame? =
        gamePositions[holder.box.tag as? String]?.let(games::getOrNull)?.also { holder.game = it }
    private fun setTextChanged(view: TextView, value: CharSequence) { if (view.text.toString() != value.toString()) view.text = value }
    private fun styledTeams(teams: List<SportsCardTeamLine>, active: Boolean, withScores: Boolean = true, separator: String = "\n"): CharSequence {
        val text = android.text.SpannableStringBuilder()
        teams.forEachIndexed { index, team ->
            if (index > 0) text.append(separator)
            val marker = text.length; text.append(if (team.possession) "▸ " else "")
            if (team.possession) text.setSpan(android.text.style.ForegroundColorSpan(if (active) GuideTheme.focusText else 0xFF8CE5C1.toInt()), marker, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val name = text.length; text.append(team.name)
            text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), name, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            team.record?.let { record ->
                val start = text.length; text.append(" ($record)")
                text.setSpan(android.text.style.RelativeSizeSpan(if (withScores) .82f else .60f), start, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.setSpan(android.text.style.ForegroundColorSpan(if (active) GuideTheme.focusText else 0xFFB6C6D6.toInt()), start, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            team.score?.takeIf { withScores }?.let { score ->
                val start = text.length; text.append("   $score")
                text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.setSpan(android.text.style.RelativeSizeSpan(1.12f), start, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.setSpan(android.text.style.ForegroundColorSpan(if (active) GuideTheme.focusText else if (team.leading) 0xFFB6F3CE.toInt() else 0xFFE4EDF5.toInt()), start, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return text
    }
    private fun renderCardText(holder: GameCard, game: SportsGame, active: Boolean) {
        val display = scorePresentation(game); val hidden = spoilers.hides(display)
        val teams = SportsCardContent.teams(display, hidden)
        val textState = teams to active
        if (holder.textState != textState) {
            holder.textState = textState
            // A race or tournament has one name; clear the second line a recycled card may still show.
            holder.teamNames.indices.forEach { index -> val team = teams.getOrNull(index)
                setTextChanged(holder.teamNames[index], team?.name.orEmpty())
                setTextChanged(holder.teamRecords[index], team?.record?.let { "($it)" }.orEmpty())
                holder.teamRecords[index].isVisible = team?.record != null
            }
        }
        val color = if (active) GuideTheme.focusText else Color.WHITE
        holder.teamNames.forEach { it.setTextColor(color) }; holder.teamRecords.forEach { it.setTextColor(if (active) GuideTheme.focusText else 0xFFB6C6D6.toInt()) }
        holder.detail.setTextColor(if (active) GuideTheme.focusText else 0xFFDCE7F1.toInt()); holder.date.setTextColor(if (active) GuideTheme.focusText else 0xFFC3D1DF.toInt()); holder.stream.setTextColor(if (active) GuideTheme.focusText else 0xFFB5C5D3.toInt())
        if (holder.dateStart != game.start) { holder.dateStart = game.start; holder.dateText = SportsLeagues.label(game) + " · " + SportsEvents.date(game) }
        val situation = SportsCardContent.situation(display, hidden)
        // A race or tournament's leaders are already its score line; its detail is where to watch.
        val field = SportsLeagues.field(game.leagueId)
        val status = if (display.state != "pre" && !field) SportsText.status(display, hidden, System.currentTimeMillis()).removePrefix("LIVE · ")
            else if (field && display.state == "post") "" else game.networks.joinToString(" · ").ifBlank { "Broadcast to be announced" }
        setTextChanged(holder.detail, listOf(status, situation).filter { it.isNotBlank() }.joinToString(" · "))
        setTextChanged(holder.date, holder.dateText); cardStream(game).let { holder.stream.show(it, streamLooking(game, it)) }
        val scoreboard = SportsCardContent.scoreboard(display, hidden, if (display.state == "pre") GuideClock.time(game.start) else "")
        holder.scoreLine.visibility = if (scoreboard.message == null) VISIBLE else INVISIBLE
        holder.scoreMessage.isVisible = scoreboard.message != null; setTextChanged(holder.scoreMessage, scoreboard.message.orEmpty())
        holder.scoreMessage.setTextColor(if (active) GuideTheme.focusText else if (display.status == SportsScoreDelay.WAITING) 0xFFF1D39A.toInt() else Color.WHITE)
        (holder.scoreLine.getChildAt(1) as TextView).setTextColor(if (active) GuideTheme.focusText else 0xFFB6C6D6.toInt())
        teams.forEachIndexed { index, team ->
            val value = scoreboard.values.getOrNull(index)
            setTextChanged(holder.scoreValues[index], value?.let { if (team.possession) "▸ $it" else it }.orEmpty())
            holder.scoreValues[index].setTextColor(if (active) GuideTheme.focusText else if (team.leading || team.possession) 0xFFB6F3CE.toInt() else 0xFFE4EDF5.toInt())
        }
        styleBadge(holder.badge, game, active, display); describeCard(holder, game, display)
        val palette = when (display.state) { "in" -> 0xD02A403C.toInt(); "pre" -> 0xD02A3548.toInt(); "post" -> 0xD02E3440.toInt(); else -> 0xC0303943.toInt() }
        if (holder.palette != palette) { holder.palette = palette; holder.box.background = GuideTheme.background(resources.displayMetrics.density, palette) }
        paintPoster(holder, game)
    }
    /** Each logo's main color, taken once from the logo itself (by its address); null for a logo with no clear color. */
    private val crestColors = HashMap<String, Int?>()
    private fun crestUrl(game: SportsGame, index: Int) = game.teams.getOrNull(index)?.let { game.logos[it.id].orEmpty().ifBlank { it.logo } }.orEmpty()
    /**
     * The banner behind the logos: the two teams' colors, left team to right team, darkened so the logos stand out. A team
     * whose color is not known yet (its logo still loading), or a race or tournament, uses the league's color.
     */
    private fun paintPoster(holder: GameCard, game: SportsGame) {
        val league = when (game.leagueId) { "NFL", "NCAAF" -> 0xFF244C68.toInt(); "NBA", "NCAAM", "NCAAW" -> 0xFF4B3F70.toInt(); "MLB", "NCAABSB" -> 0xFF28574E.toInt(); "NHL" -> 0xFF365A70.toInt(); else -> 0xFF365D54.toInt() }
        val teams = if (game.teams.size == 2) List(2) { crestColors[crestUrl(game, it)] } else emptyList()
        val colors = if (teams.any { it != null }) intArrayOf(TeamColors.banner(teams[0] ?: league), TeamColors.banner(teams[1] ?: league)) else intArrayOf(league, 0xFF172332.toInt())
        val key = colors.contentHashCode() or 1
        if (holder.posterPalette != key) { holder.posterPalette = key; holder.poster.background = GuideTheme.banner(colors, resources.displayMetrics.density) }
    }
    private fun redrawVisiblePosters() {
        for (index in 0 until rows.childCount) {
            val holder = rows.getChildViewHolder(rows.getChildAt(index)) as? GameCard ?: continue
            games.getOrNull(holder.bindingAdapterPosition)?.let { drawCard(holder, it) }
        }
    }
    private class GameCard(val box: LinearLayout, val badge: TextView, val title: LinearLayout, val teamNames: List<TextView>, val teamRecords: List<TextView>, val scoreValues: List<TextView>, val scoreLine: LinearLayout, val scoreMessage: TextView, val detail: TextView, val date: TextView, val stream: CardStreamLine, val logos: List<ImageView>, val special: TextView, val poster: FrameLayout) : RecyclerView.ViewHolder(box) {
        var game: SportsGame? = null
        var textState: Pair<List<SportsCardTeamLine>, Boolean>? = null
        var palette = 0; var posterPalette = 0
        var dateStart = Long.MIN_VALUE; var dateText = ""
    }
    private class StreamCard(val play: GuideAdapter.Row) : RecyclerView.ViewHolder(play)
    companion object {
        private const val COLUMNS = 3
        private const val SKELETON_DELAY_MS = 150L
        private const val PROGRESS_MAX = 1000
        const val SEARCHING = "Searching your channels for this game…"
        const val CONFIRMING = "Confirming which channels are showing it…"
        const val CHECKING_SCHEDULES = "Checking channel schedules…"
        const val CHECKING_ARCHIVES = "Checking provider replays…"
        /** Card stream lines that mean "still looking"; a card shows its loading bar for these. */
        const val FIND_STREAM = "Select to find stream"
        const val CHECKING_NAMES = "Checking event channels…"
        private const val CHECKING_CATCHUP = "Checking catch-up…"
        private const val CATCHUP_PENDING = "Catch-up check pending"
        internal const val CARD_HEIGHT_DP = 140
        private const val REDZONE = "sports-redzone"
        private const val SCORE_PAYLOAD = "sports-card-score"
        private const val STREAM_PAYLOAD = "sports-card-stream"
        fun time(epoch: Long): String = GuideClock.dayTime(epoch)
        fun ordered(games: List<SportsGame>, followed: Set<String>, now: Long): List<SportsGame> = games.sortedWith(priority(followed, now, false))
        private fun priority(followed: Set<String>, now: Long, todayFirst: Boolean) = compareBy<SportsGame> { game ->
            val mine = game.teams.any { it.id in followed }
            if (todayFirst) when { mine && game.live(now) -> 0; game.live(now) -> 1; game.state == "pre" && game.start >= now && SportsSchedule.onDay(game.start, now) -> 2; mine && game.state == "pre" && game.start >= now -> 3; game.state == "pre" && game.start >= now -> 4; else -> 5 }
            else when { mine && game.live(now) -> 0; mine && game.state == "pre" && game.start >= now -> 1; game.live(now) -> 2; game.state == "pre" && game.start >= now -> 3; else -> 4 }
        }.thenBy { if (it.state == "post") -it.start else it.start }
        fun featured(games: List<SportsGame>, followed: Set<String>, now: Long, todayFirst: Boolean = false): SportsGame? = games.minWithOrNull(priority(followed, now, todayFirst))
    }
}
