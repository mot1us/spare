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
    /** An exact external ID wins. Names can identify a copy only when they resolve to one title. */
    class Matches(titles: List<OnDemand>) {
        private val byId = titles.filter { validId(it.externalId) }.groupBy { it.kind to it.externalId }
        private val byName = titles.groupBy { it.kind to SeriesCopies.name(it) }

        fun owner(copy: OnDemand, complete: Boolean = true): OnDemand? {
            if (copy.kind !in setOf("movie", "series")) return null
            byId[copy.kind to copy.externalId]?.let { return it.singleOrNull() }
            val name = SeriesCopies.name(copy)
            if (name.length < 2) return null
            val year = VodStart.release(copy)
            if (year.isEmpty() && !complete) return null
            return byName[copy.kind to name].orEmpty().filter { title ->
                !conflictingIds(title, copy) && if (copy.kind == "series") SeriesCopies.same(title, copy)
                else year.isEmpty() || VodStart.release(title) == year
            }.singleOrNull()
        }
    }

    private fun validId(id: String) = id.any { it in '1'..'9' }
    fun conflictingIds(a: OnDemand, b: OnDemand): Boolean {
        val left = a.externalId
        val right = b.externalId
        return validId(left) && validId(right) && left != right && left.startsWith("tt") == right.startsWith("tt")
    }

    fun covered(server: List<OnDemand>, copy: OnDemand) = Matches(server).owner(copy) != null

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
