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

import java.nio.file.Files
import java.nio.file.Path

object Models {

    private val modelsDir = Path.of("evaluation/models/onnx")

    val segmentation by lazy {
        OnnxSegmentationModel(
            Files.readAllBytes(requireModel("fairscan-segmentation-model.onnx"))
        )
    }

    private fun requireModel(filename: String): Path {
        val path = modelsDir.resolve(filename)
        require(Files.isRegularFile(path)) {
            """
            Missing model: $path
            Please read evaluation/README.md for instructions.
            """.trimIndent()
        }
        return path
    }
}
