package io.github.mot1us.spare

/** The paged Movies or Series grid. Each source advances independently, so a slow source cannot block the others. */
internal class LibraryDirectory(
    val mode: String, val sources: List<Source>, val library: Jellyfin.Library? = null,
    val listing: Jellyfin.Listing? = null,
) {
    data class Cursor(val view: Int = 0, val offset: Int = 0, val views: List<Jellyfin.Library>? = null,
        val listing: Jellyfin.Listing? = null)
    data class Page(val items: List<OnDemand>, val next: Cursor?, val total: Int? = null)
    data class Card(val item: OnDemand, val copies: List<OnDemand>)
    class Feed(val source: Source) {
        var next: Cursor? = Cursor()
        var task: java.util.concurrent.Future<*>? = null
        var failed = false
        var total: Int? = null
        var lastPage: List<String>? = null
        var lastView = -1
    }

    val feeds = sources.map(::Feed)
    private val entries = linkedMapOf<Pair<String, String>, OnDemand>()
    var cards = emptyList<Card>()
    var revision = 0
    var anchor: String? = null
    val busy get() = feeds.any { it.task != null }
    val more get() = feeds.any { it.next != null && !it.failed }

    fun accept(feed: Feed, page: Page) {
        // Some compatible servers ignore StartIndex and return their first page forever.
        val ids = page.items.map { it.id }
        val view = feed.next?.view ?: return
        val next = page.next
        val repeated = ids.isNotEmpty() && ids == feed.lastPage && view == feed.lastView && next?.view == view
        feed.next = if (repeated && next != null) {
            next.views?.takeIf { view + 1 < it.size }?.let { Cursor(view + 1, 0, it) }
        } else next
        feed.lastView = view
        feed.lastPage = ids
        feed.total = page.total
        page.items.forEach { entries[it.playlistId to it.id] = it }
        revision++
    }

    fun snapshot() = entries.values.toList()

    fun pause() {
        feeds.forEach { it.task?.cancel(true); it.task = null }
        revision++
    }

    fun read(source: Source, at: Cursor, repository: LibraryCatalog, media: () -> List<OnDemand>, force: Boolean): Page {
        if (source.kind == Jellyfin.KIND) {
            val views = at.views ?: (library?.let(::listOf) ?: Jellyfin.libraries(source).filter {
                when (it.kind) { "movies" -> mode != "series"; "tvshows" -> mode != "movie"; else -> true }
            })
            val view = views.getOrNull(at.view) ?: return Page(emptyList(), null)
            val page = Jellyfin.browse(source, view, mode, at.offset, PAGE_SIZE, at.listing ?: listing)
            val next = when {
                page.more -> Cursor(at.view, page.next, views, page.listing)
                at.view + 1 < views.size -> Cursor(at.view + 1, 0, views)
                else -> null
            }
            return Page(page.items, next, page.total.takeIf { views.size == 1 })
        }
        if (source.kind == "xtream") {
            val saved = repository.cached(source, mode)
            val db = if (!force && saved?.complete == true) saved else repository.load(source, mode, force = force, waiting = true)
            val page = repository.query(db, null, "", at.offset, PAGE_SIZE)
            return Page(page.entries.map { it.copy(playlistId = source.id) }, if (page.more) Cursor(offset = page.cursor) else null)
        }
        val items = if (mode == "movie") media() else emptyList()
        val page = items.drop(at.offset).take(PAGE_SIZE)
        val end = at.offset + page.size
        return Page(page, if (end < items.size) Cursor(offset = end) else null, items.size)
    }

    companion object {
        private const val PAGE_SIZE = 60

        /** Keep the earliest displayed position while preferring the server's edition on a matched card. */
        fun group(entries: List<OnDemand>, completeServer: Boolean = true): List<Card> {
            val servers = entries.filter { Jellyfin.native(it.id) != null }
            val matcher = SearchTitles.Matches(servers)
            val serverCopies = HashMap<String, MutableList<OnDemand>>()
            val remaining = ArrayList<OnDemand>()
            for (item in entries) {
                if (Jellyfin.native(item.id) != null) continue
                val owner = matcher.owner(item, completeServer)
                if (owner == null) remaining.add(item) else serverCopies.getOrPut(owner.id) { ArrayList() }.add(item)
            }
            val local = remaining.groupBy { item ->
                if (item.kind == "series") "series" else MovieVersions.work(item) ?: "${item.playlistId}:${item.id}"
            }.values.flatMap { copies ->
                if (copies.first().kind == "series") SeriesCopies.group(copies)
                else if (copies.map { it.externalId }.filter(String::isNotBlank).distinct().size > 1) copies.groupBy { it.externalId }.values.toList()
                else listOf(copies)
            }
            val order = entries.withIndex().associate { (index, item) -> (item.playlistId to item.id) to index }
            return (servers.map { Card(it, serverCopies[it.id].orEmpty()) } + local.map { Card(it.first(), it) })
                .sortedBy { card -> (card.copies + card.item).minOf { order.getValue(it.playlistId to it.id) } }
        }
    }
}
