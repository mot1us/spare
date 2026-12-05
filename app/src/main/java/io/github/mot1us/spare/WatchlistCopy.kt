package io.github.mot1us.spare

/** Copies the Watchlist this TV keeps for its playlists to a media server's Favorites, once a server is added. */
internal object WatchlistCopy {
    /** What to search the server for: the name without its tags, quality or year. */
    fun query(item: OnDemand) = VodStart.plainName(item.copy(title = SeriesCopies.untagged(item))).take(120)
    /**
     * The server's title for [saved]: the same IMDb or TMDB entry, otherwise the one title of its kind with that name and
     * year (a saved title without a year matches only when the server has one title of that name). Null when unsure.
     */
    fun match(saved: OnDemand, found: List<OnDemand>): OnDemand? {
        val same = found.filter { it.kind == saved.kind }
        return same.firstOrNull { SearchTitles.sameId(it, saved) } ?: same.filter { SearchTitles.covered(listOf(it), saved) }.singleOrNull()
    }
    /** Each saved movie and series once, though several playlists or versions saved it. */
    fun titles(lists: List<LibraryFavorites>): List<OnDemand> = lists.flatMap { it.entries }.map { it.item }.filter { it.kind == "movie" || it.kind == "series" }
        .distinctBy { item -> item.kind + "|" + (item.externalId.takeIf { id -> id.any { it in '1'..'9' } } ?: (SeriesCopies.name(item) + "|" + VodStart.release(item))) }
}
