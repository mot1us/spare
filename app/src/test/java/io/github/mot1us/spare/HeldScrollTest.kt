package io.github.mot1us.spare

import org.junit.Assert.assertEquals
import org.junit.Test

class HeldScrollTest {
    @Test fun aHeldKeySpeedsUpAfterASecondAndAgainAfterTwoAndAHalf() {
        assertEquals(1, HeldScroll.rows(0)); assertEquals(1, HeldScroll.rows(999))
        assertEquals(3, HeldScroll.rows(1000)); assertEquals(3, HeldScroll.rows(2499))
        assertEquals(8, HeldScroll.rows(2500)); assertEquals(8, HeldScroll.rows(60000))
    }
    @Test fun theLabelCountsFromOne() {
        assertEquals("1 / 12", HeldScroll.position(0, 12))
        assertEquals("1,245 / 3,180", HeldScroll.position(1244, 3180).replace(' ', ','))
    }
}
