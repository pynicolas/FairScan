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
package org.fairscan.evaluation

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.dnn.Dnn
import org.opencv.dnn.Image2BlobParams

/** Runs a segmentation model with OpenCV DNN. Not thread-safe. */
class OnnxSegmentationModel(onnx: ByteArray) {

    private val net = MatOfByte(*onnx).let { buffer ->
        Dnn.readNetFromONNX(buffer).also { buffer.release() }
    }

    /** @return a 256x256 CV_8UC1 mask (0 or 255). The caller releases it. */
    fun segment(bgr: Mat): Mat {
        require(bgr.type() == CvType.CV_8UC3)
        // ImageNet normalization
        val params = Image2BlobParams(
            Scalar(1 / 58.395, 1 / 57.12, 1 / 57.375),
            Size(SIZE.toDouble(), SIZE.toDouble()),
            Scalar(123.675, 116.28, 103.53),
            true
        )
        val blob = Dnn.blobFromImageWithParams(bgr, params)
        net.setInput(blob)
        val output = net.forward() // 1x1x256x256, logits
        val logits = output.reshape(1, SIZE)
        val mask = Mat()
        Core.compare(logits, Scalar(0.5), mask, Core.CMP_GE)
        blob.release()
        logits.release()
        output.release()
        return mask
    }

    private companion object {
        const val SIZE = 256
    }
}
