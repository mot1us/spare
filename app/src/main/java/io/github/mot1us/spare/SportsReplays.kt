package io.github.mot1us.spare

import kotlin.math.abs

/**
 * A finished game's archive: a listing in the guide or the provider's archive that shows the game, or, without one, the
 * game's own times on a stream that carried it live (see [SportsReplays.fromFeeds]). Never a guess from a channel's name alone.
 */
data class SportsReplay(val channel: Channel, val programme: Programme) {
    val expires: Long get() = programme.start + channel.catchupDays * 86400000L
    /** The archive request: the game within its listing (see [SportsReplays.game]). [finished]: when the scores showed it end, if known. */
    fun item(game: SportsGame, http: Boolean, now: Long, finished: Long? = null): OnDemand? {
        val part = SportsReplays.game(game, programme, finished)
        return Catchup.url(channel, part, http, now)?.let {
            OnDemand("catchup:${channel.id}:${part.start}", game.title, channel.name, it, "catchup", playlistId = channel.playlistId)
        }
    }
}

object SportsReplays {
    fun eligible(game: SportsGame, days: Int, now: Long) = game.state == "post" && days > 0 && game.start > 0 && game.start <= now && game.start >= now - days * 86400000L
    private fun eligible(game: SportsGame, channel: Channel, now: Long) = !channel.media && Catchup.supported(channel) && eligible(game, channel.catchupDays, now)
    fun find(game: SportsGame, guide: Guide, now: Long): List<SportsReplay> {
        val target = game.teams.map { it.id }.toSet()
        val hints = game.teams.map { (it.aliases + it.name.split(' ').filter { word -> word.length >= 4 }).map(SportsCatalog::normalize).distinct() }
        val parsed = hashMapOf<Pair<String, String>, Boolean>()
        val result = mutableListOf<SportsReplay>()
        for (channel in guide.channels) {
            if (Thread.currentThread().isInterrupted) break
            if (!eligible(game, channel, now)) continue
            val history = guide.programmes[guide.key(channel)].orEmpty()
            fun matches(p: Programme) = parsed.getOrPut(p.title to p.description) {
                SportsGuide.teams(p, game.teams.first().league)?.map { it.id }?.toSet() == target
            }
            val match = history.asSequence().filter { p ->
                if (!Catchup.available(channel, p, now) || abs(p.start - game.start) > 90 * 60000L || p.end <= game.start) false else {
                    // Most listings are ASCII. Reject unrelated programmes without
                    // allocating and normalizing the entire description for every game.
                    hints.all { aliases -> aliases.any { p.title.contains(it, true) || p.description.contains(it, true) } } ||
                        ((p.title.any { it.code > 127 } || p.description.any { it.code > 127 }) &&
                            SportsCatalog.normalize(p.title + " " + p.description).let { text -> hints.all { aliases -> aliases.any { it in text } } })
                }
            }.filter(::matches).minByOrNull { abs(it.start - game.start) }
            if (match != null) result.add(extend(SportsReplay(channel, match), history, now, ::matches))
        }
        return rank(result)
    }
    /** Xtream and duration-based archive URLs can request adjoining pieces as one programme. */
    private fun extend(replay: SportsReplay, history: List<Programme>, now: Long, matches: (Programme) -> Boolean): SportsReplay {
        val first = replay.programme
        var end = first.end
        val limit = first.start + 8 * 3600000L
        val parts = history.asSequence().filter { it.start >= first.start && it.start < limit && it.end in (first.end + 1)..limit }
            .sortedBy { it.start }
        for (part in parts) {
            if (part.start > end + 120000L) break
            if (part.end > end && Catchup.available(replay.channel, part, now) && matches(part)) end = part.end
        }
        return if (end == first.end) replay else replay.copy(programme = first.copy(end = end))
    }

    /** Refresh a cached choice against the channel's current guide before its archive URL is built. */
    fun extend(game: SportsGame, replay: SportsReplay, history: List<Programme>, now: Long): SportsReplay {
        val teams = game.teams.map { it.id }.toSet()
        return extend(replay, history, now) { part -> SportsGuide.teams(part, game.teams.first().league)?.map { it.id }?.toSet() == teams }
    }

    /** Provider histories belong to a stream ID, even when XMLTV IDs are shared. */
    fun findListings(game: SportsGame, guide: Guide, listings: Map<String, List<Programme>>, now: Long): List<SportsReplay> =
        rank(guide.channels.asSequence().filter { listings.containsKey(it.id) }.flatMap { channel ->
            find(game, Guide(listOf(channel), mapOf(guide.key(channel) to listings.getValue(channel.id))), now).asSequence()
        }.toList())
    /** Live-channel quality is a preference for its archive, never an eligibility rule. */
    fun rank(choices: List<SportsReplay>, quality: Map<String, VideoInfo> = emptyMap(), favorites: Set<String> = emptySet()): List<SportsReplay> {
        val feeds = linkedMapOf<String, SportsReplay>()
        for (choice in choices) {
            val current = feeds[choice.channel.id]
            if (current == null || current.programme.start == choice.programme.start && choice.programme.end > current.programme.end) feeds[choice.channel.id] = choice
        }
        return feeds.values.sortedWith(compareByDescending<SportsReplay> { it.channel.quality(quality[it.channel.id])?.height ?: 0 }
            .thenByDescending { SportsStreams.preferenceRank(it.channel, quality[it.channel.id]) }
            .thenByDescending { it.channel.quality(quality[it.channel.id])?.fps?.takeIf { fps -> fps.isFinite() && fps > 0f } ?: 0f }
            .thenByDescending { it.channel.id in favorites }
            .thenByDescending { it.expires })
    }
    fun best(choices: List<SportsReplay>, quality: Map<String, VideoInfo> = emptyMap(), favorites: Set<String> = emptySet()): SportsReplay? =
        rank(choices, quality, favorites).firstOrNull()
    fun retained(choices: List<SportsReplay>, channels: Map<String, Channel>, now: Long): List<SportsReplay> = choices.mapNotNull { replay ->
        channels[replay.channel.id]?.takeIf { it.url == replay.channel.url && Catchup.available(it, replay.programme, now) }
            ?.let { SportsReplay(it, replay.programme) }
    }
    /**
     * Without an archived listing: the streams that carried the game live (its guide listing or a channel named for it)
     * and other quality versions of them, when the provider keeps catch-up on that channel. A 720p copy with catch-up
     * stands in for a 4K one without. A version whose own listing shows something else at the start is left out. The
     * game's own times stand in for the listing: from its start to [finished] (when the scores showed it end), or failing
     * that a generous length for its sport, so the viewer can scrub to the end.
     */
    fun fromFeeds(game: SportsGame, channels: List<Channel>, feeds: Set<String>, listings: (Channel) -> List<Programme>, finished: Long?, now: Long): List<SportsReplay> {
        // Seen to finish moments ago: the archive may not hold the end yet.
        if (feeds.isEmpty() || finished != null && now - finished < 10 * 60000L) return emptyList()
        val window = window(game, finished, now) ?: return emptyList()
        val evidenced = channels.filter { it.id in feeds }
        val keys = evidenced.mapNotNull { StartOvers.feedKey(it.name).takeIf { key -> key.length >= 3 } }.toSet()
        val siblings = if (keys.isEmpty()) emptyList() else channels.filter { it.id !in feeds && eligible(game, it, now) && StartOvers.feedKey(it.name) in keys }
        fun agrees(channel: Channel) = listings(channel).firstOrNull { window.start + 60000L >= it.start && window.start + 60000L < it.end }
            ?.let { StartOvers.sameProgramme(it, game.title, game) } ?: true
        return rank((evidenced + siblings.filter(::agrees)).distinctBy { it.id }.mapNotNull { channel ->
            window.copy(channel = channel.id).takeIf { eligible(game, channel, now) && Catchup.available(channel, it, now) }?.let { SportsReplay(channel, it) }
        })
    }
    /** The game's start to its end: seen in the scores, a field event's own end, or a long game of its sport. */
    internal fun window(game: SportsGame, finished: Long?, now: Long): Programme? {
        val start = game.start.takeIf { it > 0 } ?: return null
        val league = SportsLeagues.byId[game.leagueId]
        val end = when {
            finished != null && finished > start -> finished + 10 * 60000L
            league?.fights == true -> start + 6 * 3600000L
            league?.field == true -> game.end.takeIf { it - start in 1..8 * 3600000L } ?: return null
            else -> start + longGame(league)
        }.coerceAtMost(now - StartOvers.EDGE_MS)
        return if (end - start >= 30 * 60000L) Programme("", game.title, start, end) else null
    }
    /** A long game of its sport, overtime or extra time included. */
    private fun longGame(league: SportsLeague?): Long {
        val path = league?.path.orEmpty()
        return 60000L * when {
            path.startsWith("football/college") -> 255
            path.startsWith("football/") -> 240
            path.startsWith("baseball/") -> 225
            path.startsWith("basketball/") || path.startsWith("hockey/") || path.startsWith("australian-football/") -> 180
            path.startsWith("soccer/") -> 165
            path.startsWith("rugby") -> 135
            else -> 240
        }
    }
    /**
     * The game within the listing it was found in. Some guides list a game as one long block (four hours or more for a
     * two-hour match, with the build-up before it or a repeat joined after it), which left the viewer hunting for kick-off in
     * a file that was slow to seek: the archive is asked for from just before the start to a generous end instead. A shorter
     * listing, and one that starts after the game did (a delayed broadcast), keep their own times. Races, tournaments and
     * fight nights have no single start, so they keep theirs too.
     */
    fun game(game: SportsGame, listing: Programme, finished: Long? = null): Programme {
        val league = SportsLeagues.byId[game.leagueId]
        if (game.start <= 0 || league?.events == true) return listing
        val start = maxOf(listing.start, game.start - LEAD_IN_MS)
        val shown = maxOf(listing.start, game.start)
        val seen = finished?.takeIf { it > game.start && listing.start <= game.start }?.plus(10 * 60000L)
        // Overtime runs on in most sports, a soccer match not past extra time and penalties: too much is better than no ending.
        val margin = if (league?.path.orEmpty().startsWith("soccer/")) 15 * 60000L else 60 * 60000L
        val end = minOf(listing.end, seen ?: (shown + longGame(league) + margin))
        return if (end - start < 30 * 60000L) listing else listing.copy(start = start, end = end)
    }
    private const val LEAD_IN_MS = 5 * 60000L
    /** Search the archive inventory, prioritizing broadcasters/teams without excluding other feeds. */
    fun candidates(game: SportsGame, guide: Guide, favorites: Set<String>, now: Long, limit: Int = 6, knownFeeds: Set<String> = emptySet(), leads: Set<String> = emptySet()): List<Channel> {
        data class Candidate(val channel: Channel, val score: Int, val family: String)
        val teamHints = game.teams.associateWith { team -> team.aliases.map(SportsCatalog::normalize).filter { it.length >= 3 }.map { " $it " } }
        val networkKeys = game.networks.associateWith(SportsStreams::broadcasterKey)
        val groupKeys = mutableMapOf<String, String>()
        // Another quality version of a stream that carried the game may be the one that keeps catch-up.
        val versions = if (knownFeeds.isEmpty()) emptySet() else guide.channels.filter { it.id in knownFeeds }.mapNotNullTo(hashSetOf()) { StartOvers.feedKey(it.name).takeIf { key -> key.length >= 3 } }
        val league = SportsCatalog.normalize(game.teams.first().league)
        fun candidate(channel: Channel): Candidate {
            val name = channel.sportsKey
            val teams = game.teams.filter { team -> teamHints.getValue(team).any { it in name } }
            val networks = game.networks.filter { SportsStreams.broadcasterMatchesKey(networkKeys.getValue(it), channel) }
            val context = groupKeys.getOrPut(channel.group) { SportsCatalog.normalize(channel.group) } + " " + name.trim()
            val score = (if (channel.id in knownFeeds) 1000 else if (versions.isNotEmpty() && StartOvers.feedKey(channel.name) in versions) 500 else if (channel.id in leads) 250 else 0) + teams.size * 4 + (if (networks.isNotEmpty()) 2 else 0) + (if (" $league " in " $context ") 1 else 0)
            val family = networks.firstOrNull()?.let(SportsCatalog::normalize) ?: teams.joinToString { it.id }.ifBlank { context }
            return Candidate(channel, score, family)
        }
        val sorted = Catchup.channels(guide).asSequence().filter { eligible(game, it, now) }.map(::candidate)
            .sortedWith(compareByDescending<Candidate> { it.score }.thenByDescending { it.channel.quality(null)?.height ?: 0 }
                .thenByDescending { SportsStreams.preferenceRank(it.channel, null) }.thenByDescending { it.channel.id in favorites }).toList()
        // Share the budget between broadcasters and rate/resolution variants.
        // A shared EPG ID never proves that two provider archives are interchangeable.
        val varied = sorted.groupBy { it.score }.values.flatMap { group ->
            group.distinctBy { entry ->
                val info = entry.channel.quality(null)
                Triple(entry.family, info?.height ?: 0, info?.fps?.takeIf { it.isFinite() && it > 0f }?.let(FrameRateFilter::bucket) ?: -1)
            } + group
        }
        return varied.distinctBy { it.channel.id }.take(limit.coerceIn(1, Importers.MAX_CHANNELS)).map { it.channel }
    }
}

/** Which scores the viewer keeps hidden: finished games, games still being played, or both. */
data class SportsSpoilers(val completed: Boolean = false, val live: Boolean = false) {
    fun hides(game: SportsGame) = completed && game.state == "post" || live && (game.state == "in" || game.state == "hold")
}

/** [hidden] is the result of [SportsSpoilers.hides] for the game shown. */
object SportsText {
    fun score(game: SportsGame, hidden: Boolean) = if (hidden) game.title else game.scoreLine
    // A race, tournament or fight night's live status names its leaders, so a hidden one only says it is on.
    // A team game's clock ("Q3 5:12") stays: it gives away nothing.
    fun clock(game: SportsGame, hidden: Boolean) = if (hidden && (SportsLeagues.field(game.leagueId) || SportsLeagues.fights(game.leagueId))) "" else game.status
    fun status(game: SportsGame, hidden: Boolean, now: Long) = when {
        !hidden -> game.statusLine(now)
        game.state == "post" -> "Completed"
        else -> game.copy(status = clock(game, true)).statusLine(now)
    }
}
