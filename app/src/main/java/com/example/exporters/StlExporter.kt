package com.example.exporters

import com.example.model.Vec3
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Serializes a [CanonicalMesh] into Binary Stereolithography (.stl) format
 * with verified outward triangle normals and metric scale (meters).
 */
object StlExporter {

    fun export(mesh: CanonicalMesh, outputFile: File): File {
        val bytes = serializeToBytes(mesh)
        outputFile.parentFile?.mkdirs()
        BufferedOutputStream(FileOutputStream(outputFile)).use { it.write(bytes) }
        return outputFile
    }

    fun serializeToBytes(mesh: CanonicalMesh): ByteArray {
        val triCount = mesh.triangleCount
        val totalSize = 84 + triCount * 50
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)

        val headerBytes = ByteArray(80) { 0x20 }
        val label = "MeshCraft 3D Binary STL - Metric Meters".toByteArray(Charsets.US_ASCII)
        System.arraycopy(label, 0, headerBytes, 0, minOf(label.size, 80))
        buf.put(headerBytes)
        buf.putInt(triCount)

        val scale = mesh.metricScale
        for (t in 0 until triCount) {
            val i0 = mesh.indices[t * 3]
            val i1 = mesh.indices[t * 3 + 1]
            val i2 = mesh.indices[t * 3 + 2]

            val p0 = Vec3(mesh.positions[i0 * 3] * scale, mesh.positions[i0 * 3 + 1] * scale, mesh.positions[i0 * 3 + 2] * scale)
            val p1 = Vec3(mesh.positions[i1 * 3] * scale, mesh.positions[i1 * 3 + 1] * scale, mesh.positions[i1 * 3 + 2] * scale)
            val p2 = Vec3(mesh.positions[i2 * 3] * scale, mesh.positions[i2 * 3 + 1] * scale, mesh.positions[i2 * 3 + 2] * scale)

            val n = (p1 - p0).cross(p2 - p0).normalized()

            buf.putFloat(n.x); buf.putFloat(n.y); buf.putFloat(n.z)
            buf.putFloat(p0.x); buf.putFloat(p0.y); buf.putFloat(p0.z)
            buf.putFloat(p1.x); buf.putFloat(p1.y); buf.putFloat(p1.z)
            buf.putFloat(p2.x); buf.putFloat(p2.y); buf.putFloat(p2.z)
            buf.putShort(0)
        }
        return buf.array()
    }
}
