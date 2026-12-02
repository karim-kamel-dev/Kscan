package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.exporters.CanonicalMesh
import com.example.exporters.MeshBounds
import com.example.model.Vec3
import com.example.model.ViewportRenderMode
import com.example.model.blueOf
import com.example.model.greenOf
import com.example.model.redOf
import com.example.reconstruction.FusedPoint
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Interactive 3D Viewport rendered natively in Jetpack Compose Canvas.
 * Supports orbit rotation, pinch zoom, metric floor grid (Y=0), bounding dimensions,
 * Wireframe/Shaded/Sculpt-Clay/Depth/Studio shading, fast sculpt-style touch poking,
 * and interactive Debug overlays (Raw Point Cloud vs Mesh, Normal Vectors, Bounding Box & XYZ Scale Axes).
 */
@Composable
fun Viewport3D(
    mesh: CanonicalMesh?,
    renderMode: ViewportRenderMode,
    sculptBrushActive: Boolean,
    modifier: Modifier = Modifier,
    pointCloud: List<FusedPoint> = emptyList(),
    showPointCloud: Boolean = false,
    showNormals: Boolean = false,
    showBoundsAxes: Boolean = false,
    onSculptTap: (Float, Float) -> Unit = { _, _ -> }
) {
    var yawDeg by remember { mutableFloatStateOf(32f) }
    var pitchDeg by remember { mutableFloatStateOf(22f) }
    var zoom by remember { mutableFloatStateOf(1.0f) }

    val textMeasurer = rememberTextMeasurer()
    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary
    val bgTop = Color(0xFF0A1017)
    val bgBottom = Color(0xFF131D2A)

    val effectiveBounds = remember(mesh, pointCloud) {
        when {
            mesh != null && mesh.vertexCount > 0 -> mesh.computeBounds()
            pointCloud.isNotEmpty() -> {
                var minX = Float.POSITIVE_INFINITY
                var minY = Float.POSITIVE_INFINITY
                var minZ = Float.POSITIVE_INFINITY
                var maxX = Float.NEGATIVE_INFINITY
                var maxY = Float.NEGATIVE_INFINITY
                var maxZ = Float.NEGATIVE_INFINITY
                for (pt in pointCloud) {
                    val p = pt.position
                    minX = min(minX, p.x); minY = min(minY, p.y); minZ = min(minZ, p.z)
                    maxX = max(maxX, p.x); maxY = max(maxY, p.y); maxZ = max(maxZ, p.z)
                }
                MeshBounds(minX, minY, minZ, maxX, maxY, maxZ)
            }
            else -> null
        }
    }

    Box(
        modifier = modifier
            .background(Brush.verticalGradient(listOf(bgTop, bgBottom)))
            .testTag("viewport_3d")
            .pointerInput(sculptBrushActive) {
                if (sculptBrushActive) {
                    detectTapGestures { offset ->
                        val nx = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val ny = (offset.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onSculptTap(nx, ny)
                    }
                } else {
                    detectTransformGestures { _, pan, gestureZoom, _ ->
                        yawDeg = (yawDeg + pan.x * 0.45f) % 360f
                        pitchDeg = (pitchDeg + pan.y * 0.35f).coerceIn(-75f, 80f)
                        zoom = (zoom * gestureZoom).coerceIn(0.45f, 2.8f)
                    }
                }
            }
            .pointerInput(sculptBrushActive) {
                if (!sculptBrushActive) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        yawDeg = (yawDeg + dragAmount.x * 0.45f) % 360f
                        pitchDeg = (pitchDeg + dragAmount.y * 0.35f).coerceIn(-75f, 80f)
                    }
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width * 0.5f
            val cy = size.height * 0.54f

            val bounds = effectiveBounds
            val center = bounds?.center ?: Vec3(0f, 0.8f, 0f)
            val span = if (bounds != null) {
                max(0.25f, max(bounds.widthMeters, max(bounds.heightMeters, bounds.depthMeters)))
            } else 2.5f
            val scale = (min(size.width, size.height) * 0.62f / span) * zoom

            val yawR = Math.toRadians(yawDeg.toDouble()).toFloat()
            val pitchR = Math.toRadians(pitchDeg.toDouble()).toFloat()
            val cosY = cos(yawR); val sinY = sin(yawR)
            val cosP = cos(pitchR); val sinP = sin(pitchR)

            fun project(p: Vec3): Triple<Float, Float, Float> {
                val tx = p.x - center.x
                val ty = p.y - center.y
                val tz = p.z - center.z
                val rx = tx * cosY + tz * sinY
                val rz1 = -tx * sinY + tz * cosY
                val ry = ty * cosP - rz1 * sinP
                val rz = ty * sinP + rz1 * cosP
                val perspective = 1f / (1f + (rz / (span * 3.8f)).coerceIn(-0.45f, 2.5f))
                val sx = cx + rx * scale * perspective
                val sy = cy - ry * scale * perspective
                return Triple(sx, sy, rz)
            }

            // Draw metric ground grid at Y = 0
            val gridHalf = max(1.5f, (span * 0.7f))
            val gridLines = 6
            for (i in -gridLines..gridLines) {
                val t = (i.toFloat() / gridLines) * gridHalf
                val a1 = project(Vec3(t, 0f, -gridHalf))
                val a2 = project(Vec3(t, 0f, gridHalf))
                drawLine(
                    color = primaryColor.copy(alpha = if (i == 0) 0.34f else 0.14f),
                    start = Offset(a1.first, a1.second),
                    end = Offset(a2.first, a2.second),
                    strokeWidth = if (i == 0) 2f else 1f
                )
                val b1 = project(Vec3(-gridHalf, 0f, t))
                val b2 = project(Vec3(gridHalf, 0f, t))
                drawLine(
                    color = secondaryColor.copy(alpha = if (i == 0) 0.34f else 0.14f),
                    start = Offset(b1.first, b1.second),
                    end = Offset(b2.first, b2.second),
                    strokeWidth = if (i == 0) 2f else 1f
                )
            }

            // 1. Raw Point Cloud mode OR Generated Mesh mode
            if (showPointCloud) {
                data class PtDraw(val sx: Float, val sy: Float, val depth: Float, val radius: Float, val color: Color)
                val drawList = ArrayList<PtDraw>(4096)
                if (pointCloud.isNotEmpty()) {
                    val step = max(1, pointCloud.size / 4200)
                    for (i in pointCloud.indices step step) {
                        val pt = pointCloud[i]
                        val proj = project(pt.position)
                        val persp = 1f / (1f + (proj.third / (span * 3.8f)).coerceIn(-0.45f, 2.5f))
                        val col = Color(
                            red = redOf(pt.color) / 255f,
                            green = greenOf(pt.color) / 255f,
                            blue = blueOf(pt.color) / 255f
                        )
                        drawList.add(PtDraw(proj.first, proj.second, proj.third, (2.4f * persp).coerceIn(1.5f, 4.5f), col))
                    }
                } else if (mesh != null && mesh.vertexCount > 0) {
                    val step = max(1, mesh.vertexCount / 4200)
                    for (v in 0 until mesh.vertexCount step step) {
                        val proj = project(Vec3(mesh.positions[v * 3], mesh.positions[v * 3 + 1], mesh.positions[v * 3 + 2]))
                        val persp = 1f / (1f + (proj.third / (span * 3.8f)).coerceIn(-0.45f, 2.5f))
                        val col = Color(
                            red = mesh.colors[v * 3].coerceIn(0f, 1f),
                            green = mesh.colors[v * 3 + 1].coerceIn(0f, 1f),
                            blue = mesh.colors[v * 3 + 2].coerceIn(0f, 1f)
                        )
                        drawList.add(PtDraw(proj.first, proj.second, proj.third, (2.4f * persp).coerceIn(1.5f, 4.5f), col))
                    }
                }
                drawList.sortByDescending { it.depth }
                for (pt in drawList) {
                    drawCircle(color = pt.color, radius = pt.radius, center = Offset(pt.sx, pt.sy))
                }
            } else if (mesh != null && mesh.triangleCount > 0) {
                data class TriDraw(
                    val x0: Float, val y0: Float,
                    val x1: Float, val y1: Float,
                    val x2: Float, val y2: Float,
                    val depth: Float,
                    val fill: Color
                )

                val triCount = mesh.triangleCount
                val step = max(1, triCount / 3600)
                val projectedTris = ArrayList<TriDraw>(triCount / step + 1)

                val lightDir = Vec3(0.45f, 0.82f, 0.35f).normalized()
                val rimDir = Vec3(-0.6f, 0.4f, -0.7f).normalized()

                val projX = FloatArray(mesh.vertexCount)
                val projY = FloatArray(mesh.vertexCount)
                val projZ = FloatArray(mesh.vertexCount)
                for (v in 0 until mesh.vertexCount) {
                    val p = project(Vec3(mesh.positions[v * 3], mesh.positions[v * 3 + 1], mesh.positions[v * 3 + 2]))
                    projX[v] = p.first
                    projY[v] = p.second
                    projZ[v] = p.third
                }

                for (t in 0 until triCount step step) {
                    val i0 = mesh.indices[t * 3]
                    val i1 = mesh.indices[t * 3 + 1]
                    val i2 = mesh.indices[t * 3 + 2]
                    if (i0 !in 0 until mesh.vertexCount || i1 !in 0 until mesh.vertexCount || i2 !in 0 until mesh.vertexCount) continue

                    val avgDepth = (projZ[i0] + projZ[i1] + projZ[i2]) / 3f

                    val nx = (mesh.normals[i0 * 3] + mesh.normals[i1 * 3] + mesh.normals[i2 * 3]) / 3f
                    val ny = (mesh.normals[i0 * 3 + 1] + mesh.normals[i1 * 3 + 1] + mesh.normals[i2 * 3 + 1]) / 3f
                    val nz = (mesh.normals[i0 * 3 + 2] + mesh.normals[i1 * 3 + 2] + mesh.normals[i2 * 3 + 2]) / 3f
                    val nVec = Vec3(nx, ny, nz).normalized()
                    val ndotl = max(0.18f, nVec.dot(lightDir) * 0.72f + 0.32f)
                    val rim = max(0f, nVec.dot(rimDir)) * 0.25f

                    val rBase = (mesh.colors[i0 * 3] + mesh.colors[i1 * 3] + mesh.colors[i2 * 3]) / 3f
                    val gBase = (mesh.colors[i0 * 3 + 1] + mesh.colors[i1 * 3 + 1] + mesh.colors[i2 * 3 + 1]) / 3f
                    val bBase = (mesh.colors[i0 * 3 + 2] + mesh.colors[i1 * 3 + 2] + mesh.colors[i2 * 3 + 2]) / 3f

                    val fillColor = when (renderMode) {
                        ViewportRenderMode.SHADED -> Color(
                            red = (rBase * ndotl).coerceIn(0f, 1f),
                            green = (gBase * ndotl).coerceIn(0f, 1f),
                            blue = (bBase * ndotl).coerceIn(0f, 1f)
                        )
                        ViewportRenderMode.WIREFRAME -> Color(0xFF142230).copy(alpha = 0.35f)
                        ViewportRenderMode.SCULPT_CLAY -> {
                            val clay = (ndotl * 0.9f + rim * 0.2f).coerceIn(0.15f, 1f)
                            Color(
                                red = (0.76f * clay).coerceIn(0f, 1f),
                                green = (0.44f * clay).coerceIn(0f, 1f),
                                blue = (0.34f * clay).coerceIn(0f, 1f)
                            )
                        }
                        ViewportRenderMode.DEPTH_HEAT -> {
                            val dNorm = ((avgDepth + span) / (2f * span)).coerceIn(0f, 1f)
                            Color(
                                red = (1f - dNorm).coerceIn(0.1f, 1f),
                                green = (0.45f + 0.45f * sin(dNorm * 3.14f)).coerceIn(0.1f, 1f),
                                blue = dNorm.coerceIn(0.2f, 1f)
                            )
                        }
                        ViewportRenderMode.STUDIO -> {
                            val skyBounce = max(0f, nVec.y) * 0.16f
                            val spec = max(0f, nVec.dot(lightDir)).toDouble().pow(10.0).toFloat() * 0.28f
                            Color(
                                red = (rBase * ndotl + spec + rim * 0.25f).coerceIn(0f, 1f),
                                green = (gBase * ndotl + spec + skyBounce * 0.7f).coerceIn(0f, 1f),
                                blue = (bBase * ndotl + spec + skyBounce + rim * 0.4f).coerceIn(0f, 1f)
                            )
                        }
                    }

                    projectedTris.add(
                        TriDraw(
                            projX[i0], projY[i0],
                            projX[i1], projY[i1],
                            projX[i2], projY[i2],
                            avgDepth,
                            fillColor
                        )
                    )
                }

                projectedTris.sortByDescending { it.depth }

                val path = Path()
                for (tri in projectedTris) {
                    path.reset()
                    path.moveTo(tri.x0, tri.y0)
                    path.lineTo(tri.x1, tri.y1)
                    path.lineTo(tri.x2, tri.y2)
                    path.close()
                    drawPath(path = path, color = tri.fill)
                    if (renderMode == ViewportRenderMode.WIREFRAME) {
                        drawPath(
                            path = path,
                            color = primaryColor.copy(alpha = 0.75f),
                            style = Stroke(width = 1.2f)
                        )
                    }
                }
            }

            // 2. Normal Vectors Visualizer (short cyan stems pointing outward along geometric CCW face normals)
            if (showNormals && mesh != null && mesh.triangleCount > 0) {
                val triCount = mesh.triangleCount
                val normalStep = max(1, triCount / 420)
                val rayLen = (span * 0.085f).coerceIn(0.03f, 0.22f)
                val stemColor = Color(0xFF00E5FF)
                for (t in 0 until triCount step normalStep) {
                    val i0 = mesh.indices[t * 3]
                    val i1 = mesh.indices[t * 3 + 1]
                    val i2 = mesh.indices[t * 3 + 2]
                    if (i0 !in 0 until mesh.vertexCount || i1 !in 0 until mesh.vertexCount || i2 !in 0 until mesh.vertexCount) continue
                    val p0 = Vec3(mesh.positions[i0 * 3], mesh.positions[i0 * 3 + 1], mesh.positions[i0 * 3 + 2])
                    val p1 = Vec3(mesh.positions[i1 * 3], mesh.positions[i1 * 3 + 1], mesh.positions[i1 * 3 + 2])
                    val p2 = Vec3(mesh.positions[i2 * 3], mesh.positions[i2 * 3 + 1], mesh.positions[i2 * 3 + 2])
                    val faceN = (p1 - p0).cross(p2 - p0).normalized()
                    if (faceN.length() < 0.1f) continue
                    val centroid = (p0 + p1 + p2) * (1f / 3f)
                    val tip = centroid + faceN * rayLen
                    val a = project(centroid)
                    val b = project(tip)
                    drawLine(
                        color = stemColor.copy(alpha = 0.85f),
                        start = Offset(a.first, a.second),
                        end = Offset(b.first, b.second),
                        strokeWidth = 1.6f
                    )
                    drawCircle(
                        color = Color.White.copy(alpha = 0.9f),
                        radius = 2f,
                        center = Offset(b.first, b.second)
                    )
                }
            }

            // 3. Bounding Box & Scale Axis (X, Y, Z meters)
            if (showBoundsAxes && bounds != null) {
                val corners = arrayOf(
                    Vec3(bounds.minX, bounds.minY, bounds.minZ), // 0: min corner
                    Vec3(bounds.maxX, bounds.minY, bounds.minZ), // 1: +X
                    Vec3(bounds.maxX, bounds.maxY, bounds.minZ), // 2: +X +Y
                    Vec3(bounds.minX, bounds.maxY, bounds.minZ), // 3: +Y
                    Vec3(bounds.minX, bounds.minY, bounds.maxZ), // 4: +Z
                    Vec3(bounds.maxX, bounds.minY, bounds.maxZ), // 5: +X +Z
                    Vec3(bounds.maxX, bounds.maxY, bounds.maxZ), // 6: max corner
                    Vec3(bounds.minX, bounds.maxY, bounds.maxZ)  // 7: +Y +Z
                )
                val projC = corners.map { project(it) }
                val edges = arrayOf(
                    0 to 1, 1 to 2, 2 to 3, 3 to 0,
                    4 to 5, 5 to 6, 6 to 7, 7 to 4,
                    0 to 4, 1 to 5, 2 to 6, 3 to 7
                )
                val boxColor = Color(0xFFFFCA28).copy(alpha = 0.85f)
                for ((a, b) in edges) {
                    drawLine(
                        color = boxColor,
                        start = Offset(projC[a].first, projC[a].second),
                        end = Offset(projC[b].first, projC[b].second),
                        strokeWidth = 1.8f
                    )
                }

                // RGB Scale Axes anchored at corners[0] = (minX, minY, minZ)
                val origin = projC[0]
                val axisTips = listOf(
                    Triple(projC[1], Color(0xFFFF5252), "X ${"%.2f".format(bounds.widthMeters)}m"),
                    Triple(projC[3], Color(0xFF69F0AE), "Y ${"%.2f".format(bounds.heightMeters)}m"),
                    Triple(projC[4], Color(0xFF448AFF), "Z ${"%.2f".format(bounds.depthMeters)}m")
                )
                for ((tipProj, axisColor, label) in axisTips) {
                    drawLine(
                        color = axisColor,
                        start = Offset(origin.first, origin.second),
                        end = Offset(tipProj.first, tipProj.second),
                        strokeWidth = 3.5f
                    )
                    drawCircle(
                        color = axisColor,
                        radius = 4f,
                        center = Offset(tipProj.first, tipProj.second)
                    )
                    val measured = textMeasurer.measure(
                        text = label,
                        style = TextStyle(
                            color = axisColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    )
                    val tx = (tipProj.first + 6f).coerceIn(4f, (size.width - measured.size.width - 4f).coerceAtLeast(4f))
                    val ty = (tipProj.second - measured.size.height * 0.5f).coerceIn(4f, (size.height - measured.size.height - 4f).coerceAtLeast(4f))
                    drawText(measured, topLeft = Offset(tx, ty))
                }
            }
        }

        // Metric scale & interaction hint pill
        Surface(
            color = Color(0xAA0E151E),
            shape = MaterialTheme.shapes.small,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(10.dp)
        ) {
            val hint = when {
                sculptBrushActive -> "Sculpt Mode: Tap mesh to push/sculpt surface"
                showPointCloud -> {
                    val count = if (pointCloud.isNotEmpty()) pointCloud.size else (mesh?.vertexCount ?: 0)
                    val b = effectiveBounds
                    val dims = b?.let { "${"%.2f".format(it.widthMeters)}m × ${"%.2f".format(it.heightMeters)}m × ${"%.2f".format(it.depthMeters)}m" } ?: "—"
                    "Raw Point Cloud ($count pts) · $dims"
                }
                mesh == null -> "No mesh built yet · Tap Build 3D Room below"
                else -> {
                    val b = mesh.computeBounds()
                    "Y=0 Ground · ${"%.2f".format(b.widthMeters)}m × ${"%.2f".format(b.heightMeters)}m × ${"%.2f".format(b.depthMeters)}m · Drag/Pinch"
                }
            }
            Text(
                text = hint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }
    }
}

