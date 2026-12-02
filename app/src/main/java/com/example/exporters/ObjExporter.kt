package com.example.exporters

import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.util.Locale

/**
 * Serializes a [CanonicalMesh] into Wavefront OBJ (.obj) plus companion material (.mtl).
 */
object ObjExporter {

    fun export(mesh: CanonicalMesh, outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        val mtlFile = File(outputFile.parentFile, outputFile.nameWithoutExtension + ".mtl")

        mtlFile.writeText(
            """
            # MeshCraft 3D Material (Metric meters)
            newmtl scan_surface
            Ka 0.200 0.200 0.200
            Kd 0.820 0.850 0.880
            Ks 0.120 0.120 0.120
            Ns 32.0
            d 1.0
            illum 2
            """.trimIndent() + "\n"
        )

        BufferedWriter(FileWriter(outputFile)).use { w ->
            w.write("# MeshCraft 3D Wavefront OBJ\n")
            w.write("# Units: meters (Y-up)\n")
            w.write("mtllib ${mtlFile.name}\n")
            w.write("o ${mesh.name}\n")

            val vCount = mesh.vertexCount
            for (i in 0 until vCount) {
                val x = mesh.positions[i * 3] * mesh.metricScale
                val y = mesh.positions[i * 3 + 1] * mesh.metricScale
                val z = mesh.positions[i * 3 + 2] * mesh.metricScale
                val r = mesh.colors[i * 3].coerceIn(0f, 1f)
                val g = mesh.colors[i * 3 + 1].coerceIn(0f, 1f)
                val b = mesh.colors[i * 3 + 2].coerceIn(0f, 1f)
                w.write(String.format(Locale.US, "v %.5f %.5f %.5f %.4f %.4f %.4f\n", x, y, z, r, g, b))
            }

            for (i in 0 until vCount) {
                val u = mesh.uvs[i * 2]
                val v = mesh.uvs[i * 2 + 1]
                w.write(String.format(Locale.US, "vt %.5f %.5f\n", u, v))
            }

            for (i in 0 until vCount) {
                val nx = mesh.normals[i * 3]
                val ny = mesh.normals[i * 3 + 1]
                val nz = mesh.normals[i * 3 + 2]
                w.write(String.format(Locale.US, "vn %.5f %.5f %.5f\n", nx, ny, nz))
            }

            w.write("usemtl scan_surface\n")
            for (t in 0 until mesh.triangleCount) {
                val i0 = mesh.indices[t * 3] + 1
                val i1 = mesh.indices[t * 3 + 1] + 1
                val i2 = mesh.indices[t * 3 + 2] + 1
                w.write("f $i0/$i0/$i0 $i1/$i1/$i1 $i2/$i2/$i2\n")
            }
        }
        return outputFile
    }
}
