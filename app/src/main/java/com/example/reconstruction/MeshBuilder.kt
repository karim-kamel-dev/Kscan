package com.example.reconstruction

import com.example.exporters.CanonicalMesh
import com.example.model.Vec3
import kotlin.math.sqrt

data class BuiltMeshResult(
    val mesh: CanonicalMesh,
    val holesFilled: Int
)

/**
 * Stage 4: Extracts a triangle mesh from the fused 3D TSDF volume via Marching Cubes,
 * fills small boundary holes, regularizes floor/wall/ceiling planes via RANSAC,
 * runs corner-preserving smoothing, and computes consistent smooth vertex normals.
 */
class MeshBuilder {

    fun buildMeshFromTsdf(
        name: String,
        tsdfVolume: TsdfVolume?,
        alignment: FloorAndWallAlignmentResult,
        floorDetector: FloorPlaneDetector = FloorPlaneDetector(),
        applyCornerSafeSmoothing: Boolean = true,
        applyPlaneRegularization: Boolean = true
    ): BuiltMeshResult {
        if (tsdfVolume == null) {
            return BuiltMeshResult(
                mesh = CanonicalMesh(
                    name = name,
                    positions = FloatArray(0),
                    normals = FloatArray(0),
                    colors = FloatArray(0),
                    uvs = FloatArray(0),
                    indices = IntArray(0)
                ),
                holesFilled = 0
            )
        }

        val mc = MarchingCubes.extractSurface(tsdfVolume, name, maxHoleEdges = 14)
        val posArr = mc.positions
        val colArr = mc.colors
        val idxArr = mc.indices

        // Shift by detected floor Y and snap flat architectural planes (floor, walls, ceiling)
        if (applyPlaneRegularization) {
            floorDetector.regularizeMeshVertices(posArr, alignment, snapBlend = 0.72f)
        } else if (alignment.floorDetected) {
            for (i in 0 until posArr.size / 3) {
                posArr[i * 3 + 1] -= alignment.floorYShift
            }
        }

        if (applyCornerSafeSmoothing && posArr.isNotEmpty() && idxArr.isNotEmpty()) {
            cornerSafeSmooth(posArr, idxArr, iterations = 2)
        }

        val normArr = computeSmoothNormals(posArr, idxArr)
        val uvArr = FloatArray((posArr.size / 3) * 2) { idx ->
            val v = idx / 2
            if (idx % 2 == 0) (posArr[v * 3] * 0.25f + 0.5f).coerceIn(0f, 1f)
            else (posArr[v * 3 + 2] * 0.25f + 0.5f).coerceIn(0f, 1f)
        }

        return BuiltMeshResult(
            mesh = CanonicalMesh(
                name = name,
                positions = posArr,
                normals = normArr,
                colors = colArr,
                uvs = uvArr,
                indices = idxArr,
                metricScale = 1.0f
            ),
            holesFilled = mc.holesFilled
        )
    }

    /**
     * Corner-preserving Laplacian smoothing: vertices belonging to high-displacement sharp corners
     * are anchored to preserve corners while flat interiors are gently denoised.
     */
    private fun cornerSafeSmooth(positions: FloatArray, indices: IntArray, iterations: Int) {
        val vCount = positions.size / 3
        if (vCount == 0 || indices.isEmpty()) return
        val adj = Array(vCount) { HashSet<Int>() }
        for (t in 0 until indices.size / 3) {
            val a = indices[t * 3]
            val b = indices[t * 3 + 1]
            val c = indices[t * 3 + 2]
            if (a in 0 until vCount && b in 0 until vCount && c in 0 until vCount) {
                adj[a].add(b); adj[a].add(c)
                adj[b].add(a); adj[b].add(c)
                adj[c].add(a); adj[c].add(b)
            }
        }

        val temp = positions.copyOf()
        repeat(iterations) {
            for (i in 0 until vCount) {
                val neighbors = adj[i]
                if (neighbors.size < 3) continue
                var sx = 0f; var sy = 0f; var sz = 0f
                for (n in neighbors) {
                    sx += positions[n * 3]
                    sy += positions[n * 3 + 1]
                    sz += positions[n * 3 + 2]
                }
                val inv = 1f / neighbors.size
                val cx = positions[i * 3]
                val cy = positions[i * 3 + 1]
                val cz = positions[i * 3 + 2]
                val dx = sx * inv - cx
                val dy = sy * inv - cy
                val dz = sz * inv - cz
                val disp = sqrt(dx * dx + dy * dy + dz * dz)
                val weight = if (disp > 0.06f) 0.05f else 0.30f
                temp[i * 3] = cx + dx * weight
                temp[i * 3 + 1] = cy + dy * weight
                temp[i * 3 + 2] = cz + dz * weight
            }
            System.arraycopy(temp, 0, positions, 0, positions.size)
        }
    }

    fun computeSmoothNormals(positions: FloatArray, indices: IntArray): FloatArray {
        val normals = FloatArray(positions.size)
        val vCount = positions.size / 3
        for (t in 0 until indices.size / 3) {
            val i0 = indices[t * 3]
            val i1 = indices[t * 3 + 1]
            val i2 = indices[t * 3 + 2]
            if (i0 !in 0 until vCount || i1 !in 0 until vCount || i2 !in 0 until vCount) continue

            val p0 = Vec3(positions[i0 * 3], positions[i0 * 3 + 1], positions[i0 * 3 + 2])
            val p1 = Vec3(positions[i1 * 3], positions[i1 * 3 + 1], positions[i1 * 3 + 2])
            val p2 = Vec3(positions[i2 * 3], positions[i2 * 3 + 1], positions[i2 * 3 + 2])
            val fn = (p1 - p0).cross(p2 - p0)

            normals[i0 * 3] += fn.x; normals[i0 * 3 + 1] += fn.y; normals[i0 * 3 + 2] += fn.z
            normals[i1 * 3] += fn.x; normals[i1 * 3 + 1] += fn.y; normals[i1 * 3 + 2] += fn.z
            normals[i2 * 3] += fn.x; normals[i2 * 3 + 1] += fn.y; normals[i2 * 3 + 2] += fn.z
        }
        for (i in 0 until vCount) {
            val nx = normals[i * 3]
            val ny = normals[i * 3 + 1]
            val nz = normals[i * 3 + 2]
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len > 1e-6f) {
                normals[i * 3] = nx / len
                normals[i * 3 + 1] = ny / len
                normals[i * 3 + 2] = nz / len
            } else {
                normals[i * 3 + 1] = 1f
            }
        }
        return normals
    }
}
