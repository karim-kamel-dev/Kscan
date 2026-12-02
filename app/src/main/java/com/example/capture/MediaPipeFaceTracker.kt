package com.example.capture

import android.content.Context
import android.graphics.Bitmap
import com.example.model.FaceBlendshapes
import com.example.model.Vec3
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.math.asin
import kotlin.math.atan2

data class MediaPipeFaceMeasurement(
    val landmarks: List<Vec3>,
    val blendshapes: FaceBlendshapes,
    val headYawDeg: Float,
    val headPitchDeg: Float,
    val headRollDeg: Float,
    val connections: List<Pair<Int, Int>>,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Offline MediaPipe Face Landmarker runner (`face_landmarker.task` bundled in `assets/`).
 * Executes on a single dedicated background thread and returns real normalized 478-point landmarks,
 * real blendshape coefficients, and facial transformation Euler angles.
 */
class MediaPipeFaceTracker(private val context: Context) : AutoCloseable {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MediaPipe-Face-Worker").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()

    private var landmarker: FaceLandmarker? = null
    private var initFailed = false

    val tessellationConnections: List<Pair<Int, Int>> by lazy {
        FaceLandmarker.FACE_LANDMARKS_TESSELATION.map { it.start() to it.end() }
    }

    private fun ensureInitialized(): FaceLandmarker? {
        if (initFailed) return null
        landmarker?.let { return it }
        return runCatching {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET)
                .build()
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                .setNumFaces(1)
                .setOutputFaceBlendshapes(true)
                .setOutputFacialTransformationMatrixes(true)
                .setMinFaceDetectionConfidence(0.45f)
                .setMinFacePresenceConfidence(0.45f)
                .setMinTrackingConfidence(0.45f)
                .build()
            FaceLandmarker.createFromOptions(context, options).also { landmarker = it }
        }.onFailure {
            initFailed = true
        }.getOrNull()
    }

    suspend fun detect(bitmap: Bitmap): MediaPipeFaceMeasurement? = withContext(dispatcher) {
        val active = ensureInitialized() ?: return@withContext null
        val mpImage = BitmapImageBuilder(bitmap).build()
        val result: FaceLandmarkerResult = runCatching { active.detect(mpImage) }.getOrNull()
            ?: return@withContext null

        val rawLandmarks = result.faceLandmarks().firstOrNull() ?: return@withContext null
        if (rawLandmarks.isEmpty()) return@withContext null

        val points = rawLandmarks.map { lm ->
            Vec3(lm.x(), lm.y(), lm.z())
        }

        val bsMap = HashMap<String, Float>(64)
        val categories = result.faceBlendshapes().orElse(null)?.firstOrNull()
        if (categories != null) {
            for (cat in categories) {
                bsMap[cat.categoryName()] = cat.score().coerceIn(0f, 1f)
            }
        }

        val blendshapes = FaceBlendshapes(
            jawOpen = bsMap["jawOpen"] ?: 0f,
            mouthSmileLeft = bsMap["mouthSmileLeft"] ?: 0f,
            mouthSmileRight = bsMap["mouthSmileRight"] ?: 0f,
            browInnerUp = bsMap["browInnerUp"] ?: 0f,
            browDownLeft = bsMap["browDownLeft"] ?: 0f,
            browDownRight = bsMap["browDownRight"] ?: 0f,
            eyeBlinkLeft = bsMap["eyeBlinkLeft"] ?: 0f,
            eyeBlinkRight = bsMap["eyeBlinkRight"] ?: 0f,
            cheekSquint = ((bsMap["cheekSquintLeft"] ?: 0f) + (bsMap["cheekSquintRight"] ?: 0f)) * 0.5f,
            mouthPucker = bsMap["mouthPucker"] ?: 0f
        )

        var yaw = 0f
        var pitch = 0f
        var roll = 0f
        val matrix = result.facialTransformationMatrixes().orElse(null)?.firstOrNull()
        if (matrix != null && matrix.size >= 16) {
            // 4x4 column-major transform matrix: rotation is upper-left 3x3
            val r00 = matrix[0]
            val r10 = matrix[1]
            val r20 = matrix[2]
            val r21 = matrix[6]
            val r22 = matrix[10]
            pitch = Math.toDegrees(asin((-r21).coerceIn(-1f, 1f).toDouble())).toFloat()
            yaw = Math.toDegrees(atan2(r20.toDouble(), r22.toDouble())).toFloat()
            roll = Math.toDegrees(atan2(r10.toDouble(), r00.toDouble())).toFloat()
        }

        MediaPipeFaceMeasurement(
            landmarks = points,
            blendshapes = blendshapes,
            headYawDeg = yaw,
            headPitchDeg = pitch,
            headRollDeg = roll,
            connections = tessellationConnections
        )
    }

    override fun close() {
        executor.execute {
            runCatching { landmarker?.close() }
            landmarker = null
        }
        executor.shutdown()
    }

    companion object {
        private const val MODEL_ASSET = "face_landmarker.task"
    }
}
