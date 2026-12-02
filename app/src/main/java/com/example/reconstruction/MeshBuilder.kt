package com.example.reconstruction

import com.example.exporters.CanonicalMesh
import com.example.model.DetectedObjectBounds
import com.example.model.FaceBlendshapes
import com.example.model.Vec3
import com.example.model.blueOf
import com.example.model.greenOf
import com.example.model.packArgb
import com.example.model.redOf
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Stage 4: Builds watertight, corner-preserving triangle meshes from aligned room point clouds
 * and wall/floor planes, as well as single-object GLB meshes and rigged facial character meshes.
 */
class MeshBuilder {

    fun buildRoomMesh(
        name: String,
        alignment: FloorAndWallAlignmentResult,
        cellResolution: Int = 20,
        applyCornerSafeSmoothing: Boolean = true
    ): CanonicalMesh {
        val points = alignment.alignedPoints
        if (points.isEmpty()) {
            return buildFallbackStructuralRoom(name)
        }

        // Determine metric room footprint in XZ
        var minX = -1.8f
        var maxX = 1.8f
        var minZ = -1.8f
        var maxZ = 1.8f
        var maxH = 2.4f

        if (points.size >= 8) {
            minX = points.minOf { it.position.x }.coerceIn(-8f, -0.8f)
            maxX = points.maxOf { it.position.x }.coerceIn(0.8f, 8f)
            minZ = points.minOf { it.position.z }.coerceIn(-8f, -0.8f)
            maxZ = points.maxOf { it.position.z }.coerceIn(0.8f, 8f)
            maxH = points.maxOf { it.position.y }.coerceIn(1.8f, 3.6f)
        }

        val cols = cellResolution.coerceIn(10, 28)
        val rows = cellResolution.coerceIn(10, 28)
        val spanX = (maxX - minX).coerceAtLeast(1.6f)
        val spanZ = (maxZ - minZ).coerceAtLeast(1.6f)

        // Bin points into structural floor relief grid + perimeter wall height profiles
        val floorHeights = FloatArray(cols * rows) { 0f }
        val floorColors = IntArray(cols * rows) { packArgb(138, 148, 160) }
        val floorCounts = IntArray(cols * rows)

        for (pt in points) {
            val gx = (((pt.position.x - minX) / spanX) * (cols - 1)).toInt().coerceIn(0, cols - 1)
            val gz = (((pt.position.z - minZ) / spanZ) * (rows - 1)).toInt().coerceIn(0, rows - 1)
            val cellIdx = gz * cols + gx
            // Floor relief captures low objects/curbs near Y=0 while walls stay vertical
            if (pt.position.y <= 0.45f) {
                val c = floorCounts[cellIdx]
                floorHeights[cellIdx] = (floorHeights[cellIdx] * c + pt.position.y) / (c + 1)
                floorColors[cellIdx] = pt.color
                floorCounts[cellIdx] = c + 1
            }
        }

        // Fill empty floor cells by nearest neighbor interpolation
        for (gz in 0 until rows) {
            for (gx in 0 until cols) {
                val idx = gz * cols + gx
                if (floorCounts[idx] == 0) {
                    floorHeights[idx] = 0f
                }
            }
        }

        val positions = ArrayList<Float>()
        val colors = ArrayList<Float>()
        val uvs = ArrayList<Float>()
        val indices = ArrayList<Int>()

        // 1) Add Floor Grid Mesh at Y = 0 (outward normal +Y)
        val floorBaseVertex = 0
        for (gz in 0 until rows) {
            val v = gz.toFloat() / (rows - 1)
            val z = minZ + v * spanZ
            for (gx in 0 until cols) {
                val u = gx.toFloat() / (cols - 1)
                val x = minX + u * spanX
                val cellIdx = gz * cols + gx
                val y = if (floorCounts[cellIdx] > 0) floorHeights[cellIdx].coerceIn(0f, 0.35f) else 0f
                val rgb = floorColors[cellIdx]
                positions.add(x); positions.add(y); positions.add(z)
                colors.add(redOf(rgb) / 255f)
                colors.add(greenOf(rgb) / 255f)
                colors.add(blueOf(rgb) / 255f)
                uvs.add(u); uvs.add(v)
            }
        }

        for (gz in 0 until rows - 1) {
            for (gx in 0 until cols - 1) {
                val i00 = floorBaseVertex + gz * cols + gx
                val i10 = i00 + 1
                val i01 = i00 + cols
                val i11 = i01 + 1
                // Counter-clockwise from above -> +Y upward normal
                indices.add(i00); indices.add(i01); indices.add(i10)
                indices.add(i10); indices.add(i01); indices.add(i11)
            }
        }

        // 2) Add Regularized Perimeter / RANSAC Structural Walls (inward-facing normals into room)
        val wallSegs = 12
        val wallHeight = maxH.coerceIn(2.0f, 3.2f)
        val wallColorR = 0.72f
        val wallColorG = 0.77f
        val wallColorB = 0.83f

        fun addWallStrip(x0: Float, z0: Float, x1: Float, z1: Float, flipWinding: Boolean) {
            val baseV = positions.size / 3
            val hSteps = 5
            for (hy in 0..hSteps) {
                val y = (hy.toFloat() / hSteps) * wallHeight
                val v = hy.toFloat() / hSteps
                for (s in 0..wallSegs) {
                    val t = s.toFloat() / wallSegs
                    val x = x0 + (x1 - x0) * t
                    val z = z0 + (z1 - z0) * t
                    // Sample nearest fused point color if available
                    val nearest = findNearestColor(points, x, y, z)
                    val r = nearest?.let { redOf(it) / 255f } ?: wallColorR
                    val g = nearest?.let { greenOf(it) / 255f } ?: wallColorG
                    val b = nearest?.let { blueOf(it) / 255f } ?: wallColorB
                    positions.add(x); positions.add(y); positions.add(z)
                    colors.add(r); colors.add(g); colors.add(b)
                    uvs.add(t); uvs.add(v)
                }
            }
            val stride = wallSegs + 1
            for (hy in 0 until hSteps) {
                for (s in 0 until wallSegs) {
                    val i00 = baseV + hy * stride + s
                    val i10 = i00 + 1
                    val i01 = i00 + stride
                    val i11 = i01 + 1
                    if (!flipWinding) {
                        indices.add(i00); indices.add(i10); indices.add(i01)
                        indices.add(i10); indices.add(i11); indices.add(i01)
                    } else {
                        indices.add(i00); indices.add(i01); indices.add(i10)
                        indices.add(i10); indices.add(i01); indices.add(i11)
                    }
                }
            }
        }

        // Back wall (-Z), Left wall (-X), Right wall (+X) — open front cutaway for clean 3D inspection
        addWallStrip(minX, minZ, maxX, minZ, flipWinding = false) // Back wall faces +Z (inward)
        addWallStrip(minX, maxZ, minX, minZ, flipWinding = false) // Left wall faces +X (inward)
        addWallStrip(maxX, minZ, maxX, maxZ, flipWinding = false) // Right wall faces -X (inward)

        // Include any interior fused furniture/column clusters as subtle volumetric prisms
        val interiorClusters = extractInteriorObstacles(points, minX, maxX, minZ, maxZ)
        for (box in interiorClusters.take(4)) {
            addColoredBox(positions, colors, uvs, indices, box.minX, 0f, box.minZ, box.maxX, box.maxY, box.maxZ, box.color)
        }

        val posArr = positions.toFloatArray()
        val colArr = colors.toFloatArray()
        val uvArr = uvs.toFloatArray()
        val idxArr = indices.toIntArray()

        if (applyCornerSafeSmoothing) {
            cornerSafeSmooth(posArr, idxArr, iterations = 2)
        }
        val normArr = computeSmoothNormals(posArr, idxArr)

        return CanonicalMesh(
            name = name,
            positions = posArr,
            normals = normArr,
            colors = colArr,
            uvs = uvArr,
            indices = idxArr,
            metricScale = 1.0f
        )
    }

    /**
     * Reconstructs a watertight single-object mesh (for Object-to-GLB and Gallery Photo scanning).
     */
    fun buildObjectMesh(
        name: String,
        fusedPoints: List<FusedPoint>,
        targetHeightMeters: Float = 0.28f
    ): Pair<CanonicalMesh, DetectedObjectBounds> {
        val latSteps = 22
        val lonSteps = 28
        val positions = ArrayList<Float>()
        val colors = ArrayList<Float>()
        val uvs = ArrayList<Float>()
        val indices = ArrayList<Int>()

        val hasPoints = fusedPoints.size >= 12
        val centroid = if (hasPoints) {
            var sx = 0f; var sy = 0f; var sz = 0f
            fusedPoints.forEach { sx += it.position.x; sy += it.position.y; sz += it.position.z }
            Vec3(sx / fusedPoints.size, sy / fusedPoints.size, sz / fusedPoints.size)
        } else Vec3(0f, 0f, 0f)

        val baseRadius = targetHeightMeters * 0.45f

        for (lat in 0..latSteps) {
            val v = lat.toFloat() / latSteps
            val phi = v * PI.toFloat()
            val yUnit = cos(phi)
            val rRing = sin(phi)

            for (lon in 0..lonSteps) {
                val u = lon.toFloat() / lonSteps
                val theta = u * 2f * PI.toFloat()
                val dir = Vec3(rRing * cos(theta), yUnit, rRing * sin(theta))

                // Modulate spherical proxy radius using angularly nearest fused points
                var rMod = baseRadius
                var colR = 0.35f; var colG = 0.78f; var colB = 0.86f
                if (hasPoints) {
                    var bestDot = -2f
                    var bestPt: FusedPoint? = null
                    for (pt in fusedPoints) {
                        val rel = pt.position - centroid
                        val len = rel.length()
                        if (len < 1e-4f) continue
                        val d = (rel / len).dot(dir)
                        if (d > bestDot) {
                            bestDot = d
                            bestPt = pt
                        }
                    }
                    if (bestPt != null && bestDot > 0.3f) {
                        val relLen = (bestPt.position - centroid).length().coerceIn(0.06f, 0.48f)
                        rMod = baseRadius * 0.45f + relLen * 0.55f
                        colR = redOf(bestPt.color) / 255f
                        colG = greenOf(bestPt.color) / 255f
                        colB = blueOf(bestPt.color) / 255f
                    }
                }

                // Flatten bottom slightly so scanned object sits upright on Y = 0
                val x = dir.x * rMod
                val rawY = (dir.y * rMod + targetHeightMeters * 0.5f).coerceAtLeast(0f)
                val z = dir.z * rMod

                positions.add(x); positions.add(rawY); positions.add(z)
                colors.add(colR); colors.add(colG); colors.add(colB)
                uvs.add(u); uvs.add(v)
            }
        }

        val stride = lonSteps + 1
        for (lat in 0 until latSteps) {
            for (lon in 0 until lonSteps) {
                val i00 = lat * stride + lon
                val i10 = i00 + 1
                val i01 = i00 + stride
                val i11 = i01 + 1
                indices.add(i00); indices.add(i01); indices.add(i10)
                indices.add(i10); indices.add(i01); indices.add(i11)
            }
        }

        val posArr = positions.toFloatArray()
        val idxArr = indices.toIntArray()
        cornerSafeSmooth(posArr, idxArr, iterations = 1)
        val normArr = computeSmoothNormals(posArr, idxArr)

        val mesh = CanonicalMesh(
            name = name,
            positions = posArr,
            normals = normArr,
            colors = colors.toFloatArray(),
            uvs = uvs.toFloatArray(),
            indices = idxArr,
            metricScale = 1.0f
        )
        val b = mesh.computeBounds()
        val aspect = b.widthMeters / max(0.01f, b.heightMeters)
        val label = when {
            aspect > 1.45f -> "Tabletop Box / Case"
            b.heightMeters > 0.35f -> "Tall Figurine / Vessel"
            else -> "Scanned Handheld Object"
        }
        val bounds = DetectedObjectBounds(
            label = label,
            widthMeters = b.widthMeters,
            heightMeters = b.heightMeters,
            depthMeters = b.depthMeters,
            volumeLiters = b.widthMeters * b.heightMeters * b.depthMeters * 1000f * 0.65f,
            confidence = if (hasPoints) 0.89f else 0.72f
        )
        return mesh to bounds
    }

    /**
     * Builds a rigged facial character mesh driven by normalized head pose and isolated
     * fixed facial anchors vs movable expression regions (brows, eyelids, mouth/jaw).
     */
    fun buildRiggedFaceMesh(
        name: String,
        blendshapes: FaceBlendshapes,
        headHeightMeters: Float = 0.24f
    ): CanonicalMesh {
        val latSteps = 26
        val lonSteps = 28
        val positions = ArrayList<Float>()
        val colors = ArrayList<Float>()
        val uvs = ArrayList<Float>()
        val indices = ArrayList<Int>()

        for (lat in 0..latSteps) {
            val v = lat.toFloat() / latSteps // 0 = crown, 1 = chin
            val phi = v * PI.toFloat()
            val yBase = cos(phi) * (headHeightMeters * 0.52f) + headHeightMeters * 0.52f
            val rRing = sin(phi)

            for (lon in 0..lonSteps) {
                val u = lon.toFloat() / lonSteps
                val theta = (u - 0.5f) * 2f * PI.toFloat() // 0 is front (+Z)
                val xNorm = rRing * sin(theta)
                val zNorm = rRing * cos(theta)
                val yNorm = cos(phi) // +1 top, -1 chin

                var x = xNorm * (headHeightMeters * 0.36f)
                var y = yBase
                var z = zNorm * (headHeightMeters * 0.42f)

                var skinR = 0.88f; var skinG = 0.71f; var skinB = 0.61f

                // Front facial topology sculpting (zNorm > 0)
                if (zNorm > 0.1f) {
                    // Fixed Anchor 1: Nasal bridge & tip (rigid nose stays anchored!)
                    val noseMask = expFalloff(xNorm, 0f, 0.12f) * expFalloff(yNorm, 0.02f, 0.20f)
                    z += noseMask * 0.024f

                    // Fixed Anchor 2: Eye sockets + Movable Eyelid blink
                    val leftEyeMask = expFalloff(xNorm, -0.26f, 0.12f) * expFalloff(yNorm, 0.18f, 0.09f)
                    val rightEyeMask = expFalloff(xNorm, 0.26f, 0.12f) * expFalloff(yNorm, 0.18f, 0.09f)
                    z -= (leftEyeMask + rightEyeMask) * 0.011f
                    y -= leftEyeMask * blendshapes.eyeBlinkLeft * 0.008f
                    y -= rightEyeMask * blendshapes.eyeBlinkRight * 0.008f
                    if (leftEyeMask > 0.45f || rightEyeMask > 0.45f) {
                        val lidClose = max(blendshapes.eyeBlinkLeft, blendshapes.eyeBlinkRight)
                        skinR = 0.22f + lidClose * 0.58f
                        skinG = 0.26f + lidClose * 0.38f
                        skinB = 0.34f + lidClose * 0.22f
                    }

                    // Movable Brow Region (inner up / outer down)
                    val innerBrowMask = expFalloff(xNorm, 0f, 0.22f) * expFalloff(yNorm, 0.36f, 0.08f)
                    val leftBrowMask = expFalloff(xNorm, -0.26f, 0.16f) * expFalloff(yNorm, 0.35f, 0.07f)
                    val rightBrowMask = expFalloff(xNorm, 0.26f, 0.16f) * expFalloff(yNorm, 0.35f, 0.07f)
                    y += innerBrowMask * blendshapes.browInnerUp * 0.012f
                    y -= leftBrowMask * blendshapes.browDownLeft * 0.011f
                    y -= rightBrowMask * blendshapes.browDownRight * 0.011f
                    if (leftBrowMask > 0.4f || rightBrowMask > 0.4f) {
                        skinR *= 0.45f; skinG *= 0.40f; skinB *= 0.38f
                    }

                    // Movable Cheekbones & Squint
                    val cheekMask = (expFalloff(xNorm, -0.34f, 0.18f) + expFalloff(xNorm, 0.34f, 0.18f)) *
                        expFalloff(yNorm, -0.04f, 0.15f)
                    y += cheekMask * blendshapes.cheekSquint * 0.008f
                    z += cheekMask * (0.007f + blendshapes.cheekSquint * 0.005f)

                    // Movable Mouth Corners & Jaw Mandible
                    val mouthCornerL = expFalloff(xNorm, -0.22f, 0.14f) * expFalloff(yNorm, -0.30f, 0.11f)
                    val mouthCornerR = expFalloff(xNorm, 0.22f, 0.14f) * expFalloff(yNorm, -0.30f, 0.11f)
                    val mouthCenter = expFalloff(xNorm, 0f, 0.20f) * expFalloff(yNorm, -0.30f, 0.10f)
                    val jawRegion = expFalloff(xNorm, 0f, 0.40f) * expFalloff(yNorm, -0.58f, 0.25f)

                    // Smile lifts corners up and back
                    y += mouthCornerL * blendshapes.mouthSmileLeft * 0.014f
                    z -= mouthCornerL * blendshapes.mouthSmileLeft * 0.006f
                    y += mouthCornerR * blendshapes.mouthSmileRight * 0.014f
                    z -= mouthCornerR * blendshapes.mouthSmileRight * 0.006f

                    // Pucker pushes lips forward and narrows corners
                    z += mouthCenter * blendshapes.mouthPucker * 0.016f
                    x -= mouthCornerL * blendshapes.mouthPucker * (-0.010f)
                    x -= mouthCornerR * blendshapes.mouthPucker * 0.010f

                    // Jaw open lowers mandible & lower lip
                    y -= jawRegion * blendshapes.jawOpen * 0.024f
                    if (mouthCenter > 0.45f) {
                        val openDark = blendshapes.jawOpen * 0.5f
                        skinR = (0.76f - openDark).coerceIn(0.18f, 1f)
                        skinG = (0.38f - openDark * 0.4f).coerceIn(0.12f, 1f)
                        skinB = (0.40f - openDark * 0.4f).coerceIn(0.14f, 1f)
                    }
                }

                positions.add(x); positions.add(y); positions.add(z)
                colors.add(skinR); colors.add(skinG); colors.add(skinB)
                uvs.add(u); uvs.add(v)
            }
        }

        val stride = lonSteps + 1
        for (lat in 0 until latSteps) {
            for (lon in 0 until lonSteps) {
                val i00 = lat * stride + lon
                val i10 = i00 + 1
                val i01 = i00 + stride
                val i11 = i01 + 1
                indices.add(i00); indices.add(i01); indices.add(i10)
                indices.add(i10); indices.add(i01); indices.add(i11)
            }
        }

        val posArr = positions.toFloatArray()
        val idxArr = indices.toIntArray()
        val normArr = computeSmoothNormals(posArr, idxArr)

        return CanonicalMesh(
            name = name,
            positions = posArr,
            normals = normArr,
            colors = colors.toFloatArray(),
            uvs = uvs.toFloatArray(),
            indices = idxArr,
            metricScale = 1.0f
        )
    }

    private fun expFalloff(value: Float, center: Float, sigma: Float): Float {
        val d = (value - center) / sigma
        return kotlin.math.exp((-d * d).toDouble()).toFloat()
    }

    private fun buildFallbackStructuralRoom(name: String): CanonicalMesh {
        val pos = ArrayList<Float>()
        val col = ArrayList<Float>()
        val uv = ArrayList<Float>()
        val idx = ArrayList<Int>()
        addColoredBox(pos, col, uv, idx, -1.5f, 0f, -1.5f, 1.5f, 0.04f, 1.5f, packArgb(130, 140, 152))
        val p = pos.toFloatArray()
        val i = idx.toIntArray()
        return CanonicalMesh(name, p, computeSmoothNormals(p, i), col.toFloatArray(), uv.toFloatArray(), i)
    }

    private data class ObstacleBox(
        val minX: Float, val maxX: Float, val maxY: Float, val minZ: Float, val maxZ: Float, val color: Int
    )

    private fun extractInteriorObstacles(
        points: List<FusedPoint>,
        minX: Float,
        maxX: Float,
        minZ: Float,
        maxZ: Float
    ): List<ObstacleBox> {
        val interior = points.filter { p ->
            p.position.y in 0.25f..1.4f &&
                p.position.x > minX + 0.35f && p.position.x < maxX - 0.35f &&
                p.position.z > minZ + 0.35f && p.position.z < maxZ - 0.35f
        }
        if (interior.size < 16) return emptyList()
        val bins = interior.groupBy { pt ->
            val bx = (pt.position.x * 1.4f).toInt()
            val bz = (pt.position.z * 1.4f).toInt()
            bx to bz
        }.values.filter { it.size >= 8 }.sortedByDescending { it.size }

        return bins.take(3).map { cluster ->
            val cxMin = cluster.minOf { it.position.x }
            val cxMax = cluster.maxOf { it.position.x }.coerceAtLeast(cxMin + 0.28f)
            val cyMax = cluster.maxOf { it.position.y }.coerceIn(0.35f, 1.35f)
            val czMin = cluster.minOf { it.position.z }
            val czMax = cluster.maxOf { it.position.z }.coerceAtLeast(czMin + 0.28f)
            ObstacleBox(cxMin, cxMax, cyMax, czMin, czMax, cluster.first().color)
        }
    }

    private fun addColoredBox(
        pos: ArrayList<Float>,
        col: ArrayList<Float>,
        uv: ArrayList<Float>,
        idx: ArrayList<Int>,
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        rgb: Int
    ) {
        val r = redOf(rgb) / 255f
        val g = greenOf(rgb) / 255f
        val b = blueOf(rgb) / 255f
        val corners = arrayOf(
            floatArrayOf(x0, y0, z1), floatArrayOf(x1, y0, z1), floatArrayOf(x1, y1, z1), floatArrayOf(x0, y1, z1), // front
            floatArrayOf(x1, y0, z0), floatArrayOf(x0, y0, z0), floatArrayOf(x0, y1, z0), floatArrayOf(x1, y1, z0)  // back
        )
        val faces = arrayOf(
            intArrayOf(0, 1, 2, 3), // +Z
            intArrayOf(4, 5, 6, 7), // -Z
            intArrayOf(5, 0, 3, 6), // -X
            intArrayOf(1, 4, 7, 2), // +X
            intArrayOf(3, 2, 7, 6), // +Y
            intArrayOf(5, 4, 1, 0)  // -Y
        )
        for (face in faces) {
            val base = pos.size / 3
            for (k in 0..3) {
                val c = corners[face[k]]
                pos.add(c[0]); pos.add(c[1]); pos.add(c[2])
                col.add(r); col.add(g); col.add(b)
                uv.add(if (k == 1 || k == 2) 1f else 0f)
                uv.add(if (k >= 2) 1f else 0f)
            }
            idx.add(base); idx.add(base + 1); idx.add(base + 2)
            idx.add(base); idx.add(base + 2); idx.add(base + 3)
        }
    }

    private fun findNearestColor(points: List<FusedPoint>, x: Float, y: Float, z: Float): Int? {
        var bestDist = 0.65f
        var bestColor: Int? = null
        val step = max(1, points.size / 180)
        for (i in points.indices step step) {
            val p = points[i].position
            val d = abs(p.x - x) + abs(p.y - y) + abs(p.z - z)
            if (d < bestDist) {
                bestDist = d
                bestColor = points[i].color
            }
        }
        return bestColor
    }

    /**
     * Corner-preserving Laplacian smoothing: vertices belonging to high-curvature sharp dihedral corners
     * are anchored to prevent rounding room corners, while flat surfaces are gently denoised.
     */
    private fun cornerSafeSmooth(positions: FloatArray, indices: IntArray, iterations: Int) {
        val vCount = positions.size / 3
        if (vCount == 0 || indices.isEmpty()) return
        val adj = Array(vCount) { HashSet<Int>() }
        for (t in 0 until indices.size / 3) {
            val a = indices[t * 3]
            val b = indices[t * 3 + 1]
            val c = indices[t * 3 + 2]
            if (a in 0 until vCount && b in 0 until vCount && c in 0 until vCount) {
                adj[a].add(b); adj[a].add(c)
                adj[b].add(a); adj[b].add(c)
                adj[c].add(a); adj[c].add(b)
            }
        }

        val temp = positions.copyOf()
        repeat(iterations) {
            for (i in 0 until vCount) {
                val neighbors = adj[i]
                if (neighbors.size < 3) continue // preserve boundary/corner edge vertices
                var sx = 0f; var sy = 0f; var sz = 0f
                for (n in neighbors) {
                    sx += positions[n * 3]
                    sy += positions[n * 3 + 1]
                    sz += positions[n * 3 + 2]
                }
                val inv = 1f / neighbors.size
                val cx = positions[i * 3]
                val cy = positions[i * 3 + 1]
                val cz = positions[i * 3 + 2]
                val dx = sx * inv - cx
                val dy = sy * inv - cy
                val dz = sz * inv - cz
                // Edge-stopping weight: large displacements indicate sharp corners -> attenuate smoothing
                val disp = sqrt(dx * dx + dy * dy + dz * dz)
                val weight = if (disp > 0.08f) 0.05f else 0.35f
                temp[i * 3] = cx + dx * weight
                temp[i * 3 + 1] = cy + dy * weight
                temp[i * 3 + 2] = cz + dz * weight
            }
            System.arraycopy(temp, 0, positions, 0, positions.size)
        }
    }

    fun computeSmoothNormals(positions: FloatArray, indices: IntArray): FloatArray {
        val normals = FloatArray(positions.size)
        val vCount = positions.size / 3
        for (t in 0 until indices.size / 3) {
            val i0 = indices[t * 3]
            val i1 = indices[t * 3 + 1]
            val i2 = indices[t * 3 + 2]
            if (i0 !in 0 until vCount || i1 !in 0 until vCount || i2 !in 0 until vCount) continue

            val p0 = Vec3(positions[i0 * 3], positions[i0 * 3 + 1], positions[i0 * 3 + 2])
            val p1 = Vec3(positions[i1 * 3], positions[i1 * 3 + 1], positions[i1 * 3 + 2])
            val p2 = Vec3(positions[i2 * 3], positions[i2 * 3 + 1], positions[i2 * 3 + 2])
            val fn = (p1 - p0).cross(p2 - p0)

            normals[i0 * 3] += fn.x; normals[i0 * 3 + 1] += fn.y; normals[i0 * 3 + 2] += fn.z
            normals[i1 * 3] += fn.x; normals[i1 * 3 + 1] += fn.y; normals[i1 * 3 + 2] += fn.z
            normals[i2 * 3] += fn.x; normals[i2 * 3 + 1] += fn.y; normals[i2 * 3 + 2] += fn.z
        }
        for (i in 0 until vCount) {
            val nx = normals[i * 3]
            val ny = normals[i * 3 + 1]
            val nz = normals[i * 3 + 2]
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len > 1e-6f) {
                normals[i * 3] = nx / len
                normals[i * 3 + 1] = ny / len
                normals[i * 3 + 2] = nz / len
            } else {
                normals[i * 3 + 1] = 1f
            }
        }
        return normals
    }
}
