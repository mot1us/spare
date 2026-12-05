package io.github.mot1us.spare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class EpisodeAirsTest {
    private val pacific = ZoneId.of("America/Los_Angeles")

    @Test fun aDateWithoutATimeStaysOnItsDayEverywhere() {
        val at = java.time.Instant.parse("2026-12-15T00:00:00Z").toEpochMilli()
        assertTrue(EpisodeAirs.dateOnly(at))
        assertEquals(LocalDate.of(2026, 12, 15), EpisodeAirs.day(at, pacific))
        assertEquals("", EpisodeAirs.time(at, pacific))
    }

    @Test fun aTimedPremiereIsShownInTheTvsTimeZone() {
        // 01:00 UTC on the 8th is the evening of the 7th on the US west coast.
        val at = java.time.Instant.parse("2026-12-08T01:00:00Z").toEpochMilli()
        assertEquals(LocalDate.of(2026, 12, 7), EpisodeAirs.day(at, pacific))
        assertEquals("5:00 PM", EpisodeAirs.time(at, pacific).replace('\u202F', ' '))
        assertEquals("Mon, Dec 7", EpisodeAirs.label(at, pacific))
    }
}
