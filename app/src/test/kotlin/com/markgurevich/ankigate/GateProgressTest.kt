package com.markgurevich.ankigate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GateProgressTest {
    @Test
    fun againNeverCounts() {
        val progress = GateProgress()
        assertFalse(progress.record("note:0", 1, countHard = true))
        assertEquals(0, progress.successfulCount)
    }

    @Test
    fun goodAndEasyCountOncePerCard() {
        val progress = GateProgress()
        assertTrue(progress.record("note:0", 3, countHard = false))
        assertFalse(progress.record("note:0", 4, countHard = false))
        assertTrue(progress.record("note:1", 4, countHard = false))
        assertEquals(2, progress.successfulCount)
    }

    @Test
    fun hardIsOptional() {
        val progress = GateProgress()
        assertFalse(progress.record("note:0", 2, countHard = false))
        assertTrue(progress.record("note:1", 2, countHard = true))
        assertEquals(1, progress.successfulCount)
    }

    @Test
    fun restoredCountedCardsStayUnique() {
        val progress = GateProgress(1, setOf("note:0"))
        assertFalse(progress.record("note:0", 3, countHard = false))
        assertTrue(progress.record("note:1", 3, countHard = false))
        assertEquals(2, progress.successfulCount)
    }

    @Test
    fun resetClearsCountAndKeys() {
        val progress = GateProgress(3, setOf("a", "b", "c"))
        progress.reset()
        assertEquals(0, progress.successfulCount)
        assertTrue(progress.countedCardKeys.isEmpty())
    }
}
