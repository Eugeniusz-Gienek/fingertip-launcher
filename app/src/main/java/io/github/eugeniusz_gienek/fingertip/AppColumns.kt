package io.github.eugeniusz_gienek.fingertip

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.min

/**
 * The names on the home screen, one under the other. As soon as they don't fit anymore there's a second column
 * beside the first (and a third...), so none of them ends up outside the screen. Read downwards, then on to the
 * next column.
 */
internal class AppColumns(context: Context) : ViewGroup(context) {

    /** So many columns at least, if there are enough names. */
    var atLeast = 1
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    /** Where the names sit within their column: START, END or CENTER_HORIZONTAL. */
    var alignment = Gravity.CENTER_HORIZONTAL
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    var columns = 1
        private set
    private var columnWidth = 0
    private var rowHeights = IntArray(0)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE / 2 else MeasureSpec.getSize(widthMeasureSpec)
        val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(heightMeasureSpec)
        val most = (width / (MIN_COLUMN_DP * resources.displayMetrics.density).toInt()).coerceIn(1, MAX_COLUMNS).coerceAtMost(max(1, childCount))
        columns = min(atLeast, most)
        while (true) {
            measureIn(columns, width / columns)
            // The space above the first name and below the last one may go.
            val spare = if (childCount == 0) 0 else getChildAt(0).paddingTop + getChildAt(childCount - 1).paddingBottom
            if (columns >= most || rowHeights.sum() - spare <= height) break
            columns++
        }
        setMeasuredDimension(resolveSize(columnWidth * columns, widthMeasureSpec), resolveSize(rowHeights.sum(), heightMeasureSpec))
    }

    private fun rows(columns: Int) = (childCount + columns - 1) / columns

    private fun measureIn(columns: Int, width: Int) {
        val rows = rows(columns)
        rowHeights = IntArray(rows)
        columnWidth = 0
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            v.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            columnWidth = max(columnWidth, v.measuredWidth)
            rowHeights[i % rows] = max(rowHeights[i % rows], v.measuredHeight)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val rows = rows(columns)
        if (rows == 0) return
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        val side = Gravity.getAbsoluteGravity(alignment, layoutDirection) and Gravity.HORIZONTAL_GRAVITY_MASK
        // If it's a little too much even so, the first names are the ones to keep in full.
        val top = min(0, max((height - rowHeights.sum()) / 2, -getChildAt(0).paddingTop))
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            val column = (i / rows).let { if (rtl) columns - 1 - it else it }
            val free = columnWidth - v.measuredWidth
            val x = column * columnWidth + when (side) {
                Gravity.LEFT -> 0
                Gravity.RIGHT -> free
                else -> free / 2
            }
            val row = i % rows
            var y = top
            for (k in 0 until row) y += rowHeights[k]
            y += (rowHeights[row] - v.measuredHeight) / 2
            v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight)
        }
    }

    private companion object {
        const val MIN_COLUMN_DP = 140
        const val MAX_COLUMNS = 4
    }
}
