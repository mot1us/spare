package io.github.mot1us.spare

import org.junit.Assert.*
import org.junit.Test

class StartOverTest {
    private val now = 1_800_000_000_000L
    private val game = SportsGame(listOf("nfl:BUF", "nfl:KC").map { SportsCatalog.byId.getValue(it) }, now - 40 * 60000L, now + 2 * 3600000L, emptyList(), "start-over", "in")
    private val archived = Channel("xc:7", "CBS HD", "Sports", "https://example.com/live/user/pass/7.ts", catchupDays = 2, catchupMode = "xc", reportedQuality = VideoInfo(1280, 720, 60f))
    private val uhd = Channel("xc:8", "CBS 4K", "Sports", "https://example.com/live/user/pass/8.ts", reportedQuality = VideoInfo(3840, 2160, 60f))

    @Test fun thePlayingChannelsArchiveStartsAtTheGamesStartAndEndsJustBehindLive() {
        val choice = StartOvers.choose(archived, null, game, listOf(archived), Guide.EMPTY, emptyMap(), now)!!
        assertSame(archived, choice.live); assertSame(archived, choice.archive)
        assertEquals(game.start, choice.start); assertEquals(now - StartOvers.EDGE_MS, choice.end); assertEquals(game.title, choice.title)
        val item = choice.item(false, now)!!
        assertEquals(StartOvers.KIND, item.kind); assertEquals("CBS HD", item.category)
        assertTrue(item.url, item.url.startsWith("https://example.com/timeshift/user/pass/40/")); assertTrue(item.url.endsWith("/7.ts"))
        assertEquals(10 * 60000L, choice.behind(30 * 60000L, now))
        assertEquals("Asking again reaches the new live edge from the same start", now + 60000 - StartOvers.EDGE_MS, choice.extended(now + 60000).end)
    }

    /** A stall in an archive the player cannot seek in asked for the same archive again, which played from its beginning. */
    @Test fun aResumedArchiveStartsWherePlaybackReachedNotAtTheProgrammesStart() {
        // 8:03:45 PM: an Xtream archive is asked for by the minute, so it begins at 8:03 and positions count from there.
        val start = now - 25 * 60000L + 45000L
        val playing = StartOver(archived, archived, "Southern Charm", start, now - StartOvers.EDGE_MS)
        assertEquals(now - 25 * 60000L, playing.begins)
        assertEquals("Behind live counts from where the archive really begins", 5 * 60000L, playing.behind(20 * 60000L, now))
        val resumed = playing.resumed(20 * 60000L + 30000L, now + 60000L)
        assertEquals("Twenty minutes and a half in: the next request starts on that minute", now - 5 * 60000L, resumed.start)
        assertEquals(now + 60000L - StartOvers.EDGE_MS, resumed.end)
        assertEquals("The controls still count from the programme's start", now - 25 * 60000L, resumed.opens)
        val url = resumed.item(false, now + 60000L)!!.url
        assertTrue("Asks from that minute, six minutes of it: $url", Regex(".*/timeshift/user/pass/6/[0-9-]+:[0-9]{2}-[0-9]{2}/7\\.ts").matches(url))
        // An archive asked for by the second begins where it is asked.
        val shift = archived.copy(catchupMode = "shift", url = "https://example.com/live/7.ts")
        assertEquals(start, StartOver(shift, shift, "Southern Charm", start, now).begins)
        assertEquals(start + 20 * 60000L + 30000L, StartOver(shift, shift, "Southern Charm", start, now).resumed(20 * 60000L + 30000L, now + 60000L).start)
    }

    /** Skips ask for a new archive from the new time: seeking inside one never resumed on an onn 4K Pro. */
    @Test fun aSkipAsksFromTheNewTimeNeverBehindItAndNeverBeforeTheProgramme() {
        val playing = StartOver(archived, archived, "Southern Charm", now - 25 * 60000L, now - StartOvers.EDGE_MS)
        val reached = playing.reached(10 * 60000L + 20000L)
        assertEquals("Thirty seconds on asks from the next whole minute, never behind", now - 14 * 60000L, playing.at(reached + 30000L, later = true, now = now).start)
        assertEquals("Thirty seconds back asks from the whole minute before it", now - 16 * 60000L, playing.at(reached - 30000L, later = false, now = now).start)
        assertEquals("Never before the programme", now - 25 * 60000L, playing.at(now - 60 * 60000L, later = false, now = now).start)
        assertEquals(now - 25 * 60000L, playing.at(reached, later = false, now = now).origin)
    }

    @Test fun a4kStreamWithoutCatchUpFallsBackToAnotherStreamOfTheGameThatHasIt() {
        val sd = archived.copy(id = "xc:9", name = "CBS SD", reportedQuality = VideoInfo(854, 480, 30f))
        val choice = StartOvers.choose(uhd, null, game, listOf(uhd, sd, archived), Guide.EMPTY, emptyMap(), now)!!
        assertSame("Go live returns to the 4K stream", uhd, choice.live)
        assertEquals("The best stream that keeps an archive plays", archived.id, choice.archive.id)
        assertNull("No stream of the game keeps an archive", StartOvers.choose(uhd, null, game, listOf(uhd), Guide.EMPTY, emptyMap(), now))
        assertNull("An archive shorter than the game cannot reach its start", StartOvers.choose(uhd, null, game, listOf(archived.copy(catchupDays = 0)), Guide.EMPTY, emptyMap(), now))
    }

    @Test fun withoutAnArchivedStreamTheGuideFindsAChannelShowingTheGameNow() {
        val other = archived.copy(id = "xc:10", name = "NBC HD")
        val guide = Guide(listOf(uhd, archived, other), mapOf(
            archived.id to listOf(Programme(archived.id, "NFL: Bills at Chiefs", now - 45 * 60000L, now + 3 * 3600000L)),
            other.id to listOf(Programme(other.id, "NFL: Jets at Patriots", now - 45 * 60000L, now + 3 * 3600000L))))
        val choice = StartOvers.choose(uhd, null, game, listOf(uhd), guide, emptyMap(), now)!!
        assertEquals(archived.id, choice.archive.id); assertEquals(game.start, choice.start)
    }

    @Test fun aProgrammeOnAirStartsAtItsBeginningAndOnlyAfterAFewMinutes() {
        val news = Programme(archived.id, "Evening News", now - 20 * 60000L, now + 10 * 60000L)
        assertEquals(news.start, StartOvers.choose(archived, news, null, emptyList(), Guide.EMPTY, emptyMap(), now)!!.start)
        assertNull("A channel without an archive has nothing for a programme", StartOvers.choose(uhd, news, null, emptyList(), Guide.EMPTY, emptyMap(), now))
        assertNull("Just started: nothing to go back for", StartOvers.start(news.copy(start = now - 60000L), null, now))
        assertNull("A finished programme is a replay, not from start", StartOvers.start(news.copy(end = now - 1), null, now))
        assertNull("An upcoming game has not started", StartOvers.start(null, game.copy(state = "pre", start = now + 60000L), now))
        assertEquals("A live game wins over the listing around it", game.start, StartOvers.start(news, game, now))
    }

    @Test fun anotherQualityVersionOfTheChannelWithCatchUpPlaysWhenItsListingAgrees() {
        val live = Channel("xc:20", "4K: Sky Sports Main Event UHD", "4K / UHD", "https://example.com/live/user/pass/20.ts", reportedQuality = VideoInfo(3840, 2160, 50f))
        val hd = Channel("xc:21", "Sky Sports Main Event HD", "UK | Sky Sports", "https://example.com/live/user/pass/21.ts", catchupDays = 3, catchupMode = "xc")
        val lowLatency = hd.copy(id = "xc:22", name = "Sky Sports Main Event (Low Latency)")
        val other = hd.copy(id = "xc:23", name = "Sky Sports Main Event Extra HD")
        val siblings = StartOvers.siblings(live, listOf(live, hd, lowLatency, other))
        assertEquals("Quality and latency words do not make another channel", listOf(hd.id, lowLatency.id), siblings.map { it.id })
        val show = Programme(live.id, "Super League Darts", now - 30 * 60000L, now + 30 * 60000L)
        assertEquals(hd.id, StartOvers.choose(live, show, null, siblings, Guide.EMPTY, emptyMap(), now)!!.archive.id)
        assertNull("A sibling whose listing shows something else is not used",
            StartOvers.choose(live, show, null, siblings, Guide.EMPTY, emptyMap(), now) { channel, start -> StartOvers.sameProgramme(Programme(channel.id, "Live Cricket", start, now), show.title, null) })
        assertTrue(StartOvers.sameProgramme(Programme(hd.id, "NBA: Minnesota Timberwolves at Portland Trail Blazers", now, now), "", game.copy(teams = listOf("nba:MIN", "nba:POR").map { SportsCatalog.byId.getValue(it) })))
        assertTrue(StartOvers.sameProgramme(Programme(hd.id, "Super League Darts (Live)", now, now), show.title, null))
    }
}
