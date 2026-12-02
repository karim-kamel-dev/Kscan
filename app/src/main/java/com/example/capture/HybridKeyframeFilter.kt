package com.example.capture

import com.example.model.CameraPose
import com.example.model.CaptureMode
import com.example.model.CapturedFrame
import com.example.model.FrameQualityReport
import kotlin.math.abs
import kotlin.math.sqrt

data class KeyframeFilterResult(
    val selectedFrames: List<CapturedFrame>,
    val droppedBlurryCount: Int,
    val droppedRedundantCount: Int,
    val droppedPoorLightCount: Int
)

/**
 * Filters raw frames from Hybrid (video + photo) and still capture modes.
 * Selects sharp, well-exposed, non-redundant keyframes based on sharpness score and pose delta.
 */
class HybridKeyframeFilter(
    private val minSharpness: Float = 26f,
    private val minAngleDeltaDeg: Float = 7.5f,
    private val minTranslationMeters: Float = 0.10f
) {

    fun shouldAcceptLiveSample(
        candidatePose: CameraPose,
        quality: FrameQualityReport,
        existingFrames: List<CapturedFrame>,
        mode: CaptureMode
    ): Pair<Boolean, String?> {
        if (quality.isBlurry || quality.sharpnessScore < minSharpness) {
            return false to "Skipped blurry frame (${quality.sharpnessScore.toInt()})"
        }
        if (quality.isPoorLighting) {
            return false to (quality.warningMessage ?: "Poor lighting")
        }
        if (mode == CaptureMode.PHOTO) {
            return true to null
        }

        // Hybrid video+photo stream: enforce minimum pose baseline so we don't store duplicate frames
        val recent = existingFrames.lastOrNull() ?: return true to null
        val angleDelta = poseAngleDelta(recent.pose, candidatePose)
        val posDelta = (recent.pose.position - candidatePose.position).length()

        return if (angleDelta >= minAngleDeltaDeg || posDelta >= minTranslationMeters) {
            true to null
        } else {
            false to "Redundant pose (Δ${angleDelta.toInt()}°) — move camera slightly"
        }
    }

    fun filterSessionKeyframes(
        frames: List<CapturedFrame>,
        maxKeyframes: Int = 24
    ): KeyframeFilterResult {
        if (frames.isEmpty()) {
            return KeyframeFilterResult(emptyList(), 0, 0, 0)
        }

        var blurry = 0
        var poorLight = 0
        var redundant = 0
        val accepted = mutableListOf<CapturedFrame>()

        // Always prioritize PHOTO mode frames first if scores are valid, then sharp HYBRID frames
        val ordered = frames.sortedWith(
            compareByDescending<CapturedFrame> { it.captureMode == CaptureMode.PHOTO }
                .thenBy { it.timestampMs }
        )

        for (frame in ordered) {
            if (frame.quality.isBlurry || frame.quality.sharpnessScore < minSharpness) {
                blurry++
                continue
            }
            if (frame.quality.isPoorLighting && frames.size > 3) {
                poorLight++
                continue
            }

            val isRedundant = accepted.any { kept ->
                poseAngleDelta(kept.pose, frame.pose) < minAngleDeltaDeg * 0.8f &&
                    (kept.pose.position - frame.pose.position).length() < minTranslationMeters * 0.8f
            }

            if (isRedundant) {
                redundant++
                continue
            }

            accepted.add(frame)
        }

        // Fallback: if strict filtering rejected everything, rescue the sharpest frames to prevent empty build
        val finalFrames = if (accepted.isEmpty()) {
            frames.sortedByDescending { it.quality.sharpnessScore }.take(minOf(maxKeyframes, frames.size))
        } else if (accepted.size > maxKeyframes) {
            // Evenly subsample across sorted timestamps while keeping highest sharpness in each bucket
            val bucketSize = (accepted.size.toFloat() / maxKeyframes).coerceAtLeast(1f)
            (0 until maxKeyframes).mapNotNull { i ->
                val start = (i * bucketSize).toInt().coerceIn(0, accepted.lastIndex)
                val end = (((i + 1) * bucketSize).toInt()).coerceIn(start + 1, accepted.size)
                accepted.subList(start, end).maxByOrNull { it.quality.sharpnessScore }
            }
        } else {
            accepted.sortedBy { it.timestampMs }
        }

        return KeyframeFilterResult(
            selectedFrames = finalFrames,
            droppedBlurryCount = blurry,
            droppedRedundantCount = redundant,
            droppedPoorLightCount = poorLight
        )
    }

    private fun poseAngleDelta(a: CameraPose, b: CameraPose): Float {
        var dyaw = abs(a.yawDeg - b.yawDeg) % 360f
        if (dyaw > 180f) dyaw = 360f - dyaw
        val dpitch = abs(a.pitchDeg - b.pitchDeg)
        return sqrt(dyaw * dyaw + dpitch * dpitch)
    }
}
