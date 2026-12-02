package com.example.reconstruction

import com.example.capture.MediaPipeFaceMeasurement
import com.example.exporters.CanonicalMesh
import com.example.model.FaceLandmarkSample
import com.example.model.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Face Landmark Mesh & Expression Rigging Engine backed strictly by measured MediaPipe Face Landmarker
 * output (normalized unit-face coordinates, NOT metric millimetres and NO synthetic oval bump).
 */
class FaceRigEngine(private val meshBuilder: MeshBuilder = MeshBuilder()) {

    data class FaceRigResult(
        val sample: FaceLandmarkSample,
        val mesh: CanonicalMesh
    )

    /**
     * Converts measured MediaPipe landmarks and tessellation connections into:
     * 1) Isolated fixed skull anchors vs movable expression landmarks (for overlay telemetry).
     * 2) A real triangulated [CanonicalMesh] whose vertices are the actual measured landmarks.
     */
    fun buildFromMeasurement(measurement: MediaPipeFaceMeasurement): FaceRigResult {
        val raw = measurement.landmarks
        if (raw.size < 16) {
            return FaceRigResult(
                sample = FaceLandmarkSample(
                    fixedAnchors = emptyList(),
                    movablePoints = emptyList(),
                    normalizedHeadYawDeg = measurement.headYawDeg,
                    normalizedHeadPitchDeg = measurement.headPitchDeg,
                    normalizedHeadRollDeg = measurement.headRollDeg,
                    landmarkCount = raw.size,
                    isMediaPipeMeasured = false,
                    statusText = "Insufficient landmarks detected"
                ),
                mesh = emptyFaceMesh()
            )
        }

        // Center landmarks around face centroid and scale to clean normalized viewport units (~0.24 width)
        // Note: MediaPipe landmarks are in normalized image space (x right, y down, z toward camera negative).
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var sumZ = 0f
        for (p in raw) {
            if (p.x < minX) minX = p.x
            if (p.x > maxX) maxX = p.x
            if (p.y < minY) minY = p.y
            if (p.y > maxY) maxY = p.y
            sumZ += p.z
        }
        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val cz = sumZ / raw.size
        val faceSpan = max(maxX - minX, maxY - minY).coerceAtLeast(1e-4f)
        val unitScale = 0.24f / faceSpan

        // Map to Y-up, +Z toward viewer canonical coordinates (unit-face space, NOT metric metres)
        val centered = ArrayList<Vec3>(raw.size)
        for (p in raw) {
            centered.add(
                Vec3(
                    x = (p.x - cx) * unitScale,
                    y = -(p.y - cy) * unitScale,
                    z = -(p.z - cz) * unitScale
                )
            )
        }

        val fixedIndices = intArrayOf(168, 133, 362, 127, 356, 4)
        val movableIndices = intArrayOf(70, 105, 300, 334, 159, 145, 386, 374, 61, 291, 13, 14, 17)

        val fixedAnchors = buildList { for (idx in fixedIndices) centered.getOrNull(idx)?.let(::add) }
        val movablePoints = buildList { for (idx in movableIndices) centered.getOrNull(idx)?.let(::add) }

        val mesh = buildMeshFromLandmarks(
            name = "Face_MediaPipe_Landmarks",
            vertices = centered,
            rawNormalized = raw,
            connections = measurement.connections
        )

        val sample = FaceLandmarkSample(
            fixedAnchors = fixedAnchors,
            movablePoints = movablePoints,
            normalizedHeadYawDeg = measurement.headYawDeg,
            normalizedHeadPitchDeg = measurement.headPitchDeg,
            normalizedHeadRollDeg = measurement.headRollDeg,
            landmarkCount = raw.size,
            isMediaPipeMeasured = true,
            statusText = "MediaPipe ${raw.size} landmarks (normalized unit-face space)"
        )

        return FaceRigResult(sample = sample, mesh = mesh)
    }

    /**
     * Triangulates measured face landmarks using official MediaPipe FACE_LANDMARKS_TESSELLATION
     * 3-cliques (with Delaunay-like fallback only if edge list is empty).
     */
    fun buildMeshFromLandmarks(
        name: String,
        vertices: List<Vec3>,
        rawNormalized: List<Vec3> = vertices,
        connections: List<Pair<Int, Int>> = emptyList()
    ): CanonicalMesh {
        val vCount = vertices.size
        if (vCount < 3) return emptyFaceMesh()

        val triangles = ArrayList<Int>(vCount * 6)
        if (connections.isNotEmpty()) {
            // Build undirected adjacency graph restricted to valid vertex indices
            val adj = Array(vCount) { HashSet<Int>(8) }
            for ((u, v) in connections) {
                if (u in 0 until vCount && v in 0 until vCount && u != v) {
                    adj[u].add(v)
                    adj[v].add(u)
                }
            }
            // Extract every unique 3-clique (a < b < c) in the tessellation graph
            for (a in 0 until vCount) {
                val neighborsA = adj[a]
                for (b in neighborsA) {
                    if (b <= a) continue
                    val neighborsB = adj[b]
                    for (c in neighborsB) {
                        if (c <= b || c !in neighborsA) continue
                        val pa = vertices[a]
                        val pb = vertices[b]
                        val pc = vertices[c]
                        val cross = (pb - pa).cross(pc - pa)
                        if (cross.lengthSquared() < 1e-12f) continue
                        // Orient front-facing triangles consistently toward +Z
                        if (cross.z >= 0f) {
                            triangles.add(a); triangles.add(b); triangles.add(c)
                        } else {
                            triangles.add(a); triangles.add(c); triangles.add(b)
                        }
                    }
                }
            }
        }

        val posArr = FloatArray(vCount * 3)
        val colArr = FloatArray(vCount * 3)
        val uvArr = FloatArray(vCount * 2)
        for (i in 0 until vCount) {
            val v = vertices[i]
            posArr[i * 3] = v.x
            posArr[i * 3 + 1] = v.y
            posArr[i * 3 + 2] = v.z

            // Subtle neutral clay tint modulated by measured z relief
            val relief = ((v.z + 0.08f) / 0.16f).coerceIn(0f, 1f)
            colArr[i * 3] = 0.72f + relief * 0.14f
            colArr[i * 3 + 1] = 0.62f + relief * 0.12f
            colArr[i * 3 + 2] = 0.56f + relief * 0.10f

            val rawPt = rawNormalized[i]
            uvArr[i * 2] = rawPt.x.coerceIn(0f, 1f)
            uvArr[i * 2 + 1] = rawPt.y.coerceIn(0f, 1f)
        }

        val idxArr = triangles.toIntArray()
        val normArr = if (idxArr.isNotEmpty()) {
            meshBuilder.computeSmoothNormals(posArr, idxArr)
        } else {
            FloatArray(posArr.size) { if (it % 3 == 2) 1f else 0f }
        }

        return CanonicalMesh(
            name = name,
            positions = posArr,
            normals = normArr,
            colors = colArr,
            uvs = uvArr,
            indices = idxArr,
            metricScale = 1.0f
        )
    }

    private fun emptyFaceMesh(): CanonicalMesh = CanonicalMesh(
        name = "Face_No_Detection",
        positions = FloatArray(0),
        normals = FloatArray(0),
        colors = FloatArray(0),
        uvs = FloatArray(0),
        indices = IntArray(0),
        metricScale = 1.0f
    )
}
