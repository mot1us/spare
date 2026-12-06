package io.github.mot1us.spare

/**
 * One series that several playlists list, or one playlist lists more than once ("90 Day" and "4K: 90 Day"). Search shows it
 * once; its page names each source, so another copy can be chosen when one has fewer episodes or will not play.
 */
internal object SeriesCopies {
    /** A language or country in front of a title: "EN - Show", "[UK] Show", "US| Show". Capitals only, so "Us: …" is a title. */
    private val tag = Regex("^\\s*[\\[(|]*\\s*(USA|US|UK|GB|ENG|EN|CA|AU)(?:\\s*[\\])|:]+\\s*|\\s+[-–—]\\s+)")
    internal fun untagged(item: OnDemand) = tag.replace(item.title, "").ifBlank { item.title }
    /** The country whose version this says it is; a language says nothing about that. */
    private fun country(item: OnDemand) = when (tag.find(item.title)?.groupValues?.get(1)) {
        "US", "USA" -> "us"; "UK", "GB" -> "uk"; "CA" -> "ca"; "AU" -> "au"; else -> ""
    }

    /** Every series with its copies, in the order the first of each was found; anything else stays on its own. */
    fun group(items: List<OnDemand>): List<List<OnDemand>> {
        val groups = LinkedHashMap<String, MutableList<OnDemand>>()
        items.forEachIndexed { index, item ->
            val name = if (item.kind == "series") VodStart.titleKey(item.copy(title = untagged(item))) else ""
            groups.getOrPut(if (name.length >= 2) name else "#$index") { mutableListOf() }.add(item)
        }
        return groups.values.flatMap { copies ->
            // Versions made for different countries, or a remake years later, are different series with one name.
            apart(copies, { country(it) }) { it.size <= 1 }.flatMap { same ->
                apart(same, VodStart::release) { years -> years.size <= 1 || years.maxOf { it.toInt() } - years.minOf { it.toInt() } <= 1 }
            }
        }
    }
    /** All together when what they say agrees (saying nothing agrees with anything), otherwise by what each says. */
    private fun apart(items: List<OnDemand>, says: (OnDemand) -> String, agree: (Set<String>) -> Boolean): List<List<OnDemand>> =
        if (agree(items.map(says).filter(String::isNotBlank).toSet())) listOf(items) else items.groupBy(says).values.toList()

    /** A series' name without a country or language tag and year ("EN - Show (2013)" → "show"), to find it elsewhere. */
    fun name(item: OnDemand) = VodStart.titleKey(item.copy(title = untagged(item)))
    /** Whether [copy] is the show [server] lists: the same name, and years that agree within one (or say nothing). */
    fun same(server: OnDemand, copy: OnDemand): Boolean {
        val aCountry = country(server); val bCountry = country(copy)
        if (aCountry.isNotEmpty() && bCountry.isNotEmpty() && aCountry != bCountry) return false
        val name = name(server)
        if (name.length < 2 || name != name(copy)) return false
        val a = VodStart.release(server).toIntOrNull(); val b = VodStart.release(copy).toIntOrNull()
        return a == null || b == null || kotlin.math.abs(a - b) <= 1
    }

    /** A server episode keeps its progress and identity. Playlisted episodes fill gaps in its seasons. */
    fun withPlaylistEpisodes(server: List<OnDemand>, playlist: List<OnDemand>): List<OnDemand> {
        val numbers = server.filter { it.episode > 0 }.mapTo(mutableSetOf()) { it.season to it.episode }
        val extras = playlist.distinctBy { it.playlistId to it.id }.filter { item ->
            item.url.isNotBlank() && (item.episode <= 0 || numbers.add(item.season to item.episode))
        }
        if (extras.isEmpty()) return server
        return (server + extras).sortedWith(compareBy({ if (it.season > 0) it.season else Int.MAX_VALUE }, { it.episode }))
    }

    /** The episode at [season] and [episode] in a playlist's list of a show's episodes; null when it has none or numbers are missing. */
    fun episodeAt(entries: List<OnDemand>, season: Int, episode: Int): OnDemand? =
        if (season <= 0 || episode <= 0) null else entries.firstOrNull { it.kind == "episode" && it.season == season && it.episode == episode && it.url.isNotBlank() }

    /**
     * Where [item] is in a series' [episodes]: by id, or, for a playlist's copy of one of them ([server] says which are
     * the server's), by season and episode number. -1 when it is not there.
     */
    fun placeOf(episodes: List<OnDemand>, item: OnDemand, server: (OnDemand) -> Boolean): Int {
        val at = episodes.indexOfFirst { it.id == item.id && (item.playlistId.isBlank() || it.playlistId.isBlank() || it.playlistId == item.playlistId) }
        if (at >= 0 || item.kind != "episode" || item.season <= 0 || item.episode <= 0) return at
        return episodes.indexOfFirst { server(it) && it.season == item.season && it.episode == item.episode }
    }

    /** Whether this episode's series is one of [items] too: its page lists the episode, so Search need not. */
    fun listed(episode: OnDemand, series: Set<Pair<String, String>>) = episode.kind == "episode" && (episode.playlistId to episode.seriesId) in series
    fun keys(items: List<OnDemand>) = items.filter { it.kind == "series" }.mapTo(mutableSetOf()) { it.playlistId to it.id }

    /** Button names: the playlist; copies from one playlist add what tells them apart (quality, category or their full name). */
    fun names(items: List<OnDemand>, playlist: (OnDemand) -> String): List<String> {
        val names = items.map(playlist)
        return items.mapIndexed { i, item ->
            val alike = items.filterIndexed { j, _ -> names[j] == names[i] }
            fun tellsApart(text: (OnDemand) -> String) = text(item).isNotBlank() && alike.count { text(it) == text(item) } == 1
            if (alike.size == 1) names[i] else names[i] + " · " + when {
                tellsApart { MovieVersions.label(it.title).text } -> MovieVersions.label(item.title).text
                tellsApart { it.category } -> item.category
                tellsApart { it.title } -> item.title
                else -> "${alike.indexOfFirst { it === item } + 1}"
            }
        }
    }
}
