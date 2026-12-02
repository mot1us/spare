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
}
