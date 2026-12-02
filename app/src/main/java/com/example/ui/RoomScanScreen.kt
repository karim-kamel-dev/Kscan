package com.example.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.model.CameraPose
import com.example.model.CaptureMode
import com.example.model.ScanType
import com.example.ui.components.CameraScannerView
import com.example.viewmodel.ScannerUiState

@Composable
fun RoomScanScreen(
    uiState: ScannerUiState,
    pose: CameraPose,
    onLumaFrame: (ByteArray, Int, Int, Int) -> Unit,
    onCapturePhoto: (android.graphics.Bitmap?) -> Unit,
    onToggleHybridBurst: () -> Unit,
    onSetCaptureMode: (CaptureMode) -> Unit,
    onToggleSpecular: () -> Unit,
    onGuidedSweep: () -> Unit,
    onResetSession: () -> Unit,
    onOpenViewer: () -> Unit,
    onOpenDebugConsole: () -> Unit,
    modifier: Modifier = Modifier
) {
    val session = uiState.activeSession
    val mode = session?.captureMode ?: CaptureMode.PHOTO
    val gridCounts = session?.multiViewGridCounts ?: emptyMap()
    var cameraCaptureFn by remember { mutableStateOf<(() -> Unit)?>(null) }

    Box(modifier = modifier.fillMaxSize()) {
        CameraScannerView(
            useFrontCamera = false,
            pose = pose,
            modifier = Modifier.fillMaxSize(),
            onLumaFrame = onLumaFrame,
            onImageCaptureReady = { trigger -> cameraCaptureFn = trigger },
            onBitmapCaptured = { bmp -> onCapturePhoto(bmp) }
        ) {
            // Transparent AR Passthrough Multi-View Coverage Grid (6 cols x 4 rows)
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 128.dp)
            ) {
                val cols = 6
                val rows = 4
                val cellW = size.width / cols
                val cellH = size.height / rows
                val pad = 4.dp.toPx()

                for (r in 0 until rows) {
                    for (c in 0 until cols) {
                        val cellIdx = r * cols + c
                        val views = gridCounts[cellIdx] ?: 0
                        val topLeft = Offset(c * cellW + pad, r * cellH + pad)
                        val cellSize = Size(cellW - pad * 2f, cellH - pad * 2f)

                        val fillColor = when {
                            views >= 2 -> Color(0xFF34D399).copy(alpha = 0.28f) // Green: 2+ distinct viewpoints
                            views == 1 -> Color(0xFFF59E0B).copy(alpha = 0.20f) // Amber: 1 viewpoint
                            else -> Color.Transparent
                        }
                        val strokeColor = when {
                            views >= 2 -> Color(0xFF34D399).copy(alpha = 0.85f)
                            views == 1 -> Color(0xFFF59E0B).copy(alpha = 0.72f)
                            else -> Color(0xFF22D3EE).copy(alpha = 0.28f)
                        }

                        if (fillColor != Color.Transparent) {
                            drawRect(color = fillColor, topLeft = topLeft, size = cellSize)
                        }
                        drawRect(
                            color = strokeColor,
                            topLeft = topLeft,
                            size = cellSize,
                            style = Stroke(width = if (views >= 2) 2.2f else 1.1f)
                        )
                    }
                }
            }
        }

        // Top HUD Overlay
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                color = Color(0xCC0D131A),
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 4.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = "Room · غرفة",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Pose ${pose.yawDeg.toInt()}° / ${pose.pitchDeg.toInt()}° · ${session?.frames?.size ?: 0} keyframes",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(
                            selected = session?.specularCleanupEnabled == true,
                            onClick = onToggleSpecular,
                            label = { Text("De-Glare", style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.testTag("room_specular_chip")
                        )
                        IconButton(
                            onClick = onResetSession,
                            modifier = Modifier.testTag("room_new_session_btn")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "New room scan")
                        }
                        IconButton(
                            onClick = onOpenDebugConsole,
                            modifier = Modifier.testTag("room_debug_btn")
                        ) {
                            Icon(Icons.Default.Terminal, contentDescription = "Debug console")
                        }
                    }
                }
            }

            // Coverage & Quality Guard Pill
            Surface(
                color = Color(0xCC111822),
                shape = MaterialTheme.shapes.small
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val ok = uiState.coverageReport.hasSufficientOverlap
                            Icon(
                                imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.Warning,
                                contentDescription = null,
                                tint = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "2-View Green: ${uiState.coverageReport.verifiedTwoViewCells}/24 · Amber: ${uiState.coverageReport.singleViewCells}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            text = "Sharp ${uiState.liveQuality.sharpnessScore.toInt()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (uiState.liveQuality.isBlurry) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { uiState.coverageReport.coverageFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp),
                        color = MaterialTheme.colorScheme.secondary,
                        trackColor = Color(0xFF263344)
                    )
                    val warn = uiState.liveQuality.warningMessage ?: uiState.statusBanner
                    if (!warn.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = warn,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (uiState.liveQuality.isBlurry || uiState.liveQuality.isPoorLighting)
                                MaterialTheme.colorScheme.tertiary
                            else MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // Bottom Capture Dock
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
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = mode == CaptureMode.PHOTO,
                        onClick = { onSetCaptureMode(CaptureMode.PHOTO) },
                        label = { Text("Photo") },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("mode_photo_chip")
                    )
                    FilterChip(
                        selected = mode == CaptureMode.HYBRID,
                        onClick = { onSetCaptureMode(CaptureMode.HYBRID) },
                        label = { Text("Hybrid Video+Photo") },
                        modifier = Modifier
                            .weight(1.4f)
                            .testTag("mode_hybrid_chip")
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (mode == CaptureMode.PHOTO) {
                        Button(
                            onClick = { cameraCaptureFn?.invoke() ?: onCapturePhoto(null) },
                            modifier = Modifier
                                .weight(1.3f)
                                .height(48.dp)
                                .testTag("room_capture_button")
                        ) {
                            Icon(Icons.Default.Camera, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Capture")
                        }
                    } else {
                        Button(
                            onClick = onToggleHybridBurst,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (uiState.isHybridStreaming) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier
                                .weight(1.3f)
                                .height(48.dp)
                                .testTag("room_hybrid_burst_button")
                        ) {
                            Icon(
                                if (uiState.isHybridStreaming) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (uiState.isHybridStreaming) "Stop Hybrid" else "Hybrid Sweep")
                        }
                    }

                    FilledTonalButton(
                        onClick = onGuidedSweep,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("room_auto_sweep_button")
                    ) {
                        Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Quick 10×", maxLines = 1)
                    }

                    FilledTonalButton(
                        onClick = onOpenViewer,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("room_to_viewer_button")
                    ) {
                        Icon(Icons.Default.ViewInAr, contentDescription = "Open Viewer & Build 3D Room")
                    }
                }
            }
        }
    }
}
