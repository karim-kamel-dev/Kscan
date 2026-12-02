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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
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
import com.example.model.CameraPose
import com.example.model.FaceBlendshapes
import com.example.model.FaceLandmarkSample
import com.example.model.ViewportRenderMode
import com.example.ui.components.CameraScannerView
import com.example.ui.components.Viewport3D

@Composable
fun FaceScanScreen(
    pose: CameraPose,
    blendshapes: FaceBlendshapes,
    landmarkSample: FaceLandmarkSample?,
    riggedMesh: CanonicalMesh?,
    onLumaFrame: (ByteArray, Int, Int, Int) -> Unit,
    onUpdateBlendshapes: (FaceBlendshapes) -> Unit,
    onCaptureExpression: () -> Unit,
    onGenerateCharacterFromPhotos: (List<Uri>) -> Unit,
    modifier: Modifier = Modifier
) {
    val charPhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 2)
    ) { uris ->
        if (uris.isNotEmpty()) onGenerateCharacterFromPhotos(uris)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header + Pose-Normalized Rig Status
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = MaterialTheme.shapes.medium
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Face · وش (Expression Rig)",
                        style = MaterialTheme.typography.titleLarge
                    )
                    landmarkSample?.let {
                        Text(
                            text = "Rig Quality ${(it.expressionQualityScore * 100).toInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Cyan = Fixed Rigid Skull Anchors · Emerald = Normalized Movable Expression Regions",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Top Half: Front Camera + Landmark Isolation Overlay alongside Live 3D Rigged Character Head
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(230.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(230.dp)
            ) {
                CameraScannerView(
                    useFrontCamera = true,
                    pose = pose,
                    modifier = Modifier.fillMaxSize(),
                    onLumaFrame = onLumaFrame
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val cx = size.width * 0.5f
                        val cy = size.height * 0.5f
                        val scale = size.width * 3.1f
                        landmarkSample?.fixedAnchors?.forEach { p ->
                            drawCircle(
                                color = Color(0xFF22D3EE),
                                radius = 5.dp.toPx(),
                                center = Offset(cx + p.x * scale, cy - (p.y - 0.12f) * scale)
                            )
                        }
                        landmarkSample?.movablePoints?.forEach { p ->
                            drawCircle(
                                color = Color(0xFF34D399),
                                radius = 5.dp.toPx(),
                                center = Offset(cx + p.x * scale, cy - (p.y - 0.12f) * scale)
                            )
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
                    .height(230.dp)
            )
        }

        // Expression Presets & Capture Actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onCaptureExpression,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("capture_face_expression_btn")
            ) {
                Icon(Icons.Default.Face, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Capture Rig")
            }

            FilledTonalButton(
                onClick = {
                    charPhotoPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                },
                modifier = Modifier
                    .weight(1.1f)
                    .height(48.dp)
                    .testTag("photo_character_proto_btn")
            ) {
                Icon(Icons.Default.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("1–2 Photo Char", maxLines = 1)
            }
        }

        // Quick Expression Presets
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = blendshapes == FaceBlendshapes(),
                onClick = { onUpdateBlendshapes(FaceBlendshapes()) },
                label = { Text("Neutral") },
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = blendshapes.mouthSmileLeft > 0.6f,
                onClick = {
                    onUpdateBlendshapes(
                        FaceBlendshapes(
                            mouthSmileLeft = 0.85f,
                            mouthSmileRight = 0.85f,
                            cheekSquint = 0.55f,
                            browInnerUp = 0.25f
                        )
                    )
                },
                label = { Text("Smile") },
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = blendshapes.jawOpen > 0.6f,
                onClick = {
                    onUpdateBlendshapes(
                        FaceBlendshapes(
                            jawOpen = 0.85f,
                            browInnerUp = 0.80f
                        )
                    )
                },
                label = { Text("Surprise") },
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = blendshapes.eyeBlinkLeft > 0.7f && blendshapes.eyeBlinkRight < 0.2f,
                onClick = {
                    onUpdateBlendshapes(
                        FaceBlendshapes(
                            eyeBlinkLeft = 0.95f,
                            mouthSmileLeft = 0.65f,
                            mouthSmileRight = 0.35f,
                            cheekSquint = 0.45f
                        )
                    )
                },
                label = { Text("Wink") },
                modifier = Modifier.weight(1f)
            )
        }

        // Fine Blendshape Sliders
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = MaterialTheme.shapes.medium
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                BlendshapeSlider("Jaw Open", blendshapes.jawOpen) {
                    onUpdateBlendshapes(blendshapes.copy(jawOpen = it))
                }
                BlendshapeSlider("Mouth Smile (Sym)", blendshapes.mouthSmileLeft) {
                    onUpdateBlendshapes(blendshapes.copy(mouthSmileLeft = it, mouthSmileRight = it))
                }
                BlendshapeSlider("Brow Inner Up", blendshapes.browInnerUp) {
                    onUpdateBlendshapes(blendshapes.copy(browInnerUp = it))
                }
                BlendshapeSlider("Eye Blink (L/R)", blendshapes.eyeBlinkLeft) {
                    onUpdateBlendshapes(blendshapes.copy(eyeBlinkLeft = it, eyeBlinkRight = it))
                }
                BlendshapeSlider("Mouth Pucker", blendshapes.mouthPucker) {
                    onUpdateBlendshapes(blendshapes.copy(mouthPucker = it))
                }
            }
        }
    }
}

@Composable
private fun BlendshapeSlider(label: String, value: Float, onValueChange: (Float) -> Unit) {
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodySmall)
            Text("${(value * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = 0f..1f
        )
    }
}
