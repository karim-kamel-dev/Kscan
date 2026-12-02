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
    val floorYShift: Float,
    val floorDetected: Boolean,
    val floorNormalAlignment: Float,
    val floorPlane: PlaneModel?,
    val ceilingPlane: PlaneModel?,
    val wallPlanes: List<PlaneModel>,
    val snappedWallPointsCount: Int
)

/**
 * Stage 3: Detects the lowest dominant horizontal floor plane via RANSAC (normal aligned with world up),
 * shifts world origin so the floor sits at Y = 0, and detects ceiling + vertical wall planes via RANSAC
 * so smooth architectural surfaces can be regularized after Marching Cubes extraction.
 */
class FloorPlaneDetector(
    private val floorDistanceThreshold: Float = 0.08f,
    private val wallDistanceThreshold: Float = 0.08f,
    private val ransacIterations: Int = 110
) {

    fun alignFloorAndRegularizeWalls(
        points: List<FusedPoint>,
        smoothWallRegularization: Boolean = true
    ): FloorAndWallAlignmentResult {
        if (points.size < 12) {
            return FloorAndWallAlignmentResult(
                alignedPoints = points,
                floorYShift = 0f,
                floorDetected = false,
                floorNormalAlignment = 1f,
                floorPlane = null,
                ceilingPlane = null,
                wallPlanes = emptyList(),
                snappedWallPointsCount = 0
            )
        }

        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (p in points) {
            minY = min(minY, p.position.y)
            maxY = max(maxY, p.position.y)
        }
        val heightSpan = (maxY - minY).coerceAtLeast(0.4f)
        val floorBandCutoff = minY + heightSpan * 0.42f
        val floorCandidates = points.filter { it.position.y <= floorBandCutoff }

        val rng = Random(42)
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
                if (n.y < 0.92f) continue

                val d = -n.dot(p0)
                var inliers = 0
                var ySum = 0f
                for (pt in floorCandidates) {
                    if (abs(n.dot(pt.position) + d) <= floorDistanceThreshold) {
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
        val shiftedPoints = points.map { pt ->
            val p = pt.position
            pt.copy(position = Vec3(p.x, p.y - bestFloorY, p.z))
        }

        val floorPlane = if (floorDetected) {
            PlaneModel(
                normal = Vec3(0f, 1f, 0f),
                d = 0f,
                inlierCount = bestFloorInliers,
                minX = shiftedPoints.minOf { it.position.x },
                maxX = shiftedPoints.maxOf { it.position.x },
                minY = -floorDistanceThreshold,
                maxY = floorDistanceThreshold,
                minZ = shiftedPoints.minOf { it.position.z },
                maxZ = shiftedPoints.maxOf { it.position.z }
            )
        } else null

        // Detect optional ceiling plane (horizontal band > 1.85m above floor)
        val ceilingCandidates = shiftedPoints.filter { it.position.y >= 1.85f }
        var ceilingPlane: PlaneModel? = null
        if (ceilingCandidates.size >= 12) {
            var bestCeilInliers = 0
            var bestCeilY = 0f
            for (iter in 0 until 60) {
                val p0 = ceilingCandidates[rng.nextInt(ceilingCandidates.size)].position
                val p1 = ceilingCandidates[rng.nextInt(ceilingCandidates.size)].position
                val p2 = ceilingCandidates[rng.nextInt(ceilingCandidates.size)].position
                var n = (p1 - p0).cross(p2 - p0)
                val len = n.length()
                if (len < 1e-4f) continue
                n /= len
                if (abs(n.y) < 0.92f) continue
                val d = -n.dot(p0)
                var inliers = 0
                var ySum = 0f
                for (pt in ceilingCandidates) {
                    if (abs(n.dot(pt.position) + d) <= floorDistanceThreshold) {
                        inliers++
                        ySum += pt.position.y
                    }
                }
                if (inliers > bestCeilInliers) {
                    bestCeilInliers = inliers
                    bestCeilY = ySum / inliers
                }
            }
            if (bestCeilInliers >= max(8, ceilingCandidates.size / 3)) {
                ceilingPlane = PlaneModel(
                    normal = Vec3(0f, -1f, 0f),
                    d = bestCeilY,
                    inlierCount = bestCeilInliers,
                    minX = ceilingCandidates.minOf { it.position.x },
                    maxX = ceilingCandidates.maxOf { it.position.x },
                    minY = bestCeilY - floorDistanceThreshold,
                    maxY = bestCeilY + floorDistanceThreshold,
                    minZ = ceilingCandidates.minOf { it.position.z },
                    maxZ = ceilingCandidates.maxOf { it.position.z }
                )
            }
        }

        // Detect up to 4 dominant vertical wall planes
        val wallCandidates = shiftedPoints.filter { it.position.y in 0.22f..2.85f }.toMutableList()
        val detectedWalls = mutableListOf<PlaneModel>()

        for (wallIdx in 0 until 4) {
            if (wallCandidates.size < 10) break
            var bestN = Vec3(0f, 0f, 1f)
            var bestD = 0f
            var bestInlierIndices = emptyList<Int>()

            for (iter in 0 until 75) {
                val p0 = wallCandidates[rng.nextInt(wallCandidates.size)].position
                val p1 = wallCandidates[rng.nextInt(wallCandidates.size)].position
                val dx = p1.x - p0.x
                val dz = p1.z - p0.z
                val segLen = sqrt(dx * dx + dz * dz)
                if (segLen < 0.22f) continue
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

            var minWX = Float.POSITIVE_INFINITY; var maxWX = Float.NEGATIVE_INFINITY
            var minWY = Float.POSITIVE_INFINITY; var maxWY = Float.NEGATIVE_INFINITY
            var minWZ = Float.POSITIVE_INFINITY; var maxWZ = Float.NEGATIVE_INFINITY
            for (idx in bestInlierIndices) {
                val pos = wallCandidates[idx].position
                minWX = min(minWX, pos.x); maxWX = max(maxWX, pos.x)
                minWY = min(minWY, pos.y); maxWY = max(maxWY, pos.y)
                minWZ = min(minWZ, pos.z); maxWZ = max(maxWZ, pos.z)
            }

            detectedWalls.add(
                PlaneModel(
                    normal = bestN,
                    d = bestD,
                    inlierCount = bestInlierIndices.size,
                    minX = minWX, maxX = maxWX,
                    minY = minWY, maxY = maxWY,
                    minZ = minWZ, maxZ = maxWZ
                )
            )

            val inlierSet = bestInlierIndices.toHashSet()
            val remaining = ArrayList<FusedPoint>(wallCandidates.size - inlierSet.size)
            for (i in wallCandidates.indices) {
                if (i !in inlierSet) remaining.add(wallCandidates[i])
            }
            wallCandidates.clear()
            wallCandidates.addAll(remaining)
        }

        var snappedCount = 0
        val regularizedPoints = if (smoothWallRegularization && detectedWalls.isNotEmpty()) {
            shiftedPoints.map { pt ->
                if (floorDetected && abs(pt.position.y) < floorDistanceThreshold) {
                    pt.copy(position = Vec3(pt.position.x, 0f, pt.position.z))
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
                        pt.copy(position = pt.position - bestPlane.normal * (signedDist * 0.75f))
                    } else pt
                }
            }
        } else shiftedPoints

        return FloorAndWallAlignmentResult(
            alignedPoints = regularizedPoints,
            floorYShift = bestFloorY,
            floorDetected = floorDetected,
            floorNormalAlignment = bestFloorNormal.y,
            floorPlane = floorPlane,
            ceilingPlane = ceilingPlane,
            wallPlanes = detectedWalls,
            snappedWallPointsCount = snappedCount
        )
    }

    /**
     * Regularizes Marching Cubes mesh vertices against detected RANSAC floor, ceiling, and wall planes
     * so flat architectural surfaces stay clean and free of voxel stair-stepping.
     */
    fun regularizeMeshVertices(
        positions: FloatArray,
        alignment: FloorAndWallAlignmentResult,
        snapBlend: Float = 0.78f
    ) {
        val margin = 0.25f
        val vCount = positions.size / 3
        for (i in 0 until vCount) {
            val x = positions[i * 3]
            val y = positions[i * 3 + 1] - alignment.floorYShift
            val z = positions[i * 3 + 2]
            var pt = Vec3(x, y, z)

            // Floor plane Y=0 snap
            if (alignment.floorDetected && abs(pt.y) < floorDistanceThreshold) {
                pt = Vec3(pt.x, pt.y * (1f - snapBlend), pt.z)
            } else if (alignment.ceilingPlane != null) {
                val cp = alignment.ceilingPlane
                if (pt.x in (cp.minX - margin)..(cp.maxX + margin) &&
                    pt.z in (cp.minZ - margin)..(cp.maxZ + margin)
                ) {
                    val dist = cp.normal.dot(pt) + cp.d
                    if (abs(dist) < floorDistanceThreshold) {
                        pt -= cp.normal * (dist * snapBlend)
                    }
                }
            }

            // Bounded wall planes snap
            var bestWall: PlaneModel? = null
            var bestDist = wallDistanceThreshold
            for (wall in alignment.wallPlanes) {
                if (pt.x !in (wall.minX - margin)..(wall.maxX + margin) ||
                    pt.y !in (wall.minY - margin)..(wall.maxY + margin) ||
                    pt.z !in (wall.minZ - margin)..(wall.maxZ + margin)
                ) {
                    continue
                }
                val dist = abs(wall.normal.dot(pt) + wall.d)
                if (dist < bestDist) {
                    bestDist = dist
                    bestWall = wall
                }
            }
            if (bestWall != null) {
                val signedDist = bestWall.normal.dot(pt) + bestWall.d
                pt -= bestWall.normal * (signedDist * snapBlend)
            }

            positions[i * 3] = pt.x
            positions[i * 3 + 1] = pt.y
            positions[i * 3 + 2] = pt.z
        }
    }
}
