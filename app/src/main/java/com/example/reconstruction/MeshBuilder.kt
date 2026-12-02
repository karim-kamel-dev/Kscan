package com.example.reconstruction

import com.example.exporters.CanonicalMesh
import com.example.model.Vec3
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class BuiltMeshResult(
    val mesh: CanonicalMesh,
    val holesFilled: Int,
    val flippedTrianglesCount: Int = 0,
    val faceNormals: FloatArray = FloatArray(0)
)

/**
 * Stage 4: Extracts a triangle mesh from the fused 3D TSDF volume via Marching Cubes,
 * enforces topologically consistent Counter-Clockwise (CCW) triangle winding via half-edge
 * propagation, runs a post-processing pass that computes face normals relative to observing
 * camera optical centers (and TSDF gradients) to repair inverted/inside-out geometry,
 * and computes area-weighted smooth vertex normals.
 */
class MeshBuilder {

    fun buildMeshFromTsdf(
        name: String,
        tsdfVolume: TsdfVolume?,
        alignment: FloorAndWallAlignmentResult,
        floorDetector: FloorPlaneDetector = FloorPlaneDetector(),
        applyCornerSafeSmoothing: Boolean = true,
        applyPlaneRegularization: Boolean = true,
        cameraPositions: List<Vec3> = emptyList()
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

        val floorShift = if (alignment.floorDetected) alignment.floorYShift else 0f
        val alignedCameras = if (floorShift != 0f) {
            cameraPositions.map { Vec3(it.x, it.y - floorShift, it.z) }
        } else {
            cameraPositions
        }

        // Shift by detected floor Y and snap flat architectural planes (floor, walls, ceiling)
        if (applyPlaneRegularization) {
            floorDetector.regularizeMeshVertices(posArr, alignment, snapBlend = 0.72f)
        } else if (alignment.floorDetected) {
            for (i in 0 until posArr.size / 3) {
                posArr[i * 3 + 1] -= floorShift
            }
        }

        if (applyCornerSafeSmoothing && posArr.isNotEmpty() && idxArr.isNotEmpty()) {
            cornerSafeSmooth(posArr, idxArr, iterations = 2)
        }

        // Post-processing Pass 1: Enforce manifold half-edge CCW consistency across adjacent triangles
        val topologyFlips = enforceConsistentCcwWinding(posArr, idxArr)

        // Post-processing Pass 2: Orient all connected components outward relative to camera centers & TSDF gradient
        val cameraFlips = orientComponentsRelativeToCameras(
            positions = posArr,
            indices = idxArr,
            cameraPositions = alignedCameras,
            tsdfVolume = tsdfVolume,
            floorYShift = floorShift
        )

        // Post-processing Pass 3: Compute explicit CCW face normals and area-weighted smooth vertex normals
        val faceNormArr = calculateFaceNormals(posArr, idxArr)
        val vertNormArr = computeSmoothNormals(posArr, idxArr)
        val uvArr = FloatArray((posArr.size / 3) * 2) { idx ->
            val v = idx / 2
            if (idx % 2 == 0) (posArr[v * 3] * 0.25f + 0.5f).coerceIn(0f, 1f)
            else (posArr[v * 3 + 2] * 0.25f + 0.5f).coerceIn(0f, 1f)
        }

        return BuiltMeshResult(
            mesh = CanonicalMesh(
                name = name,
                positions = posArr,
                normals = vertNormArr,
                colors = colArr,
                uvs = uvArr,
                indices = idxArr,
                metricScale = 1.0f
            ),
            holesFilled = mc.holesFilled,
            flippedTrianglesCount = topologyFlips + cameraFlips,
            faceNormals = faceNormArr
        )
    }

    /**
     * Standalone post-processing pass for any [CanonicalMesh] relative to a camera center
     * (or multiple camera centers). Enforces consistent CCW triangle winding across shared edges,
     * flips inverted components relative to the observing camera(s), and recomputes vertex normals.
     */
    fun postProcessMesh(
        mesh: CanonicalMesh,
        cameraCenter: Vec3
    ): CanonicalMesh = postProcessMesh(mesh, listOf(cameraCenter))

    fun postProcessMesh(
        mesh: CanonicalMesh,
        cameraPositions: List<Vec3>
    ): CanonicalMesh {
        if (mesh.vertexCount == 0 || mesh.triangleCount == 0) return mesh
        val posCopy = mesh.positions.copyOf()
        val idxCopy = mesh.indices.copyOf()
        enforceConsistentCcwWinding(posCopy, idxCopy)
        orientComponentsRelativeToCameras(
            positions = posCopy,
            indices = idxCopy,
            cameraPositions = cameraPositions,
            tsdfVolume = null,
            floorYShift = 0f
        )
        val normArr = computeSmoothNormals(posCopy, idxCopy)
        return mesh.copy(
            positions = posCopy,
            normals = normArr,
            indices = idxCopy
        )
    }

    /**
     * Pass 1: Enforces consistent Counter-Clockwise (CCW) triangle winding across every
     * edge-connected 2-manifold component. Adjacent triangles sharing edge (u, v) must traverse
     * it in opposite directions (u -> v vs v -> u); conflicting neighbors are flipped (i1 <-> i2).
     * Returns the number of triangles flipped to restore topological consistency.
     */
    fun enforceConsistentCcwWinding(positions: FloatArray, indices: IntArray): Int {
        val vCount = positions.size / 3
        val triCount = indices.size / 3
        if (vCount == 0 || triCount <= 1) return 0

        data class EdgeUse(val triIdx: Int, val forward: Boolean)

        fun undirectedKey(a: Int, b: Int): Long {
            val lo = min(a, b).toLong()
            val hi = max(a, b).toLong()
            return (lo shl 32) or (hi and 0xFFFFFFFFL)
        }

        val edgeUses = HashMap<Long, MutableList<EdgeUse>>(triCount * 2)
        for (t in 0 until triCount) {
            val a = indices[t * 3]
            val b = indices[t * 3 + 1]
            val c = indices[t * 3 + 2]
            if (a !in 0 until vCount || b !in 0 until vCount || c !in 0 until vCount) continue
            if (a == b || b == c || a == c) continue

            edgeUses.getOrPut(undirectedKey(a, b)) { ArrayList(2) }.add(EdgeUse(t, a < b))
            edgeUses.getOrPut(undirectedKey(b, c)) { ArrayList(2) }.add(EdgeUse(t, b < c))
            edgeUses.getOrPut(undirectedKey(c, a)) { ArrayList(2) }.add(EdgeUse(t, c < a))
        }

        // Build manifold adjacency list (only edges shared by exactly 2 triangles)
        val adj = Array(triCount) { ArrayList<Int>(3) }
        for (uses in edgeUses.values) {
            if (uses.size == 2) {
                val t0 = uses[0].triIdx
                val t1 = uses[1].triIdx
                if (t0 != t1) {
                    adj[t0].add(t1)
                    adj[t1].add(t0)
                }
            }
        }

        val visited = BooleanArray(triCount)
        val queue = ArrayDeque<Int>(64)
        var flippedCount = 0

        for (seed in 0 until triCount) {
            if (visited[seed]) continue
            val sa = indices[seed * 3]
            val sb = indices[seed * 3 + 1]
            val sc = indices[seed * 3 + 2]
            if (sa !in 0 until vCount || sb !in 0 until vCount || sc !in 0 until vCount) {
                visited[seed] = true
                continue
            }

            visited[seed] = true
            queue.addLast(seed)

            while (queue.isNotEmpty()) {
                val curr = queue.removeFirst()
                val ca = indices[curr * 3]
                val cb = indices[curr * 3 + 1]
                val cc = indices[curr * 3 + 2]
                val currEdges = longArrayOf(
                    undirectedKey(ca, cb),
                    undirectedKey(cb, cc),
                    undirectedKey(cc, ca)
                )
                val currDirs = booleanArrayOf(ca < cb, cb < cc, cc < ca)

                for (neigh in adj[curr]) {
                    if (visited[neigh]) continue
                    val na = indices[neigh * 3]
                    val nb = indices[neigh * 3 + 1]
                    val nc = indices[neigh * 3 + 2]
                    val neighEdges = longArrayOf(
                        undirectedKey(na, nb),
                        undirectedKey(nb, nc),
                        undirectedKey(nc, na)
                    )
                    val neighDirs = booleanArrayOf(na < nb, nb < nc, nc < na)

                    var sameDirection = false
                    var foundShared = false
                    for (e1 in 0..2) {
                        for (e2 in 0..2) {
                            if (currEdges[e1] == neighEdges[e2]) {
                                foundShared = true
                                sameDirection = (currDirs[e1] == neighDirs[e2])
                                break
                            }
                        }
                        if (foundShared) break
                    }

                    if (foundShared && sameDirection) {
                        // Flip neighbor winding so shared half-edge runs in opposite direction
                        val tmp = indices[neigh * 3 + 1]
                        indices[neigh * 3 + 1] = indices[neigh * 3 + 2]
                        indices[neigh * 3 + 2] = tmp
                        flippedCount++
                    }
                    visited[neigh] = true
                    queue.addLast(neigh)
                }
            }
        }

        return flippedCount
    }

    /**
     * Pass 2: Checks each edge-connected component's face normals against observing camera
     * optical centers (and TSDF surface gradient when available). Any component facing away
     * from its observing cameras (inside-out) has all triangles flipped (i1 <-> i2).
     */
    fun orientComponentsRelativeToCameras(
        positions: FloatArray,
        indices: IntArray,
        cameraPositions: List<Vec3>,
        tsdfVolume: TsdfVolume? = null,
        floorYShift: Float = 0f
    ): Int {
        val vCount = positions.size / 3
        val triCount = indices.size / 3
        if (vCount == 0 || triCount == 0) return 0
        if (cameraPositions.isEmpty() && tsdfVolume == null) return 0

        // Group triangles into edge-connected (fallback: vertex-connected) components
        val compId = IntArray(triCount) { -1 }
        val vertToTris = HashMap<Int, MutableList<Int>>(vCount)
        for (t in 0 until triCount) {
            val i0 = indices[t * 3]
            val i1 = indices[t * 3 + 1]
            val i2 = indices[t * 3 + 2]
            if (i0 !in 0 until vCount || i1 !in 0 until vCount || i2 !in 0 until vCount) continue
            vertToTris.getOrPut(i0) { ArrayList(4) }.add(t)
            vertToTris.getOrPut(i1) { ArrayList(4) }.add(t)
            vertToTris.getOrPut(i2) { ArrayList(4) }.add(t)
        }

        val components = ArrayList<MutableList<Int>>(16)
        val queue = ArrayDeque<Int>(64)
        for (seed in 0 until triCount) {
            if (compId[seed] != -1) continue
            val cid = components.size
            val members = ArrayList<Int>(64)
            compId[seed] = cid
            queue.addLast(seed)
            while (queue.isNotEmpty()) {
                val t = queue.removeFirst()
                members.add(t)
                for (k in 0..2) {
                    val v = indices[t * 3 + k]
                    val attached = vertToTris[v] ?: continue
                    for (nt in attached) {
                        if (compId[nt] == -1) {
                            compId[nt] = cid
                            queue.addLast(nt)
                        }
                    }
                }
            }
            components.add(members)
        }

        var flippedCount = 0
        for (members in components) {
            var score = 0f
            for (t in members) {
                val i0 = indices[t * 3]
                val i1 = indices[t * 3 + 1]
                val i2 = indices[t * 3 + 2]
                if (i0 !in 0 until vCount || i1 !in 0 until vCount || i2 !in 0 until vCount) continue

                val p0 = Vec3(positions[i0 * 3], positions[i0 * 3 + 1], positions[i0 * 3 + 2])
                val p1 = Vec3(positions[i1 * 3], positions[i1 * 3 + 1], positions[i1 * 3 + 2])
                val p2 = Vec3(positions[i2 * 3], positions[i2 * 3 + 1], positions[i2 * 3 + 2])
                val faceCross = (p1 - p0).cross(p2 - p0)
                val area2 = faceCross.length()
                if (area2 < 1e-8f) continue
                val faceN = faceCross / area2
                val centroid = (p0 + p1 + p2) * (1f / 3f)

                if (cameraPositions.isNotEmpty()) {
                    var nearestCam = cameraPositions[0]
                    var bestDistSq = Float.POSITIVE_INFINITY
                    for (cam in cameraPositions) {
                        val diff = cam - centroid
                        val dSq = diff.x * diff.x + diff.y * diff.y + diff.z * diff.z
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq
                            nearestCam = cam
                        }
                    }
                    val toCam = (nearestCam - centroid).normalized()
                    score += faceN.dot(toCam) * area2
                }

                if (tsdfVolume != null) {
                    val grad = sampleTsdfGradient(
                        tsdfVolume,
                        Vec3(centroid.x, centroid.y + floorYShift, centroid.z)
                    )
                    if (grad.lengthSquared() > 1e-8f) {
                        score += faceN.dot(grad.normalized()) * area2 * 1.5f
                    }
                }
            }

            if (score < 0f) {
                for (t in members) {
                    val tmp = indices[t * 3 + 1]
                    indices[t * 3 + 1] = indices[t * 3 + 2]
                    indices[t * 3 + 2] = tmp
                    flippedCount++
                }
            }
        }
        return flippedCount
    }

    /**
     * Compatibility entry point: enforces half-edge CCW consistency and camera-facing orientation.
     */
    fun enforceCameraFacingWinding(
        positions: FloatArray,
        indices: IntArray,
        cameraPositions: List<Vec3>
    ): Int {
        val f1 = enforceConsistentCcwWinding(positions, indices)
        val f2 = orientComponentsRelativeToCameras(positions, indices, cameraPositions)
        return f1 + f2
    }

    /**
     * Pass 3a: Explicitly computes unit face normals from CCW triangle winding
     * `(p1 - p0) × (p2 - p0)` after Pass 1 & Pass 2 have oriented triangles relative to cameras.
     */
    fun calculateFaceNormals(
        positions: FloatArray,
        indices: IntArray
    ): FloatArray {
        val vCount = positions.size / 3
        val triCount = indices.size / 3
        val faceNormals = FloatArray(triCount * 3)
        for (t in 0 until triCount) {
            val i0 = indices[t * 3]
            val i1 = indices[t * 3 + 1]
            val i2 = indices[t * 3 + 2]
            if (i0 !in 0 until vCount || i1 !in 0 until vCount || i2 !in 0 until vCount) continue

            val p0 = Vec3(positions[i0 * 3], positions[i0 * 3 + 1], positions[i0 * 3 + 2])
            val p1 = Vec3(positions[i1 * 3], positions[i1 * 3 + 1], positions[i1 * 3 + 2])
            val p2 = Vec3(positions[i2 * 3], positions[i2 * 3 + 1], positions[i2 * 3 + 2])
            var n = (p1 - p0).cross(p2 - p0).normalized()
            if (n.lengthSquared() < 1e-6f) {
                n = Vec3(0f, 1f, 0f)
            }
            faceNormals[t * 3] = n.x
            faceNormals[t * 3 + 1] = n.y
            faceNormals[t * 3 + 2] = n.z
        }
        return faceNormals
    }

    /**
     * Pass 3b: Computes area-weighted smooth per-vertex normals from CCW triangles.
     */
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
            val fn = (p1 - p0).cross(p2 - p0) // Area-weighted face normal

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

    /**
     * Samples central-difference TSDF gradient pointing from negative interior solid toward positive empty camera side.
     */
    private fun sampleTsdfGradient(volume: TsdfVolume, p: Vec3): Vec3 {
        val fx = (p.x - volume.originX) / volume.voxelSize
        val fy = (p.y - volume.originY) / volume.voxelSize
        val fz = (p.z - volume.originZ) / volume.voxelSize
        val ix = floor(fx).toInt().coerceIn(1, volume.nx - 2)
        val iy = floor(fy).toInt().coerceIn(1, volume.ny - 2)
        val iz = floor(fz).toInt().coerceIn(1, volume.nz - 2)

        val wXp = volume.weights[volume.index(ix + 1, iy, iz)]
        val wXm = volume.weights[volume.index(ix - 1, iy, iz)]
        val wYp = volume.weights[volume.index(ix, iy + 1, iz)]
        val wYm = volume.weights[volume.index(ix, iy - 1, iz)]
        val wZp = volume.weights[volume.index(ix, iy, iz + 1)]
        val wZm = volume.weights[volume.index(ix, iy, iz - 1)]

        val gx = if (wXp > 0f && wXm > 0f) volume.tsdf[volume.index(ix + 1, iy, iz)] - volume.tsdf[volume.index(ix - 1, iy, iz)] else 0f
        val gy = if (wYp > 0f && wYm > 0f) volume.tsdf[volume.index(ix, iy + 1, iz)] - volume.tsdf[volume.index(ix, iy - 1, iz)] else 0f
        val gz = if (wZp > 0f && wZm > 0f) volume.tsdf[volume.index(ix, iy, iz + 1)] - volume.tsdf[volume.index(ix, iy, iz - 1)] else 0f
        return Vec3(gx, gy, gz)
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
}
