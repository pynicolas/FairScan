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

import org.assertj.core.api.Assertions.assertThat
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class LineStraighteningTest {

    companion object {
        private const val WIDTH = 1000
        private const val HEIGHT = 1400

        @BeforeClass
        @JvmStatic
        fun loadOpenCv() {
            nu.pattern.OpenCV.loadLocally()
        }
    }

    private fun flatPage(): Mat {
        val page = Mat(HEIGHT, WIDTH, CvType.CV_8UC3, Scalar(200.0, 215.0, 220.0))
        val words = listOf("the", "paper", "was", "curved", "near", "spine", "and", "every", "line", "of", "text", "rose")
        val random = Random(3)
        for (row in 0 until 28) {
            val text = List(11) { words[random.nextInt(words.size)] }.joinToString(" ")
            Imgproc.putText(page, text, Point(80.0, 120.0 + row * 42), Imgproc.FONT_HERSHEY_SIMPLEX,
                0.8, Scalar.all(40.0), 2, Imgproc.LINE_AA)
        }
        return page
    }

    // Bends the page as a book does: the lines rise and fall by up to [bend] pixels, more at the top.
    private fun curved(flat: Mat, bend: Double = 30.0): Mat {
        val mapX = Mat(HEIGHT, WIDTH, CvType.CV_32F)
        val mapY = Mat(HEIGHT, WIDTH, CvType.CV_32F)
        for (y in 0 until HEIGHT) {
            mapX.put(y, 0, FloatArray(WIDTH) { it.toFloat() })
            mapY.put(y, 0, FloatArray(WIDTH) { x ->
                (y + bend * (1 - 0.5 * y / HEIGHT) * sin(1.5 * PI * x / WIDTH)).toFloat()
            })
        }
        val out = Mat()
        Imgproc.remap(flat, out, mapX, mapY, Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        return out
    }

    private fun curvedPage() = curved(flatPage())

    // Ruled lines as wide as the text, which bend as the page does: how much they still rise and
    // fall once corrected, in pixels, is the actual error of the correction.
    private val rulerRows = listOf(150, 400, 700, 1000, 1200)

    private fun rulers(): Mat {
        val page = Mat(HEIGHT, WIDTH, CvType.CV_8UC3, Scalar.all(255.0))
        for (row in rulerRows)
            Imgproc.line(page, Point(0.0, row.toDouble()), Point(WIDTH.toDouble(), row.toDouble()), Scalar.all(0.0), 3)
        return curved(page)
    }

    private fun worstBend(rulers: Mat): Double = rulerRows.maxOf { row ->
        val heights = (100..800 step 20).map { x ->
            val dark = (row - 60..row + 60).map { y -> y to 255 - rulers.get(y, x)[0] }
            dark.sumOf { (y, ink) -> y * ink } / dark.sumOf { it.second }
        }
        heights.max() - heights.min()
    }

    private fun medianTilt(page: Mat): Double {
        val gray = Mat()
        if (page.channels() == 1) page.copyTo(gray) else Imgproc.cvtColor(page, gray, Imgproc.COLOR_BGR2GRAY)
        val lines = detectTextLines(gray)
        assertThat(lines.lines.size).isGreaterThan(20)
        return lines.tilts().sorted()[lines.lines.size / 2]
    }

    @Test
    fun curved_lines_become_straight_whatever_the_orientation_of_the_page() {
        assertThat(worstBend(rulers())).isGreaterThan(25.0)
        for (degrees in listOf(0, 90, 180, 270)) {
            val page = rotate(curvedPage(), degrees)
            val shift = findLineShift(page)!!
            assertThat(shift.verticalLines).isEqualTo(degrees % 180 != 0)
            assertThat(shift.applyTo(page).size()).isEqualTo(page.size())

            val corrected = rotate(shift.applyTo(rotate(rulers(), degrees)), (360 - degrees) % 360)
            assertThat(worstBend(corrected)).describedAs("$degrees degrees").isLessThan(4.0)
        }
    }

    @Test
    fun a_flat_page_is_left_alone() {
        assertThat(findLineShift(flatPage())).isNull()
    }

    @Test
    fun a_page_without_text_is_left_alone() {
        val blank = Mat(HEIGHT, WIDTH, CvType.CV_8UC3, Scalar.all(220.0))
        assertThat(findLineShift(blank)).isNull()

        val picture = Mat(HEIGHT, WIDTH, CvType.CV_8UC3)
        Core.setRNGSeed(1)
        Core.randu(picture, 0.0, 255.0)
        Imgproc.GaussianBlur(picture, picture, Size(0.0, 0.0), 30.0)
        Core.normalize(picture, picture, 0.0, 255.0, Core.NORM_MINMAX)
        assertThat(findLineShift(picture)).isNull()
    }

    @Test
    fun the_correction_does_not_depend_on_the_output_size() {
        val page = curvedPage()
        val shift = findLineShift(page)!!
        val half = Size(WIDTH / 2.0, HEIGHT / 2.0)
        val halfPage = Mat()
        Imgproc.resize(page, halfPage, half, 0.0, 0.0, Imgproc.INTER_AREA)

        val small = shift.applyTo(halfPage)
        val large = Mat()
        Imgproc.resize(shift.applyTo(page), large, half, 0.0, 0.0, Imgproc.INTER_AREA)

        val difference = Mat()
        Core.absdiff(small, large, difference)
        assertThat(Core.mean(difference).`val`[0]).isLessThan(3.0)
    }

    @Test
    fun extractDocument_straightens_only_when_asked_and_with_any_filter() {
        val page = curvedPage()
        val quad = Quad(
            org.fairscan.imageprocessing.Point(0.0, 0.0),
            org.fairscan.imageprocessing.Point(WIDTH.toDouble(), 0.0),
            org.fairscan.imageprocessing.Point(WIDTH.toDouble(), HEIGHT.toDouble()),
            org.fairscan.imageprocessing.Point(0.0, HEIGHT.toDouble()),
        )
        fun extract(mode: ColorMode, straighten: Boolean): Double {
            val out = extractDocument(page, quad, 0, mode, ColorMode.COLOR, 2_000_000,
                straightenLines = straighten)
            return medianTilt(out)
        }
        for (mode in listOf(ColorMode.ORIGINAL, ColorMode.COLOR, ColorMode.BLACK_AND_WHITE)) {
            assertThat(extract(mode, false)).describedAs("$mode").isGreaterThan(1.0)
            assertThat(extract(mode, true)).describedAs("$mode").isLessThan(0.3)
        }
    }
}
