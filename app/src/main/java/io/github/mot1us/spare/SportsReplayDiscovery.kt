package io.github.mot1us.spare

import android.os.Handler
import android.os.Looper
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Metadata-only archive checks. Call lifecycle/update methods on the main thread. */
class SportsReplayDiscovery internal constructor(
    private val onResult: (String, Int, SportsGame, List<SportsReplay>, Boolean) -> Unit,
    private val onChecking: (String?) -> Unit,
    private val post: ((() -> Unit) -> Unit)? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val load: (Source, Channel, Int) -> List<Programme> = Catchup::load,
    private val budgetMs: Long = 3500,
    private val canLoad: (Source, Channel) -> Boolean = { selected, channel -> selected.kind == "xtream" && channel.nativeId.matches(XTREAM_ID) },
    private val knownFeeds: (SportsGame) -> Set<String> = { emptySet() },
    /** Other streams found for the game while it was live: searched next, for a listing that shows it. */
    private val leads: (SportsGame) -> Set<String> = { emptySet() },
    /** When the scores showed the game end, if this session saw it. */
    private val finished: (SportsGame) -> Long? = { null },
) {
    private val handler = if (post == null) Handler(Looper.getMainLooper()) else null
    private fun main(block: () -> Unit) { if (post != null) post.invoke(block) else handler!!.post(block) }
    private fun pool(count: Int, name: String) = Executors.newFixedThreadPool(count) { task ->
        Thread({ runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }; task.run() }, name).apply { priority = Thread.MIN_PRIORITY }
    } as ThreadPoolExecutor
    private val worker = pool(1, "spare-replay")
    private val metadata = pool(2, "spare-replay-metadata")
    private data class ArchiveKey(val source: String, val channel: String, val guide: String, val url: String)
    private data class History(val at: Long, val entries: List<Programme>)
    private data class Checked(val at: Long, val signature: String, val complete: Boolean, val found: Boolean, val progressed: Boolean, val seen: Set<String>, val programmes: Map<String, List<Programme>>, val rounds: Int)
    private data class Inventory(val signature: String, val known: Set<String>, val leads: Set<String>, val channels: List<Channel>)
    private val inventories = linkedMapOf<String, Inventory>()
    private data class Outcome(val replays: List<SportsReplay>, val complete: Boolean, val history: Map<ArchiveKey, History> = emptyMap(), val progressed: Boolean = false, val seen: Set<String> = emptySet(), val inventory: Inventory? = null,
        val shared: Map<String, List<SportsReplay>> = emptyMap())
    private data class Loaded(val channel: Channel, val history: History?)
    private val history = linkedMapOf<ArchiveKey, History>()
    private val checked = linkedMapOf<String, Checked>()
    private var source: Source? = null
    private var generation = 0
    private var lineup: List<Channel>? = null
    private var guide = Guide.EMPTY
    private var games = emptyList<SportsGame>()
    private var active = false
    private var held = false
    private var closed = false
    private var epoch = 0
    private var task: Future<*>? = null
    private var running: SportsGame? = null
    var checkingKey: String? = null
        private set
    val checkedKeys: Set<String> get() {
        val at = now()
        return checked.filterValues { it.complete && at - it.at in 0 until HISTORY_MS }.keys.toSet()
    }

    /** Looked for long enough to say so: the deeper search goes on, but the card stops showing that it is looking. */
    val triedKeys: Set<String> get() {
        val at = now()
        return checked.filterValues { !it.found && settled(it) && at - it.at in 0 until HISTORY_MS }.keys.toSet()
    }
    private fun settled(value: Checked) = value.complete || value.rounds >= SETTLED_ROUNDS || value.rounds > 0 && !value.progressed

    fun update(source: Source?, generation: Int, guide: Guide, games: List<SportsGame>, focused: SportsGame?, active: Boolean) {
        if (closed) return
        // Guide programme refreshes reuse the lineup. A replaced lineup/source rejects
        // in-flight callbacks and old negative results before the next check starts.
        if (this.source != source || this.generation != generation || lineup !== guide.channels) {
            cancel(); history.clear(); checked.clear(); inventories.clear()
            this.source = source; this.generation = generation; lineup = guide.channels
            publishChecking(null, force = true)
        }
        this.guide = guide
        this.games = targets(games, focused, now())
        this.active = active && source != null; held = false
        if (!this.active) { pause(); return }
        val priority = focused?.takeIf { candidate -> this.games.any { it.key == candidate.key } && rounds(candidate) == 0 && due(candidate) }
        if (running?.let { current -> this.games.none { it.key == current.key } || priority != null && priority.key != current.key } == true) cancel()
        advance()
    }

    private fun signature(game: SportsGame) = "${game.start}:${game.teams.joinToString { it.id }}:${game.networks.joinToString()}"
    private fun due(game: SportsGame): Boolean {
        val previous = checked[game.key] ?: return true
        val age = now() - previous.at
        return previous.signature != signature(game) || !previous.found && previous.complete && previous.programmes !== guide.programmes ||
            age !in 0 until if (previous.complete && previous.found) HISTORY_MS else if (previous.progressed && !previous.complete) 0L else RETRY_MS
    }
    private fun rounds(game: SportsGame) = checked[game.key]?.takeIf { it.signature == signature(game) }?.rounds ?: 0
    /** Games take turns: one game's search through the whole archive used to hold back every other card. */
    private fun next() = games.filter(::due).minByOrNull(::rounds)
    private fun publishChecking(key: String?, force: Boolean = false) {
        if (!force && checkingKey == key) return
        checkingKey = key
        val token = epoch
        main { if (!closed && token == epoch && checkingKey == key) onChecking(key) }
    }
    private fun advance() {
        if (!active || held || closed || running != null) return
        val selected = source ?: return
        val game = next() ?: run { publishChecking(null); return }
        val token = epoch; val sourceGeneration = generation; val snapshot = guide; val saved = history.toMap(); val inventory = inventories[game.key]
        val seen = checked[game.key]?.takeIf { it.signature == signature(game) && now() - it.at in 0 until HISTORY_MS }?.seen.orEmpty()
        val quiet = checked[game.key]?.let { !it.found && settled(it) && now() - it.at in 0 until HISTORY_MS } == true
        // The saved guide is read once per game and guide, not again for every batch of channels.
        val guideRead = inventory != null && checked[game.key]?.let { it.rounds > 0 && it.signature == signature(game) && it.programmes === snapshot.programmes } == true
        val others = games.filter { it.key != game.key && checked[it.key]?.let { value -> value.signature == signature(it) && value.found } != true }
        running = game; if (!quiet) publishChecking(game.key)
        task = worker.submit {
            val outcome = try { discover(selected, snapshot, game, saved, seen, inventory, guideRead, others) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); return@submit }
            catch (_: Exception) { Outcome(emptyList(), false) }
            if (Thread.currentThread().isInterrupted) return@submit
            main {
                if (closed || !active || token != epoch || running?.key != game.key) return@main
                running = null; task = null
                history.putAll(outcome.history)
                while (history.size > 128 || history.values.sumOf { it.entries.size } > 16000) history.remove(history.keys.first())
                outcome.inventory?.let { inventories[game.key] = it }
                while (inventories.size > 8 || inventories.size > 1 && inventories.values.sumOf { it.channels.size } > 32000) inventories.remove(inventories.keys.first())
                checked[game.key] = Checked(now(), signature(game), outcome.complete, outcome.replays.isNotEmpty(), outcome.progressed, seen + outcome.seen, snapshot.programmes, rounds(game) + 1)
                val found = share(others, outcome, snapshot)
                while (checked.size > 256) checked.remove(checked.keys.first())
                if (next()?.key != game.key) publishChecking(null)
                onResult(selected.id, sourceGeneration, game, outcome.replays, outcome.complete)
                found.forEach { (other, replays) -> if (!closed && lineup === snapshot.channels) onResult(selected.id, sourceGeneration, other, replays, true) }
                advance()
            }
        }
    }

    /** A channel's listing answers for every final on screen, so no other game asks the provider for it again. */
    private fun share(others: List<SportsGame>, outcome: Outcome, snapshot: Guide): List<Pair<SportsGame, List<SportsReplay>>> {
        if (outcome.history.isEmpty()) return emptyList()
        val ids = outcome.history.keys.mapTo(hashSetOf()) { it.channel }
        return others.mapNotNull { other ->
            val previous = checked[other.key]?.takeIf { it.signature == signature(other) && now() - it.at in 0 until HISTORY_MS }
            val replays = outcome.shared[other.key].orEmpty()
            if (replays.isNotEmpty()) {
                checked[other.key] = Checked(now(), signature(other), true, true, false, previous?.seen.orEmpty() + ids, snapshot.programmes, previous?.rounds ?: 0)
                other to replays
            } else {
                if (previous?.complete != true) checked[other.key] = previous?.copy(seen = previous.seen + ids)
                    ?: Checked(now(), signature(other), false, false, true, ids, snapshot.programmes, 0)
                null
            }
        }
    }

    private fun discover(source: Source, guide: Guide, game: SportsGame, saved: Map<ArchiveKey, History>, seen: Set<String>, previous: Inventory?,
        guideRead: Boolean, others: List<SportsGame>): Outcome {
        val at = now()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        val known = knownFeeds(game); val other = leads(game)
        val inventory = previous?.takeIf { it.signature == signature(game) && it.known == known && it.leads == other }
            ?: Inventory(signature(game), known, other, SportsReplays.candidates(game, guide, emptySet(), at, limit = Importers.MAX_CHANNELS, knownFeeds = known, leads = other))
        val archiveGuide = guide.copy(channels = inventory.channels)
        val local = if (guideRead && inventory === previous) emptyList() else SportsReplays.find(game, archiveGuide, at)
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        if (local.isNotEmpty()) return Outcome(local, true, inventory = inventory)
        val candidates = inventory.channels.filter { canLoad(source, it) }
        val listings = linkedMapOf<Channel, List<Programme>>()
        val fresh = linkedMapOf<ArchiveKey, History>()
        val missing = candidates.filter { channel ->
            val cached = saved[key(source, channel)]?.takeIf { at - it.at in 0 until HISTORY_MS }
            if (cached != null) listings[channel] = cached.entries
            cached == null && channel.id !in seen
        }
        val cached = SportsReplays.findListings(game, archiveGuide, listings.filterKeys { it.id !in seen }.mapKeys { it.key.id }, at)
        if (cached.isNotEmpty()) return Outcome(cached, true, inventory = inventory)
        val targets = missing.filter { it.id in known }.takeIf { it.isNotEmpty() }?.take(6) ?: missing.take(6)
        var complete = missing.size <= targets.size
        val completion = ExecutorCompletionService<Loaded>(metadata)
        val jobs = mutableListOf<Future<Loaded>>()
        try {
            for (channel in targets) jobs.add(completion.submit(java.util.concurrent.Callable {
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0 || Thread.currentThread().isInterrupted) return@Callable Loaded(channel, null)
                val entries = runCatching { load(source, channel, minOf(1200L, left).toInt().coerceAtLeast(1)) }.getOrNull()
                Loaded(channel, entries?.let { History(now(), it.take(2000)) })
            }))
            var remaining = jobs.size
            while (remaining > 0) {
                val left = deadline - System.nanoTime()
                if (left <= 0) { complete = false; break }
                val result = completion.poll(left, TimeUnit.NANOSECONDS)?.get()
                if (result == null) { complete = false; break }
                remaining--
                if (result.history == null) complete = false else {
                    listings[result.channel] = result.history.entries
                    fresh[key(source, result.channel)] = result.history
                    val ready = SportsReplays.find(game, Guide(listOf(result.channel), mapOf(guide.key(result.channel) to result.history.entries)), at)
                    if (ready.isNotEmpty()) {
                        // Keep replies that already completed, without waiting for slower feeds.
                        jobs.filter { it.isDone && !it.isCancelled }.forEach { finished ->
                            runCatching { finished.get() }.getOrNull()?.let { loaded -> loaded.history?.let { value ->
                                listings[loaded.channel] = value.entries; fresh[key(source, loaded.channel)] = value
                            } }
                        }
                        return Outcome(ready, true, fresh, seen = seen + listings.keys.map { it.id }, inventory = inventory, shared = matches(others, guide, listings, fresh, source, at))
                    }
                }
            }
        } finally { jobs.forEach { it.cancel(true) }; metadata.purge() }
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        // Two variants sharing an XMLTV key can have different provider archives.
        // Match each response only against the exact channel that supplied it.
        val found = SportsReplays.rank(listings.filterKeys { it.id !in seen }.flatMap { (channel, entries) ->
            SportsReplays.find(game, Guide(listOf(channel), mapOf(guide.key(channel) to entries)), at)
        }).ifEmpty {
            // No listing shows the game: a stream that carried it live, with catch-up, plays it by the game's own times.
            val loaded = listings.mapKeys { it.key.id }
            SportsReplays.fromFeeds(game, guide.channels, known, { loaded[it.id] ?: guide.programmes[guide.key(it)].orEmpty() }, finished(game), at)
        }
        return Outcome(found, complete || found.isNotEmpty(), fresh,
            found.isEmpty() && missing.size > jobs.size && fresh.isNotEmpty(), seen + listings.keys.map { it.id }, inventory, matches(others, guide, listings, fresh, source, at))
    }
    private fun matches(others: List<SportsGame>, guide: Guide, listings: Map<Channel, List<Programme>>, fresh: Map<ArchiveKey, History>, source: Source, at: Long): Map<String, List<SportsReplay>> {
        val loaded = listings.filterKeys { key(source, it) in fresh }
        return others.associate { other ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            other.key to SportsReplays.rank(loaded.flatMap { (channel, entries) -> SportsReplays.find(other, Guide(listOf(channel), mapOf(guide.key(channel) to entries)), at) })
        }
    }
    fun remember(selected: Source, sourceGeneration: Int, snapshot: Guide, listings: Map<String, List<Programme>>) {
        if (closed || source != selected || generation != sourceGeneration || lineup !== snapshot.channels) return
        snapshot.channels.filter { listings.containsKey(it.id) }.forEach { channel -> history[key(selected, channel)] = History(now(), listings.getValue(channel.id).take(2000)) }
        while (history.size > 128 || history.values.sumOf { it.entries.size } > 16000) history.remove(history.keys.first())
        checked.replaceAll { _, value -> if (value.found) value else value.copy(complete = false, progressed = true) }
    }
    fun cachedListings(selected: Source, sourceGeneration: Int): Map<String, List<Programme>> {
        if (closed || source != selected || generation != sourceGeneration) return emptyMap()
        val at = now()
        return history.filter { (key, value) -> key.source == selected.id && at - value.at in 0 until HISTORY_MS }
            .mapKeys { it.key.channel }.mapValues { it.value.entries }
    }
    private fun key(source: Source, channel: Channel) = ArchiveKey(source.id, channel.id, channel.guideId.ifBlank { channel.id }, channel.url)
    private fun cancel() {
        ++epoch; task?.cancel(true); task = null; running = null
        worker.purge(); metadata.purge(); publishChecking(null)
    }
    /** Starts nothing new for now (a key, a rebuffering picture); the batch under way finishes and keeps what it finds. */
    fun hold() { held = true }
    fun pause() { active = false; cancel() }
    fun close() { if (closed) return; pause(); closed = true; worker.shutdownNow(); metadata.shutdownNow(); handler?.removeCallbacksAndMessages(null); history.clear(); checked.clear(); inventories.clear() }
    companion object {
        internal const val HISTORY_MS = 10 * 60000L
        /** Batches of a game's most likely channels before its card says no replay was found yet. */
        private const val SETTLED_ROUNDS = 3
        private const val RETRY_MS = 60000L
        private val XTREAM_ID = Regex("xc:[0-9]{1,20}")
        internal fun targets(games: List<SportsGame>, focused: SportsGame?, now: Long) = (listOfNotNull(focused) + games).asSequence()
            .filter { it.state == "post" && it.start in 1..now }.distinctBy { it.key }.take(256).toList()
    }
}
