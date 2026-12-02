package com.example.exporters

import com.example.model.Vec3
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class MeshIntegrityReport(
    val isValid: Boolean,
    val vertexCount: Int,
    val triangleCount: Int,
    val nonFiniteCount: Int,
    val outOfBoundsIndexCount: Int,
    val degenerateTriangleCount: Int,
    val consistentNormalRatio: Float,
    val issues: List<String>
)

data class MeshBounds(
    val minX: Float,
    val minY: Float,
    val minZ: Float,
    val maxX: Float,
    val maxY: Float,
    val maxZ: Float
) {
    val widthMeters: Float get() = max(0f, maxX - minX)
    val heightMeters: Float get() = max(0f, maxY - minY)
    val depthMeters: Float get() = max(0f, maxZ - minZ)
    val center: Vec3
        get() = Vec3((minX + maxX) * 0.5f, (minY + maxY) * 0.5f, (minZ + maxZ) * 0.5f)
}

/**
 * Unified, validated canonical 3D mesh (metric meters, right-handed Y-up coordinate system).
 * Shared across Room, Object, and Face reconstruction as well as GLB, OBJ, PLY, and STL exporters.
 */
data class CanonicalMesh(
    val name: String,
    val positions: FloatArray, // length = vertexCount * 3
    val normals: FloatArray,   // length = vertexCount * 3
    val colors: FloatArray,    // RGB [0..1], length = vertexCount * 3
    val uvs: FloatArray,       // UV [0..1], length = vertexCount * 2
    val indices: IntArray,     // length = triangleCount * 3
    val metricScale: Float = 1.0f
) {
    val vertexCount: Int get() = positions.size / 3
    val triangleCount: Int get() = indices.size / 3

    fun computeBounds(): MeshBounds {
        if (vertexCount == 0) return MeshBounds(0f, 0f, 0f, 0f, 0f, 0f)
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        for (i in 0 until vertexCount) {
            val x = positions[i * 3]
            val y = positions[i * 3 + 1]
            val z = positions[i * 3 + 2]
            if (!x.isFinite() || !y.isFinite() || !z.isFinite()) continue
            minX = min(minX, x)
            minY = min(minY, y)
            minZ = min(minZ, z)
            maxX = max(maxX, x)
            maxY = max(maxY, y)
            maxZ = max(maxZ, z)
        }
        if (!minX.isFinite()) return MeshBounds(0f, 0f, 0f, 0f, 0f, 0f)
        return MeshBounds(minX, minY, minZ, maxX, maxY, maxZ)
    }

    /**
     * Checks finite coordinates, valid index bounds, non-degenerate triangles,
     * and geometric normal vs vertex normal winding agreement.
     */
    fun validateIntegrity(): MeshIntegrityReport {
        val issues = mutableListOf<String>()
        var nonFinite = 0
        for (v in positions) if (!v.isFinite()) nonFinite++
        for (n in normals) if (!n.isFinite()) nonFinite++
        if (nonFinite > 0) issues.add("Found $nonFinite non-finite coordinates")

        var outOfBounds = 0
        var degenerate = 0
        var consistentWinding = 0
        val vCount = vertexCount

        for (t in 0 until triangleCount) {
            val i0 = indices[t * 3]
            val i1 = indices[t * 3 + 1]
            val i2 = indices[t * 3 + 2]
            if (i0 !in 0 until vCount || i1 !in 0 until vCount || i2 !in 0 until vCount) {
                outOfBounds++
                continue
            }
            if (i0 == i1 || i1 == i2 || i0 == i2) {
                degenerate++
                continue
            }
            val p0 = Vec3(positions[i0 * 3], positions[i0 * 3 + 1], positions[i0 * 3 + 2])
            val p1 = Vec3(positions[i1 * 3], positions[i1 * 3 + 1], positions[i1 * 3 + 2])
            val p2 = Vec3(positions[i2 * 3], positions[i2 * 3 + 1], positions[i2 * 3 + 2])
            val cross = (p1 - p0).cross(p2 - p0)
            val area2 = cross.length()
            if (area2 < 1e-8f) {
                degenerate++
                continue
            }
            val faceN = cross / area2
            val avgVertN = Vec3(
                normals[i0 * 3] + normals[i1 * 3] + normals[i2 * 3],
                normals[i0 * 3 + 1] + normals[i1 * 3 + 1] + normals[i2 * 3 + 1],
                normals[i0 * 3 + 2] + normals[i1 * 3 + 2] + normals[i2 * 3 + 2]
            )
            val avgLen = sqrt(avgVertN.x * avgVertN.x + avgVertN.y * avgVertN.y + avgVertN.z * avgVertN.z)
            if (avgLen > 1e-6f && faceN.dot(avgVertN / avgLen) > 0f) {
                consistentWinding++
            }
        }

        if (outOfBounds > 0) issues.add("$outOfBounds triangles have out-of-range indices")
        val validTris = (triangleCount - outOfBounds - degenerate).coerceAtLeast(1)
        val ratio = consistentWinding.toFloat() / validTris.toFloat()
        if (ratio < 0.90f && triangleCount > 0) {
            issues.add("Normal consistency ${(ratio * 100).toInt()}% below 90%")
        }

        return MeshIntegrityReport(
            isValid = vertexCount > 0 && triangleCount > 0 && nonFinite == 0 && outOfBounds == 0,
            vertexCount = vertexCount,
            triangleCount = triangleCount,
            nonFiniteCount = nonFinite,
            outOfBoundsIndexCount = outOfBounds,
            degenerateTriangleCount = degenerate,
            consistentNormalRatio = ratio,
            issues = issues
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CanonicalMesh) return false
        return name == other.name &&
            positions.contentEquals(other.positions) &&
            indices.contentEquals(other.indices)
    }

    override fun hashCode(): Int = name.hashCode() * 31 + positions.contentHashCode()
}
