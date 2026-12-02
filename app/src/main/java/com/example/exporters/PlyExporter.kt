package com.example.exporters

import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.util.Locale

/**
 * Serializes a [CanonicalMesh] into Polygon File Format (.ply) with per-vertex positions, normals, and RGB colors.
 */
object PlyExporter {

    fun export(mesh: CanonicalMesh, outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        val vCount = mesh.vertexCount
        val fCount = mesh.triangleCount

        BufferedWriter(FileWriter(outputFile)).use { w ->
            w.write("ply\n")
            w.write("format ascii 1.0\n")
            w.write("comment MeshCraft 3D Export - Metric Units (meters)\n")
            w.write("element vertex $vCount\n")
            w.write("property float x\n")
            w.write("property float y\n")
            w.write("property float z\n")
            w.write("property float nx\n")
            w.write("property float ny\n")
            w.write("property float nz\n")
            w.write("property uchar red\n")
            w.write("property uchar green\n")
            w.write("property uchar blue\n")
            w.write("element face $fCount\n")
            w.write("property list uchar int vertex_indices\n")
            w.write("end_header\n")

            for (i in 0 until vCount) {
                val x = mesh.positions[i * 3] * mesh.metricScale
                val y = mesh.positions[i * 3 + 1] * mesh.metricScale
                val z = mesh.positions[i * 3 + 2] * mesh.metricScale
                val nx = mesh.normals[i * 3]
                val ny = mesh.normals[i * 3 + 1]
                val nz = mesh.normals[i * 3 + 2]
                val r = (mesh.colors[i * 3] * 255f).toInt().coerceIn(0, 255)
                val g = (mesh.colors[i * 3 + 1] * 255f).toInt().coerceIn(0, 255)
                val b = (mesh.colors[i * 3 + 2] * 255f).toInt().coerceIn(0, 255)
                w.write(
                    String.format(
                        Locale.US,
                        "%.5f %.5f %.5f %.5f %.5f %.5f %d %d %d\n",
                        x, y, z, nx, ny, nz, r, g, b
                    )
                )
            }

            for (t in 0 until fCount) {
                val i0 = mesh.indices[t * 3]
                val i1 = mesh.indices[t * 3 + 1]
                val i2 = mesh.indices[t * 3 + 2]
                w.write("3 $i0 $i1 $i2\n")
            }
        }
        return outputFile
    }
}
