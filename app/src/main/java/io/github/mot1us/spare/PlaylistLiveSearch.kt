package io.github.mot1us.spare

internal object PlaylistLiveSearch {
    data class Match(val channel: Channel, val programme: Programme?)
    private data class Ranked(val programme: Programme, val rank: Int)

    /** Per playlist and in all: a provider's whole sports or news line-up fits (40 hid a third of "BBC One" channels). */
    const val PER_PLAYLIST = 200
    const val TOTAL = 400
    fun find(guide: Guide, index: GuideProgrammeIndex?, term: String, now: Long, legacyPlaylist: String): List<Match> =
        find(guide, index, ChannelSearch.Query(term), now, legacyPlaylist)
    fun find(guide: Guide, index: GuideProgrammeIndex?, query: ChannelSearch.Query, now: Long, legacyPlaylist: String): List<Match> {
        val term = query.key
        if (term.isBlank()) return emptyList()
        val airing = HashMap<String, Ranked>()
        val ready = index?.takeIf { it.isFor(guide) }
        val soon = now + 3 * 3_600_000L
        for (row in ready?.matchingTitles(query) ?: emptySequence()) {
            if (Thread.currentThread().isInterrupted) return emptyList()
            val p = row.programme
            if (p.end <= now || p.start > soon) continue
            val exact = row.titleKey == term
            val rank = when {
                exact && p.start <= now -> 0
                exact -> 1
                p.start <= now -> 3
                else -> 4
            }
            val previous = airing[row.key]
            if (previous == null || rank < previous.rank || rank == previous.rank && p.start < previous.programme.start) {
                airing[row.key] = Ranked(p, rank)
            }
        }
        // 0–1 exact programme titles, 2 channel names, 3–4 other programmes, 5 channels found only by their category.
        val buckets = List(6) { LinkedHashMap<String, MutableList<Match>>() }
        val catalogue = ready?.searchChannels?.asSequence() ?: run {
            val groups = HashMap<String, String>()
            guide.channels.asSequence().map { GuideProgrammeIndex.SearchChannel(it, groups.getOrPut(it.group) { ChannelSearch.key(it.group) }) }
        }
        for ((channel, group) in catalogue) {
            if (Thread.currentThread().isInterrupted) return emptyList()
            val programme = if (channel.media) null else airing[guide.key(channel)]
            val named = query.matches(channel.searchKey)
            val rank = when {
                programme != null && programme.rank <= 1 -> programme.rank
                named -> 2
                programme != null -> programme.rank
                query.matches(channel.searchKey, group) -> 5
                else -> continue
            }
            val playlist = channel.playlistId.ifBlank { legacyPlaylist }
            val results = buckets[rank].getOrPut(playlist, ::ArrayList)
            if (results.size < PER_PLAYLIST) results.add(Match(channel, programme?.programme ?: if (channel.media) null else guide.at(channel, now)))
        }
        val counts = HashMap<String, Int>()
        return buildList {
            for (bucket in buckets) for ((playlist, results) in bucket) {
                val remaining = PER_PLAYLIST - counts.getOrDefault(playlist, 0)
                val count = minOf(remaining, results.size, TOTAL - size)
                for (i in 0 until count) add(results[i])
                counts[playlist] = PER_PLAYLIST - remaining + count
                if (size >= TOTAL) return@buildList
            }
        }
    }
}
