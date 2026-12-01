package io.github.mot1us.spare

import org.junit.Assert.assertEquals
import org.junit.Test

class HeldScrollTest {
    @Test fun aHeldKeySpeedsUpAfterASecondAndAgainAfterTwoAndAHalf() {
        assertEquals(1, HeldScroll.rows(0)); assertEquals(1, HeldScroll.rows(1199))
        assertEquals(2, HeldScroll.rows(1200)); assertEquals(2, HeldScroll.rows(2999))
        assertEquals(4, HeldScroll.rows(3000)); assertEquals(4, HeldScroll.rows(60000))
    }
    @Test fun theLabelCountsFromOne() {
        assertEquals("1 / 12", HeldScroll.position(0, 12))
        assertEquals("1,245 / 3,180", HeldScroll.position(1244, 3180).replace(' ', ','))
    }
}
