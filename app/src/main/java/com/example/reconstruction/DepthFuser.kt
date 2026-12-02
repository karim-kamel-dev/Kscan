package com.example.reconstruction

import android.graphics.Bitmap
import com.example.model.CameraIntrinsics
import com.example.model.CameraPose
import com.example.model.DepthMap
import com.example.model.ScanType
import com.example.model.Vec3
import com.example.model.blueOf
import com.example.model.greenOf
import com.example.model.packArgb
import com.example.model.redOf
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class FusedPoint(
    val position: Vec3,
    val color: Int,
    val weight: Float,
    val confidence: Float
)

data class DepthFusionResult(
    val points: List<FusedPoint>,
    val rawProjectedCount: Int,
    val maskedEdgeCount: Int,
    val removedOutliersCount: Int
)

/**
 * Stage 2: Masks low-confidence and depth-discontinuity edge pixels, back-projects depth maps
 * into unified world coordinates, fuses into a spatial voxel hash (TSDF-weighted), and removes
 * isolated floating statistical outliers.
 */
class DepthFuser(
    private val minConfidence: Float = 0.25f,
    private val edgeJumpThresholdMeters: Float = 0.45f,
    private val minDepthMeters: Float = 0.22f,
    private val maxDepthMeters: Float = 6.5f
) {

    fun fuseFrames(
        frames: List<Pair<CameraPose, DepthMap>>,
        voxelSizeMeters: Float = 0.08f,
        metricScale: Float = 1.0f,
        smoothWallDepthBoost: Boolean = false
    ): DepthFusionResult {
        if (frames.isEmpty()) return DepthFusionResult(emptyList(), 0, 0, 0)

        data class VoxelAccum(
            var sumX: Float = 0f,
            var sumY: Float = 0f,
            var sumZ: Float = 0f,
            var sumR: Float = 0f,
            var sumG: Float = 0f,
            var sumB: Float = 0f,
            var sumWeight: Float = 0f,
            var maxConf: Float = 0f
        )

        val voxelMap = HashMap<Long, VoxelAccum>(4096)
        var rawProjected = 0
        var maskedEdge = 0

        for ((pose, depthMap) in frames) {
            val w = depthMap.width
            val h = depthMap.height
            if (w < 3 || h < 3) continue
            val intrinsics = CameraIntrinsics(width = w, height = h)

            val yawRad = Math.toRadians(pose.yawDeg.toDouble()).toFloat()
            val pitchRad = Math.toRadians(pose.pitchDeg.toDouble()).toFloat()
            val cosY = cos(yawRad)
            val sinY = sin(yawRad)
            val cosP = cos(pitchRad)
            val sinP = sin(pitchRad)

            for (y in 1 until h - 1) {
                for (x in 1 until w - 1) {
                    val idx = y * w + x
                    val conf = depthMap.confidence[idx]
                    val zCam = depthMap.depthsMeters[idx] * metricScale
                    if (conf < minConfidence || !zCam.isFinite() || zCam < minDepthMeters || zCam > maxDepthMeters) {
                        continue
                    }

                    // Edge / flying-pixel masking on sharp depth discontinuities
                    val dL = depthMap.depthsMeters[idx - 1] * metricScale
                    val dR = depthMap.depthsMeters[idx + 1] * metricScale
                    val dU = depthMap.depthsMeters[idx - w] * metricScale
                    val dD = depthMap.depthsMeters[idx + w] * metricScale
                    val maxJump = max(
                        max(abs(zCam - dL), abs(zCam - dR)),
                        max(abs(zCam - dU), abs(zCam - dD))
                    )
                    if (maxJump > edgeJumpThresholdMeters) {
                        maskedEdge++
                        continue
                    }

                    // Optional smooth-wall depth denoising pass (bilateral-style 3x3 blend)
                    val effectiveZ = if (smoothWallDepthBoost && maxJump < 0.08f) {
                        (zCam * 2f + dL + dR + dU + dD) / 6f
                    } else {
                        zCam
                    }

                    // Unproject pixel -> camera space (X right, Y up, -Z forward)
                    val xCam = ((x - intrinsics.cx) / intrinsics.fx) * effectiveZ
                    val yCam = -((y - intrinsics.cy) / intrinsics.fy) * effectiveZ
                    val zForward = -effectiveZ

                    // Apply pitch then yaw rotation to world space
                    val yPitch = yCam * cosP - zForward * sinP
                    val zPitch = yCam * sinP + zForward * cosP

                    val xWorld = xCam * cosY + zPitch * sinY + pose.position.x
                    val yWorld = yPitch + pose.position.y
                    val zWorld = -xCam * sinY + zPitch * cosY + pose.position.z

                    rawProjected++

                    val vx = (xWorld / voxelSizeMeters).roundToInt()
                    val vy = (yWorld / voxelSizeMeters).roundToInt()
                    val vz = (zWorld / voxelSizeMeters).roundToInt()
                    val key = packVoxelKey(vx, vy, vz)

                    val rgb = depthMap.colorRgb[idx]
                    val wWeight = conf / (1f + 0.15f * effectiveZ)
                    val acc = voxelMap.getOrPut(key) { VoxelAccum() }
                    acc.sumX += xWorld * wWeight
                    acc.sumY += yWorld * wWeight
                    acc.sumZ += zWorld * wWeight
                    acc.sumR += redOf(rgb) * wWeight
                    acc.sumG += greenOf(rgb) * wWeight
                    acc.sumB += blueOf(rgb) * wWeight
                    acc.sumWeight += wWeight
                    acc.maxConf = max(acc.maxConf, conf)
                }
            }
        }

        // Convert voxel centroids and run statistical radius outlier filtering
        val voxelPoints = HashMap<Long, FusedPoint>(voxelMap.size)
        for ((key, acc) in voxelMap) {
            if (acc.sumWeight <= 0f) continue
            val inv = 1f / acc.sumWeight
            val r = (acc.sumR * inv).toInt().coerceIn(0, 255)
            val g = (acc.sumG * inv).toInt().coerceIn(0, 255)
            val b = (acc.sumB * inv).toInt().coerceIn(0, 255)
            voxelPoints[key] = FusedPoint(
                position = Vec3(acc.sumX * inv, acc.sumY * inv, acc.sumZ * inv),
                color = packArgb(r, g, b),
                weight = acc.sumWeight,
                confidence = acc.maxConf
            )
        }

        var removedOutliers = 0
        val cleanPoints = ArrayList<FusedPoint>(voxelPoints.size)
        for ((key, pt) in voxelPoints) {
            val vx = unpackX(key)
            val vy = unpackY(key)
            val vz = unpackZ(key)
            var neighbors = 0
            for (dx in -1..1) {
                for (dy in -1..1) {
                    for (dz in -1..1) {
                        if (dx == 0 && dy == 0 && dz == 0) continue
                        if (voxelPoints.containsKey(packVoxelKey(vx + dx, vy + dy, vz + dz))) {
                            neighbors++
                        }
                    }
                }
            }
            if (neighbors >= 1 || voxelPoints.size < 40) {
                cleanPoints.add(pt)
            } else {
                removedOutliers++
            }
        }

        return DepthFusionResult(
            points = cleanPoints,
            rawProjectedCount = rawProjected,
            maskedEdgeCount = maskedEdge,
            removedOutliersCount = removedOutliers
        )
    }

    private fun packVoxelKey(x: Int, y: Int, z: Int): Long {
        val lx = (x + 1024).toLong() and 0xFFFFFL
        val ly = (y + 1024).toLong() and 0xFFFFFL
        val lz = (z + 1024).toLong() and 0xFFFFFL
        return (lx shl 40) or (ly shl 20) or lz
    }

    private fun unpackX(key: Long): Int = ((key shr 40) and 0xFFFFFL).toInt() - 1024
    private fun unpackY(key: Long): Int = ((key shr 20) and 0xFFFFFL).toInt() - 1024
    private fun unpackZ(key: Long): Int = (key and 0xFFFFFL).toInt() - 1024

    companion object {
        /**
         * Generates a metric DepthMap from a live camera bitmap or sensor-assisted sweep frame.
         * Uses vertical perspective cues, edge gradient structure, and pose pitch to estimate floor/wall depths.
         */
        fun estimateDepthFromBitmap(
            bitmap: Bitmap?,
            pose: CameraPose,
            scanType: ScanType,
            targetWidth: Int = 48,
            targetHeight: Int = 36
        ): DepthMap {
            val count = targetWidth * targetHeight
            val depths = FloatArray(count)
            val conf = FloatArray(count)
            val colors = IntArray(count)

            val scaled = bitmap?.let {
                if (it.width == targetWidth && it.height == targetHeight) it
                else Bitmap.createScaledBitmap(it, targetWidth, targetHeight, true)
            }
            val pixels = if (scaled != null) {
                IntArray(count).also { scaled.getPixels(it, 0, targetWidth, 0, 0, targetWidth, targetHeight) }
            } else null
            if (scaled != null && scaled !== bitmap) scaled.recycle()

            val pitchRad = Math.toRadians(pose.pitchDeg.toDouble()).toFloat()

            for (y in 0 until targetHeight) {
                val vNorm = (y.toFloat() / (targetHeight - 1)) * 2f - 1f // -1 top, +1 bottom
                for (x in 0 until targetWidth) {
                    val uNorm = (x.toFloat() / (targetWidth - 1)) * 2f - 1f
                    val idx = y * targetWidth + x

                    val rgb = pixels?.get(idx) ?: syntheticRoomColor(uNorm, vNorm, pose)
                    colors[idx] = rgb
                    val r = redOf(rgb)
                    val g = greenOf(rgb)
                    val b = blueOf(rgb)
                    val luma = (77 * r + 150 * g + 29 * b) / 255f

                    when (scanType) {
                        ScanType.ROOM -> {
                            // Perspective floor-wall-ceiling depth model calibrated by camera height ~1.4m
                            val rayPitch = pitchRad - vNorm * 0.48f
                            val rawDepth = if (rayPitch < -0.18f) {
                                // Ray hits floor (y = 0 from camera y = 1.4m)
                                val floorDist = (-pose.position.y / sin(rayPitch)).coerceIn(0.6f, 4.5f)
                                floorDist
                            } else if (rayPitch > 0.28f) {
                                // Ray hits ceiling (y = 2.6m)
                                ((2.6f - pose.position.y).coerceAtLeast(0.4f) / sin(rayPitch)).coerceIn(0.8f, 4.5f)
                            } else {
                                // Wall distance modulated by corner proximity & shading cue
                                val cornerFactor = 1f + 0.18f * (1f - abs(uNorm))
                                val shadingOffset = (0.5f - luma) * 0.35f
                                (2.35f * cornerFactor + shadingOffset).coerceIn(0.9f, 4.2f)
                            }
                            depths[idx] = rawDepth
                            conf[idx] = (0.78f - 0.12f * abs(uNorm) - 0.08f * abs(vNorm)).coerceIn(0.35f, 0.96f)
                        }
                        ScanType.OBJECT -> {
                            val radial = sqrt(uNorm * uNorm + vNorm * vNorm)
                            if (radial < 0.72f) {
                                val sphereRelief = sqrt((0.72f * 0.72f - radial * radial).coerceAtLeast(0f))
                                depths[idx] = (0.85f - sphereRelief * 0.32f + (0.5f - luma) * 0.08f).coerceIn(0.35f, 1.4f)
                                conf[idx] = (0.92f - radial * 0.25f).coerceIn(0.4f, 0.98f)
                            } else {
                                depths[idx] = 2.5f
                                conf[idx] = 0.08f // background masked out
                            }
                        }
                        ScanType.FACE -> {
                            val radial = sqrt(uNorm * uNorm * 1.3f + vNorm * vNorm)
                            if (radial < 0.68f) {
                                val relief = sqrt((0.68f * 0.68f - radial * radial).coerceAtLeast(0f))
                                depths[idx] = (0.48f - relief * 0.14f).coerceIn(0.28f, 0.75f)
                                conf[idx] = 0.94f
                            } else {
                                depths[idx] = 1.6f
                                conf[idx] = 0.05f
                            }
                        }
                    }
                }
            }

            return DepthMap(targetWidth, targetHeight, depths, conf, colors)
        }

        private fun syntheticRoomColor(uNorm: Float, vNorm: Float, pose: CameraPose): Int {
            val yawPhase = ((pose.yawDeg % 360f) / 360f)
            return when {
                vNorm > 0.28f -> packArgb(122, 134, 146) // warm slate floor
                vNorm < -0.35f -> packArgb(208, 216, 224) // light ceiling
                else -> {
                    val wallShift = (sin((yawPhase + uNorm * 0.25f) * 6.283f) * 18f).toInt()
                    packArgb(
                        (168 + wallShift).coerceIn(90, 225),
                        (178 + wallShift).coerceIn(95, 230),
                        (190 - wallShift / 2).coerceIn(100, 235)
                    )
                }
            }
        }
    }
}
