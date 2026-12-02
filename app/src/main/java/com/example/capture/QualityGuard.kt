package com.example.capture

import android.graphics.Bitmap
import android.graphics.Color
import com.example.model.CameraPose
import com.example.model.CapturedFrame
import com.example.model.FrameQualityReport
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

data class MultiViewCoverageReport(
    val totalCells: Int,
    val singleViewCells: Int,
    val verifiedTwoViewCells: Int,
    val coverageFraction: Float,
    val hasSufficientOverlap: Boolean,
    val distinctViewpoints: Int,
    val guidanceMessage: String
)

/**
 * Evaluates frame sharpness (Laplacian variance), lighting adequacy, specular highlight saturation,
 * and multi-viewpoint spatial overlap before reconstruction.
 */
class QualityGuard(
    private val minSharpnessScore: Float = 28f,
    private val minMeanLuminance: Float = 38f,
    private val maxMeanLuminance: Float = 235f,
    private val minDistinctAngleDeg: Float = 14f
) {

    fun evaluateLumaPlane(
        luma: ByteArray,
        width: Int,
        height: Int,
        stride: Int = width
    ): FrameQualityReport {
        if (width < 4 || height < 4 || luma.isEmpty()) {
            return FrameQualityReport(0f, true, 0f, true, 0f, "Empty frame buffer")
        }

        val step = max(1, minOf(width, height) / 48)
        var lapSum = 0.0
        var lapSqSum = 0.0
        var lumSum = 0.0
        var specularCount = 0
        var sampleCount = 0

        for (y in step until (height - step) step step) {
            val row = y * stride
            val rowUp = (y - step) * stride
            val rowDown = (y + step) * stride
            for (x in step until (width - step) step step) {
                val idx = row + x
                if (idx >= luma.size) continue
                val c = luma[idx].toInt() and 0xFF
                val l = luma[row + x - step].toInt() and 0xFF
                val r = luma[row + x + step].toInt() and 0xFF
                val u = luma[rowUp + x].toInt() and 0xFF
                val d = luma[rowDown + x].toInt() and 0xFF

                val lap = (l + r + u + d - 4 * c).toDouble()
                lapSum += lap
                lapSqSum += lap * lap
                lumSum += c
                if (c >= 244) specularCount++
                sampleCount++
            }
        }

        if (sampleCount == 0) {
            return FrameQualityReport(0f, true, 0f, true, 0f, "No valid samples")
        }

        val meanLum = (lumSum / sampleCount).toFloat()
        val meanLap = lapSum / sampleCount
        val variance = ((lapSqSum / sampleCount) - (meanLap * meanLap)).coerceAtLeast(0.0)
        val sharpness = sqrt(variance).toFloat()
        val specularRatio = specularCount.toFloat() / sampleCount.toFloat()

        val isBlurry = sharpness < minSharpnessScore
        val isPoorLighting = meanLum < minMeanLuminance || meanLum > maxMeanLuminance

        val warning = when {
            isBlurry && isPoorLighting -> "Blurry & poor lighting — hold steady in brighter light"
            isBlurry -> "Motion blur detected (score ${sharpness.toInt()}) — hold steady"
            meanLum < minMeanLuminance -> "Low light (${meanLum.toInt()}/255) — increase illumination"
            meanLum > maxMeanLuminance -> "Overexposed frame — avoid direct glare"
            specularRatio > 0.14f -> "Strong glossy glare detected — Specular Cleanup active"
            else -> null
        }

        return FrameQualityReport(
            sharpnessScore = sharpness,
            isBlurry = isBlurry,
            meanLuminance = meanLum,
            isPoorLighting = isPoorLighting,
            specularRatio = specularRatio,
            warningMessage = warning
        )
    }

    fun evaluateBitmap(bitmap: Bitmap): FrameQualityReport {
        val w = minOf(96, bitmap.width)
        val h = minOf(96, bitmap.height)
        val scaled = if (bitmap.width == w && bitmap.height == h) bitmap
        else Bitmap.createScaledBitmap(bitmap, w, h, true)

        val luma = ByteArray(w * h)
        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            luma[i] = ((77 * r + 150 * g + 29 * b) shr 8).coerceIn(0, 255).toByte()
        }
        if (scaled !== bitmap) scaled.recycle()
        return evaluateLumaPlane(luma, w, h, w)
    }

    /**
     * Checks angular & spatial viewpoint diversity across captured frames.
     * Grid cells in the AR passthrough view turn green only when observed from >=2 distinct viewpoints.
     */
    fun checkMultiViewCoverage(
        frames: List<CapturedFrame>,
        gridCounts: Map<Int, Int>,
        totalGridCells: Int = 24
    ): MultiViewCoverageReport {
        val distinctPoses = mutableListOf<CameraPose>()
        for (frame in frames) {
            if (frame.quality.isBlurry) continue
            val isDistinct = distinctPoses.none { existing ->
                angularDeltaDeg(existing, frame.pose) < minDistinctAngleDeg &&
                    (existing.position - frame.pose.position).length() < 0.20f
            }
            if (isDistinct) distinctPoses.add(frame.pose)
        }

        val verifiedGreen = gridCounts.count { it.value >= 2 }
        val singleAmber = gridCounts.count { it.value == 1 }
        val coverageFraction = (verifiedGreen.toFloat() / totalGridCells.toFloat()).coerceIn(0f, 1f)
        val hasOverlap = frames.count { !it.quality.isBlurry } >= 3 &&
            distinctPoses.size >= 2 &&
            verifiedGreen >= 4

        val guidance = when {
            frames.isEmpty() -> "Sweep slowly across floor and walls to capture 2+ angles per zone"
            distinctPoses.size < 2 -> "Move to a second viewpoint (>15° offset) to turn amber cells green"
            verifiedGreen < 4 -> "Keep sweeping: $verifiedGreen/$totalGridCells zones verified from 2 viewpoints"
            else -> "Good multi-view overlap ($verifiedGreen green zones, ${distinctPoses.size} viewpoints)"
        }

        return MultiViewCoverageReport(
            totalCells = totalGridCells,
            singleViewCells = singleAmber,
            verifiedTwoViewCells = verifiedGreen,
            coverageFraction = coverageFraction,
            hasSufficientOverlap = hasOverlap,
            distinctViewpoints = distinctPoses.size,
            guidanceMessage = guidance
        )
    }

    fun angularDeltaDeg(a: CameraPose, b: CameraPose): Float {
        var dyaw = abs(a.yawDeg - b.yawDeg) % 360f
        if (dyaw > 180f) dyaw = 360f - dyaw
        val dpitch = abs(a.pitchDeg - b.pitchDeg)
        val droll = abs(a.rollDeg - b.rollDeg)
        return sqrt(dyaw * dyaw + dpitch * dpitch + 0.5f * droll * droll)
    }
}
