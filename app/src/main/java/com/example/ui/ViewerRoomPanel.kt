package com.example.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Construction
import androidx.compose.material.icons.filled.CropFree
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Grain
import androidx.compose.material.icons.filled.NorthEast
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.model.ExportFormat
import com.example.model.ScanSession
import com.example.model.ViewportRenderMode
import com.example.reconstruction.PipelineProgress
import com.example.ui.components.Viewport3D
import com.example.viewmodel.ScannerUiState

/**
 * Viewer (`عارض`) Tab:
 * - Load auto-saved capture sessions from disk
 * - Trigger "Build 3D Room" with 6-stage progress bar, Cancel Build, & low-RAM fallback
 * - Show explicit Depth Source & post-build Quality Chip (frames used, coverage %, holes filled)
 * - Export to GLB, OBJ, PLY, STL
 */
@Composable
fun ViewerRoomPanel(
    uiState: ScannerUiState,
    progress: PipelineProgress,
    onSelectSession: (ScanSession) -> Unit,
    onDeleteSession: (String) -> Unit,
    onBuild3DRoom: () -> Unit,
    onCancelBuild: () -> Unit,
    onSetRenderMode: (ViewportRenderMode) -> Unit,
    onToggleAiSmoothWall: () -> Unit,
    onToggleSculptBrush: () -> Unit,
    onToggleDebugPointCloud: () -> Unit,
    onToggleDebugNormals: () -> Unit,
    onToggleDebugBoundsAxes: () -> Unit,
    onSculptTap: (Float, Float) -> Unit,
    onExport: (ExportFormat) -> Unit,
    onShareExport: () -> Unit,
    onOpenDebugConsole: () -> Unit,
    modifier: Modifier = Modifier
) {
    val active = uiState.activeSession

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header & Saved Session Picker
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Viewer · عارض", style = MaterialTheme.typography.headlineSmall)
                Text(
                    text = active?.let { "${it.title} · ${it.frames.size} ARCore keyframes" } ?: "No active session",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "Depth source: ${uiState.depthSourceLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            IconButton(
                onClick = onOpenDebugConsole,
                modifier = Modifier.testTag("viewer_debug_btn")
            ) {
                Icon(Icons.Default.Terminal, contentDescription = "Open mobile debug console")
            }
        }

        if (uiState.savedSessions.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                uiState.savedSessions.forEach { session ->
                    val isSelected = session.sessionId == active?.sessionId
                    FilterChip(
                        selected = isSelected,
                        onClick = { onSelectSession(session) },
                        label = {
                            Text("${session.scanType.labelEn} (${session.frames.size})")
                        },
                        trailingIcon = if (uiState.savedSessions.size > 1) {
                            {
                                IconButton(
                                    onClick = { onDeleteSession(session.sessionId) },
                                    modifier = Modifier.size(20.dp)
                                ) {
                                    Icon(
                                        Icons.Default.DeleteOutline,
                                        contentDescription = "Delete session",
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                        } else null
                    )
                }
            }
        }

        // Interactive 3D Viewport
        Viewport3D(
            mesh = uiState.activeMesh,
            renderMode = uiState.renderMode,
            sculptBrushActive = uiState.sculptBrushActive,
            pointCloud = uiState.activePointCloud,
            showPointCloud = uiState.debugShowPointCloud,
            showNormals = uiState.debugShowNormals,
            showBoundsAxes = uiState.debugShowBoundsAxes,
            onSculptTap = onSculptTap,
            modifier = Modifier
                .fillMaxWidth()
                .height(275.dp)
        )

        // Render Modes + Sculpt Preview + Smooth-Wall Depth Filter
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ViewportRenderMode.entries.forEach { mode ->
                FilterChip(
                    selected = uiState.renderMode == mode && !uiState.debugShowPointCloud,
                    onClick = { onSetRenderMode(mode) },
                    label = { Text(mode.label) },
                    modifier = Modifier.testTag("render_mode_${mode.name.lowercase()}")
                )
            }
        }

        // Interactive Debug Viewport Overlays: Raw Point Cloud vs Mesh, Normal Vectors, Bounding Box & XYZ Scale
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = uiState.debugShowPointCloud,
                onClick = onToggleDebugPointCloud,
                leadingIcon = { Icon(Icons.Default.Grain, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text(if (uiState.debugShowPointCloud) "Point Cloud" else "Point Cloud / Mesh") },
                modifier = Modifier.testTag("debug_point_cloud_chip")
            )
            FilterChip(
                selected = uiState.debugShowNormals,
                onClick = onToggleDebugNormals,
                leadingIcon = { Icon(Icons.Default.NorthEast, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text("Normals") },
                modifier = Modifier.testTag("debug_normals_chip")
            )
            FilterChip(
                selected = uiState.debugShowBoundsAxes,
                onClick = onToggleDebugBoundsAxes,
                leadingIcon = { Icon(Icons.Default.CropFree, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text("Bounds & XYZ") },
                modifier = Modifier.testTag("debug_bounds_axes_chip")
            )
            FilterChip(
                selected = uiState.sculptBrushActive,
                onClick = onToggleSculptBrush,
                leadingIcon = { Icon(Icons.Default.Brush, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text("Sculpt Poke") },
                modifier = Modifier.testTag("sculpt_brush_chip")
            )
            FilterChip(
                selected = uiState.aiSmoothWallBoost,
                onClick = onToggleAiSmoothWall,
                label = { Text("Smooth-Wall Filter") },
                modifier = Modifier.testTag("ai_smooth_wall_chip")
            )
        }

        // Primary "Build 3D Room" Action & 6-Stage Pipeline Progress
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = MaterialTheme.shapes.medium
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onBuild3DRoom,
                        enabled = !progress.isRunning,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("build_3d_room_button")
                    ) {
                        Icon(Icons.Default.Construction, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Build 3D Room")
                    }

                    if (progress.isRunning) {
                        OutlinedButton(
                            onClick = onCancelBuild,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier
                                .height(50.dp)
                                .testTag("cancel_build_button")
                        ) {
                            Icon(Icons.Default.Cancel, contentDescription = "Cancel")
                        }
                    }
                }

                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Stage ${progress.stage.stepIndex}/6 · ${progress.stage.label}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (progress.isLowRamFallback) {
                        Text(
                            text = "Low-RAM Safe Mode",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }
                Text(
                    text = progress.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Build Quality Chip & Honest Structural Telemetry
        val stats = active?.lastBuiltMeshStats
        val objBounds = uiState.detectedObjectBounds
        val integrity = uiState.meshIntegrity
        if (stats != null || objBounds != null || integrity != null) {
            val isArCoreScaled = stats != null && stats.framesUsed > 0 && stats.depthSource == "AI depth + ARCore scale"
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.medium
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = objBounds?.label ?: if (isArCoreScaled) "ARCore-Scaled 3D Mesh" else "Reconstructed 3D Mesh",
                            style = MaterialTheme.typography.titleSmall
                        )
                    }

                    if (stats != null) {
                        // Post-build Quality Chip showing exact build telemetry
                        AssistChip(
                            onClick = {},
                            label = {
                                Text(
                                    text = "Quality: ${stats.framesUsed} frames · ${stats.coveragePercent}% coverage · ${stats.holesFilled} holes filled",
                                    style = MaterialTheme.typography.labelMedium
                                )
                            },
                            modifier = Modifier.testTag("build_quality_chip")
                        )

                        Text(
                            text = if (isArCoreScaled) {
                                "ARCore-scaled extents: ${"%.2f".format(stats.widthMeters)}m (W) × ${"%.2f".format(stats.heightMeters)}m (H) × ${"%.2f".format(stats.depthMeters)}m (D)"
                            } else {
                                "Bounds: ${"%.2f".format(stats.widthMeters)} × ${"%.2f".format(stats.heightMeters)} × ${"%.2f".format(stats.depthMeters)}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )

                        Text(
                            text = "Floor Y=0: ${if (stats.floorAlignedAtYZero) "Locked" else "Offset"} · " +
                                "Walls: ${stats.detectedWallPlanes} planes · " +
                                "Normals: ${(stats.normalConsistencyRatio * 100).toInt()}% · " +
                                "${stats.vertexCount}v / ${stats.triangleCount}t (${stats.buildDurationMs}ms)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (integrity != null) {
                        Text(
                            text = "${integrity.vertexCount} verts · ${integrity.triangleCount} tris · Normals ${(integrity.consistentNormalRatio * 100).toInt()}% valid (normalized coordinates)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Multi-Format Export Row (GLB, OBJ, PLY, STL)
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = MaterialTheme.shapes.medium
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val hasArScale = stats != null && stats.framesUsed > 0
                Text(
                    text = if (hasArScale) "Export 3D Mesh (ARCore Meters, Y-Up)" else "Export 3D Mesh",
                    style = MaterialTheme.typography.titleSmall
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ExportFormat.entries.forEach { fmt ->
                        FilledTonalButton(
                            onClick = { onExport(fmt) },
                            enabled = uiState.activeMesh != null,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("export_${fmt.extension}_button")
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(fmt.label, maxLines = 1)
                        }
                    }
                }

                uiState.lastExportMessage?.let { msg ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = onShareExport,
                            modifier = Modifier.testTag("share_export_button")
                        ) {
                            Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Share")
                        }
                    }
                }
            }
        }
    }
}
