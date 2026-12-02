package com.example.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.model.CameraPose
import com.example.model.CaptureMode
import com.example.ui.components.CameraScannerView
import com.example.viewmodel.ScannerUiState
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

@Composable
fun ObjectScanScreen(
    uiState: ScannerUiState,
    pose: CameraPose,
    onLumaFrame: (ByteArray, Int, Int, Int) -> Unit,
    onCapturePhoto: (android.graphics.Bitmap?) -> Unit,
    onToggleDomeLock: () -> Unit,
    onToggleSpecular: () -> Unit,
    onGalleryPhotosPicked: (List<Uri>) -> Unit,
    onBuildObjectGlb: () -> Unit,
    onOpenDebugConsole: () -> Unit,
    modifier: Modifier = Modifier
) {
    val session = uiState.activeSession
    val domeLocked = session?.domeLocked == true
    val anchor = session?.domeAnchorPose
    var cameraCaptureFn by remember { mutableStateOf<(() -> Unit)?>(null) }

    // Zero-permission Android Photo Picker for Gallery Photo Object Scanning
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 8)
    ) { uris ->
        if (uris.isNotEmpty()) {
            onGalleryPhotosPicked(uris)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        CameraScannerView(
            useFrontCamera = false,
            pose = pose,
            modifier = Modifier.fillMaxSize(),
            onLumaFrame = onLumaFrame,
            onImageCaptureReady = { fn -> cameraCaptureFn = fn },
            onBitmapCaptured = { bmp -> onCapturePhoto(bmp) }
        ) {
            // World-anchored 3D Bounding Scan Guide Dome
            Canvas(modifier = Modifier.fillMaxSize()) {
                val deltaYaw = if (domeLocked && anchor != null) {
                    val d = (pose.yawDeg - anchor.yawDeg)
                    ((d + 540f) % 360f) - 180f
                } else 0f
                val deltaPitch = if (domeLocked && anchor != null) {
                    pose.pitchDeg - anchor.pitchDeg
                } else 0f

                // Compensate dome screen projection so it stays anchored to physical target
                val domeCenterX = (size.width * 0.5f - deltaYaw * 4.2f)
                    .coerceIn(size.width * 0.12f, size.width * 0.88f)
                val domeCenterY = (size.height * 0.48f + deltaPitch * 4.2f)
                    .coerceIn(size.height * 0.18f, size.height * 0.78f)

                val radius = min(size.width, size.height) * 0.30f
                val frameCount = session?.frames?.size ?: 0
                val domeColor = if (domeLocked) Color(0xFF34D399) else Color(0xFF22D3EE)

                // Outer bounding ring + meridians
                drawCircle(
                    color = domeColor.copy(alpha = 0.75f),
                    radius = radius,
                    center = Offset(domeCenterX, domeCenterY),
                    style = Stroke(width = if (domeLocked) 3.2f else 2f)
                )

                val rings = 8
                for (i in 0 until rings) {
                    val angle = (i.toFloat() / rings) * Math.PI.toFloat()
                    val isCovered = i < frameCount
                    val arcColor = if (isCovered) Color(0xFF34D399) else domeColor.copy(alpha = 0.35f)
                    val xOff = cos(angle) * radius
                    val yOff = sin(angle) * radius
                    drawLine(
                        color = arcColor,
                        start = Offset(domeCenterX - xOff, domeCenterY - yOff * 0.45f),
                        end = Offset(domeCenterX + xOff, domeCenterY + yOff * 0.45f),
                        strokeWidth = if (isCovered) 3f else 1.3f
                    )
                }

                // Target anchor reticle
                drawCircle(
                    color = domeColor,
                    radius = 7.dp.toPx(),
                    center = Offset(domeCenterX, domeCenterY),
                    style = Stroke(width = 2.4f)
                )
            }
        }

        // Top HUD
        Surface(
            color = Color(0xCC0D131A),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(12.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Object · جسم (GLB)",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (domeLocked) "DOME ANCHOR LOCKED · ${session?.frames?.size ?: 0} angles"
                            else "Free Target · Aim at object & lock dome",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (domeLocked) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
                        )
                    }
                    IconButton(onClick = onOpenDebugConsole) {
                        Icon(Icons.Default.Terminal, contentDescription = "Debug Console")
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = domeLocked,
                        onClick = onToggleDomeLock,
                        leadingIcon = {
                            Icon(
                                if (domeLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        label = { Text(if (domeLocked) "Dome Locked" else "Lock Scan Dome") },
                        modifier = Modifier.testTag("lock_dome_chip")
                    )
                    FilterChip(
                        selected = session?.specularCleanupEnabled == true,
                        onClick = onToggleSpecular,
                        label = { Text("Glossy/Specular Fix") },
                        modifier = Modifier.testTag("object_specular_chip")
                    )
                }

                uiState.statusBanner?.let { banner ->
                    Text(
                        text = banner,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        // Bottom Dock
        Surface(
            color = Color(0xDE0D131A),
            shape = MaterialTheme.shapes.large,
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(12.dp)
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { cameraCaptureFn?.invoke() ?: onCapturePhoto(null) },
                        modifier = Modifier
                            .weight(1.2f)
                            .height(48.dp)
                            .testTag("object_capture_button")
                    ) {
                        Icon(Icons.Default.Camera, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Capture Angle")
                    }

                    FilledTonalButton(
                        onClick = onBuildObjectGlb,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("build_object_glb_button")
                    ) {
                        Icon(Icons.Default.ViewInAr, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Build GLB")
                    }
                }

                FilledTonalButton(
                    onClick = {
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("gallery_object_scan_button")
                ) {
                    Icon(Icons.Default.Collections, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Scan Object from Gallery Photos (Photo Picker)")
                }
            }
        }
    }
}
