package io.github.mot1us.spare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LastExitTest {
    @Test fun aCrashIsDescribedByItsClassesAndFramesNeverItsMessage() {
        val failure = IllegalStateException("http://example.invalid/live/user/secret/1.ts", java.io.IOException("secret"))
        val text = LastExit.describe(failure)
        assertTrue(text, text.startsWith("java.lang.IllegalStateException\n  LastExitTest."))
        assertTrue(text, "caused by java.io.IOException" in text)
        assertFalse(text, "secret" in text || "http" in text)
    }

    @Test fun onlyTheMainThreadsFramesComeFromATrace() {
        val trace = sequenceOf("\"worker\" prio=5", "  at a.B.c(B.java:1)", "", "\"main\" prio=5 tid=1", "  | group=\"main\"", "  native: #00 pc 0001", "  at x.Y.z(Y.kt:9)", "", "\"other\"", "  at d.E.f(E.java:2)")
        assertEquals(listOf("  native: #00 pc 0001", "  at x.Y.z(Y.kt:9)"), LastExit.mainThread(trace))
    }
}
