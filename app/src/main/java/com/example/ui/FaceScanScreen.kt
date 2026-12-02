package com.example.ui

import android.graphics.Bitmap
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.exporters.CanonicalMesh
import com.example.model.FaceBlendshapes
import com.example.model.FaceLandmarkSample
import com.example.model.ViewportRenderMode
import com.example.viewmodel.ScannerUiState
import com.example.ui.components.CameraScannerView
import com.example.ui.components.Viewport3D

@Composable
fun FaceScanScreen(
    uiState: ScannerUiState,
    blendshapes: FaceBlendshapes,
    landmarkSample: FaceLandmarkSample?,
    riggedMesh: CanonicalMesh?,
    onLumaFrame: (ByteArray, Int, Int, Int) -> Unit,
    onAnalysisBitmap: (Bitmap) -> Unit,
    onInspectFaceInViewer: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header + Honest MediaPipe Measurement Disclosure
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = MaterialTheme.shapes.medium
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Face · وش (MediaPipe)",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = if (landmarkSample?.isMediaPipeMeasured == true)
                            "${landmarkSample.landmarkCount} landmarks"
                        else
                            "Searching…",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (landmarkSample?.isMediaPipeMeasured == true)
                            MaterialTheme.colorScheme.secondary
                        else
                            MaterialTheme.colorScheme.tertiary
                    )
                }
                Text(
                    text = landmarkSample?.statusText ?: "Awaiting face in front camera",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Measured via MediaPipe Face Landmarker: normalized unit-face coordinates & blendshapes (not metric mm scale).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Front Camera + Measured Landmarks Overlay alongside Live MediaPipe Landmark Mesh
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(240.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(240.dp)
            ) {
                CameraScannerView(
                    useFrontCamera = true,
                    modifier = Modifier.fillMaxSize(),
                    onLumaFrame = onLumaFrame,
                    onAnalysisBitmap = onAnalysisBitmap
                ) {
                    val meas = uiState.lastFaceMeasurement
                    if (meas != null && landmarkSample?.isMediaPipeMeasured == true) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            // Draw measured normalized MediaPipe landmarks directly in normalized [0..1] image coords
                            for (i in meas.landmarks.indices step 3) {
                                val lm = meas.landmarks[i]
                                drawCircle(
                                    color = Color(0xFF34D399).copy(alpha = 0.72f),
                                    radius = 2.dp.toPx(),
                                    center = Offset(lm.x * size.width, lm.y * size.height)
                                )
                            }
                            // Highlight nose tip / inner eye anchors
                            val anchorIdx = intArrayOf(168, 133, 362, 127, 356, 4)
                            for (idx in anchorIdx) {
                                val lm = meas.landmarks.getOrNull(idx) ?: continue
                                drawCircle(
                                    color = Color(0xFF22D3EE),
                                    radius = 4.dp.toPx(),
                                    center = Offset(lm.x * size.width, lm.y * size.height)
                                )
                            }
                        }
                    }
                }
            }

            Viewport3D(
                mesh = riggedMesh,
                renderMode = ViewportRenderMode.SHADED,
                sculptBrushActive = false,
                modifier = Modifier
                    .weight(1f)
                    .height(240.dp)
            )
        }

        Button(
            onClick = onInspectFaceInViewer,
            enabled = landmarkSample?.isMediaPipeMeasured == true,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("inspect_face_mesh_button")
        ) {
            Icon(Icons.Default.ViewInAr, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Open Measured Landmark Mesh in Viewer")
        }

        // Measured Head Pose & Read-Only Blendshapes
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = MaterialTheme.shapes.medium
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Measured Head Transform & Blendshapes",
                    style = MaterialTheme.typography.titleSmall
                )
                landmarkSample?.let { s ->
                    Text(
                        text = "Head YPR: yaw=${"%.1f".format(s.normalizedHeadYawDeg)}° · pitch=${"%.1f".format(s.normalizedHeadPitchDeg)}° · roll=${"%.1f".format(s.normalizedHeadRollDeg)}°",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                MeasuredBlendshapeBar("Jaw Open", blendshapes.jawOpen)
                MeasuredBlendshapeBar("Smile (Avg)", (blendshapes.mouthSmileLeft + blendshapes.mouthSmileRight) * 0.5f)
                MeasuredBlendshapeBar("Brow Inner Up", blendshapes.browInnerUp)
                MeasuredBlendshapeBar("Eye Blink (Avg)", (blendshapes.eyeBlinkLeft + blendshapes.eyeBlinkRight) * 0.5f)
                MeasuredBlendshapeBar("Cheek Squint", blendshapes.cheekSquint)
                MeasuredBlendshapeBar("Mouth Pucker", blendshapes.mouthPucker)
            }
        }
    }
}

@Composable
private fun MeasuredBlendshapeBar(label: String, value: Float) {
    val clamped = value.coerceIn(0f, 1f)
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodySmall)
            Text(
                "${(clamped * 100).toInt()}%",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Spacer(Modifier.height(2.dp))
        LinearProgressIndicator(
            progress = { clamped },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
        )
    }
}
