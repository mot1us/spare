package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import androidx.core.view.isEmpty
import androidx.core.view.isVisible
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.VerticalGridView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** Details already available for a Library title. */
data class Spotlight(val meta: String, val plot: String, val backdrop: String)
data class WatchCard(val caption: String, val progress: Float? = null, val still: String = "")
data class BrowserRow(val key: String, val title: String, val detail: String = "", val poster: String = "", val description: String = "", val requestPoster: (((String) -> Unit) -> Unit)? = null, val longPress: (() -> Unit)? = null,
    val backdrop: String = "",
    /** [detail] is the viewer's own (a resume point, a Watchlist note): the banner keeps it ahead of the provider's facts. */
    val personal: Boolean = false,
    val watchCard: WatchCard? = null,
    val badge: String = "",
    /** A programme list's row state: Live, Catch-up, Aired or upcoming, shown as a tag at the row's start. */
    val status: RowStatus? = null, val select: () -> Unit) { val searchKey: String = ChannelSearch.key(title); val stableId = Channel.stableLongId(key) }

/**
 * Library, laid out like streaming apps: a tab line (Movies, Series, Watchlist…) over a large artwork banner that
 * describes the title under the cursor, then full-width poster rows or a grid. The main menu sits to the left.
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class MediaBrowserPanel(context: Context, private val button: (String, () -> Unit) -> Button, private val mode: (String) -> Unit,
    refresh: () -> Unit) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun label(size: Float) = TextView(context).apply { textSize = size; setTextColor(Color.WHITE); typeface = AppFont.face() }
    var navigation: (() -> Unit)? = null
    var favoriteAction: (() -> Unit)? = null
    var markWatchedAction: (() -> Unit)? = null
    private var favoriteIds = emptySet<String>()
    private var favoriteLabels = emptyMap<String, String>()
    private val saveTitle = button("Add to Watchlist") { favoriteAction?.invoke() }.apply { tag = "library-favorite"; visibility = GONE }
    private val markWatched = button("Mark all watched") { markWatchedAction?.invoke() }.apply { tag = "library-mark-watched"; visibility = GONE }
    private var allCategoryTitle = "All"
    private val banner = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = GONE; tag = "library-series-art" }
    private var bannerUrl = ""
    private val heading = label(16f).apply { tag = "library-heading"; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
    private val message = label(11f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(Color.LTGRAY); tag = "library-status" }
    // Spotlight: the focused title's artwork, name, details and plot above the grid, as streaming apps do.
    private val spotSource = label(11f).apply {
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        setTextColor(0xFFBFCBDA.toInt()); visibility = GONE
    }
    private val spotTitle = label(31f).apply {
        maxLines = 2; includeFontPadding = false; ellipsize = android.text.TextUtils.TruncateAt.END; tag = "library-spot-title"
    }
    private val spotMeta = label(13f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(0xFFC9D1DB.toInt()); tag = "library-spot-meta" }
    private val spotPlot = label(13f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(0xFFE3E8EE.toInt()); setLineSpacing(0f, 1.1f); tag = "library-spot-plot" }
    private val spotlight = LinearLayout(context).apply {
        orientation = VERTICAL; tag = "library-spotlight"; visibility = GONE
        // The text lines do not overlap. Alpha can be applied without an offscreen layer.
        forceHasOverlappingRendering(false)
    }
    private var spotKey: String? = null
    private var lastSpotAt = 0L
    var cachedSpotlight: ((BrowserRow) -> Spotlight?)? = null
    private var spotWaiting: BrowserRow? = null
    private var shelfFocus: BrowserRow? = null
    private val spotApply = Runnable { spotWaiting?.let { spotWaiting = null; showSpot(it) } }
    // Fixed heights: a wrap-content FrameLayout would stretch its full-bleed artwork to the whole screen.
    private val hero = FrameLayout(context)
    /** The page's name and state ("Fixture cinema · 80 titles") between the banner and the titles. */
    private val titleLine = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; tag = "library-title-line" }
    private var nostalgiaLoading = false
    private val loading = TuningBar(context).apply { isIndeterminate = true; visibility = GONE; tag = "library-loading" }
    var globalSearch: ((String) -> Unit)? = null
    // The search box only shows while it holds text, or as the archive filter; the tab line's search icon opens Search.
    private val search = EditText(context).apply { hint = "Search archived channels and programmes"; visibility = GONE; textSize = 13f; setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); isSingleLine = true; tag = "library-search"; typeface = AppFont.face(); imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH; showSoftInputOnFocus = false }
    // Leanback lists (Google's TV list engine) move the cursor and scroll; this panel only says where their edges lead.
    private val categories = VerticalGridView(context).apply {
        setNumColumns(1); itemAnimator = null; overScrollMode = OVER_SCROLL_NEVER
        tag = "library-categories"; visibility = GONE; isFocusableInTouchMode = true; isClickable = true
        setPadding(dp(8), dp(8), dp(8), dp(8)); elevation = dp(8).toFloat()
    }
    /** Hold Left's channel column: the section the viewer was in. The channel under the cursor shows its programmes. */
    private val channelTitle = label(12f).apply { tag = "history-section"; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(Color.LTGRAY); setPadding(dp(14), dp(10), dp(8), dp(2)) }
    private val channelList = VerticalGridView(context).apply {
        setNumColumns(1); itemAnimator = null; overScrollMode = OVER_SCROLL_NEVER
        tag = "history-channels"; setPadding(dp(8), dp(6), dp(8), dp(8))
    }
    private val channelPane = LinearLayout(context).apply { orientation = VERTICAL; visibility = GONE }
    private var channelRows = emptyList<Channel>()
    private var channelNote: (Channel) -> String = { "" }
    private var channelShown = ""
    private var channelPicked: ((Channel) -> Unit)? = null
    private var channelWaiting: Channel? = null
    /** The programmes follow the cursor once it rests: a held key only passes over the channels. */
    /** The cursor is on another channel. */
    var channelMoved: (() -> Unit)? = null
    private val channelSettled = Runnable { channelWaiting?.let { waiting -> channelWaiting = null; showChannel(waiting) } }
    private var channelSelected: ((Channel) -> Unit)? = null
    private val rows = VerticalGridView(context).apply { preserveFocusAfterLayout = false; setNumColumns(PosterGridLayout.COLUMNS); itemAnimator = null; overScrollMode = OVER_SCROLL_NEVER; tag = "library-items"; recycledViewPool.setMaxRecycledViews(0, PosterGridLayout.COLUMNS * 4)
        // Leave room for the focused poster's lift instead of clipping it at the grid edge.
        clipChildren = false; clipToPadding = false; setPadding(dp(12), dp(12), dp(12), dp(12)) }
    private val empty = label(13f).apply { setPadding(dp(14), dp(16), dp(14), dp(16)); tag = "library-empty" }
    private var allRows = emptyList<BrowserRow>()
    private var shownRows = emptyList<BrowserRow>()
    private var categoryNames = emptyList<String>()
    private var categoryLabels = emptyMap<String, String>()
    private var catalogFocusRequested = false
    // When the tile under the cursor is replaced (a category was picked and its titles arrive), Android hands focus to the
    // first control it finds: the Movies/Series buttons. That is not the viewer navigating there, so the cursor is sent on
    // to the titles it was heading for. Any direction key the viewer presses afterwards ends this.
    private var contentWantedAt = 0L
    private var navKeyAt = 0L
    private fun drifted() = navKeyAt <= contentWantedAt && (catalogFocusRequested || pending === rows || android.os.SystemClock.uptimeMillis() - contentWantedAt < 1500)
    private fun wantContent() { contentWantedAt = android.os.SystemClock.uptimeMillis() }
    private val recoverFocus = Runnable { if (isShown && drifted() && !rows.hasFocus() && !shelves.hasFocus() && !detailPane.isVisible) focusRows() }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER && event.keyCode != KeyEvent.KEYCODE_ENTER) navKeyAt = android.os.SystemClock.uptimeMillis()
        return super.dispatchKeyEvent(event)
    }
    private var contentsAvailable = true
    private var rowGroups = emptyMap<String, String>()
    private var group: String? = null
    private var catalogQuery: ((String?, String) -> Unit)? = null
    private var catalogSortable = true
    private var catalogMore: (() -> Unit)? = null
    private var hasMore = false
    private var catalogContext = ""
    private val anchors = mutableMapOf<String, String?>()
    private val contexts = mutableMapOf<String, Pair<String?, String>>()
    private var changingSearch = false
    private val searchHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val searchLater = Runnable { filter() }
    private fun anchorKey() = "$catalogContext:${group.orEmpty()}:${ChannelSearch.key(search.text.toString())}"
    private fun rememberAnchor() { anchors[anchorKey()] = rememberedKey }

    private var pending: RecyclerView? = null
    private var focusEpoch = 0
    private var columns = PosterGridLayout.COLUMNS
    private var grid = true
    // Posters are kept encrypted on disk (provider URLs can carry account details) so a
    // Library visit after a restart draws saved artwork instead of downloading it again.
    // Tiles decode at the size they are drawn (about 213x320 px on a 1080p TV, ~135 KB in RGB_565), so 36 MB holds
    // some 270 posters; only the details page asks for the larger 480 px copy. TMDB artwork is fetched at w342.
    private val images = LogoLoader(480, 36 * 1024 * 1024, posterFiles(context), opaque = true, threads = 2, source = PosterUrls::sized, dropOldest = true)
    private val tileDecode = posterDecodeSize(resources.displayMetrics)
    private val backdrops = LogoLoader(1280, 12 * 1024 * 1024, posterFiles(context), opaque = true, threads = 1, dropOldest = true)
    private val spotArt = LibraryBackdrop(context, backdrops).apply { tag = "library-spot-art" }
    private val shelves = CatalogShelves(context, images).apply { setPadding(dp(8), dp(4), dp(8), dp(12)); decode = tileDecode }
    /** Set while Movies/Series browse by category rows: the category picker opens a category (or, for All, the rows). */
    private var shelfPicked: ((String?) -> Unit)? = null
    private var shelfSearch: (() -> Unit)? = null
    private var submittedList = ""
    private val shelvesShown get() = shelves.isVisible && body.isVisible
    private val loadingView = LibraryLoading(context)
    private val detailPane = LinearLayout(context).apply { orientation = VERTICAL; visibility = GONE; tag = "library-details" }
    private var detailGeneration = 0
    private val body = LinearLayout(context)
    /** A series several playlists have, opened from Search: one button per copy, between the page's name and its episodes. */
    private val sourceScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; isFocusable = false; visibility = GONE }
    private val sourceRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; tag = "library-sources"; visibility = GONE }
    private var sourceButtons = emptyList<Button>()
    private val lists = LinearLayout(context).apply { orientation = VERTICAL }
    private var artworkHttp = false
    private val allowHttpOnReturn = { artworkHttp }
    private var rememberedKey: String? = null
    /** Home, Movies and Series, then this page's actions, on one line: Left/Right walk it. */
    private val tabStrip = LinearLayout(context).apply { tag = "library-section-rail"; orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val sectionControls = mutableListOf<Button>()
    private fun iconButton(icon: Int, name: String, click: () -> Unit) = ImageButton(context).apply {
        setImageResource(icon); contentDescription = name; scaleType = ImageView.ScaleType.CENTER; isFocusableInTouchMode = true
        setPadding(dp(8), dp(8), dp(8), dp(8)); setOnClickListener { click() }
    }
    private val refreshButton = iconButton(R.drawable.ic_refresh, "Refresh", refresh).apply { tag = "library-refresh" }
    /** Opens the calendar of the server's episodes; shown on Home when a media server fills it. */
    var calendarAction: (() -> Unit)? = null
    private val calendarButton = button("Calendar") { calendarAction?.invoke() }.apply { tag = "library-calendar"; visibility = GONE; maxLines = 1 }
    fun calendarShown(value: Boolean) { calendarButton.isVisible = value && !archive }
    private val searchButton = iconButton(R.drawable.ic_search, "Search") {
        if (archive) { search.requestFocus(); (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(search, InputMethodManager.SHOW_IMPLICIT) }
        else globalSearch?.invoke(search.text.toString())
    }.apply { tag = "library-search-button" }
    /** OK cycles the order of the Movies and Series grids; the choice is remembered. */
    var sortAction: (() -> String)? = null
    private val sortButton = button("Sort") { sortAction?.invoke()?.let(::sortLabel) }.apply { tag = "library-sort"; visibility = GONE; maxLines = 1 }
    fun sortLabel(value: String) { sortButton.text = "Sort · $value"; sortButton.contentDescription = "Sort order, $value. OK changes it." }
    private var selectedTab = "home"
    /** Home holds the lists (Continue watching, Up next, Watchlist or the server's Favorites); Movies and Series browse the titles. */
    private val tabs = listOf("Home" to "home", "Movies" to "movie", "Series" to "series")
    private val archiveHome = button("Channels") { mode("catchup") }.apply { tag = "archive-channels"; visibility = GONE }
    private fun tabTitle() = tabs.firstOrNull { it.second == selectedTab }?.first ?: "Library"
    private var archive = false
    private var guideOpacity = -1
    init {
        orientation = VERTICAL; clipToPadding = false; tag = "library-panel"; visibility = GONE; setPadding(dp(24), dp(18), dp(24), dp(18)); setBackgroundColor(GuideTheme.current.background or Color.BLACK)
        tabs.forEach { (title, key) ->
            sectionControls.add(button(title) { selectTab(key); hideKeyboard(); mode(key) }.apply { tag = "library-tab:$key" })
        }
        sectionControls.add(archiveHome)
        val actions = listOf<View>(calendarButton, sortButton, saveTitle, markWatched, searchButton, refreshButton)
        sectionControls.forEach { control -> control.textSize = 13f; tabStrip.addView(control, LayoutParams(-2, dp(34)).apply { marginEnd = dp(4) }) }
        tabStrip.addView(View(context), LayoutParams(0, 1, 1f))
        actions.forEach { control -> tabStrip.addView(control, LayoutParams(if (control is ImageButton) dp(36) else -2, dp(34)).apply { marginStart = dp(6) }) }
        (sectionControls + actions).forEach { control ->
            // Only the tabs can be where Android drops the cursor when the titles under it are replaced; actions never are.
            control.setOnFocusChangeListener { _, active ->
                if (active && control in sectionControls && drifted()) { searchHandler.removeCallbacks(recoverFocus); searchHandler.post(recoverFocus) }
                else if (active) { ++focusEpoch; pending = null; catalogFocusRequested = false }
            }
            control.setOnKeyListener { _, key, event -> when (key) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        val visible = (sectionControls + actions).filter { it.isVisible }
                        val next = visible.indexOf(control) + if (key == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                        if (next < 0) navigation?.invoke() else visible.getOrNull(next)?.requestFocus()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        hideKeyboard()
                        when { detailPane.isVisible -> detailPane.findViewWithTag<View>("library-play")?.requestFocus(); search.isVisible -> search.requestFocus(); sourceRow.isVisible -> focusSources(); else -> focusRows() }
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> true
                else -> false
            } }
        }
        titleLine.addView(heading, LayoutParams(-2, -2))
        titleLine.addView(message, LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        titleLine.addView(banner, LayoutParams(dp(18), dp(26)).apply { marginStart = dp(8) })
        spotlight.addView(spotSource, LayoutParams(-1, -2).apply { bottomMargin = dp(5) })
        spotlight.addView(spotTitle, LayoutParams(-1, -2))
        spotlight.addView(spotMeta, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        spotlight.addView(spotPlot, LayoutParams(dp(445), -2).apply { topMargin = dp(8) })
        hero.apply { tag = "library-hero"; clipChildren = true }
        // The artwork spans the whole banner; the scrim hides it under the text on the left and fades it in to the right.
        hero.addView(spotArt, FrameLayout.LayoutParams(-1, -1))
        hero.addView(LinearLayout(context).apply {
            orientation = VERTICAL; setPadding(dp(24), dp(18), dp(24), dp(12))
            addView(tabStrip, LayoutParams(-1, dp(40)))
            addView(View(context), LayoutParams(-1, 0, 1f))
            addView(spotlight, LayoutParams(dp(534), -2).apply { marginStart = dp(6) })
        }, FrameLayout.LayoutParams(-1, -1))
        body.orientation = HORIZONTAL
        body.addView(categories, LayoutParams(dp(CATEGORY_WIDTH_DP), -1).apply { marginEnd = dp(8) })
        channelPane.addView(channelTitle, LayoutParams(-1, -2)); channelPane.addView(channelList, LayoutParams(-1, 0, 1f))
        body.addView(channelPane, 0, LayoutParams(dp(CHANNEL_WIDTH_DP), -1).apply { marginEnd = dp(8) })
        lists.addView(empty)
        lists.addView(rows, LayoutParams(-1, 0, 1f))
        lists.addView(shelves, LayoutParams(-1, 0, 1f))
        lists.addView(loadingView, LayoutParams(-1, 0, 1f))
        loadingView.setOnKeyListener { _, code, event ->
            if (event.action != KeyEvent.ACTION_DOWN) false
            else when (code) { KeyEvent.KEYCODE_DPAD_UP -> { focusToolbar(); true }; KeyEvent.KEYCODE_DPAD_LEFT -> { navigation?.invoke(); true }; else -> false }
        }
        body.addView(lists, LayoutParams(0, -1, 1f))
        shelves.exitUp = { leaveUp() }
        shelves.exitLeft = { navigation?.invoke() }
        shelves.focused = { row -> rememberedKey = row.key; ++focusEpoch; pending = null; shelfFocus = row; showSpot(row) }
        addView(hero, LayoutParams(-1, dp(HERO_COMPACT_DP)).apply {
            leftMargin = -dp(24); rightMargin = -dp(24); topMargin = -dp(18)
        })
        addView(loading, LayoutParams(-1, dp(3)))
        addView(titleLine, LayoutParams(-1, dp(28)).apply { leftMargin = dp(6) })
        addView(search, LayoutParams(-1, dp(36)).apply { bottomMargin = dp(4) })
        sourceScroll.addView(sourceRow)
        addView(sourceScroll, LayoutParams(-1, dp(40)).apply { leftMargin = dp(6); bottomMargin = dp(4) })
        addView(body, LayoutParams(-1, 0, 1f))
        addView(detailPane, LayoutParams(-1, 0, 1f))
        categories.adapter = object : RecyclerView.Adapter<Holder>() {
            init { setHasStableIds(true) }
            override fun getItemId(position: Int) = (if (position == 0) "All" else categoryNames[position - 1]).hashCode().toLong()
            override fun getItemCount() = categoryNames.size + 1
            override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Holder(cell(13f, 42))
            override fun onBindViewHolder(holder: Holder, position: Int) {
                holder.text.background = GuideTheme.background(resources.displayMetrics.density)
                holder.text.setTextColor(GuideTheme.ink()); holder.text.typeface = AppFont.face(); holder.text.textSize = 13f * GuideTheme.textScale
                val name = if (position == 0) null else categoryNames[position - 1]
                holder.text.text = name?.let { categoryLabels[it] ?: it } ?: allCategoryTitle; holder.text.isSelected = group == name
                holder.text.contentDescription = "Category · ${name ?: "All"}"
                holder.text.tag = "library-category:${name ?: "all"}"
                holder.text.setOnClickListener {
                    shelfPicked?.let { picked -> wantContent(); picked(name); return@setOnClickListener }
                    val before = if (group == null) 0 else categoryNames.indexOf(group).plus(1)
                    catalogFocusRequested = false; rememberAnchor(); group = name; rememberedKey = anchors[anchorKey()]
                    updateBrowseControls(); filter()
                    if (before in 0 until itemCount) notifyItemChanged(before); notifyItemChanged(position)
                    focusRows()
                }
                holder.text.setOnFocusChangeListener { _, active -> if (active) { ++focusEpoch; pending = null; catalogFocusRequested = false } }
                holder.text.setOnKeyListener { _, key, event ->
                    val position = holder.bindingAdapterPosition
                    if (position == RecyclerView.NO_POSITION) return@setOnKeyListener true
                    when (key) {
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { if (event.action == KeyEvent.ACTION_DOWN && !channelPane.isVisible) focusRows(); true }
                        KeyEvent.KEYCODE_DPAD_LEFT -> { if (event.action == KeyEvent.ACTION_DOWN) { if (channelPane.isVisible) focusRows() else navigation?.invoke() }; true }
                        else -> false
                    }
                }
            }
        }
        channelList.adapter = object : RecyclerView.Adapter<Holder>() {
            init { setHasStableIds(true) }
            override fun getItemId(position: Int) = Channel.stableLongId(channelRows[position].id)
            override fun getItemCount() = channelRows.size
            override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Holder(cell(13f, 48))
            override fun onBindViewHolder(holder: Holder, position: Int) {
                val channel = channelRows[position]; val note = channelNote(channel)
                holder.text.background = GuideTheme.background(resources.displayMetrics.density, 0x44323D4B)
                holder.text.setTextColor(GuideTheme.ink()); holder.text.typeface = AppFont.face(); holder.text.textSize = 13f * GuideTheme.textScale
                holder.text.text = channelLabel(holder.text, channel, note)
                holder.text.tag = "history-channel:${channel.id}"; holder.text.isSelected = channel.id == channelShown
                holder.text.contentDescription = channelDescription(channel, note)
                holder.text.setOnClickListener { channelPicked?.invoke(channel) }
                holder.text.setOnFocusChangeListener { _, active -> if (active) {
                    ++focusEpoch; pending = null; catalogFocusRequested = false
                    channelWaiting = channel; searchHandler.removeCallbacks(channelSettled); searchHandler.postDelayed(channelSettled, 120); channelMoved?.invoke()
                } }
            }
        }
        channelList.setOnKeyInterceptListener { event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyInterceptListener false
            val position = channelList.selectedPosition
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> if (position <= 0) { if (event.repeatCount == 0) leaveUp(); true } else false
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (event.repeatCount == 0) navigation?.invoke(); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (event.repeatCount == 0) { settleChannel(); if (shownRows.isNotEmpty()) focusRows() }; true }
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { if (channelRows.isNotEmpty()) {
                    val page = (channelList.height / (channelList.getChildAt(0)?.height?.takeIf { it > 0 } ?: channelList.height)).coerceAtLeast(1)
                    val down = event.keyCode == KeyEvent.KEYCODE_PAGE_DOWN || event.keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN
                    focusAt(channelList, (position + if (down) page else -page).coerceIn(0, channelRows.lastIndex))
                }; true }
                else -> false
            }
        }
        rows.adapter = object : RecyclerView.Adapter<PosterHolder>() {
            init { setHasStableIds(true) }
            override fun getItemId(position: Int) = shownRows[position].stableId
            override fun getItemCount() = shownRows.size
            override fun onCreateViewHolder(parent: ViewGroup, type: Int): PosterHolder = PosterHolder(LibraryPosterTile(context, artworkOnly = false, allowHttpOnReturn = allowHttpOnReturn))
            override fun onBindViewHolder(holder: PosterHolder, position: Int) {
                val item = shownRows[position]
                val favorite = item.key in favoriteIds
                // A poster grid has the spotlight above it naming the title under the cursor, so its posters carry no text.
                val postersOnly = grid && !archive
                holder.box.configure(if (grid) LibraryPosterTile.Layout.GRID else LibraryPosterTile.Layout.LIST, captioned = !postersOnly)
                holder.box.appearance()
                holder.box.tag = "library-item:${item.key}"
                holder.box.contentDescription = item.status?.let { "${it.label}. " }.orEmpty() + item.badge.takeIf(String::isNotBlank)?.let { "$it. " }.orEmpty() + "${item.title}. ${item.detail}" + if (favorite) ". In Watchlist" else ""
                holder.box.bind(item.key, LibraryPosterTile.Content(
                    (if (favorite) "★ " else "") + item.title, favoriteLabels[item.key] ?: item.detail, item.poster, item.badge.ifBlank { if (favorite && postersOnly) "★" else "" }, item.status,
                ), images, artworkHttp, item.requestPoster, tileDecode)
                holder.box.setOnClickListener { if (contentsAvailable) { hideKeyboard(); shownRows.getOrNull(holder.bindingAdapterPosition)?.select?.invoke() } }
                holder.box.setOnLongClickListener { shownRows.getOrNull(holder.bindingAdapterPosition)?.longPress?.let { it(); true } ?: false }
                holder.box.setOnFocusChangeListener { _, active -> if (active) { rememberedKey = item.key; ++focusEpoch; pending = null; shownRows.getOrNull(holder.bindingAdapterPosition)?.let(::showSpot) } }
                if (holder.box.hasFocus()) showSpot(item)
                scheduleGridReadAhead()
            }
        }
        categories.setOnKeyInterceptListener { event ->
            // Up from the first category leaves for the tab line.
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP && categories.selectedPosition <= 0) { if (event.repeatCount == 0) leaveUp(); true } else false
        }
        rows.setOnKeyInterceptListener { event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyInterceptListener false
            // While a key is held the grid is flying past: posters wait until it stops.
            if (event.repeatCount > 0) images.quiet()
            val position = rows.selectedPosition
            when (event.keyCode) {
                // Up from the top row leaves for the search box or the tab line; a held key stops at the top instead.
                KeyEvent.KEYCODE_DPAD_UP -> if (position < columns) { if (event.repeatCount == 0) leaveUp(); true } else false
                KeyEvent.KEYCODE_DPAD_LEFT -> if (!grid || position % columns == 0) { if (event.repeatCount == 0) focusBrowseRail(); true } else false
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (channelPane.isVisible) { if (event.repeatCount == 0 && categories.isVisible) focusCategories(); true } else false
                // Page and Channel keys jump a screen of posters at a time through long catalogs.
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { if (shownRows.isNotEmpty()) {
                    val tile = rows.getChildAt(0)?.height?.takeIf { it > 0 } ?: rows.height
                    val page = (rows.height / tile).coerceAtLeast(1) * columns
                    val down = event.keyCode == KeyEvent.KEYCODE_PAGE_DOWN || event.keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN
                    focusAt(rows, (position + if (down) page else -page).coerceIn(0, shownRows.lastIndex))
                }; true }
                else -> false
            }
        }
        rows.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ -> if (right - left != oldRight - oldLeft) rows.post(::sizeColumns) }
        rows.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(list: RecyclerView, dx: Int, dy: Int) {
                val last = (0 until list.childCount).maxOfOrNull { list.getChildAdapterPosition(list.getChildAt(it)) } ?: return
                if (hasMore && last >= shownRows.size - 16) { hasMore = false; catalogMore?.invoke() }
            }
        })
        search.addTextChangedListener(object : TextWatcher { override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {} ; override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { showSearchBox(); if (!changingSearch) { searchHandler.removeCallbacks(searchLater); searchHandler.postDelayed(searchLater, 180) } }; override fun afterTextChanged(s: Editable?) {} })
        search.setOnEditorActionListener { _, _, _ -> hideKeyboard(); focusAt(rows, 0); true }
        search.setOnClickListener { if (!archive) globalSearch?.invoke(search.text.toString()) else (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(search, InputMethodManager.SHOW_IMPLICIT) }
        search.setOnKeyListener { _, key, event -> when (key) { KeyEvent.KEYCODE_DPAD_CENTER -> if (!archive && globalSearch != null) { if (event.action == KeyEvent.ACTION_UP) globalSearch?.invoke(search.text.toString()); true } else false; KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) { hideKeyboard(); if (sourceRow.isVisible) focusSources() else focusRows() }; true }; KeyEvent.KEYCODE_DPAD_UP -> { if (event.action == KeyEvent.ACTION_DOWN) { hideKeyboard(); focusToolbar() }; true }; else -> false } }
    }
    private fun cell(size: Float, height: Int) = label(size).apply {
        isFocusableInTouchMode = true; isClickable = true; gravity = Gravity.CENTER_VERTICAL; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(12), dp(5), dp(12), dp(5)); setTextColor(GuideTheme.ink()); background = GuideTheme.background(resources.displayMetrics.density, 0x44323D4B)
        layoutParams = RecyclerView.LayoutParams(-1, dp(height)).apply { bottomMargin = dp(5) }
        setOnFocusChangeListener { _, active -> if (active) { ++focusEpoch; pending = null } }
    }
    fun page(title: String, detail: String, busy: Boolean) { listBusy = busy && archive; heading.text = title; message.text = detail; loading.isVisible = busy && (archive || shownRows.isEmpty() && !shelvesShown && !detailPane.isVisible); syncTitleLine() }

    private fun syncTitleLine() {
        val info = message.text.toString()
        val home = shelvesShown && heading.text == "Home" && (info.startsWith("From ") || info.endsWith("saved on this TV") || info.isEmpty())
        titleLine.isVisible = !detailPane.isVisible && !home
        spotSource.isVisible = home && info.isNotBlank()
        if (home) spotSource.text = info
    }
    fun confirmation(value: String) { message.text = value; message.announceForAccessibility(value) }
    @SuppressLint("NotifyDataSetChanged")
    /** [focusKey]: the row the cursor starts on. */
    fun submit(values: List<BrowserRow>, groups: Map<String, String> = emptyMap(), reset: Boolean = true, posters: Boolean = true, initialGroup: String? = null, allTitle: String = "All", focusKey: String? = null, nothing: String = "No titles to show.") {
        nothingText = nothing
        stopCatalog(); showGrid(); shelfPicked = null
        allCategoryTitle = allTitle
        browse()
        grid = posters; columns = if (grid) PosterGridLayout.COLUMNS else 1
        if (posters) seriesSpot = null
        sizeColumns(); spotMode()
        if (reset) { group = null; search.setText(""); rememberedKey = null }
        if (focusKey != null) rememberedKey = focusKey
        contentsAvailable = true; rows.alpha = 1f
        allRows = values; rowGroups = groups; categoryNames = groups.values.distinct(); categoryLabels = emptyMap()
        if (group !in categoryNames) group = null
        // A different list (another series) starts on its suggested group; the same list keeps the viewer's choice.
        val listKey = values.firstOrNull()?.key.orEmpty() + ":" + values.size
        if (initialGroup != null && initialGroup in categoryNames && (group == null && listKey != submittedList)) group = initialGroup
        submittedList = listKey
        updateBrowseControls()
        categories.adapter?.notifyDataSetChanged(); filter()
    }
    @SuppressLint("NotifyDataSetChanged")
    private fun filter() {
        if (shelvesShown) {
            // Typing on the rows home searches the whole catalog: hand the text to the grid that replaces the rows.
            val text = search.text.toString()
            if (text.isNotBlank()) shelfSearch?.let { go -> contexts[shelves.catalog] = null to text; go() }
            return
        }
        val query = ChannelSearch.key(search.text.toString())
        catalogQuery?.let { ++focusEpoch; pending = null; hasMore = false; it(group, query); return }
        // Filtering preserves provider order. A full Myers diff becomes quadratic when
        // a large catalog loses most entries; only visible holders need rebinding.
        ++focusEpoch; pending = null; rows.stopScroll()
        if (!detailPane.isVisible && seriesSpot == null) { spotKey = null; spotMode() }
        shownRows = allRows.filter { (group == null || rowGroups[it.key] == group) && (query.isEmpty() || it.searchKey.contains(query)) }
        rows.adapter?.notifyDataSetChanged()
        searchHandler.removeCallbacks(stillLoading)
        empty.visibility = if (shownRows.isEmpty()) VISIBLE else GONE
        // A list still being read is not an empty one. A quick answer needs no words at all.
        val waiting = allRows.isEmpty() && listBusy
        empty.text = if (waiting) "" else if (allRows.isEmpty()) nothingText else "No matching titles."
        if (waiting) searchHandler.postDelayed(stillLoading, 700)
    }
    private var listBusy = false
    private var nothingText = "No titles to show."
    private val stillLoading = Runnable { if (listBusy && shownRows.isEmpty()) empty.text = "Loading…" }

    fun clearCategorySelection() {
        rememberAnchor(); group = null; rememberedKey = null
        contexts[catalogContext] = null to search.text.toString()
    }
    fun bindCatalog(key: String, groups: Map<String, String>, query: (String?, String) -> Unit, more: () -> Unit, allTitle: String = "All", initialGroup: String? = null, picked: ((String?) -> Unit)? = null, sortable: Boolean = true) {
        catalogSortable = sortable
        allCategoryTitle = allTitle; showGrid(); shelfPicked = picked
        grid = true; seriesSpot = null; browse(); columns = PosterGridLayout.COLUMNS; sizeColumns()
        if (catalogContext != key || catalogQuery == null) {
            if (catalogQuery != null) { rememberAnchor(); contexts[catalogContext] = group to search.text.toString() }; catalogContext = key
            val saved = contexts[key]; group = saved?.first?.takeIf { it in groups }; changingSearch = true; search.setText(saved?.second.orEmpty()); search.setSelection(search.text.length); changingSearch = false
            rememberedKey = anchors[anchorKey()]
        }
        if (initialGroup != null && group != initialGroup) { rememberAnchor(); group = initialGroup; rememberedKey = anchors[anchorKey()]; categories.adapter?.notifyItemRangeChanged(0, categoryNames.size + 1) }
        catalogQuery = query; catalogMore = more; catalogLabels(groups); filter()
    }
    private fun showGrid() {
        if (shelves.isVisible) { shelves.visibility = GONE; rows.visibility = VISIBLE }
        if (loadingView.showing) { rows.visibility = VISIBLE; endLoading(rows) }
    }
    /** Library is getting a catalog ready: calm steps and placeholder rows instead of a grid that grows and redraws. */
    fun showLoading(kind: String, downloading: Boolean) {
        val first = !loadingView.showing
        if (first) { rows.visibility = GONE; shelves.visibility = GONE; empty.visibility = GONE; clearSpot() }
        loadingView.show(kind, downloading)
        // Nothing else in the content can hold the remote now; left alone it fell to the menu, which opened over the steps.
        if (first) { catalogFocusRequested = true; loadingView.requestFocus() }
    }
    internal fun loadingStep(step: LibraryLoading.Step) { if (loadingView.showing) loadingView.step(step) }
    val loadingShown get() = loadingView.showing
    /** Leaves the loading view for an empty grid, as when the catalog could not be read. */
    fun hideLoading() {
        if (!loadingView.showing) return
        val held = loadingView.hasFocus()
        loadingView.hide(); rows.visibility = VISIBLE
        if (held) focusRows()
    }
    private fun endLoading(content: View) {
        // The remote waited on the steps: the rows or grid take it as they arrive.
        if (loadingView.hasFocus()) catalogFocusRequested = true
        loadingView.hide()
        if (Motion.panel > 0) { content.alpha = 0f; content.animate().alpha(1f).setDuration(Motion.panel).start() }
    }
    /** Category rows for Movies or Series; rows keep their titles and positions when shown again for the same catalog. */
    @SuppressLint("NotifyDataSetChanged")
    internal fun showShelves(key: String, groups: Map<String, String>, load: (String) -> Unit, release: (String) -> Unit, open: (String) -> Unit, picked: (String?) -> Unit, focus: Boolean,
        initial: Map<String, CatalogShelves.Data> = emptyMap(), rail: Map<String, String> = groups, search: (() -> Unit)? = null,
        authoritative: Boolean = false) {
        stopCatalog(); browse()
        allCategoryTitle = "All"; group = null; shelfPicked = picked; shelfSearch = search
        grid = true; seriesSpot = null; contentsAvailable = true; contexts.remove(key)
        changingSearch = true; this.search.setText(""); changingSearch = false
        rows.visibility = GONE; empty.visibility = GONE
        // The hidden grid releases its tiles (and their bitmaps) while the rows are shown.
        if (shownRows.isNotEmpty() || allRows.isNotEmpty()) { ++focusEpoch; pending = null; shownRows = emptyList(); allRows = emptyList(); hasMore = false; rows.adapter?.notifyDataSetChanged() }
        shelves.load = load; shelves.release = release; shelves.open = open; shelves.http = artworkHttp
        shelves.favoriteIds = favoriteIds; shelves.favoriteLabels = favoriteLabels
        shelves.show(key, groups.map { (id, title) -> CatalogShelves.Shelf(id, title) }, initial, authoritative)
        if (loadingView.showing) endLoading(shelves)
        catalogLabels(rail); spotMode()
        if (spotKey == null) groups.keys.firstNotNullOfOrNull { initial[it]?.rows?.firstOrNull() }?.let(::showSpot)
        if (focus || catalogFocusRequested) { catalogFocusRequested = false; shelves.post { if (shelvesShown) shelves.focusCurrent() } }
    }
    internal fun shelf(id: String, value: CatalogShelves.Data) {
        shelves.update(id, value)
        if (shelvesShown && spotKey == null) value.rows.firstOrNull()?.let(::showSpot)
    }
    val shelfCatalog get() = shelves.catalog.takeIf { shelvesShown }
    @SuppressLint("NotifyDataSetChanged")
    fun catalogLabels(groups: Map<String, String>) {
        val names = groups.keys.toList()
        if (categoryNames != names) { categoryNames = names; categoryLabels = groups; categories.adapter?.notifyDataSetChanged() }
        else if (categoryLabels != groups) { categoryLabels = groups; categories.adapter?.notifyItemRangeChanged(0, categoryNames.size + 1) }
        updateBrowseControls()
    }
    @SuppressLint("NotifyDataSetChanged")
    fun catalogPage(values: List<BrowserRow>, append: Boolean, more: Boolean) {
        showGrid()
        val old = shownRows
        val samePrefix = values.size >= old.size && old.indices.all { old[it].key == values[it].key }
        val focus = rows.hasFocus(); val restore = rememberedKey
        contentsAvailable = true; rows.alpha = 1f
        shownRows = values; allRows = emptyList(); hasMore = more
        if (samePrefix) {
            for (index in old.indices) {
                val before = old[index]; val after = values[index]
                if (before.title != after.title || before.detail != after.detail || before.poster != after.poster || before.description != after.description || before.status != after.status || before.badge != after.badge) rows.adapter?.notifyItemChanged(index)
            }
            if (values.size > old.size) rows.adapter?.notifyItemRangeInserted(old.size, values.size - old.size)
        } else {
            ++focusEpoch; pending = null; rows.adapter?.notifyDataSetChanged()
            // New contents (another category or search): the spotlight must not keep describing a title that left the grid.
            if (!detailPane.isVisible && seriesSpot == null) { spotKey = null; spotMode() }
        }
        empty.visibility = if (values.isEmpty()) VISIBLE else GONE; empty.text = "No matching titles."
        if ((catalogFocusRequested || !append && focus && !samePrefix) && values.isNotEmpty()) { catalogFocusRequested = false; rememberedKey = restore; focusRows() }
        // A short page of duplicates can leave every tile visible without generating another scroll event.
        if (append && more && values.size in 1..(columns * 3)) rows.post {
            if (shownRows === values && hasMore && rows.findViewHolderForAdapterPosition(values.lastIndex) != null) {
                hasMore = false
                catalogMore?.invoke()
            }
        }
    }
    val gridGroup get() = group
    val gridFocused get() = rows.hasFocus()
    val gridCursor get() = rememberedKey
    fun restoreGridFocus(key: String) { rememberedKey = key; focusRows() }

    fun catalogBusy(block: Boolean = false) { hasMore = false; if (block) { contentsAvailable = false; rows.alpha = .35f } }
    fun stopCatalog() { if (catalogQuery != null) { rememberAnchor(); contexts[catalogContext] = group to search.text.toString() }; catalogQuery = null; catalogMore = null; hasMore = false; searchHandler.removeCallbacks(searchLater) }
    /** Lists opened from Home (Up next, Watchlist, Continue watching, the server's rows) keep Home selected. */
    fun selectTab(key: String) {
        selectedTab = if (key in setOf("movie", "series")) key else "home"
        sectionControls.forEach { it.isSelected = it.tag == "library-tab:$selectedTab" }
    }
    private var savedNow = false
    private var detailWatch: Button? = null
    /** A media server's title is saved to the server's Favorites; a playlist's title to this TV's Watchlist. */
    private var listName = "Watchlist"
    private fun watchLabel(saved: Boolean) = if (saved) "★ In $listName" else "Add to $listName"
    fun favoriteTitle(item: OnDemand?, saved: Boolean, canMarkWatched: Boolean = false, allWatched: Boolean = false) {
        listName = if (item != null && Jellyfin.native(item.id) != null) "Favorites" else "Watchlist"
        savedNow = saved; detailWatch?.text = watchLabel(saved)
        // A movie's details page has its own Watchlist button beside Play; the tab line shows one only where that is missing.
        saveTitle.isVisible = item != null && detailWatch?.isAttachedToWindow != true; saveTitle.text = watchLabel(saved)
        saveTitle.contentDescription = if (saved) "Remove ${item?.title} from $listName" else "Add ${item?.title} to $listName"
        markWatched.isVisible = item?.kind == "series" && saved && canMarkWatched
        markWatched.text = if (allWatched) "Mark unwatched" else "Mark all watched"
    }
    fun favorites(ids: Set<String>, labels: Map<String, String>) {
        if (favoriteIds == ids && favoriteLabels == labels) return
        favoriteIds = ids; favoriteLabels = labels; rows.adapter?.notifyItemRangeChanged(0, shownRows.size)
        shelves.favoriteIds = ids; shelves.favoriteLabels = labels; shelves.refreshTiles()
    }
    fun seriesArtwork(item: OnDemand?, spot: Spotlight? = null) {
        seriesSpotlight(item, spot)
        bannerUrl = item?.poster.orEmpty(); banner.isVisible = bannerUrl.isNotBlank()
        val url = bannerUrl
        fun draw() { if (bannerUrl == url) banner.setImageBitmap(images.get(url, artworkHttp, tileDecode) {}) }
        banner.setImageBitmap(images.get(url, artworkHttp, tileDecode, ::draw))
    }
    fun refreshPosters() { rows.adapter?.notifyItemRangeChanged(0, shownRows.size) }
    private fun updateBackground() {
        // Only Archive can show the channel underneath. A flat fill avoids shading every Library pixel.
        if (archive) background = GuideTheme.guideBackground(guideOpacity)
        else setBackgroundColor(GuideTheme.current.background or Color.BLACK)
    }

    fun archiveMode(value: Boolean) {
        if (archive != value) { archive = value; updateBackground() }
        if (!value) loading.isVisible = false
        channels("", null)
        archiveHome.isVisible = value; spotMode()
        sectionControls.filter { it !== archiveHome }.forEach { it.isVisible = !value }
        showSearchBox()
    }
    fun focusToolbar(calendar: Boolean = false) {
        ++focusEpoch; pending = null; catalogFocusRequested = false; contentWantedAt = 0; hideKeyboard()
        if (calendar && calendarButton.isShown && calendarButton.requestFocus()) return
        (if (archive) archiveHome else sectionControls.firstOrNull { it.tag == "library-tab:$selectedTab" })?.requestFocus()
    }
    /** Back from the titles goes to the tab line first; Back again leaves Library. */
    fun focusRailFromContent(): Boolean {
        if (archive || !hasFocus() || tabStrip.hasFocus()) return false
        focusToolbar()
        return tabStrip.hasFocus()
    }
    /** The search box shows as the archive filter, or while it holds text a search put there. */
    private fun showSearchBox() {
        val shown = !detailPane.isVisible && (archive || search.text.isNotEmpty())
        if (search.isVisible == shown) return
        if (!shown && search.hasFocus()) { search.visibility = GONE; focusRows() } else search.visibility = if (shown) VISIBLE else GONE
    }
    private fun updateBrowseControls() {
        categories.isVisible = body.isVisible && categoryNames.isNotEmpty()
        sortButton.isVisible = body.isVisible && catalogQuery != null && catalogSortable
        sourceRow.isVisible = body.isVisible && sourceButtons.isNotEmpty()
        sourceScroll.isVisible = sourceRow.isVisible
    }
    private fun leaveUp() { if (sourceRow.isVisible) focusSources() else if (search.isVisible) search.requestFocus() else focusToolbar() }
    fun sources(choices: List<Pair<String, () -> Unit>>, current: Int = -1, limit: Int = MAX_SOURCES, label: String = "Source") {
        if (choices.isEmpty() && sourceButtons.isEmpty()) return
        sourceRow.removeAllViews()
        if (choices.isNotEmpty()) sourceRow.addView(label(12f).apply { text = label; setTextColor(Color.LTGRAY); setPadding(0, 0, dp(12), 0) }, LayoutParams(-2, -2))
        sourceButtons = choices.take(limit).mapIndexed { index, (name, choose) ->
            button(name) { wantContent(); choose() }.apply {
                tag = "library-source:$index"; isSelected = index == current; maxLines = 1; maxWidth = dp(260); ellipsize = android.text.TextUtils.TruncateAt.END
                contentDescription = "$label · $name" + if (index == current) ", showing" else ""
                setOnFocusChangeListener { _, active -> if (active) { ++focusEpoch; pending = null; catalogFocusRequested = false } }
                setOnKeyListener { _, key, event -> when (key) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (event.action == KeyEvent.ACTION_DOWN) (index + if (key == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1).let { if (it < 0) navigation?.invoke() else sourceButtons.getOrNull(it)?.requestFocus() }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) focusRows(); true }
                    KeyEvent.KEYCODE_DPAD_UP -> { if (event.action == KeyEvent.ACTION_DOWN) { if (search.isVisible) search.requestFocus() else focusToolbar() }; true }
                    else -> false
                } }
                sourceRow.addView(this, LayoutParams(-2, dp(34)).apply { marginEnd = dp(8) })
            }
        }
        styleSources(); updateBrowseControls()
    }
    private fun styleSources() = sourceButtons.forEach { it.background = GuideTheme.background(resources.displayMetrics.density); it.setTextColor(GuideTheme.ink()); it.setPadding(dp(14), 0, dp(14), 0); it.minWidth = 0; it.minimumWidth = 0 }
    /** The copy now shown, which also holds the remote while its episodes load or when they can't. */
    fun focusSources() { if (sourceRow.isVisible) { wantContent(); (sourceButtons.firstOrNull { it.isSelected } ?: sourceButtons.firstOrNull())?.requestFocus() } }
    /** Episodes have arrived: they take the remote, unless the viewer has moved along the sources meanwhile. */
    fun focusEpisodes() { if (!sourceRow.hasFocus() || navKeyAt <= contentWantedAt) focusRows() }
    /**
     * Hold Left: [list] (the section the viewer was in) stands beside the programmes, at [current]. [selected] is called for
     * the channel the cursor rests on, [picked] for OK. The days move to the programmes' other side. Null hides the column.
     */
    @SuppressLint("NotifyDataSetChanged")
    fun channels(title: String, list: List<Channel>?, current: String = "", note: (Channel) -> String = { "" }, selected: ((Channel) -> Unit)? = null, picked: ((Channel) -> Unit)? = null) {
        searchHandler.removeCallbacks(channelSettled); channelWaiting = null
        channelNote = note; channelSelected = selected; channelPicked = picked; channelShown = current; channelTitle.text = title
        val shown = list.orEmpty().isNotEmpty()
        if (channelRows !== list) { channelRows = list.orEmpty(); channelList.adapter?.notifyDataSetChanged() }
        if (channelPane.isVisible != shown) {
            channelPane.isVisible = shown
            body.removeView(categories)
            body.addView(categories, if (shown) body.childCount else 1, LayoutParams(dp(if (shown) DAY_WIDTH_DP else CATEGORY_WIDTH_DP), -1).apply { if (shown) marginStart = dp(8) else marginEnd = dp(8) })
        }
        if (shown) channelRows.indexOfFirst { it.id == current }.takeIf { it >= 0 }?.let(channelList::setSelectedPosition)
    }
    val channelsFocused get() = channelList.hasFocus()
    /** What is on now keeps the second line: a name too long for the first is cut in the middle, as names often differ at the end (HB, LB). */
    private fun channelLabel(view: TextView, channel: Channel, note: String): CharSequence {
        if (note.isEmpty()) return channel.name
        val width = dp(CHANNEL_WIDTH_DP) - channelList.paddingLeft - channelList.paddingRight - view.paddingLeft - view.paddingRight
        val name = android.text.TextUtils.ellipsize(channel.name, view.paint, width.toFloat(), android.text.TextUtils.TruncateAt.MIDDLE).toString()
        return android.text.SpannableString("$name\n$note").apply { setSpan(android.text.style.RelativeSizeSpan(.8f), name.length, length, 0) }
    }
    private fun channelDescription(channel: Channel, note: String) = "Channel · ${channel.name}" + if (note.isEmpty()) "" else ". $note"
    /** What is on now, for the channels on screen; rebinding their rows would take the cursor off them. */
    fun refreshChannelNotes() {
        for (at in 0 until channelList.childCount) {
            val view = channelList.getChildAt(at) as? TextView ?: continue
            val channel = channelRows.getOrNull(channelList.getChildAdapterPosition(view)) ?: continue
            val note = channelNote(channel); val text = channelLabel(view, channel, note)
            if (view.text.toString() != text.toString()) { view.text = text; view.contentDescription = channelDescription(channel, note) }
        }
    }
    /** The channel under the cursor, the others on screen, then the ones the cursor comes to next; and how many are on screen. */
    fun channelsAround(): Pair<List<Channel>, Int> {
        if (channelRows.isEmpty()) return emptyList<Channel>() to 0
        val cursor = channelList.selectedPosition.coerceIn(0, channelRows.lastIndex)
        val seen = (0 until channelList.childCount).map { channelList.getChildAdapterPosition(channelList.getChildAt(it)) }.filter { it in channelRows.indices }.sorted()
        val first = seen.firstOrNull() ?: cursor; val last = seen.lastOrNull() ?: cursor
        val visible = (listOf(cursor) + seen).distinct()
        val ahead = (1..24).flatMap { listOf(last + it, if (it <= 12) first - it else -1) }.filter { it in channelRows.indices }
        return (visible + ahead).distinct().map(channelRows::get) to visible.size
    }
    private fun settleChannel() { searchHandler.removeCallbacks(channelSettled); channelSettled.run() }
    private fun showChannel(channel: Channel) {
        if (channel.id == channelShown || !channelPane.isVisible) return
        val before = channelRows.indexOfFirst { it.id == channelShown }; channelShown = channel.id
        // Only the mark of the channel shown changes; rebinding a row would take the cursor off it.
        listOf(before, channelRows.indexOfFirst { it.id == channel.id }).forEach { position ->
            channelList.findViewHolderForAdapterPosition(position)?.itemView?.isSelected = channelRows.getOrNull(position)?.id == channelShown
        }
        channelSelected?.invoke(channel)
    }
    /** Scrolls the list to [key] without taking the cursor from where it is. */
    fun showRow(key: String) { val at = shownRows.indexOfFirst { it.key == key }; if (at >= 0) { rememberedKey = key; rows.setSelectedPosition(at) } }
    private fun focusBrowseRail() { if (channelPane.isVisible) focusAt(channelList, channelRows.indexOfFirst { it.id == channelShown }.coerceAtLeast(0)) else if (categories.isVisible) focusCategories() else navigation?.invoke() }
    private fun focusCategories() {
        hideKeyboard(); ++focusEpoch; pending = null; catalogFocusRequested = false
        focusAt(categories, if (group == null) 0 else categoryNames.indexOf(group).plus(1).coerceAtLeast(0))
    }
    /** Entering Library from the main menu lands on the first poster as soon as one is shown, not on a menu or filter. */
    fun requestContentFocus() { wantContent(); if (loadingView.showing) { catalogFocusRequested = true; loadingView.requestFocus(); return }; if (shelvesShown) { catalogFocusRequested = false; shelves.post { if (shelvesShown) shelves.focusCurrent() }; return }; catalogFocusRequested = true; if (contentsAvailable && shownRows.isNotEmpty()) { catalogFocusRequested = false; focusRows() } }
    fun focusRows() { wantContent(); if (loadingView.showing) { catalogFocusRequested = true; loadingView.requestFocus(); return }; if (shelvesShown) { shelves.focusCurrent(); return }; if (catalogQuery != null && (!contentsAvailable || shownRows.isEmpty())) { catalogFocusRequested = true; return }; if (shownRows.isEmpty()) (if (sourceRow.isVisible) focusSources() else if (channelPane.isVisible) focusBrowseRail() else search.requestFocus()) else focusAt(rows, shownRows.indexOfFirst { it.key == rememberedKey }.coerceAtLeast(0)) }
    /** Seven posters across (or one list row): each column gets an equal share of the grid's width. */
    private fun sizeColumns() {
        rows.setNumColumns(columns)
        val available = (if (rows.width > 0) rows.width else resources.displayMetrics.widthPixels - dp(LIBRARY_INSET_DP + (if (categories.isVisible) CATEGORY_WIDTH_DP + 8 else 0))) - rows.paddingLeft - rows.paddingRight
        rows.setColumnWidth((available / columns).coerceAtLeast(dp(72)))
    }
    /** Select a tile or category and give it the cursor as soon as the list has it on screen. */
    private fun focusAt(list: BaseGridView, position: Int) {
        if (position !in 0 until (list.adapter?.itemCount ?: 0)) return
        val epoch = ++focusEpoch; pending = list
        list.setSelectedPosition(position) { holder ->
            if (epoch == focusEpoch) { pending = null; if (isShown && list.isShown) holder.itemView.requestFocus() }
        }
    }
    fun hideKeyboard() { (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(search.windowToken, 0) }
    fun appearance(opacity: Int = -1, nostalgia: Boolean = false) {
        nostalgiaLoading = nostalgia
        if (!archive && !nostalgia) loading.isVisible = false
        loading.useNostalgia(nostalgia, GuideTheme.current.accent)
        // The playing channel behind Archive would compete with Library's own artwork.
        guideOpacity = opacity
        updateBackground(); AppFont.apply(this)
        search.background = GuideTheme.background(resources.displayMetrics.density, GuideTheme.current.background or 0x66000000); search.setPadding(dp(12), 0, dp(12), 0); search.setTextColor(GuideTheme.ink())
        heading.textSize = 15f * GuideTheme.textScale; message.textSize = 11f * GuideTheme.textScale; search.textSize = 13f * GuideTheme.textScale
        spotTitle.textSize = 31f * GuideTheme.textScale; spotMeta.textSize = 12.5f * GuideTheme.textScale; spotPlot.textSize = 13f * GuideTheme.textScale
        spotTitle.typeface = AppFont.face(true); heading.typeface = AppFont.face(true)
        val density = resources.displayMetrics.density
        sectionControls.forEach { LibraryStyle.control(it, tab = true) }
        listOf(calendarButton, sortButton, saveTitle, markWatched).forEach { LibraryStyle.control(it, overlay = true) }
        listOf(refreshButton, searchButton).forEach { it.background = GuideTheme.background(density, 0x88090D14.toInt()); it.imageTintList = GuideTheme.ink() }
        spotArt.appearance()
        loading.indeterminateTintList = android.content.res.ColorStateList.valueOf(GuideTheme.current.accent)
        styleSources()
        channelList.adapter?.notifyItemRangeChanged(0, channelRows.size)
        categories.adapter?.notifyItemRangeChanged(0, categoryNames.size + 1); rows.adapter?.notifyItemRangeChanged(0, shownRows.size); shelves.refreshTiles()
    }
    fun allowArtworkHttp(value: Boolean) { artworkHttp = value; shelves.http = value }
    fun browse() { versionsShown = null; ++detailGeneration; detailPane.visibility = GONE; body.visibility = VISIBLE; titleLine.visibility = VISIBLE; showSearchBox(); updateBrowseControls(); spotKey = null; spotMode() }
    /** Spotlight shows in poster grids and on a details page; plain lists (episodes, archive) keep the compact header. */
    private fun spotMode() {
        val on = !archive && (detailPane.isVisible || (body.isVisible && (grid || seriesSpot != null)))
        spotlight.isVisible = on
        spotArt.isVisible = on
        syncTitleLine()
        val height = dp(when {
            !on -> HERO_COMPACT_DP
            detailPane.isVisible -> 240
            seriesSpot != null -> HERO_SERIES_DP
            shelvesShown -> 246
            else -> HERO_SPOTLIGHT_DP
        })
        if (hero.layoutParams != null && hero.layoutParams.height != height) hero.layoutParams = hero.layoutParams.apply { this.height = height }
        if (!on) { clearSpot(); return }
        spotPlot.isVisible = !detailPane.isVisible && spotPlot.text.isNotBlank()
        if (!detailPane.isVisible && seriesSpot != null) { showSeriesSpot(); return }
        if (spotKey == null) {
            clearSpot()
            // Keep the spotlight in step with a poster that already holds the cursor.
            // On the home rows the poster keeps the cursor when Library reopens, so no new focus event arrives to fill the banner.
            if (shelvesShown && shelves.hasFocus()) (shelves.currentRow() ?: shelfFocus)?.let(::showSpot)
            else rows.focusedChild?.let(rows::getChildAdapterPosition)?.let { shownRows.getOrNull(it) }?.let(::showSpot)
        }
    }
    private fun clearSpot() {
        searchHandler.removeCallbacks(spotApply); spotKey = null
        spotTitle.text = ""; spotMeta.text = ""; spotPlot.text = ""; spotWaiting = null; spotArt.clear()
    }
    private var seriesSpot: Pair<OnDemand, Spotlight?>? = null
    /** An episode list keeps its series in the spotlight: backdrop, facts and plot. */
    private fun seriesSpotlight(series: OnDemand?, spot: Spotlight? = null) {
        seriesSpot = series?.let { it to (spot ?: seriesSpot?.takeIf { old -> old.first.id == it.id }?.second) }
        spotKey = null; spotMode()
    }
    private fun showSeriesSpot() {
        val (series, spot) = seriesSpot ?: return
        spotKey = series.id; searchHandler.removeCallbacks(spotApply)
        spotTitle.text = series.title
        spotMeta.text = spot?.meta?.takeIf { it.isNotBlank() } ?: listOf(series.year, series.category).filter { it.isNotBlank() }.joinToString("  ·  ")
        spotPlot.text = spot?.plot.orEmpty().ifBlank { series.description }
        spotPlot.isVisible = spotPlot.text.isNotBlank()
        spotArtwork(spot?.backdrop.orEmpty().ifBlank { series.backdrop.ifBlank { series.poster } })
    }
    /** Once the remote rests in a grid, the next two lines of posters below the screen load, as [CatalogShelves] does for rows. */
    private val gridReadAhead = Runnable { readGridAhead() }
    private fun scheduleGridReadAhead() { rows.removeCallbacks(gridReadAhead); if (rows.isShown) rows.postDelayed(gridReadAhead, CatalogShelves.READ_AHEAD_DELAY_MS) }
    private fun readGridAhead() {
        if (!rows.isShown || rows.isEmpty() || shownRows.isEmpty()) return
        if (images.backlog > 0 || images.quietFor() > 0) { scheduleGridReadAhead(); return }
        val last = (0 until rows.childCount).maxOf { rows.getChildAdapterPosition(rows.getChildAt(it)) }
        if (last < 0) return
        shownRows.subList(minOf(shownRows.size, last + 1), minOf(shownRows.size, last + 1 + columns * CatalogShelves.READ_AHEAD_ROWS))
            .map { it.poster }.filter { it.isNotBlank() }.forEach { images.prefetch(it, artworkHttp, tileDecode) }
    }
    private fun showSpot(row: BrowserRow) {
        if (!spotlight.isVisible || detailPane.isVisible || seriesSpot != null) return
        // While a key is held the cursor is only passing through: the banner and its text change once it stops.
        val held = images.quietFor()
        if (held > 0) { spotWaiting = row; searchHandler.removeCallbacks(spotApply); searchHandler.postDelayed(spotApply, held + 20); return }
        spotWaiting = null
        val identity = row.key + "\u0000" + row.detail + "\u0000" + row.backdrop
        if (spotKey == identity) return
        spotKey = identity
        val cached = cachedSpotlight?.invoke(row)
        spotTitle.text = row.title
        spotMeta.text = cached?.meta?.takeIf { it.isNotBlank() }?.let {
            if (row.personal && row.detail.isNotBlank()) "${row.detail}  ·  $it" else it
        } ?: row.detail
        spotPlot.text = cached?.plot.orEmpty().ifBlank { row.description }
        spotPlot.isVisible = spotPlot.text.isNotBlank()
        // Keep the text solid and immediately readable during repeated D-pad taps.
        val now = android.os.SystemClock.uptimeMillis()
        val quick = lastSpotAt > 0L && now - lastSpotAt < 500L
        lastSpotAt = now
        spotlight.animate().cancel()
        if (quick || Motion.enter == 0) spotlight.alpha = 1f else {
            spotlight.alpha = .8f
            spotlight.animate().alpha(1f).setDuration(Motion.enter.toLong()).start()
        }
        spotArtwork(cached?.backdrop.orEmpty().ifBlank { row.backdrop.ifBlank { row.poster } })
        searchHandler.removeCallbacks(spotApply)
    }
    private fun spotArtwork(url: String) = spotArt.show(url, artworkHttp, settle = !detailPane.isVisible)

    /**
     * [versions]: a movie the provider lists more than once (4K Dolby Vision, 4K, HD…) names each version under the
     * actions, best first; [playing] is the one Play starts.
     */
    /** The details page on screen, kept so the versions list can be opened over it and closed back to it. */
    private var shownDetail: (() -> Unit)? = null
    private var versionGroup: String? = null
    private var versionsShown: (() -> Unit)? = null
    /** [resume]: where Play continues; with it the page offers [startOver] beside Play. */
    fun detail(item: OnDemand, makeButton: (String, () -> Unit) -> Button, play: () -> Unit, busy: Boolean, versions: List<Pair<String, () -> Unit>> = emptyList(), playing: String = "",
        watchlist: Boolean = true, note: String = "", resume: Long = 0L, startOver: (() -> Unit)? = null, versionSources: List<Pair<String, String>> = emptyList()) {
        shownDetail = { detail(item, makeButton, play, busy, versions, playing, watchlist, note, resume, startOver, versionSources) }
        // New versions arriving while the list is open refresh the list rather than closing it.
        if (versionsShown != null && spotKey == item.id && detailPane.isVisible && versions.size > 1) { showVersions(makeButton, versions, playing, versionSources); return }
        versionsShown = null
        val restore = detailPane.visibility != VISIBLE || detailPane.hasFocus()
        if (detailPane.visibility != VISIBLE) spotKey = null
        val focusedAction = detailPane.findFocus()?.tag
        val generation = ++detailGeneration
        hideKeyboard(); body.visibility = GONE; if (search.hasFocus()) focusToolbar(); search.visibility = GONE; titleLine.visibility = GONE; detailPane.visibility = VISIBLE; updateBrowseControls(); spotMode()
        // Keep focus on the toolbar while replacing focused detail controls.
        if (detailPane.hasFocus()) focusToolbar()
        detailPane.removeAllViews(); detailPane.background = null
        page(tabTitle(), if (busy) "Loading details…" else note, busy)
        // The details page uses the spotlight for its backdrop, title and facts; the pane holds poster, plot and actions.
        spotKey = item.id; searchHandler.removeCallbacks(spotApply)
        spotTitle.text = item.title
        spotMeta.text = LibraryFacts.meta(item)
        spotArtwork(item.backdrop.ifBlank { item.poster })
        val hero = LinearLayout(context)
        val cover = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = LibraryStyle.surface(resources.displayMetrics.density, 0xFF202835.toInt()); clipToOutline = true }
        fun redraw() { images.get(item.poster, artworkHttp) {}?.let(cover::setImageBitmap) }
        // The tile's copy fills the cover at once; the sharper one replaces it a moment later.
        cover.setImageBitmap(images.get(item.poster, artworkHttp, redraw = ::redraw) ?: images.peek(item.poster, tileDecode)); hero.addView(cover, LayoutParams(dp(138), dp(207)).apply { marginEnd = dp(24) })
        val copy = LinearLayout(context).apply { orientation = VERTICAL }
        copy.addView(label(14f).apply { tag = "library-detail-plot"; text = item.description.ifBlank { "No description supplied by the provider." }; maxLines = 8; setLineSpacing(0f, 1.15f) }, LayoutParams(-1, -2))
        LibraryFacts.cast(item.cast).takeIf { it.isNotBlank() }?.let { starring ->
            copy.addView(label(12f).apply { tag = "library-cast"; text = starring; maxLines = 2; setTextColor(Color.LTGRAY); setPadding(0, dp(14), 0, 0) })
        }
        // Actions lead the column beside the poster, so they stay in view above a long plot.
        val actions = LinearLayout(context)
        // A title left part-way says where Play continues, with Start over beside it.
        val verb = if (resume > 0) "Resume ${LibraryController.duration(resume)}" else "Play"
        val start = makeButton("▶  $verb", play).apply {
            tag = "library-play"
            contentDescription = listOf(verb, playing).filter(String::isNotBlank).joinToString(", ")
        }
        actions.addView(start, LayoutParams(-2, dp(38)).apply { marginEnd = dp(10) })
        val picture = PICTURE.findAll(playing).map { it.value }.distinct().take(2).joinToString("  ·  ")
        if (picture.isNotEmpty()) copy.addView(label(12f).apply {
            tag = "library-detail-format"; text = picture; typeface = AppFont.face(true)
            setTextColor(0xFFD6E1ED.toInt())
        }, 0, LayoutParams(-2, -2).apply { bottomMargin = dp(8) })
        if (resume > 0 && startOver != null) actions.addView(makeButton("Start over", startOver).apply { tag = "library-start-over" }, LayoutParams(-2, dp(38)).apply { marginEnd = dp(10) })
        // The remote's Back button leaves this page, so the second action is the useful one: Watchlist.
        if (watchlist) {
            val watch = makeButton(watchLabel(savedNow)) { favoriteAction?.invoke() }.apply { tag = "library-detail-watchlist" }
            detailWatch = watch; actions.addView(watch, LayoutParams(-2, dp(38)))
        } else detailWatch = null
        saveTitle.isVisible = false
        copy.addView(actions, 0, LayoutParams(-1, dp(42)).apply { bottomMargin = dp(14) })
        if (versions.size > 1) {
            // Every version is one press away in its own list, so Dolby Vision (or a smaller copy for a slow connection) can be chosen by hand.
            val pick = makeButton("Versions · ${versions.size}") { versionGroup = null; showVersions(makeButton, versions, playing, versionSources) }.apply { tag = "library-versions" }
            actions.addView(pick, actions.indexOfChild(start) + if (resume > 0 && startOver != null) 2 else 1, LayoutParams(-2, dp(38)).apply { marginEnd = dp(10) })
        }
        for (i in 0 until actions.childCount) LibraryStyle.control(actions.getChildAt(i) as Button)
        hero.addView(copy, LayoutParams(0, -2, 1f)); detailPane.addView(hero, LayoutParams(-1, 0, 1f))
        if (restore) (detailPane.findViewWithTag<View>(focusedAction) ?: start).requestFocus()
    }
    /** Every version of the title, one full line each, in the order given; OK plays one, Back returns to the details. */
    private fun showVersions(makeButton: (String, () -> Unit) -> Button, versions: List<Pair<String, () -> Unit>>, playing: String,
        sources: List<Pair<String, String>>) {
        val focused = detailPane.findFocus()?.tag as? String
        val preferred = versions.indexOfFirst { it.first == playing }.coerceAtLeast(0)
        val groups = sources.distinctBy { it.first }.takeIf { sources.size == versions.size }.orEmpty()
        val selected = versionGroup?.takeIf { id -> groups.any { it.first == id } } ?: sources.getOrNull(preferred)?.first
        versionGroup = selected
        versionsShown = { showVersions(makeButton, versions, playing, sources) }
        if (detailPane.hasFocus()) focusToolbar()
        detailPane.removeAllViews()
        val list = LinearLayout(context).apply { orientation = VERTICAL; tag = "library-version-list" }
        val indices = versions.indices.filter { groups.size < 2 || sources[it].first == selected }
        val labels = MovieVersions.distinguish(indices.map { versions[it].first })
        var activeSource: Button? = null
        if (groups.size > 1) {
            val choices = LinearLayout(context)
            val scroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; isFocusable = false; addView(choices) }
            groups.forEachIndexed { index, (id, name) ->
                val count = sources.count { it.first == id }
                val chip = makeButton("$name ($count)") { versionGroup = id; showVersions(makeButton, versions, playing, sources) }.apply {
                    tag = "library-version-source:$index"; isSelected = id == selected; maxLines = 1; maxWidth = dp(270)
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setOnKeyListener { _, key, event -> if (key != KeyEvent.KEYCODE_DPAD_DOWN) false else {
                        if (event.action == KeyEvent.ACTION_DOWN) list.findViewWithTag<View>("library-version:${indices.firstOrNull()}")?.requestFocus()
                        true
                    } }
                }
                if (id == selected) activeSource = chip
                choices.addView(chip, LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) })
            }
            detailPane.addView(scroll, LayoutParams(-1, dp(42)))
        }
        list.addView(label(13f).apply { text = "${counted(indices.size, "version")} · OK plays one · Back returns"; setTextColor(Color.LTGRAY); setPadding(0, 0, 0, dp(10)) }, LayoutParams(-1, -2))
        indices.forEachIndexed { position, index ->
            val name = labels[position]
            list.addView(makeButton(if (index == preferred) "▶  $name" else name, versions[index].second).apply {
                tag = "library-version:$index"; gravity = Gravity.START or Gravity.CENTER_VERTICAL; isAllCaps = false; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(16), 0, dp(16), 0)
                if (position == 0 && activeSource != null) setOnKeyListener { _, key, event -> if (key != KeyEvent.KEYCODE_DPAD_UP) false else {
                    if (event.action == KeyEvent.ACTION_DOWN) activeSource?.requestFocus()
                    true
                } }
            }, LayoutParams(-1, dp(40)).apply { bottomMargin = dp(6) })
        }
        detailPane.addView(ScrollView(context).apply { addView(list, LayoutParams(-1, -2)) }, LayoutParams(-1, 0, 1f))
        val target = focused?.takeIf { it.startsWith("library-version:") }?.let { list.findViewWithTag<View>(it) }
        (target ?: list.findViewWithTag<View>("library-version:${if (preferred in indices) preferred else indices.firstOrNull()}"))?.requestFocus()
    }
    /** Back on the versions list returns to the details page with the cursor on Versions. */
    fun closeVersions(): Boolean {
        if (versionsShown == null || !detailPane.isVisible) { versionsShown = null; return false }
        versionsShown = null; shownDetail?.invoke(); detailPane.findViewWithTag<View>("library-versions")?.requestFocus(); return true
    }
    fun pauseImages() { if (shelvesShown) shelves.rememberFocus(); rememberAnchor(); searchHandler.removeCallbacks(searchLater); searchHandler.removeCallbacks(spotApply); ++focusEpoch; pending = null; spotKey = null; spotWaiting = null; spotArt.clear(); images.pause(); backdrops.pause() }
    /** Frame times are counted only while Library is actually on screen (see [LibraryFrames]). */
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        val window = (context as? android.app.Activity)?.window
        if (isVisible && window != null) LibraryFrames.start(window, display?.refreshRate ?: 0f) else LibraryFrames.stop()
    }
    fun resumeImages() { images.resume(); backdrops.resume() }
    fun trimImages() { images.trim(); backdrops.trim() }
    /** Closing also drops pending delayed work (search, spotlight), which must never run after its owner is gone. */
    fun closeImages() { searchHandler.removeCallbacksAndMessages(null); spotArt.clear(); images.close(); backdrops.close() }
    private class Holder(val text: TextView) : RecyclerView.ViewHolder(text)
    private companion object {
        const val MAX_SOURCES = 6
        private val PICTURE = Regex("""\b(?:4K|UHD|1080p|720p|HD|SD|Dolby Vision|DV|HDR(?:10)?\+?)(?!\w)""", RegexOption.IGNORE_CASE)
        const val HERO_COMPACT_DP = 62; const val HERO_SPOTLIGHT_DP = 212; const val HERO_SERIES_DP = 260; const val CATEGORY_WIDTH_DP = 200
        const val CHANNEL_WIDTH_DP = 230; const val DAY_WIDTH_DP = 130
        /** The panel's own left and right padding beside the main menu, plus the grid's padding. */
        const val LIBRARY_INSET_DP = 84 + 24 + 32
    }
}
