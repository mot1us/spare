package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.FocusFinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView

internal class PlaylistSearchPoster(
    val key: String, val kind: String, val content: LibraryPosterTile.Content, val http: Boolean,
    /** An episode whose series is also a result. */
    val inSeries: Boolean = false, val backdrop: String = "",
    /** A later result can group the playlist card the viewer already chose under a server copy. */
    val aliases: Set<String> = emptySet(), val select: () -> Unit,
) {
    val id = Channel.stableLongId(key)
    val tag = "search-result:$key"
    val description = listOf(content.title, kindName, content.subtitle).filter(String::isNotBlank).joinToString(". ")
    /** The line under the title above the grid: what it is, then its year, season or playlist. */
    val meta get() = listOf(kindName, content.subtitle).filter(String::isNotBlank).joinToString("  ·  ")
    private val kindName get() = when (kind) { "movie" -> "Movie"; "series" -> "Series"; "episode" -> "Episode"; else -> "" }
    fun matches(value: String?) = key == value || value != null && value in aliases
    fun same(other: PlaylistSearchPoster) = content == other.content && http == other.http && backdrop == other.backdrop
}

internal class PlaylistSearchChannel(
    val channel: Channel, val playlist: String, val programme: String, val status: String, val progress: Int,
    val http: Boolean, val select: () -> Unit,
) {
    val tag = "search-result:live:${channel.id}"
    val description = listOf(channel.name, playlist, programme, if (progress >= 0) "Live, $status" else status)
        .filter(String::isNotBlank).joinToString(". ")
    fun same(other: PlaylistSearchChannel) = channel == other.channel && playlist == other.playlist &&
        programme == other.programme && status == other.status && progress == other.progress && http == other.http
}

/** Search owns focus while open. Only the left edge hands it back to the app rail. */
@SuppressLint("ViewConstructor", "SetTextI18n")
internal class PlaylistSearchPanel(context: Context, private val field: GuideSearchBar, private val button: (String, () -> Unit) -> Button,
    private val leave: () -> Unit) : LinearLayout(context) {
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun label(size: Float, bold: Boolean = false) = TextView(context).apply {
        setTextColor(if (bold) Color.WHITE else Color.LTGRAY)
        textSize = size * GuideTheme.textScale
        typeface = AppFont.face(bold)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        includeFontPadding = false
    }
    private val artwork = GuideLogoFiles(context)
    // Same tile size and TMDB rendition as Library, so both read the same saved poster files.
    private val posters = LogoLoader(posterDecodeSize(context.resources.displayMetrics), 8 * 1024 * 1024, posterFiles(context), opaque = true, source = PosterUrls::sized, dropOldest = true)
    private val backdrops = LogoLoader(960, 5 * 1024 * 1024, posterFiles(context), opaque = true, threads = 1, dropOldest = true)
    private val art = LibraryBackdrop(context, backdrops).apply { tag = "search-art" }
    private val logos = LogoLoader(96, 2 * 1024 * 1024, artwork)
    private val filters = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val titleHeader = label(11.5f).apply { tag = "search-library-heading"; gravity = Gravity.END or Gravity.CENTER_VERTICAL }
    // Posters carry no text, as in Library: the title under the cursor and its details show here, above the grid.
    private val spotTitle = label(23f, true).apply { tag = "search-spot-title" }
    private val spotMeta = label(11.5f).apply { tag = "search-spot-meta" }
    private val spot = LinearLayout(context).apply {
        orientation = VERTICAL; tag = "search-spot"
        addView(spotTitle, LayoutParams(-1, -2)); addView(spotMeta, LayoutParams(-1, -2).apply { topMargin = dp(2) })
    }
    private var spotKey: String? = null
    private fun showSpot(item: PlaylistSearchPoster?) {
        spotKey = item?.key
        if (item == null) art.clear() else art.show(item.backdrop.ifBlank { item.content.poster }, item.http)
        val title = item?.content?.title.orEmpty()
        val meta = item?.meta.orEmpty()
        if (spotTitle.text != title) spotTitle.text = title
        if (spotMeta.text != meta) spotMeta.text = meta
    }
    private val liveHeader = label(13f, true).apply { tag = "search-live-heading"; text = "Live TV" }
    private val grid = list("search-poster-grid", PosterGridLayout(context)).apply {
        // The 1.07x focus ring extends beyond the grid at either edge without a gutter.
        setPadding(dp(8), dp(10), dp(8), dp(10)); clipToPadding = false
    }
    private val live = list("playlist-search-results", TvFocus.Layout(context))
    private val gridAdapter = PosterAdapter(grid)
    private val liveAdapter = LiveAdapter()
    private val skeleton = LinearLayout(context).apply {
        orientation = VERTICAL; tag = "search-skeleton"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(LinearLayout(context).apply {
            repeat(PosterGridLayout.COLUMNS) { addView(View(context).apply { background = LibraryStyle.surface(resources.displayMetrics.density, 0x19FFFFFF) },
                LayoutParams(0, dp(154), 1f).apply { setMargins(dp(7), dp(7), dp(7), dp(7)) }) }
        })
        repeat(3) { addView(View(context).apply { background = GuideTheme.glass(resources.displayMetrics.density) },
            LayoutParams(-1, dp(36)).apply { topMargin = dp(8) }) }
    }
    private val kinds = linkedMapOf<String, Button>()
    private var allPosters = emptyList<PlaylistSearchPoster>()
    /** What All shows: not the episodes of a series that is itself a result; the Episodes filter lists those. */
    private var listed = emptyList<PlaylistSearchPoster>()
    private var allLive = emptyList<PlaylistSearchChannel>()
    private var restoreLive = false
    private var kind = ""
    private var text = ""
    private var busy = false
    private var warning = ""
    private var serverFailed = false
    private var waitingForResults = false
    private var focusRequest = 0
    var backgroundContent: ViewGroup? = null
    /** Recent searches, shown as one-press chips while the field is empty. */
    var recent: List<String> = emptyList()
    var resultChosen: (String) -> Unit = {}
    private val recentRow = LinearLayout(context).apply { tag = "search-recent"; gravity = Gravity.CENTER_VERTICAL }
    private val recentScroll = android.widget.HorizontalScrollView(context).apply {
        isFocusable = false; isHorizontalScrollBarEnabled = false; visibility = GONE
        addView(recentRow, FrameLayout.LayoutParams(-2, -1))
    }

    init {
        orientation = VERTICAL; tag = "playlist-search"; visibility = GONE; setBackgroundColor(GuideTheme.current.background or Color.BLACK)
        setPadding(dp(104), 0, dp(24), dp(12))
        clipToPadding = false
        field.setPadding(0, 0, 0, 0)
        listOf("All" to "", "Live TV" to "live", "Movies" to "movie", "Series" to "series", "Episodes" to "episode").forEach { (title, key) ->
            val chip = button(title) {
                restoreKey = null; kind = key; display()
                if (firstResults() != null) focusResults()
            }.apply { tag = "search-kind:${key.ifEmpty { "all" }}"; LibraryStyle.control(this, tab = true) }
            kinds[key] = chip
            filters.addView(chip, LayoutParams(-2, dp(34)).apply { marginEnd = dp(5) })
        }
        filters.addView(View(context), LayoutParams(0, 1, 1f))
        titleHeader.setPadding(dp(10), 0, dp(10), 0)
        titleHeader.setTextColor(Color.WHITE)
        titleHeader.background = LibraryStyle.surface(resources.displayMetrics.density, 0xAD090D14.toInt())
        filters.addView(titleHeader, LayoutParams(-2, dp(26)))
        val row = kinds.values.toList()
        row.forEach { tab ->
            directions(tab) { key ->
                val index = row.indexOf(tab)
                when (key) {
                    KeyEvent.KEYCODE_DPAD_UP -> field.input.requestFocus()
                    KeyEvent.KEYCODE_DPAD_DOWN -> focusResults()
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (index <= 0) leave() else row[index - 1].requestFocus()
                    KeyEvent.KEYCODE_DPAD_RIGHT -> row.getOrNull(index + 1)?.requestFocus()
                }
            }
        }
        field.direction = { index, key ->
            ++focusRequest; waitingForResults = false; restoreKey = null
            when (key) {
                KeyEvent.KEYCODE_DPAD_DOWN -> { field.hideKeyboard(); kinds.getValue(kind).requestFocus() }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (index == 0) leave() else field.controls[index - 1].requestFocus()
                KeyEvent.KEYCODE_DPAD_RIGHT -> field.controls.getOrNull(index + 1)?.requestFocus()
            }
        }
        val controls = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(18), dp(24), dp(4))
            addView(field, LayoutParams(-1, -2))
            addView(filters, LayoutParams(-1, dp(38)))
            addView(spot, LayoutParams(dp(600), -2).apply { topMargin = dp(4); bottomMargin = dp(2); marginStart = dp(6) })
        }
        // Only the controls determine the header height. A MATCH_PARENT image measured against
        // the full page would leave no space for the results when an image arrives.
        val header = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                measureChild(controls, widthMeasureSpec, heightMeasureSpec)
                setMeasuredDimension(controls.measuredWidth, controls.measuredHeight)
                art.measure(MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY))
            }
        }
        header.addView(art, FrameLayout.LayoutParams(-1, -1))
        header.addView(controls, FrameLayout.LayoutParams(-1, -2))
        addView(header, LayoutParams(-1, -2).apply { leftMargin = -dp(20); rightMargin = -dp(24) })
        addView(recentScroll, LayoutParams(-1, dp(48)))
        addView(skeleton, LayoutParams(-1, 0, 1f))
        // Keep the first poster aligned with the header and loading tiles.
        addView(grid, LayoutParams(-1, 0, 1.55f).apply { leftMargin = -dp(8); rightMargin = -dp(8) })
        addView(liveHeader, LayoutParams(-1, dp(25)).apply { marginStart = dp(6) })
        addView(live, LayoutParams(-1, 0, 1f))
        grid.adapter = gridAdapter; live.adapter = liveAdapter
    }

    private fun list(name: String, layout: RecyclerView.LayoutManager) = RecyclerView(context).apply {
        tag = name; layoutManager = layout; itemAnimator = null; preserveFocusAfterLayout = true
        overScrollMode = OVER_SCROLL_NEVER
    }

    private fun directions(view: View, move: (Int) -> Unit) {
        view.setOnKeyListener { _, code, event ->
            if (code !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) false
            else {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    ++focusRequest; waitingForResults = false; restoreKey = null
                    if (event.repeatCount > 0) posters.quiet()
                    move(code)
                }
                true
            }
        }
    }

    private inner class PosterAdapter(private val list: RecyclerView) : RecyclerView.Adapter<PosterHolder>() {
        private var items = emptyList<PlaylistSearchPoster>()
        init { setHasStableIds(true) }
        override fun getItemCount() = items.size
        override fun getItemId(position: Int) = items[position].id
        override fun onCreateViewHolder(parent: ViewGroup, type: Int): PosterHolder {
            val tile = LibraryPosterTile(context).apply { configure(LibraryPosterTile.Layout.GRID, captioned = false); appearance() }
            val holder = PosterHolder(tile)
            tile.onFocusChangeListener = OnFocusChangeListener { _, focused -> if (focused) items.getOrNull(holder.bindingAdapterPosition)?.let(::showSpot) }
            tile.setOnClickListener { items.getOrNull(holder.bindingAdapterPosition)?.let { field.hideKeyboard(); resultChosen(text); it.select() } }
            directions(tile) { key ->
                val at = holder.bindingAdapterPosition
                if (at == RecyclerView.NO_POSITION) return@directions
                val columns = PosterGridLayout.COLUMNS
                when (key) {
                    KeyEvent.KEYCODE_DPAD_UP -> if (at < columns) kinds.getValue(kind).requestFocus() else focusAt(list, at - columns)
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (at / columns < items.lastIndex / columns) focusAt(list, minOf(at + columns, items.lastIndex))
                        else if (live.isVisible) focusAt(live, 0)
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (at % columns == 0) leave() else focusAt(list, at - 1)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (at % columns < columns - 1) focusAt(list, at + 1)
                }
            }
            return holder
        }
        override fun onBindViewHolder(holder: PosterHolder, position: Int) {
            val item = items[position]
            holder.box.tag = item.tag; holder.box.contentDescription = item.description
            holder.box.bind(item.key, item.content, posters, item.http)
        }
        fun indexOf(key: String?) = items.indexOfFirst { it.matches(key) }
        fun keyAt(position: Int) = items.getOrNull(position)?.key
        fun submit(next: List<PlaylistSearchPoster>) {
            val focused = list.hasFocus()
            val previous = spotKey
            val before = items; items = next
            diff(before, next, this, { it.key }, PlaylistSearchPoster::same)
            val at = if (focused || live.hasFocus()) indexOf(previous) else -1
            showSpot(next.getOrNull(at) ?: next.firstOrNull())
            if (focused && at >= 0 && (previous != next[at].key || before.getOrNull(at)?.key != previous)) focusAt(list, at)
        }
    }

    private inner class LiveAdapter : RecyclerView.Adapter<LiveHolder>() {
        private var items = emptyList<PlaylistSearchChannel>()
        init { setHasStableIds(true) }
        override fun getItemCount() = items.size
        override fun getItemId(position: Int) = items[position].channel.rowId
        override fun onCreateViewHolder(parent: ViewGroup, type: Int): LiveHolder {
            val holder = LiveHolder()
            holder.itemView.setOnClickListener { items.getOrNull(holder.bindingAdapterPosition)?.let { field.hideKeyboard(); resultChosen(text); it.select() } }
            directions(holder.itemView) { key ->
                val at = holder.bindingAdapterPosition
                if (at == RecyclerView.NO_POSITION) return@directions
                when (key) {
                    KeyEvent.KEYCODE_DPAD_UP -> when {
                        at > 0 -> focusAt(live, at - 1)
                        grid.isVisible -> focusAt(grid, gridAdapter.indexOf(spotKey).coerceAtLeast(0))
                        else -> kinds.getValue(kind).requestFocus()
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> focusAt(live, at + 1)
                    KeyEvent.KEYCODE_DPAD_LEFT -> leave()
                }
            }
            return holder
        }
        override fun onBindViewHolder(holder: LiveHolder, position: Int) = holder.bind(items[position])
        fun indexOf(key: String) = items.indexOfFirst { "live:${it.channel.id}" == key }
        fun submit(next: List<PlaylistSearchChannel>) {
            val before = items; items = next
            diff(before, next, this, { it.channel.id }, PlaylistSearchChannel::same)
        }
    }

    private inner class LiveHolder : RecyclerView.ViewHolder(LinearLayout(context)) {
        private val row = itemView as LinearLayout
        private val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        private val name = label(12f, true)
        private val playlist = label(9f)
        private val programme = label(12f)
        private val status = label(10f, true).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        private val liveBadge = label(8f, true).apply {
            text = "LIVE"; gravity = Gravity.CENTER; setTextColor(0xFFD2F6E4.toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(6).toFloat(); setColor(0xFF28513E.toInt())
            }
        }
        private val meter = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progressTintList = android.content.res.ColorStateList.valueOf(GuideTheme.current.accent)
        }
        private var previous: PlaylistSearchChannel? = null

        init {
            row.isFocusableInTouchMode = true; row.isClickable = true; row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(10), dp(2), dp(10), dp(2))
            row.background = GuideTheme.guideRow(resources.displayMetrics.density)
            row.minimumHeight = dp(maxOf(GuideTheme.rowHeightDp, 37))
            row.layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(GuideTheme.rowGapDp) }
            row.addView(image, LayoutParams(dp(30), dp(26)).apply { marginEnd = dp(9) })
            row.addView(LinearLayout(context).apply {
                orientation = VERTICAL; gravity = Gravity.CENTER_VERTICAL
                addView(name); addView(playlist)
            }, LayoutParams(dp(178), -2).apply { marginEnd = dp(12) })
            row.addView(programme, LayoutParams(0, -2, 1f))
            row.addView(LinearLayout(context).apply {
                orientation = VERTICAL; gravity = Gravity.CENTER_VERTICAL
                addView(LinearLayout(context).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    liveBadge.minimumHeight = dp(15)
                    addView(liveBadge, LayoutParams(dp(32), -2).apply { marginEnd = dp(5) })
                    addView(status, LayoutParams(-2, -2))
                }, LayoutParams(-1, -2))
                addView(meter, LayoutParams(-1, dp(3)).apply { topMargin = dp(2) })
            }, LayoutParams(dp(114), -2).apply { marginStart = dp(8) })
            row.setOnFocusChangeListener { _, active -> tint(active) }
            listOf(image, name, playlist, programme, status, liveBadge, meter).forEach { it.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        }
        fun bind(item: PlaylistSearchChannel) {
            row.tag = item.tag; row.contentDescription = item.description
            name.text = item.channel.name; playlist.text = item.playlist; playlist.isVisible = item.playlist.isNotBlank()
            programme.text = item.programme; status.text = item.status
            liveBadge.isVisible = item.progress >= 0
            meter.isVisible = item.progress >= 0; meter.progress = item.progress.coerceAtLeast(0)
            tint(row.hasFocus())
            if (previous?.channel?.logo != item.channel.logo || previous?.http != item.http) logos.bind(image, item.channel.logo, item.http)
            previous = item
        }
        private fun tint(active: Boolean) {
            val ink = if (active) GuideTheme.focusText else Color.WHITE
            name.setTextColor(ink); programme.setTextColor(ink)
            playlist.setTextColor(if (active) GuideTheme.focusText else Color.LTGRAY)
            status.setTextColor(if (active) GuideTheme.focusText else if (meter.isVisible) 0xFFA6E8C7.toInt() else Color.WHITE)
        }
    }

    private fun <T> diff(before: List<T>, next: List<T>, adapter: RecyclerView.Adapter<*>, key: (T) -> String, same: (T, T) -> Boolean) {
        if (before === next || before.isEmpty() && next.isEmpty()) return
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = before.size
            override fun getNewListSize() = next.size
            override fun areItemsTheSame(old: Int, new: Int) = key(before[old]) == key(next[new])
            override fun areContentsTheSame(old: Int, new: Int) = same(before[old], next[new])
        }).dispatchUpdatesTo(adapter)
    }

    override fun focusSearch(focused: View, direction: Int): View? =
        FocusFinder.getInstance().findNextFocus(this, focused, direction) ?: focused

    fun show(query: String) {
        ++focusRequest; text = query; kind = ""; waitingForResults = false; restoreKey = null
        allPosters = emptyList(); listed = emptyList(); allLive = emptyList(); warning = ""; serverFailed = false; busy = query.isNotBlank()
        backgroundContent?.descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        visibility = VISIBLE; field.visibility = VISIBLE
        display()
    }
    fun submit(query: String, channels: List<PlaylistSearchChannel>, titles: List<PlaylistSearchPoster>, loading: Boolean, notice: String = "", serverUnavailable: Boolean = false) {
        if (query != text) { ++focusRequest; restoreKey = null; waitingForResults = false }
        text = query; allLive = channels; allPosters = titles; listed = titles.filterNot { it.inSeries }
        busy = loading; warning = notice; serverFailed = serverUnavailable
        display()
        if (restoreKey != null) restoreResult()
        else if (waitingForResults && firstResults() != null && hasFocus()) focusResults()
    }
    val kindShown get() = kind
    private var restoreKey: String? = null
    fun restore(section: String, kind: String, result: String) {
        restoreLive = section == "live"; this.kind = kind; restoreKey = result
        display(); kinds.getValue(kind).requestFocus()
        // Cached results can be ready before Back asks to restore the card.
        restoreResult()
    }
    private fun restoreResult() {
        val key = restoreKey ?: return
        val at = if (restoreLive) liveAdapter.indexOf(key) else gridAdapter.indexOf(key)
        val list = if (restoreLive) live else grid
        if (at >= 0 && list.isVisible) {
            restoreKey = null; waitingForResults = false
            focusAt(list, at)
        } else if (!busy) {
            restoreKey = null
            focusResults()
        }
    }
    private fun display() {
        val titles = when {
            text.isBlank() || kind == "live" -> emptyList()
            kind.isEmpty() -> listed
            else -> allPosters.filter { it.kind == kind }
        }
        val channels = if (text.isNotBlank() && (kind.isEmpty() || kind == "live")) allLive else emptyList()
        gridAdapter.submit(titles)
        liveAdapter.submit(channels)
        grid.isVisible = titles.isNotEmpty()
        live.isVisible = channels.isNotEmpty()
        spot.isVisible = grid.isVisible
        liveHeader.isVisible = grid.isVisible && live.isVisible
        val count = titles.size + channels.size
        titleHeader.isVisible = text.isNotBlank()
        val heading = when {
            busy && count == 0 -> "Searching…"
            busy -> counted(count, "result") + "  ·  Searching…"
            else -> counted(count, "result")
        }
        if (titleHeader.text != heading) titleHeader.text = heading
        showRecent()
        skeleton.isVisible = text.isNotBlank() && busy && count == 0
        val guidance = when {
            text.isBlank() && recent.isEmpty() -> "Press OK to type, or choose Voice to speak."
            text.isBlank() -> ""
            serverFailed && warning.isNotBlank() -> "Some playlist titles and the media server are unavailable. Retry checks the server."
            serverFailed -> "Media server unavailable. Choose Retry to search it again."
            warning.isNotBlank() -> warning
            count == 0 && !busy -> if (kind.isEmpty()) "No matches. Try a shorter title or channel name." else "No matches here. Choose All to search every category."
            else -> ""
        }
        field.guidance(guidance, serverFailed && text.isNotBlank())
        kinds.forEach { (key, chip) -> chip.isSelected = key == kind }
    }
    private var shownRecent = emptyList<String>()
    private fun showRecent() {
        val wanted = if (text.isBlank()) recent else emptyList()
        recentScroll.isVisible = wanted.isNotEmpty()
        if (wanted == shownRecent) return
        shownRecent = wanted; recentRow.removeAllViews()
        if (wanted.isEmpty()) return
        recentRow.addView(label(11f).apply { text = "Recent"; setPadding(0, 0, dp(10), 0) })
        val chips = wanted.map { query ->
            button(query) { field.input.setText(query); field.input.setSelection(query.length) }.apply { tag = "search-recent:$query" }
        }
        chips.forEachIndexed { index, chip ->
            LibraryStyle.control(chip)
            chip.maxWidth = dp(250); chip.maxLines = 1; chip.ellipsize = TextUtils.TruncateAt.END
            recentRow.addView(chip, LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) })
            directions(chip) { key ->
                when (key) {
                    KeyEvent.KEYCODE_DPAD_UP -> kinds.getValue(kind).requestFocus()
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (index == 0) leave() else chips[index - 1].requestFocus()
                    KeyEvent.KEYCODE_DPAD_RIGHT -> chips.getOrNull(index + 1)?.requestFocus()
                }
            }
        }
    }
    private fun firstResults(): RecyclerView? = when {
        grid.isVisible -> grid
        live.isVisible -> live
        else -> null
    }
    fun focusResults() {
        val list = firstResults()
        if (list == null && recentScroll.isVisible && recentRow.childCount > 1) { recentRow.getChildAt(1).requestFocus(); return }
        waitingForResults = list == null
        if (list == null) field.input.requestFocus() else focusAt(list, 0)
    }
    private fun focusAt(list: RecyclerView, position: Int) {
        val adapter = list.adapter ?: return
        if (!list.isVisible || position !in 0 until adapter.itemCount) return
        val request = ++focusRequest
        val id = adapter.getItemId(position)
        val key = if (list === grid) gridAdapter.keyAt(position) else null
        fun attempt(remaining: Int) {
            if (request != focusRequest || !isShown || !list.isShown) return
            val target = when {
                position < adapter.itemCount && adapter.getItemId(position) == id -> position
                key != null -> gridAdapter.indexOf(key)
                else -> (0 until adapter.itemCount).firstOrNull { adapter.getItemId(it) == id } ?: -1
            }
            if (target < 0) return
            val row = list.findViewHolderForAdapterPosition(target)?.takeIf { it.itemId == adapter.getItemId(target) }?.itemView
            if (row != null && row.requestFocus()) TvFocus.center(list, row)
            else if (remaining > 0) { list.scrollToPosition(target); list.postOnAnimation { attempt(remaining - 1) } }
            // A freshly shown grid can need more than a few frames to lay out its first row.
            else waitingForResults = true
        }
        attempt(12)
    }
    fun dismiss() {
        ++focusRequest; waitingForResults = false; restoreKey = null; art.clear(); field.hideKeyboard(); field.visibility = GONE; visibility = GONE
        field.message("")
        backgroundContent?.descendantFocusability = FOCUS_AFTER_DESCENDANTS
    }
    fun appearance(opacity: Int = -1) {
        // Search is a full page: an opaque background keeps the guide underneath from ghosting through results.
        setBackgroundColor(GuideTheme.current.background or Color.BLACK)
        AppFont.apply(this); field.appearance(); art.appearance()
        kinds.values.forEach { LibraryStyle.control(it, tab = true) }
        for (list in listOf(grid)) for (i in 0 until list.childCount) (list.getChildAt(i) as? LibraryPosterTile)?.appearance()
    }
    fun trimImages() { posters.trim(); logos.trim(); backdrops.trim() }
    fun closeImages() { art.clear(); posters.close(); logos.close(); backdrops.close() }
}
