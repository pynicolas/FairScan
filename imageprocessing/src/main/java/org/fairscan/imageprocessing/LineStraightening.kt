/*
 * Copyright 2025-2026 The FairScan authors
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for
 * more details.
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package org.fairscan.imageprocessing

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Straightens the text lines of a page that was not flat (an open book, a curled receipt).
 *
 * The baselines of the text are found by chaining letters, and a smooth surface of shifts across
 * the lines is fitted so that each baseline gets a constant height. This is repeated on the
 * straightened page, since more letters can be chained once the lines are less steep. Shifts are
 * accumulated, so the page itself is resampled only once.
 *
 * Only the direction across the lines is corrected: letters that the curvature made narrower stay so.
 */

// The lines are searched for on a copy of this size, whatever the size of the output, so that
// every export quality gets the same correction.
private const val WORK_PIXELS = 2_000_000.0

private const val MAX_PASSES = 8
private const val MIN_LINES = 6

// Shifts below this fraction of the page width are not worth another pass.
private const val NEGLIGIBLE_SHIFT = 0.0015

// Small shifts that are no longer shrinking, at least to this fraction of the previous one, only
// follow the irregularities of the letters.
private const val SMALL_SHIFT = 0.005
private const val STALLED = 0.6

// A larger shift than this fraction of the page height is not a curved page but a wrong detection.
private const val MAX_SHIFT = 0.25

// The shifts are computed on a grid with one node every this many pixels.
private const val GRID_STEP = 12

/**
 * How far each pixel must be fetched from to straighten the lines of a page, as a fraction of the
 * page size in the direction across the lines. Lines are vertical in a photo taken sideways.
 */
internal class LineShift(private val shift: Mat, val verticalLines: Boolean) {

    /** Applies the correction to the page, at any size. */
    fun applyTo(page: Mat): Mat {
        val across = if (verticalLines) page.cols() else page.rows()
        val moved = Mat()
        Imgproc.resize(shift, moved, page.size(), 0.0, 0.0, Imgproc.INTER_CUBIC)
        Core.multiply(moved, Scalar(across.toDouble()), moved)
        val columns = columnRamp(page.rows(), page.cols())
        val rows = rowRamp(page.rows(), page.cols())
        val shifted = if (verticalLines) columns else rows
        Core.add(shifted, moved, shifted)

        val out = Mat()
        Imgproc.remap(page, out, columns, rows, Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        fillOutside(page, out, shifted, across)
        releaseAll(moved, columns, rows)
        return out
    }

    fun release() = shift.release()

    // Repeating the last row of pixels leaves stripes where the page had to be extended: the color
    // of the paper around is used instead.
    private fun fillOutside(page: Mat, out: Mat, position: Mat, across: Int) {
        val inside = Mat()
        Core.inRange(position, Scalar(-0.5), Scalar(across - 0.5), inside)
        val outside = Mat()
        Core.bitwise_not(inside, outside)
        if (Core.countNonZero(outside) > 0) {
            val paper = Mat()
            val scale = PAPER_COPY_SIZE / max(page.cols(), page.rows())
            val small = Size(
                max(1.0, page.cols() * scale),
                max(1.0, page.rows() * scale),
            )
            Imgproc.resize(page, paper, small, 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.medianBlur(paper, paper, 15)
            Imgproc.resize(paper, paper, page.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
            paper.copyTo(out, outside)
            paper.release()
        }
        releaseAll(inside, outside)
    }

    private companion object {
        const val PAPER_COPY_SIZE = 250.0
    }
}

/** Finds how to straighten the text lines of [page]. Null when there is nothing to straighten. */
internal fun findLineShift(page: Mat): LineShift? {
    val work = resizeForMaxPixels(page, WORK_PIXELS)
    val gray = if (work.channels() == 1) work.clone() else Mat().also {
        Imgproc.cvtColor(work, it, Imgproc.COLOR_BGR2GRAY)
    }
    work.release()
    val turned = Mat()
    Core.transpose(gray, turned)
    try {
        val horizontal = detectTextLines(gray)
        val vertical = detectTextLines(turned)
        return if (vertical.letters > horizontal.letters) {
            val shift = accumulateShift(turned, vertical) ?: return null
            Core.transpose(shift, shift)
            LineShift(shift, verticalLines = true)
        } else {
            accumulateShift(gray, horizontal)?.let { LineShift(it, verticalLines = false) }
        }
    } finally {
        releaseAll(gray, turned)
    }
}

// The shift of every pixel of [gray], whose lines are about horizontal, as a fraction of its height.
private fun accumulateShift(gray: Mat, initial: TextLines): Mat? {
    val width = gray.cols()
    val height = gray.rows()
    val columns = columnRamp(height, width)
    val rows = rowRamp(height, width)
    var total = Mat.zeros(height, width, CvType.CV_32F)
    var lines = initial
    var changed = false
    var previousLargest = Double.MAX_VALUE
    try {
        for (pass in 0 until MAX_PASSES) {
            if (lines.lines.size < MIN_LINES) break
            val (step, largest) = ShiftSurface(lines, width, height).inverse()
            if (largest > MAX_SHIFT * height) {
                step.release()
                total.release()
                return null
            }
            val negligible = largest < NEGLIGIBLE_SHIFT * width ||
                (largest < SMALL_SHIFT * width && largest > STALLED * previousLargest)
            previousLargest = largest
            if (negligible && !changed) {
                step.release()
                break
            }
            // Where the pixel comes from in the previous pass, and from there in the page.
            val position = Mat()
            Core.add(rows, step, position)
            val previous = Mat()
            Imgproc.remap(total, previous, columns, position, Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            total.release()
            total = Mat()
            Core.add(previous, step, total)
            releaseAll(step, position, previous)
            changed = true

            val source = Mat()
            Core.add(rows, total, source)
            val straightened = Mat()
            Imgproc.remap(gray, straightened, columns, source, Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            source.release()
            lines = detectTextLines(straightened)
            straightened.release()
            if (negligible) break
        }
        // Something that only looks like text can lead anywhere: never leave a page worse than it was.
        if (!changed || lines.lines.size < MIN_LINES || lines.meanTilt() >= initial.meanTilt()) {
            total.release()
            return null
        }
        Core.multiply(total, Scalar(1.0 / height), total)
        return total
    } finally {
        releaseAll(columns, rows)
    }
}

// --- Detection of the lines ---

private class LinePoint(val x: Double, val y: Double)

/** The lines found on a page: points of their baseline, and the usual height of a letter. */
internal class TextLines private constructor(
    private val points: List<List<LinePoint>>,
    val letterHeight: Double,
    /** How many letters are part of a line. */
    val letters: Int,
) {
    val lines: List<DoubleArray> = points.map { line ->
        DoubleArray(line.size * 2) { i -> line[i / 2].let { if (i % 2 == 0) it.x else it.y } }
    }

    /** Tilt of each line, in degrees: the angle of its chord. */
    fun tilts(): List<Double> = points.map { line ->
        val curve = fitCurve(line, 0.12 * letterHeight)
        Math.toDegrees(atan(abs(curve.b / curve.halfWidth)))
    }

    fun meanTilt(): Double = tilts().average()

    internal companion object {
        val NONE = TextLines(emptyList(), 1.0, 0)

        fun of(boxes: List<Box>, chains: List<List<Box>>, rules: List<List<DoubleArray>>, height: Double): TextLines {
            if (boxes.isEmpty()) return NONE
            // Letters sit on their lower side, unless the page is upside down: keep the side where
            // more of them are aligned.
            val bottom = chains.map { c -> alignedPoints(c.map { LinePoint(it.centerX, it.bottom) }, height) }
            val top = chains.map { c -> alignedPoints(c.map { LinePoint(it.centerX, it.top) }, height) }
            val kept = (if (top.sumOf { it.size } > bottom.sumOf { it.size }) top else bottom)
                .filter { it.size >= 4 }
            val ruled = rules.map { r -> r.map { LinePoint(it[0], it[1]) } }
            return TextLines(ruled + kept, height, kept.sumOf { it.size })
        }
    }
}

/** Bounding box of a connected component. */
internal class Box(val x: Int, val y: Int, val width: Int, val height: Int, val area: Int) {
    val centerX get() = x + width / 2.0
    val centerY get() = y + height / 2.0
    val top get() = y.toDouble()
    val bottom get() = (y + height).toDouble()
    val right get() = x + width
}

/** Finds the lines of text and the ruled lines of a gray page, which must be about horizontal. */
internal fun detectTextLines(gray: Mat): TextLines {
    val cols = gray.cols()
    val rows = gray.rows()
    val smooth = Mat()
    val ink = Mat()
    val labels = Mat()
    val statsMat = Mat()
    val centroids = Mat()
    try {
        Imgproc.GaussianBlur(gray, smooth, Size(3.0, 3.0), 0.0)
        val block = max(15, (min(cols, rows) / 25) or 1)
        Imgproc.adaptiveThreshold(smooth, ink, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
            Imgproc.THRESH_BINARY_INV, block, 8.0)
        val count = Imgproc.connectedComponentsWithStats(ink, labels, statsMat, centroids)
        val stats = IntArray(count * 5)
        statsMat.get(0, 0, stats)

        val candidates = ArrayList<Box>()
        val ruleLabels = ArrayList<Pair<Int, Box>>()
        for (i in 1 until count) {
            val s = i * 5
            val box = Box(stats[s], stats[s + 1], stats[s + 2], stats[s + 3], stats[s + 4])
            if (box.width > cols / 5 && box.height < cols / 14 && box.area < box.width * 12)
                ruleLabels.add(i to box)
            else if (box.height in 7 until rows / 20 && box.area >= 18 && box.width < cols / 5)
                candidates.add(box)
        }
        if (candidates.size < 20) return TextLines.NONE
        val letterHeight = candidates.map { it.height }.sorted()[candidates.size * 6 / 10].toDouble()
        val letters = candidates
            .filter { it.looksLikeLetter(letterHeight) }
            .sortedBy { it.x }
        val rules = ruleLabels.mapNotNull { (label, box) -> rulePoints(labels, label, box, letterHeight) }
        val chains = chainLetters(letters, letterHeight)
            .filter { it.size >= 4 && it.last().centerX - it.first().centerX > 3 * letterHeight }
        return TextLines.of(letters, chains, rules, letterHeight)
    } finally {
        releaseAll(smooth, ink, labels, statsMat, centroids)
    }
}

private fun Box.looksLikeLetter(h: Double): Boolean =
    height >= 0.5 * h && height <= 2.4 * h &&
        width >= 0.1 * h && width <= 6 * h &&
        area >= 0.12 * width * height && height <= 5 * width

// Points along a ruled line (an underline, the border of a table).
private fun rulePoints(labels: Mat, label: Int, box: Box, letterHeight: Double): List<DoubleArray>? {
    val region = labels.submat(box.y, box.y + box.height, box.x, box.x + box.width)
    val pixels = IntArray(box.width * box.height)
    val copy = region.clone()
    copy.get(0, 0, pixels)
    releaseAll(region, copy)
    val step = max(2, box.width / 40)
    val points = ArrayList<DoubleArray>()
    for (x in step until box.width - step step step) {
        var sum = 0.0
        var n = 0
        var first = -1
        var last = -1
        for (y in 0 until box.height) {
            if (pixels[y * box.width + x] == label) {
                if (first < 0) first = y
                last = y
                sum += y
                n++
            }
        }
        if (n > 0 && last - first < 0.5 * letterHeight)
            points.add(doubleArrayOf((box.x + x).toDouble(), box.y + sum / n))
    }
    return points.takeIf { it.size > 15 }
}

// Links each letter with the next one of its line, following the slope of the letters before it.
// [letters] are sorted from left to right.
private fun chainLetters(letters: List<Box>, h: Double): List<List<Box>> {
    val next = IntArray(letters.size) { -1 }
    val previous = IntArray(letters.size) { -1 }
    val cost = DoubleArray(letters.size)
    for (i in letters.indices) {
        val a = letters[i]
        var k = i
        var behind = 0
        while (previous[k] >= 0 && behind < 5) {
            k = previous[k]
            behind++
        }
        val slope = if (behind < 3) 0.0 else letters[k].let { z ->
            ((a.centerY - z.centerY) / max(1.0, a.centerX - z.centerX)).coerceIn(-0.5, 0.5)
        }
        var best = Double.MAX_VALUE
        var bestIndex = -1
        for (j in i + 1 until letters.size) {
            val b = letters[j]
            if (b.x - a.x > 12 * h) break
            val gap = (b.x - a.right).toDouble()
            if (gap < -0.3 * h || gap > 2.2 * h) continue
            val rise = slope * (b.centerX - a.centerX)
            val distance = min(
                min(abs(b.bottom - a.bottom - rise), abs(b.top - a.top - rise)),
                abs(b.centerY - a.centerY - rise),
            )
            if (distance > 0.4 * h) continue
            val c = max(0.0, gap) + 3 * distance
            if (c < best) {
                best = c
                bestIndex = j
            }
        }
        if (bestIndex >= 0 && (previous[bestIndex] < 0 || best < cost[bestIndex])) {
            if (previous[bestIndex] >= 0) next[previous[bestIndex]] = -1
            next[i] = bestIndex
            previous[bestIndex] = i
            cost[bestIndex] = best
        }
    }
    return letters.indices.filter { previous[it] < 0 }.map { start ->
        generateSequence(start) { i -> next[i].takeIf { it >= 0 } }.map { letters[it] }.toList()
    }
}

// Drops the letters that do not sit on the line: descenders, commas, accents.
private fun alignedPoints(points: List<LinePoint>, letterHeight: Double): List<LinePoint> {
    var kept = points
    for (limit in listOf(0.3, 0.16)) {
        if (kept.size < 4) break
        val curve = fitCurve(kept, 0.12 * letterHeight)
        kept = kept.filter { abs(it.y - curve.at(it.x)) < limit * letterHeight }
    }
    return kept
}

private class Curve(val a: Double, val b: Double, val c: Double, val center: Double, val halfWidth: Double) {
    fun at(x: Double): Double {
        val t = (x - center) / halfWidth
        return a + b * t + c * t * t
    }
}

// Robust fit of a parabola, or of a straight line when there are few points.
private fun fitCurve(points: List<LinePoint>, sigma: Double): Curve {
    val center = (points.first().x + points.last().x) / 2
    val halfWidth = max(1.0, (points.last().x - points.first().x) / 2)
    val parabola = points.size >= 8
    val weights = DoubleArray(points.size) { 1.0 }
    var curve = Curve(0.0, 0.0, 0.0, center, halfWidth)
    // Least squares written out, since this runs thousands of times for each page.
    repeat(8) {
        var s0 = RIDGE
        var s1 = 0.0
        var s2 = 0.0
        var s3 = 0.0
        var s4 = 0.0
        var r0 = 0.0
        var r1 = 0.0
        var r2 = 0.0
        for (i in points.indices) {
            val t = (points[i].x - center) / halfWidth
            val w = weights[i]
            val wy = w * points[i].y
            s0 += w
            s1 += w * t
            s2 += w * t * t
            s3 += w * t * t * t
            s4 += w * t * t * t * t
            r0 += wy
            r1 += wy * t
            r2 += wy * t * t
        }
        // Elimination of the symmetric system [s0 s1 s2; s1 s2 s3; s2 s3 s4] x = [r0 r1 r2].
        val f1 = s1 / s0
        val d1 = s2 + RIDGE - f1 * s1
        val q1 = r1 - f1 * r0
        if (parabola) {
            val f2 = s2 / s0
            val e = s3 - f1 * s2
            val g = e / d1
            val c = (r2 - f2 * r0 - g * q1) / (s4 + RIDGE - f2 * s2 - g * e)
            val b = (q1 - e * c) / d1
            curve = Curve((r0 - s1 * b - s2 * c) / s0, b, c, center, halfWidth)
        } else {
            val b = q1 / d1
            curve = Curve((r0 - s1 * b) / s0, b, 0.0, center, halfWidth)
        }
        for (i in points.indices) {
            val e = (points[i].y - curve.at(points[i].x)) / sigma
            weights[i] = 1 / (1 + e * e)
        }
    }
    return curve
}

private const val RIDGE = 1e-6

// --- Surface of shifts ---

private const val SURFACE_COLUMNS = 14
private const val SMOOTHNESS = 0.05

/**
 * Cubic B-spline surface with the vertical shift that gives every line a constant height. The height
 * of each line is unknown too, and is solved along with the surface. Lines that do not fit weigh
 * less, but none is discarded.
 */
private class ShiftSurface(lines: TextLines, private val width: Int, private val height: Int) {
    private val columns = SURFACE_COLUMNS
    private val rows = (6.0 * height / width).roundToInt().plus(3).coerceIn(9, 20)
    private val coefficients = DoubleArray(columns * rows)
    // Reused by [at], which also runs while the surface is being fitted.
    private val bu = DoubleArray(4)
    private val bv = DoubleArray(4)

    init {
        val nodes = columns * rows
        val baselines = lines.lines
        val lineHeights = DoubleArray(baselines.size)
        val u = DoubleArray(4)
        val v = DoubleArray(4)
        val index = IntArray(17)
        val value = DoubleArray(17)
        repeat(7) { iteration ->
            val system = LinearSystem(nodes + baselines.size)
            val sigma = 0.35 * lines.letterHeight
            baselines.forEachIndexed { k, line ->
                val lineWeight = 1 / sqrt(line.size / 2.0)
                for (p in line.indices step 2) {
                    val x = line[p]
                    val y = line[p + 1]
                    val error = y + at(x, y) - lineHeights[k]
                    val w = lineWeight * if (iteration == 0) 1.0 else 1 / max(1.0, abs(error) / sigma)
                    val i = basis(x / width, columns, u)
                    val j = basis(y / height, rows, v)
                    var n = 0
                    for (s in 0 until 4) for (t in 0 until 4) {
                        index[n] = (j + t) * columns + i + s
                        value[n++] = u[s] * v[t]
                    }
                    index[16] = nodes + k
                    value[16] = -1.0
                    system.addSquare(index, value, w)
                    for (s in 0 until 17) system.right[index[s]] -= w * value[s] * y
                }
            }
            addSmoothness(system)
            val solution = system.solve(ridge = 1e-5)
            solution.copyInto(coefficients, 0, 0, nodes)
            solution.copyInto(lineHeights, 0, nodes, solution.size)
        }
    }

    private fun addSmoothness(system: LinearSystem) {
        fun node(i: Int, j: Int) = j * columns + i
        val bend = doubleArrayOf(1.0, -2.0, 1.0)
        val twist = doubleArrayOf(1.0, -1.0, -1.0, 1.0)
        for (j in 0 until rows) for (i in 0 until columns) {
            if (i + 2 < columns)
                system.addSquare(intArrayOf(node(i, j), node(i + 1, j), node(i + 2, j)), bend, SMOOTHNESS)
            if (j + 2 < rows)
                system.addSquare(intArrayOf(node(i, j), node(i, j + 1), node(i, j + 2)), bend, SMOOTHNESS * 3)
            if (i + 1 < columns && j + 1 < rows)
                system.addSquare(
                    intArrayOf(node(i, j), node(i + 1, j), node(i, j + 1), node(i + 1, j + 1)),
                    twist, SMOOTHNESS * 0.3)
        }
        // The lines only tell how the shift changes along them: make it zero on average.
        for (j in 0 until rows)
            system.addSquare(IntArray(columns) { node(it, j) }, DoubleArray(columns) { 1.0 / columns }, 50.0)
    }

    private fun at(x: Double, y: Double): Double {
        val i = basis(x / width, columns, bu)
        val j = basis(y / height, rows, bv)
        var sum = 0.0
        for (t in 0 until 4) for (s in 0 until 4)
            sum += coefficients[(j + t) * columns + i + s] * bu[s] * bv[t]
        return sum
    }

    /**
     * The surface tells where a pixel of the page goes: this is where each pixel of the result comes
     * from, as a shift in pixels, and the largest shift.
     */
    fun inverse(): Pair<Mat, Double> {
        val gridWidth = width / GRID_STEP + 2
        val gridHeight = height / GRID_STEP + 2
        val values = FloatArray(gridWidth * gridHeight)
        var largest = 0.0
        for (j in 0 until gridHeight) for (i in 0 until gridWidth) {
            val x = max(0.0, (i + 0.5) * width / gridWidth - 0.5)
            val target = (j + 0.5) * height / gridHeight - 0.5
            var y = target
            repeat(25) {
                y = 0.5 * y + 0.5 * (target - at(x, y.coerceIn(0.0, height - 1.0)))
            }
            values[j * gridWidth + i] = (y - target).toFloat()
            largest = max(largest, abs(y - target))
        }
        val grid = Mat(gridHeight, gridWidth, CvType.CV_32F)
        grid.put(0, 0, values)
        val shift = Mat()
        Imgproc.resize(grid, shift, Size(width.toDouble(), height.toDouble()), 0.0, 0.0, Imgproc.INTER_CUBIC)
        grid.release()
        return shift to largest
    }
}

// Values of the four cubic B-splines that are not zero at [t] (0..1); returns the first one's index.
private fun basis(t: Double, count: Int, out: DoubleArray): Int {
    val u = (t * (count - 3)).coerceIn(0.0, count - 3 - 1e-9)
    val i = u.toInt()
    val f = u - i
    out[0] = (1 - f) * (1 - f) * (1 - f) / 6
    out[1] = (3 * f * f * f - 6 * f * f + 4) / 6
    out[2] = (-3 * f * f * f + 3 * f * f + 3 * f + 1) / 6
    out[3] = f * f * f / 6
    return i
}

/** Symmetric system of linear equations, built by adding up weighted squares. */
private class LinearSystem(private val size: Int) {
    private val left = DoubleArray(size * size)
    val right = DoubleArray(size)

    fun addSquare(index: IntArray, value: DoubleArray, weight: Double) {
        for (s in index.indices) {
            val row = index[s] * size
            val w = weight * value[s]
            for (t in index.indices) left[row + index[t]] += w * value[t]
        }
    }

    fun solve(ridge: Double): DoubleArray {
        for (i in 0 until size) left[i * size + i] += ridge
        val a = Mat(size, size, CvType.CV_64F)
        val b = Mat(size, 1, CvType.CV_64F)
        val x = Mat()
        a.put(0, 0, *left)
        b.put(0, 0, *right)
        Core.solve(a, b, x, Core.DECOMP_LU)
        val solution = DoubleArray(size)
        x.get(0, 0, solution)
        releaseAll(a, b, x)
        return solution
    }
}

// --- Maps for remap ---

private fun columnRamp(rows: Int, cols: Int): Mat {
    val line = Mat(1, cols, CvType.CV_32F)
    line.put(0, 0, FloatArray(cols) { it.toFloat() })
    return Mat().also {
        Core.repeat(line, rows, 1, it)
        line.release()
    }
}

private fun rowRamp(rows: Int, cols: Int): Mat {
    val line = Mat(rows, 1, CvType.CV_32F)
    line.put(0, 0, FloatArray(rows) { it.toFloat() })
    return Mat().also {
        Core.repeat(line, 1, cols, it)
        line.release()
    }
}
