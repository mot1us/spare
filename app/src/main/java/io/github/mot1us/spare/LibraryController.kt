package io.github.mot1us.spare

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.core.view.isVisible
import java.util.concurrent.Executors

/** Provider I/O stays off the UI thread; share the restored/background title index with search. */
class LibraryController(private val activity: Activity, private val store: SecureStore, private val button: (String, () -> Unit) -> Button,
    private val source: () -> Source?, private val guide: () -> Guide, private val play: (OnDemand, Long) -> Unit,
    private val closed: () -> Unit, private val resolveSource: (String) -> Source? = { id -> source()?.takeIf { it.id == id } },
    private val sourceFor: (Channel) -> Source? = { channel -> if (channel.playlistId.isBlank()) source() else resolveSource(channel.playlistId) },
    /** Every enabled playlist: a movie's details page also lists its copies on the others. */
    private val playlists: () -> List<Source> = { listOfNotNull(source()) },
    /** The Jellyfin server added in Settings, if any: its own Library tab. */
    private val jellyfin: () -> Source? = { null }) {
    private var playlist: String? = null
    private fun selectedSource(): Source? = playlist?.let(resolveSource) ?: if (playlist == null) source() else null
    fun selectPlaylist(selected: Source?) { if (playlist != selected?.id) { task?.cancel(true); ++epoch; playlist = selected?.id; detailItem = null; parentSeries = null; favoriteSource = ""; shelfCategory = null } }
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(2, namedThreads("library"))
    private var task: java.util.concurrent.Future<*>? = null
    private var epoch = 0
    private var kind = "home"
    private var browseFilter: String? = null
    private var directory: LibraryDirectory? = null
    private var directoryShowing = false
    private var directoryOrigin: LibraryDirectory? = null
    private var directoryToken = 0
    private var directoryFocus = false
    private val directoryReaders = Executors.newFixedThreadPool(4, namedThreads("library-sources"))
    private var parentSeries: OnDemand? = null
        set(value) { field = value; if (value == null) panel.sources(emptyList()) }
    private var archive: Channel? = null
    private var directCatchup = false
    private var fromBeginning = false
    private var startTask: java.util.concurrent.Future<*>? = null
    private var startEpoch = 0
    private var startEpisode: Pair<Int, Int>? = null
    var catchupClosed: (() -> Unit)? = null
    var archiveLoaded: ((Source, Channel, List<Programme>) -> Unit)? = null
    private var episodeList = emptyList<OnDemand>()
    private var playingEpisodes = emptyList<OnDemand>()
    private var destroyed = false
    @Volatile private var favoriteState = LibraryFavorites()
    private var favoriteSource = ""
    private val favoriteWorker = Executors.newSingleThreadExecutor(namedThreads("library-watchlist"))
    private var favoriteTask: java.util.concurrent.Future<*>? = null
    private var favoriteEpoch = 0
    private var checkingFavorites = false
    private val disk = Executors.newSingleThreadExecutor()
    internal val versionMemory = VersionMemory()
    init { disk.execute { runCatching { versionMemory.restore(store.read(VersionMemory.FILE)) } } }
    internal fun recordPlayback(item: OnDemand, report: Jellyfin.Report?, good: Boolean) {
        if (item.kind !in setOf("movie", "episode") || item.playlistId.isBlank() || destroyed) return
        versionMemory.record(VersionMemory.key(item, report), good)
        disk.execute { runCatching { store.write(VersionMemory.FILE, versionMemory.bytes()) } }
    }
    private val positions = Executors.newSingleThreadExecutor()
    private val episodeCache = linkedMapOf<String, List<OnDemand>>()
    private val catalogs = linkedMapOf<String, LibraryCatalog.Snapshot>()
    val repository = LibraryCatalog(store)
    var catalogChanged: (() -> Unit)? = null
    private val indexChanged = Runnable {
        if (!destroyed) {
            catalogChanged?.invoke()
            val selected = selectedSource()
            if (selected != null && opened && kind in setOf("movie", "series") && activeCatalog == "${selected.id}:$kind" && detailItem == null && parentSeries == null &&
                // The rows home is a finished view of the catalog; a background refresh must not swap it for the grid.
                !homeActive() &&
                // While Library gets the catalog ready it shows calm steps; a partial copy that grows and redraws made the
                // count tick and the title under the cursor flicker.
                !panel.loadingShown &&
                // Nor replace a finished grid: a refresh that completes keeps the copy on screen until Library reopens.
                activeSnapshot?.let { it.complete && it.whole } != true) {
                repository.memory(selected, kind)?.let { activateCatalog(activeCatalog, it.copy(labels = categoryNames[activeCatalog] ?: it.labels), !it.complete) }
            }
        }
    }
    init { repository.changed = { handler.removeCallbacks(indexChanged); handler.postDelayed(indexChanged, 250) } }
    /** Old saved catalogs refresh here, one at a time, apart from [worker] so Library's own requests never cancel them. */
    private val refresher = Executors.newSingleThreadExecutor(namedThreads("library-refresh"))
    /** Keeps a whole list Library stopped waiting for at normal priority while Library stays open (see [keepWhole]). */
    private val wholeKeeper = Executors.newSingleThreadExecutor(namedThreads("library-whole"))
    private var keptWhole: java.util.concurrent.Future<*>? = null
    private val refreshing = mutableMapOf<String, java.util.concurrent.Future<*>>()
    private val refreshTried = mutableMapOf<String, Long>()
    /** Counts Library visits: copies held for rows on screen are released when the visit that held them ends. */
    @Volatile private var visit = 1
    private val catalogImports = mutableMapOf<String, java.util.concurrent.Future<*>>()
    private val catalogGenerations = mutableMapOf<String, Int>()
    private var catalogGeneration = 0
    private var catalogImporting = false
    private val catalogReader = Executors.newSingleThreadExecutor()
    private var pageTask: java.util.concurrent.Future<*>? = null
    private var pageEpoch = 0
    private var activeCatalog = ""
    private var activeSnapshot: LibraryCatalog.Snapshot? = null
    private var activeGroup: String? = null
    private var activeQuery = ""
    private var activeCatalogTitle = "Library"
    private data class BrowsePage(val version: String, val rows: List<BrowserRow>, val cursor: Int, val more: Boolean, val available: Int)
    private val browsePages = linkedMapOf<String, BrowsePage>()
    private val details = linkedMapOf<String, OnDemand>()
    private var detailItem: OnDemand? = null
    val panel = MediaBrowserPanel(activity, button, { open(it) }, { refresh() })
    /** The server's episodes by day (see [openCalendar]); it lies over Library while open. */
    val calendar = EpisodeCalendarPanel(activity, button, { calendarChosen(it) }, { closeCalendar() })
    private val calendarLister = Executors.newSingleThreadExecutor(namedThreads("library-calendar"))
    private val calendarReaders = Executors.newFixedThreadPool(3, namedThreads("library-calendar-shows"))
    /** The server's Home lists, read side by side. */
    private val serverReaders = Executors.newFixedThreadPool(5, namedThreads("library-server-home"))
    private val calendarSeries = mutableMapOf<String, OnDemand>()
    private val calendarLoaded = mutableSetOf<String>()
    private var calendarNeedsLists = true
    private var calendarFor = ""
    private var calendarRead = 0L
    private var calendarToken = 0
    /** A show opened from the calendar: Back returns to the calendar. */
    private var fromCalendar: EpisodeCalendarPanel.Entry? = null
    init {
        panel.cachedSpotlight = { row ->
            selectedSource()?.let { selected ->
                val key = "${selected.id}:${row.key}"
                details[key]?.let(::spotlight) ?: seriesSpots[key]
            }
        }
        panel.favoriteAction = { (detailItem ?: parentSeries)?.let(::toggleLibraryFavorite) }
        panel.calendarAction = { openCalendar() }
        calendar.retryAction = { jellyfin()?.takeIf { calendar.opened && it.id == calendarFor }?.let(::readCalendar) }
        panel.sortLabel(store.librarySort)
        panel.sortAction = {
            val sorts = LibraryCatalog.SORTS
            store.librarySort = sorts[(sorts.indexOf(store.librarySort) + 1) % sorts.size]
            if (kind in setOf("movie", "series") && activeSnapshot != null) loadCatalogPage(activeGroup, activeQuery, false)
            store.librarySort
        }
        panel.markWatchedAction = {
            val selected = selectedSource()
            if (selected != null && parentSeries != null) { val ids = episodeList.filter { it.seriesId == parentSeries?.id }.map { it.id }
                val allWatched = ids.isNotEmpty() && ids.all { it in favoriteState.watched }
                editFavorites(selected) { if (allWatched) it.unwatched(ids) else it.completed(ids) }
            }
        }
    }
    val opened get() = panel.isVisible
    val browsingCatchup get() = kind == "catchup"
    private fun presentFavorites() {
        panel.favorites(favoriteState.entries.map { it.item.id }.toSet(), favoriteState.entries.filter { it.item.kind == "series" }.associate { it.item.id to it.label(favoriteState.watched) })
        val shown = detailItem ?: parentSeries
        // A server's movie or series is saved to the server's Favorites; it has no episodes list of its own to mark watched here.
        if (shown != null && Jellyfin.native(shown.id) != null) { panel.favoriteTitle(shown.takeIf { it.kind in setOf("movie", "series") }, Jellyfin.isFavorite(shown.id)); return }
        val item = shown
        panel.favoriteTitle(item, item?.let { favoriteState.contains(it.id) } == true, episodeList.isNotEmpty(), episodeList.isNotEmpty() && episodeList.all { it.id in favoriteState.watched })
        if (opened && kind == "favorites" && item == null) displayFavorites()
    }
    private fun prepareFavorites(selected: Source) {
        if (favoriteSource != selected.id) { favoriteSource = selected.id; favoriteState = LibraryFavorites(); presentFavorites() }
        disk.execute {
            val saved = runCatching { store.libraryFavorites(selected) }.getOrDefault(LibraryFavorites())
            handler.post { if (!destroyed && selectedSource()?.let { it.id == selected.id && it.providerKey() == selected.providerKey() } == true && favoriteSource == selected.id) {
                favoriteState = saved; presentFavorites(); if (opened && kind == "favorites") checkFavoriteEpisodes(selected)
            } }
        }
    }
    private fun editFavorites(selected: Source, change: (LibraryFavorites) -> LibraryFavorites) {
        runCatching { change(favoriteState) }.onSuccess { favoriteState = it; presentFavorites() }.onFailure {
            android.widget.Toast.makeText(activity, it.message ?: "Could not change Watchlist", android.widget.Toast.LENGTH_SHORT).show(); return
        }
        disk.execute {
            val result = runCatching { store.editLibraryFavorites(selected, change) }
            handler.post { if (!destroyed && selectedSource()?.let { it.id == selected.id && it.providerKey() == selected.providerKey() } == true) {
                result.onSuccess { favoriteState = it; presentFavorites() }.onFailure { android.widget.Toast.makeText(activity, "Could not save Watchlist", android.widget.Toast.LENGTH_SHORT).show() }
            } }
        }
    }
    private fun toggleLibraryFavorite(item: OnDemand) {
        if (Jellyfin.native(item.id) != null) { toggleServerFavorite(item); return }
        val selected = selectedSource() ?: return
        val enabled = !favoriteState.contains(item.id)
        val episodes = episodeList.takeIf { parentSeries?.id == item.id }
        editFavorites(selected) { state -> state.save(item, enabled).let { if (enabled && episodes != null) it.update(item, episodes, System.currentTimeMillis()) else it } }
        panel.confirmation((if (enabled) "Added to Watchlist · " else "Removed from Watchlist · ") + item.title)
    }
    /** Movies and series saved to the Watchlist on this TV's playlists, each once. Reads small saved files. */
    fun tvWatchlist(): List<OnDemand> =
        WatchlistCopy.titles(playlists().filter { it.enabled }.map { runCatching { store.libraryFavorites(it) }.getOrDefault(LibraryFavorites()) })
    /**
     * Adds the TV's Watchlist to [server]'s Favorites (the TV keeps its own). [done] gets how many the server now lists
     * and the titles it does not have; it fails only when the server answered none of the searches.
     */
    fun copyWatchlist(server: Source, done: (Result<Pair<Int, List<OnDemand>>>) -> Unit) {
        favoriteWorker.submit {
            val result = runCatching {
                val titles = tvWatchlist().take(200); var added = 0; val missing = ArrayList<OnDemand>(); var failure: Throwable? = null; var answered = 0
                titles.forEach { saved ->
                    if (destroyed) return@submit
                    val found = runCatching { Jellyfin.search(server, WatchlistCopy.query(saved), 20) }.onFailure { failure = it }.getOrNull() ?: run { missing.add(saved); return@forEach }
                    answered++
                    val match = WatchlistCopy.match(saved, found)
                    if (match != null && (Jellyfin.isFavorite(match.id) || runCatching { Jellyfin.setFavorite(server, match.id, true) }.getOrDefault(false))) added++ else missing.add(saved)
                }
                if (answered == 0 && failure != null) throw failure!!
                added to missing.toList()
            }
            result.onSuccess { (added, missing) -> Diagnostics.library("Watchlist copied to ${server.name} · $added added, ${missing.size} not found") }
            handler.post { if (!destroyed) { jellyfinShelves.remove(JF_FAVORITES); presentFavorites(); done(result) } }
        }
    }
    /** Saves to the server's Favorites, so its Home row (and other apps signed in to it) show the change. */
    private fun toggleServerFavorite(item: OnDemand) {
        val server = jellyfin() ?: return
        if (item.kind !in setOf("movie", "series")) return
        val enabled = !Jellyfin.isFavorite(item.id)
        favoriteWorker.submit {
            val result = runCatching { Jellyfin.setFavorite(server, item.id, enabled) }
            handler.post {
                if (destroyed) return@post
                result.onSuccess { now ->
                    // The Favorites row is read again the next time Home opens.
                    jellyfinShelves.remove(JF_FAVORITES); presentFavorites()
                    panel.confirmation((if (now) "Added to Favorites on ${server.name} · " else "Removed from Favorites on ${server.name} · ") + item.title)
                }.onFailure { android.widget.Toast.makeText(activity, "Could not change Favorites · ${SourceErrors.message(it)}", android.widget.Toast.LENGTH_SHORT).show() }
            }
        }
    }
    private fun displayFavorites(reset: Boolean = false) {
        val entries = favoriteState.entries
        panel.page("Watchlist", if (checkingFavorites) "Checking saved series for new episodes…" else "${entries.size} saved movies and series · Hold OK on a title to add it", checkingFavorites)
        panel.submit(entries.map { entry -> browserRow(entry.item).copy(detail = entry.label(favoriteState.watched)) }, entries.associate { it.item.id to if (it.item.kind == "series") "Series" else "Movies" }, reset = reset)
    }
    private fun checkFavoriteEpisodes(selected: Source, force: Boolean = false) {
        if (checkingFavorites || selected.kind != "xtream") return
        val now = System.currentTimeMillis()
        val due = favoriteState.entries.filter { it.item.kind == "series" && (force || now - it.checked !in 0 until 15 * 60000L) }.sortedBy { it.checked }.take(24)
        if (due.isEmpty()) return
        checkingFavorites = true; if (kind == "favorites" && parentSeries == null && detailItem == null) displayFavorites()
        val token = ++favoriteEpoch
        favoriteTask = favoriteWorker.submit {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val deadline = System.nanoTime() + 20_000_000_000L
            for (entry in due) {
                if (Thread.currentThread().isInterrupted || System.nanoTime() >= deadline) break
                val result = runCatching {
                    val episodes = VodCatalog.episodes(selected, entry.item, 3000)
                    store.editLibraryFavorites(selected) { it.update(entry.item, episodes, System.currentTimeMillis()) }
                }
                handler.post { if (!destroyed && token == favoriteEpoch && selectedSource()?.let { it.id == selected.id && it.providerKey() == selected.providerKey() } == true) result.onSuccess { favoriteState = it; presentFavorites() } }
            }
            handler.post { if (!destroyed && token == favoriteEpoch) { checkingFavorites = false; presentFavorites() } }
        }
    }
    fun completed(item: OnDemand) {
        if (item.kind != "episode" || Jellyfin.native(item.id) != null) return
        val owner = if (item.playlistId.isBlank()) selectedSource() else resolveSource(item.playlistId)
        if (owner != null && owner.id != favoriteSource) { disk.execute { runCatching { store.editLibraryFavorites(owner) { it.completed(listOf(item.id)) } } }; return }
        if (item.kind == "episode" && item.id !in favoriteState.watched) { favoriteState = favoriteState.completed(listOf(item.id)); presentFavorites() } }
    fun knownEpisodes(selected: Source) = episodeCache.filterKeys { it.startsWith("${selected.id}:") }.values.flatten()
    fun knownTitles(selected: Source) = details.filterKeys { it.startsWith("${selected.id}:") }.values.toList() + knownEpisodes(selected)
    /** Resolve the exact broadcast episode without opening or focusing the Library. */
    fun resolveEpisode(series: OnDemand, season: Int?, episode: Int?, result: (Result<OnDemand>) -> Unit) {
        if (series.playlistId.isNotBlank()) selectPlaylist(resolveSource(series.playlistId))
        cancelStart()
        val selected = selectedSource() ?: return
        val key = "${selected.id}:${series.id}"; val cached = episodeCache[key]
        val token = startEpoch
        startTask = positions.submit {
            val loaded = runCatching {
                require(season != null && episode != null) { "Choose an episode in Library to start this series." }
                val entries = cached ?: VodCatalog.episodes(selected, series)
                val item = entries.singleOrNull { it.season == season && it.episode == episode }
                    ?: error("This episode is not available in your provider's Library.")
                entries to item
            }
            handler.post {
                if (destroyed || token != startEpoch || selectedSource()?.id != selected.id) return@post
                loaded.onSuccess { (entries, _) ->
                    if (entries.size <= 2000) { episodeCache[key] = entries; while (episodeCache.size > 5) episodeCache.remove(episodeCache.keys.first()) }
                    playingEpisodes = entries.filter { it.seriesId == series.id }.map { it.copy(playlistId = selected.id) }
                    parentSeries = series; episodeList = entries; detailItem = null; kind = "series"
                }
                result(loaded.map { it.second.copy(playlistId = selected.id) })
            }
        }
    }
    fun cancelStart() { ++startEpoch; startTask?.cancel(true); startTask = null }
    /** What Search opened here (a movie's details, a series' episodes or an episode); Back from that page returns to Search. */
    var searchEntry: OnDemand? = null
        private set
    val atSearchEntry: Boolean get() = searchEntry?.let { entry -> opened && (detailItem?.id == entry.id || detailItem == null && parentSeries?.id == entry.id) } == true
    /** Every copy of the series Search opened ([SeriesCopies]); its page offers them as sources. */
    private var searchCopies = emptyList<OnDemand>()
    fun leaveSearchEntry() { searchEntry = null; searchCopies = emptyList() }
    /** Back from a title started on the page Search opened returns to that page. */
    fun reopenSearchEntry() { searchEntry?.let { openSearchResult(it, fromSearch = true, copies = searchCopies) } }
    fun openSearchResult(item: OnDemand, restart: Boolean = false, season: Int? = null, episode: Int? = null, fromSearch: Boolean = false, copies: List<OnDemand> = emptyList()) {
        stopDirectory(); directoryOrigin = null
        searchEntry = if (fromSearch) item else null; searchCopies = copies
        if (Jellyfin.native(item.id) != null) {
            val server = jellyfin() ?: return
            rememberCopies(item, copies)
            dismiss(); kind = Jellyfin.KIND; fromBeginning = restart; startEpisode = null; directCatchup = false; archive = null; detailItem = null; parentSeries = null; jellyfinLibrary = null
            panel.archiveMode(false); panel.selectTab(Jellyfin.KIND); panel.allowArtworkHttp(server.allowHttp); panel.browse(); panel.resumeImages(); panel.visibility = View.VISIBLE
            jellyfinSelect(item); return
        }
        if (item.playlistId.isNotBlank()) selectPlaylist(resolveSource(item.playlistId))
        val selected = selectedSource() ?: return
        prepareFavorites(selected)
        dismiss(); kind = if (item.kind == "movie") "movie" else "series"
        fromBeginning = restart; startEpisode = if (restart && season != null && episode != null) season to episode else null
        directCatchup = false; archive = null; detailItem = null; parentSeries = null
        panel.archiveMode(false)
        panel.selectTab(kind); panel.allowArtworkHttp(selected.allowHttp); panel.browse(); panel.resumeImages(); panel.visibility = View.VISIBLE
        episodeList = knownEpisodes(selected).filter { it.seriesId == item.seriesId }
        select(item)
    }
    private fun startRequestedEpisode(entries: List<OnDemand>): Boolean {
        val target = startEpisode ?: return false
        startEpisode = null
        val item = entries.singleOrNull { it.season == target.first && it.episode == target.second } ?: return false
        episodeList = entries; playSelected(item); return true
    }
    fun open(mode: String = if (kind == "catchup") "movie" else kind, focusContent: Boolean = false, keepCategory: Boolean = false) {
        stopDirectory(); directoryOrigin = null; jellyfinLibrary = null
        leaveSearchEntry()
        if (!keepCategory || mode != kind) { shelfCategory = null; gridFromHome = false; homeSearch = false }
        // A hidden tab cannot keep a category download ahead of the selected tab.
        if (mode != kind) {
            catalogImports.values.forEach { it.cancel(true) }; catalogImports.clear(); catalogGenerations.clear()
        }
        panel.archiveMode(mode == "catchup")
        fromBeginning = false; startEpisode = null
        pageTask?.cancel(true); ++pageEpoch; activeCatalog = ""; panel.stopCatalog()
        panel.selectTab(mode); panel.seriesArtwork(null); panel.calendarShown(false)
        directCatchup = false; parentSeries = null; archive = null; detailItem = null; kind = mode; returnTo = null; panel.resumeImages(); panel.visibility = View.VISIBLE
        panel.sources(emptyList())
        val browseSources = if (mode in setOf("movie", "series")) listOfNotNull(jellyfin()) + playlists().filter { it.enabled && (mode == "movie" || it.kind == "xtream") } else emptyList()
        val filter = browseSources.firstOrNull { it.id == browseFilter }
        if (browseSources.isNotEmpty() && filter == null) browseFilter = null
        if (filter != null && filter.kind != Jellyfin.KIND) selectPlaylist(filter)
        val selected = selectedSource()
        panel.favoriteTitle(null, false)
        task?.cancel(true); ++epoch; panel.browse(); panel.allowArtworkHttp(selected?.allowHttp == true)
        if (mode == Jellyfin.KIND || mode == "home" && jellyfin() != null) { jellyfinHome(focusContent); return }
        if (browseSources.isNotEmpty()) {
            if (browseSources.size > 1) showFilters(browseSources, mode)
            if (filter?.kind == Jellyfin.KIND || filter == null && (browseSources.size > 1 || browseSources.first().kind == Jellyfin.KIND)) {
                showDirectory(mode, filter?.let(::listOf) ?: browseSources, focus = focusContent)
                return
            }
        }
        if (selected == null) { panel.submit(emptyList()); panel.page("Library", "Add a playlist in Settings first.", false); panel.focusRows(); return }
        prepareFavorites(selected)
        if (mode == "home") { tvHome(selected, focusContent); return }
        if (mode == "favorites") { displayFavorites(reset = true); checkFavoriteEpisodes(selected); panel.focusRows(); return }
        if (mode == "catchup") { catchupChannels(); return }
        if (mode == "continue") { continueWatching(selected); return }
        if (mode == "upnext") { upNext(selected); return }
        if (selected.kind != "xtream") {
            panel.submit(emptyList())
            val items = if (mode == "movie") guide().channels.filter { it.media && (it.playlistId == selected.id || it.playlistId.isBlank() && selected.id == source()?.id) }.map { OnDemand("m3u:${it.id}", it.name, it.group, it.url, playlistId = selected.id) } else emptyList()
            showItems(items, if (mode == "movie") "Movies" else "Series", "M3U movies require media=\"true\" entries. Series browsing requires an Xtream playlist.", false)
            if (focusContent) panel.focusRows()
            return
        }
        catalog(selected, mode, false, focusContent)
        if (focusContent) panel.requestContentFocus()
    }
    private fun showFilters(sources: List<Source>, mode: String) {
        val choices = listOf<Pair<String?, String>>(null to "All sources") + sources.map { it.id to it.name }
        panel.sources(choices.map { (id, label) -> label to {
            browseFilter = id
            open(mode)
            panel.focusSources()
        } }, choices.indexOfFirst { it.first == browseFilter }, choices.size)
    }

    private fun stopDirectory() {
        directoryShowing = false
        ++directoryToken
        directory?.pause()
    }

    private fun showDirectory(mode: String, sources: List<Source>, library: Jellyfin.Library? = null, focus: Boolean = true,
        force: Boolean = false, listing: Jellyfin.Listing? = null) {
        val dir = directory?.takeIf { !force && it.mode == mode && it.sources == sources && it.library == library && it.listing == listing }
            ?: LibraryDirectory(mode, sources, library, listing)
        directory = dir; directoryShowing = true; directoryOrigin = null; directoryFocus = focus
        activeCatalog = ""; activeSnapshot = null
        panel.seriesArtwork(null); panel.allowArtworkHttp(sources.any { it.allowHttp })
        val key = "sources:$mode:${library?.id.orEmpty()}:${sources.joinToString(",") { it.id }}"
        panel.bindCatalog(key, emptyMap(), { _, _ -> }, { loadDirectory(dir) }, sortable = false)
        drawDirectory(dir)
        if (dir.cards.isEmpty() || dir.feeds.any { it.next != null && it.lastPage == null && !it.failed }) loadDirectory(dir, force)
    }

    private fun loadDirectory(dir: LibraryDirectory, force: Boolean = false) {
        if (!directoryShowing || directory !== dir) return
        val generation = directoryToken
        val legacy = source()?.id
        for (feed in dir.feeds) {
            val at = feed.next ?: continue
            if (feed.task != null || feed.failed) continue
            feed.task = directoryReaders.submit {
                val result = runCatching { dir.read(feed.source, at, repository, {
                    guide().channels.filter { it.media && (it.playlistId == feed.source.id || it.playlistId.isBlank() && legacy == feed.source.id) }
                        .map { OnDemand("m3u:${it.id}", it.name, it.group, it.url, playlistId = feed.source.id) }
                }, force) }
                handler.post {
                    if (destroyed || generation != directoryToken || directory !== dir || !directoryShowing || !opened) return@post
                    feed.task = null
                    result.onSuccess { dir.accept(feed, it) }.onFailure { feed.failed = true; dir.revision++ }
                    val revision = dir.revision
                    val items = dir.snapshot()
                    val completeServer = dir.feeds.filter { it.source.kind == Jellyfin.KIND }.all { it.next == null && !it.failed }
                    directoryReaders.submit {
                        val cards = LibraryDirectory.group(items, completeServer)
                        handler.post ready@{
                            if (destroyed || generation != directoryToken || dir.revision != revision || !directoryShowing || directory !== dir || !opened) return@ready
                            dir.cards = cards
                            drawDirectory(dir)
                            if (cards.isEmpty() && !dir.busy && dir.more) loadDirectory(dir)
                        }
                    }
                }
            }
        }
        if (dir.cards.isEmpty()) directoryHeading(dir)
    }

    private fun directoryHeading(dir: LibraryDirectory) {
        val title = dir.library?.name ?: if (dir.mode == "movie") "Movies" else "Series"
        val scope = dir.sources.singleOrNull()?.name ?: "All sources"
        val loaded = dir.cards.size
        val total = dir.feeds.singleOrNull()?.total
        val count = if (total != null && total > loaded && dir.more) "$loaded of $total titles" else counted(loaded, "title")
        val failed = dir.feeds.filter { it.failed }.joinToString(", ") { it.source.name }
        val note = listOfNotNull(scope, when {
            dir.busy && dir.cards.isEmpty() -> "Loading titles…"
            dir.busy -> "$count · Loading…"
            else -> count
        }, failed.takeIf { it.isNotEmpty() }?.let { "$it unavailable · Refresh to retry" }).joinToString(" · ")
        panel.page(title, note, dir.busy && dir.cards.isEmpty())
    }

    private fun drawDirectory(dir: LibraryDirectory) {
        val owners = dir.sources.associateBy { it.id }
        val rows = dir.cards.mapNotNull { card ->
            val item = card.item
            val owner = owners[item.playlistId] ?: return@mapNotNull null
            val row = if (owner.kind == Jellyfin.KIND) jellyfinRow(item) else browserRow(item)
            val names = (listOf(item) + card.copies).mapNotNull { owners[it.playlistId]?.name }
            row.copy(key = "${owner.id}:${item.id}", detail = (row.detail.split(" · ") + names).filter(String::isNotBlank).distinct().joinToString(" · "),
                poster = row.poster.takeIf { Network.allowed(it, owner.allowHttp) }.orEmpty(),
                backdrop = row.backdrop.takeIf { Network.allowed(it, owner.allowHttp) }.orEmpty(),
                longPress = if (owner.kind == Jellyfin.KIND) row.longPress else null,
                select = { openDirectoryCard(dir, card, owner) })
        }
        panel.catalogPage(rows, true, dir.more)
        directoryHeading(dir)
        if (directoryFocus && rows.isNotEmpty()) {
            directoryFocus = false
            dir.anchor?.let(panel::restoreGridFocus) ?: panel.focusRows()
        }
    }

    private fun openDirectoryCard(dir: LibraryDirectory, card: LibraryDirectory.Card, owner: Source) {
        val item = card.item
        dir.anchor = "${owner.id}:${item.id}"
        stopDirectory(); directoryOrigin = dir
        panel.stopCatalog(); panel.sources(emptyList()); panel.allowArtworkHttp(owner.allowHttp)
        searchCopies = card.copies
        if (owner.kind == Jellyfin.KIND) {
            kind = Jellyfin.KIND; rememberCopies(item, card.copies); jellyfinSelect(item)
        } else {
            selectPlaylist(owner); prepareFavorites(owner); kind = dir.mode; select(item)
        }
    }

    private fun restoreDirectory(dir: LibraryDirectory) {
        detailItem = null; parentSeries = null; episodeList = emptyList()
        if (dir.library != null) jellyfinGrid(dir.sources.first(), dir.library)
        else open(dir.mode, focusContent = true)
    }

    private fun request(job: (Int) -> Unit) { task?.cancel(true); val token = ++epoch; task = worker.submit { if (!destroyed) job(token) } }
    private fun ui(token: Int, work: () -> Unit) { handler.post { if (!destroyed && token == epoch && opened) work() } }
    private val categoryNames = mutableMapOf<String, Map<String, String>>()
    @Volatile private var openBegan = 0L
    private var lastProgressDisplay = 0L
    @Volatile private var firstTitlesRecorded = false
    private fun catalog(selected: Source, mode: String, force: Boolean, focus: Boolean = false) {
        val root = "${selected.id}:$mode"; activeCatalog = root
        openBegan = Timings.now(); firstTitlesRecorded = false
        Diagnostics.libraryOpened("Library chosen · $mode${if (wholeCatalog(selected, mode) != null) " · catalog already in memory" else ""}")
        val title = if (mode == "movie") "Movies" else "Series"
        fun proceed(names: Map<String, String>) {
            categoryNames[root] = names
            val full = wholeCatalog(selected, mode)
            when {
                names.isEmpty() -> bulkCatalog(selected, mode, force)
                // Returning from a title or its episodes: back to the grid it was opened from.
                full != null && homeSearch -> activateCatalog(root, full, false)
                full != null && shelfCategory?.let { it in names } == true -> openCategory(selected, mode, root, names, shelfCategory!!, force, focus)
                full != null -> home(selected, mode, root, names, full, focus)
                // The whole catalog could not be imported: browse one category at a time, as before.
                else -> openCategory(selected, mode, root, names, shelfCategory?.takeIf { it in names } ?: selectedCategories[root]?.takeIf { it in names } ?: names.keys.first(), force, focus)
            }
        }
        val memory = categoryNames[root]
        if (!force && !memory.isNullOrEmpty() && wholeCatalog(selected, mode) != null) { proceed(memory); return }
        panel.page(title, "Getting your library ready…", true)
        // No finished catalog in memory: the loading steps show, after a moment so a quick open from this TV never flashes them.
        val calm = wholeCatalog(selected, mode) == null
        val loading = Runnable { if (!destroyed && opened && activeCatalog == root) panel.showLoading(mode, downloading = false) }
        if (calm) handler.postDelayed(loading, LOADING_DELAY_MS)
        request { token ->
            val names = categoriesFor(selected, mode, force)
            Timings.since("Category list", openBegan); Diagnostics.library("Category list read · ${names.size} categories")
            if (calm) ui(token) { panel.loadingStep(LibraryLoading.Step.TITLES) }
            // Restore the selected tab before deciding whether it needs a download.
            // Even an older complete catalog is usable until the viewer asks to refresh it.
            if (!force && wholeCatalog(selected, mode) == null) runCatching { repository.cached(selected, mode) }
            if (names.isNotEmpty() && (force || wholeCatalog(selected, mode) == null)) {
                if (calm) ui(token) { handler.removeCallbacks(loading); panel.showLoading(mode, downloading = true); panel.loadingStep(LibraryLoading.Step.TITLES) }
                // A list that takes longer keeps downloading in the background; meanwhile Library opens a category at a time.
                runCatching { repository.loadWithin(selected, mode, force, names, wholeWaitMs) }
                    .onSuccess { if (it == null) { Diagnostics.library("Whole list still downloading after ${wholeWaitMs / 1000} s · showing one category at a time meanwhile"); ui(token) { keepWhole(selected, mode, names) } } }
                    .onFailure { if (it !is InterruptedException && it !is java.io.InterruptedIOException) Diagnostics.library("Catalog download failed · ${SourceErrors.message(it)}") }
            }
            Diagnostics.library("Saved catalog ready")
            ui(token) { handler.removeCallbacks(loading); panel.loadingStep(LibraryLoading.Step.ROWS); proceed(names) }
        }
    }
    /**
     * The whole list Library stopped waiting for keeps normal priority while Library is open, so a 4K channel playing behind
     * it cannot starve the download again; closing Library returns it to the background, where it still finishes.
     */
    private fun keepWhole(selected: Source, mode: String, names: Map<String, String>) {
        keptWhole?.cancel(true)
        keptWhole = wholeKeeper.submit {
            runCatching { repository.loadWithin(selected, mode, false, names, 0L) }
                .onSuccess { saved -> if (saved != null) Diagnostics.library("Whole list saved while browsing · ${saved.count} titles") }
        }
    }
    private fun wholeCatalog(selected: Source, mode: String) = repository.memory(selected, mode)?.takeIf { it.complete && it.whole && it.count > 0 }
    /** Set while the rows are being prepared off the UI thread: any other request (a new epoch) supersedes it. */
    private var homeToken = -1
    /** The rows are on screen or about to be: catalog updates and late grid pages must not replace them. */
    private fun homeActive() = panel.shelfCatalog != null || homeToken == epoch
    /** [data] fills in as category rows scroll into view and read their titles (see [loadShelf]). */
    /** [titles]: the catalog's title count when these rows were made; it changes when an older index is grouped into movie versions. */
    private class Home(val stamp: Long, val shelves: Map<String, String>, val data: MutableMap<String, CatalogShelves.Data>, val counts: Map<String, Int>, val titles: Int = 0)
    private val shelfLoads = HashSet<String>()
    /** One category row's titles, read from the database when the row comes into view. Main thread. */
    private fun loadShelf(root: String, names: Map<String, String>, full: LibraryCatalog.Snapshot, id: String) {
        val home = homes[root] ?: return
        if (id !in names || home.data[id] != null || !shelfLoads.add("$root:$id")) return
        catalogReader.submit {
            val items = runCatching { repository.row(full, id, names) }.getOrDefault(emptyList())
            handler.post {
                shelfLoads.remove("$root:$id")
                if (destroyed) return@post
                val value = CatalogShelves.Data(items.map(::browserRow), home.counts[id] ?: items.size, busy = false, failed = items.isEmpty())
                home.data[id] = value
                if (panel.shelfCatalog == root) panel.shelf(id, value)
            }
        }
    }
    private val homes = mutableMapOf<String, Home>()
    /** A category or search grid was opened from the rows home: Back returns to the rows. */
    private var gridFromHome = false
    private var homeSearch = false
    /** Movies or Series as rows — Recently added, Top rated, then every provider category — read from the catalog in memory. */
    private fun home(selected: Source, mode: String, root: String, names: Map<String, String>, full: LibraryCatalog.Snapshot, focus: Boolean) {
        activeCatalog = root; gridFromHome = false; homeSearch = false; shelfCategory = null
        pageTask?.cancel(true); ++pageEpoch; activeSnapshot = null
        val title = if (mode == "movie") "Movies" else "Series"
        fun show(home: Home, personal: Map<String, Pair<String, CatalogShelves.Data>>) {
            homeToken = -1; pageTask?.cancel(true); ++pageEpoch
            if (!firstTitlesRecorded) { firstTitlesRecorded = true; Timings.since("First titles", openBegan); Diagnostics.library("Rows shown") }
            panel.page(title, homeNote(root, full), false)
            panel.showShelves(root, personal.mapValues { it.value.first } + home.shelves, { id -> loadShelf(root, names, full, id) }, {}, { id -> when {
                    id == HOME_CONTINUE -> open("continue"); id == HOME_WATCHLIST -> open("favorites")
                    id in names -> { gridFromHome = true; openCategory(selected, mode, root, names, id, focus = true) }
                } },
                { next -> if (next != null && next in names) { gridFromHome = true; openCategory(selected, mode, root, names, next, focus = true) } }, focus,
                initial = personal.mapValues { it.value.second } + home.data, rail = emptyMap(), search = { gridFromHome = true; homeSearch = true; activateCatalog(root, full, false) })
        }
        val ready = homes[root]?.takeIf { it.stamp == full.updated && it.titles == repository.titleCount(full) }
        if (ready == null) panel.page(title, "Getting your library ready…", true)
        refreshIfDue(selected, mode, root, names, full)
        val visit = visit
        request { token ->
            // Keep this copy's titles while its rows are on screen, even if a refresh replaces it. If one already has,
            // show the new copy instead.
            if (!repository.hold(full, visit)) {
                val current = wholeCatalog(selected, mode)
                if (current != null && current !== full) { ui(token) { home(selected, mode, root, names, current, focus) }; return@request }
            }
            // Continue watching and Watchlist change with every visit: two small saved files, read each time the rows are shown.
            val personal = personalShelves(selected, mode)
            Diagnostics.library("Continue watching and Watchlist read")
            if (ready != null) { ui(token) { show(ready, personal) }; return@request }
            val rows = repository.home(full, names)
            val shelves = linkedMapOf<String, String>(); val data = HashMap<String, CatalogShelves.Data>()
            if (rows.recent.isNotEmpty()) { shelves[HOME_RECENT] = "Recently added"; data[HOME_RECENT] = CatalogShelves.Data(rows.recent.map(::browserRow), 0, busy = false, more = false) }
            if (rows.top.isNotEmpty()) { shelves[HOME_TOP] = "Top rated"; data[HOME_TOP] = CatalogShelves.Data(rows.top.map(::browserRow), 0, busy = false, more = false) }
            // Every category with titles gets a row; only the first few read their titles now, the rest as they scroll into view.
            names.keys.filter { (rows.counts[it] ?: 0) > 0 }.forEach { id -> shelves[id] = names[id].orEmpty() }
            rows.categories.forEach { (id, items) -> data[id] = CatalogShelves.Data(items.map(::browserRow), rows.counts[id] ?: items.size, busy = false) }
            val built = Home(full.updated, shelves, data, rows.counts, repository.titleCount(full))
            ui(token) { homes[root] = built; while (homes.size > 4) homes.remove(homes.keys.first()); show(built, personal) }
        }
        homeToken = epoch
    }
    private fun homeNote(root: String, full: LibraryCatalog.Snapshot): String {
        val checking = refreshing[root]?.isDone == false
        val titles = counted(repository.titleCount(full), "title")
        if (checking && LibraryCatalog.outgrown(full)) return "$titles · Getting the rest of your titles…"
        return "$titles · ${savedAge(full.updated, System.currentTimeMillis(), checking = checking)}"
    }
    /**
     * A saved catalog older than [LibraryCatalog.REFRESH_AFTER], or cut short by an older title limit, downloads again quietly once its rows are open. The rows and
     * grids on screen keep reading the copy they show; the new one appears the next time the rows are opened. Main thread.
     */
    private fun refreshIfDue(selected: Source, mode: String, root: String, names: Map<String, String>, full: LibraryCatalog.Snapshot) {
        val now = System.currentTimeMillis()
        if (!LibraryCatalog.due(full, now) || refreshing[root]?.isDone == false || now - (refreshTried[root] ?: 0L) in 0 until REFRESH_RETRY) return
        refreshTried[root] = now
        val began = Timings.now(); val title = if (mode == "movie") "Movies" else "Series"
        Diagnostics.library(if (LibraryCatalog.outgrown(full)) "Saved catalog stopped at the old limit of ${full.capped} titles · getting the rest in the background"
            else "Saved catalog is ${(now - full.updated) / 3600000L} h old · refreshing in the background")
        var job: java.util.concurrent.Future<*>? = null
        job = refresher.submit {
            val result = runCatching { repository.load(selected, mode, "", false, names) }
            handler.post {
                if (refreshing[root] === job) refreshing.remove(root)
                if (destroyed) return@post
                val replaced = result.getOrNull()?.takeIf { it.dbGen != full.dbGen }
                if (replaced != null) { Timings.since("Catalog refresh", began); Diagnostics.library("Catalog refreshed in ${(Timings.now() - began) / 1000} s · ${replaced.count} titles") }
                else Diagnostics.library("Catalog refresh ${result.exceptionOrNull()?.let { "failed · ${SourceErrors.message(it)}" } ?: "found nothing newer"}")
                if (opened && panel.shelfCatalog == root && homes[root]?.stamp == full.updated)
                    panel.page(title, if (replaced != null) "${counted(repository.titleCount(replaced), "title")} · ${savedAge(replaced.updated, System.currentTimeMillis())}" else homeNote(root, full), false)
            }
        }
        refreshing[root] = job
    }
    /** Rows that lead a home: titles of this kind ([mode] null: every kind) with a saved position, then the Watchlist. Off the UI thread. */
    private fun personalShelves(selected: Source, mode: String?, suffix: String = "", seeAll: Boolean = false): Map<String, Pair<String, CatalogShelves.Data>> {
        val result = linkedMapOf<String, Pair<String, CatalogShelves.Data>>()
        val favorites = runCatching { store.libraryFavorites(selected) }.getOrDefault(LibraryFavorites())
        val progress = runCatching { store.watchProgress(selected).sortedByDescending { it.updated } }.getOrDefault(emptyList())
        // One tile per series: its most recently watched episode.
        val series by lazy { runCatching { (store.followedSeries(selected).entries + favorites.entries).map { it.item }.filter { it.kind == "series" }.associateBy { it.id } }.getOrDefault(emptyMap()) }
        val resumed = progress.filter { mode == null || it.item.kind == if (mode == "movie") "movie" else "episode" }.distinctBy { it.item.seriesId.ifBlank { it.item.id } }.map { entry ->
            val row = if (entry.item.kind == "movie") browserRow(entry.item).copy(detail = "Resume at ${duration(entry.position)}", personal = true)
                else continueRow(selected, entry, series)
            row.copy(watchCard = resumeCard(entry.item, entry.position, entry.duration))
        }
        fun shelf(id: String, title: String, rows: List<BrowserRow>) {
            // See all (only when the row is cut short) opens the full list in its own Library section.
            // On Home every list leads to its own page (Up next's checks, the Watchlist's episode counts), so See all is always there.
            if (rows.isNotEmpty()) result[id] = title to CatalogShelves.Data(rows.take(HOME_PERSONAL), if (rows.size > HOME_PERSONAL || seeAll) rows.size else 0, busy = false, more = rows.size > HOME_PERSONAL || seeAll)
        }
        shelf(HOME_CONTINUE, "Continue watching$suffix", resumed)
        shelf(HOME_WATCHLIST, "Watchlist$suffix", favorites.entries.filter { mode == null || it.item.kind == mode }.map { entry -> browserRow(entry.item).copy(detail = entry.label(favorites.watched), personal = entry.item.kind == "series") })
        return result
    }
    private fun resumeCard(item: OnDemand, position: Long, length: Long): WatchCard {
        val episode = if (item.episode > 0) "S${item.season} E${item.episode}" else ""
        val minutes = ((length - position).coerceAtLeast(0L) + 59_999) / 60_000
        val time = when {
            minutes >= 60 -> "${minutes / 60}h ${minutes % 60}m left"
            minutes > 0 -> "$minutes min left"
            position > 0 -> "Resume ${duration(position)}"
            else -> item.runtime
        }
        val fraction = if (length > 0 && position > 0) (position.toFloat() / length).coerceIn(0f, 1f) else null
        return WatchCard(listOf(episode, time).filter(String::isNotBlank).joinToString("  ·  "), fraction, item.episodeStill)
    }
    /** Episodes are shown as their series: its poster and name, with the episode code and resume point. */
    private fun continueRow(selected: Source, entry: WatchProgress, series: Map<String, OnDemand>): BrowserRow {
        val item = entry.item; val show = series[item.seriesId].takeIf { item.kind == "episode" }
        val resume = "Resume at ${duration(entry.position)}"
        return BrowserRow(item.id, show?.title ?: item.title, if (item.kind == "episode" && item.season > 0) "S${item.season} E${item.episode} · $resume" else resume,
            poster = item.poster.ifBlank { show?.poster.orEmpty() }, description = if (show != null) item.title else item.description,
            backdrop = item.backdrop.ifBlank { show?.backdrop.orEmpty() }, personal = true) {
            if (show != null) { parentSeries = show; episodeList = episodeCache["${selected.id}:${show.id}"].orEmpty() }
            select(item)
        }
    }
    private fun returnHome(focus: Boolean = true) {
        gridFromHome = false; homeSearch = false; shelfCategory = null
        val selected = selectedSource() ?: return
        catalog(selected, kind, false, focus)
    }
    private fun categoriesFor(selected: Source, mode: String, force: Boolean): Map<String, String> {
        val file = "library-categories-${selected.id}-${selected.providerKey().take(16)}-$mode.enc"
        val cached = runCatching { store.read(file)?.let { org.json.JSONObject(it.toString(Charsets.UTF_8)) }?.let { j -> j.keys().asSequence().associateWith { j.getString(it) } } }.getOrNull()
        if (!force && !cached.isNullOrEmpty()) return cached
        val names = runCatching { VodCatalog.categories(selected, mode).filterKeys { it.matches(Regex("[0-9]{1,20}")) } }.getOrDefault(emptyMap())
        if (names.isNotEmpty()) runCatching { store.write(file, org.json.JSONObject(names).toString().toByteArray()) }
        return names.ifEmpty { cached.orEmpty() }
    }
    private var shelfCategory: String? = null
    private val selectedCategories = mutableMapOf<String, String>()
    /** Browse one category at a time; keep its cached page and cursor on return. */
    private fun openCategory(selected: Source, mode: String, root: String, names: Map<String, String>, scope: String, force: Boolean = false, focus: Boolean = true) {
        shelfCategory = scope; selectedCategories[root] = scope
        var refreshPending = force
        panel.bindCatalog(root, names, { group, query ->
            val target = group ?: scope; val reload = refreshPending; refreshPending = false
            scopedCatalog(selected, mode, root, target, names, query, reload)
        }, { loadCatalogPage(null, activeQuery, true) }, if (wholeCatalog(selected, mode) != null) "Home" else "All categories", initialGroup = scope,
            picked = { next -> if (next == null) { shelfCategory = null; panel.clearCategorySelection(); if (wholeCatalog(selected, mode) != null) returnHome() else bulkCatalog(selected, mode, false) } else openCategory(selected, mode, root, names, next, focus = true) })
        if (focus) panel.requestContentFocus()
    }
    private fun scopedCatalog(selected: Source, mode: String, root: String, scope: String, names: Map<String, String>, query: String, force: Boolean) {
        val key = "$root:category:$scope"
        // Only the category on screen downloads; an abandoned one (including the other tab's) must not hold a worker.
        catalogImports.filterKeys { it.contains(":category:") && it != key }.forEach { (oldKey, task) ->
            if (!task.isDone) { catalogGenerations.remove(oldKey); task.cancel(true) }
        }
        if (activeCatalog != key || activeQuery != query) {
            pageTask?.cancel(true); ++pageEpoch; activeSnapshot = null; panel.catalogBusy(block = true)
        }
        activeCatalog = key; activeGroup = null; activeQuery = query
        val title = names[scope].orEmpty()
        activeCatalogTitle = title
        fun display(snapshot: LibraryCatalog.Snapshot, busy: Boolean) {
            if (!firstTitlesRecorded && snapshot.count > 0) { firstTitlesRecorded = true; Timings.since("First titles", openBegan) }
            activeSnapshot = snapshot; catalogImporting = busy
            panel.page(title, if (busy) "Loading more titles…" else "${counted(snapshot.shown, "title")} · Saved on this TV", busy)
            loadCatalogPage(null, activeQuery, false)
        }
        // With the whole catalog in memory a category is shown right here; it never waits for a worker or the provider.
        if (!force) repository.category(selected, mode, scope, names)?.let { whole -> catalogs[key] = whole; Timings.since("Category", openBegan); display(whole, false); return }
        val memory = catalogs[key]
        if (memory != null) display(memory, !memory.complete) else { panel.catalogBusy(block = true); panel.page(title, "Loading this category…", true) }
        if (!force && catalogImports[key]?.isDone == false) return
        if (!force && memory?.complete == true && System.currentTimeMillis() - memory.updated in 0 until 6 * 3600000L) return
        catalogImports[key]?.cancel(true)
        val generation = ++catalogGeneration; catalogGenerations[key] = generation
        fun deliver(snapshot: LibraryCatalog.Snapshot, busy: Boolean) { handler.post {
            if (!destroyed && catalogGenerations[key] == generation) {
                val prior = catalogs[key]
                // A restarted import must not replace a useful page with a smaller partial page.
                if (!snapshot.complete && prior != null && snapshot.count < prior.count) return@post
                catalogs[key] = snapshot
                // A category still downloading publishes about every ¾ s; redrawing that often starves paging on slow TV hardware.
                val now = android.os.SystemClock.elapsedRealtime()
                if (busy && prior != null && prior.count > 0 && now - lastProgressDisplay < 2500) return@post
                if (busy) lastProgressDisplay = now
                if (opened && activeCatalog == key && kind == mode && detailItem == null && parentSeries == null) display(snapshot, busy)
            }
        } }
        catalogImports[key] = worker.submit {
            // The whole catalog is imported in the background; once it is in memory a category needs no provider request.
            if (force) runCatching { repository.load(selected, mode, "", true, names, waiting = true) }
            repository.category(selected, mode, scope, names)?.let { whole -> Timings.since("Category", openBegan); deliver(whole, false); return@submit }
            val cached = memory?.takeIf { it.complete } ?: runCatching {
                // Only reuse an already-parsed full catalog here; decrypting a large saved one first delays the category.
                repository.cached(selected, mode, scope) ?: repository.memory(selected, mode)?.takeIf { full ->
                    full.complete && repository.hasCategory(full, scope)
                }?.copy(labels = names, scopeGroup = "Category $scope")
            }.getOrNull()
            if (cached != null) deliver(cached, !cached.complete)
            if (!force && cached?.complete == true && System.currentTimeMillis() - cached.updated in 0 until 6 * 3600000L) return@submit
            val began = Timings.now()
            runCatching {
                repository.load(selected, mode, scope, force, names) { snapshot ->
                    if (cached == null || snapshot.complete || snapshot.count >= cached.count) deliver(snapshot, !snapshot.complete)
                }
            }.onSuccess { Timings.since("Category", began); deliver(it, false) }.onFailure { failure ->
                val saved = cached ?: if (Thread.currentThread().isInterrupted) null else runCatching {
                    repository.cached(selected, mode)?.takeIf { full -> repository.hasCategory(full, scope) }?.copy(labels = names, scopeGroup = "Category $scope")
                }.getOrNull()
                if (saved != null && cached == null) deliver(saved, false)
                handler.post {
                    if (!destroyed && catalogGenerations[key] == generation && opened && activeCatalog == key && kind == mode && detailItem == null && parentSeries == null) panel.page(title, "${if (saved != null) "Using saved category · " else ""}${SourceErrors.message(failure)} · Refresh to retry", false)
                }
            }
        }
    }
    private fun bulkCatalog(selected: Source, mode: String, force: Boolean) {
        val key = "${selected.id}:$mode"; val title = if (mode == "movie") "Movies" else "Series"
        val memory = catalogs[key]
        activeCatalog = key
        if (!force && catalogImports[key]?.isDone == false) {
            if (memory != null) activateCatalog(key, memory, !memory.complete)
            else panel.page(title, "Loading titles in the background…", true)
            return
        }
        if (!force && memory?.complete == true && System.currentTimeMillis() - memory.updated in 0 until 6 * 3600000L) {
            activateCatalog(key, memory, false); return
        }
        if (memory == null) { panel.submit(emptyList()); panel.page(title, "Getting your library ready…", true); panel.showLoading(mode, downloading = true); panel.loadingStep(LibraryLoading.Step.TITLES) }
        else activateCatalog(key, memory, true)
        catalogImports[key]?.cancel(true)
        val generation = ++catalogGeneration; catalogGenerations[key] = generation
        fun deliver(snapshot: LibraryCatalog.Snapshot, busy: Boolean) { handler.post {
            if (!destroyed && catalogGenerations[key] == generation) {
                catalogs[key] = snapshot
                // The loading steps stay until the whole list is saved, rather than a grid that grows and redraws.
                if (busy && panel.loadingShown) return@post
                if (opened && activeCatalog == key && kind == mode && detailItem == null && parentSeries == null && !homeActive()) activateCatalog(key, snapshot, busy)
            }
        } }
        catalogImports[key] = worker.submit {
            val began = android.os.SystemClock.elapsedRealtime()
            val cached = memory?.takeIf { it.complete } ?: runCatching { repository.cached(selected, mode) }.getOrNull()
            if (cached != null) deliver(cached, force || !cached.complete || System.currentTimeMillis() - cached.updated >= 6 * 3600000L)
            if (!force && cached?.complete == true && System.currentTimeMillis() - cached.updated in 0 until 6 * 3600000L) return@submit
            runCatching {
                repository.load(selected, mode, force = force, waiting = true) { snapshot ->
                    if (cached == null || snapshot.complete || snapshot.count >= cached.count) deliver(snapshot, !snapshot.complete)
                }
            }.onSuccess { snapshot ->
                if (BuildConfig.DEBUG) android.util.Log.d("SpareLibrary", "Catalog import: ${android.os.SystemClock.elapsedRealtime() - began} ms, ${snapshot.count} titles")
                deliver(snapshot, false)
            }.onFailure { failure -> handler.post {
                if (!destroyed && catalogGenerations[key] == generation && opened && activeCatalog == key && detailItem == null && parentSeries == null) {
                    catalogImporting = false; panel.hideLoading()
                    panel.page(title, (if (cached != null) "Using saved library · " else "Library unavailable · ") + SourceErrors.message(failure) + " · Refresh to retry.", false)
                }
            } }
        }
    }
    private fun activateCatalog(key: String, snapshot: LibraryCatalog.Snapshot, busy: Boolean) {
        activeCatalog = key; activeSnapshot = snapshot; catalogImporting = busy
        activeCatalogTitle = if (kind == "movie") "Movies" else "Series"
        panel.page(if (kind == "movie") "Movies" else "Series", if (busy) "Loading more titles in the background…" else counted(repository.titleCount(snapshot), "title"), busy)
        panel.hideLoading()
        val groups = snapshot.categories + snapshot.labels.mapKeys { "Category ${it.key}" }
        panel.bindCatalog(key, groups, { group, query ->
            // Clearing a search started on the rows home returns to the rows.
            if (homeSearch && group == null && query.isEmpty()) { handler.post { if (!destroyed && opened && homeSearch) returnHome(focus = false) }; return@bindCatalog }
            val selected = selectedSource(); val scope = group?.removePrefix("Category ")
            if (selected != null && scope != null && scope.matches(Regex("[0-9]{1,20}"))) {
                shelfCategory = scope; selectedCategories["${selected.id}:$kind"] = scope
            }
            if (selected != null && scope != null && scope.matches(Regex("[0-9]{1,20}")) && !repository.hasGroup(snapshot, group))
                scopedCatalog(selected, kind, key, scope, snapshot.labels, query, false)
            else { activeCatalog = key; activeSnapshot = snapshot; loadCatalogPage(group, query, false) }
        }, { loadCatalogPage(activeGroup, activeQuery, true) })
    }
    private fun browserRow(item: OnDemand) = BrowserRow(item.id, item.title,
        if (item.kind == "episode") listOf("Episode ${item.episode}", item.runtime).filter { it.isNotBlank() }.joinToString(" · ") else listOf(item.year, item.category).filter { it.isNotBlank() }.joinToString(" · "),
        poster = item.poster, description = item.description, longPress = if (item.kind in setOf("movie", "series") && Jellyfin.native(item.id) == null) ({ toggleLibraryFavorite(item) }) else null,
        backdrop = item.backdrop) { select(item) }
    private val seriesSpots = linkedMapOf<String, Spotlight>()
    private fun spotlight(value: OnDemand) = Spotlight(LibraryFacts.meta(value), value.description, value.backdrop)
    private fun loadCatalogPage(group: String?, query: String, more: Boolean) {
        val snapshot = activeSnapshot ?: return
        // A category still downloading cannot be sorted yet; show it in provider order at once and sort when it finishes.
        val sort = store.librarySort.takeIf { snapshot.complete } ?: LibraryCatalog.SORT_PROVIDER
        val catalogKey = activeCatalog; val stateKey = "$catalogKey:${group.orEmpty()}:$query:$sort"
        val version = "${snapshot.updated}:${snapshot.labels.hashCode()}"
        activeGroup = group; activeQuery = query
        val old = browsePages[stateKey]?.takeIf { it.version == version }
        if (!more && old != null && (old.rows.size >= 80 || old.available == snapshot.count)) {
            val updated = old.copy(more = if (sort == LibraryCatalog.SORT_PROVIDER) old.cursor < snapshot.count else old.more, available = snapshot.count)
            browsePages[stateKey] = updated; panel.catalogPage(updated.rows, false, updated.more); return
        }
        if (more && old?.more == false && old.available == snapshot.count) return
        // A category still downloading publishes a larger snapshot every ~¾ s. Rebuilding the grid each time
        // reloaded every poster and could drop rows you had scrolled to: keep what is shown and only extend it.
        val previous = browsePages[stateKey]?.takeIf { !more && it.rows.isNotEmpty() && it.version != version }
        if (previous != null && (sort == LibraryCatalog.SORT_PROVIDER || !snapshot.complete)) {
            val kept = previous.copy(version = version, more = if (sort == LibraryCatalog.SORT_PROVIDER) previous.cursor < snapshot.count else previous.more, available = snapshot.count)
            browsePages[stateKey] = kept; panel.catalogPage(kept.rows, false, kept.more)
            panel.page(activeCatalogTitle, if (catalogImporting) "Loading more titles…" else "${counted(kept.rows.size, "title")} shown · ${snapshot.shown} in library", catalogImporting)
            return
        }
        // Cancel an in-flight page only when a new one replaces it; a download's progress updates must not starve "load more".
        pageTask?.cancel(true); val token = ++pageEpoch
        panel.catalogBusy()
        pageTask = catalogReader.submit {
            runCatching {
                // A finished sorted import re-sorts once, keeping as many rows as were already shown.
                val wanted = previous?.rows?.size ?: 0
                var page = repository.query(snapshot, group, query, if (more) old?.cursor ?: 0 else 0, sort = sort)
                val entries = page.entries.toMutableList()
                while (entries.size < wanted && page.more && !Thread.currentThread().isInterrupted) { page = repository.query(snapshot, group, query, page.cursor, sort = sort); entries += page.entries }
                val rows = (if (more) old?.rows.orEmpty() else emptyList()) + entries.map(::browserRow)
                BrowsePage(version, rows.distinctBy { it.key }, page.cursor, page.more, snapshot.count)
            }.onSuccess { page -> handler.post {
                if (!destroyed && token == pageEpoch && opened && activeCatalog == catalogKey && kind in setOf("movie", "series") && detailItem == null && parentSeries == null && panel.shelfCatalog == null) {
                    browsePages[stateKey] = page
                    while (browsePages.size > 8) browsePages.remove(browsePages.keys.first())
                    panel.catalogPage(page.rows, more, page.more)
                    panel.page(activeCatalogTitle, if (catalogImporting) "Loading more titles…" else "${counted(page.rows.size, "title")} shown · ${snapshot.shown} in library", catalogImporting)
                }
            } }.onFailure { handler.post { if (!destroyed && token == pageEpoch && opened && activeCatalog == catalogKey && kind in setOf("movie", "series") && detailItem == null) panel.page("Library", "Could not read this page · Refresh to retry.", false) } }
        }
    }
    // ---- Jellyfin server tab -------------------------------------------------------------------------------------------
    /** The server library whose grid is open (from its row's See all), or null on the server's rows. */
    private var jellyfinLibrary: Jellyfin.Library? = null
    private var jellyfinLibraries = emptyList<Jellyfin.Library>()
    private val jellyfinShelves = mutableMapOf<String, CatalogShelves.Data>()
    private var jellyfinHomeToken = 0
    private val shelfListings = mutableMapOf<String, Jellyfin.Listing>()
    private var nextEpisodes = emptyMap<String, OnDemand>()
    private fun episodeBadge(id: String, now: Long = System.currentTimeMillis()): String {
        val episode = nextEpisodes[id] ?: return ""
        return if (EpisodeAirs.newlyAired(Jellyfin.airDate(episode.id), now, Jellyfin.played(episode.id),
                Jellyfin.resumeAt(episode.id))) "New episode" else ""
    }
    private val jellyfinVersions = linkedMapOf<String, Jellyfin.Versions>()
    /** When each entry of [jellyfinVersions] was asked for (elapsed time), so Play reuses the details page's answer. */
    private val jellyfinVersionsAt = hashMapOf<String, Long>()
    /** Search may show a recent count, but scrolling never requests a playback link. */
    fun knownVersionCount(item: OnDemand): Int = synchronized(jellyfinVersions) {
        val key = "${item.playlistId}:${item.id}"
        val at = jellyfinVersionsAt[key] ?: return@synchronized 0
        if (android.os.SystemClock.elapsedRealtime() - at < VERSIONS_REUSE_MS) jellyfinVersions[key]?.list?.size ?: 0 else 0
    }
    private fun jellyfinRow(item: OnDemand): BrowserRow {
        val resume = Jellyfin.resumeAt(item.id)
        val code = if (item.kind == "episode" && item.season > 0) "S${item.season} E${item.episode}" else ""
        val state = when { resume > 0 -> "Resume at ${duration(resume)}"; Jellyfin.played(item.id) -> "Watched"; else -> "" }
        // Hold OK: an episode opens its page (versions and playlist copies); a movie or series goes in or out of Favorites.
        val hold: (() -> Unit)? = when (item.kind) {
            "episode" -> ({ jellyfin()?.let { jellyfinDetails(it, item) } }); "movie", "series" -> ({ toggleServerFavorite(item) }); else -> null
        }
        val base = browserRow(item).copy(longPress = hold, badge = episodeBadge(item.id))
        return if (item.kind == "episode" && parentSeries == null) base.copy(title = Jellyfin.seriesName(item), detail = listOf(code, state).filter { it.isNotBlank() }.joinToString(" · "),
            description = item.title, personal = state.isNotBlank())
        else if (item.kind == "episode") base.copy(detail = listOf("Episode ${item.episode}", item.runtime, state).filter { it.isNotBlank() }.joinToString(" · "), personal = state.isNotBlank())
        else if (state.isNotBlank()) base.copy(detail = state, personal = true) else base
    }
    /**
     * Home with a media server: Continue watching, Next up and Favorites kept by the server, then what this TV keeps for the
     * playlist's own titles (only when there is some), then one row per server library.
     */
    private fun jellyfinHome(focus: Boolean) {
        stopDirectory(); directoryOrigin = null
        val server = jellyfin() ?: run { panel.submit(emptyList()); panel.page("Home", "Add a media server in Settings › Servers.", false); return }
        kind = Jellyfin.KIND; jellyfinLibrary = null; parentSeries = null; detailItem = null; fromCalendar = null
        panel.calendarShown(true)
        panel.selectTab(Jellyfin.KIND); panel.allowArtworkHttp(server.allowHttp); panel.seriesArtwork(null); presentFavorites()
        val token = ++jellyfinHomeToken
        panel.sources(emptyList())
        // Keep good rows across visits. Never let a transient failure or empty result live for the entire session.
        jellyfinShelves.entries.removeAll { (id, value) -> id.startsWith(JF_LIBRARY) && value.rows.isEmpty() }
        fun show(libraries: List<Jellyfin.Library>, failure: Throwable?) {
            val groups = linkedMapOf<String, String>()
            JF_PERSONAL.forEach { (id, title) -> if (jellyfinShelves[id]?.rows?.isNotEmpty() == true) groups[id] = title }
            jellyfinTvRows.forEach { (id, row) -> groups[id] = row.first }
            libraries.forEach { groups[JF_LIBRARY + it.id] = it.name }
            panel.page("Home", failure?.let { "Could not reach ${server.name} · ${SourceErrors.message(it)} · Refresh to retry." } ?: if (groups.isEmpty()) "Nothing in this server's libraries yet." else "From ${server.name}", false)
            fun openShelf(id: String) {
                when {
                    id == JF_UPCOMING -> openCalendar()
                    id in jellyfinTvRows -> openHomeRow(id.removePrefix(JF_TV))
                    id.startsWith(JF_LIBRARY) -> {
                        val state = jellyfinShelves[id]
                        if (state?.retryEmpty == true) {
                            jellyfinShelves.remove(id); shelfListings.remove(id)
                            panel.shelf(id, CatalogShelves.Data(emptyList(), 0, busy = true))
                            jellyfinShelf(server, id, token)
                        } else if (state?.rows?.isNotEmpty() == true) {
                            libraries.firstOrNull { JF_LIBRARY + it.id == id }?.let { jellyfinGrid(server, it) }
                        }
                    }
                }
            }
            panel.showShelves("jellyfin:${server.id}", groups, { id -> jellyfinShelf(server, id, token) }, {},
                ::openShelf, { next -> next?.let(::openShelf) }, focus,
                initial = jellyfinShelves.toMap() + jellyfinTvRows.mapValues { it.value.second }, rail = emptyMap(),
                authoritative = true)
        }
        if (jellyfinLibraries.isNotEmpty()) show(jellyfinLibraries, null) else { panel.submit(emptyList()); panel.page(server.name, "Loading ${server.name}…", true) }
        request { request ->
            val home = readServerHome(server)
            ui(request) {
                if (token != jellyfinHomeToken || kind != Jellyfin.KIND || jellyfinLibrary != null || parentSeries != null || detailItem != null) return@ui
                keepServerHome(server, home)
                show(jellyfinLibraries, home.libraries.exceptionOrNull())
            }
        }
    }
    /** What Home shows from the server, read at once: the libraries, the personal rows and this TV's own rows. */
    private class ServerHome(val libraries: Result<List<Jellyfin.Library>>, val personal: Map<String, List<OnDemand>>, val tv: Map<String, Pair<String, CatalogShelves.Data>>)
    /** Reads the server's six Home lists side by side (each takes about half a second), not one after another. Off the UI thread. */
    private fun readServerHome(server: Source): ServerHome {
        val began = Timings.now()
        // The personal rows change with every visit; they are read again each time Home opens.
        val reads = listOf(JF_CONTINUE to { Jellyfin.resume(server) }, JF_NEXT to { Jellyfin.nextUp(server) }, JF_UPCOMING to { Jellyfin.upcoming(server) },
            JF_FAVORITES to { Jellyfin.favorites(server) }, JF_HISTORY to { Jellyfin.history(server) })
        val pending = reads.map { (id, read) -> id to serverReaders.submit(java.util.concurrent.Callable { runCatching(read).getOrDefault(emptyList()) }) }
        val libraries = runCatching { Jellyfin.libraries(server) }
        val personal = try {
            pending.associate { (id, future) -> id to runCatching { future.get(60, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(emptyList()) }
        } finally { pending.forEach { it.second.cancel(true) } }
        // Titles played or saved from the playlist itself (not as a server title's backup) stay on this TV.
        val tv = selectedSource()?.let { selected -> personalShelves(selected, null, " · ${selected.name}", seeAll = true).mapKeys { JF_TV + it.key } }.orEmpty()
        if (libraries.isSuccess) Diagnostics.library("${server.name}: Home read in ${"%.1f".format(java.util.Locale.ROOT, (Timings.now() - began) / 1000.0)} s")
        return ServerHome(libraries, personal, tv)
    }
    private fun keepServerHome(server: Source, home: ServerHome) {
        // Next up comes from this account's viewing activity. No per-series requests while scrolling.
        nextEpisodes = buildMap {
            for (item in home.personal[JF_NEXT].orEmpty()) {
                if (item.kind != "episode" || item.season <= 0 || item.episode <= 0 || item.seriesId.isBlank()) continue
                put(item.id, item); put(item.seriesId, item)
            }
        }
        val now = System.currentTimeMillis()
        jellyfinShelves.keys.filter { it.startsWith(JF_LIBRARY) }.forEach { id ->
            val shelf = jellyfinShelves.getValue(id)
            if (shelf.rows.any { it.badge != episodeBadge(it.key, now) }) {
                jellyfinShelves[id] = shelf.copy(rows = shelf.rows.map { it.copy(badge = episodeBadge(it.key, now)) })
            }
        }
        // Coming up's See all opens the calendar.
        home.personal.forEach { (id, items) ->
            val rows = items.map { item ->
                val row = if (id == JF_UPCOMING) upcomingRow(server, item) else jellyfinRow(item)
                when (id) {
                    JF_CONTINUE -> row.copy(watchCard = resumeCard(item, Jellyfin.resumeAt(item.id), item.durationMs))
                    JF_NEXT -> row.copy(watchCard = WatchCard(listOf(row.detail, item.title).filter(String::isNotBlank).joinToString("  ·  "), still = item.episodeStill))
                    else -> row
                }
            }
            jellyfinShelves[id] = CatalogShelves.Data(rows, 0, busy = false, more = id == JF_UPCOMING)
        }
        jellyfinTvRows = home.tv
        home.libraries.getOrNull()?.let { views ->
            val names = views.groupingBy { it.name }.eachCount()
            val found = views.map { view ->
                if (names[view.name] == 1 || view.mediaLabel.isBlank()) view
                else view.copy(name = "${view.name} · ${view.mediaLabel}")
            }
            if (found != jellyfinLibraries) {
                jellyfinShelves.keys.removeAll { it.startsWith(JF_LIBRARY) }
                shelfListings.clear()
            }
            jellyfinLibraries = found
        }
        if (home.libraries.isSuccess) Diagnostics.library("${server.name}: ${jellyfinLibraries.size} libraries")
    }
    /**
     * Reads the server's Home in the background (after Spare starts, or a server is added), so Library opens on it at
     * once and only refreshes it. Nothing is shown; a Home opened meanwhile reads its own.
     */
    fun prefetchServerHome() {
        val server = jellyfin() ?: return
        if (jellyfinLibraries.isNotEmpty() || destroyed) return
        val token = jellyfinHomeToken
        worker.submit {
            val home = runCatching { readServerHome(server) }.getOrNull() ?: return@submit
            handler.post { if (!destroyed && token == jellyfinHomeToken && jellyfin()?.id == server.id && jellyfinLibraries.isEmpty() && home.libraries.isSuccess) keepServerHome(server, home) }
        }
    }
    /** A library's row reads its first titles when it scrolls into view. */
    private var jellyfinTvRows = emptyMap<String, Pair<String, CatalogShelves.Data>>()
    /**
     * The calendar: every episode with an air date of the shows the server follows for the user (its Favorites, then the
     * shows in Next up and Continue watching; up to [CALENDAR_SHOWS]), read three shows at a time and shown as they arrive.
     * Read again after [CALENDAR_KEPT_MS] or when the server changes.
     */
    private fun openCalendar(restore: EpisodeCalendarPanel.Entry? = null) {
        val server = jellyfin() ?: return
        fromCalendar = null
        val warm = calendarFor == server.id && System.currentTimeMillis() - calendarRead in 0 until CALENDAR_KEPT_MS
        if (!warm) {
            calendarSeries.clear(); calendarLoaded.clear(); calendar.clearEntries()
            calendarNeedsLists = true; calendarFor = server.id; calendarRead = System.currentTimeMillis()
            readCalendar(server)
        }
        // Home may still be placing its first shelf after a network response. It is behind the calendar.
        panel.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        panel.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        calendar.open(server.name, server.allowHttp, restore); calendar.bringToFront()
    }
    /** Keep completed shows and their dates while a missing list or schedule is retried. */
    private fun readCalendar(server: Source) {
        val token = ++calendarToken
        if (!calendarNeedsLists) { readCalendarShows(server, token); return }
        calendar.submit(emptyMap(), 0, 1, 0)
        Diagnostics.library("Calendar: reading ${server.name}'s shows")
        calendarLister.submit {
            val favorites = runCatching { Jellyfin.favorites(server).filter { it.kind == "series" } }
            fun watching(read: () -> List<OnDemand>) = runCatching {
                read().filter { it.kind == "episode" && it.seriesId.isNotBlank() }.map { Jellyfin.seriesOf(it, server) }
            }
            val lists = listOf(favorites, watching { Jellyfin.nextUp(server) }, watching { Jellyfin.resume(server) })
            val shows = lists.flatMap { it.getOrDefault(emptyList()) }.distinctBy { it.id }.take(CALENDAR_SHOWS)
            handler.post {
                if (destroyed || token != calendarToken) return@post
                calendarNeedsLists = lists.any { it.isFailure }
                for (show in shows) if (calendarSeries.size < CALENDAR_SHOWS) calendarSeries[show.id] = show
                readCalendarShows(server, token)
            }
        }
    }
    private fun readCalendarShows(server: Source, token: Int) {
        val total = calendarSeries.size
        var done = calendarLoaded.size
        var failed = 0
        calendar.submit(emptyMap(), done, total, failed, calendarNeedsLists)
        for (show in calendarSeries.values) {
            if (show.id in calendarLoaded) continue
            calendarReaders.submit {
                val found = runCatching {
                    Jellyfin.episodes(server, show).filter { it.season > 0 && Jellyfin.airDate(it.id) > 0 }
                        .map { EpisodeCalendarPanel.Entry(it, show.title, Jellyfin.airDate(it.id), Jellyfin.played(it.id)) }
                        .groupBy { EpisodeAirs.day(it.airs) }
                }
                handler.post {
                    if (destroyed || token != calendarToken) return@post
                    if (found.isSuccess) calendarLoaded.add(show.id) else failed++
                    done++
                    calendar.submit(found.getOrDefault(emptyMap()), done, total, failed, calendarNeedsLists)
                    if (done == total) Diagnostics.library("Calendar: ${calendar.episodeCount} episodes from $total shows")
                }
            }
        }
    }
    private fun hideCalendar() {
        if (!calendar.opened) return
        panel.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        panel.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        calendar.close()
    }
    private fun closeCalendar() {
        if (!calendar.opened) return
        hideCalendar()
        if (opened) panel.focusToolbar(calendar = true)
    }
    /** OK on an episode opens its show; Back from the show returns to the same day. */
    private fun calendarChosen(entry: EpisodeCalendarPanel.Entry) {
        val server = jellyfin() ?: return
        val series = calendarSeries[entry.episode.seriesId] ?: Jellyfin.seriesOf(entry.episode, server)
        hideCalendar(); task?.cancel(true); ++epoch; detailItem = null; jellyfinLibrary = null
        kind = Jellyfin.KIND; panel.calendarShown(false); jellyfinEpisodes(server, series); fromCalendar = entry
    }
    /** An episode that has not aired: its series, the episode code and the day it airs; OK opens the series. */
    private fun upcomingRow(server: Source, item: OnDemand): BrowserRow {
        val at = Jellyfin.airDate(item.id)
        val day = if (at > 0) EpisodeAirs.label(at) else ""
        val code = if (item.season > 0) "S${item.season} E${item.episode}" else ""
        return BrowserRow(item.id, Jellyfin.seriesName(item), listOf(code, day).filter { it.isNotBlank() }.joinToString(" · "), poster = item.poster,
            description = item.title, backdrop = item.backdrop, personal = day.isNotBlank()) { jellyfinEpisodes(server, Jellyfin.seriesOf(item, server)) }
    }
    private fun jellyfinShelf(server: Source, id: String, token: Int) {
        val view = jellyfinLibraries.firstOrNull { JF_LIBRARY + it.id == id } ?: return
        val loadKey = "jellyfin:$token:$id"
        if (token != jellyfinHomeToken || jellyfinShelves[id] != null || !shelfLoads.add(loadKey)) return
        val selected = shelfListings[id]?.takeIf { it.genre.isNotEmpty() }
        directoryReaders.submit {
            val result = runCatching { Jellyfin.browse(server, view, "", 0, JF_ROW, selected) }
            handler.post {
                shelfLoads.remove(loadKey)
                if (destroyed || token != jellyfinHomeToken || jellyfin()?.id != server.id || view !in jellyfinLibraries) return@post
                val page = result.getOrNull()
                val items = page?.items.orEmpty()
                val route = page?.listing
                if (route != null && items.isNotEmpty()) shelfListings[id] = route
                if (items.isEmpty() || route != Jellyfin.Listing()) {
                    val method = when {
                        result.isFailure -> SourceErrors.message(result.exceptionOrNull()!!)
                        route?.latest == true -> "latest"
                        route?.plain == true -> "folder"
                        !route?.genre.isNullOrBlank() -> "genre"
                        view.genreRequired -> "genre required"
                        else -> "catalog"
                    }
                    Diagnostics.library("${view.name} · $method · ${items.size} titles")
                }
                val value = CatalogShelves.Data(items.map(::jellyfinRow), page?.total ?: items.size, busy = false,
                    failed = result.isFailure, more = page?.more == true || route?.latest == true || (route?.genres?.size ?: 0) > 1,
                    retryEmpty = items.isEmpty(), filter = genreFilter(route?.genre.orEmpty()))
                jellyfinShelves[id] = value
                if (opened && kind == Jellyfin.KIND && jellyfinLibrary == null && parentSeries == null && detailItem == null) panel.shelf(id, value)
            }
        }
    }
    // Some catalogs require the literal "None" in the request for their unfiltered listing.
    // Preserve that value in the cursor and show only an active filter in the row heading.
    private fun genreFilter(genre: String) = when (genre.lowercase()) {
        "none", "all", "all genres" -> ""
        else -> genre
    }
    /** The genre is explicit in the row heading and can be changed in See all. */
    private fun jellyfinGrid(server: Source, library: Jellyfin.Library, force: Boolean = false) {
        stopDirectory()
        jellyfinLibrary = library; kind = Jellyfin.KIND; parentSeries = null; detailItem = null
        panel.calendarShown(false); panel.browse(); panel.favoriteTitle(null, false)
        val id = JF_LIBRARY + library.id
        val route = shelfListings[id]
        if (route != null && route.genres.size > 1) {
            panel.sources(route.genres.map { genre -> genreFilter(genre).ifEmpty { "All genres" } to {
                shelfListings[id] = route.copy(genre = genre)
                jellyfinShelves.remove(id)
                jellyfinGrid(server, library, force = true)
                panel.focusSources()
            } }, route.genres.indexOf(route.genre), route.genres.size, label = "Genre")
        } else panel.sources(emptyList())
        showDirectory("", listOf(server), library, force = force, listing = route)
    }
    private fun jellyfinSelect(item: OnDemand) {
        val server = jellyfin() ?: return
        pageTask?.cancel(true); ++pageEpoch; panel.stopCatalog()
        when (item.kind) {
            "series" -> jellyfinEpisodes(server, item)
            "movie" -> jellyfinDetails(server, item)
            else -> jellyfinPlay(server, item, null)
        }
    }
    /** A series opens on the season of its first unwatched episode, with the server's resume points. */
    private fun jellyfinEpisodes(server: Source, series: OnDemand, focus: Boolean = true) {
        panel.calendarShown(false)
        if (parentSeries?.id != series.id) episodeList = emptyList()
        detailItem = null; parentSeries = series; panel.browse(); presentFavorites()
        if (episodeList.isEmpty()) { panel.submit(emptyList()); panel.page(series.title, "Loading seasons and episodes…", true) }
        panel.seriesArtwork(series, spotlight(series))
        fun render(items: List<OnDemand>, keepPlace: Boolean) {
            val cursor = panel.gridCursor.takeIf { keepPlace }
            val season = panel.gridGroup.takeIf { keepPlace } ?: (items.firstOrNull { !Jellyfin.played(it.id) } ?: items.firstOrNull())?.category
            val hadFocus = panel.gridFocused
            episodeList = items
            val rows = items.map { episode ->
                if (Jellyfin.native(episode.id) != null) jellyfinRow(episode) else {
                    val owner = resolveSource(episode.playlistId)
                    browserRow(episode).copy(key = "${episode.playlistId}:${episode.id}", detail = "Episode ${episode.episode} · From ${owner?.name ?: "playlist"}",
                        poster = episode.poster.takeIf { owner != null && Network.allowed(it, owner.allowHttp) }.orEmpty(),
                        backdrop = episode.backdrop.takeIf { owner != null && Network.allowed(it, owner.allowHttp) }.orEmpty(),
                        select = { playPlaylistEpisode(episode) })
                }
            }
            panel.page(series.title, "${counted(items.size, "episode")} · Hold OK on a server episode for versions", false)
            panel.submit(rows, rows.mapIndexed { i, row -> row.key to items[i].category }.toMap(), reset = false, posters = false, initialGroup = season,
                allTitle = "All seasons", focusKey = cursor ?: items.firstOrNull { Jellyfin.resumeAt(it.id) > 0 && it.category == season }?.id,
                nothing = "No episodes found.")
            if (if (keepPlace) hadFocus else focus) panel.focusRows()
        }
        request { token ->
            val result = runCatching { Jellyfin.episodes(server, series) }
            val entries = result.getOrDefault(emptyList())
            ui(token) { if (parentSeries?.id == series.id && result.isSuccess) render(entries, false) }
            val info = runCatching { Jellyfin.item(server, series.id) }.getOrNull() ?: series
            val extras = playlistEpisodes(info)
            ui(token) {
                if (parentSeries?.id != series.id) return@ui
                presentFavorites()
                val numbered = extras.filter { it.episode > 0 }.groupBy { it.season to it.episode }
                entries.filter { it.episode > 0 }.forEach { episode ->
                    numbered[episode.season to episode.episode]?.let { keepBackups(episode.id, it.distinctBy { copy -> copy.url }.take(6)) }
                }
                val merged = SeriesCopies.withPlaylistEpisodes(entries, extras)
                if (merged.size > entries.size) render(merged, entries.isNotEmpty())
                else if (result.isFailure) panel.page(series.title, "Could not load episodes · Refresh to retry.", false)
            }
        }
    }

    /** Resolve the parent show before asking a playlist for episodes, so remakes and translated titles keep their identity. */
    private fun playlistEpisodes(series: OnDemand): List<OnDemand> {
        val confirmed = confirmedCopies[series.id].orEmpty()
        return playlists().filter { it.enabled && it.kind == "xtream" }.flatMap { source ->
            if (Thread.currentThread().isInterrupted) return emptyList()
            val matches = runCatching { repository.cached(source, "series"); repository.sameSeries(source, series) }.getOrDefault(emptyList())
            (confirmed.filter { it.playlistId == source.id } + matches).distinctBy { it.id }.take(3).flatMap { show ->
                runCatching { VodCatalog.episodes(source, show).map { it.copy(playlistId = source.id) } }.getOrDefault(emptyList())
            }
        }
    }

    private fun playPlaylistEpisode(episode: OnDemand) {
        val owner = resolveSource(episode.playlistId)?.takeIf { it.enabled } ?: return
        val items = episodeList
        request { token ->
            val at = runCatching { store.watchProgress(owner).firstOrNull { it.item.id == episode.id }?.position }.getOrNull() ?: 0L
            ui(token) {
                playingEpisodes = items
                panel.hideKeyboard(); panel.pauseImages(); panel.visibility = View.GONE
                Jellyfin.forgetReport(episode.url)
                play(episode, at)
            }
        }
    }

    private fun nextEpisodes(entries: List<OnDemand>, item: OnDemand): List<OnDemand> =
        if (item.kind != "episode") emptyList()
        else if (entries.any { it.seriesId == item.seriesId && Jellyfin.native(it.id) != null }) entries
        else entries.filter { it.seriesId == item.seriesId }
    /**
     * Show compatible server versions and matching playlist copies. Prefer a copy with a better
     * playback record here, keeping the server's order for ties and every manual choice available.
     */
    private fun jellyfinDetails(server: Source, item: OnDemand) {
        panel.calendarShown(false) // Calendar belongs to Home.
        detailItem = item
        val episode = item.kind == "episode"
        /** [looking]: an episode's playlist copies are still being read (each playlist is asked for the show's episodes). */
        fun render(versions: Jellyfin.Versions?, failure: Throwable?, backups: List<OnDemand>, loading: Boolean, looking: Boolean = false) {
            val dolby = DolbyVision.supported(panel.context)
            val playable = versions?.let { versionMemory.server(server, item, Jellyfin.playable(it.list, ::decodes, dolby)) }.orEmpty()
            val preferBackup = versionMemory.preferPlaylist(server, item, playable.firstOrNull(), backups.firstOrNull(), dolby)
            val resume = Jellyfin.resumeAt(item.id)
            val backupNames = MovieVersions.names(backups) { copy -> resolveSource(copy.playlistId)?.name ?: "Playlist" }
            val groups = playable.map { server.id to server.name } + backups.map { it.playlistId to (resolveSource(it.playlistId)?.name ?: "Playlist") }
            val choices = playable.map { version -> version.label to { jellyfinPlay(server, item, version) } } +
                backups.mapIndexed { index, copy -> backupNames[index] to { playBackup(item, copy) } }
            val note = when {
                loading -> ""
                failure != null && backups.isEmpty() -> "Could not get versions · ${SourceErrors.message(failure)}"
                playable.isEmpty() && backups.isEmpty() -> if (versions?.list.isNullOrEmpty()) "The server found no versions of this title." else "None of the ${versions!!.list.size} versions can play on this TV."
                else -> counted(choices.size, "version")
            } + if (looking && !loading) " · Looking for playlist copies…" else ""
            val first = if (preferBackup) backupNames.firstOrNull() else playable.firstOrNull()?.label
            panel.detail(item, button, { if (preferBackup) playBackup(item, backups.first()) else jellyfinPlay(server, item, null) }, loading,
                choices, first.orEmpty(), watchlist = !episode, note = note.removePrefix(" · "), resume = resume,
                startOver = { if (preferBackup) playBackup(item, backups.first(), fromStart = true) else jellyfinPlay(server, item, null, fromStart = true) }, versionSources = groups)
            presentFavorites()
        }
        render(null, null, emptyList(), true)
        request { token ->
            val result = runCatching { jellyfinVersionsOf(server, item, fresh = true, reuseMs = 0) }
            // An episode's copies take a request per playlist: the server's versions show first.
            if (episode && !backupsFor.containsKey(item.id)) ui(token) { if (detailItem?.id == item.id) render(result.getOrNull(), result.exceptionOrNull(), emptyList(), false, looking = true) }
            val backups = versionMemory.playlists(runCatching { if (episode) providerEpisodeCopies(item) else providerCopies(item) }.getOrDefault(emptyList()), DolbyVision.supported(panel.context))
            if (backups.isNotEmpty()) Diagnostics.library("${server.name} title · ${counted(backups.size, "playlist copy", "playlist copies")} as backup")
            ui(token) { if (detailItem?.id == item.id) render(result.getOrNull(), result.exceptionOrNull(), backups, false) }
        }
    }
    /** Playlist copies found for server titles this visit, so a failed version can fall back without searching again. */
    private val confirmedCopies = java.util.concurrent.ConcurrentHashMap<String, List<OnDemand>>()
    private fun rememberCopies(item: OnDemand, copies: List<OnDemand>) {
        if (copies.isEmpty()) return
        confirmedCopies[item.id] = copies.distinctBy { it.playlistId to it.id }
        if (confirmedCopies.size > 100) confirmedCopies.keys.firstOrNull { it != item.id }?.let(confirmedCopies::remove)
        backupsFor.remove(item.id)
    }
    private val backupsFor = java.util.concurrent.ConcurrentHashMap<String, List<OnDemand>>()
    /** Cold start asks for fresh server links. A session URL can expire while the TV is asleep. */
    internal fun resumeCopies(last: LastViewing, owner: Source, server: Source?): List<PlaybackCopy> {
        val item = last.item?.takeIf { it.playlistId == owner.id && it.kind in setOf("movie", "episode") } ?: return emptyList()
        if (Jellyfin.native(item.id) == null) {
            if (!Network.allowed(item.url, owner.allowHttp)) return emptyList()
            val linked = server?.takeIf(last::matchesServer)?.let { Jellyfin.Report(it, last.serverItem, last.version, "") }
            return listOf(PlaybackCopy(item, owner.name, MovieVersions.label(item.title).text, linked))
        }
        if (owner.kind != Jellyfin.KIND || !last.matchesServer(owner)) return emptyList()
        val versions = jellyfinVersionsOf(owner, item, fresh = true, reuseMs = 0)
        val playable = Jellyfin.playable(versions.list, ::decodes, DolbyVision.supported(panel.context))
        return versionMemory.server(owner, item, playable).sortedByDescending { it.id == last.version &&
            versionMemory.outcome(VersionMemory.key(owner.id, item.id, it.id)) >= 0 }.map { v ->
            val link = Jellyfin.Report(owner, last.serverItem, v.id, versions.playSession, v.manifestMimeType)
            PlaybackCopy(item.copy(url = v.url), owner.name, v.label, link)
        }
    }

    /** Recover Next episode off the startup path. Don't replace a list selected while a provider was answering. */
    internal fun resumeEpisodes(item: OnDemand, owner: Source) {
        if (item.kind != "episode") return
        val initial = playingEpisodes
        worker.submit {
            val result = runCatching {
                if (Jellyfin.native(item.id) != null) {
                    val series = Jellyfin.item(owner, item.seriesId) ?: return@submit
                    series to Jellyfin.episodes(owner, series)
                } else {
                    val series = repository.savedSeries(owner, item.seriesId) ?: return@submit
                    series to VodCatalog.episodes(owner, series).map { it.copy(playlistId = owner.id) }
                }
            }.getOrNull() ?: return@submit
            handler.post {
                if (!destroyed && !opened && playingEpisodes === initial) {
                    parentSeries = result.first; episodeList = result.second; playingEpisodes = result.second
                }
            }
        }
    }

    /** Local choices arrive first. External version lookups only run when the viewer opens Versions. */
    internal fun playbackCopies(current: OnDemand, report: Jellyfin.Report?,
        deliver: (List<PlaybackCopy>, Boolean, Boolean) -> Unit): java.util.concurrent.Future<*> {
        val server = jellyfin()?.takeIf { it.enabled }
        val providers = playlists().filter { it.enabled && it.kind == "xtream" }
        val activeSeries = parentSeries?.takeIf { it.id == current.seriesId &&
            (it.playlistId.isEmpty() || it.playlistId == current.playlistId) }
        val knownTitle = detailItem?.takeIf { report != null && server?.id == report.server.id && Jellyfin.native(it.id) == report.item }
        val extras = searchCopies.toList()
        return worker.submit {
            val copies = linkedMapOf<String, PlaybackCopy>()
            val dolby = DolbyVision.supported(panel.context)
            var unavailable = false
            fun publish(done: Boolean) {
                if (Thread.currentThread().isInterrupted) return
                val found = copies.values.toList()
                val partial = unavailable
                handler.post { if (!destroyed) deliver(found, done, partial) }
            }
            fun addPlaylists(found: List<OnDemand>, linked: Jellyfin.Report?) {
                val ordered = versionMemory.playlists(found.filter { it.url.isNotEmpty() && it.url != current.url }
                    .distinctBy { it.playlistId to it.id }, dolby)
                val names = MovieVersions.names(ordered)
                ordered.forEachIndexed { i, item ->
                    val source = providers.firstOrNull { it.id == item.playlistId } ?: return@forEachIndexed
                    if (Network.allowed(item.url, source.allowHttp)) copies[item.url] = PlaybackCopy(item, source.name, names[i], linked,
                        !dolby && MovieVersions.label(item.title).dolbyVision)
                }
            }
            val native = Jellyfin.native(current.id) != null
            val owner = providers.firstOrNull { it.id == current.playlistId }
            val series = if (current.kind == "episode" && !native && owner != null)
                activeSeries ?: runCatching { repository.savedSeries(owner, current.seriesId) }.getOrNull() else null
            if (!native && current.kind == "movie") {
                val matches = providers.flatMap { playlist ->
                    if (Thread.currentThread().isInterrupted) return@submit
                    runCatching {
                        repository.cached(playlist, "movie")
                        val own = if (playlist.id == current.playlistId) repository.versions(playlist, current) else emptyList()
                        (own + repository.sameMovie(playlist, current)).map { it.copy(playlistId = playlist.id) }
                    }.getOrDefault(emptyList())
                }
                addPlaylists(matches + extras.filter { it.kind == "movie" && !SearchTitles.conflictingIds(it, current) &&
                    (SearchTitles.sameId(it, current) || MovieVersions.work(current)?.let { key -> key == MovieVersions.work(it) } == true) }, report)
                publish(false)
            }
            if (Thread.currentThread().isInterrupted) return@submit
            val title = if (server == null) null else runCatching {
                when {
                    native -> current
                    knownTitle != null -> knownTitle
                    report?.server?.id == server.id -> Jellyfin.item(server, Jellyfin.PREFIX + report.item)
                    else -> {
                        val probe = if (current.kind == "movie") current else series ?: return@runCatching null
                        val found = Jellyfin.search(server, VodStart.plainName(probe))
                        val match = PlaybackCopy.match(probe, found) ?: return@runCatching null
                        if (probe.kind == "series") PlaybackCopy.episode(current, Jellyfin.episodes(server, match)) else match
                    }
                }
            }.onFailure { unavailable = true }.getOrNull()
            if (Thread.currentThread().isInterrupted) return@submit
            if (server != null && title != null && title.kind == current.kind) {
                val versions = runCatching { jellyfinVersionsOf(server, title, fresh = true) }.onFailure { unavailable = true }.getOrNull()
                val id = Jellyfin.native(title.id) ?: return@submit publish(true)
                val playable = versionMemory.server(server, title, Jellyfin.playable(versions?.list.orEmpty(), ::decodes, dolby))
                for (version in playable) {
                    if (version.url == current.url || native && version.id == report?.version ||
                        !Network.allowed(version.url, server.allowHttp)) continue
                    val link = Jellyfin.Report(server, id, version.id, versions?.playSession.orEmpty(), version.manifestMimeType)
                    copies[version.url] = PlaybackCopy(title.copy(url = version.url, playlistId = server.id), server.name, version.label, link)
                }
                publish(false)
                if (Thread.currentThread().isInterrupted) return@submit
                val backups = runCatching { if (title.kind == "episode") providerEpisodeCopies(title) else providerCopies(title) }
                    .onFailure { unavailable = true }.getOrDefault(emptyList())
                // Keep server progress for a title that was opened there. An independent playlist title stays local.
                val linked = if (report == null) null else Jellyfin.Report(server, id,
                    versions?.list?.firstOrNull()?.id ?: id, versions?.playSession.orEmpty())
                addPlaylists(backups, linked)
            } else if (series != null && current.season > 0 && current.episode > 0) {
                val episodes = playlistEpisodes(series).filter { it.season == current.season && it.episode == current.episode }
                addPlaylists(episodes, null)
            }
            publish(true)
        }
    }

    /** Switching is explicit. A failed switch must not silently walk the old title’s startup chain. */
    internal fun selectCopy(current: OnDemand, copy: PlaybackCopy, alternatives: List<PlaybackCopy>) {
        val item = copy.item
        val linked = copy.report
        if (linked == null) Jellyfin.forgetReport(item.url)
        else Jellyfin.remember(item.url, linked, if (Jellyfin.native(item.id) != null) copy.quality else "")
        val rest = alternatives.filter { it.item.url != item.url && it.report?.item == linked?.item }
        fallbacks = if (linked != null && Jellyfin.native(item.id) != null) {
            rest.forEach { alt -> alt.report?.let { Jellyfin.remember(alt.item.url, it, alt.quality) } }
            item.id to rest.map { it.item }
        } else "" to emptyList()
        if (item.kind == "episode") {
            val at = SeriesCopies.placeOf(playingEpisodes, current) { Jellyfin.native(it.id) != null }
            if (at >= 0) playingEpisodes = playingEpisodes.toMutableList().apply { set(at, item) }
        }
    }

    /** The server title playing and what to try, in order, when its version will not play (see [fallbackFor]). */
    @Volatile private var fallbacks: Pair<String, List<OnDemand>> = "" to emptyList()
    /**
     * The next copy of a server title to try after [failed] would not play: the server's other versions this TV can
     * decode, then the playlists' copies. Null once every one has been tried.
     */
    fun fallbackFor(failed: OnDemand): OnDemand? {
        val (title, chain) = fallbacks
        if (chain.isEmpty()) return null
        val server = Jellyfin.native(failed.id) != null && failed.id == title
        val backup = !server && chain.any { it.url == failed.url }
        if (!server && !backup) return null
        val at = chain.indexOfFirst { it.url == failed.url }
        val next = chain.getOrNull(at + 1) ?: return null
        fallbacks = title to chain.drop(at + 1)
        return next
    }
    /** The same movie on the enabled playlists' saved catalogs, best first for this TV. Off the UI thread. */
    private fun providerCopies(item: OnDemand): List<OnDemand> {
        if (item.kind != "movie") return emptyList()
        backupsFor[item.id]?.let { return it }
        // The playlists match a movie by its IMDb/TMDB id, or by its cleaned-up name and year (see [MovieVersions.work]).
        val probe = item.copy(id = "movie:0")
        val enabled = playlists().filter { it.enabled }.associateBy { it.id }
        val confirmed = confirmedCopies[item.id].orEmpty().filter { it.playlistId in enabled }
        val serverMatches by lazy {
            jellyfin()?.let { server -> runCatching { Jellyfin.search(server, item.title) }.getOrNull() }
                ?.takeIf { results -> results.size < 40 && results.any { it.id == item.id } }?.let(SearchTitles::Matches)
        }
        val found = enabled.values.filter { it.kind == "xtream" }.flatMap { playlist ->
            runCatching {
                repository.cached(playlist, "movie")
                repository.sameMovie(playlist, probe, includeUndated = true).filter { copy ->
                    SearchTitles.sameId(item, copy) || MovieVersions.work(probe) == MovieVersions.work(copy) ||
                        confirmed.any { it.playlistId == playlist.id && it.id == copy.id } || serverMatches?.owner(copy)?.id == item.id
                }.map { it.copy(playlistId = playlist.id) }
            }.getOrDefault(emptyList())
        }
        return MovieVersions.order((found + confirmed).distinctBy { it.playlistId to it.id }, DolbyVision.supported(panel.context)).also { backupsFor[item.id] = it; if (backupsFor.size > 100) backupsFor.keys.firstOrNull()?.let(backupsFor::remove) }
    }
    /**
     * A server episode's copies on the playlists: the same show (by name, years within one) and the same season and episode.
     * Asks each playlist for the show's episodes, so it runs off the UI thread and never before a server episode starts.
     */
    private fun providerEpisodeCopies(item: OnDemand): List<OnDemand> {
        if (item.kind != "episode") return emptyList()
        backupsFor[item.id]?.let { return it }
        val name = Jellyfin.knownSeriesName(item) ?: return emptyList()
        if (item.season <= 0 || item.episode <= 0) return emptyList()
        val show = jellyfin()?.let { server -> runCatching { Jellyfin.item(server, item.seriesId) }.getOrNull() } ?: OnDemand(item.seriesId, name, "", kind = "series")
        var unanswered = false
        val found = playlists().filter { it.enabled && it.kind == "xtream" }.flatMap { playlist ->
            val shows = (confirmedCopies[show.id].orEmpty().filter { it.playlistId == playlist.id } + runCatching { repository.cached(playlist, "series"); repository.sameSeries(playlist, show) }.getOrDefault(emptyList())).distinctBy { it.id }
            shows.take(3).mapNotNull { series ->
                runCatching { SeriesCopies.episodeAt(VodCatalog.episodes(playlist, series), item.season, item.episode) }
                    .onFailure { unanswered = true }.getOrNull()?.copy(playlistId = playlist.id)
            }
        }.distinctBy { it.url }.take(6)
        // A playlist that did not answer may have it next time; one that answered without it will not.
        if (found.isNotEmpty() || !unanswered) { backupsFor[item.id] = found; if (backupsFor.size > 100) backupsFor.keys.firstOrNull()?.let(backupsFor::remove) }
        return found
    }
    /** Looks for a server episode's playlist copies while it plays and adds them to what to try if it will not play. */
    private fun keepBackups(id: String, copies: List<OnDemand>) {
        backupsFor[id] = copies
        if (backupsFor.size > 100) backupsFor.keys.firstOrNull { it != id }?.let(backupsFor::remove)
    }

    private fun findEpisodeBackups(server: Source, item: OnDemand, versions: Jellyfin.Versions) {
        if (item.kind != "episode" || backupsFor.containsKey(item.id)) return
        worker.submit {
            val copies = runCatching { providerEpisodeCopies(item) }.getOrDefault(emptyList())
            if (copies.isEmpty() || destroyed) return@submit
            reportBackups(server, item, versions, copies)
            Diagnostics.library("${server.name} episode · ${counted(copies.size, "playlist copy", "playlist copies")} as backup")
            handler.post {
                val (title, chain) = fallbacks
                if (title == item.id) fallbacks = title to (chain + copies.filter { copy -> chain.none { it.url == copy.url } })
            }
        }
    }
    /** Plays a playlist's copy of a server title from where the server says it was left. */
    private fun playBackup(item: OnDemand, copy: OnDemand, fromStart: Boolean = false, copies: List<OnDemand> = backupsFor[item.id].orEmpty(), episodes: List<OnDemand> = emptyList()) {
        task?.cancel(true); ++epoch
        fallbacks = item.id to (copies.takeIf { list -> list.any { it.url == copy.url } } ?: listOf(copy)).dropWhile { it.url != copy.url }
        jellyfin()?.let { server -> reportBackups(server, item, synchronized(jellyfinVersions) { jellyfinVersions["${server.id}:${item.id}"] }, listOf(copy) + copies) }
        Diagnostics.library("Playing playlist copy of a server title")
        // An episode keeps its series' server episodes, so Next continues from the copy (see [next]).
        playingEpisodes = nextEpisodes(episodes.ifEmpty { episodeList }, item)
        panel.hideKeyboard(); panel.pauseImages(); panel.visibility = View.GONE
        play(copy, if (fromBeginning || fromStart) 0L else Jellyfin.resumeAt(item.id))
    }
    /** A playlist's copy of a server title reports to the server like its own versions, so Continue watching stays in one place. */
    private fun reportBackups(server: Source, item: OnDemand, versions: Jellyfin.Versions?, copies: List<OnDemand>) {
        val native = Jellyfin.native(item.id) ?: return
        val report = Jellyfin.Report(server, native, versions?.list?.firstOrNull()?.id ?: native, versions?.playSession.orEmpty())
        copies.forEach { Jellyfin.remember(it.url, report) }
    }
    /** [fresh]: ask the server again unless it answered within [reuseMs] (Play right after the details page asked). */
    private fun jellyfinVersionsOf(server: Source, item: OnDemand, fresh: Boolean, reuseMs: Long = VERSIONS_REUSE_MS, now: Long = android.os.SystemClock.elapsedRealtime()): Jellyfin.Versions {
        val key = "${server.id}:${item.id}"
        synchronized(jellyfinVersions) {
            val known = jellyfinVersions[key]
            if (known != null && (!fresh || now - (jellyfinVersionsAt[key] ?: Long.MIN_VALUE / 2) < reuseMs)) return known
        }
        val found = Jellyfin.versions(server, item)
        synchronized(jellyfinVersions) {
            jellyfinVersions[key] = found; jellyfinVersionsAt[key] = now
            while (jellyfinVersions.size > 30) jellyfinVersions.keys.first().let { jellyfinVersions.remove(it); jellyfinVersionsAt.remove(it) }
        }
        return found
    }
    /** Plays [version], or the first one this TV can decode, at the server's resume point unless [fromStart]. */
    private fun jellyfinPlay(server: Source, item: OnDemand, version: Jellyfin.Version?, fromStart: Boolean = false) {
        task?.cancel(true); val token = ++epoch
        val episodes = episodeList
        if (opened) panel.confirmation("Starting ${item.title}…")
        worker.submit {
            if (destroyed) return@submit
            val result = runCatching {
                val versions = jellyfinVersionsOf(server, item, fresh = version == null)
                val playable = versionMemory.server(server, item, Jellyfin.playable(versions.list, ::decodes, DolbyVision.supported(panel.context)))
                val chosen = version ?: playable.firstOrNull() ?: throw NothingPlayable()
                val native = Jellyfin.native(item.id).orEmpty()
                fun rememberVersion(copy: Jellyfin.Version) {
                    val report = Jellyfin.Report(server, native, copy.id, versions.playSession, copy.manifestMimeType)
                    Jellyfin.remember(copy.url, report, copy.label)
                }
                // If this version will not play, the others follow in the server's order, then the playlists' copies.
                val alternatives = playable.filter { it.id != chosen.id && it.url != chosen.url }.distinctBy { it.url }
                alternatives.forEach(::rememberVersion)
                rememberVersion(chosen)
                val rest = alternatives.map { item.copy(url = it.url, playlistId = server.id) }
                val backups = versionMemory.playlists(backupsFor[item.id] ?: runCatching { providerCopies(item) }.getOrDefault(emptyList()), DolbyVision.supported(panel.context))
                fallbacks = item.id to (rest + backups); reportBackups(server, item, versions, backups)
                findEpisodeBackups(server, item, versions)
                // An episode started from a row (Continue watching, Next up) learns its series' episodes, so Next works.
                val list = if (item.kind != "episode" || episodes.any { it.id == item.id }) episodes
                    else runCatching { Jellyfin.episodes(server, Jellyfin.seriesOf(item, server)) }.getOrDefault(emptyList())
                Triple(chosen, list, if (fromStart || fromBeginning) 0L else Jellyfin.resumeAt(item.id))
            }
            // The server could not be asked, or has nothing this TV plays: a playlist's copy plays instead, when there is one.
            val rescue = result.exceptionOrNull()?.takeIf { version == null && it !is InterruptedException && it !is java.io.InterruptedIOException }?.let {
                val copies = runCatching { backupsFor[item.id] ?: if (item.kind == "episode") providerEpisodeCopies(item) else providerCopies(item) }.getOrDefault(emptyList())
                val list = if (item.kind != "episode" || episodes.any { it.id == item.id }) episodes
                    else runCatching { Jellyfin.episodes(server, Jellyfin.seriesOf(item, server)) }.getOrDefault(emptyList())
                copies.takeIf { it.isNotEmpty() }?.let { it to list }
            }
            handler.post {
                if (destroyed || token != epoch) return@post
                if (rescue != null) {
                    val (copies, list) = rescue
                    Diagnostics.library("${server.name} could not play it · playing a playlist copy")
                    android.widget.Toast.makeText(activity, "${server.name} has no version that plays here · playing ${resolveSource(copies.first().playlistId)?.name ?: "your playlist"}'s copy", android.widget.Toast.LENGTH_LONG).show()
                    playBackup(item, copies.first(), fromStart, copies, list); return@post
                }
                result.onSuccess { (chosen, list, position) ->
                    if (version == null) {
                        val copies = fallbacks.second.filter { Jellyfin.native(it.id) == null }
                        if (versionMemory.preferPlaylist(server, item, chosen, copies.firstOrNull(), DolbyVision.supported(panel.context))) {
                            playBackup(item, copies.first(), fromStart, copies, list)
                            return@onSuccess
                        }
                    }
                    playingEpisodes = nextEpisodes(list, item)
                    if (item.kind == "episode" && episodeList.isEmpty()) episodeList = list
                    Diagnostics.library("Playing ${server.name} version · ${chosen.label}")
                    panel.hideKeyboard(); panel.pauseImages(); panel.visibility = View.GONE
                    play(item.copy(url = chosen.url, playlistId = server.id), position)
                }.onFailure { failure ->
                    val message = if (failure is NothingPlayable) "No version of this title can play on this TV." else "Could not start · ${SourceErrors.message(failure)}"
                    if (opened) panel.page(item.title, message, false) else android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    private fun jellyfinBack() {
        val server = jellyfin()
        when {
            server == null -> open("movie")
            detailItem != null -> { detailItem = null; panel.browse(); if (parentSeries != null) jellyfinEpisodes(server, parentSeries!!) else jellyfinBackToList(server) }
            parentSeries != null -> { parentSeries = null; episodeList = emptyList(); panel.seriesArtwork(null); jellyfinBackToList(server) }
            else -> { jellyfinLibrary = null; jellyfinHome(focus = true) }
        }
    }
    /** A server was added or removed: nothing from the previous one may show. */
    fun jellyfinChanged() {
        stopDirectory(); directory = null; directoryOrigin = null; browseFilter = null; backupsFor.clear(); confirmedCopies.clear()
        nextEpisodes = emptyMap(); shelfListings.clear()
        serverShown = false; ++jellyfinHomeToken; jellyfinShelves.clear(); jellyfinLibraries = emptyList(); jellyfinLibrary = null; synchronized(jellyfinVersions) { jellyfinVersions.clear(); jellyfinVersionsAt.clear() }
        jellyfinTvRows = emptyMap(); ++calendarToken; calendarFor = ""; calendarSeries.clear(); calendarLoaded.clear(); hideCalendar(); calendar.clearEntries(); fromCalendar = null
        if (kind == Jellyfin.KIND) { kind = "home"; parentSeries = null; detailItem = null; episodeList = emptyList() }
    }
    private fun jellyfinBackToList(server: Source) { directoryOrigin?.let { restoreDirectory(it); return }; val library = jellyfinLibrary; if (library != null) jellyfinGrid(server, library) else jellyfinHome(focus = true) }
    private fun jellyfinRefresh() {
        val server = jellyfin() ?: return open("movie")
        val series = parentSeries; val library = jellyfinLibrary
        when {
            detailItem != null -> jellyfinDetails(server, detailItem!!)
            series != null -> jellyfinEpisodes(server, series)
            library != null -> jellyfinGrid(server, library, force = true)
            else -> { shelfListings.clear(); jellyfinShelves.clear(); jellyfinLibraries = emptyList(); jellyfinHome(focus = true) }
        }
    }
    /** Back from a server title returns to its series (with fresh resume points) or the server's rows. */
    private fun jellyfinReopen(item: OnDemand) {
        val server = jellyfin() ?: return
        dismissForReopen()
        panel.archiveMode(false); panel.selectTab(Jellyfin.KIND); panel.resumeImages(); panel.visibility = View.VISIBLE; kind = Jellyfin.KIND
        val series = parentSeries?.takeIf { item.kind == "episode" && it.id == item.seriesId } ?: if (item.kind == "episode") Jellyfin.seriesOf(item, server) else null
        if (series != null) { jellyfinShelves.remove(JF_CONTINUE); jellyfinShelves.remove(JF_NEXT); jellyfinEpisodes(server, series) }
        else { jellyfinShelves.remove(JF_CONTINUE); jellyfinHome(focus = true) }
    }
    private fun dismissForReopen() { task?.cancel(true); ++epoch; detailItem = null; leaveSearchEntry(); panel.browse() }
    /** Whether this TV has a decoder for a video type (see [Jellyfin.playable]). */
    private fun decodes(mime: String): Boolean = decoderTypes.isEmpty() || decoderTypes.contains(mime.lowercase())
    private class NothingPlayable : Exception()
    private val decoderTypes: Set<String> by lazy {
        runCatching { android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }.flatMap { it.supportedTypes.map(String::lowercase) }.toSet() }.getOrDefault(emptySet())
    }
    private fun showItems(items: List<OnDemand>, title: String, detail: String, busy: Boolean) {
        panel.page(title, detail, busy)
        val episodes = items.firstOrNull()?.kind == "episode"
        // A series opens on one season — the first with an unwatched episode — instead of every episode in one list.
        val season = if (episodes) (items.firstOrNull { it.id !in favoriteState.watched } ?: items.first()).category else null
        panel.submit(items.map(::browserRow), items.associate { it.id to it.category }, reset = false, posters = !episodes, initialGroup = season, allTitle = if (episodes) "All seasons" else "All")
    }
    private fun select(item: OnDemand) {
        if (Jellyfin.native(item.id) != null) { jellyfinSelect(item); return }
        val selected = selectedSource() ?: return
        pageTask?.cancel(true); ++pageEpoch; panel.stopCatalog()
        if (item.kind == "series") { episodes(selected, item); return }
        if (item.kind == "movie") { openDetails(selected, item); return }
        playSelected(item)
    }
    private fun playSelected(item: OnDemand, fromStart: Boolean = false) {
        favoriteTask?.cancel(true); ++favoriteEpoch; checkingFavorites = false
        val selected = selectedSource() ?: return
        task?.cancel(true); val token = ++epoch
        // Starting an episode follows its series for Up next, without touching the Watchlist.
        if (item.kind == "episode") (parentSeries?.takeIf { it.id == item.seriesId } ?: upNextSeries[item.seriesId])?.let { series ->
            disk.execute { runCatching { store.editFollowedSeries(selected) { it.follow(series) } } }; upNextChecked = 0L
        }
        // A movie's copy on another playlist (see [openDetails]) plays from that playlist.
        val owner = item.playlistId.takeIf { it.isNotBlank() && it != selected.id && item.kind == "movie" }?.let(resolveSource) ?: selected
        positions.execute {
            val position = if (fromBeginning || fromStart) 0L else runCatching { store.watchProgress(owner).firstOrNull { it.item.id == item.id }?.position ?: 0L }.getOrDefault(0L)
            ui(token) { playingEpisodes = if (item.kind == "episode") episodeList.filter { it.seriesId == item.seriesId }.map { it.copy(playlistId = selected.id) } else emptyList(); panel.hideKeyboard(); panel.pauseImages(); panel.visibility = View.GONE; play(item.copy(playlistId = owner.id), position) }
        }
    }
    /** Each opened movie's versions, best first for this TV, and the one Play starts (see [MovieVersions]). */
    private val versionChoices = mutableMapOf<String, Pair<List<OnDemand>, OnDemand?>>()
    /** Where each opened playlist movie was left on this TV (the version Play starts), for its page's Resume. */
    private val detailResume = mutableMapOf<String, Long>()
    private fun openDetails(selected: Source, item: OnDemand) {
        val key = "${selected.id}:${item.id}"; detailItem = details[key] ?: item
        // Worked out on every visit: the version watched since may now be the one to resume.
        versionChoices.remove(key)
        fun render(value: OnDemand, busy: Boolean) {
            detailItem = value
            val (versions, preferred) = versionChoices[key] ?: (emptyList<OnDemand>() to null)
            val names = MovieVersions.names(versions) { copy -> copy.playlistId.takeIf { it.isNotBlank() && it != selected.id }?.let { id -> resolveSource(id)?.name ?: "another playlist" } }
            panel.detail(value, button, { playSelected(preferred ?: detailItem ?: value) }, busy,
                versions.mapIndexed { index, version -> names[index] to { playSelected(version) } }, preferred?.let { names.getOrNull(versions.indexOf(it)) }.orEmpty(),
                resume = detailResume[key] ?: 0L, startOver = { playSelected(preferred ?: detailItem ?: value, fromStart = true) },
                versionSources = versions.map { copy -> val owner = resolveSource(copy.playlistId) ?: selected; owner.id to owner.name })
            presentFavorites()
        }
        render(detailItem!!, details[key] == null)
        request { token ->
            run {
                val own = runCatching { repository.versions(selected, item) }.getOrDefault(listOf(item))
                // The same movie on the other enabled playlists, after this playlist's own versions.
                val elsewhere = if (item.kind != "movie") emptyList() else playlists().filter { it.enabled && it.kind == "xtream" && it.id != selected.id }
                    .flatMap { other -> runCatching { repository.sameMovie(other, item) }.getOrDefault(emptyList()) }
                val found = (own + elsewhere + searchCopies.filter { it.kind == "movie" }).distinctBy { it.playlistId.ifBlank { selected.id } to it.id }
                val choice = if (found.size < 2) emptyList<OnDemand>() to null else {
                    val dolby = DolbyVision.supported(panel.context)
                    val ordered = versionMemory.playlists(found, dolby, selected.id)
                    // Playlist IDs are local. A different provider can reuse this same movie number.
                    val recent = ordered.map { it.playlistId.ifBlank { selected.id } }.distinct().flatMap { id ->
                        val owner = resolveSource(id) ?: return@flatMap emptyList()
                        runCatching { store.watchProgress(owner) }.getOrDefault(emptyList()).map { (id to it.item.id) to it.updated }
                    }.toMap()
                    val resume = ordered.filter { copy ->
                        (dolby || !MovieVersions.label(copy.title).dolbyVision) &&
                            versionMemory.outcome(VersionMemory.key(copy.playlistId.ifBlank { selected.id }, copy.id)) >= 0
                    }.maxByOrNull { recent[it.playlistId.ifBlank { selected.id } to it.id] ?: 0L }
                    ordered to (resume ?: ordered.first())
                }
                val starts = choice.second ?: item
                val owner = starts.playlistId.takeIf { it.isNotBlank() && it != selected.id }?.let(resolveSource) ?: selected
                val resume = runCatching { store.watchProgress(owner).firstOrNull { it.item.id == starts.id }?.position ?: 0L }.getOrDefault(0L)
                if (found.size > 1) Diagnostics.library("${found.size} versions · Play starts ${choice.second?.let { MovieVersions.label(it.title).text }}")
                ui(token) { versionChoices[key] = choice; detailResume[key] = resume; while (versionChoices.size > 50) versionChoices.remove(versionChoices.keys.first()); while (detailResume.size > 50) detailResume.remove(detailResume.keys.first()); render(detailItem ?: item, details[key] == null) }
            }
            if (details[key] != null) return@request
            val began = Timings.now()
            val provider = runCatching { VodCatalog.details(selected, item) }.getOrDefault(item)
            Timings.since("Movie details", began)
            ui(token) { details[key] = provider; while (details.size > 200) details.remove(details.keys.first()); render(provider, false) }
        }
    }
    private fun closeDetails() {
        task?.cancel(true); ++epoch
        // A server title's page returns to its library, its series' episodes or Home (jellyfinBack clears the page).
        if (kind == Jellyfin.KIND) { jellyfinBack(); return }
        directoryOrigin?.let { restoreDirectory(it); return }
        detailItem = null; panel.browse()
        val selected = selectedSource() ?: return
        when {
            kind == "favorites" -> { displayFavorites(); panel.favoriteTitle(null, false) }
            kind == "continue" -> continueWatching(selected)
            kind == "upnext" -> upNext(selected)
            selected.kind == "xtream" -> catalog(selected, kind, false, focus = true)
            else -> open(kind)
        }
    }
    private fun episodes(selected: Source, series: OnDemand, force: Boolean = false) {
        if (parentSeries?.id != series.id) episodeList = emptyList()
        detailItem = null; parentSeries = series
        presentFavorites(); offerSources(selected, series)
        val cacheKey = "${selected.id}:${series.id}"
        val cached = episodeCache[cacheKey]
        if (cached != null) {
            if (startRequestedEpisode(cached)) return
            episodeList = cached; showItems(cached, "Series", "${counted(cached.size, "episode")} · Back returns to Series", force); panel.seriesArtwork(series, seriesSpots[cacheKey]); presentFavorites()
            if (!force) { panel.focusRows(); return }
        } else { panel.submit(emptyList()); panel.page(series.title, "Loading seasons and episodes…", true); panel.focusSources() }
        val began = Timings.now()
        request { token -> runCatching { VodCatalog.seriesInfo(selected, series).also { Timings.since("Series info", began) } }.onSuccess { (info, entries) -> ui(token) {
            seriesSpots[cacheKey] = spotlight(info.copy(category = series.category))
            while (seriesSpots.size > 200) seriesSpots.remove(seriesSpots.keys.first())
            if (entries.size <= 2000) { episodeCache[cacheKey] = entries; while (episodeCache.size > 5) episodeCache.remove(episodeCache.keys.first()) } else episodeCache.remove(cacheKey)
            if (startRequestedEpisode(entries)) return@ui
            episodeList = entries; showItems(entries, "Series", "${counted(entries.size, "episode")} · Back returns to Series", false); panel.seriesArtwork(series, seriesSpots[cacheKey]); presentFavorites(); if (!force) panel.focusEpisodes()
            if (favoriteState.contains(series.id)) editFavorites(selected) { it.update(series, entries, System.currentTimeMillis()) }
        } }.onFailure { ui(token) { panel.page(series.title, "${if (cached != null) "Using saved episodes · " else "Episodes unavailable · "}${SourceErrors.message(it)} · Refresh to retry.", false); if (!force) panel.focusEpisodes() } } }
    }
    private fun offerSources(selected: Source, series: OnDemand) {
        fun same(copy: OnDemand) = copy.id == series.id && (copy.playlistId.isBlank() || copy.playlistId == selected.id)
        val copies = searchCopies.takeIf { it.size > 1 && it.any(::same) }.orEmpty()
        val names = SeriesCopies.names(copies) { copy -> resolveSource(copy.playlistId)?.name ?: "Playlist" }
        panel.sources(copies.mapIndexed { i, copy -> names[i] to { if (!same(copy)) openSearchResult(copy, fromSearch = true, copies = copies) } }, copies.indexOfFirst(::same))
    }
    private var upNextRows: List<BrowserRow>? = null
    /** Up next or Home, when an episode was started from Up next's rows: stopping it returns there. */
    private var returnTo: String? = null
    private var upNextFor = ""
    private var upNextChecked = 0L
    private val upNextSeries = mutableMapOf<String, OnDemand>()
    /**
     * One row per followed series (Watchlist series and series you have started): resume, next or newly
     * released episode. Provider episode lists are re-checked at most every 15 minutes, bounded in count and time.
     */
    private fun upNext(selected: Source, force: Boolean = false) {
        upNextOwner(selected)
        val cached = upNextRows
        panel.page("Up next", if (cached == null) "Checking your series for new episodes…" else upNextSummary(cached.size), true)
        panel.submit(cached.orEmpty(), reset = true); panel.focusRows()
        if (!force && cached != null && upNextFresh()) { panel.page("Up next", upNextSummary(cached.size), false); return }
        val known = episodeCache.toMap()
        request { token ->
            val result = upNextWork(selected, known) ?: return@request
            ui(token) {
                val rows = upNextApply(selected, result)
                panel.page("Up next", upNextSummary(rows.size, result.picks.count { it.fresh }), false)
                panel.submit(rows, reset = false); panel.focusRows()
            }
        }
    }
    private fun upNextOwner(selected: Source) { val owner = "${selected.id}:${selected.providerKey()}"; if (upNextFor != owner) { upNextFor = owner; upNextRows = null; upNextChecked = 0L } }
    private fun upNextFresh() = System.currentTimeMillis() - upNextChecked in 0 until 15 * 60000L
    private class UpNextResult(val loaded: Map<String, List<OnDemand>>, val tracked: List<LibraryFavorites.Entry>, val favorites: LibraryFavorites, val picks: List<UpNext.Pick>)
    /** The next episode of every followed or saved series, recording each series' episodes so later checks can tell which are new. Off the UI thread. */
    private fun upNextWork(selected: Source, known: Map<String, List<OnDemand>>): UpNextResult? {
        val now = System.currentTimeMillis()
        val favorites = runCatching { store.libraryFavorites(selected) }.getOrDefault(LibraryFavorites())
        val followed = runCatching { store.followedSeries(selected) }.getOrDefault(LibraryFavorites())
        val progress = runCatching { store.watchProgress(selected) }.getOrDefault(emptyList())
        val tracked = (followed.entries + favorites.entries.filter { it.item.kind == "series" }).distinctBy { it.item.id }.take(40)
        val deadline = System.nanoTime() + 25_000_000_000L
        val loaded = linkedMapOf<String, List<OnDemand>>(); val picks = mutableListOf<UpNext.Pick>()
        var followState = followed; var favoriteSaved = favorites
        for (entry in tracked) {
            if (Thread.currentThread().isInterrupted) return null
            val key = "${selected.id}:${entry.item.id}"
            val episodes = known[key] ?: if (System.nanoTime() < deadline) runCatching { VodCatalog.episodes(selected, entry.item, 4000) }.getOrNull() else null
            if (episodes == null) continue
            loaded[key] = episodes
            if (followState.contains(entry.item.id)) followState = runCatching { store.editFollowedSeries(selected) { it.update(entry.item, episodes, now) } }.getOrDefault(followState)
            if (favoriteSaved.contains(entry.item.id)) favoriteSaved = runCatching { store.editLibraryFavorites(selected) { it.update(entry.item, episodes, now) } }.getOrDefault(favoriteSaved)
            val added = (followState.entries + favoriteSaved.entries).filter { it.item.id == entry.item.id }.flatMap { it.added }.toSet()
            UpNext.pick(entry.item, episodes, favoriteSaved.watched, progress, added)?.let(picks::add)
        }
        return UpNextResult(loaded, tracked, favoriteSaved, UpNext.order(picks))
    }
    /** Keeps what [upNextWork] found and turns it into rows; an episode played from them returns to the page it was started from. Main thread. */
    private fun upNextApply(selected: Source, result: UpNextResult): List<BrowserRow> {
        result.loaded.forEach { (key, value) -> episodeCache[key] = value }; while (episodeCache.size > 64) episodeCache.remove(episodeCache.keys.first())
        result.tracked.forEach { upNextSeries[it.item.id] = it.item }
        favoriteState = result.favorites; presentFavorites()
        val rows = result.picks.map { pick ->
            val episodes = result.loaded["${selected.id}:${pick.series.id}"].orEmpty()
            BrowserRow(pick.episode.id, pick.series.title, pick.label, poster = pick.series.poster.ifBlank { pick.episode.poster }, description = pick.episode.title,
                backdrop = pick.episode.backdrop.ifBlank { pick.series.backdrop },
                watchCard = WatchCard(pick.label + "  ·  " + pick.episode.title)) {
                parentSeries = pick.series; episodeList = episodes; returnTo = kind; playSelected(pick.episode)
            }
        }
        upNextRows = rows; upNextChecked = System.currentTimeMillis()
        return rows
    }
    private var homeEpoch = 0
    /** Set while Library reopens where it was ([resume]) rather than because Home was chosen. */
    private var homeFallback = false
    /** Library went to Movies because Home was empty: the next visit tries Home again (something may have been watched since). */
    /**
     * Home without a media server: the lists this TV keeps for the playlist (Continue watching, Up next, Watchlist), then the
     * newest titles when the catalogs are already in memory. Up next fills in when its episodes have been checked.
     */
    private fun tvHome(selected: Source, focus: Boolean) {
        val fallback = homeFallback; homeFallback = false
        kind = "home"; parentSeries = null; detailItem = null
        upNextOwner(selected)
        val token = ++homeEpoch; val key = "home:${selected.id}"
        val upNext = upNextRows; val stale = upNext == null || !upNextFresh()
        val recent = listOf("movie" to "Recently added movies", "series" to "Recently added series").mapNotNull { (mode, title) ->
            homes["${selected.id}:$mode"]?.data?.get(HOME_RECENT)?.takeIf { it.rows.isNotEmpty() }?.let { HOME_RECENT + mode to (title to it) } }.toMap()
        fun upNextData(rows: List<BrowserRow>?, busy: Boolean) = CatalogShelves.Data(rows.orEmpty().take(HOME_PERSONAL), rows?.size ?: 0, busy = busy)
        fun show(personal: Map<String, Pair<String, CatalogShelves.Data>>, upNextNow: CatalogShelves.Data?) {
            val rows = linkedMapOf<String, Pair<String, CatalogShelves.Data>>()
            personal[HOME_CONTINUE]?.let { rows[HOME_CONTINUE] = it }
            upNextNow?.takeIf { it.busy || it.rows.isNotEmpty() }?.let { rows[HOME_UPNEXT] = "Up next" to it }
            personal[HOME_WATCHLIST]?.let { rows[HOME_WATCHLIST] = it }
            rows.putAll(recent)
            // Opening Library with nothing watched or saved yet goes straight to Movies; choosing Home explains what will fill it.
            if (rows.isEmpty() && fallback) { open("movie", focusContent = focus); return }
            if (rows.isEmpty()) { panel.page("Home", "", false); panel.submit(emptyList(), nothing = HOME_EMPTY); return }
            panel.page("Home", "${selected.name} · saved on this TV", false)
            panel.showShelves(key, rows.mapValues { it.value.first }, {}, {}, { id -> openHomeRow(id) }, {}, focus, initial = rows.mapValues { it.value.second }, rail = emptyMap())
        }
        panel.page("Home", "Loading…", true)
        request { request ->
            val personal = personalShelves(selected, null, seeAll = true)
            ui(request) { if (token == homeEpoch && kind == "home") show(personal, if (stale) upNextData(upNext, busy = true) else upNextData(upNext, busy = false)) }
            if (!stale) return@request
            // Up next reads each saved series' episodes: on its own thread, so Home's rows never wait for it.
            val known = episodeCache.toMap()
            favoriteWorker.submit {
                val result = runCatching { upNextWork(selected, known) }.getOrNull()
                handler.post {
                    if (destroyed || result == null) return@post
                    val rows = upNextApply(selected, result)
                    if (opened && token == homeEpoch && kind == "home" && panel.shelfCatalog == key) {
                        if (rows.isEmpty()) show(personal, null) else panel.shelf(HOME_UPNEXT, upNextData(rows, busy = false))
                    }
                }
            }
        }
    }
    /** A list row on Home opens that list's own page; Back from it returns to Home. */
    private fun openHomeRow(id: String) {
        when {
            id == HOME_CONTINUE -> open("continue", focusContent = true); id == HOME_UPNEXT -> open("upnext", focusContent = true)
            id == HOME_WATCHLIST -> open("favorites", focusContent = true)
            id.startsWith(HOME_RECENT) -> open(id.removePrefix(HOME_RECENT), focusContent = true)
        }
    }
    private fun upNextSummary(count: Int, fresh: Int = upNextRows.orEmpty().count { it.detail.startsWith("New") }) =
        if (count == 0) "Nothing new yet. Series you start or add to your Watchlist appear here with their next episode."
        else "${counted(count, "series", "series")} to continue" + if (fresh > 0) " · $fresh with new episodes" else ""
    private fun continueWatching(selected: Source) {
        panel.submit(emptyList()); panel.page("Continue watching", "Loading saved positions…", true)
        request { token ->
            val entries = runCatching { store.watchProgress(selected).sortedByDescending { it.updated } }.getOrDefault(emptyList())
            val series = runCatching { (store.followedSeries(selected).entries + store.libraryFavorites(selected).entries).map { it.item }.filter { it.kind == "series" }.associateBy { it.id } }.getOrDefault(emptyMap())
            ui(token) {
                panel.page("Continue watching", "Saved on this TV for ${selected.name}. Finished titles disappear automatically.", false)
                panel.submit(entries.map { continueRow(selected, it, series) }); panel.focusRows()
            }
        }
    }
    private fun catchupChannels() {
        task?.cancel(true); ++epoch; parentSeries = null; archive = null
        panel.favoriteTitle(null, false); panel.archiveMode(true)
        val channels = Catchup.channels(guide())
        panel.page("Catch-up", if (channels.isEmpty()) "This playlist has no advertised archives. Refresh the playlist if archive support was recently added." else "${channels.size} catch-up channels in your playlist · Choose a channel to browse its provider archive.", false)
        panel.submit(channels.map { channel -> BrowserRow(channel.id, channel.name, "${channel.catchupDays} days · ${channel.group}") { openCatchup(channel) } }, channels.associate { it.id to it.group }, posters = false); panel.focusRows()
    }
    fun openCatchup(channel: Channel, direct: Boolean = false) {
        leaveHistory()
        selectPlaylist(sourceFor(channel))
        directCatchup = direct
        detailItem = null; panel.favoriteTitle(null, false); panel.archiveMode(true)
        pageTask?.cancel(true); ++pageEpoch; activeCatalog = ""; panel.stopCatalog()
        panel.selectTab("catchup"); panel.seriesArtwork(null)
        kind = "catchup"; archive = channel; parentSeries = null; panel.resumeImages(); panel.visibility = View.VISIBLE
        task?.cancel(true); ++epoch
        val selected = selectedSource() ?: return
        fun show(entries: List<Programme>, message: String, busy: Boolean) {
            val now = System.currentTimeMillis()
            val items = entries.asSequence().filter { Catchup.available(channel, it, now) }.sortedByDescending { it.start }.mapNotNull { programme ->
                Catchup.url(channel, programme, selected.allowHttp, now)?.let { url ->
                    programme to OnDemand("catchup:${channel.id}:${programme.start}", programme.title, channel.name, url, "catchup", programme.description)
                }
            }.toList()
            panel.page("Catch-up · ${channel.name}", message, busy)
            panel.submit(items.map { (programme, item) -> BrowserRow(item.id, item.title, "${GuideClock.dayTime(programme.start)}–${GuideClock.time(programme.end)}") { select(item) } }, items.associate { (programme, item) -> item.id to java.time.Instant.ofEpochMilli(programme.start).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString() }, posters = false)
        }
        val cached = guide().programmes[guide().key(channel)].orEmpty()
        show(cached, if (selected.kind == "xtream") "Loading provider archive…" else "Archive availability depends on the provider and XMLTV history.", selected.kind == "xtream"); panel.focusRows()
        if (selected.kind != "xtream") return
        request { token -> runCatching { Catchup.load(selected, channel) }.onSuccess { entries -> ui(token) { archiveLoaded?.invoke(selected, channel, entries); show(GuideHistory.merge(cached, entries, channel.catchupDays, System.currentTimeMillis()), "${channel.catchupDays}-day provider archive · Back returns to channels", false); panel.focusRows() } }
            .onFailure { failure -> ui(token) { show(cached, "Using saved guide · ${SourceErrors.message(failure)} · Refresh to retry.", false) } } }
    }
    /**
     * Hold Left while watching: this channel's programmes from the last few days through what is next. OK plays a programme
     * marked Catch-up, returns to live from the one on now, and says why for the others. The channels of [section] (what the
     * viewer was browsing) stand beside it, as in the guide: the one under the cursor shows its programmes, OK watches it.
     */
    fun openHistory(channel: Channel, section: HistorySection?) {
        leaveHistory()
        detailItem = null; panel.favoriteTitle(null, false); panel.archiveMode(true)
        historySection = section ?: HistorySection("", emptyList(), channel.id) {}
        section?.let { shown ->
            panel.channels("${shown.title} · ${counted(shown.channels.size, "channel")}", shown.channels, channel.id, note = { item ->
                val now = System.currentTimeMillis()
                guide().programmes[guide().key(item)]?.firstOrNull { now >= it.start && now < it.end }?.title.orEmpty()
            }, selected = { historyPage(it, focus = false) }, picked = shown.watch)
        }
        historyPage(channel, focus = true)
        historyMoved?.invoke()
    }
    /** What the viewer was browsing when Hold Left opened the list; [playing] is the channel on screen. */
    class HistorySection(val title: String, val channels: List<Channel>, val playing: String, val watch: (Channel) -> Unit)
    private var historySection: HistorySection? = null
    /** Hold Left is open with channels beside the programmes: their guide is read ahead, the ones on screen first. */
    val browsingHistory get() = opened && archive != null && historySection?.channels?.isNotEmpty() == true
    /** The channels to read ahead, and how many of them are on screen. */
    fun historyAhead(): Pair<List<Channel>, Int> = panel.channelsAround()
    /** The cursor moved along the channels. */
    var historyMoved: (() -> Unit)? = null
    /** The guide gained programmes: the channels name what is on, and a list still waiting for its provider fills. */
    fun historyGuideChanged() { if (browsingHistory) { panel.refreshChannelNotes(); historySaved?.invoke() } }
    private var historySaved: (() -> Unit)? = null
    private var historyAnswered: ((Throwable?) -> Unit)? = null
    /** Provider listings of the channels passed and the ones beside them, so their lists show at once. */
    private class HistoryListing(val entries: List<Programme>, val archived: Set<Long>, val at: Long)
    private val historyLoaded = linkedMapOf<String, HistoryListing>()
    private val historyReading = mutableMapOf<String, java.util.concurrent.Future<*>>()
    private val historyFailed = mutableSetOf<String>()
    private val historyWorker = Executors.newFixedThreadPool(3, namedThreads("library-history"))
    private var historyNeighbours = true
    private var historyStep = 1
    private val historyRequest = Runnable { archive?.let { channel -> if (opened && historySection != null) selectedSource()?.let { readHistory(it, channel) } } }
    private fun historyListing(id: String) = historyLoaded[id]?.takeIf { System.currentTimeMillis() - it.at < HISTORY_KEPT_MS }
    private fun readable(source: Source?, channel: Channel) = source?.kind == "xtream" && channel.nativeId.matches(Regex("xc:[0-9]{1,20}"))
    private fun readHistory(selected: Source, channel: Channel) {
        if (historyListing(channel.id) != null || channel.id in historyReading) return
        var reading: java.util.concurrent.Future<*>? = null
        reading = historyWorker.submit {
            val result = runCatching { Catchup.history(selected, channel, ProgrammeHistory.days(channel)) }
            handler.post {
                if (destroyed || historyReading[channel.id] !== reading) return@post
                historyReading.remove(channel.id)
                result.onSuccess { (entries, archived) ->
                    historyLoaded.remove(channel.id); historyLoaded[channel.id] = HistoryListing(entries, archived, System.currentTimeMillis())
                    while (historyLoaded.size > 48) historyLoaded.remove(historyLoaded.keys.first())
                }.onFailure { failure ->
                    historyFailed.add(channel.id)
                    // A provider that refuses or is busy is asked only for the channel under the cursor.
                    if ((failure as? HttpFailure)?.status in setOf(401, 403, 429, 503)) historyNeighbours = false
                }
                if (archive?.id == channel.id) historyAnswered?.invoke(result.exceptionOrNull())
                readNeighbours()
            }
        }
        historyReading[channel.id] = reading
    }
    /** Once the channel shown is in, the ones beside it, one at a time and the way the cursor moves first. */
    private fun readNeighbours() {
        val shown = archive ?: return; val channels = historySection?.channels ?: return
        if (!opened || !historyNeighbours || historyReading.isNotEmpty() || historyListing(shown.id) == null) return
        val at = channels.indexOfFirst { it.id == shown.id }; if (at < 0) return
        val next = listOf(at + historyStep, at - historyStep, at + 2 * historyStep).mapNotNull(channels::getOrNull)
            .firstOrNull { it.id !in historyFailed && historyListing(it.id) == null && readable(sourceFor(it), it) } ?: return
        sourceFor(next)?.let { readHistory(it, next) }
    }
    private fun leaveHistory() {
        handler.removeCallbacks(historyRequest); historySection = null; historySaved = null; historyAnswered = null
        historyReading.values.forEach { it.cancel(true) }; historyReading.clear(); historyFailed.clear(); historyNeighbours = true; historyStep = 1
    }
    private fun historyPage(channel: Channel, focus: Boolean) {
        handler.removeCallbacks(historyRequest)
        historySection?.channels?.let { list ->
            val before = list.indexOfFirst { it.id == archive?.id }; val at = list.indexOfFirst { it.id == channel.id }
            if (before >= 0 && at >= 0 && at != before) historyStep = if (at > before) 1 else -1
            // Channels passed by give their place to the one under the cursor; those beside it keep reading.
            val near = (at - 2..at + 2).mapNotNullTo(HashSet()) { list.getOrNull(it)?.id }
            historyReading.keys.filter { it !in near }.forEach { id -> historyReading.remove(id)?.cancel(true) }
        }
        selectPlaylist(sourceFor(channel))
        directCatchup = true
        val section = historySection
        pageTask?.cancel(true); ++pageEpoch; activeCatalog = ""; panel.stopCatalog()
        panel.selectTab("catchup"); panel.seriesArtwork(null)
        kind = "catchup"; archive = channel; parentSeries = null; panel.resumeImages(); panel.visibility = View.VISIBLE
        task?.cancel(true); ++epoch
        val selected = selectedSource() ?: return
        val title = "${channel.name} · Programmes"
        val days = ProgrammeHistory.days(channel)
        fun key(entry: ProgrammeHistory.Entry) = "history:${channel.id}:${entry.programme.start}"
        fun show(programmes: List<Programme>, archived: Set<Long>?, message: String, busy: Boolean, first: Boolean) {
            val now = System.currentTimeMillis()
            val entries = ProgrammeHistory.entries(channel, programmes, archived, selected.allowHttp, now)
            panel.page(title, if (entries.isEmpty() && !busy) NO_PROGRAMMES else message, busy)
            val next = entries.firstOrNull { it.state == ProgrammeHistory.State.LATER }
            val rows = entries.map { entry ->
                BrowserRow(key(entry), entry.programme.title, ProgrammeHistory.detail(entry, now), description = entry.programme.description,
                    status = ProgrammeHistory.status(entry, entry === next, now)) {
                    when (entry.state) {
                        ProgrammeHistory.State.NOW -> if (section == null || section.playing == channel.id) closed() else section.watch(channel)
                        ProgrammeHistory.State.CATCHUP -> select(OnDemand("catchup:${channel.id}:${entry.programme.start}", entry.programme.title, channel.name, entry.replay.orEmpty(), "catchup", entry.programme.description))
                        ProgrammeHistory.State.PAST -> panel.page(title, "Not on catch-up · ${entry.programme.title}", false)
                        ProgrammeHistory.State.LATER -> panel.page(title, "Starts ${GuideClock.dayTime(entry.programme.start)} · ${entry.programme.title}", false)
                    }
                }
            }
            // The first list starts on the programme on now; a fuller list from the provider keeps the viewer's row.
            val browsing = panel.channelsFocused
            // While the viewer is on the channels, the list keeps to what is on now as older programmes arrive above it.
            val start = if (first || browsing) ProgrammeHistory.focus(entries)?.let(::key) else null
            panel.submit(rows, entries.associate { key(it) to it.day }, reset = first, posters = false, focusKey = start, nothing = NO_PROGRAMMES)
            if (focus && !browsing) panel.focusRows() else if (!browsing && !first) panel.focusRows() else if (start != null) panel.showRow(start)
        }
        fun saved() = guide().programmes[guide().key(channel)].orEmpty()
        val xtream = readable(selected, channel)
        val hint = if (section == null || section.playing == channel.id) HISTORY_HINT else HISTORY_OTHER_HINT
        val token = epoch
        fun full(first: Boolean): Boolean {
            val listing = historyListing(channel.id) ?: return false
            historySaved = null
            show(GuideHistory.merge(saved(), listing.entries, days, System.currentTimeMillis()), listing.archived, hint, false, first)
            return true
        }
        historySaved = null; historyAnswered = null
        if (full(first = true)) { readNeighbours(); return }
        val cached = saved()
        show(cached, null, if (xtream) HISTORY_LOADING else hint, xtream, true)
        // The guide's quick answer (what is on and next) can come before the provider's whole listing.
        if (cached.isEmpty()) historySaved = {
            val entries = saved()
            if (token == epoch && opened && entries.isNotEmpty()) { historySaved = null; show(entries, null, if (xtream) HISTORY_LOADING else hint, xtream, true) }
        }
        if (!xtream) return
        historyAnswered = { failure ->
            if (token == epoch && opened && !full(first = false)) show(saved(), null, "Using saved guide · ${SourceErrors.message(failure ?: java.io.IOException())}", false, false)
        }
        // A channel passed on the way to another is not asked for.
        historyFailed.remove(channel.id)
        if (focus) historyRequest.run() else handler.postDelayed(historyRequest, 150)
    }
    /** Library from the main menu: back to the section, rows position, category grid or series you left. */
    /** Library opens on the media server the first time it is opened after Spare starts or a server is added. */
    private var serverShown = false
    fun resume() {
        if (!serverShown && jellyfin() != null) { serverShown = true; kind = "home" }
        (directoryOrigin ?: directory?.takeIf { directoryShowing })?.let { restoreDirectory(it); return }
        val series = parentSeries; val before = kind
        homeFallback = kind == "home"
        open(focusContent = true, keepCategory = true); homeFallback = false
        val selected = selectedSource() ?: return
        if (series != null && selected.kind == "xtream" && kind == before && kind in setOf("series", "favorites")) episodes(selected, series)
    }
    fun reopen(item: OnDemand? = null) {
        val server = jellyfin()
        val serverShow = parentSeries?.takeIf { Jellyfin.native(it.id) != null }
        if (server != null && item?.kind == "episode" && serverShow != null && episodeList.any { it.id == item.id && it.playlistId == item.playlistId }) {
            panel.visibility = View.VISIBLE; panel.resumeImages(); panel.browse(); kind = Jellyfin.KIND; jellyfinEpisodes(server, serverShow); return
        }
        if (item?.kind == "movie") directoryOrigin?.let { restoreDirectory(it); return }
        if (item != null && server != null) {
            if (Jellyfin.native(item.id) != null) { jellyfinReopen(item); return }
            val report = Jellyfin.report(item.url)
            val origin = detailItem?.takeIf { kind == Jellyfin.KIND && it.kind == "movie" && report?.server?.id == server.id && Jellyfin.native(it.id) == report.item }
            if (origin != null) { jellyfinReopen(origin); return }
        }
        if (item?.playlistId?.isNotBlank() == true) selectPlaylist(resolveSource(item.playlistId))
        val selected = selectedSource()
        if (item?.kind == "movie") { open("movie", focusContent = true, keepCategory = true); return }
        // Stopping an episode started from Up next returns there, with the list re-checked from cached episodes.
        if (returnTo != null && item?.kind == "episode") { val page = returnTo!!; returnTo = null; parentSeries = null; open(page); return }
        val series = parentSeries?.takeIf { item == null || item.kind == "episode" && it.id == item.seriesId }
            ?: favoriteState.entries.firstOrNull { it.item.id == item?.seriesId }?.item
        if (selected != null && series != null) {
            panel.archiveMode(false)
            panel.browse(); panel.selectTab("series"); panel.resumeImages(); panel.visibility = View.VISIBLE; kind = "series"; prepareFavorites(selected); episodes(selected, series)
        } else open(if (item?.kind == "episode") "series" else kind)
    }
    /** Plays the episode after [item] (see [next]); a server episode first asks the server for its versions. */
    fun playNext(item: OnDemand) { if (Jellyfin.native(item.id) != null) jellyfin()?.let { jellyfinPlay(it, item, null, fromStart = true) } else play(item, 0) }
    /** The episode after [item]; a playlist's copy of a server episode finds its place by season and episode number. */
    fun next(item: OnDemand): OnDemand? {
        val list = playingEpisodes
        return SeriesCopies.placeOf(list, item) { Jellyfin.native(it.id) != null }.takeIf { it >= 0 }?.let { list.getOrNull(it + 1) }
    }
    fun refresh() {
        directory?.takeIf { directoryShowing }?.let { dir ->
            dir.anchor = panel.gridCursor
            stopDirectory(); backupsFor.clear()
            showDirectory(dir.mode, dir.sources, dir.library, force = true, listing = dir.listing)
            return
        }
        if (kind == Jellyfin.KIND) { jellyfinRefresh(); return }; val selected = selectedSource() ?: return; when { archive != null -> { val shown = archive!!; if (directCatchup && historySection != null) { historyLoaded.remove(shown.id); historyReading.remove(shown.id)?.cancel(true); historyPage(shown, focus = true) } else openCatchup(shown, directCatchup) } parentSeries != null -> episodes(selected, parentSeries!!, force = true); kind == "favorites" -> { displayFavorites(); checkFavoriteEpisodes(selected, true) }; kind == "upnext" && parentSeries == null -> upNext(selected, force = true); kind in setOf("movie", "series") && selected.kind == "xtream" -> catalog(selected, kind, true); else -> open(kind) } }
    fun back() {
        if (calendar.opened) { closeCalendar(); return }
        val calendarEntry = fromCalendar
        if (panel.closeVersions()) return
        if (directoryShowing && jellyfinLibrary != null) { stopDirectory(); jellyfinHome(focus = true); return }
        when {
            // Home goes back under the calendar, so closing the calendar lands there.
            calendarEntry != null && kind == Jellyfin.KIND && parentSeries != null && detailItem == null -> { parentSeries = null; episodeList = emptyList(); jellyfinHome(focus = false); openCalendar(calendarEntry) }
            directCatchup -> { directCatchup = false; dismiss(); (catchupClosed ?: closed).invoke() }
            detailItem != null -> closeDetails()
            kind == Jellyfin.KIND && (parentSeries != null || jellyfinLibrary != null) -> jellyfinBack()
            archive != null -> catchupChannels()
            parentSeries != null && directoryOrigin != null -> restoreDirectory(directoryOrigin!!)
            parentSeries != null -> open(if (kind == "favorites") "favorites" else "series", focusContent = true, keepCategory = true)
            kind in setOf("continue", "favorites", "upnext") -> open("home", focusContent = true)
            gridFromHome && kind in setOf("movie", "series") && selectedSource()?.let { wholeCatalog(it, kind) } != null -> returnHome()
            panel.focusRailFromContent() -> Unit
            else -> { dismiss(); closed() }
        }
    }
    fun dismiss() {
        if (directoryShowing) { directory?.anchor = panel.gridCursor; ++directoryToken; directory?.pause() }
        hideCalendar(); fromCalendar = null
        keptWhole?.cancel(true); keptWhole = null
        leaveHistory()
        favoriteTask?.cancel(true); ++favoriteEpoch; checkingFavorites = false
        fromBeginning = false; startEpisode = null; pageTask?.cancel(true); ++pageEpoch
        panel.stopCatalog(); panel.hideKeyboard(); panel.pauseImages(); panel.visibility = View.GONE; task?.cancel(true); ++epoch
        catalogImports.forEach { (key, import) -> if (!import.isDone) { catalogGenerations.remove(key); import.cancel(true) } }
        val ended = visit++
        disk.execute { repository.release(ended) }
    }
    fun invalidateProvider(id: String) {
        stopDirectory(); directory = null; directoryOrigin = null; backupsFor.clear(); confirmedCopies.clear()
        leaveHistory(); historyLoaded.clear()
        cancelStart(); ++epoch; task?.cancel(true); favoriteTask?.cancel(true); ++favoriteEpoch
        catalogImports.values.forEach { it.cancel(true) }; catalogImports.clear(); catalogGenerations.clear()
        pageTask?.cancel(true); ++pageEpoch; activeSnapshot = null; activeCatalog = ""
        catalogs.clear(); browsePages.clear(); categoryNames.clear(); selectedCategories.clear(); episodeCache.clear(); details.clear(); seriesSpots.clear()
        parentSeries = null; detailItem = null; episodeList = emptyList(); playingEpisodes = emptyList()
        favoriteSource = ""; favoriteState = LibraryFavorites(); refreshTried.keys.removeAll { it.startsWith("$id:") }; repository.invalidate(id)
    }
    fun destroy() { stopDirectory(); directoryReaders.shutdownNow(); calendar.closeImages(); calendarLister.shutdownNow(); calendarReaders.shutdownNow(); serverReaders.shutdownNow(); leaveHistory(); historyWorker.shutdownNow(); refresher.shutdownNow(); wholeKeeper.shutdownNow(); repository.close(); cancelStart(); favoriteTask?.cancel(true); favoriteWorker.shutdownNow(); catalogImports.values.forEach { it.cancel(true) }; pageTask?.cancel(true); catalogReader.shutdownNow(); panel.closeImages(); disk.shutdown(); positions.shutdownNow(); destroyed = true; task?.cancel(true); worker.shutdownNow(); handler.removeCallbacksAndMessages(null) }
    companion object {
        /** A failed background refresh is tried again after this long, at the next visit to the rows. */
        const val REFRESH_RETRY = 30 * 60000L
        /** A catalog read from this TV usually opens faster than this; only a slower one shows the loading steps. */
        const val LOADING_DELAY_MS = 300L
        private const val HISTORY_LOADING = "Loading this channel's programmes…"
        private const val NO_PROGRAMMES = "The guide has no programmes for this channel."
        private const val HISTORY_KEPT_MS = 10 * 60000L
        const val HISTORY_HINT = "OK plays a programme marked Catch-up · OK on Live returns to the channel"
        const val HISTORY_OTHER_HINT = "OK plays a programme marked Catch-up · OK on Live watches this channel"
        /** How long the loading steps wait for a whole Movies or Series list before Library opens a category at a time. */
        const val WHOLE_WAIT_MS = 30_000L
        /** Tests shorten the wait. */
        @Volatile internal var wholeWaitMs = WHOLE_WAIT_MS
        /** How old the saved copy on the rows is, and whether a background refresh is checking for new titles. */
        fun savedAge(updated: Long, now: Long, checking: Boolean = false): String {
            val known = updated > 0L && now >= updated
            val days = if (known) (now - updated) / 86400000L else 0L
            val age = when {
                !known -> "Saved on this TV"
                days < 1 -> "Saved today"
                days < 2 -> "Saved yesterday"
                else -> "Saved $days days ago"
            }
            return age + when {
                checking -> " · Checking for new titles…"
                days >= 2 -> " · Refresh for new titles"
                else -> ""
            }
        }
        private const val JF_CONTINUE = "jf-continue"; private const val JF_NEXT = "jf-next"; private const val JF_FAVORITES = "jf-favorites"
        private const val JF_UPCOMING = "jf-upcoming"; private const val JF_HISTORY = "jf-history"
        /** The server's own lists, in Home's order. */
        private val JF_PERSONAL = listOf(JF_CONTINUE to "Continue watching", JF_NEXT to "Next up", JF_UPCOMING to "Coming up", JF_FAVORITES to "Favorites", JF_HISTORY to "Recently watched"); private const val JF_LIBRARY = "jf-library:"
        private const val CALENDAR_SHOWS = 40; private const val CALENDAR_KEPT_MS = 30 * 60000L
        /** Play reuses a server title's versions asked for this recently (its details page), saving a second request. */
        private const val VERSIONS_REUSE_MS = 3 * 60000L
        private const val JF_TV = "jf-tv-"; private const val JF_ROW = 30
        const val HOME_RECENT = "recent"; const val HOME_TOP = "top"; const val HOME_CONTINUE = "continue"; const val HOME_WATCHLIST = "watchlist"; const val HOME_UPNEXT = "upnext"
        const val HOME_EMPTY = "Nothing here yet. Browse Movies or Series: what you watch and add to your Watchlist shows up on Home."; const val HOME_PERSONAL = 20; fun duration(ms: Long): String { val seconds = (ms / 1000).coerceAtLeast(0); return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60) else "%d:%02d".format(seconds / 60, seconds % 60) } }
}
