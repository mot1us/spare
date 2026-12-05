package io.github.mot1us.spare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DestinationsTest {
    @Test fun remembersWhereALinkLedForHalfAnHour() {
        val link = "https://media.example.test/play/a"
        Destinations.forget(link)
        Destinations.put(link, "https://files.example.test/a.mkv", now = 1000L)
        assertEquals("https://files.example.test/a.mkv", Destinations.get(link, now = 1000L + 29 * 60000L))
        assertNull("Kept for half an hour", Destinations.get(link, now = 1000L + 30 * 60000L))
        assertNull("Forgotten once expired", Destinations.get(link, now = 1000L))
    }
    @Test fun keepsAFewTitlesAndForgetsOnFailure() {
        (0 until 10).forEach { Destinations.put("https://media.example.test/play/$it", "https://files.example.test/$it.mkv", now = 5000L) }
        assertNull("Oldest titles drop out", Destinations.get("https://media.example.test/play/0", now = 5000L))
        assertEquals("https://files.example.test/9.mkv", Destinations.get("https://media.example.test/play/9", now = 5000L))
        Destinations.forget("https://media.example.test/play/9")
        assertNull(Destinations.get("https://media.example.test/play/9", now = 5000L))
    }
}
