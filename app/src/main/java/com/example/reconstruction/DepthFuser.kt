package com.example.reconstruction

import com.example.model.ArCorePointSample
import com.example.model.CameraIntrinsics
import com.example.model.CameraPose
import com.example.model.DepthMap
import com.example.model.Vec3
import com.example.model.blueOf
import com.example.model.greenOf
import com.example.model.packArgb
import com.example.model.redOf
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class FusedPoint(
    val position: Vec3,
    val color: Int,
    val weight: Float,
    val confidence: Float
)

data class TsdfVolume(
    val originX: Float,
    val originY: Float,
    val originZ: Float,
    val voxelSize: Float,
    val nx: Int,
    val ny: Int,
    val nz: Int,
    val truncDist: Float,
    val tsdf: FloatArray,
    val weights: FloatArray,
    val colors: IntArray
) {
    fun index(ix: Int, iy: Int, iz: Int): Int = (iz * ny + iy) * nx + ix
}

data class DepthFusionResult(
    val points: List<FusedPoint>,
    val tsdfVolume: TsdfVolume?,
    val rawProjectedCount: Int,
    val maskedEdgeCount: Int,
    val removedOutliersCount: Int
)

/**
 * Stage 2:
 * - Calibrates relative inverse depth from MiDaS small into metric depth using synchronized ARCore
 *   PointCloud & tracked Plane correspondences (skipping frames with insufficient ARCore points).
 * - Masks low-confidence and steep depth-discontinuity edge pixels.
 * - Integrates depth maps into a memory-bounded 3D TSDF voxel grid for Marching Cubes extraction.
 */
class DepthFuser(
    private val minConfidence: Float = 0.22f,
    private val edgeJumpThresholdMeters: Float = 0.45f,
    private val minDepthMeters: Float = 0.20f,
    private val maxDepthMeters: Float = 6.5f
) {

    fun fuseFrames(
        frames: List<Pair<CameraPose, DepthMap>>,
        voxelSizeMeters: Float = 0.06f,
        metricScale: Float = 1.0f,
        smoothWallDepthBoost: Boolean = false
    ): DepthFusionResult {
        if (frames.isEmpty()) {
            return DepthFusionResult(emptyList(), null, 0, 0, 0)
        }

        // First pass: back-project valid depth pixels to determine tight world bounding box
        val projectedPoints = ArrayList<FusedPoint>(4096)
        var rawProjected = 0
        var maskedEdge = 0
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        for ((pose, depthMap) in frames) {
            val w = depthMap.width
            val h = depthMap.height
            if (w < 3 || h < 3) continue
            val intrinsics = depthMap.intrinsics

            for (y in 1 until h - 1) {
                for (x in 1 until w - 1) {
                    val idx = y * w + x
                    val conf = depthMap.confidence[idx]
                    val zCam = depthMap.depthsMeters[idx] * metricScale
                    if (conf < minConfidence || !zCam.isFinite() || zCam < minDepthMeters || zCam > maxDepthMeters) {
                        continue
                    }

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

                    val effectiveZ = if (smoothWallDepthBoost && maxJump < 0.08f) {
                        (zCam * 2f + dL + dR + dU + dD) / 6f
                    } else {
                        zCam
                    }

                    // Camera space (+X right, +Y up, -Z forward)
                    val xCam = ((x - intrinsics.cx) / intrinsics.fx) * effectiveZ
                    val yCam = -((y - intrinsics.cy) / intrinsics.fy) * effectiveZ
                    val pWorld = cameraToWorld(Vec3(xCam, yCam, -effectiveZ), pose)

                    rawProjected++
                    if (pWorld.x < minX) minX = pWorld.x
                    if (pWorld.y < minY) minY = pWorld.y
                    if (pWorld.z < minZ) minZ = pWorld.z
                    if (pWorld.x > maxX) maxX = pWorld.x
                    if (pWorld.y > maxY) maxY = pWorld.y
                    if (pWorld.z > maxZ) maxZ = pWorld.z

                    projectedPoints.add(
                        FusedPoint(
                            position = pWorld,
                            color = depthMap.colorRgb[idx],
                            weight = conf,
                            confidence = conf
                        )
                    )
                }
            }
        }

        if (projectedPoints.isEmpty() || !minX.isFinite()) {
            return DepthFusionResult(emptyList(), null, rawProjected, maskedEdge, 0)
        }

        // Pad bounds slightly for TSDF truncation margin and adapt voxel size to stay within mobile RAM cap
        val pad = max(0.18f, voxelSizeMeters * 3f)
        minX -= pad; minY -= pad; minZ -= pad
        maxX += pad; maxY += pad; maxZ += pad

        val spanX = (maxX - minX).coerceAtLeast(voxelSizeMeters * 4f)
        val spanY = (maxY - minY).coerceAtLeast(voxelSizeMeters * 4f)
        val spanZ = (maxZ - minZ).coerceAtLeast(voxelSizeMeters * 4f)

        // Cap total voxels at ~190k so TSDF arrays stay well under ~3 MB on mobile RAM
        val maxVoxels = 190_000.0
        val estimatedCount = (spanX / voxelSizeMeters) * (spanY / voxelSizeMeters) * (spanZ / voxelSizeMeters)
        val effVoxel = if (estimatedCount > maxVoxels) {
            val scaleUp = Math.cbrt(estimatedCount / maxVoxels).toFloat()
            voxelSizeMeters * scaleUp
        } else {
            voxelSizeMeters
        }

        val nx = (ceil(spanX / effVoxel).toInt() + 1).coerceIn(8, 128)
        val ny = (ceil(spanY / effVoxel).toInt() + 1).coerceIn(8, 128)
        val nz = (ceil(spanZ / effVoxel).toInt() + 1).coerceIn(8, 128)
        val totalVoxels = nx * ny * nz
        val truncDist = effVoxel * 1.6f

        val tsdf = FloatArray(totalVoxels) { 1f }
        val weights = FloatArray(totalVoxels) { 0f }
        val colors = IntArray(totalVoxels) { packArgb(160, 170, 182) }

        // Second pass: integrate each depth map into 3D TSDF grid
        for ((pose, depthMap) in frames) {
            val w = depthMap.width
            val h = depthMap.height
            if (w < 3 || h < 3) continue
            val intr = depthMap.intrinsics

            for (iz in 0 until nz) {
                val wz = minZ + iz * effVoxel
                for (iy in 0 until ny) {
                    val wy = minY + iy * effVoxel
                    for (ix in 0 until nx) {
                        val wx = minX + ix * effVoxel
                        val pCam = worldToCamera(Vec3(wx, wy, wz), pose)
                        val zVoxel = -pCam.z
                        if (zVoxel < minDepthMeters || zVoxel > maxDepthMeters + truncDist) continue

                        val uF = intr.fx * (pCam.x / zVoxel) + intr.cx
                        val vF = intr.fy * (-pCam.y / zVoxel) + intr.cy
                        val u0 = floor(uF).toInt()
                        val v0 = floor(vF).toInt()
                        if (u0 !in 1 until w - 2 || v0 !in 1 until h - 2) continue

                        val i00 = v0 * w + u0
                        val i10 = i00 + 1
                        val i01 = i00 + w
                        val i11 = i01 + 1

                        val c00 = depthMap.confidence[i00]
                        val c10 = depthMap.confidence[i10]
                        val c01 = depthMap.confidence[i01]
                        val c11 = depthMap.confidence[i11]
                        if (c00 < minConfidence || c10 < minConfidence || c01 < minConfidence || c11 < minConfidence) continue

                        val d00 = depthMap.depthsMeters[i00] * metricScale
                        val d10 = depthMap.depthsMeters[i10] * metricScale
                        val d01 = depthMap.depthsMeters[i01] * metricScale
                        val d11 = depthMap.depthsMeters[i11] * metricScale
                        if (!d00.isFinite() || !d10.isFinite() || !d01.isFinite() || !d11.isFinite()) continue

                        val dMin = min(min(d00, d10), min(d01, d11))
                        val dMax = max(max(d00, d10), max(d01, d11))
                        val jump = dMax - dMin

                        // If all 4 depth samples are strictly behind voxel + truncDist, safely carve empty space (+1f)
                        if (dMin > zVoxel + truncDist && dMax <= 12.0f) {
                            val vIdx = (iz * ny + iy) * nx + ix
                            val oldW = weights[vIdx]
                            val addW = min(c00, min(c10, min(c01, c11))).coerceIn(0.1f, 1f)
                            val newW = min(64f, oldW + addW)
                            tsdf[vIdx] = (tsdf[vIdx] * oldW + 1f * addW) / newW
                            weights[vIdx] = newW
                            continue
                        }

                        // Mask sharp depth discontinuities before interpolation
                        if (jump > edgeJumpThresholdMeters) continue

                        val tx = uF - u0
                        val ty = vF - v0
                        val surfDepth = (d00 * (1f - tx) + d10 * tx) * (1f - ty) +
                            (d01 * (1f - tx) + d11 * tx) * ty
                        val conf = (c00 + c10 + c01 + c11) * 0.25f
                        val pIdx = vF.roundToInt().coerceIn(0, h - 1) * w + uF.roundToInt().coerceIn(0, w - 1)
                        if (conf < minConfidence || !surfDepth.isFinite() || surfDepth < minDepthMeters) continue

                        // Estimate local surface tilt relative to camera ray using finite depth differences
                        val gradU = max(abs(d10 - d00), abs(d11 - d01))
                        val gradV = max(abs(d01 - d00), abs(d11 - d10))
                        val pixelWorldStepX = surfDepth / intr.fx.coerceAtLeast(1f)
                        val pixelWorldStepY = surfDepth / intr.fy.coerceAtLeast(1f)
                        val slopeX = gradU / pixelWorldStepX.coerceAtLeast(1e-4f)
                        val slopeY = gradV / pixelWorldStepY.coerceAtLeast(1e-4f)
                        val tanThetaSq = slopeX * slopeX + slopeY * slopeY
                        val cosTheta = 1f / sqrt(1f + tanThetaSq)

                        // Signed distance projected along estimated surface normal direction
                        val rawSdf = surfDepth - zVoxel
                        val perpSdf = rawSdf * cosTheta
                        if (perpSdf < -truncDist) continue
                        // Avoid carving behind steep grazing surfaces where projective depth is unreliable
                        if (perpSdf < 0f && cosTheta < 0.50f) continue

                        val normSdf = (perpSdf / truncDist).coerceIn(-1f, 1f)
                        val vIdx = (iz * ny + iy) * nx + ix
                        val oldW = weights[vIdx]
                        val incidenceWeight = cosTheta * cosTheta * cosTheta
                        val addW = (conf * incidenceWeight).coerceIn(0.02f, 1f)
                        val newW = min(64f, oldW + addW)

                        tsdf[vIdx] = (tsdf[vIdx] * oldW + normSdf * addW) / newW
                        weights[vIdx] = newW

                        // Update voxel color near the surface band
                        if (abs(perpSdf) <= truncDist && surfDepth <= maxDepthMeters) {
                            val rgb = depthMap.colorRgb[pIdx]
                            if (oldW <= 0f) {
                                colors[vIdx] = rgb
                            } else {
                                val cOld = colors[vIdx]
                                val alpha = addW / newW
                                val nr = (redOf(cOld) * (1f - alpha) + redOf(rgb) * alpha).roundToInt().coerceIn(0, 255)
                                val ng = (greenOf(cOld) * (1f - alpha) + greenOf(rgb) * alpha).roundToInt().coerceIn(0, 255)
                                val nb = (blueOf(cOld) * (1f - alpha) + blueOf(rgb) * alpha).roundToInt().coerceIn(0, 255)
                                colors[vIdx] = packArgb(nr, ng, nb)
                            }
                        }
                    }
                }
            }
        }

        val volume = TsdfVolume(
            originX = minX,
            originY = minY,
            originZ = minZ,
            voxelSize = effVoxel,
            nx = nx,
            ny = ny,
            nz = nz,
            truncDist = truncDist,
            tsdf = tsdf,
            weights = weights,
            colors = colors
        )

        // Extract fused zero-crossing surface points for RANSAC floor/wall/ceiling detection
        val surfacePoints = ArrayList<FusedPoint>(4096)
        for (iz in 0 until nz - 1) {
            for (iy in 0 until ny - 1) {
                for (ix in 0 until nx - 1) {
                    val idx = volume.index(ix, iy, iz)
                    val w0 = weights[idx]
                    if (w0 <= 0f) continue
                    val val0 = tsdf[idx]
                    if (abs(val0) <= 0.55f) {
                        surfacePoints.add(
                            FusedPoint(
                                position = Vec3(
                                    minX + ix * effVoxel,
                                    minY + iy * effVoxel,
                                    minZ + iz * effVoxel
                                ),
                                color = colors[idx],
                                weight = w0,
                                confidence = min(1f, w0 / 2f)
                            )
                        )
                    }
                }
            }
        }

        // Remove isolated sparse voxels (statistical outlier removal)
        val cleanPoints = ArrayList<FusedPoint>(surfacePoints.size)
        var removedOutliers = 0
        if (surfacePoints.size < 40) {
            cleanPoints.addAll(projectedPoints)
        } else {
            for (iz in 1 until nz - 1) {
                for (iy in 1 until ny - 1) {
                    for (ix in 1 until nx - 1) {
                        val idx = volume.index(ix, iy, iz)
                        val w0 = weights[idx]
                        if (w0 <= 0f || abs(tsdf[idx]) > 0.55f) continue
                        var neigh = 0
                        for (dz in -1..1) {
                            for (dy in -1..1) {
                                for (dx in -1..1) {
                                    if (dx == 0 && dy == 0 && dz == 0) continue
                                    val nIdx = volume.index(ix + dx, iy + dy, iz + dz)
                                    if (weights[nIdx] > 0f && abs(tsdf[nIdx]) <= 0.65f) neigh++
                                }
                            }
                        }
                        if (neigh >= 1) {
                            cleanPoints.add(
                                FusedPoint(
                                    position = Vec3(minX + ix * effVoxel, minY + iy * effVoxel, minZ + iz * effVoxel),
                                    color = colors[idx],
                                    weight = w0,
                                    confidence = min(1f, w0 / 2f)
                                )
                            )
                        } else {
                            // Clear isolated outlier voxel so Marching Cubes doesn't emit floating flecks
                            tsdf[idx] = 1f
                            weights[idx] = 0f
                            removedOutliers++
                        }
                    }
                }
            }
        }

        return DepthFusionResult(
            points = cleanPoints,
            tsdfVolume = volume,
            rawProjectedCount = rawProjected,
            maskedEdgeCount = maskedEdge,
            removedOutliersCount = removedOutliers
        )
    }

    companion object {
        private const val MIN_AR_CORRESPONDENCES = 6

        /**
         * Calibrates MiDaS relative inverse depth (`d_rel`) to metric depth (`depthMeters`) using
         * ARCore's tracked 3D feature points and planes for the current frame.
         * Returns null if fewer than [MIN_AR_CORRESPONDENCES] valid ARCore feature points project
         * into the frame — skipping the frame instead of guessing scale.
         */
        fun calibrateRelativeDepthWithArCore(
            relativeInverseDepth: FloatArray,
            colorRgb: IntArray,
            width: Int,
            height: Int,
            pose: CameraPose,
            intrinsics: CameraIntrinsics,
            arPoints: List<ArCorePointSample>
        ): DepthMap? {
            if (!pose.isArCoreTracked || arPoints.isEmpty() || relativeInverseDepth.size != width * height) {
                return null
            }

            data class Corr(val rel: Float, val invZ: Float, val u: Int, val v: Int)
            val corrs = ArrayList<Corr>(arPoints.size)

            for (pt in arPoints) {
                val pCam = worldToCamera(Vec3(pt.x, pt.y, pt.z), pose)
                val z = -pCam.z
                if (z < 0.22f || z > 8.0f) continue
                val u = (intrinsics.fx * (pCam.x / z) + intrinsics.cx).roundToInt()
                val v = (intrinsics.fy * (-pCam.y / z) + intrinsics.cy).roundToInt()
                if (u !in 0 until width || v !in 0 until height) continue
                val rel = relativeInverseDepth[v * width + u]
                if (!rel.isFinite()) continue
                corrs.add(Corr(rel, 1f / z, u, v))
            }

            if (corrs.size < MIN_AR_CORRESPONDENCES) {
                return null
            }

            // Pass 1: Linear regression invZ = scale * rel + shift
            val fit1 = fitLinearScaleShift(corrs.map { it.rel to it.invZ }) ?: return null
            // Pass 2: Robust outlier rejection using median absolute residual
            val residuals = corrs.map { abs((fit1.first * it.rel + fit1.second) - it.invZ) }.sorted()
            val mad = residuals[residuals.size / 2].coerceAtLeast(0.03f)
            val inliers = corrs.filter { abs((fit1.first * it.rel + fit1.second) - it.invZ) <= mad * 2.2f }
            val fit = if (inliers.size >= MIN_AR_CORRESPONDENCES) {
                fitLinearScaleShift(inliers.map { it.rel to it.invZ }) ?: fit1
            } else {
                fit1
            }

            val scale = fit.first
            val shift = fit.second
            if (!scale.isFinite() || !shift.isFinite() || scale <= 1e-6f) {
                return null
            }

            val metricDepths = FloatArray(width * height)
            val confidence = FloatArray(width * height)
            for (i in relativeInverseDepth.indices) {
                val invZ = (scale * relativeInverseDepth[i] + shift).coerceIn(1f / 12.0f, 1f / 0.20f)
                metricDepths[i] = (1f / invZ).coerceIn(0.20f, 12.0f)
                confidence[i] = 0.78f
            }
            // Boost confidence around verified ARCore anchor pixels
            for (c in inliers) {
                val idx = c.v * width + c.u
                confidence[idx] = 0.96f
            }

            return DepthMap(
                width = width,
                height = height,
                depthsMeters = metricDepths,
                confidence = confidence,
                colorRgb = colorRgb,
                intrinsics = intrinsics,
                scaleFactor = scale,
                shiftFactor = shift,
                arPointCorrespondences = inliers.size
            )
        }

        private fun fitLinearScaleShift(pairs: List<Pair<Float, Float>>): Pair<Float, Float>? {
            if (pairs.size < 2) return null
            var sumX = 0.0
            var sumY = 0.0
            for ((x, y) in pairs) {
                sumX += x
                sumY += y
            }
            val meanX = sumX / pairs.size
            val meanY = sumY / pairs.size
            var cov = 0.0
            var varX = 0.0
            for ((x, y) in pairs) {
                val dx = x - meanX
                cov += dx * (y - meanY)
                varX += dx * dx
            }
            if (varX < 1e-9 || cov <= 0.0) return null
            val scale = (cov / varX).toFloat()
            val shift = (meanY - scale * meanX).toFloat()
            return scale to shift
        }

        fun cameraToWorld(pCam: Vec3, pose: CameraPose): Vec3 {
            val rotated = rotateByQuaternion(pCam, pose.qx, pose.qy, pose.qz, pose.qw)
            return rotated + pose.position
        }

        fun worldToCamera(pWorld: Vec3, pose: CameraPose): Vec3 {
            val translated = pWorld - pose.position
            // Inverse of unit quaternion is conjugate (-qx, -qy, -qz, qw)
            return rotateByQuaternion(translated, -pose.qx, -pose.qy, -pose.qz, pose.qw)
        }

        private fun rotateByQuaternion(v: Vec3, qx: Float, qy: Float, qz: Float, qw: Float): Vec3 {
            val uvx = qy * v.z - qz * v.y
            val uvy = qz * v.x - qx * v.z
            val uvz = qx * v.y - qy * v.x

            val uuvx = qy * uvz - qz * uvy
            val uuvy = qz * uvx - qx * uvz
            val uuvz = qx * uvy - qy * uvx

            val w2 = qw * 2f
            return Vec3(
                v.x + uvx * w2 + uuvx * 2f,
                v.y + uvy * w2 + uuvy * 2f,
                v.z + uvz * w2 + uuvz * 2f
            )
        }
    }
}
