package io.github.mot1us.spare

/**
 * Watch from start on something still on air: the provider's catch-up from its start up to the live edge, played
 * with the Library controls. [live] is the stream to go back to; [archive] the channel whose archive plays, which is
 * [live] unless only another stream of the same game keeps one. [start] is where this request begins and [origin] where
 * the programme or game began. Spare never seeks inside a provider's archive: some report a length of many hours and
 * never answer a seek (an onn 4K Pro waited at the same frame until it timed out). Every move asks for a new archive
 * from that time instead.
 */
data class StartOver(val live: Channel, val archive: Channel, val title: String, val start: Long, val end: Long, val origin: Long = start) {
    fun item(http: Boolean, now: Long): OnDemand? = Catchup.url(archive, Programme(archive.id, title, start, end), http, now)?.let {
        OnDemand("${StartOvers.KIND}:${archive.id}:$start:$end", title, archive.name, it, StartOvers.KIND, playlistId = archive.playlistId)
    }
    /** The same start, up to the new live edge: asked for again when playback reaches the end of the last request. */
    fun extended(now: Long) = copy(end = StartOvers.edge(now))
    /** Where the archive really begins: an Xtream archive starts on the whole minute, so positions count from there. */
    val begins get() = Catchup.begins(archive, start)
    /** The broadcast time [position] into this request has reached. */
    fun reached(position: Long) = begins + position.coerceAtLeast(0)
    fun behind(position: Long, now: Long) = (now - reached(position)).coerceAtLeast(0)
    /** Where the programme's archive really begins: the controls count from here. */
    val opens get() = Catchup.begins(archive, origin)
    /**
     * From where playback reached, up to the new live edge: after a stall, or when a request runs out. Asking for the same
     * one again played it from its beginning, minutes back.
     */
    fun resumed(position: Long, now: Long) = at(reached(position), later = false, now = now)
    /**
     * A new request from [time], no earlier than the programme's start, up to the new live edge. An Xtream archive starts
     * on the whole minute, so a move [later] asks from the next minute and never lands behind where it was.
     */
    fun at(time: Long, later: Boolean, now: Long) = copy(start = Catchup.begins(archive, time.coerceAtLeast(origin), later), end = StartOvers.edge(now))
}

object StartOvers {
    const val KIND = "startover"
    /** Archives trail the broadcast a little; asking for the last seconds can fail or end at once. */
    const val EDGE_MS = 30_000L
    /** When the archive runs out closer than this to live, the live stream takes over. */
    const val CAUGHT_UP_MS = 90_000L
    private const val MIN_MS = 2 * 60_000L
    private const val DAY = 86_400_000L
    fun edge(now: Long) = now - EDGE_MS
    private val latency = Regex("(?i)\\(?\\s*low[\\s_-]*latency\\s*\\)?")
    /**
     * One channel's quality versions share this key ("4K: Sky Sports Main Event UHD", "Sky Sports Main Event HD",
     * "Sky Sports Main Event Low Latency"): the name without a country tag, picture-quality or latency words. A provider
     * often keeps catch-up only on the HD copy, which may also have no guide listing of its own.
     */
    fun feedKey(name: String) = FullEpg.nameKey(latency.replace(name, " "))
    /** A listing shows the same thing: the game's two teams, or the same programme title. */
    fun sameProgramme(listing: Programme, title: String, game: SportsGame?): Boolean {
        if (game != null && SportsGuide.teams(listing, game.teams.first().league)?.map { it.id }?.toSet() == game.teams.map { it.id }.toSet()) return true
        val a = SportsCatalog.normalize(listing.title); val b = SportsCatalog.normalize(title)
        return a.length >= 4 && b.length >= 4 && (a == b || a in b || b in a)
    }
    /**
     * Other quality versions of [live] in the lineup that keep catch-up, which carry the same programme. Few channels keep
     * any, so only their names are read. Still whole-lineup work for a provider that archives everything: never call it on
     * the screen thread (reading 15,000 names there took over five seconds on an onn 4K Pro, and Android closed Spare).
     */
    fun siblings(live: Channel, channels: List<Channel>): List<Channel> {
        val key = feedKey(live.name).takeIf { it.length >= 3 } ?: return emptyList()
        return channels.filter { it.id != live.id && !it.media && Catchup.supported(it) && !Thread.currentThread().isInterrupted && feedKey(it.name) == key }
    }
    private fun keeps(channel: Channel, start: Long, now: Long) = !channel.media && Catchup.supported(channel) && start >= now - channel.catchupDays * DAY

    /**
     * Where it began: a live game's start, otherwise the start of the programme on air. Null when there is little to go
     * back for (under two minutes in) or it began more than a day ago.
     */
    fun start(programme: Programme?, game: SportsGame?, now: Long): Long? {
        val start = game?.takeIf { it.state == "in" && it.start <= now }?.start
            ?: programme?.takeIf { now >= it.start && now < it.end }?.start ?: return null
        return start.takeIf { it > 0 && edge(now) - it >= MIN_MS && now - it <= DAY }
    }

    /**
     * The playing channel when its provider keeps an archive. Otherwise, for a game, the best other stream of the same
     * game that does (a 720p channel with catch-up stands in for a 4K one without), and failing that, the best archived
     * channel whose guide shows the game now. Archive capability is the rule; quality only orders the choices.
     */
    fun choose(live: Channel, programme: Programme?, game: SportsGame?, streams: List<Channel>, guide: Guide, quality: Map<String, VideoInfo>, now: Long,
        confirm: (Channel, Long) -> Boolean = { _, _ -> true }): StartOver? {
        val start = start(programme, game, now) ?: return null
        val title = game?.title ?: programme?.title ?: live.name
        if (keeps(live, start, now)) return StartOver(live, live, title, start, edge(now))
        // Streams of the game and quality versions of this channel come first; the guide-wide search only for a game.
        val choices = streams.filter { keeps(it, start, now) }.ifEmpty { if (game != null) airing(game, guide, start, now) else emptyList() }
        val best = choices.distinctBy { it.id }.sortedWith(compareByDescending<Channel> { it.quality(quality[it.id])?.height ?: 0 }
            .thenByDescending { SportsStreams.preferenceRank(it, quality[it.id]) })
            .firstOrNull { !Thread.currentThread().isInterrupted && confirm(it, start) } ?: return null
        return StartOver(live, best, title, start, edge(now))
    }

    private fun airing(game: SportsGame, guide: Guide, start: Long, now: Long): List<Channel> {
        val target = game.teams.map { it.id }.toSet(); val league = game.teams.first().league
        val hints = game.teams.map { team -> (team.aliases + team.name.split(' ').filter { it.length >= 4 }).map(SportsCatalog::normalize).filter { it.isNotBlank() }.distinct() }
        val result = mutableListOf<Channel>()
        for (channel in Catchup.channels(guide)) {
            if (Thread.currentThread().isInterrupted) break
            if (!keeps(channel, start, now)) continue
            val listing = guide.at(channel, now) ?: continue
            val text = SportsCatalog.normalize(listing.title + " " + listing.description)
            if (hints.all { aliases -> aliases.any { it in text } } && SportsGuide.teams(listing, league)?.map { it.id }?.toSet() == target) result.add(channel)
        }
        return result
    }
}
