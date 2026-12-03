package io.github.sp9r.meltype.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import io.github.sp9r.meltype.core.CandidateGridPacker

/**
 * Wrapping layout for the full candidate list: chips keep their natural width, flow left to right and wrap,
 * and every row is stretched to the full width. Put it inside a ScrollView for vertical scrolling.
 */
class CandidateFlowLayout(context: Context, private val gapPx: Int, private val rowHeightPx: Int) : ViewGroup(context) {
    private var rows: List<List<Int>> = emptyList()
    private var rowWidths: List<List<Int>> = emptyList()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val natural = IntArray(childCount)
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            c.measure(
                MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(rowHeightPx, MeasureSpec.EXACTLY)
            )
            natural[i] = c.measuredWidth
        }
        rows = CandidateGridPacker.pack(natural.toList(), avail, gapPx)
        rowWidths = rows.mapIndexed { r, row ->
            CandidateGridPacker.stretch(row.map { natural[it] }, avail, gapPx, isLastRow = r == rows.lastIndex)
        }
        for ((r, row) in rows.withIndex()) {
            for ((k, idx) in row.withIndex()) {
                getChildAt(idx).measure(
                    MeasureSpec.makeMeasureSpec(rowWidths[r][k], MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(rowHeightPx, MeasureSpec.EXACTLY)
                )
            }
        }
        val h = if (rows.isEmpty()) 0 else rows.size * rowHeightPx + (rows.size - 1) * gapPx
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            h + paddingTop + paddingBottom
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var y = paddingTop
        for ((ri, row) in rows.withIndex()) {
            var x = paddingLeft
            for ((k, idx) in row.withIndex()) {
                val c: View = getChildAt(idx)
                c.layout(x, y, x + c.measuredWidth, y + rowHeightPx)
                x += rowWidths[ri][k] + gapPx
            }
            y += rowHeightPx + gapPx
        }
    }
}
