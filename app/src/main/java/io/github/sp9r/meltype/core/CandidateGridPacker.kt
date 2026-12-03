package io.github.sp9r.meltype.core

/**
 * Packs variable-width candidate chips into rows (Gboard-style full candidate list).
 *
 * Pure function so it can be unit tested. Widths are in any consistent unit (px); each chip is clamped to
 * [rowWidth], rows are filled left to right and wrapped when the next chip (plus [gap]) no longer fits.
 */
object CandidateGridPacker {
    /** Returns rows as lists of indices into [widths], preserving order. */
    fun pack(widths: List<Int>, rowWidth: Int, gap: Int): List<List<Int>> {
        if (widths.isEmpty() || rowWidth <= 0) return emptyList()
        val rows = ArrayList<List<Int>>()
        var current = ArrayList<Int>()
        var used = 0
        for (i in widths.indices) {
            val w = widths[i].coerceIn(0, rowWidth)
            val need = if (current.isEmpty()) w else used + gap + w
            if (current.isNotEmpty() && need > rowWidth) {
                rows.add(current)
                current = ArrayList()
                used = 0
            }
            used = if (current.isEmpty()) w else used + gap + w
            current.add(i)
        }
        if (current.isNotEmpty()) rows.add(current)
        return rows
    }

    /**
     * Final widths of a row's chips after distributing the leftover space proportionally so every row spans the
     * full width. A short last row is not stretched past [maxStretch] times the natural width.
     */
    fun stretch(rowWidths: List<Int>, rowWidth: Int, gap: Int, isLastRow: Boolean, maxStretch: Float = 1.6f): List<Int> {
        if (rowWidths.isEmpty()) return emptyList()
        val natural = rowWidths.sum() + gap * (rowWidths.size - 1)
        val free = rowWidth - natural
        if (free <= 0) return rowWidths.map { it.coerceAtMost(rowWidth) }
        val total = rowWidths.sum().coerceAtLeast(1)
        val scale = if (isLastRow) minOf(1f + free.toFloat() / total, maxStretch) else 1f + free.toFloat() / total
        return rowWidths.map { (it * scale).toInt() }
    }
}
