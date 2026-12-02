package com.example.capture

import com.example.model.ArCorePointSample
import com.example.model.ArTrackingStatus
import com.example.model.CameraIntrinsics
import com.example.model.CameraPose
import com.example.model.Vec3
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.asin
import kotlin.math.atan2

/**
 * Tracks real 6-DoF device poses and sparse 3D feature points/planes strictly via ARCore.
 * Accelerometer double-integration has been completely removed.
 * Capture is automatically paused whenever ARCore trackingState != TrackingState.TRACKING.
 */
class PoseTracker {

    private val _pose = MutableStateFlow(CameraPose())
    val pose: StateFlow<CameraPose> = _pose.asStateFlow()

    private val _trackingStatus = MutableStateFlow(ArTrackingStatus.INITIALIZING)
    val trackingStatus: StateFlow<ArTrackingStatus> = _trackingStatus.asStateFlow()

    private val _trackingDetail = MutableStateFlow("Waiting for ARCore tracking…")
    val trackingDetail: StateFlow<String> = _trackingDetail.asStateFlow()

    private val _lastPointCloudCount = MutableStateFlow(0)
    val lastPointCloudCount: StateFlow<Int> = _lastPointCloudCount.asStateFlow()

    fun setUnavailable(reason: String) {
        _trackingStatus.value = ArTrackingStatus.UNAVAILABLE
        _trackingDetail.value = reason
        _pose.value = _pose.value.copy(isArCoreTracked = false)
    }

    fun updateFromArCoreFrame(session: Session, frame: Frame) {
        val camera = frame.camera
        when (camera.trackingState) {
            TrackingState.TRACKING -> {
                _trackingStatus.value = ArTrackingStatus.TRACKING
                _trackingDetail.value = "ARCore 6-DoF active"
                _pose.value = arPoseToCameraPose(camera.displayOrientedPose, frame.timestamp / 1_000_000L)
            }
            TrackingState.PAUSED -> {
                val reason = when (camera.trackingFailureReason) {
                    TrackingFailureReason.INSUFFICIENT_LIGHT -> "Insufficient light — move to brighter area"
                    TrackingFailureReason.EXCESSIVE_MOTION -> "Excessive motion — slow down"
                    TrackingFailureReason.INSUFFICIENT_FEATURES -> "Low texture — aim at textured floor/corners"
                    TrackingFailureReason.CAMERA_UNAVAILABLE -> "Camera busy or unavailable"
                    else -> "Tracking paused — hold steady"
                }
                _trackingStatus.value = ArTrackingStatus.PAUSED_LOST
                _trackingDetail.value = reason
                _pose.value = _pose.value.copy(isArCoreTracked = false)
            }
            TrackingState.STOPPED -> {
                _trackingStatus.value = ArTrackingStatus.PAUSED_LOST
                _trackingDetail.value = "Tracking stopped — capture paused"
                _pose.value = _pose.value.copy(isArCoreTracked = false)
            }
        }
    }

    /**
     * Collects synchronized ARCore PointCloud 3D feature points (always releasing PointCloud)
     * plus vertices sampled from currently tracked ARCore Planes for scale/shift depth calibration.
     */
    fun extractArCoreFeaturePoints(session: Session, frame: Frame): List<ArCorePointSample> {
        if (frame.camera.trackingState != TrackingState.TRACKING) {
            _lastPointCloudCount.value = 0
            return emptyList()
        }
        val samples = ArrayList<ArCorePointSample>(256)

        val pointCloud = frame.acquirePointCloud()
        try {
            val buf = pointCloud.points
            buf.rewind()
            while (buf.remaining() >= 4) {
                val x = buf.get()
                val y = buf.get()
                val z = buf.get()
                val conf = buf.get()
                if (conf > 0.15f && x.isFinite() && y.isFinite() && z.isFinite()) {
                    samples.add(ArCorePointSample(x, y, z, conf))
                }
            }
        } finally {
            pointCloud.release()
        }

        // Supplement with tracked ARCore plane boundary & center points for smooth walls/floors
        val planes = session.getAllTrackables(Plane::class.java)
        for (plane in planes) {
            if (plane.trackingState != TrackingState.TRACKING) continue
            val center = plane.centerPose
            samples.add(ArCorePointSample(center.tx(), center.ty(), center.tz(), 0.92f))
            val poly = plane.polygon
            poly.rewind()
            while (poly.remaining() >= 2) {
                val lx = poly.get()
                val lz = poly.get()
                val worldPt = center.transformPoint(floatArrayOf(lx, 0f, lz))
                samples.add(ArCorePointSample(worldPt[0], worldPt[1], worldPt[2], 0.85f))
            }
        }

        _lastPointCloudCount.value = samples.size
        return samples
    }

    fun extractScaledIntrinsics(frame: Frame, targetWidth: Int, targetHeight: Int): CameraIntrinsics {
        val intr = frame.camera.imageIntrinsics
        val dims = intr.imageDimensions
        val focal = intr.focalLength
        val principal = intr.principalPoint
        val sx = targetWidth.toFloat() / dims[0].coerceAtLeast(1)
        val sy = targetHeight.toFloat() / dims[1].coerceAtLeast(1)
        return CameraIntrinsics(
            width = targetWidth,
            height = targetHeight,
            fx = focal[0] * sx,
            fy = focal[1] * sy,
            cx = principal[0] * sx,
            cy = principal[1] * sy
        )
    }

    private fun arPoseToCameraPose(arPose: Pose, timestampMs: Long): CameraPose {
        val qx = arPose.qx()
        val qy = arPose.qy()
        val qz = arPose.qz()
        val qw = arPose.qw()

        // Derive Euler angles for UI telemetry and AR coverage grid indexing
        val sinP = (2f * (qw * qx - qy * qz)).coerceIn(-1f, 1f)
        val pitchRad = asin(sinP)
        val yawRad = atan2(2f * (qw * qy + qx * qz), 1f - 2f * (qx * qx + qy * qy))
        val rollRad = atan2(2f * (qw * qz + qx * qy), 1f - 2f * (qx * qx + qz * qz))

        return CameraPose(
            position = Vec3(arPose.tx(), arPose.ty(), arPose.tz()),
            qx = qx,
            qy = qy,
            qz = qz,
            qw = qw,
            yawDeg = ((Math.toDegrees(yawRad.toDouble()).toFloat()) + 360f) % 360f,
            pitchDeg = Math.toDegrees(pitchRad.toDouble()).toFloat(),
            rollDeg = Math.toDegrees(rollRad.toDouble()).toFloat(),
            isArCoreTracked = true,
            timestampMs = timestampMs
        )
    }
}
