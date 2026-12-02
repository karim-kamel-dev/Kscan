package com.example.model

import kotlin.math.sqrt

fun packArgb(r: Int, g: Int, b: Int, a: Int = 255): Int =
    ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

fun redOf(argb: Int): Int = (argb ushr 16) and 0xFF
fun greenOf(argb: Int): Int = (argb ushr 8) and 0xFF
fun blueOf(argb: Int): Int = argb and 0xFF

enum class ScanType(val labelEn: String, val labelAr: String) {
    ROOM("Room", "غرفة"),
    OBJECT("Object", "جسم"),
    FACE("Face", "وش")
}

enum class CaptureMode(val label: String) {
    PHOTO("Photo"),
    HYBRID("Hybrid Video+Photo")
}

enum class ExportFormat(val extension: String, val mimeType: String, val label: String) {
    GLB("glb", "model/gltf-binary", "GLB"),
    OBJ("obj", "text/plain", "OBJ"),
    PLY("ply", "text/plain", "PLY"),
    STL("stl", "application/sla", "STL")
}

enum class ViewportRenderMode(val label: String) {
    SHADED("Shaded"),
    WIREFRAME("Wireframe"),
    SCULPT_CLAY("Sculpt Clay"),
    DEPTH_HEAT("Depth"),
    STUDIO("Studio Light")
}

enum class ArTrackingStatus(val label: String) {
    TRACKING("ARCore Tracking"),
    INITIALIZING("Initializing Tracking…"),
    PAUSED_LOST("Tracking Lost — Capture Paused"),
    UNAVAILABLE("ARCore Unavailable")
}

data class Vec2(val x: Float, val y: Float)

data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(other: Vec3) = Vec3(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: Vec3) = Vec3(x - other.x, y - other.y, z - other.z)
    operator fun times(scalar: Float) = Vec3(x * scalar, y * scalar, z * scalar)
    operator fun div(scalar: Float) = Vec3(x / scalar, y / scalar, z / scalar)

    fun dot(other: Vec3): Float = x * other.x + y * other.y + z * other.z

    fun cross(other: Vec3): Vec3 = Vec3(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x
    )

    fun lengthSquared(): Float = x * x + y * y + z * z

    fun length(): Float = sqrt(x * x + y * y + z * z)

    fun normalized(): Vec3 {
        val len = length()
        return if (len > 1e-6f) Vec3(x / len, y / len, z / len) else Vec3(0f, 1f, 0f)
    }
}

/**
 * Camera pose in world coordinates (metres, Y-up) from ARCore motion tracking.
 * Orientation is stored as unit quaternion [qx, qy, qz, qw] plus Euler angles for UI/grid indexing.
 */
data class CameraPose(
    val position: Vec3 = Vec3(0f, 0f, 0f),
    val qx: Float = 0f,
    val qy: Float = 0f,
    val qz: Float = 0f,
    val qw: Float = 1f,
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val isArCoreTracked: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

data class CameraIntrinsics(
    val width: Int,
    val height: Int,
    val fx: Float = width * 0.85f,
    val fy: Float = width * 0.85f,
    val cx: Float = width * 0.5f,
    val cy: Float = height * 0.5f
)

data class ArCorePointSample(
    val x: Float,
    val y: Float,
    val z: Float,
    val confidence: Float
)

data class DepthMap(
    val width: Int,
    val height: Int,
    val depthsMeters: FloatArray,
    val confidence: FloatArray,
    val colorRgb: IntArray,
    val intrinsics: CameraIntrinsics = CameraIntrinsics(width, height),
    val scaleFactor: Float = 1f,
    val shiftFactor: Float = 0f,
    val arPointCorrespondences: Int = 0
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DepthMap) return false
        return width == other.width && height == other.height &&
            depthsMeters.contentEquals(other.depthsMeters)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + depthsMeters.contentHashCode()
        return result
    }
}

data class FrameQualityReport(
    val sharpnessScore: Float,
    val isBlurry: Boolean,
    val meanLuminance: Float,
    val isPoorLighting: Boolean,
    val specularRatio: Float,
    val warningMessage: String?
)

data class CapturedFrame(
    val id: String,
    val timestampMs: Long,
    val captureMode: CaptureMode,
    val pose: CameraPose,
    val quality: FrameQualityReport,
    val specularCleaned: Boolean,
    val depthWidth: Int,
    val depthHeight: Int,
    val depthFileName: String,
    val previewImagePath: String? = null,
    val coveredGridCells: List<Int> = emptyList()
)

data class ScanSession(
    val sessionId: String,
    val title: String,
    val scanType: ScanType,
    val captureMode: CaptureMode,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val frames: List<CapturedFrame>,
    val multiViewGridCounts: Map<Int, Int> = emptyMap(),
    val specularCleanupEnabled: Boolean = true,
    val domeLocked: Boolean = false,
    val domeAnchorPose: CameraPose? = null,
    val metricScaleFactor: Float = 1.0f,
    val lastBuiltMeshStats: MeshSummary? = null,
    val exportedFiles: Map<ExportFormat, String> = emptyMap()
)

data class MeshSummary(
    val vertexCount: Int,
    val triangleCount: Int,
    val widthMeters: Float,
    val heightMeters: Float,
    val depthMeters: Float,
    val floorAlignedAtYZero: Boolean,
    val detectedWallPlanes: Int,
    val normalConsistencyRatio: Float,
    val buildDurationMs: Long,
    val framesUsed: Int = 0,
    val coveragePercent: Int = 0,
    val holesFilled: Int = 0,
    val depthSource: String = "AI depth + ARCore scale"
)

data class DetectedObjectBounds(
    val label: String,
    val widthMeters: Float,
    val heightMeters: Float,
    val depthMeters: Float,
    val volumeLiters: Float,
    val confidence: Float
)

data class FaceBlendshapes(
    val jawOpen: Float = 0f,
    val mouthSmileLeft: Float = 0f,
    val mouthSmileRight: Float = 0f,
    val browInnerUp: Float = 0f,
    val browDownLeft: Float = 0f,
    val browDownRight: Float = 0f,
    val eyeBlinkLeft: Float = 0f,
    val eyeBlinkRight: Float = 0f,
    val cheekSquint: Float = 0f,
    val mouthPucker: Float = 0f
)

data class FaceLandmarkSample(
    val fixedAnchors: List<Vec3>,
    val movablePoints: List<Vec3>,
    val normalizedHeadYawDeg: Float,
    val normalizedHeadPitchDeg: Float,
    val normalizedHeadRollDeg: Float,
    val landmarkCount: Int = 0,
    val isMediaPipeMeasured: Boolean = false,
    val statusText: String = "Awaiting face in camera view"
)

data class DebugLogEntry(
    val timestampMs: Long,
    val tag: String,
    val message: String,
    val isWarning: Boolean = false
)
