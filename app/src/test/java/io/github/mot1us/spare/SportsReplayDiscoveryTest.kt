package io.github.mot1us.spare

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SportsReplayDiscoveryTest {
    private val initial = java.time.Instant.parse("2026-10-26T23:00:00Z").toEpochMilli()
    private val source = Source(id = "archive-fixture", name = "Fixture", kind = "xtream", url = "https://example.com", username = "user", password = "pass")
    private val game = SportsGame(listOf("nfl:SEA", "nfl:SF").map { SportsCatalog.byId.getValue(it) }, initial - 3 * 3600000,
        initial - 3600000, emptyList(), "replay", "post", networks = listOf("ESPN"), competition = "NFL")
    private val channel = Channel("xc:1", "ESPN FHD", "NFL", "https://example.com/live/user/pass/1.ts", catchupDays = 2, catchupMode = "xc")
    private fun listing(forGame: SportsGame = game) = Programme(channel.id, "NFL: Seattle Seahawks vs San Francisco 49ers", forGame.start, forGame.end)
    private data class Result(val generation: Int, val game: SportsGame, val replays: List<SportsReplay>, val checked: Boolean)
    private class MainQueue {
        val jobs = ConcurrentLinkedQueue<() -> Unit>()
        fun post(job: () -> Unit) { jobs.add(job) }
        fun drain() { while (true) (jobs.poll() ?: return).invoke() }
        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!condition() && System.nanoTime() < deadline) { drain(); Thread.yield() }
            drain(); assertTrue("Timed out waiting for replay discovery", condition())
        }
    }

    @Test fun savedHistoricalGuideConfirmsWithoutProviderRequestsOrCallbackLoops() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val checking = mutableListOf<String?>(); val calls = AtomicInteger()
        val guide = Guide(listOf(channel), mapOf(channel.id to listOf(listing())))
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) },
            checking::add, main::post, { initial }, { _, _, _ -> calls.incrementAndGet(); error("Network is unnecessary") })
        try {
            discovery.update(source, 1, guide, listOf(game), game, true)
            main.await { results.size == 1 }
            assertEquals(listOf(channel), results.single().replays.map { it.channel })
            assertTrue(results.single().checked); assertEquals(setOf(game.key), discovery.checkedKeys)
            assertTrue(checking.contains(game.key)); assertNull(checking.last())
            repeat(3) { discovery.update(source, 1, guide, listOf(game), game, true); main.drain() }
            assertEquals(1, results.size); assertEquals(0, calls.get())
        } finally { discovery.close() }
    }

    @Test fun secondaryProviderArchiveUsesScopedIdentityEvenWithAnM3uMainPlaylist() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = AtomicInteger()
        val primary = source.copy(id = "m3u-main", kind = "m3u")
        val playlists = PlaylistCatalog(primary.id).apply { configure(listOf(primary, source)) }
        val scoped = playlists.scope(source, channel)
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, candidate, _ ->
                assertEquals(source, playlists.owner(candidate)); assertEquals("xc:1", candidate.nativeId)
                calls.incrementAndGet(); listOf(listing().copy(channel = candidate.guideId))
            }, canLoad = { _, candidate -> playlists.owner(candidate)?.kind == "xtream" })
        try {
            discovery.update(primary, 1, Guide(listOf(scoped), emptyMap()), listOf(game), game, true)
            main.await { results.size == 1 }
            assertEquals(listOf(scoped), results.single().replays.map { it.channel }); assertEquals(1, calls.get())
        } finally { discovery.close() }
    }

    @Test fun focusedFinalRunsFirstAndAllDisplayedFinalsShareMetadataCache() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = AtomicInteger()
        val games = (0..11).map { game.copy(eventId = "final-$it", start = game.start - it * 600000, end = game.end - it * 600000) }
        val focused = games[10]; val guide = Guide(listOf(channel), emptyMap())
        val discovery = SportsReplayDiscovery({ _, generation, game, replays, checked -> results.add(Result(generation, game, replays, checked)) }, {},
            main::post, { initial }, { _, _, _ -> calls.incrementAndGet(); games.map(::listing) })
        try {
            discovery.update(source, 1, guide, games, focused, true)
            main.await { results.size == 12 }
            assertEquals((listOf(focused) + games.filter { it.key != focused.key }).map { it.key }, results.map { it.game.key })
            assertTrue(results.all { it.checked && it.replays.size == 1 }); assertEquals(1, calls.get())
            assertEquals(12, discovery.checkedKeys.size)
            assertTrue(SportsReplayDiscovery.targets(listOf(game.copy(state = "in"), game.copy(state = "pre")), null, initial).isEmpty())
        } finally { discovery.close() }
    }

    @Test fun sharedGuideIdentifiersNeverShareProviderArchiveEvidenceAcrossVariants() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = AtomicInteger()
        val variants = (1..2).map { channel.copy(id = "xc:$it", guideId = "espn", url = "https://example.com/live/user/pass/$it.ts") }
        val guide = Guide(variants, emptyMap())
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, candidate, _ -> calls.incrementAndGet(); if (candidate.id == "xc:2") listOf(listing()) else emptyList() })
        try {
            discovery.update(source, 1, guide, listOf(game), game, true)
            main.await { results.size == 1 }
            assertEquals(listOf("xc:2"), results.single().replays.map { it.channel.id }); assertTrue(results.single().checked)
            val completedCalls = calls.get(); assertTrue(completedCalls in 1..2)
            val next = game.copy(eventId = "another-final")
            discovery.update(source, 1, guide, listOf(next), next, true)
            main.await { results.size == 2 }
            assertEquals(listOf("xc:2"), results.last().replays.map { it.channel.id }); assertEquals(completedCalls, calls.get())
        } finally { discovery.close() }
    }

    @Test fun laterArchiveVariantsAreCheckedProgressivelyWithoutRepeatingCompletedRequests() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = AtomicInteger()
        val variants = (1..9).map { channel.copy(id = "xc:$it", url = "https://example.com/live/user/pass/$it.ts") }
        val guide = Guide(variants, emptyMap())
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, candidate, _ -> calls.incrementAndGet(); if (candidate.id == "xc:9") listOf(listing()) else emptyList() })
        try {
            discovery.update(source, 1, guide, listOf(game), game, true)
            main.await { results.any { it.replays.isNotEmpty() } }
            assertEquals("xc:9", results.last().replays.single().channel.id)
            assertTrue(calls.get() in 8..9); assertTrue(results.last().checked)
            assertTrue(discovery.cachedListings(source, 1).size in 8..9)
            assertTrue(discovery.cachedListings(source, 1).containsKey("xc:9"))
        } finally { discovery.close() }
    }

    @Test fun historyEvictionCannotRestartAProgressiveSearchForever() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = AtomicInteger()
        val variants = (1..24).map { channel.copy(id = "xc:$it", url = "https://example.com/live/user/pass/$it.ts") }
        val unrelated = listing().copy(title = "Other programme", start = game.start - 4 * 3600000, end = game.start - 3 * 3600000)
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, _, _ -> calls.incrementAndGet(); List(2000) { unrelated } })
        try {
            discovery.update(source, 1, Guide(variants, emptyMap()), listOf(game), game, true)
            main.await { results.lastOrNull()?.checked == true }
            assertEquals(24, calls.get()); assertTrue(results.last().replays.isEmpty())
            assertTrue(discovery.cachedListings(source, 1).values.sumOf { it.size } <= 16000)
        } finally { discovery.close() }
    }

    @Test fun lateGuideDataInvalidatesAnEarlierNegativeResult() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val guide = Guide(listOf(channel), emptyMap())
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, _, _ -> emptyList() })
        try {
            discovery.update(source.copy(kind = "m3u"), 1, guide, listOf(game), game, true)
            main.await { results.size == 1 }; assertTrue(results.single().replays.isEmpty())
            discovery.update(source.copy(kind = "m3u"), 1, guide.copy(programmes = mapOf(channel.id to listOf(listing()))), listOf(game), game, true)
            main.await { results.size == 2 }; assertEquals(channel, results.last().replays.single().channel)
        } finally { discovery.close() }
    }
    @Test fun archiveInventorySearchContinuesPastTheOldShortlistWithoutOpeningVideoStreams() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = AtomicInteger()
        val variants = (1..30).map { channel.copy(id = "xc:$it", name = "Feed $it", group = "Other", url = "https://example.com/live/user/pass/$it.ts") }
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, candidate, _ -> calls.incrementAndGet(); if (candidate.id == "xc:30") listOf(listing()) else emptyList() })
        try {
            discovery.update(source, 1, Guide(variants, emptyMap()), listOf(game), game, true)
            main.await { results.any { it.replays.isNotEmpty() } }
            assertEquals("xc:30", results.last().replays.single().channel.id); assertTrue(calls.get() in 29..30)
            assertTrue(results.last().checked)
        } finally { discovery.close() }
    }

    @Test fun providerFailuresRetryAfterOneMinuteAndNeverBecomeCheckedEmptyResults() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = AtomicInteger(); var clock = initial
        val guide = Guide(listOf(channel), emptyMap())
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { clock }, { _, _, _ -> if (calls.incrementAndGet() == 1) error("Offline fixture") else emptyList() })
        try {
            discovery.update(source, 1, guide, listOf(game), game, true); main.await { results.size == 1 }
            assertFalse(results.single().checked); assertTrue(discovery.checkedKeys.isEmpty())
            discovery.update(source, 1, guide.copy(programmes = mapOf("news" to listOf(listing().copy(title = "Headlines")))), listOf(game), game, true); main.drain()
            assertEquals("Unrelated EPG updates must not bypass provider-error backoff", 1, calls.get())
            clock += 59999; discovery.update(source, 1, guide, listOf(game), game, true); main.drain()
            assertEquals(1, calls.get())
            clock += 2; discovery.update(source, 1, guide, listOf(game), game, true); main.await { results.size == 2 }
            assertTrue(results.last().checked); assertTrue(results.last().replays.isEmpty()); assertEquals(setOf(game.key), discovery.checkedKeys)
        } finally { discovery.close() }
    }

    @Test fun deadlineAndConcurrencyAreBoundedWithoutMarkingTimedOutSearchUnavailable() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = AtomicInteger(); val active = AtomicInteger(); val maximum = AtomicInteger()
        val guide = Guide((1..12).map { channel.copy(id = "xc:$it", url = "https://example.com/live/user/pass/$it.ts") }, emptyMap())
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, _, timeout ->
                assertTrue(timeout in 1..1200); calls.incrementAndGet(); val concurrent = active.incrementAndGet()
                maximum.accumulateAndGet(concurrent, ::maxOf)
                try { Thread.sleep(2000); emptyList() } finally { active.decrementAndGet() }
            }, budgetMs = 120)
        try {
            val began = System.nanoTime()
            discovery.update(source, 1, guide, listOf(game), game, true); main.await { results.size == 1 }
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 2000)
            assertFalse(results.single().checked); assertTrue(discovery.checkedKeys.isEmpty())
            assertTrue(calls.get() in 1..6); assertTrue(maximum.get() in 1..2)
        } finally { discovery.close() }
    }

    @Test fun pauseAndContextReplacementRejectStaleCallbacksAndHistoricalCache() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val started = CountDownLatch(1); val release = CountDownLatch(1); val calls = AtomicInteger()
        val first = Guide(listOf(channel), emptyMap())
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, _, _ -> if (calls.incrementAndGet() == 1) { started.countDown(); release.await(2, TimeUnit.SECONDS) }; listOf(listing()) })
        try {
            discovery.update(source, 1, first, listOf(game), game, true)
            assertTrue(started.await(2, TimeUnit.SECONDS)); discovery.pause(); main.drain()
            assertNull(discovery.checkingKey); assertTrue(results.isEmpty())
            val second = Guide(listOf(channel.copy(url = "https://example.com/live/user/pass/changed.ts")), emptyMap())
            discovery.update(source, 2, second, listOf(game), game, true); release.countDown()
            main.await { results.size == 1 }
            assertEquals(2, results.single().generation); assertEquals(second.channels.single(), results.single().replays.single().channel)
            assertEquals(2, calls.get())
            // Even with the same generation, a new lineup discards prior checked/history state.
            val third = Guide(listOf(channel.copy(url = "https://example.com/live/user/pass/third.ts")), emptyMap())
            discovery.update(source, 2, third, listOf(game), game, true); main.await { results.size == 2 }
            assertEquals(third.channels.single(), results.last().replays.single().channel); assertEquals(3, calls.get())
        } finally { release.countDown(); discovery.close() }
    }
    @Test fun knownArchiveFeedIsCheckedBeforeUnrelatedInventoryAndReturnsImmediately() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = ConcurrentLinkedQueue<String>()
        val others = (1..40).map { channel.copy(id = "xc:$it", name = "ESPN $it") }
        val known = channel.copy(id = "xc:99", name = "Event feed", reportedQuality = VideoInfo(1280, 720, 30f))
        val noArchive = channel.copy(id = "xc:100", catchupDays = 0)
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, candidate, _ -> calls.add(candidate.id); listOf(listing()) }, knownFeeds = { setOf(known.id, noArchive.id) })
        try {
            discovery.update(source, 1, Guide(others + known + noArchive, emptyMap()), listOf(game), game, true)
            main.await { results.any { it.replays.isNotEmpty() } }
            assertEquals(listOf(known.id), calls.toList()); assertEquals(known, results.last().replays.single().channel)
        } finally { discovery.close() }
    }
    @Test fun unrelatedEpgUpdatesKeepProgressAndOneCheckingStateAcrossArchiveBatches() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = ConcurrentLinkedQueue<String>(); val checking = mutableListOf<String?>()
        val channels = (1..18).map { channel.copy(id = "xc:$it", url = "https://example.com/live/user/pass/$it.ts") }
        var guide = Guide(channels, emptyMap()); var discovery: SportsReplayDiscovery? = null
        val unrelated = listing().copy(title = "Other programme", start = game.start - 4 * 3600000, end = game.start - 3 * 3600000)
        discovery = SportsReplayDiscovery({ _, generation, checkedGame, replay, checked ->
            results.add(Result(generation, checkedGame, replay, checked))
            if (!checked) { guide = guide.copy(programmes = guide.programmes + ("news:${results.size}" to listOf(unrelated))); discovery!!.update(source, 1, guide, listOf(game), game, true) }
        }, checking::add, main::post, { initial }, { _, candidate, _ -> calls.add(candidate.id); if (candidate.id == "xc:18") listOf(listing()) else List(2000) { unrelated } })
        try {
            discovery.update(source, 1, guide, listOf(game), game, true)
            main.await { results.any { it.replays.isNotEmpty() } }
            assertTrue(calls.size in 17..18); assertEquals(calls.size, calls.toSet().size)
            assertEquals(1, checking.count { it == game.key }); assertNull(checking.last())
        } finally { discovery.close() }
    }

    @Test fun gamesTakeTurnsAndShareEveryListingSoOneSearchNeverHoldsBackTheRest() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = ConcurrentLinkedQueue<String>(); var foundAfter = 0
        val feeds = (1..60).map { channel.copy(id = "xc:$it", name = "Feed $it", group = "Other", url = "https://example.com/live/user/pass/$it.ts") }
        val second = game.copy(eventId = "second", teams = listOf("nfl:DAL", "nfl:NYG").map { SportsCatalog.byId.getValue(it) }, start = game.start - 600000)
        val unrelated = listing().copy(title = "Other programme", start = game.start - 4 * 3600000, end = game.start - 3 * 3600000)
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked ->
            results.add(Result(generation, game, replay, checked)); if (game.key == second.key && replay.isNotEmpty()) foundAfter = calls.size }, {},
            main::post, { initial }, { _, candidate, _ -> calls.add(candidate.id)
                if (candidate.id == "xc:3") listOf(listing().copy(title = "NFL: Dallas Cowboys vs New York Giants", start = second.start, end = second.end)) else listOf(unrelated) })
        try {
            discovery.update(source, 1, Guide(feeds, emptyMap()), listOf(game, second), game, true)
            // The first game is on no channel. Its own first batch already answers for the second one.
            main.await { results.any { it.game.key == second.key && it.replays.isNotEmpty() } }
            assertEquals(6, foundAfter)
            main.await { discovery.checkedKeys.contains(game.key) }
            assertEquals("No channel is asked twice", calls.size, calls.toSet().size); assertEquals(60, calls.size)
        } finally { discovery.close() }
    }
    @Test fun aCardStopsLookingAfterItsLikelyChannelsOrAFailureWhileTheSearchGoesOn() {
        val main = MainQueue(); var rounds = 0; val checking = mutableListOf<String?>(); var atThird: Set<String>? = null; var failed: Set<String>? = null
        val feeds = (1..60).map { channel.copy(id = "xc:$it", name = "Feed $it", group = "Other", url = "https://example.com/live/user/pass/$it.ts") }
        val unrelated = listing().copy(title = "Other programme", start = game.start - 4 * 3600000, end = game.start - 3 * 3600000)
        lateinit var discovery: SportsReplayDiscovery
        discovery = SportsReplayDiscovery({ _, _, _, _, _ -> if (++rounds == 3) atThird = discovery.triedKeys }, checking::add, main::post, { initial }, { _, _, _ -> listOf(unrelated) })
        try {
            discovery.update(source, 1, Guide(feeds, emptyMap()), listOf(game), game, true)
            main.await { discovery.checkedKeys.contains(game.key) }
            assertEquals(setOf(game.key), atThird); assertTrue(rounds >= 10)
            assertNull("The deeper search shows no bar", checking.last())
        } finally { discovery.close() }
        val broken = SportsReplayDiscovery({ _, _, _, _, _ -> failed = emptySet() }, {}, main::post, { initial }, { _, _, _ -> error("Offline fixture") })
        try {
            broken.update(source, 1, Guide(listOf(channel), emptyMap()), listOf(game), game, true)
            main.await { failed != null }
            assertEquals("A provider that does not answer leaves no bar", setOf(game.key), broken.triedKeys); assertTrue(broken.checkedKeys.isEmpty())
        } finally { broken.close() }
    }
    @Test fun otherStreamsAndOtherVersionsOfTheLiveStreamAreCheckedBeforeTheRestOfTheArchive() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val calls = ConcurrentLinkedQueue<String>()
        val others = (1..40).map { channel.copy(id = "xc:$it", name = "ESPN $it", url = "https://example.com/live/user/pass/$it.ts") }
        val live = channel.copy(id = "xc:90", name = "4K: Arena Sports UHD", catchupDays = 0)
        val version = channel.copy(id = "xc:91", name = "Arena Sports HD", group = "Other")
        val lead = channel.copy(id = "xc:92", name = "Regional Feed", group = "Other")
        val versionAsked = CountDownLatch(1)
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, candidate, _ -> calls.add(candidate.id)
                // Both are asked at once, two at a time: the answer that settles it waits until the other has been asked.
                if (candidate.id == version.id) versionAsked.countDown()
                if (candidate.id == lead.id) { versionAsked.await(2, TimeUnit.SECONDS); listOf(listing()) } else listOf(listing().copy(title = "Other programme")) },
            knownFeeds = { setOf(live.id) }, leads = { setOf(lead.id) })
        try {
            discovery.update(source, 1, Guide(others + live + version + lead, emptyMap()), listOf(game), game, true)
            main.await { results.any { it.replays.isNotEmpty() } }
            assertEquals(lead, results.last().replays.single().channel)
            assertTrue("Asked ${calls.toList()}", calls.size <= 6 && version.id in calls)
        } finally { discovery.close() }
    }
    @Test fun holdingKeepsTheBatchUnderWayAndStartsNoOther() {
        val main = MainQueue(); val results = mutableListOf<Result>(); val started = CountDownLatch(1); val release = CountDownLatch(1); val calls = AtomicInteger()
        val feeds = (1..12).map { channel.copy(id = "xc:$it", url = "https://example.com/live/user/pass/$it.ts") }
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, _, _ -> calls.incrementAndGet(); started.countDown(); release.await(2, TimeUnit.SECONDS); emptyList() })
        try {
            discovery.update(source, 1, Guide(feeds, emptyMap()), listOf(game), game, true)
            assertTrue(started.await(2, TimeUnit.SECONDS)); discovery.hold(); release.countDown()
            main.await { results.size == 1 }; Thread.sleep(100); main.drain()
            assertEquals(6, calls.get()); assertEquals(1, results.size)
            discovery.update(source, 1, Guide(feeds, emptyMap()).copy(channels = feeds), listOf(game), game, true)
            main.await { results.last().checked }; assertEquals(12, calls.get())
        } finally { release.countDown(); discovery.close() }
    }

    @Test fun withNoListingAnywhereTheStreamThatCarriedTheGameLiveIsItsReplay() {
        val main = MainQueue(); val results = mutableListOf<Result>()
        val event = channel.copy(id = "xc:7", name = "NFL 05: Seahawks vs 49ers")
        val discovery = SportsReplayDiscovery({ _, generation, game, replay, checked -> results.add(Result(generation, game, replay, checked)) }, {},
            main::post, { initial }, { _, _, _ -> emptyList() }, knownFeeds = { setOf(event.id) }, finished = { initial - 40 * 60000L })
        try {
            discovery.update(source, 1, Guide(listOf(channel, event), emptyMap()), listOf(game), game, true)
            main.await { results.size == 1 }
            val replay = results.single().replays.single()
            assertEquals(event.id, replay.channel.id); assertEquals(game.start, replay.programme.start); assertEquals(initial - 30 * 60000L, replay.programme.end)
            assertTrue(results.single().checked)
        } finally { discovery.close() }
    }
}
