package com.example.reconstruction

import com.example.exporters.CanonicalMesh
import com.example.model.Vec3
import com.example.model.blueOf
import com.example.model.greenOf
import com.example.model.redOf
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class MarchingCubesOutput(
    val positions: FloatArray,
    val colors: FloatArray,
    val indices: IntArray,
    val holesFilled: Int
)

/**
 * Standard Marching Cubes isosurface extractor operating on a 3D [TsdfVolume].
 * Welds shared edge vertices for connected topology and fills small boundary holes.
 */
object MarchingCubes {

    fun extractSurface(volume: TsdfVolume, name: String, maxHoleEdges: Int = 14): MarchingCubesOutput {
        val nx = volume.nx
        val ny = volume.ny
        val nz = volume.nz
        val h = volume.voxelSize

        val positions = ArrayList<Float>(4096)
        val colors = ArrayList<Float>(4096)
        val indices = ArrayList<Int>(8192)
        val edgeVertexCache = HashMap<Long, Int>(8192)

        val cornerPos = Array(8) { Vec3(0f, 0f, 0f) }
        val cornerVal = FloatArray(8)
        val cornerCol = IntArray(8)
        val cornerWeights = FloatArray(8)

        fun interpVertex(
            cA: Int, cB: Int,
            ix: Int, iy: Int, iz: Int,
            edgeLocalId: Int
        ): Int {
            // Canonical global edge key so adjacent cubes share the exact same vertex
            val key = globalEdgeKey(ix, iy, iz, edgeLocalId, nx, ny)
            edgeVertexCache[key]?.let { return it }

            val vA = cornerVal[cA]
            val vB = cornerVal[cB]
            val pA = cornerPos[cA]
            val pB = cornerPos[cB]
            val colA = cornerCol[cA]
            val colB = cornerCol[cB]

            val t = if (abs(vA - vB) < 1e-6f) 0.5f else (0f - vA) / (vB - vA)
            val clampedT = t.coerceIn(0f, 1f)

            val vx = pA.x + clampedT * (pB.x - pA.x)
            val vy = pA.y + clampedT * (pB.y - pA.y)
            val vz = pA.z + clampedT * (pB.z - pA.z)

            val r = (redOf(colA) + clampedT * (redOf(colB) - redOf(colA))) / 255f
            val g = (greenOf(colA) + clampedT * (greenOf(colB) - greenOf(colA))) / 255f
            val b = (blueOf(colA) + clampedT * (blueOf(colB) - blueOf(colA))) / 255f

            val vertIndex = positions.size / 3
            positions.add(vx); positions.add(vy); positions.add(vz)
            colors.add(r.coerceIn(0f, 1f)); colors.add(g.coerceIn(0f, 1f)); colors.add(b.coerceIn(0f, 1f))
            edgeVertexCache[key] = vertIndex
            return vertIndex
        }

        val edgeVerts = IntArray(12)

        for (iz in 0 until nz - 1) {
            val z0 = volume.originZ + iz * h
            val z1 = z0 + h
            for (iy in 0 until ny - 1) {
                val y0 = volume.originY + iy * h
                val y1 = y0 + h
                for (ix in 0 until nx - 1) {
                    val x0 = volume.originX + ix * h
                    val x1 = x0 + h

                    // Paul Bourke cube corner ordering:
                    // 0:(x0,y0,z0) 1:(x1,y0,z0) 2:(x1,y0,z1) 3:(x0,y0,z1)
                    // 4:(x0,y1,z0) 5:(x1,y1,z0) 6:(x1,y1,z1) 7:(x0,y1,z1)
                    val i0 = volume.index(ix, iy, iz)
                    val i1 = volume.index(ix + 1, iy, iz)
                    val i2 = volume.index(ix + 1, iy, iz + 1)
                    val i3 = volume.index(ix, iy, iz + 1)
                    val i4 = volume.index(ix, iy + 1, iz)
                    val i5 = volume.index(ix + 1, iy + 1, iz)
                    val i6 = volume.index(ix + 1, iy + 1, iz + 1)
                    val i7 = volume.index(ix, iy + 1, iz + 1)

                    cornerWeights[0] = volume.weights[i0]; cornerWeights[1] = volume.weights[i1]
                    cornerWeights[2] = volume.weights[i2]; cornerWeights[3] = volume.weights[i3]
                    cornerWeights[4] = volume.weights[i4]; cornerWeights[5] = volume.weights[i5]
                    cornerWeights[6] = volume.weights[i6]; cornerWeights[7] = volume.weights[i7]

                    // Skip unobserved empty space cubes (no weight at any corner)
                    if (cornerWeights[0] <= 0f || cornerWeights[1] <= 0f ||
                        cornerWeights[2] <= 0f || cornerWeights[3] <= 0f ||
                        cornerWeights[4] <= 0f || cornerWeights[5] <= 0f ||
                        cornerWeights[6] <= 0f || cornerWeights[7] <= 0f
                    ) {
                        continue
                    }

                    cornerVal[0] = volume.tsdf[i0]; cornerVal[1] = volume.tsdf[i1]
                    cornerVal[2] = volume.tsdf[i2]; cornerVal[3] = volume.tsdf[i3]
                    cornerVal[4] = volume.tsdf[i4]; cornerVal[5] = volume.tsdf[i5]
                    cornerVal[6] = volume.tsdf[i6]; cornerVal[7] = volume.tsdf[i7]

                    var cubeIndex = 0
                    if (cornerVal[0] < 0f) cubeIndex = cubeIndex or 1
                    if (cornerVal[1] < 0f) cubeIndex = cubeIndex or 2
                    if (cornerVal[2] < 0f) cubeIndex = cubeIndex or 4
                    if (cornerVal[3] < 0f) cubeIndex = cubeIndex or 8
                    if (cornerVal[4] < 0f) cubeIndex = cubeIndex or 16
                    if (cornerVal[5] < 0f) cubeIndex = cubeIndex or 32
                    if (cornerVal[6] < 0f) cubeIndex = cubeIndex or 64
                    if (cornerVal[7] < 0f) cubeIndex = cubeIndex or 128

                    val edgeFlags = EDGE_TABLE[cubeIndex]
                    if (edgeFlags == 0) continue

                    cornerPos[0] = Vec3(x0, y0, z0); cornerPos[1] = Vec3(x1, y0, z0)
                    cornerPos[2] = Vec3(x1, y0, z1); cornerPos[3] = Vec3(x0, y0, z1)
                    cornerPos[4] = Vec3(x0, y1, z0); cornerPos[5] = Vec3(x1, y1, z0)
                    cornerPos[6] = Vec3(x1, y1, z1); cornerPos[7] = Vec3(x0, y1, z1)

                    cornerCol[0] = volume.colors[i0]; cornerCol[1] = volume.colors[i1]
                    cornerCol[2] = volume.colors[i2]; cornerCol[3] = volume.colors[i3]
                    cornerCol[4] = volume.colors[i4]; cornerCol[5] = volume.colors[i5]
                    cornerCol[6] = volume.colors[i6]; cornerCol[7] = volume.colors[i7]

                    if ((edgeFlags and 1) != 0) edgeVerts[0] = interpVertex(0, 1, ix, iy, iz, 0)
                    if ((edgeFlags and 2) != 0) edgeVerts[1] = interpVertex(1, 2, ix, iy, iz, 1)
                    if ((edgeFlags and 4) != 0) edgeVerts[2] = interpVertex(2, 3, ix, iy, iz, 2)
                    if ((edgeFlags and 8) != 0) edgeVerts[3] = interpVertex(3, 0, ix, iy, iz, 3)
                    if ((edgeFlags and 16) != 0) edgeVerts[4] = interpVertex(4, 5, ix, iy, iz, 4)
                    if ((edgeFlags and 32) != 0) edgeVerts[5] = interpVertex(5, 6, ix, iy, iz, 5)
                    if ((edgeFlags and 64) != 0) edgeVerts[6] = interpVertex(6, 7, ix, iy, iz, 6)
                    if ((edgeFlags and 128) != 0) edgeVerts[7] = interpVertex(7, 4, ix, iy, iz, 7)
                    if ((edgeFlags and 256) != 0) edgeVerts[8] = interpVertex(0, 4, ix, iy, iz, 8)
                    if ((edgeFlags and 512) != 0) edgeVerts[9] = interpVertex(1, 5, ix, iy, iz, 9)
                    if ((edgeFlags and 1024) != 0) edgeVerts[10] = interpVertex(2, 6, ix, iy, iz, 10)
                    if ((edgeFlags and 2048) != 0) edgeVerts[11] = interpVertex(3, 7, ix, iy, iz, 11)

                    val triRow = TRI_TABLE[cubeIndex]
                    var t = 0
                    while (triRow[t] != -1) {
                        val v0 = edgeVerts[triRow[t]]
                        val v1 = edgeVerts[triRow[t + 1]]
                        val v2 = edgeVerts[triRow[t + 2]]
                        if (v0 != v1 && v1 != v2 && v0 != v2) {
                            // Standard CCW winding (v0, v1, v2) points outward from tsdf < 0 (solid) toward tsdf > 0 (camera)
                            indices.add(v0); indices.add(v1); indices.add(v2)
                        }
                        t += 3
                    }
                }
            }
        }

        // Fill small boundary loops (holes <= maxHoleEdges)
        val holesFilled = fillSmallHoles(positions, colors, indices, maxHoleEdges)

        return MarchingCubesOutput(
            positions = positions.toFloatArray(),
            colors = colors.toFloatArray(),
            indices = indices.toIntArray(),
            holesFilled = holesFilled
        )
    }

    private fun fillSmallHoles(
        positions: ArrayList<Float>,
        colors: ArrayList<Float>,
        indices: ArrayList<Int>,
        maxHoleEdges: Int
    ): Int {
        if (indices.isEmpty()) return 0
        val directedEdges = HashSet<Long>(indices.size)
        for (t in 0 until indices.size / 3) {
            val a = indices[t * 3]
            val b = indices[t * 3 + 1]
            val c = indices[t * 3 + 2]
            directedEdges.add(packEdge(a, b))
            directedEdges.add(packEdge(b, c))
            directedEdges.add(packEdge(c, a))
        }

        // Boundary edges have no opposite half-edge
        val nextMap = HashMap<Int, MutableList<Int>>()
        for (e in directedEdges) {
            val a = (e ushr 32).toInt()
            val b = (e and 0xFFFFFFFFL).toInt()
            if (!directedEdges.contains(packEdge(b, a))) {
                nextMap.getOrPut(a) { mutableListOf() }.add(b)
            }
        }

        val visited = HashSet<Long>()
        var holesFilled = 0

        for ((start, targets) in nextMap) {
            for (firstNext in targets) {
                if (visited.contains(packEdge(start, firstNext))) continue
                val loop = ArrayList<Int>(16)
                var curr = start
                var next = firstNext
                var closed = false

                while (loop.size <= maxHoleEdges + 2) {
                    val edgeKey = packEdge(curr, next)
                    if (!visited.add(edgeKey)) break
                    loop.add(curr)
                    if (next == start) {
                        closed = true
                        break
                    }
                    val candidates = nextMap[next] ?: break
                    val unvisitedNext = candidates.firstOrNull { !visited.contains(packEdge(next, it)) } ?: break
                    curr = next
                    next = unvisitedNext
                }

                if (closed && loop.size in 3..maxHoleEdges) {
                    // Add centroid vertex & fan triangles to seal small hole
                    var sx = 0f; var sy = 0f; var sz = 0f
                    var sr = 0f; var sg = 0f; var sb = 0f
                    for (vi in loop) {
                        sx += positions[vi * 3]; sy += positions[vi * 3 + 1]; sz += positions[vi * 3 + 2]
                        sr += colors[vi * 3]; sg += colors[vi * 3 + 1]; sb += colors[vi * 3 + 2]
                    }
                    val inv = 1f / loop.size
                    val centerIdx = positions.size / 3
                    positions.add(sx * inv); positions.add(sy * inv); positions.add(sz * inv)
                    colors.add(sr * inv); colors.add(sg * inv); colors.add(sb * inv)

                    for (k in loop.indices) {
                        val a = loop[k]
                        val b = loop[(k + 1) % loop.size]
                        // Opposite orientation to boundary edge (a -> b) seals the hole smoothly
                        indices.add(b); indices.add(a); indices.add(centerIdx)
                    }
                    holesFilled++
                }
            }
        }
        return holesFilled
    }

    private fun packEdge(a: Int, b: Int): Long = (a.toLong() shl 32) or (b.toLong() and 0xFFFFFFFFL)

    /**
     * Maps local cube edge (0..11) to canonical axis-aligned grid edge key so neighboring cubes share vertices.
     */
    private fun globalEdgeKey(ix: Int, iy: Int, iz: Int, localEdge: Int, nx: Int, ny: Int): Long {
        val (gx, gy, gz, axis) = when (localEdge) {
            0 -> intArrayOf(ix, iy, iz, 0)
            1 -> intArrayOf(ix + 1, iy, iz, 2)
            2 -> intArrayOf(ix, iy, iz + 1, 0)
            3 -> intArrayOf(ix, iy, iz, 2)
            4 -> intArrayOf(ix, iy + 1, iz, 0)
            5 -> intArrayOf(ix + 1, iy + 1, iz, 2)
            6 -> intArrayOf(ix, iy + 1, iz + 1, 0)
            7 -> intArrayOf(ix, iy + 1, iz, 2)
            8 -> intArrayOf(ix, iy, iz, 1)
            9 -> intArrayOf(ix + 1, iy, iz, 1)
            10 -> intArrayOf(ix + 1, iy, iz + 1, 1)
            else -> intArrayOf(ix, iy, iz + 1, 1)
        }
        val base = ((gz.toLong() * ny + gy) * nx + gx)
        return (base shl 2) or axis.toLong()
    }

    // Standard Paul Bourke Marching Cubes Edge Table (256 entries)
    private val EDGE_TABLE = intArrayOf(
        0x0, 0x109, 0x203, 0x30a, 0x406, 0x50f, 0x605, 0x70c,
        0x80c, 0x905, 0xa0f, 0xb06, 0xc0a, 0xd03, 0xe09, 0xf00,
        0x190, 0x99, 0x393, 0x29a, 0x596, 0x49f, 0x795, 0x69c,
        0x99c, 0x895, 0xb9f, 0xa96, 0xd9a, 0xc93, 0xf99, 0xe90,
        0x230, 0x339, 0x33, 0x13a, 0x636, 0x73f, 0x435, 0x53c,
        0xa3c, 0xb35, 0x83f, 0x936, 0xe3a, 0xf33, 0xc39, 0xd30,
        0x3a0, 0x2a9, 0x1a3, 0xaa, 0x7a6, 0x6af, 0x5a5, 0x4ac,
        0xbac, 0xaa5, 0x9af, 0x8a6, 0xfaa, 0xea3, 0xda9, 0xca0,
        0x460, 0x569, 0x663, 0x76a, 0x66, 0x16f, 0x265, 0x36c,
        0xc6c, 0xd65, 0xe6f, 0xf66, 0x86a, 0x963, 0xa69, 0xb60,
        0x5f0, 0x4f9, 0x7f3, 0x6fa, 0x1f6, 0xff, 0x3f5, 0x2fc,
        0xdfc, 0xcf5, 0xfff, 0xef6, 0x9fa, 0x8f3, 0xbf9, 0xaf0,
        0x650, 0x759, 0x453, 0x55a, 0x256, 0x35f, 0x55, 0x15c,
        0xe5c, 0xf55, 0xc5f, 0xd56, 0xa5a, 0xb53, 0x859, 0x950,
        0x7c0, 0x6c9, 0x5c3, 0x4ca, 0x3c6, 0x2cf, 0x1c5, 0xcc,
        0xfcc, 0xec5, 0xdcf, 0xcc6, 0xbca, 0xac3, 0x9c9, 0x8c0,
        0x8c0, 0x9c9, 0xac3, 0xbca, 0xcc6, 0xdcf, 0xec5, 0xfcc,
        0xcc, 0x1c5, 0x2cf, 0x3c6, 0x4ca, 0x5c3, 0x6c9, 0x7c0,
        0x950, 0x859, 0xb53, 0xa5a, 0xd56, 0xc5f, 0xf55, 0xe5c,
        0x15c, 0x55, 0x35f, 0x256, 0x55a, 0x453, 0x759, 0x650,
        0xaf0, 0xbf9, 0x8f3, 0x9fa, 0xef6, 0xfff, 0xcf5, 0xdfc,
        0x2fc, 0x3f5, 0xff, 0x1f6, 0x6fa, 0x7f3, 0x4f9, 0x5f0,
        0xb60, 0xa69, 0x963, 0x86a, 0xf66, 0xe6f, 0xd65, 0xc6c,
        0x36c, 0x265, 0x16f, 0x66, 0x76a, 0x663, 0x569, 0x460,
        0xca0, 0xda9, 0xea3, 0xfaa, 0x8a6, 0x9af, 0xaa5, 0xbac,
        0x4ac, 0x5a5, 0x6af, 0x7a6, 0xaa, 0x1a3, 0x2a9, 0x3a0,
        0xd30, 0xc39, 0xf33, 0xe3a, 0x936, 0x83f, 0xb35, 0xa3c,
        0x53c, 0x435, 0x73f, 0x636, 0x13a, 0x33, 0x339, 0x230,
        0xe90, 0xf99, 0xc93, 0xd9a, 0xa96, 0xb9f, 0x895, 0x99c,
        0x69c, 0x795, 0x49f, 0x596, 0x29a, 0x393, 0x99, 0x190,
        0xf00, 0xe09, 0xd03, 0xc0a, 0xb06, 0xa0f, 0x905, 0x80c,
        0x70c, 0x605, 0x50f, 0x406, 0x30a, 0x203, 0x109, 0x0
    )

    // Standard Paul Bourke Marching Cubes Triangle Table (256 x 16)
    private val TRI_TABLE = arrayOf(
        intArrayOf(-1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 8, 3, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 1, 9, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 8, 3, 9, 8, 1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 2, 10, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 8, 3, 1, 2, 10, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 2, 10, 0, 2, 9, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(2, 8, 3, 2, 10, 8, 10, 9, 8, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 11, 2, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 11, 2, 8, 11, 0, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 9, 0, 2, 3, 11, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 11, 2, 1, 9, 11, 9, 8, 11, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 10, 1, 11, 10, 3, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 10, 1, 0, 8, 10, 8, 11, 10, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 9, 0, 3, 11, 9, 11, 10, 9, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 8, 10, 10, 8, 11, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 7, 8, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 3, 0, 7, 3, 4, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 1, 9, 8, 4, 7, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 1, 9, 4, 7, 1, 7, 3, 1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 2, 10, 8, 4, 7, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 4, 7, 3, 0, 4, 1, 2, 10, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 2, 10, 9, 0, 2, 8, 4, 7, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(2, 10, 9, 2, 9, 7, 2, 7, 3, 7, 9, 4, -1, -1, -1, -1),
        intArrayOf(8, 4, 7, 3, 11, 2, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(11, 4, 7, 11, 2, 4, 2, 0, 4, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 0, 1, 8, 4, 7, 2, 3, 11, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 7, 11, 9, 4, 11, 9, 11, 2, 9, 2, 1, -1, -1, -1, -1),
        intArrayOf(3, 10, 1, 3, 11, 10, 7, 8, 4, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 11, 10, 1, 4, 11, 1, 0, 4, 7, 11, 4, -1, -1, -1, -1),
        intArrayOf(4, 7, 8, 9, 0, 11, 9, 11, 10, 11, 0, 3, -1, -1, -1, -1),
        intArrayOf(4, 7, 11, 4, 11, 9, 9, 11, 10, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 5, 4, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 5, 4, 0, 8, 3, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 5, 4, 1, 5, 0, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(8, 5, 4, 8, 3, 5, 3, 1, 5, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 2, 10, 9, 5, 4, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 0, 8, 1, 2, 10, 4, 9, 5, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(5, 2, 10, 5, 4, 2, 4, 0, 2, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(2, 10, 5, 3, 2, 5, 3, 5, 4, 3, 4, 8, -1, -1, -1, -1),
        intArrayOf(9, 5, 4, 2, 3, 11, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 11, 2, 0, 8, 11, 4, 9, 5, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 5, 4, 0, 1, 5, 2, 3, 11, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(2, 1, 5, 2, 5, 8, 2, 8, 11, 4, 8, 5, -1, -1, -1, -1),
        intArrayOf(10, 3, 11, 10, 1, 3, 9, 5, 4, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 9, 5, 0, 8, 1, 8, 10, 1, 8, 11, 10, -1, -1, -1, -1),
        intArrayOf(5, 4, 0, 5, 0, 11, 5, 11, 10, 11, 0, 3, -1, -1, -1, -1),
        intArrayOf(5, 4, 8, 5, 8, 10, 10, 8, 11, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 7, 8, 5, 7, 9, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 3, 0, 9, 5, 3, 5, 7, 3, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 7, 8, 0, 1, 7, 1, 5, 7, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 5, 3, 3, 5, 7, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 7, 8, 9, 5, 7, 10, 1, 2, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(10, 1, 2, 9, 5, 0, 5, 3, 0, 5, 7, 3, -1, -1, -1, -1),
        intArrayOf(8, 0, 2, 8, 2, 5, 8, 5, 7, 10, 5, 2, -1, -1, -1, -1),
        intArrayOf(2, 10, 5, 2, 5, 3, 3, 5, 7, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(7, 9, 5, 7, 8, 9, 3, 11, 2, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 5, 7, 9, 7, 2, 9, 2, 0, 2, 7, 11, -1, -1, -1, -1),
        intArrayOf(2, 3, 11, 0, 1, 8, 1, 7, 8, 1, 5, 7, -1, -1, -1, -1),
        intArrayOf(11, 2, 1, 11, 1, 7, 7, 1, 5, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 5, 8, 8, 5, 7, 10, 1, 3, 10, 3, 11, -1, -1, -1, -1),
        intArrayOf(5, 7, 0, 5, 0, 9, 7, 11, 0, 1, 0, 10, 11, 10, 0, -1),
        intArrayOf(11, 10, 0, 11, 0, 3, 10, 5, 0, 8, 0, 7, 5, 7, 0, -1),
        intArrayOf(11, 10, 5, 7, 11, 5, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(10, 6, 5, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 8, 3, 5, 10, 6, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 0, 1, 5, 10, 6, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 8, 3, 1, 9, 8, 5, 10, 6, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 6, 5, 2, 6, 1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 6, 5, 1, 2, 6, 3, 0, 8, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 6, 5, 9, 0, 6, 0, 2, 6, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(5, 9, 8, 5, 8, 2, 5, 2, 6, 3, 2, 8, -1, -1, -1, -1),
        intArrayOf(2, 3, 11, 10, 6, 5, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(11, 0, 8, 11, 2, 0, 10, 6, 5, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 1, 9, 2, 3, 11, 5, 10, 6, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(5, 10, 6, 1, 9, 2, 9, 11, 2, 9, 8, 11, -1, -1, -1, -1),
        intArrayOf(6, 3, 11, 6, 5, 3, 5, 1, 3, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 8, 11, 0, 11, 5, 0, 5, 1, 5, 11, 6, -1, -1, -1, -1),
        intArrayOf(3, 11, 6, 0, 3, 6, 0, 6, 5, 0, 5, 9, -1, -1, -1, -1),
        intArrayOf(6, 5, 9, 6, 9, 11, 11, 9, 8, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(5, 10, 6, 4, 7, 8, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 3, 0, 4, 7, 3, 6, 5, 10, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 9, 0, 5, 10, 6, 8, 4, 7, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(10, 6, 5, 1, 9, 7, 1, 7, 3, 7, 9, 4, -1, -1, -1, -1),
        intArrayOf(6, 1, 2, 6, 5, 1, 4, 7, 8, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 2, 5, 5, 2, 6, 3, 0, 4, 3, 4, 7, -1, -1, -1, -1),
        intArrayOf(8, 4, 7, 9, 0, 5, 0, 6, 5, 0, 2, 6, -1, -1, -1, -1),
        intArrayOf(7, 3, 9, 7, 9, 4, 3, 2, 9, 5, 9, 6, 2, 6, 9, -1),
        intArrayOf(3, 11, 2, 7, 8, 4, 10, 6, 5, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(5, 10, 6, 4, 7, 2, 4, 2, 0, 2, 7, 11, -1, -1, -1, -1),
        intArrayOf(0, 1, 9, 4, 7, 8, 2, 3, 11, 5, 10, 6, -1, -1, -1, -1),
        intArrayOf(9, 2, 1, 9, 11, 2, 9, 4, 11, 7, 11, 4, 5, 10, 6, -1),
        intArrayOf(8, 4, 7, 3, 11, 5, 3, 5, 1, 5, 11, 6, -1, -1, -1, -1),
        intArrayOf(5, 1, 11, 5, 11, 6, 1, 0, 11, 7, 11, 4, 0, 4, 11, -1),
        intArrayOf(0, 5, 9, 0, 6, 5, 0, 3, 6, 11, 6, 3, 8, 4, 7, -1),
        intArrayOf(6, 5, 9, 6, 9, 11, 4, 7, 9, 7, 11, 9, -1, -1, -1, -1),
        intArrayOf(10, 4, 9, 6, 4, 10, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 10, 6, 4, 9, 10, 0, 8, 3, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(10, 0, 1, 10, 6, 0, 6, 4, 0, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(8, 3, 1, 8, 1, 6, 8, 6, 4, 6, 1, 10, -1, -1, -1, -1),
        intArrayOf(1, 4, 9, 1, 2, 4, 2, 6, 4, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 0, 8, 1, 2, 9, 2, 4, 9, 2, 6, 4, -1, -1, -1, -1),
        intArrayOf(0, 2, 4, 4, 2, 6, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(8, 3, 2, 8, 2, 4, 4, 2, 6, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(10, 4, 9, 10, 6, 4, 11, 2, 3, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 8, 2, 2, 8, 11, 4, 9, 10, 4, 10, 6, -1, -1, -1, -1),
        intArrayOf(3, 11, 2, 0, 1, 6, 0, 6, 4, 6, 1, 10, -1, -1, -1, -1),
        intArrayOf(6, 4, 1, 6, 1, 10, 4, 8, 1, 2, 1, 11, 8, 11, 1, -1),
        intArrayOf(9, 6, 4, 9, 3, 6, 9, 1, 3, 11, 6, 3, -1, -1, -1, -1),
        intArrayOf(8, 11, 1, 8, 1, 0, 11, 6, 1, 9, 1, 4, 6, 4, 1, -1),
        intArrayOf(3, 11, 6, 3, 6, 0, 0, 6, 4, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(6, 4, 8, 11, 6, 8, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(7, 10, 6, 7, 8, 10, 8, 9, 10, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 7, 3, 0, 10, 7, 0, 9, 10, 6, 7, 10, -1, -1, -1, -1),
        intArrayOf(10, 6, 7, 1, 10, 7, 1, 7, 8, 1, 8, 0, -1, -1, -1, -1),
        intArrayOf(10, 6, 7, 10, 7, 1, 1, 7, 3, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 2, 6, 1, 6, 8, 1, 8, 9, 8, 6, 7, -1, -1, -1, -1),
        intArrayOf(2, 6, 9, 2, 9, 1, 6, 7, 9, 0, 9, 3, 7, 3, 9, -1),
        intArrayOf(7, 8, 0, 7, 0, 6, 6, 0, 2, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(7, 3, 2, 6, 7, 2, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(2, 3, 11, 10, 6, 8, 10, 8, 9, 8, 6, 7, -1, -1, -1, -1),
        intArrayOf(2, 0, 7, 2, 7, 11, 0, 9, 7, 6, 7, 10, 9, 10, 7, -1),
        intArrayOf(1, 8, 0, 1, 7, 8, 1, 10, 7, 6, 7, 10, 2, 3, 11, -1),
        intArrayOf(11, 2, 1, 11, 1, 7, 10, 6, 1, 6, 7, 1, -1, -1, -1, -1),
        intArrayOf(8, 9, 6, 8, 6, 7, 9, 1, 6, 11, 6, 3, 1, 3, 6, -1),
        intArrayOf(0, 9, 1, 11, 6, 7, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(7, 8, 0, 7, 0, 6, 3, 11, 0, 11, 6, 0, -1, -1, -1, -1),
        intArrayOf(7, 11, 6, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(7, 6, 11, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 0, 8, 11, 7, 6, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 1, 9, 11, 7, 6, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(8, 1, 9, 8, 3, 1, 11, 7, 6, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(10, 1, 2, 6, 11, 7, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 2, 10, 3, 0, 8, 6, 11, 7, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(2, 9, 0, 2, 10, 9, 6, 11, 7, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(6, 11, 7, 2, 10, 3, 10, 8, 3, 10, 9, 8, -1, -1, -1, -1),
        intArrayOf(7, 2, 3, 6, 2, 7, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(7, 0, 8, 7, 6, 0, 6, 2, 0, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(2, 7, 6, 2, 3, 7, 0, 1, 9, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 6, 2, 1, 8, 6, 1, 9, 8, 8, 7, 6, -1, -1, -1, -1),
        intArrayOf(10, 7, 6, 10, 1, 7, 1, 3, 7, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(10, 7, 6, 1, 7, 10, 1, 8, 7, 1, 0, 8, -1, -1, -1, -1),
        intArrayOf(0, 3, 7, 0, 7, 10, 0, 10, 9, 6, 10, 7, -1, -1, -1, -1),
        intArrayOf(7, 6, 10, 7, 10, 8, 8, 10, 9, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(6, 8, 4, 11, 8, 6, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 6, 11, 3, 0, 6, 0, 4, 6, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(8, 6, 11, 8, 4, 6, 9, 0, 1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 4, 6, 9, 6, 3, 9, 3, 1, 11, 3, 6, -1, -1, -1, -1),
        intArrayOf(6, 8, 4, 6, 11, 8, 2, 10, 1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 2, 10, 3, 0, 11, 0, 6, 11, 0, 4, 6, -1, -1, -1, -1),
        intArrayOf(4, 11, 8, 4, 6, 11, 0, 2, 9, 2, 10, 9, -1, -1, -1, -1),
        intArrayOf(10, 9, 3, 10, 3, 2, 9, 4, 3, 11, 3, 6, 4, 6, 3, -1),
        intArrayOf(8, 2, 3, 8, 4, 2, 4, 6, 2, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 4, 2, 4, 6, 2, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 9, 0, 2, 3, 4, 2, 4, 6, 4, 3, 8, -1, -1, -1, -1),
        intArrayOf(1, 9, 4, 1, 4, 2, 2, 4, 6, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(8, 1, 3, 8, 6, 1, 8, 4, 6, 6, 10, 1, -1, -1, -1, -1),
        intArrayOf(10, 1, 0, 10, 0, 6, 6, 0, 4, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 6, 3, 4, 3, 8, 6, 10, 3, 0, 3, 9, 10, 9, 3, -1),
        intArrayOf(10, 9, 4, 6, 10, 4, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 9, 5, 7, 6, 11, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 8, 3, 4, 9, 5, 11, 7, 6, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(5, 0, 1, 5, 4, 0, 7, 6, 11, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(11, 7, 6, 8, 3, 4, 3, 5, 4, 3, 1, 5, -1, -1, -1, -1),
        intArrayOf(9, 5, 4, 10, 1, 2, 7, 6, 11, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(6, 11, 7, 1, 2, 10, 0, 8, 3, 4, 9, 5, -1, -1, -1, -1),
        intArrayOf(7, 6, 11, 5, 4, 10, 4, 2, 10, 4, 0, 2, -1, -1, -1, -1),
        intArrayOf(3, 4, 8, 3, 5, 4, 3, 2, 5, 10, 5, 2, 11, 7, 6, -1),
        intArrayOf(7, 2, 3, 7, 6, 2, 5, 4, 9, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 5, 4, 0, 8, 6, 0, 6, 2, 6, 8, 7, -1, -1, -1, -1),
        intArrayOf(3, 6, 2, 3, 7, 6, 1, 5, 0, 5, 4, 0, -1, -1, -1, -1),
        intArrayOf(6, 2, 8, 6, 8, 7, 2, 1, 8, 4, 8, 5, 1, 5, 8, -1),
        intArrayOf(9, 5, 4, 10, 1, 6, 1, 7, 6, 1, 3, 7, -1, -1, -1, -1),
        intArrayOf(1, 6, 10, 1, 7, 6, 1, 0, 7, 8, 7, 0, 9, 5, 4, -1),
        intArrayOf(4, 0, 10, 4, 10, 5, 0, 3, 10, 6, 10, 7, 3, 7, 10, -1),
        intArrayOf(7, 6, 10, 7, 10, 8, 5, 4, 10, 4, 8, 10, -1, -1, -1, -1),
        intArrayOf(6, 9, 5, 6, 11, 9, 11, 8, 9, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 6, 11, 0, 6, 3, 0, 5, 6, 0, 9, 5, -1, -1, -1, -1),
        intArrayOf(0, 11, 8, 0, 5, 11, 0, 1, 5, 5, 6, 11, -1, -1, -1, -1),
        intArrayOf(6, 11, 3, 6, 3, 5, 5, 3, 1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 2, 10, 9, 5, 11, 9, 11, 8, 11, 5, 6, -1, -1, -1, -1),
        intArrayOf(0, 11, 3, 0, 6, 11, 0, 9, 6, 5, 6, 9, 1, 2, 10, -1),
        intArrayOf(11, 8, 5, 11, 5, 6, 8, 0, 5, 10, 5, 2, 0, 2, 5, -1),
        intArrayOf(6, 11, 3, 6, 3, 5, 2, 10, 3, 10, 5, 3, -1, -1, -1, -1),
        intArrayOf(5, 8, 9, 5, 2, 8, 5, 6, 2, 3, 8, 2, -1, -1, -1, -1),
        intArrayOf(9, 5, 6, 9, 6, 0, 0, 6, 2, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 5, 8, 1, 8, 0, 5, 6, 8, 3, 8, 2, 6, 2, 8, -1),
        intArrayOf(1, 5, 6, 2, 1, 6, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 3, 6, 1, 6, 10, 3, 8, 6, 5, 6, 9, 8, 9, 6, -1),
        intArrayOf(10, 1, 0, 10, 0, 6, 9, 5, 0, 5, 6, 0, -1, -1, -1, -1),
        intArrayOf(0, 3, 8, 5, 6, 10, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(10, 5, 6, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(11, 5, 10, 7, 5, 11, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(11, 5, 10, 11, 7, 5, 8, 3, 0, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(5, 11, 7, 5, 10, 11, 1, 9, 0, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(10, 7, 5, 10, 11, 7, 9, 8, 1, 8, 3, 1, -1, -1, -1, -1),
        intArrayOf(11, 1, 2, 11, 7, 1, 7, 5, 1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 8, 3, 1, 2, 7, 1, 7, 5, 7, 2, 11, -1, -1, -1, -1),
        intArrayOf(9, 7, 5, 9, 2, 7, 9, 0, 2, 2, 11, 7, -1, -1, -1, -1),
        intArrayOf(7, 5, 2, 7, 2, 11, 5, 9, 2, 3, 2, 8, 9, 8, 2, -1),
        intArrayOf(2, 5, 10, 2, 3, 5, 3, 7, 5, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(8, 2, 0, 8, 5, 2, 8, 7, 5, 10, 2, 5, -1, -1, -1, -1),
        intArrayOf(9, 0, 1, 5, 10, 3, 5, 3, 7, 3, 10, 2, -1, -1, -1, -1),
        intArrayOf(9, 8, 2, 9, 2, 1, 8, 7, 2, 10, 2, 5, 7, 5, 2, -1),
        intArrayOf(1, 3, 5, 3, 7, 5, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 8, 7, 0, 7, 1, 1, 7, 5, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 0, 3, 9, 3, 5, 5, 3, 7, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 8, 7, 5, 9, 7, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(5, 8, 4, 5, 10, 8, 10, 11, 8, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(5, 0, 4, 5, 11, 0, 5, 10, 11, 11, 3, 0, -1, -1, -1, -1),
        intArrayOf(0, 1, 9, 8, 4, 10, 8, 10, 11, 10, 4, 5, -1, -1, -1, -1),
        intArrayOf(10, 11, 4, 10, 4, 5, 11, 3, 4, 9, 4, 1, 3, 1, 4, -1),
        intArrayOf(2, 5, 1, 2, 8, 5, 2, 11, 8, 4, 5, 8, -1, -1, -1, -1),
        intArrayOf(0, 4, 11, 0, 11, 3, 4, 5, 11, 2, 11, 1, 5, 1, 11, -1),
        intArrayOf(0, 2, 5, 0, 5, 9, 2, 11, 5, 4, 5, 8, 11, 8, 5, -1),
        intArrayOf(9, 4, 5, 2, 11, 3, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(2, 5, 10, 3, 5, 2, 3, 4, 5, 3, 8, 4, -1, -1, -1, -1),
        intArrayOf(5, 10, 2, 5, 2, 4, 4, 2, 0, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 10, 2, 3, 5, 10, 3, 8, 5, 4, 5, 8, 0, 1, 9, -1),
        intArrayOf(5, 10, 2, 5, 2, 4, 1, 9, 2, 9, 4, 2, -1, -1, -1, -1),
        intArrayOf(8, 4, 5, 8, 5, 3, 3, 5, 1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 4, 5, 1, 0, 5, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(8, 4, 5, 8, 5, 3, 9, 0, 5, 0, 3, 5, -1, -1, -1, -1),
        intArrayOf(9, 4, 5, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 11, 7, 4, 9, 11, 9, 10, 11, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 8, 3, 4, 9, 7, 9, 11, 7, 9, 10, 11, -1, -1, -1, -1),
        intArrayOf(1, 10, 11, 1, 11, 4, 1, 4, 0, 7, 4, 11, -1, -1, -1, -1),
        intArrayOf(3, 1, 4, 3, 4, 8, 1, 10, 4, 7, 4, 11, 10, 11, 4, -1),
        intArrayOf(4, 11, 7, 9, 11, 4, 9, 2, 11, 9, 1, 2, -1, -1, -1, -1),
        intArrayOf(9, 7, 4, 9, 11, 7, 9, 1, 11, 2, 11, 1, 0, 8, 3, -1),
        intArrayOf(11, 7, 4, 11, 4, 2, 2, 4, 0, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(11, 7, 4, 11, 4, 2, 8, 3, 4, 3, 2, 4, -1, -1, -1, -1),
        intArrayOf(2, 9, 10, 2, 7, 9, 2, 3, 7, 7, 4, 9, -1, -1, -1, -1),
        intArrayOf(9, 10, 7, 9, 7, 4, 10, 2, 7, 8, 7, 0, 2, 0, 7, -1),
        intArrayOf(3, 7, 10, 3, 10, 2, 7, 4, 10, 1, 10, 0, 4, 0, 10, -1),
        intArrayOf(1, 10, 2, 8, 7, 4, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 9, 1, 4, 1, 7, 7, 1, 3, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 9, 1, 4, 1, 7, 0, 8, 1, 8, 7, 1, -1, -1, -1, -1),
        intArrayOf(4, 0, 3, 7, 4, 3, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(4, 8, 7, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 10, 8, 10, 11, 8, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 0, 9, 3, 9, 11, 11, 9, 10, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 1, 10, 0, 10, 8, 8, 10, 11, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 1, 10, 11, 3, 10, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 2, 11, 1, 11, 9, 9, 11, 8, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 0, 9, 3, 9, 11, 1, 2, 9, 2, 11, 9, -1, -1, -1, -1),
        intArrayOf(0, 2, 11, 8, 0, 11, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(3, 2, 11, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(2, 3, 8, 2, 8, 10, 10, 8, 9, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(9, 10, 2, 0, 9, 2, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(2, 3, 8, 2, 8, 10, 0, 1, 8, 1, 10, 8, -1, -1, -1, -1),
        intArrayOf(1, 10, 2, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(1, 3, 8, 9, 1, 8, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 9, 1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(0, 3, 8, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1),
        intArrayOf(-1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1)
    )
}
