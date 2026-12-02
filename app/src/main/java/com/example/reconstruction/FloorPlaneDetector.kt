package com.example.reconstruction

import com.example.model.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

data class PlaneModel(
    val normal: Vec3,
    val d: Float, // normal.dot(p) + d = 0
    val inlierCount: Int,
    val minX: Float,
    val maxX: Float,
    val minY: Float,
    val maxY: Float,
    val minZ: Float,
    val maxZ: Float
)

data class FloorAndWallAlignmentResult(
    val alignedPoints: List<FusedPoint>,
    val floorYAfterShift: Float,
    val floorDetected: Boolean,
    val floorNormalAlignment: Float,
    val wallPlanes: List<PlaneModel>,
    val snappedWallPointsCount: Int
)

/**
 * Stage 3: Detects the lowest dominant horizontal floor plane via RANSAC (normal aligned with world up),
 * shifts world origin so the floor sits at ground level Y = 0, locks metric scale, and detects &
 * regularizes dominant vertical wall planes to reduce ripple on smooth walls.
 */
class FloorPlaneDetector(
    private val floorDistanceThreshold: Float = 0.09f,
    private val wallDistanceThreshold: Float = 0.08f,
    private val ransacIterations: Int = 90
) {

    fun alignFloorAndRegularizeWalls(
        points: List<FusedPoint>,
        smoothWallRegularization: Boolean = true
    ): FloorAndWallAlignmentResult {
        if (points.size < 12) {
            return FloorAndWallAlignmentResult(
                alignedPoints = points,
                floorYAfterShift = 0f,
                floorDetected = false,
                floorNormalAlignment = 1f,
                wallPlanes = emptyList(),
                snappedWallPointsCount = 0
            )
        }

        // Identify lowest 42% height band as floor candidate pool
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (p in points) {
            minY = min(minY, p.position.y)
            maxY = max(maxY, p.position.y)
        }
        val heightSpan = (maxY - minY).coerceAtLeast(0.5f)
        val floorBandCutoff = minY + heightSpan * 0.42f
        val floorCandidates = points.filter { it.position.y <= floorBandCutoff }

        val rng = Random(42) // deterministic RANSAC seed for reproducible geometry
        var bestFloorNormal = Vec3(0f, 1f, 0f)
        var bestFloorY = minY
        var bestFloorInliers = 0

        if (floorCandidates.size >= 6) {
            for (iter in 0 until ransacIterations) {
                val p0 = floorCandidates[rng.nextInt(floorCandidates.size)].position
                val p1 = floorCandidates[rng.nextInt(floorCandidates.size)].position
                val p2 = floorCandidates[rng.nextInt(floorCandidates.size)].position
                var n = (p1 - p0).cross(p2 - p0)
                val len = n.length()
                if (len < 1e-4f) continue
                n /= len
                if (n.y < 0f) n = n * -1f
                // Must be approximately horizontal (within ~22 deg of world up)
                if (n.y < 0.92f) continue

                val d = -n.dot(p0)
                var inliers = 0
                var ySum = 0f
                for (pt in floorCandidates) {
                    val dist = abs(n.dot(pt.position) + d)
                    if (dist <= floorDistanceThreshold) {
                        inliers++
                        ySum += pt.position.y
                    }
                }
                if (inliers > bestFloorInliers) {
                    bestFloorInliers = inliers
                    bestFloorNormal = n
                    bestFloorY = ySum / inliers
                }
            }
        }

        val floorDetected = bestFloorInliers >= max(4, floorCandidates.size / 6)

        // Shift world origin so detected floor plane sits cleanly at Y = 0.0f
        // Also gently level small floor tilt (< 12 deg) so walls stay plumb with world Y
        val tiltX = if (floorDetected && bestFloorNormal.y > 0.95f) -bestFloorNormal.x else 0f
        val tiltZ = if (floorDetected && bestFloorNormal.y > 0.95f) -bestFloorNormal.z else 0f

        val shiftedPoints = points.map { pt ->
            val p = pt.position
            val dyCorrection = p.x * tiltX + p.z * tiltZ
            val newY = (p.y - bestFloorY + dyCorrection).coerceAtLeast(0f)
            pt.copy(position = Vec3(p.x, newY, p.z))
        }

        // Detect up to 4 dominant vertical wall planes (Y > 0.25m)
        val wallCandidates = shiftedPoints.filter { it.position.y in 0.22f..2.65f }.toMutableList()
        val detectedWalls = mutableListOf<PlaneModel>()
        val wallAssignments = HashMap<Int, PlaneModel>()

        for (wallIdx in 0 until 4) {
            if (wallCandidates.size < 10) break
            var bestN = Vec3(0f, 0f, 1f)
            var bestD = 0f
            var bestInlierIndices = emptyList<Int>()

            for (iter in 0 until 75) {
                val p0 = wallCandidates[rng.nextInt(wallCandidates.size)].position
                val p1 = wallCandidates[rng.nextInt(wallCandidates.size)].position
                // Fit vertical plane passing near p0 and p1 in XZ
                val dx = p1.x - p0.x
                val dz = p1.z - p0.z
                val segLen = sqrt(dx * dx + dz * dz)
                if (segLen < 0.25f) continue
                val n = Vec3(-dz / segLen, 0f, dx / segLen)
                val d = -n.dot(p0)

                val inliers = ArrayList<Int>()
                for (i in wallCandidates.indices) {
                    if (abs(n.dot(wallCandidates[i].position) + d) <= wallDistanceThreshold) {
                        inliers.add(i)
                    }
                }
                if (inliers.size > bestInlierIndices.size) {
                    bestInlierIndices = inliers
                    bestN = n
                    bestD = d
                }
            }

            if (bestInlierIndices.size < max(8, shiftedPoints.size / 14)) break

            var minWX = Float.POSITIVE_INFINITY
            var maxWX = Float.NEGATIVE_INFINITY
            var minWY = Float.POSITIVE_INFINITY
            var maxWY = Float.NEGATIVE_INFINITY
            var minWZ = Float.POSITIVE_INFINITY
            var maxWZ = Float.NEGATIVE_INFINITY
            for (idx in bestInlierIndices) {
                val pos = wallCandidates[idx].position
                minWX = min(minWX, pos.x)
                maxWX = max(maxWX, pos.x)
                minWY = min(minWY, pos.y)
                maxWY = max(maxWY, pos.y)
                minWZ = min(minWZ, pos.z)
                maxWZ = max(maxWZ, pos.z)
            }

            val plane = PlaneModel(
                normal = bestN,
                d = bestD,
                inlierCount = bestInlierIndices.size,
                minX = minWX,
                maxX = maxWX,
                minY = minWY,
                maxY = maxWY,
                minZ = minWZ,
                maxZ = maxWZ
            )
            detectedWalls.add(plane)

            val inlierSet = bestInlierIndices.toHashSet()
            val remaining = ArrayList<FusedPoint>(wallCandidates.size - inlierSet.size)
            for (i in wallCandidates.indices) {
                if (i !in inlierSet) remaining.add(wallCandidates[i])
            }
            wallCandidates.clear()
            wallCandidates.addAll(remaining)
        }

        // Regularize smooth walls by projecting points within wall threshold toward fitted planes
        var snappedCount = 0
        val regularizedPoints = if (smoothWallRegularization && detectedWalls.isNotEmpty()) {
            shiftedPoints.mapIndexed { idx, pt ->
                if (pt.position.y < 0.18f) {
                    // Floor point flattening onto Y = 0
                    if (pt.position.y < 0.08f) {
                        pt.copy(position = Vec3(pt.position.x, 0f, pt.position.z))
                    } else pt
                } else {
                    var bestPlane: PlaneModel? = null
                    var bestDist = wallDistanceThreshold
                    for (plane in detectedWalls) {
                        val dist = abs(plane.normal.dot(pt.position) + plane.d)
                        if (dist < bestDist) {
                            bestDist = dist
                            bestPlane = plane
                        }
                    }
                    if (bestPlane != null) {
                        snappedCount++
                        val signedDist = bestPlane.normal.dot(pt.position) + bestPlane.d
                        // 75% projection preserves subtle wall reliefs while removing sensor ripple
                        val projected = pt.position - bestPlane.normal * (signedDist * 0.75f)
                        wallAssignments[idx] = bestPlane
                        pt.copy(position = projected)
                    } else pt
                }
            }
        } else shiftedPoints

        return FloorAndWallAlignmentResult(
            alignedPoints = regularizedPoints,
            floorYAfterShift = 0f,
            floorDetected = floorDetected,
            floorNormalAlignment = bestFloorNormal.y,
            wallPlanes = detectedWalls,
            snappedWallPointsCount = snappedCount
        )
    }
}
