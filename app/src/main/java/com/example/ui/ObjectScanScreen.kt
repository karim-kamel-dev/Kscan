package com.example.ui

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
import androidx.compose.material.icons.filled.GpsFixed
import androidx.compose.material.icons.filled.GpsOff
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
import com.example.capture.PoseTracker
import com.example.model.ArTrackingStatus
import com.example.model.CameraPose
import com.example.ui.components.ArCoreCameraView
import com.example.ui.components.ArCoreCapturedSample
import com.example.viewmodel.ScannerUiState
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

@Composable
fun ObjectScanScreen(
    uiState: ScannerUiState,
    pose: CameraPose,
    poseTracker: PoseTracker,
    trackingStatus: ArTrackingStatus,
    trackingDetail: String,
    lowRamMode: Boolean,
    onLumaFrame: (ByteArray, Int, Int, Int) -> Unit,
    onArCoreCapture: (ArCoreCapturedSample) -> Unit,
    onCaptureRejected: (String) -> Unit,
    onToggleDomeLock: () -> Unit,
    onToggleSpecular: () -> Unit,
    onBuildObjectGlb: () -> Unit,
    onOpenDebugConsole: () -> Unit,
    modifier: Modifier = Modifier
) {
    val session = uiState.activeSession
    val domeLocked = session?.domeLocked == true
    val anchor = session?.domeAnchorPose
    var arCaptureFn by remember { mutableStateOf<(() -> Unit)?>(null) }
    val isTracking = trackingStatus == ArTrackingStatus.TRACKING

    Box(modifier = modifier.fillMaxSize()) {
        ArCoreCameraView(
            poseTracker = poseTracker,
            lowRamMode = lowRamMode,
            modifier = Modifier.fillMaxSize(),
            onLumaFrame = onLumaFrame,
            onCaptureReady = { fn -> arCaptureFn = fn },
            onArCoreCapture = onArCoreCapture,
            onCaptureRejected = onCaptureRejected
        ) {
            // World-anchored 3D Bounding Scan Guide Dome driven by ARCore pose
            Canvas(modifier = Modifier.fillMaxSize()) {
                val deltaYaw = if (domeLocked && anchor != null) {
                    val d = (pose.yawDeg - anchor.yawDeg)
                    ((d + 540f) % 360f) - 180f
                } else 0f
                val deltaPitch = if (domeLocked && anchor != null) {
                    pose.pitchDeg - anchor.pitchDeg
                } else 0f

                val domeCenterX = (size.width * 0.5f - deltaYaw * 4.2f)
                    .coerceIn(size.width * 0.12f, size.width * 0.88f)
                val domeCenterY = (size.height * 0.48f + deltaPitch * 4.2f)
                    .coerceIn(size.height * 0.18f, size.height * 0.78f)

                val radius = min(size.width, size.height) * 0.30f
                val frameCount = session?.frames?.size ?: 0
                val domeColor = if (domeLocked) Color(0xFF34D399) else Color(0xFF22D3EE)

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
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Object · جسم (GLB)",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Depth source: ${uiState.depthSourceLabel} · ${session?.frames?.size ?: 0} keyframes",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    IconButton(onClick = onOpenDebugConsole) {
                        Icon(Icons.Default.Terminal, contentDescription = "Debug Console")
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (isTracking) Icons.Default.GpsFixed else Icons.Default.GpsOff,
                        contentDescription = trackingStatus.label,
                        tint = if (isTracking) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (isTracking) "${trackingStatus.label} · ${if (domeLocked) "DOME LOCKED" else "Target Ready"}"
                        else trackingDetail,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isTracking) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
                    )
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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { arCaptureFn?.invoke() },
                    enabled = isTracking,
                    modifier = Modifier
                        .weight(1.25f)
                        .height(48.dp)
                        .testTag("object_capture_button")
                ) {
                    Icon(Icons.Default.Camera, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (isTracking) "Capture Angle" else "Tracking Paused")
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
        }
    }
}
