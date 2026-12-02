package io.github.mot1us.spare

import org.junit.Assert.*
import org.junit.Test

class PlaylistLiveSearchTest {
    private val now = 10 * 3_600_000L

    @Test fun exactProgrammeTitlesRankBeforeChannelNamesAndCurrentBeforeUpcoming() {
        val channels = listOf("Named", "Later", "Current", "Partial", "Too far", "Expired").mapIndexed { i, name ->
            Channel("$i", if (i == 0) "Café channel" else name, "Channels", "https://example.com/$i")
        }
        val guide = Guide(channels, mapOf(
            "1" to listOf(Programme("1", "CAFÉ", now + 10_000, now + 20_000)),
            "2" to listOf(Programme("2", "Café", now - 10_000, now + 20_000)),
            "3" to listOf(Programme("3", "Café stories", now - 10_000, now + 20_000)),
            "4" to listOf(Programme("4", "Café", now + 4 * 3_600_000, now + 5 * 3_600_000)),
            "5" to listOf(Programme("5", "Café", now - 20_000, now)),
        ))
        val index = GuideProgrammeIndex.Builder().prepare(guide, now)
        val matches = PlaylistLiveSearch.find(guide, index, "cafe", now, "legacy")
        assertEquals(listOf("2", "1", "0", "3"), matches.map { it.channel.id })
        assertEquals("CAFÉ", matches[1].programme?.title)
        assertEquals(listOf("0"), PlaylistLiveSearch.find(guide.copy(programmes = emptyMap()), index, "cafe", now, "legacy").map { it.channel.id })
    }

    @Test fun resultCapsApplyAcrossRankingsAndIncludeGroupAndM3uMatches() {
        val channels = (0 until 1000).map { i ->
            Channel("$i", "Feed $i", "Regional Classics", "https://example.com/$i", playlistId = "owner-${i / 250}", media = i == 1)
        }
        val guide = Guide(channels, emptyMap())
        val results = PlaylistLiveSearch.find(guide, GuideProgrammeIndex.Builder().prepare(guide, now), "classics", now, "legacy")
        assertEquals(PlaylistLiveSearch.TOTAL, results.size)
        assertTrue(results.any { it.channel.media })
        assertEquals(listOf(200, 200), results.groupingBy { it.channel.playlistId }.eachCount().values.toList())
    }

    @Test fun everyWordMatchesInAnyOrderAndNamesComeBeforeCategoryOnlyMatches() {
        val channels = listOf(
            Channel("rr", "NBA 05: Raptors vs. Rockets", "NBA Events", "https://example.com/rr"),
            Channel("me", "Sky Sports Main Event HD", "UK | Sky Sports", "https://example.com/me"),
            Channel("news", "BBC News", "UK | News", "https://example.com/news"),
            Channel("cat", "Channel 7", "UK | News", "https://example.com/cat"),
            Channel("no", "Raptors Rewind", "NHL", "https://example.com/no"))
        val guide = Guide(channels, mapOf("no" to listOf(Programme("no", "Classic hockey", now - 60_000, now + 60_000))))
        val index = GuideProgrammeIndex.Builder().prepare(guide, now)
        fun ids(text: String) = PlaylistLiveSearch.find(guide, index, ChannelSearch.Query(text), now, "legacy").map { it.channel.id }
        assertEquals("Words need not sit together", listOf("rr"), ids("nba raptors"))
        assertEquals(listOf("me"), ids("main event sky"))
        assertEquals("A category name finds its channels", listOf("news", "cat"), ids("uk news"))
        assertEquals("A channel named for the search comes before one found by its category", listOf("news", "cat"), ids("news"))
        assertEquals(listOf("cat", "news"), PlaylistLiveSearch.find(guide.copy(channels = listOf(channels[3], channels[2])), GuideProgrammeIndex.Builder().prepare(guide.copy(channels = listOf(channels[3], channels[2])), now), ChannelSearch.Query("uk news"), now, "legacy").map { it.channel.id })
        assertEquals(listOf("news", "cat"), PlaylistLiveSearch.find(guide.copy(channels = listOf(channels[3], channels[2])), GuideProgrammeIndex.Builder().prepare(guide.copy(channels = listOf(channels[3], channels[2])), now), ChannelSearch.Query("news"), now, "legacy").map { it.channel.id })
        assertEquals("A programme title matches word by word too", listOf("no"), ids("hockey classic"))
        assertTrue(ChannelSearch.matches("Sky Sports Main Event", "SKY  sports"))
        assertFalse(ChannelSearch.matches("Sky Sports Main Event", "sky cinema"))
    }
}
