package com.example.ui.components

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.Image
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.Surface
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.capture.PoseTracker
import com.example.model.ArCorePointSample
import com.example.model.CameraIntrinsics
import com.example.model.CameraPose
import com.example.model.packArgb
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.roundToInt

data class ArCoreCapturedSample(
    val bitmap: Bitmap,
    val pose: CameraPose,
    val intrinsics: CameraIntrinsics,
    val arPoints: List<ArCorePointSample>
)

/**
 * Live ARCore OpenGL ES camera passthrough view with 6-DoF motion tracking, PointCloud + Plane
 * extraction, and synchronized YUV->RGB frame capture.
 */
@Composable
fun ArCoreCameraView(
    poseTracker: PoseTracker,
    lowRamMode: Boolean,
    modifier: Modifier = Modifier,
    onLumaFrame: (ByteArray, Int, Int, Int) -> Unit,
    onCaptureReady: ((() -> Unit) -> Unit)? = null,
    onArCoreCapture: (ArCoreCapturedSample) -> Unit,
    onCaptureRejected: (String) -> Unit,
    overlayContent: @Composable () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var arCoreSupported by remember { mutableStateOf(true) }
    var arErrorBanner by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (!granted) {
            poseTracker.setUnavailable("Camera permission required for ARCore tracking")
        }
    }

    val rendererHolder = remember {
        ArCoreRenderer(
            context = context.applicationContext,
            poseTracker = poseTracker,
            lowRamModeProvider = { lowRamMode },
            onLumaFrame = onLumaFrame,
            onCapture = onArCoreCapture,
            onRejected = { msg ->
                arErrorBanner = msg
                onCaptureRejected(msg)
            },
            onUnavailable = { reason ->
                arCoreSupported = false
                arErrorBanner = reason
                poseTracker.setUnavailable(reason)
            }
        )
    }

    onCaptureReady?.invoke { rendererHolder.requestCapture() }

    DisposableEffect(lifecycleOwner, hasCameraPermission) {
        if (!hasCameraPermission) {
            return@DisposableEffect onDispose { }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> rendererHolder.onResume()
                Lifecycle.Event.ON_PAUSE -> rendererHolder.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            rendererHolder.onDestroy()
        }
    }

    Box(modifier = modifier.background(Color.Transparent)) {
        if (hasCameraPermission && arCoreSupported) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    GLSurfaceView(ctx).apply {
                        preserveEGLContextOnPause = true
                        setEGLContextClientVersion(2)
                        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
                        setRenderer(rendererHolder)
                        renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
                        rendererHolder.attachView(this)
                    }
                }
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color(0xFF0A1118), Color(0xFF121C28), Color(0xFF0A0E14))
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (hasCameraPermission) {
                    Text(
                        text = arErrorBanner ?: "ARCore is unavailable on this device. Real ARCore poses & feature points are required for capture.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(24.dp)
                    )
                }
            }
        }

        overlayContent()

        if (!hasCameraPermission) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xD80A0E14))
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.CameraAlt,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.camera_permission_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.camera_permission_rationale),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                        modifier = Modifier.testTag("grant_camera_button")
                    ) {
                        Text(stringResource(R.string.grant_camera))
                    }
                }
            }
        }
    }
}

private class ArCoreRenderer(
    private val context: Context,
    private val poseTracker: PoseTracker,
    private val lowRamModeProvider: () -> Boolean,
    private val onLumaFrame: (ByteArray, Int, Int, Int) -> Unit,
    private val onCapture: (ArCoreCapturedSample) -> Unit,
    private val onRejected: (String) -> Unit,
    private val onUnavailable: (String) -> Unit
) : GLSurfaceView.Renderer {

    @Volatile
    private var session: Session? = null
    private var glSurfaceView: GLSurfaceView? = null
    private var textureId = -1
    private var program = 0
    private var posAttr = 0
    private var texAttr = 0

    private var viewportW = 1
    private var viewportH = 1
    private var displayChanged = false
    private val pendingCapture = AtomicBoolean(false)
    private var lastLumaMs = 0L

    private val sessionLock = Any()
    @Volatile
    private var isResumed = false
    @Volatile
    private var textureBound = false

    private val quadCoords: FloatBuffer = ByteBuffer.allocateDirect(4 * 2 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }

    private val quadTexCoords: FloatBuffer = ByteBuffer.allocateDirect(4 * 2 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
            position(0)
        }

    fun attachView(view: GLSurfaceView) {
        glSurfaceView = view
        if (isResumed) {
            view.onResume()
        }
    }

    fun requestCapture() {
        pendingCapture.set(true)
    }

    fun onResume() {
        if (isResumed) return
        try {
            val availability = ArCoreApk.getInstance().checkAvailability(context)
            if (availability.isUnsupported) {
                onUnavailable("ARCore is unsupported on this device.")
                return
            }
            synchronized(sessionLock) {
                if (session == null) {
                    val created = Session(context)
                    val cfg = Config(created).apply {
                        updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                        planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                        lightEstimationMode = Config.LightEstimationMode.DISABLED
                        focusMode = Config.FocusMode.AUTO
                    }
                    created.configure(cfg)
                    textureBound = false
                    session = created
                    displayChanged = true
                }
                session?.resume()
            }
            isResumed = true
            glSurfaceView?.onResume()
        } catch (t: Throwable) {
            isResumed = false
            onUnavailable("ARCore unavailable: ${t.message ?: t::class.java.simpleName}")
        }
    }

    fun onPause() {
        isResumed = false
        glSurfaceView?.onPause()
        synchronized(sessionLock) {
            runCatching { session?.pause() }
        }
    }

    fun onDestroy() {
        isResumed = false
        glSurfaceView?.onPause()
        synchronized(sessionLock) {
            runCatching { session?.pause() }
            runCatching { session?.close() }
            session = null
            textureBound = false
            textureId = -1
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        program = createOesShaderProgram()
        posAttr = GLES20.glGetAttribLocation(program, "a_Position")
        texAttr = GLES20.glGetAttribLocation(program, "a_TexCoord")
        textureBound = false

        synchronized(sessionLock) {
            session?.let { s ->
                if (textureId >= 0) {
                    runCatching {
                        s.setCameraTextureName(textureId)
                        textureBound = true
                    }
                }
            }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewportW = max(1, width)
        viewportH = max(1, height)
        displayChanged = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        if (!isResumed) return

        var needsTexTransform = false
        val frame = synchronized(sessionLock) {
            val activeSession = session ?: return
            val displayRot = getDisplayRotation()
            if (displayChanged) {
                activeSession.setDisplayGeometry(displayRot, viewportW, viewportH)
                displayChanged = false
                needsTexTransform = true
            }
            if (!textureBound && textureId >= 0) {
                runCatching {
                    activeSession.setCameraTextureName(textureId)
                    textureBound = true
                }
            }
            if (!textureBound) return

            try {
                val f = activeSession.update()
                poseTracker.updateFromArCoreFrame(activeSession, f)
                f
            } catch (_: Throwable) {
                null
            }
        } ?: return

        val activeSession = session ?: return
        val displayRot = getDisplayRotation()

        if (frame.hasDisplayGeometryChanged() || needsTexTransform) {
            quadCoords.position(0)
            quadTexCoords.position(0)
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                quadCoords,
                Coordinates2d.TEXTURE_NORMALIZED,
                quadTexCoords
            )
        }

        // Draw camera background
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        quadCoords.position(0)
        quadTexCoords.position(0)
        GLES20.glVertexAttribPointer(posAttr, 2, GLES20.GL_FLOAT, false, 0, quadCoords)
        GLES20.glVertexAttribPointer(texAttr, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)
        GLES20.glEnableVertexAttribArray(posAttr)
        GLES20.glEnableVertexAttribArray(texAttr)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posAttr)
        GLES20.glDisableVertexAttribArray(texAttr)

        val now = System.currentTimeMillis()
        val doCapture = pendingCapture.getAndSet(false)
        val doLuma = !doCapture && (now - lastLumaMs >= 200L)

        if (doCapture) {
            if (frame.camera.trackingState != TrackingState.TRACKING) {
                onRejected("ARCore tracking lost — capture paused until tracking resumes")
                return
            }
            val pose = poseTracker.pose.value
            val arPoints = poseTracker.extractArCoreFeaturePoints(activeSession, frame)
            if (arPoints.size < 6) {
                onRejected("Skipped frame: only ${arPoints.size} ARCore feature points (need 6+)")
                return
            }
            val cwRot = computeSensorToDisplayRotation(activeSession, displayRot)
            val lowRam = lowRamModeProvider()
            val dims = frame.camera.imageIntrinsics.imageDimensions
            val longTarget = if (lowRam) 64 else 128
            val maxDim = max(dims[0], dims[1]).coerceAtLeast(1)
            val dimScale = longTarget.toFloat() / maxDim
            val outW = (dims[0] * dimScale).roundToInt().coerceAtLeast(24)
            val outH = (dims[1] * dimScale).roundToInt().coerceAtLeast(24)
            val rawIntr = poseTracker.extractScaledIntrinsics(frame, outW, outH)
            val alignedIntr = rotateIntrinsics(rawIntr, cwRot)

            val bitmap = acquireUprightBitmap(frame, cwRot)
            if (bitmap == null) {
                onRejected("Camera image unavailable for this ARCore frame")
                return
            }
            onCapture(
                ArCoreCapturedSample(
                    bitmap = bitmap,
                    pose = pose,
                    intrinsics = alignedIntr,
                    arPoints = arPoints
                )
            )
        } else if (doLuma) {
            lastLumaMs = now
            runCatching {
                frame.acquireCameraImage()
            }.getOrNull()?.use { img ->
                val yPlane = img.planes.firstOrNull() ?: return@use
                val buf = yPlane.buffer
                val limit = buf.limit()
                val stride = yPlane.rowStride
                val w = img.width
                val h = img.height
                val packed = ByteArray(w * h)
                for (r in 0 until h) {
                    val rowStart = (r * stride).coerceAtMost((limit - w).coerceAtLeast(0))
                    buf.position(rowStart)
                    val toRead = minOf(w, buf.remaining())
                    if (toRead > 0) buf.get(packed, r * w, toRead)
                }
                onLumaFrame(packed, w, h, w)
            }
        }
    }

    private fun acquireUprightBitmap(frame: com.google.ar.core.Frame, cwRotDeg: Int): Bitmap? {
        return runCatching {
            frame.acquireCameraImage().use { img ->
                yuv420ToBitmap(img, cwRotDeg)
            }
        }.getOrNull()
    }

    private fun yuv420ToBitmap(image: Image, cwRotDeg: Int): Bitmap {
        val w = image.width
        val h = image.height
        val step = max(1, minOf(w, h) / 256)
        val outW = (w + step - 1) / step
        val outH = (h + step - 1) / step

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yLimit = yBuf.limit() - 1
        val uLimit = uBuf.limit() - 1
        val vLimit = vBuf.limit() - 1

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride

        val argb = IntArray(outW * outH)
        for (oy in 0 until outH) {
            val y = minOf(oy * step, h - 1)
            val uvRow = y / 2
            for (ox in 0 until outW) {
                val x = minOf(ox * step, w - 1)
                val uvCol = x / 2
                val yIdx = (y * yRowStride + x * yPixStride).coerceIn(0, yLimit)
                val uIdx = (uvRow * uRowStride + uvCol * uPixStride).coerceIn(0, uLimit)
                val vIdx = (uvRow * vRowStride + uvCol * vPixStride).coerceIn(0, vLimit)

                val yVal = (yBuf.get(yIdx).toInt() and 0xFF) - 16
                val uVal = (uBuf.get(uIdx).toInt() and 0xFF) - 128
                val vVal = (vBuf.get(vIdx).toInt() and 0xFF) - 128

                val y1192 = 1192 * max(0, yVal)
                val r = ((y1192 + 1634 * vVal) shr 10).coerceIn(0, 255)
                val g = ((y1192 - 833 * vVal - 400 * uVal) shr 10).coerceIn(0, 255)
                val b = ((y1192 + 2066 * uVal) shr 10).coerceIn(0, 255)

                argb[oy * outW + ox] = packArgb(r, g, b)
            }
        }

        val rawBmp = Bitmap.createBitmap(argb, outW, outH, Bitmap.Config.ARGB_8888)
        if (cwRotDeg == 0) return rawBmp
        val matrix = Matrix().apply { postRotate(cwRotDeg.toFloat()) }
        val rotated = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
        if (rotated !== rawBmp) rawBmp.recycle()
        return rotated
    }

    private fun computeSensorToDisplayRotation(session: Session, displayRot: Int): Int {
        val camId = session.cameraConfig.cameraId
        val sensorOrientation = runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cm.getCameraCharacteristics(camId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        }.getOrDefault(90)

        val displayDegrees = when (displayRot) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrientation - displayDegrees + 360) % 360
    }

    private fun rotateIntrinsics(intr: CameraIntrinsics, cwRotDeg: Int): CameraIntrinsics {
        val w = intr.width.toFloat()
        val h = intr.height.toFloat()
        return when (cwRotDeg) {
            90 -> CameraIntrinsics(
                width = intr.height,
                height = intr.width,
                fx = intr.fy,
                fy = intr.fx,
                cx = h - intr.cy,
                cy = intr.cx
            )
            180 -> CameraIntrinsics(
                width = intr.width,
                height = intr.height,
                fx = intr.fx,
                fy = intr.fy,
                cx = w - intr.cx,
                cy = h - intr.cy
            )
            270 -> CameraIntrinsics(
                width = intr.height,
                height = intr.width,
                fx = intr.fy,
                fy = intr.fx,
                cx = intr.cy,
                cy = w - intr.cx
            )
            else -> intr
        }
    }

    @Suppress("DEPRECATION")
    private fun getDisplayRotation(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        return wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
    }

    private fun createOesShaderProgram(): Int {
        val vsSrc = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
                gl_Position = a_Position;
                v_TexCoord = a_TexCoord;
            }
        """.trimIndent()
        val fsSrc = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, v_TexCoord);
            }
        """.trimIndent()

        val vs = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER).also {
            GLES20.glShaderSource(it, vsSrc)
            GLES20.glCompileShader(it)
        }
        val fs = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER).also {
            GLES20.glShaderSource(it, fsSrc)
            GLES20.glCompileShader(it)
        }
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
    }
}
