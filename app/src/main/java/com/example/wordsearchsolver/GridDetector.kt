package com.example.wordsearchsolver

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** One recognised character with its centre and size, in screen pixels. */
data class OcrChar(val ch: Char, val cx: Float, val cy: Float, val w: Float, val h: Float)

/** A regular grid of cells: [rows] x [cols], first cell centre and distance between centres. */
data class GridLayout(
    val rows: Int,
    val cols: Int,
    val firstX: Float,
    val firstY: Float,
    val pitchX: Float,
    val pitchY: Float
) {
    val left: Float get() = firstX - pitchX / 2f
    val top: Float get() = firstY - pitchY / 2f
    val right: Float get() = firstX + (cols - 0.5f) * pitchX
    val bottom: Float get() = firstY + (rows - 0.5f) * pitchY

    fun center(r: Int, c: Int): Pair<Float, Float> =
        (firstX + c * pitchX) to (firstY + r * pitchY)

    /** True if the point lies inside the grid, widened by [slack] cells on every side. */
    fun contains(x: Float, y: Float, slack: Float = 0f): Boolean =
        x >= left - slack * pitchX && x <= right + slack * pitchX &&
            y >= top - slack * pitchY && y <= bottom + slack * pitchY

    /** (row, col) of the cell this point belongs to, or null if it is not near a cell centre. */
    fun place(x: Float, y: Float): Pair<Int, Int>? {
        val c = ((x - firstX) / pitchX).roundToInt()
        val r = ((y - firstY) / pitchY).roundToInt()
        if (r !in 0 until rows || c !in 0 until cols) return null
        val (cx, cy) = center(r, c)
        if (abs(x - cx) > 0.45f * pitchX || abs(y - cy) > 0.45f * pitchY) return null
        return r to c
    }
}

/**
 * Finds the letter grid from single recognised letters: letters of the grid sit on
 * regular rows and columns, everything else on the screen does not.
 */
object GridDetector {

    private class Axis(val first: Float, val count: Int, val pitch: Float)

    fun detect(all: List<OcrChar>): GridLayout? {
        if (all.size < 4) return null
        val medH = median(all.map { it.h })
        val letters = all.filter { abs(it.h - medH) <= 0.4f * medH }
        if (letters.size < 4) return null

        // Rows
        val rowGroups = cluster(letters, { it.cy }, 0.5f * medH)
        val rowMax = rowGroups.maxOf { it.size }
        val goodRows = rowGroups.filter { it.size >= max(2, (0.4f * rowMax).toInt()) }
        val rowCenters = goodRows.map { g -> g.map { it.cy }.average().toFloat() }
        val rowAxis = axis(rowCenters.sorted()) ?: return null
        val rowEnd = rowAxis.first + (rowAxis.count - 1) * rowAxis.pitch
        val margin = rowAxis.pitch * 0.4f
        val inRows = goodRows.flatten()
            .filter { it.cy >= rowAxis.first - margin && it.cy <= rowEnd + margin }

        // Columns (only from letters that sit on a grid row)
        val colGroups = cluster(inRows, { it.cx }, 0.45f * medH)
        if (colGroups.isEmpty()) return null
        val colMax = colGroups.maxOf { it.size }
        val goodCols = colGroups.filter { it.size >= max(2, (0.4f * colMax).toInt()) }
        val colCenters = goodCols.map { g -> g.map { it.cx }.average().toFloat() }
        val colAxis = axis(colCenters.sorted()) ?: return null

        if (rowAxis.count > 30 || colAxis.count > 30) return null
        return GridLayout(
            rows = rowAxis.count,
            cols = colAxis.count,
            firstX = colAxis.first,
            firstY = rowAxis.first,
            pitchX = colAxis.pitch,
            pitchY = rowAxis.pitch
        )
    }

    /** Groups items whose key differs from the previous item's key by at most [gap]. */
    private fun cluster(
        items: List<OcrChar>,
        key: (OcrChar) -> Float,
        gap: Float
    ): List<List<OcrChar>> {
        if (items.isEmpty()) return emptyList()
        val sorted = items.sortedBy(key)
        val groups = ArrayList<MutableList<OcrChar>>()
        var current = mutableListOf(sorted[0])
        for (i in 1 until sorted.size) {
            if (key(sorted[i]) - key(sorted[i - 1]) > gap) {
                groups.add(current)
                current = mutableListOf()
            }
            current.add(sorted[i])
        }
        groups.add(current)
        return groups
    }

    /**
     * From sorted line centres, finds the evenly spaced run and returns its first centre,
     * the number of lines (an empty interior line is counted) and the spacing.
     */
    private fun axis(centers: List<Float>): Axis? {
        if (centers.size < 2) return null
        val diffs = centers.zipWithNext { a, b -> b - a }
        val base = diffs.minOrNull() ?: return null
        if (base < 2f) return null
        val approx = median(diffs.filter { it <= base * 1.5f })

        var bestStart = 0
        var bestLen = 1
        var start = 0
        for (i in 1..centers.size) {
            if (i == centers.size || centers[i] - centers[i - 1] > approx * 2.5f) {
                if (i - start > bestLen) {
                    bestLen = i - start
                    bestStart = start
                }
                start = i
            }
        }
        if (bestLen < 2) return null
        val first = centers[bestStart]
        val last = centers[bestStart + bestLen - 1]
        val count = ((last - first) / approx).roundToInt() + 1
        if (count < 2) return null
        return Axis(first, count, (last - first) / (count - 1))
    }

    private fun median(values: List<Float>): Float {
        val s = values.sorted()
        return s[s.size / 2]
    }
}
