package com.nosfabrica.profileresolver

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RecheckSliceTest {
    @Test
    fun theSlicesCoverThePubkeySpaceWithNoGapsOrOverlaps() {
        val ranges = (0 until RecheckSlice.DAYS).map(RecheckSlice::rangeOf)
        assertEquals("", ranges.first().from)
        assertNull(ranges.last().until)
        ranges.zipWithNext().forEach { (a, b) -> assertEquals(a.until, b.from) }
        for (pk in listOf("0".repeat(64), "f".repeat(64), "7fff" + "f".repeat(60), "8000" + "0".repeat(60))) {
            assertEquals(1, ranges.count { pk in it }, pk)
        }
    }

    @Test
    fun aSlotsLastNightIsTheLatestNightThatIsItsOwn() {
        val day = 2_000_000_000L / 86_400
        assertEquals(day, RecheckSlice.lastNight(RecheckSlice.slotOf(day), day))
        assertEquals(day - 29, RecheckSlice.lastNight(RecheckSlice.slotOf(day + 1), day))
    }

    @Test
    fun eachSliceComesRoundEvery30DaysWhateverTheMonth() {
        val day = 2_000_000_000L / 86_400
        assertEquals(RecheckSlice.of(day), RecheckSlice.of(day + 30))
        check(RecheckSlice.of(day) != RecheckSlice.of(day + 1))
    }
}
