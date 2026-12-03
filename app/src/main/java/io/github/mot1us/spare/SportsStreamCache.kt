package io.github.mot1us.spare

/** Session-only coverage evidence. Never stores a player or assumes that a stream is online. */
class SportsStreamCache(private val capacity: Int = 128, private val lifetimeMs: Long = 120000, private val clock: () -> Long = System::currentTimeMillis) {
    companion object { const val KICKOFF_CARRY_MS = 15 * 60000L }
    enum class Peek(val label: String) {
        HIT("hit"), NO_CONTEXT("miss: no context"), LINEUP("miss: lineup changed"),
        INELIGIBLE("miss: game not eligible"), NO_ENTRY("miss: no entry"), SIGNATURE("miss: game changed"),
        DISPLAY_EXPIRED("miss: display expired"), GUIDE_CHANGED("miss: guide changed"),
        COVERAGE_EXPIRED("miss: coverage expired"), STALE("miss: stale"), NOT_READY("miss: not ready to tune"),
    }
    class Context(val source: String, val generation: Int, val guide: Guide, val favorites: Set<String>)
    data class Match(val game: SportsGame, val warmed: Map<String, List<Programme>> = emptyMap(), val autoReady: Boolean = true, val upgradeChecked: Boolean = false) {
        fun current(game: SportsGame) = copy(game = game.copy(broadcasts = this.game.broadcasts,
            candidates = this.game.candidates, titleMatches = this.game.titleMatches, coverageComplete = this.game.coverageComplete))
        fun confirmed(now: Long) = game.titleMatches.isNotEmpty() || game.broadcasts.any { game.upcoming(now) || now in it.programme.start until it.programme.end }
        fun needsUpgrade(filters: GuideFilters, quality: Map<String, VideoInfo>, now: Long): Boolean =
            !upgradeChecked && confirmed(now) && SportsStreams.confirmationFloor(game, filters, quality, now)?.let { it >= 0 } == true

        /** A click can use new EPG for already-known alternatives without scanning the lineup. */
        fun withCandidateGuide(previous: Guide, current: Guide, now: Long, trace: SportsClickTrace? = null): Match {
            if (previous.programmes === current.programmes || game.candidates.isEmpty()) return this
            val changed = game.candidates.filter { channel ->
                val key = current.key(channel)
                current.programmes[key] != previous.programmes[key]
            }
            if (changed.isEmpty()) return this
            val entries = changed.associate { current.key(it) to current.programmes[current.key(it)].orEmpty() }
            val extra = SportsSchedule.match(game, Guide(changed, entries), emptySet(), now, trace = trace)
            if (extra.broadcasts.isEmpty() && extra.titleMatches.isEmpty()) return this
            return retainCoverage(copy(game = extra))
        }

        /** Keep already-found coverage when an older/local-only worker finishes later. */
        fun retainCoverage(other: Match): Match {
            val broadcasts = (game.broadcasts + other.game.broadcasts).distinctBy { it.channel.id }
            val broadcastIds = broadcasts.mapTo(hashSetOf()) { it.channel.id }
            val titles = (game.titleMatches + other.game.titleMatches).distinctBy { it.id }.filterNot { it.id in broadcastIds }
            val ids = broadcastIds + titles.map { it.id }
            return copy(game = game.copy(broadcasts = broadcasts, titleMatches = titles,
                candidates = (game.candidates + other.game.candidates).distinctBy { it.id }.filterNot { it.id in ids }),
                warmed = other.warmed + warmed, autoReady = autoReady || other.autoReady, upgradeChecked = upgradeChecked || other.upgradeChecked)
        }
        fun needsRefresh(previous: Guide, current: Guide, now: Long, trace: SportsClickTrace? = null): Boolean {
            if (previous.channels !== current.channels && previous.channels != current.channels) return true
            if (previous.programmes === current.programmes) return false
            val channels = (game.broadcasts.map { it.channel } + game.titleMatches).distinctBy { it.id }
            val keys = channels.map { previous.key(it) }.toSet()
            val changed = keys.any { current.programmes[it] != previous.programmes[it] && current.programmes[it] != warmed[it] }
            if (changed) {
                val next = SportsSchedule.match(game, current.copy(channels = channels), emptySet(), now, trace = trace)
                fun evidence(value: SportsGame) = value.broadcasts.map { listOf(it.channel.id, it.programme.title, it.programme.start, it.programme.end) }.toSet()
                if (evidence(next) != evidence(game) || next.titleMatches != game.titleMatches) return true
            }
            // A newly loaded feed can improve an unresolved search, but must not
            // discard a confirmed game and make a click scan the whole playlist again.
            return !confirmed(now) && SportsSchedule.newlyConfirmed(game, previous, current, now, warmed.keys + keys)
        }

        fun mergeGuide(guide: Guide, now: Long): Pair<Guide, Match> {
            if (warmed.isEmpty()) return guide to this
            val retention = mutableMapOf<String, Int>()
            guide.channels.forEach { channel ->
                val key = guide.key(channel)
                if (key in warmed) retention[key] = maxOf(retention[key] ?: 0, channel.catchupDays)
            }
            val merged = warmed.mapValues { (key, entries) -> GuideHistory.merge(guide.programmes[key].orEmpty(), entries, retention[key] ?: 0, now) }
            return guide.copy(programmes = guide.programmes + merged) to copy(warmed = merged)
        }
    }
    private data class Signature(val key: String, val state: String, val start: Long, val end: Long, val teams: List<String>, val networks: List<String>)
    private data class Entry(val signature: Signature, val match: Match, val expires: Long, val displayUntil: Long, val carried: Boolean = false)
    private var context: Context? = null
    private val entries = LinkedHashMap<String, Entry>(16, .75f, true)
    private data class Published(val context: Context?, val entries: Map<String, Entry>)
    @Volatile private var published = Published(null, emptyMap())
    private fun publish() { published = Published(context, LinkedHashMap(entries)) }
    /** Historical coverage is a hint for archive lookup, never proof that a replay exists. */
    fun replayFeeds(source: String, generation: Int, game: SportsGame): Set<String> =
        replayMatch(source, generation, game)?.let { match -> (match.broadcasts.map { it.channel.id } + match.titleMatches.map { it.id }).toSet() }.orEmpty()
    /** The card's other streams (its broadcasters' channels): where an archive is looked for next, never proof of one. */
    fun replayLeads(source: String, generation: Int, game: SportsGame): Set<String> =
        replayMatch(source, generation, game)?.candidates?.mapTo(linkedSetOf()) { it.id }.orEmpty()
    private fun replayMatch(source: String, generation: Int, game: SportsGame): SportsGame? {
        val saved = published; val owner = saved.context ?: return null
        if (owner.source != source || owner.generation != generation) return null
        val match = saved.entries[game.key]?.match?.game ?: return null
        if (match.teams.map { it.id }.toSet() != game.teams.map { it.id }.toSet() || match.start != game.start) return null
        return match
    }
    /** Read-only fast path: validate only known feeds; never wait on a background scan. */
    fun peek(source: String, generation: Int, guide: Guide, favorites: Set<String>, game: SportsGame, now: Long, forAuto: Boolean = true, trace: SportsClickTrace? = null): Match? {
        val begin = trace?.peekStarted()
        val saved = published
        val owner = saved.context ?: run { trace?.peek(Peek.NO_CONTEXT, begin); return null }
        if (owner.source != source || owner.generation != generation || owner.guide.channels !== guide.channels || owner.favorites != favorites) {
            trace?.peek(Peek.LINEUP, begin); return null
        }
        if (!game.live(now) && !(game.upcoming(now) && !forAuto)) { trace?.peek(Peek.INELIGIBLE, begin); return null }
        val entry = saved.entries[game.key] ?: run { trace?.peek(Peek.NO_ENTRY, begin); return null }
        if (!fits(entry, game)) { trace?.peek(Peek.SIGNATURE, begin); return null }
        if (entry.displayUntil <= now) { trace?.peek(Peek.DISPLAY_EXPIRED, begin); return null }
        val confirmed = entry.match.confirmed(now)
        if (owner.guide.programmes !== guide.programmes && (!confirmed || entry.match.needsRefresh(owner.guide, guide, now, trace))) {
            trace?.peek(Peek.GUIDE_CHANGED, begin); return null
        }
        if (entry.match.game.broadcasts.isNotEmpty() && !confirmed) { trace?.peek(Peek.COVERAGE_EXPIRED, begin); return null }
        if (entry.expires <= now && !confirmed) { trace?.peek(Peek.STALE, begin); return null }
        if (forAuto && !entry.match.autoReady) { trace?.peek(Peek.NOT_READY, begin); return null }
        return entry.match.withCandidateGuide(owner.guide, guide, now, trace).current(game).also { trace?.peek(Peek.HIT, begin) }
    }

    private fun signature(game: SportsGame) = Signature(game.key, game.state, game.start, game.end, game.teams.map { it.id }, game.networks)
    /** An entry still describes [game]; a stream found minutes before kickoff stays valid once the game is live. */
    private fun fits(entry: Entry, game: SportsGame): Boolean {
        val now = signature(game)
        return entry.signature == now || entry.carried && entry.signature.state == "pre" && game.state == "in" && entry.signature.copy(state = "in") == now
    }
    @Synchronized fun use(source: String, generation: Int, guide: Guide, favorites: Set<String>): Context {
        val previous = context; val now = clock()
        if (previous != null && previous.source == source && previous.generation == generation && previous.guide.channels == guide.channels && previous.favorites == favorites) {
            if (previous.guide.programmes === guide.programmes && previous.guide.channels === guide.channels) return previous
            entries.entries.removeAll { (_, entry) -> entry.match.needsRefresh(previous.guide, guide, now) }
            // Incorporate only newly supplied EPG rows off-thread. Existing ready feeds
            // remain published while a full-guide download adds better alternatives.
            if (entries.values.any { it.match.confirmed(now) }) {
                val changed = guide.programmes.filter { (key, rows) -> rows != previous.guide.programmes[key] }
                val channels = guide.channels.filter { guide.key(it) in changed }
                if (channels.isNotEmpty()) {
                    val delta = Guide(channels, changed)
                    entries.replaceAll { _, entry ->
                        if (!entry.match.confirmed(now)) entry else {
                            val extra = SportsSchedule.match(entry.match.game, delta, favorites, now)
                            val original = entry.match.game
                            val broadcasts = (original.broadcasts + extra.broadcasts).distinctBy { it.channel.id }
                            val ids = broadcasts.map { it.channel.id }.toSet()
                            entry.copy(match = entry.match.copy(game = original.copy(broadcasts = broadcasts,
                                titleMatches = (original.titleMatches + extra.titleMatches).distinctBy { it.id }.filterNot { it.id in ids },
                                candidates = original.candidates.filterNot { it.id in ids })))
                        }
                    }
                }
            }
            return Context(source, generation, guide, favorites).also { context = it; publish() }
        }
        return Context(source, generation, guide, favorites).also { context = it; entries.clear(); publish() }
    }
    @Synchronized fun current(token: Context) = context === token
    @Synchronized fun get(token: Context, game: SportsGame, now: Long, forAuto: Boolean = true, allowStale: Boolean = false): Match? {
        if (context !== token || !game.live(now) && !(game.upcoming(now) && !forAuto)) return null
        val entry = entries[game.key] ?: return null
        if (entry.displayUntil <= now || !fits(entry, game)) { entries.remove(game.key); publish(); return null }
        val confirmed = entry.match.confirmed(now)
        if (entry.match.game.broadcasts.isNotEmpty() && !confirmed) return null
        // Confirmed coverage lasts for this game, not a two-minute background timer.
        // Empty/broadcaster-only searches still retry so new coverage can be discovered.
        if (entry.expires <= now && (!allowStale || forAuto) && !confirmed) return null
        return entry.match.takeIf { !forAuto || it.autoReady }?.current(game)
    }
    @Synchronized fun put(token: Context, match: Match, now: Long): Boolean {
        val active = context ?: return false
        if (Thread.currentThread().isInterrupted || !(match.game.live(now) || match.game.upcoming(now)) || !match.game.coverageComplete) return false
        if (active !== token && (active.source != token.source || active.generation != token.generation || active.guide.channels != token.guide.channels || active.favorites != token.favorites || match.needsRefresh(token.guide, active.guide, now))) return false
        val existing = entries[match.game.key]
        if (existing?.match?.autoReady == true && !match.autoReady) return false
        val found = match.game.broadcasts.isNotEmpty() || match.game.titleMatches.isNotEmpty() || match.game.candidates.isNotEmpty()
        // Scheduled matches found long before kickoff are for display and end at kickoff. A stream found in the last minutes
        // before the start (the background pass looks then) carries into the live game, so its card plays the moment it
        // starts; finding nothing beforehand does not hold back the live game's own search.
        val carried = match.game.upcoming(now) && match.game.start - now <= KICKOFF_CARRY_MS && (match.game.broadcasts.isNotEmpty() || match.game.titleMatches.isNotEmpty())
        val boundary = if (match.game.upcoming(now) && !carried) match.game.start else match.game.end
        val expires = minOf(now + lifetimeMs, boundary)
        val retained = existing?.takeIf { fits(it, match.game) && it.match.confirmed(now) }?.let { match.retainCoverage(it.match) } ?: match
        entries[match.game.key] = Entry(signature(match.game), retained, expires, if (found || retained.confirmed(now)) boundary else expires, carried)
        while (entries.size > capacity) entries.remove(entries.keys.first())
        publish(); return true
    }
    @Synchronized fun clear() { context = null; entries.clear(); publish() }
}

/** A maximum of three automatic attempts; ordinary channel changes abandon the plan. */
class SportsPlaybackPlan(val game: SportsGame, candidates: List<Channel>, val backgroundRecovery: Boolean = false) {
    internal var trace: SportsClickTrace? = null
    val candidates = candidates.distinctBy { it.id }.take(12)
    private val attempted = mutableSetOf<String>()
    var channel: Channel? = null; private set
    var accepted = false
    val attemptedIds get() = attempted.toSet()
    fun next(available: (Channel) -> Boolean): Channel? = if (attempted.size >= 3) null else candidates.firstOrNull { it.id !in attempted && available(it) }?.also {
        attempted.add(it.id); channel = it; accepted = false
    }
}
