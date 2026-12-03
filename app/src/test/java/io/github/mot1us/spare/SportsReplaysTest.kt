package io.github.mot1us.spare

import org.junit.Assert.*
import org.junit.Test

class SportsReplaysTest {
    private val now = java.time.Instant.parse("2026-10-26T23:00:00Z").toEpochMilli()
    private val game = SportsGame(listOf("nfl:SEA", "nfl:SF").map { SportsCatalog.byId.getValue(it) }, now - 3 * 3600000, now - 3600000, emptyList(), "replay", "post", networks = listOf("ESPN"), scores = mapOf("nfl:SEA" to "24", "nfl:SF" to "21"), status = "Seahawks win 24–21", competition = "NFL")
    private val channel = Channel("xc:1", "ESPN FHD", "NFL", "https://example.com/live/user/pass/1.ts", catchupDays = 2, catchupMode = "xc")
    private fun listing(start: Long = game.start, end: Long = game.end, title: String = "NFL: Seattle Seahawks vs San Francisco 49ers") = Programme(channel.id, title, start, end)

    @Test fun archiveMatchesTheHistoricalBroadcastRatherThanTheLiveOrDifferentGame() {
        val correct = listing()
        val otherDate = listing(game.start - 86400000, game.end - 86400000)
        val live = listing(now - 60000, now + 3600000)
        val wrongTeams = listing(title = "NFL: Seahawks vs Rams")
        val pregame = listing(title = "NFL: Seahawks vs 49ers Pregame")
        val replay = SportsReplays.find(game, Guide(listOf(channel), mapOf(channel.id to listOf(otherDate, live, wrongTeams, pregame, correct))), now).single()
        assertEquals(correct, replay.programme)
        val item = replay.item(game, false, now)!!
        assertEquals("catchup", item.kind); assertEquals(game.title, item.title)
        assertTrue(item.url.contains("/timeshift/user/pass/120/")); assertFalse(item.url.contains("/live/"))
        assertEquals(correct.start + 2 * 86400000L, replay.expires)
    }
    @Test fun adjacentListingsExtendTheSameGameAndKeepTheArchivePlaylist() {
        val archive = channel.copy(playlistId = "second")
        val first = listing(end = game.start + 77 * 60000)
        val second = listing(start = first.end, end = game.end, title = first.title + " (Part 2)")
        val otherGame = listing(start = second.end, end = now, title = "NFL: Rams vs Saints")
        val replay = SportsReplays.find(game, Guide(listOf(archive), mapOf(archive.id to listOf(first, second, otherGame))), now).single()
        assertEquals(game.end, replay.programme.end)
        assertEquals(replay, SportsReplays.rank(listOf(SportsReplay(archive, first), replay)).single())
        assertEquals(replay, SportsReplays.extend(game, SportsReplay(archive, first), listOf(first, second), now))
        val item = replay.item(game, false, now)!!
        assertEquals("second", item.playlistId)
        assertTrue(item.url.contains("/timeshift/user/pass/120/"))
        val separated = second.copy(start = first.end + 30 * 60000)
        assertEquals(first, SportsReplays.extend(game, SportsReplay(archive, first), listOf(first, separated), now).programme)
    }

    @Test fun lowerQualityArchiveIsAvailableEvenWhenTheBestLiveVariantHasNoCatchup() {
        val liveOnly = channel.copy(id = "4k-live", catchupDays = 0, reportedQuality = VideoInfo(3840, 2160, 60f))
        val archive = channel.copy(id = "hd-archive", reportedQuality = VideoInfo(1280, 720, 30f))
        val guide = Guide(listOf(liveOnly, archive), mapOf(archive.id to listOf(listing().copy(channel = archive.id))))
        val found = SportsReplays.find(game, guide, now)
        assertEquals(listOf(archive), found.map { it.channel })
        assertEquals(listOf(archive), SportsReplays.candidates(game, guide, emptySet(), now))
        assertFalse(GuideFilters(1080, FrameRateFilter.sixtyOrBetter).matches(archive, null))
    }
    @Test fun retentionUsesEachChannelAndRechecksExpiryAndHttpConsent() {
        val old = game.copy(start = now - 49 * 3600000, end = now - 47 * 3600000)
        val p = listing(old.start, old.end)
        assertTrue(SportsReplays.find(old, Guide(listOf(channel), mapOf(channel.id to listOf(p))), now).isEmpty())
        val longer = channel.copy(catchupDays = 7)
        assertEquals(1, SportsReplays.find(old, Guide(listOf(longer), mapOf(longer.id to listOf(p))), now).size)
        assertFalse(SportsReplays.eligible(game.copy(state = "in"), 2, now))
        assertFalse(SportsReplays.eligible(game.copy(start = now + 1), 2, now))
        assertNull(SportsReplay(channel, listing()).item(game, false, game.start + 2 * 86400000L + 1))
        val http = channel.copy(url = channel.url.replace("https:", "http:"))
        assertNull(SportsReplay(http, listing()).item(game, false, now)); assertNotNull(SportsReplay(http, listing()).item(game, true, now))
    }
    @Test fun providerLookupUsesOnlyABoundedArchiveShortlist() {
        val channels = (1..100).map { channel.copy(id = "xc:$it", name = if (it <= 9) "ESPN FHD Backup $it" else "News $it") } + channel.copy(id = "no-archive", catchupDays = 0)
        val candidates = SportsReplays.candidates(game, Guide(channels, emptyMap()), setOf("xc:9"), now)
        assertEquals(6, candidates.size); assertEquals("xc:9", candidates.first().id)
        assertTrue(candidates.all { it.name.startsWith("ESPN") && it.catchupDays > 0 })
    }
    @Test fun sharedGuideDoesNotDiscardDifferentProviderArchivesOrLowerQualityVariants() {
        val variants = listOf(
            channel.copy(id = "xc:1", guideId = "espn", name = "ESPN UHD", reportedQuality = VideoInfo(3840, 2160, 30f)),
            channel.copy(id = "xc:2", guideId = "espn", name = "ESPN FHD", reportedQuality = VideoInfo(1920, 1080, 59.94f)),
            channel.copy(id = "xc:3", guideId = "espn", name = "ESPN SD", reportedQuality = VideoInfo(854, 480, 25f)),
            channel.copy(id = "xc:4", guideId = "espn", name = "ESPN Unknown")
        )
        val guide = Guide(variants, mapOf("espn" to listOf(listing().copy(channel = "espn"))))
        assertEquals(variants.map { it.id }.toSet(), SportsReplays.find(game, guide, now).map { it.channel.id }.toSet())
        assertEquals(variants.map { it.id }.toSet(), SportsReplays.candidates(game, guide, emptySet(), now).map { it.id }.toSet())
        assertEquals("xc:1", SportsReplays.best(SportsReplays.find(game, guide, now))!!.channel.id)
        val fallback = SportsReplays.find(game, guide.copy(channels = listOf(variants[2])), now).single()
        assertNotNull(fallback.item(game, false, now))
    }
    @Test fun explicitArchiveResponsesStayWithTheirExactStreamWhenGuideIdsAreShared() {
        val first = channel.copy(id = "xc:1", guideId = "shared")
        val second = channel.copy(id = "xc:2", guideId = "shared")
        val found = SportsReplays.findListings(game, Guide(listOf(first, second), emptyMap()), mapOf(first.id to emptyList(), second.id to listOf(listing())), now)
        assertEquals(listOf(second), found.map { it.channel })
    }
    @Test fun providerShortlistSeparatesBroadcastersAndQualityRatherThanFillingWithDuplicates() {
        val duplicates = (1..12).map { channel.copy(id = "xc:$it", name = "ESPN FHD $it", guideId = "shared", reportedQuality = VideoInfo(1920, 1080, 60f)) }
        val sd = channel.copy(id = "xc:20", name = "ESPN SD", guideId = "shared", reportedQuality = VideoInfo(854, 480, 25f))
        val otherNetwork = channel.copy(id = "xc:21", name = "NBC FHD", reportedQuality = VideoInfo(1920, 1080, 60f))
        val wrongNetwork = listOf(channel.copy(id = "xc:22", name = "ESPN 2 FHD"), channel.copy(id = "xc:23", name = "ESPN+ FHD"))
        val candidates = SportsReplays.candidates(game.copy(networks = listOf("ESPN", "NBC")), Guide(duplicates + sd + otherNetwork + wrongNetwork, emptyMap()), emptySet(), now)
        assertEquals(6, candidates.size); assertTrue(sd in candidates); assertTrue(otherNetwork in candidates)
        assertTrue(candidates.none { it in wrongNetwork })
    }
    @Test fun spoilerTextRemovesFinalScoresAndWinnerStatusButKeepsLiveScores() {
        assertEquals(game.title, SportsText.score(game, true)); assertEquals("Completed", SportsText.status(game, true, now))
        assertTrue(SportsText.score(game, false).contains("24")); assertTrue(SportsText.status(game, false, now).contains("win"))
        val completedOnly = SportsSpoilers(completed = true)
        assertTrue(completedOnly.hides(game)); assertFalse(completedOnly.hides(game.copy(state = "in"))); assertFalse(completedOnly.hides(game.copy(state = "pre")))
    }
    @Test fun hidingLiveScoresKeepsTheClockButNotTheScoreOrALeaderboard() {
        val live = game.copy(state = "in", start = now - 3600000, end = now + 3600000, status = "Q3 5:12")
        val liveOnly = SportsSpoilers(live = true)
        assertTrue(liveOnly.hides(live)); assertTrue(liveOnly.hides(live.copy(state = "hold"))); assertFalse(liveOnly.hides(game)); assertFalse(liveOnly.hides(live.copy(state = "pre")))
        assertTrue(SportsSpoilers(completed = true, live = true).let { it.hides(live) && it.hides(game) })
        assertEquals(live.title, SportsText.score(live, true)); assertFalse(SportsText.score(live, true).contains("24"))
        assertEquals("LIVE · Q3 5:12", SportsText.status(live, true, now)); assertEquals("Q3 5:12", SportsText.clock(live, true))
        // A tournament's live status is its leaderboard: hidden, it only says the event is on.
        val golf = live.copy(competition = "PGA", status = "Round 2 · S. Kim -8")
        assertEquals("", SportsText.clock(golf, true)); assertEquals("LIVE · In progress", SportsText.status(golf, true, now))
        assertEquals("Round 2 · S. Kim -8", SportsText.clock(golf, false))
    }
    @Test fun unnamedBroadcastersAndArchivesBeyondTwentyFourRemainSearchableForYesterday() {
        val yesterday = game.copy(eventId = "yesterday", start = game.start - 86400000, end = game.end - 86400000)
        val channels = (1..30).map { channel.copy(id = "xc:$it", name = "Feed $it", group = "Other", url = "https://example.com/live/user/pass/$it.ts") }
        val guide = Guide(channels, emptyMap())
        assertEquals(30, SportsReplays.candidates(yesterday, guide, emptySet(), now, limit = Importers.MAX_CHANNELS).size)
        val last = channels.last()
        val entries = listOf(listing(yesterday.start, yesterday.end), listing())
        val replay = SportsReplays.findListings(yesterday, guide, mapOf(last.id to entries), now).single()
        assertEquals(last, replay.channel); assertEquals(yesterday.start, replay.programme.start)
        assertTrue(SportsReplays.findListings(yesterday, guide, mapOf(last.id to entries), yesterday.start + 2 * 86400000L + 1).isEmpty())
    }
    @Test fun withoutAListingAStreamThatCarriedTheGameLivePlaysItByTheGamesOwnTimes() {
        val event = channel.copy(id = "xc:30", name = "NFL 05: Seahawks vs 49ers", reportedQuality = VideoInfo(1280, 720, 60f))
        val unrelated = channel.copy(id = "xc:31", name = "NFL 06: Rams vs Saints")
        val lineup = listOf(event, unrelated)
        val none = { _: Channel -> emptyList<Programme>() }
        val replay = SportsReplays.fromFeeds(game, lineup, setOf(event.id), none, null, now).single()
        assertSame(event, replay.channel); assertEquals(game.start, replay.programme.start)
        assertEquals("A long game of its sport, up to just behind now", now - StartOvers.EDGE_MS, replay.programme.end)
        assertTrue(replay.item(game, false, now)!!.url.contains("/timeshift/user/pass/"))
        val seen = SportsReplays.fromFeeds(game, lineup, setOf(event.id), none, now - 40 * 60000L, now).single()
        assertEquals("Seen to finish: ten minutes past the end", now - 30 * 60000L, seen.programme.end)
        assertTrue("Just finished: the archive may not hold the end yet", SportsReplays.fromFeeds(game, lineup, setOf(event.id), none, now - 5 * 60000L, now).isEmpty())
        assertTrue("No stream was seen carrying the game", SportsReplays.fromFeeds(game, lineup, emptySet(), none, null, now).isEmpty())
        assertTrue("A feed without catch-up has nothing to replay", SportsReplays.fromFeeds(game, listOf(event.copy(catchupDays = 0)), setOf(event.id), none, null, now).isEmpty())
        val soccer = game.copy(competition = "EPL", start = now - 5 * 3600000L)
        assertEquals("Soccer is shorter", soccer.start + 165 * 60000L, SportsReplays.window(soccer, null, now)!!.end)
    }
    @Test fun aLowerQualityCopyWithCatchUpStandsInForA4kFeedWithout() {
        val uhd = Channel("xc:40", "4K: ESPN UHD", "4K", "https://example.com/live/user/pass/40.ts", reportedQuality = VideoInfo(3840, 2160, 60f))
        val hd = channel.copy(id = "xc:41", name = "ESPN HD", reportedQuality = VideoInfo(1280, 720, 60f))
        val sd = channel.copy(id = "xc:42", name = "ESPN SD", reportedQuality = VideoInfo(854, 480, 30f))
        val other = channel.copy(id = "xc:43", name = "ESPN 2 HD")
        val none = { _: Channel -> emptyList<Programme>() }
        val replays = SportsReplays.fromFeeds(game, listOf(uhd, hd, sd, other), setOf(uhd.id), none, null, now)
        assertEquals("Other quality versions with catch-up, best first; not another channel", listOf(hd.id, sd.id), replays.map { it.channel.id })
        val busy = { candidate: Channel -> if (candidate.id == hd.id) listOf(Programme(hd.id, "College Football: Ohio State at Michigan", game.start - 600000L, game.end)) else emptyList() }
        assertEquals("A version whose listing shows another game is left out", listOf(sd.id), SportsReplays.fromFeeds(game, listOf(uhd, hd, sd), setOf(uhd.id), busy, null, now).map { it.channel.id })
    }
    @Test fun aLongListingPlaysFromJustBeforeKickOffToTheEndOfTheGame() {
        val late = java.time.Instant.parse("2026-12-02T23:30:00Z").toEpochMilli()
        val match = game.copy(competition = "EPL", start = late - 4 * 3600000L, end = late - 2 * 3600000L)
        // A four and a half hour block that starts an hour before kick-off.
        val block = Programme(channel.id, "Premier League", match.start - 60 * 60000L, match.start + 210 * 60000L)
        val part = SportsReplays.game(match, block)
        assertEquals("Five minutes before kick-off", match.start - 5 * 60000L, part.start)
        assertEquals("Extra time and penalties still fit", match.start + 180 * 60000L, part.end)
        val seen = SportsReplays.game(match, block, match.start + 112 * 60000L)
        assertEquals("Seen to finish: ten minutes past the end", match.start + 122 * 60000L, seen.end)
        val item = SportsReplay(channel, block).item(match, false, late, match.start + 112 * 60000L)!!
        assertTrue(item.url, item.url.contains("/timeshift/user/pass/127/2026-12-02:19-25/"))
        val plain = Programme(channel.id, "Premier League", match.start - 5 * 60000L, match.start + 120 * 60000L)
        assertEquals("An ordinary listing is not cut", plain, SportsReplays.game(match, plain))
        val delayed = Programme(channel.id, "Premier League", match.start + 60 * 60000L, match.start + 200 * 60000L)
        assertEquals("A delayed broadcast keeps its own times", delayed, SportsReplays.game(match, delayed, match.start + 112 * 60000L))
        val overtime = game.copy(start = late - 6 * 3600000L)
        val football = Programme(channel.id, "NFL", overtime.start - 10 * 60000L, overtime.start + 290 * 60000L)
        assertEquals("A long overtime game keeps its ending", football.end, SportsReplays.game(overtime, football).end)
        val race = game.copy(competition = "F1")
        assertEquals(block, SportsReplays.game(race, block))
    }
}
