package io.github.sp9r.meltype

import io.github.sp9r.meltype.core.CandidateGridPacker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateGridPackerTest {
    @Test
    fun wrapsWhenNextChipDoesNotFit() {
        // row 100, gap 10: 40+10+40 = 90 fits, +10+30 = 130 does not
        val rows = CandidateGridPacker.pack(listOf(40, 40, 30, 60, 20), 100, 10)
        assertEquals(listOf(listOf(0, 1), listOf(2, 3), listOf(4)), rows)
    }

    @Test
    fun keepsAllIndicesInOrder() {
        val widths = (1..80).map { 20 + (it * 7) % 50 }
        val rows = CandidateGridPacker.pack(widths, 300, 6)
        assertEquals((0 until 80).toList(), rows.flatten())
        for (row in rows) {
            val used = row.sumOf { widths[it] } + 6 * (row.size - 1)
            assertTrue(used <= 300)
        }
    }

    @Test
    fun oversizedChipGetsOwnRow() {
        val rows = CandidateGridPacker.pack(listOf(20, 500, 20), 100, 4)
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), rows)
    }

    @Test
    fun emptyOrZeroWidthGivesNoRows() {
        assertTrue(CandidateGridPacker.pack(emptyList(), 100, 4).isEmpty())
        assertTrue(CandidateGridPacker.pack(listOf(10), 0, 4).isEmpty())
    }

    @Test
    fun stretchFillsRowButLastRowIsCapped() {
        val full = CandidateGridPacker.stretch(listOf(40, 40), 200, 10, isLastRow = false)
        assertTrue(Math.abs(200 - (full.sum() + 10)) <= 2)
        val last = CandidateGridPacker.stretch(listOf(40), 400, 10, isLastRow = true)
        assertEquals(64, last[0])
    }
}
