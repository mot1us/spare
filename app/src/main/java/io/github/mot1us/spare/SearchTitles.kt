package io.github.mot1us.spare

/**
 * Search shows each title once. With a media server, its title stands for the playlists' copies of it: its page lists
 * the server's versions and offers the copies as a backup.
 */
internal object SearchTitles {
    /** The server's results without its round-the-clock channels named after a show it lists too ("Show", 24/7 Reality). */
    fun server(found: List<OnDemand>): List<OnDemand> {
        val shows = found.filter { it.kind == "series" }.map(SeriesCopies::name).filter { it.length >= 2 }.toSet()
        return found.filterNot { it.kind == "movie" && it.genre.trim().startsWith("24/7") && SeriesCopies.name(it) in shows }
    }
    /** The same IMDb or TMDB entry, whatever each calls it: names differ more than these do ("Episode IV – A New Hope"). */
    fun sameId(a: OnDemand, b: OnDemand) = a.externalId.any { it in '1'..'9' } && a.externalId == b.externalId
    /**
     * Whether a playlist's [copy] is a title [server] listed. The same IMDb or TMDB entry matches; otherwise a movie
     * matches on its name and year, and a copy that gives no year matches when the server lists only one movie of that name.
     */
    fun covered(server: List<OnDemand>, copy: OnDemand): Boolean = server.any { it.kind == copy.kind && sameId(it, copy) } || when (copy.kind) {
        "series" -> server.any { it.kind == "series" && SeriesCopies.same(it, copy) }
        "movie" -> MovieVersions.work(copy)?.let { work ->
            val movies = server.filter { it.kind == "movie" }.mapNotNull { MovieVersions.work(it.copy(id = "movie:0")) }
            work in movies || work.endsWith("|") && movies.count { it.substringBefore('|') == work.dropLast(1) } == 1
        } == true
        else -> false
    }
    /**
     * How well a title's name answers the search, best first: the name itself (0), a name that starts with it, such as
     * a spin-off (1), a name holding every word (2), anything else the server matched on, like its description (3).
     */
    fun match(query: String, item: OnDemand): Int {
        val whole = ChannelSearch.key(query); if (whole.isBlank()) return 0
        val name = SeriesCopies.name(item).ifBlank { ChannelSearch.key(item.title) }
        return when {
            name == whole -> 0
            name.startsWith(whole) -> 1
            query.split(' ').map(ChannelSearch::key).filter(String::isNotBlank).all { it in name } -> 2
            else -> 3
        }
    }
}
