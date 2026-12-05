package io.github.mot1us.spare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTitlesTest {
    private val show = OnDemand("jf:s1", "Harbor Crew", "", kind = "series", year = "2013", playlistId = "server")
    private val dune = OnDemand("jf:m1", "Sand Planet", "", year = "2021", playlistId = "server")
    private val oldDune = OnDemand("jf:m2", "Sand Planet", "", year = "1984", playlistId = "server")
    private val heist = OnDemand("jf:m3", "The Lineup", "", year = "1995", playlistId = "server")

    @Test fun aShowsRoundTheClockChannelIsNotASecondResult() {
        val channel = OnDemand("jf:b1", "Harbor Crew", "", genre = "24/7 Reality", playlistId = "server")
        val other = OnDemand("jf:b2", "Night Shift", "", genre = "24/7 Comedy", playlistId = "server")
        assertEquals(listOf(show, other), SearchTitles.server(listOf(show, channel, other)))
    }
    @Test fun playlistCopiesOfAServerShowAreCovered() {
        val server = listOf(show)
        assertTrue(SearchTitles.covered(server, OnDemand("series:1", "EN - Harbor Crew", "", kind = "series", playlistId = "p")))
        assertTrue(SearchTitles.covered(server, OnDemand("series:2", "Harbor Crew (2014)", "", kind = "series", playlistId = "p")))
        assertFalse("A remake years later is another show", SearchTitles.covered(server, OnDemand("series:3", "Harbor Crew (2024)", "", kind = "series", playlistId = "p")))
        assertFalse(SearchTitles.covered(server, OnDemand("series:4", "Harbor Crew Down Under", "", kind = "series", playlistId = "p")))
    }
    @Test fun playlistCopiesOfAServerMovieAreCovered() {
        val server = listOf(dune, oldDune, heist)
        assertTrue(SearchTitles.covered(server, OnDemand("movie:1", "4K - Sand Planet (2021)", "", playlistId = "p")))
        assertTrue(SearchTitles.covered(server, OnDemand("movie:2", "Sand Planet", "", year = "1984", playlistId = "p")))
        assertFalse("Which of two films is unknown without a year", SearchTitles.covered(server, OnDemand("movie:3", "Sand Planet", "", playlistId = "p")))
        assertTrue("One film of that name: a copy without a year is it", SearchTitles.covered(server, OnDemand("movie:4", "The Lineup", "", playlistId = "p")))
        assertFalse(SearchTitles.covered(server, OnDemand("movie:5", "The Lineup", "", year = "2010", playlistId = "p")))
        assertFalse(SearchTitles.covered(emptyList(), OnDemand("movie:1", "Sand Planet (2021)", "", playlistId = "p")))
    }
    @Test fun theSameImdbOrTmdbIdCoversACopyUnderAnotherName() {
        val server = listOf(dune.copy(externalId = "tt0000201"), show.copy(externalId = "tmdb:301"))
        assertTrue(SearchTitles.covered(server, OnDemand("movie:7", "Sand Planet: Part One", "", externalId = "tt0000201", playlistId = "p")))
        assertTrue(SearchTitles.covered(server, OnDemand("series:7", "The Harbor Crew Files", "", kind = "series", externalId = "tmdb:301", playlistId = "p")))
        assertFalse("An id says nothing across kinds", SearchTitles.covered(server, OnDemand("movie:8", "Other", "", externalId = "tmdb:301", playlistId = "p")))
        assertFalse("tmdb:0 is no id", SearchTitles.sameId(OnDemand("a", "A", "", externalId = "tmdb:0"), OnDemand("b", "B", "", externalId = "tmdb:0")))
    }
    @Test fun titlesNamedLikeTheSearchComeFirst() {
        fun rank(title: String, kind: String = "series") = SearchTitles.match("harbor crew", OnDemand("x", title, "", kind = kind))
        assertEquals(0, rank("Harbor Crew"))
        assertEquals(0, rank("EN - Harbor Crew (2013)"))
        assertEquals(1, rank("Harbor Crew Down Under"))
        assertEquals(2, rank("Murder on the Harbor Crew", "movie"))
        assertEquals(3, rank("Sugar", "movie"))
        assertEquals(0, SearchTitles.match("  ", OnDemand("x", "Anything", "")))
    }
}
