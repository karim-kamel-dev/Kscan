package com.example.ui.components

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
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
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import java.util.concurrent.Executors

/**
 * Transparent/passthrough CameraX Preview + ImageAnalysis container (used by the Face tab for
 * MediaPipe Face Landmarker). Uses TextureView-backed PreviewView so Compose Canvas overlays
 * remain transparent and crisp.
 */
@Composable
fun CameraScannerView(
    useFrontCamera: Boolean,
    modifier: Modifier = Modifier,
    onLumaFrame: (ByteArray, Int, Int, Int) -> Unit,
    onAnalysisBitmap: ((Bitmap) -> Unit)? = null,
    onImageCaptureReady: ((() -> Unit) -> Unit)? = null,
    onBitmapCaptured: (Bitmap?) -> Unit = {},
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
    var cameraAvailable by remember { mutableStateOf(true) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    var imageCaptureRef by remember { mutableStateOf<ImageCapture?>(null) }
    var lastBitmapDispatchMs by remember { mutableLongStateOf(0L) }

    DisposableEffect(Unit) {
        onDispose { analyzerExecutor.shutdown() }
    }

    val captureTrigger: () -> Unit = remember(imageCaptureRef) {
        {
            val ic = imageCaptureRef
            if (ic == null) {
                onBitmapCaptured(null)
            } else {
                ic.takePicture(
                    ContextCompat.getMainExecutor(context),
                    object : ImageCapture.OnImageCapturedCallback() {
                        override fun onCaptureSuccess(image: ImageProxy) {
                            val bmp = runCatching { image.toBitmap() }.getOrNull()
                            val rotated = bmp?.let {
                                val rot = image.imageInfo.rotationDegrees.toFloat()
                                if (rot == 0f) it else {
                                    val m = Matrix().apply { postRotate(rot) }
                                    Bitmap.createBitmap(it, 0, 0, it.width, it.height, m, true)
                                }
                            }
                            image.close()
                            onBitmapCaptured(rotated)
                        }

                        override fun onError(exception: ImageCaptureException) {
                            onBitmapCaptured(null)
                        }
                    }
                )
            }
        }
    }

    onImageCaptureReady?.invoke(captureTrigger)

    Box(modifier = modifier.background(Color.Transparent)) {
        if (hasCameraPermission && cameraAvailable) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                        setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    }
                },
                update = { previewView ->
                    val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
                    cameraProviderFuture.addListener({
                        runCatching {
                            val provider = cameraProviderFuture.get()
                            val selector = if (useFrontCamera && provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                                CameraSelector.DEFAULT_FRONT_CAMERA
                            } else if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                                CameraSelector.DEFAULT_BACK_CAMERA
                            } else {
                                cameraAvailable = false
                                return@runCatching
                            }

                            val preview = Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                            val imageCapture = ImageCapture.Builder()
                                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                                .build()
                            imageCaptureRef = imageCapture

                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build().also { ia ->
                                    ia.setAnalyzer(analyzerExecutor) { proxy ->
                                        val plane = proxy.planes.firstOrNull()
                                        if (plane != null) {
                                            val buf = plane.buffer
                                            val bytes = ByteArray(buf.remaining())
                                            buf.get(bytes)
                                            onLumaFrame(bytes, proxy.width, proxy.height, plane.rowStride)
                                        }
                                        val now = System.currentTimeMillis()
                                        if (onAnalysisBitmap != null && now - lastBitmapDispatchMs >= 160L) {
                                            lastBitmapDispatchMs = now
                                            runCatching {
                                                val bmp = proxy.toBitmap()
                                                val rot = proxy.imageInfo.rotationDegrees.toFloat()
                                                val targetW = 320
                                                val targetH = ((bmp.height * 320f) / bmp.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
                                                val scaled = Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                                                if (scaled !== bmp) bmp.recycle()
                                                val m = Matrix().apply {
                                                    if (rot != 0f) postRotate(rot)
                                                    if (useFrontCamera) postScale(-1f, 1f)
                                                }
                                                val oriented = Bitmap.createBitmap(
                                                    scaled, 0, 0, scaled.width, scaled.height, m, true
                                                )
                                                if (oriented !== scaled) scaled.recycle()
                                                onAnalysisBitmap(oriented)
                                            }
                                        }
                                        proxy.close()
                                    }
                                }

                            provider.unbindAll()
                            provider.bindToLifecycle(
                                lifecycleOwner,
                                selector,
                                preview,
                                imageCapture,
                                analysis
                            )
                        }.onFailure {
                            cameraAvailable = false
                        }
                    }, ContextCompat.getMainExecutor(context))
                }
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color(0xFF0E1722), Color(0xFF132230), Color(0xFF0D131A))
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (hasCameraPermission) {
                    Text(
                        text = "Front camera unavailable on this device",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }

        overlayContent()

        if (!hasCameraPermission) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xCC0A0E14))
                    .padding(16.dp),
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
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.camera_permission_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(12.dp))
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
