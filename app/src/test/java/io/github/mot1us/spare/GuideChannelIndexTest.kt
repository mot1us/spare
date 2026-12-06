package io.github.mot1us.spare

import org.junit.Assert.*
import org.junit.Test

class GuideChannelIndexTest {
    @Test fun repeatedCategoryQueriesDoNotReadTheWholeLineupAgain() {
        var reads = 0
        val source = (1..26000).map { Channel("$it", "Channel $it", "Group ${it / 100}", "https://example.test/$it") }
        val channels = object : AbstractList<Channel>() { override val size get() = source.size; override fun get(index: Int): Channel { reads++; return source[index] } }
        val index = GuideChannelIndex(); index.prepare(channels, "main"); reads = 0
        repeat(100) { assertEquals(100, index.candidates(channels, null, "Group 100").size); assertTrue(index.contains(channels, "26000")) }
        val ids = listOf("26000", "missing", "1")
        repeat(100) {
            assertEquals(listOf("26000", "1"), index.recent(channels, ids).map { it.id })
            assertSame(source.last(), index.find(channels, ids.first()))
            assertNull(index.find(channels, "missing"))
        }
        assertEquals("Hot browsing uses indexes, not the original playlist", 0, reads)
    }
    @Test fun playlistScopesAndUnpreparedLineupsHaveSafeFallbacks() {
        val first = Channel("one", "One", "News", "https://a.test/live")
        val second = first.copy(id = "playlist:b:one", playlistId = "b")
        val channels = listOf(first, second); val index = GuideChannelIndex(); index.prepare(channels, "a")
        assertEquals(listOf(first), index.candidates(channels, "a", null))
        assertEquals(listOf(second), index.candidates(channels, "b", null))
        assertEquals(channels, index.candidates(channels, null, "News"))
        assertTrue(index.candidates(channels, null, "Unknown").isEmpty())
        val newer = listOf(second); assertSame(newer, index.candidates(newer, "b", "News"))
        assertFalse(index.contains(newer, "one"))
        assertNull(index.find(newer, "one"))
        assertSame(second, index.find(newer, second.id))
        assertEquals(listOf(second), index.recent(newer, listOf("one", second.id)))
        val replacement = first.copy(url = "https://a.test/new")
        assertEquals(listOf(second, replacement), index.recent(listOf(replacement, second), listOf(second.id, first.id)))
        val duplicates = listOf(first, replacement)
        assertSame(first, index.find(duplicates, first.id))
        index.prepare(duplicates, "a")
        assertSame(first, index.find(duplicates, first.id))
        assertEquals(listOf(first), index.recent(duplicates, listOf(first.id)))
    }
}
