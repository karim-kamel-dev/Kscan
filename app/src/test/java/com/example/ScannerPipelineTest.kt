package com.example

import com.example.capture.HybridKeyframeFilter
import com.example.capture.MediaPipeFaceMeasurement
import com.example.capture.QualityGuard
import com.example.capture.SpecularCleaner
import com.example.exporters.CanonicalMesh
import com.example.exporters.GlbExporter
import com.example.exporters.ObjExporter
import com.example.exporters.PlyExporter
import com.example.exporters.StlExporter
import com.example.model.ArCorePointSample
import com.example.model.CameraIntrinsics
import com.example.model.CameraPose
import com.example.model.CaptureMode
import com.example.model.CapturedFrame
import com.example.model.DepthMap
import com.example.model.FaceBlendshapes
import com.example.model.ScanSession
import com.example.model.ScanType
import com.example.model.Vec3
import com.example.model.packArgb
import com.example.reconstruction.DepthFuser
import com.example.reconstruction.FaceRigEngine
import com.example.reconstruction.FloorPlaneDetector
import com.example.reconstruction.FusedPoint
import com.example.reconstruction.MeshBuilder
import com.example.reconstruction.RoomPipeline
import com.example.storage.SessionStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

class ScannerPipelineTest {

    @Test
    fun `quality guard detects blur and multi view overlap`() {
        val guard = QualityGuard()
        val flatLuma = ByteArray(64 * 64) { 120.toByte() }
        val blurryReport = guard.evaluateLumaPlane(flatLuma, 64, 64)
        assertTrue(blurryReport.isBlurry)

        val sharpLuma = ByteArray(64 * 64) { idx ->
            if ((idx + idx / 64) % 2 == 0) 210.toByte() else 40.toByte()
        }
        val sharpReport = guard.evaluateLumaPlane(sharpLuma, 64, 64)
        assertFalse(sharpReport.isBlurry)

        val frames = listOf(
            CapturedFrame("1", 1L, CaptureMode.PHOTO, CameraPose(yawDeg = 0f, isArCoreTracked = true), sharpReport, true, 48, 36, "f1.depth", coveredGridCells = listOf(0, 1, 2, 3)),
            CapturedFrame("2", 2L, CaptureMode.PHOTO, CameraPose(yawDeg = 28f, isArCoreTracked = true), sharpReport, true, 48, 36, "f2.depth", coveredGridCells = listOf(0, 1, 2, 3)),
            CapturedFrame("3", 3L, CaptureMode.PHOTO, CameraPose(yawDeg = 55f, isArCoreTracked = true), sharpReport, true, 48, 36, "f3.depth", coveredGridCells = listOf(2, 3, 4, 5))
        )
        val gridCounts = mapOf(0 to 2, 1 to 2, 2 to 2, 3 to 2, 4 to 1, 5 to 1)
        val cov = guard.checkMultiViewCoverage(frames, gridCounts)
        assertEquals(4, cov.verifiedTwoViewCells)
        assertTrue(cov.hasSufficientOverlap)
    }

    @Test
    fun `hybrid keyframe filter drops blurry and redundant frames`() {
        val guard = QualityGuard()
        val sharp = guard.evaluateLumaPlane(ByteArray(64 * 64) { if (it % 2 == 0) 200.toByte() else 50.toByte() }, 64, 64)
        val blurry = guard.evaluateLumaPlane(ByteArray(64 * 64) { 128.toByte() }, 64, 64)

        val frames = listOf(
            CapturedFrame("1", 10L, CaptureMode.HYBRID, CameraPose(yawDeg = 0f, isArCoreTracked = true), sharp, false, 48, 36, "a"),
            CapturedFrame("2", 20L, CaptureMode.HYBRID, CameraPose(yawDeg = 1f, isArCoreTracked = true), sharp, false, 48, 36, "b"),
            CapturedFrame("3", 30L, CaptureMode.HYBRID, CameraPose(yawDeg = 30f, isArCoreTracked = true), blurry, false, 48, 36, "c"),
            CapturedFrame("4", 40L, CaptureMode.HYBRID, CameraPose(yawDeg = 35f, isArCoreTracked = true), sharp, false, 48, 36, "d")
        )
        val result = HybridKeyframeFilter().filterSessionKeyframes(frames, maxKeyframes = 10)
        assertEquals(2, result.selectedFrames.size)
        assertEquals(1, result.droppedBlurryCount)
        assertEquals(1, result.droppedRedundantCount)
    }

    @Test
    fun `canonical mesh validateIntegrity detects corruption and passes valid mesh`() {
        val valid = CanonicalMesh(
            name = "ValidTetra",
            positions = floatArrayOf(
                0f, 0f, 0f,
                1f, 0f, 0f,
                0f, 1f, 0f
            ),
            normals = floatArrayOf(
                0f, 0f, 1f,
                0f, 0f, 1f,
                0f, 0f, 1f
            ),
            colors = floatArrayOf(
                1f, 0f, 0f,
                0f, 1f, 0f,
                0f, 0f, 1f
            ),
            uvs = floatArrayOf(
                0f, 0f,
                1f, 0f,
                0f, 1f
            ),
            indices = intArrayOf(0, 1, 2)
        )
        val okReport = valid.validateIntegrity()
        assertTrue(okReport.isValid)
        assertEquals(3, okReport.vertexCount)
        assertEquals(1, okReport.triangleCount)
        assertEquals(0, okReport.nonFiniteCount)
        assertEquals(0, okReport.outOfBoundsIndexCount)
        assertEquals(1.0f, okReport.consistentNormalRatio, 1e-4f)

        val nanMesh = valid.copy(positions = floatArrayOf(Float.NaN, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f))
        assertFalse(nanMesh.validateIntegrity().isValid)
        assertEquals(1, nanMesh.validateIntegrity().nonFiniteCount)

        val badIdxMesh = valid.copy(indices = intArrayOf(0, 1, 99))
        assertFalse(badIdxMesh.validateIntegrity().isValid)
        assertEquals(1, badIdxMesh.validateIntegrity().outOfBoundsIndexCount)

        val degenMesh = valid.copy(indices = intArrayOf(0, 0, 1))
        assertEquals(1, degenMesh.validateIntegrity().degenerateTriangleCount)
    }

    @Test
    fun `exporters produce valid GLB OBJ PLY STL headers and exact counts`() {
        val mesh = CanonicalMesh(
            name = "ExportCubeFace",
            positions = floatArrayOf(
                0f, 0f, 0f,
                1f, 0f, 0f,
                1f, 1f, 0f,
                0f, 1f, 0f
            ),
            normals = floatArrayOf(
                0f, 0f, 1f,
                0f, 0f, 1f,
                0f, 0f, 1f,
                0f, 0f, 1f
            ),
            colors = floatArrayOf(
                0.8f, 0.2f, 0.2f,
                0.2f, 0.8f, 0.2f,
                0.2f, 0.2f, 0.8f,
                0.8f, 0.8f, 0.2f
            ),
            uvs = floatArrayOf(
                0f, 0f,
                1f, 0f,
                1f, 1f,
                0f, 1f
            ),
            indices = intArrayOf(0, 1, 2, 0, 2, 3)
        )
        assertTrue(mesh.validateIntegrity().isValid)

        val outDir = Files.createTempDirectory("meshcraft_export_test").toFile()
        try {
            val glbFile = GlbExporter.export(mesh, File(outDir, "quad.glb"))
            val objFile = ObjExporter.export(mesh, File(outDir, "quad.obj"))
            val plyFile = PlyExporter.export(mesh, File(outDir, "quad.ply"))
            val stlFile = StlExporter.export(mesh, File(outDir, "quad.stl"))

            // GLB header checks: magic, version=2, totalLength, JSON chunk
            val glbBytes = glbFile.readBytes()
            val bb = ByteBuffer.wrap(glbBytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x46546C67, bb.int) // "glTF"
            assertEquals(2, bb.int)          // version 2
            assertEquals(glbBytes.size, bb.int)
            val jsonLen = bb.int
            assertEquals(0x4E4F534A, bb.int) // "JSON"
            val jsonStr = String(glbBytes, 20, jsonLen, Charsets.UTF_8)
            assertTrue(jsonStr.contains("\"count\":4"))
            assertTrue(jsonStr.contains("\"count\":6"))

            // OBJ checks: counts of v, vt, vn, f and matching .mtl
            val objLines = objFile.readLines()
            assertTrue(objLines.any { it.startsWith("mtllib ") })
            assertEquals(mesh.vertexCount, objLines.count { it.startsWith("v ") })
            assertEquals(mesh.vertexCount, objLines.count { it.startsWith("vt ") })
            assertEquals(mesh.vertexCount, objLines.count { it.startsWith("vn ") })
            assertEquals(mesh.triangleCount, objLines.count { it.startsWith("f ") })
            assertTrue(File(outDir, "quad.mtl").exists())

            // PLY checks: header and element counts
            val plyLines = plyFile.readLines()
            assertEquals("ply", plyLines[0])
            assertEquals("format ascii 1.0", plyLines[1])
            assertTrue(plyLines.contains("element vertex ${mesh.vertexCount}"))
            assertTrue(plyLines.contains("element face ${mesh.triangleCount}"))
            val endHdr = plyLines.indexOf("end_header")
            assertTrue(endHdr > 0)
            val bodyLines = plyLines.subList(endHdr + 1, plyLines.size).filter { it.isNotBlank() }
            assertEquals(mesh.vertexCount + mesh.triangleCount, bodyLines.size)

            // STL checks: 80-byte header + uint32 count + 50 bytes per triangle
            val stlBytes = stlFile.readBytes()
            val triCount = ByteBuffer.wrap(stlBytes, 80, 4).order(ByteOrder.LITTLE_ENDIAN).int
            assertEquals(mesh.triangleCount, triCount)
            assertEquals(84 + mesh.triangleCount * 50, stlBytes.size)
        } finally {
            outDir.deleteRecursively()
        }
    }

    @Test
    fun `floor plane detector finds synthetic floor at y 1_25m and detects walls`() {
        val points = ArrayList<FusedPoint>(500)
        val col = packArgb(180, 190, 200)
        // Synthetic horizontal floor at y = 1.25m (spanning x=[-1.5..1.5], z=[-1.5..1.5])
        for (ix in 0..14) {
            for (iz in 0..14) {
                val x = -1.5f + ix * 0.21f
                val z = -1.5f + iz * 0.21f
                points.add(FusedPoint(Vec3(x, 1.25f, z), col, 1f, 0.9f))
            }
        }
        // Two synthetic vertical walls standing on that floor (at z = -1.5m and x = 1.5m)
        for (ix in 0..12) {
            for (iy in 1..8) {
                val x = -1.5f + ix * 0.25f
                val y = 1.25f + iy * 0.25f
                points.add(FusedPoint(Vec3(x, y, -1.5f), col, 1f, 0.9f))
            }
        }
        for (iz in 0..12) {
            for (iy in 1..8) {
                val z = -1.5f + iz * 0.25f
                val y = 1.25f + iy * 0.25f
                points.add(FusedPoint(Vec3(1.5f, y, z), col, 1f, 0.9f))
            }
        }

        val detector = FloorPlaneDetector()
        val result = detector.alignFloorAndRegularizeWalls(points, smoothWallRegularization = true)
        assertTrue(result.floorDetected)
        assertEquals(1.25f, result.floorYShift, 0.03f)
        assertTrue(result.wallPlanes.size >= 2)
    }

    @Test
    fun `calibrateRelativeDepthWithArCore skips unscaled frame when fewer than 6 points`() {
        val pose = CameraPose(position = Vec3(0f, 0f, 1.5f), isArCoreTracked = true)
        val intr = CameraIntrinsics(width = 32, height = 24, fx = 30f, fy = 30f, cx = 16f, cy = 12f)
        val rel = FloatArray(32 * 24) { 0.5f }
        val colors = IntArray(32 * 24) { packArgb(128, 128, 128) }

        val skipped = DepthFuser.calibrateRelativeDepthWithArCore(
            relativeInverseDepth = rel,
            colorRgb = colors,
            width = 32,
            height = 24,
            pose = pose,
            intrinsics = intr,
            arPoints = listOf(
                ArCorePointSample(0f, 0f, 0f, 0.9f),
                ArCorePointSample(0.2f, 0f, 0f, 0.9f)
            )
        )
        assertNull(skipped)
    }

    @Test
    fun `synthetic depth map fusion of known box reconstructs dimensions within 5 percent`() = runTest {
        // Known solid box centered at (0, 0.4, 0) with exact dimensions:
        // Width = 1.00m (x in [-0.5, 0.5]), Height = 0.80m (y in [0.0, 0.8]), Depth = 0.60m (z in [-0.3, 0.3])
        val expectedW = 1.00f
        val expectedH = 0.80f
        val expectedD = 0.60f
        val boxMin = Vec3(-0.50f, 0.00f, -0.30f)
        val boxMax = Vec3(0.50f, 0.80f, 0.30f)
        val boxCenter = Vec3(0f, 0.40f, 0f)

        // 6 surrounding ARCore-tracked viewpoints clearly observing all 6 faces (each sees 2-3 faces for varying depth)
        val cameraPositions = listOf(
            Vec3(0.42f, 0.60f, 1.65f),   // +Z front + top + right
            Vec3(-0.42f, 0.25f, -1.65f), // -Z back + bottom + left
            Vec3(1.65f, 0.60f, -0.35f),  // +X right + top + back
            Vec3(-1.65f, 0.25f, 0.35f),  // -X left + bottom + front
            Vec3(0.28f, 1.90f, 0.35f),   // +Y top + front + right
            Vec3(-0.28f, -1.10f, -0.35f) // -Y bottom + back + left
        )

        val w = 96
        val h = 72
        val intr = CameraIntrinsics(width = w, height = h, fx = 95f, fy = 95f, cx = w * 0.5f, cy = h * 0.5f)
        val trueScale = 1.45f
        val trueShift = 0.12f

        val tempDir = Files.createTempDirectory("meshcraft_box_fusion_test").toFile()
        try {
            val store = SessionStore(tempDir)
            val sessionId = "synthetic_box_session"
            val sharp = QualityGuard().evaluateLumaPlane(
                ByteArray(64 * 64) { if (it % 2 == 0) 200.toByte() else 50.toByte() },
                64,
                64
            )
            val capturedFrames = mutableListOf<CapturedFrame>()

            for ((idx, eye) in cameraPositions.withIndex()) {
                val pose = lookAtPose(eye, boxCenter, timestampMs = 1000L + idx * 100L)
                val relInv = FloatArray(w * h)
                val colors = IntArray(w * h) { packArgb(170, 185, 200) }
                val arCorrespondences = mutableListOf<ArCorePointSample>()

                for (py in 0 until h) {
                    for (px in 0 until w) {
                        val dCam = Vec3((px - intr.cx) / intr.fx, -(py - intr.cy) / intr.fy, -1f)
                        val rayWorld = DepthFuser.cameraToWorld(dCam, pose) - pose.position
                        val tHit = intersectRayAabb(pose.position, rayWorld, boxMin, boxMax)
                        val pIdx = py * w + px
                        if (tHit != null && tHit > 0.25f) {
                            relInv[pIdx] = ((1f / tHit) - trueShift) / trueScale
                            if (px % 5 == 0 && py % 5 == 0) {
                                val hitWorld = pose.position + rayWorld * tHit
                                arCorrespondences.add(ArCorePointSample(hitWorld.x, hitWorld.y, hitWorld.z, 0.95f))
                            }
                        } else {
                            // Far background at 9.5m carves free space around box silhouette without bounding it
                            relInv[pIdx] = ((1f / 9.5f) - trueShift) / trueScale
                        }
                    }
                }

                val calibrated = DepthFuser.calibrateRelativeDepthWithArCore(
                    relativeInverseDepth = relInv,
                    colorRgb = colors,
                    width = w,
                    height = h,
                    pose = pose,
                    intrinsics = intr,
                    arPoints = arCorrespondences
                )
                assertNotNull("Expected ARCore scale calibration to succeed on view $idx", calibrated)
                val depthMap = calibrated!!
                assertEquals(trueScale, depthMap.scaleFactor, 0.08f)
                assertEquals(trueShift, depthMap.shiftFactor, 0.06f)

                val fname = "box_$idx.depth"
                store.saveDepthMap(sessionId, fname, depthMap)
                capturedFrames.add(
                    CapturedFrame(
                        id = "b$idx",
                        timestampMs = 1000L + idx * 100L,
                        captureMode = CaptureMode.PHOTO,
                        pose = pose,
                        quality = sharp,
                        specularCleaned = false,
                        depthWidth = w,
                        depthHeight = h,
                        depthFileName = fname,
                        coveredGridCells = listOf(idx, idx + 1)
                    )
                )
            }

            // Build at OBJECT resolution (voxel = 0.025m) via full TSDF + Marching Cubes pipeline
            val session = ScanSession(
                sessionId = sessionId,
                title = "KnownBox",
                scanType = ScanType.OBJECT,
                captureMode = CaptureMode.PHOTO,
                createdAtMs = 1000L,
                updatedAtMs = 2000L,
                frames = capturedFrames
            )
            store.saveSession(session)
            val reloadedSession = store.loadSession(sessionId)!!
            assertEquals(session.frames.size, reloadedSession.frames.size)
            assertTrue(reloadedSession.frames.all { it.pose.isArCoreTracked })

            val output = RoomPipeline(store).runBuild(reloadedSession, smoothWallAiBoost = false)
            assertTrue(output.mesh.validateIntegrity().isValid)
            assertTrue(output.mesh.triangleCount > 100)
            assertTrue(output.rawPointCloud.isNotEmpty())

            // Verify Marching Cubes mesh has outward CCW winding and outward normals (not inside-out!)
            val mesh = output.mesh
            var outwardFaces = 0
            var totalChecked = 0
            for (t in 0 until mesh.triangleCount) {
                val i0 = mesh.indices[t * 3]
                val i1 = mesh.indices[t * 3 + 1]
                val i2 = mesh.indices[t * 3 + 2]
                val p0 = Vec3(mesh.positions[i0 * 3], mesh.positions[i0 * 3 + 1], mesh.positions[i0 * 3 + 2])
                val p1 = Vec3(mesh.positions[i1 * 3], mesh.positions[i1 * 3 + 1], mesh.positions[i1 * 3 + 2])
                val p2 = Vec3(mesh.positions[i2 * 3], mesh.positions[i2 * 3 + 1], mesh.positions[i2 * 3 + 2])
                val faceN = (p1 - p0).cross(p2 - p0)
                if (faceN.length() < 1e-7f) continue
                val centroid = (p0 + p1 + p2) * (1f / 3f)
                val outwardDir = centroid - boxCenter
                totalChecked++
                if (faceN.dot(outwardDir) > 0f) outwardFaces++
            }
            val outwardRatio = outwardFaces.toFloat() / totalChecked.coerceAtLeast(1)
            assertTrue(
                "Expected >= 95% outward CCW normals, got ${(outwardRatio * 100)}%",
                outwardRatio >= 0.95f
            )

            // Verify STL export inherits outward normals
            val stlBytes = StlExporter.serializeToBytes(mesh)
            val stlBuf = ByteBuffer.wrap(stlBytes).order(ByteOrder.LITTLE_ENDIAN)
            stlBuf.position(84)
            var stlOutward = 0
            for (t in 0 until mesh.triangleCount) {
                val nx = stlBuf.float; val ny = stlBuf.float; val nz = stlBuf.float
                val v0 = Vec3(stlBuf.float, stlBuf.float, stlBuf.float)
                val v1 = Vec3(stlBuf.float, stlBuf.float, stlBuf.float)
                val v2 = Vec3(stlBuf.float, stlBuf.float, stlBuf.float)
                stlBuf.short
                val centroid = (v0 + v1 + v2) * (1f / 3f)
                if (Vec3(nx, ny, nz).dot(centroid - boxCenter) > 0f) stlOutward++
            }
            assertTrue("Expected exported STL normals to point outward", stlOutward.toFloat() / mesh.triangleCount >= 0.95f)

            val bounds = mesh.computeBounds()
            val errW = abs(bounds.widthMeters - expectedW) / expectedW
            val errH = abs(bounds.heightMeters - expectedH) / expectedH
            val errD = abs(bounds.depthMeters - expectedD) / expectedD
            val info = "bounds=[x=${bounds.minX}..${bounds.maxX}, y=${bounds.minY}..${bounds.maxY}, z=${bounds.minZ}..${bounds.maxZ}] W=${bounds.widthMeters} H=${bounds.heightMeters} D=${bounds.depthMeters}"

            assertTrue(
                "Width error ${(errW * 100)}% exceeded 5% ($info)",
                errW <= 0.05f
            )
            assertTrue(
                "Height error ${(errH * 100)}% exceeded 5% ($info)",
                errH <= 0.05f
            )
            assertTrue(
                "Depth error ${(errD * 100)}% exceeded 5% ($info)",
                errD <= 0.05f
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `specular cleaner preserves calibrated intrinsics and retains glossy pixel confidence`() {
        val w = 8
        val h = 8
        val depths = FloatArray(w * h) { 1.8f }
        val conf = FloatArray(w * h) { 0.85f }
        val colors = IntArray(w * h) { packArgb(80, 120, 160) }
        // Glossy specular patch in center (high luma, low chroma)
        colors[3 * w + 3] = packArgb(250, 248, 246)
        colors[3 * w + 4] = packArgb(252, 252, 250)
        val intr = CameraIntrinsics(width = w, height = h, fx = 140f, fy = 140f, cx = 3.5f, cy = 4.2f)
        val input = DepthMap(
            width = w,
            height = h,
            depthsMeters = depths,
            confidence = conf,
            colorRgb = colors,
            intrinsics = intr,
            scaleFactor = 1.73f,
            shiftFactor = 0.19f,
            arPointCorrespondences = 24
        )
        val (cleaned, count) = SpecularCleaner.cleanDepthMap(input)
        assertEquals(2, count)
        assertEquals(intr, cleaned.intrinsics)
        assertEquals(1.73f, cleaned.scaleFactor, 1e-5f)
        assertEquals(0.19f, cleaned.shiftFactor, 1e-5f)
        assertEquals(24, cleaned.arPointCorrespondences)
        assertTrue(cleaned.confidence[3 * w + 3] >= 0.25f)
    }

    @Test
    fun `mesh builder flips inverted component triangles toward observing camera`() {
        val positions = floatArrayOf(
            0f, 0f, 0f,
            1f, 0f, 0f,
            0f, 1f, 0f
        )
        // Intentionally inverted CW winding facing -Z while camera is at +Z (0.3, 0.3, 2.0)
        val indices = intArrayOf(0, 2, 1)
        val builder = MeshBuilder()
        builder.enforceCameraFacingWinding(positions, indices, listOf(Vec3(0.3f, 0.3f, 2.0f)))
        val normals = builder.computeSmoothNormals(positions, indices)
        assertTrue("Expected flipped winding to point +Z toward camera, got nz=${normals[2]}", normals[2] > 0.9f)
    }

    @Test
    fun `mesh builder enforces consistent CCW half-edge winding and repairs inside-out mesh relative to camera center`() {
        // Quad made of 2 shared-edge triangles where tri 0 is CW (-Z) and tri 1 is CCW (+Z)
        // plus a third adjacent triangle also CW (-Z) so majority is inverted
        val positions = floatArrayOf(
            0f, 0f, 0f, // 0
            1f, 0f, 0f, // 1
            1f, 1f, 0f, // 2
            0f, 1f, 0f, // 3
            2f, 0f, 0f  // 4
        )
        val mixedIndices = intArrayOf(
            0, 2, 1, // CW (-Z)
            0, 2, 3, // CCW (+Z) -> inconsistent with tri 0 across shared edge (0,2)!
            1, 2, 4  // CCW (+Z) -> wait: (1,2) in tri0 after flip is 2->1, in tri2 is 1->2
        )
        val rawMesh = CanonicalMesh(
            name = "MixedWindingSheet",
            positions = positions,
            normals = FloatArray(positions.size),
            colors = FloatArray(positions.size) { 0.8f },
            uvs = FloatArray((positions.size / 3) * 2),
            indices = mixedIndices
        )
        val builder = MeshBuilder()
        val fixed = builder.postProcessMesh(rawMesh, cameraCenter = Vec3(0.8f, 0.4f, 2.5f))
        assertTrue(fixed.validateIntegrity().isValid)
        val faceNormals = builder.calculateFaceNormals(fixed.positions, fixed.indices)
        for (t in 0 until fixed.triangleCount) {
            val nz = faceNormals[t * 3 + 2]
            assertTrue("Expected triangle $t to face +Z camera center after CCW pass, got nz=$nz", nz > 0.9f)
        }
    }

    @Test
    fun `face rig engine builds real triangulated mesh from landmarks without fake oval`() {
        // Build a synthetic 2x3 landmark grid with explicit tessellation edges
        val landmarks = listOf(
            Vec3(0.40f, 0.40f, -0.02f),
            Vec3(0.50f, 0.40f, -0.05f),
            Vec3(0.60f, 0.40f, -0.02f),
            Vec3(0.40f, 0.60f, -0.01f),
            Vec3(0.50f, 0.60f, -0.04f),
            Vec3(0.60f, 0.60f, -0.01f),
            // Include enough points for anchor indices fallback check
            Vec3(0.42f, 0.48f, -0.03f),
            Vec3(0.58f, 0.48f, -0.03f),
            Vec3(0.45f, 0.55f, -0.02f),
            Vec3(0.55f, 0.55f, -0.02f),
            Vec3(0.45f, 0.35f, -0.02f),
            Vec3(0.55f, 0.35f, -0.02f),
            Vec3(0.35f, 0.50f, 0.01f),
            Vec3(0.65f, 0.50f, 0.01f),
            Vec3(0.50f, 0.50f, -0.06f),
            Vec3(0.50f, 0.65f, 0.00f)
        )
        val edges = listOf(
            0 to 1, 1 to 4, 4 to 0,
            1 to 2, 2 to 5, 5 to 1,
            0 to 3, 3 to 4,
            1 to 5, 4 to 5
        )
        val measurement = MediaPipeFaceMeasurement(
            landmarks = landmarks,
            blendshapes = FaceBlendshapes(jawOpen = 0.55f),
            headYawDeg = 4f,
            headPitchDeg = -2f,
            headRollDeg = 1f,
            connections = edges
        )
        val result = FaceRigEngine(MeshBuilder()).buildFromMeasurement(measurement)
        assertTrue(result.sample.isMediaPipeMeasured)
        assertEquals(landmarks.size, result.sample.landmarkCount)
        assertEquals(landmarks.size, result.mesh.vertexCount)
        assertEquals(4, result.mesh.triangleCount) // 4 valid 3-cliques: (0,1,4), (0,3,4), (1,2,5), (1,4,5)
        assertTrue(result.mesh.validateIntegrity().isValid)
    }

    private fun intersectRayAabb(origin: Vec3, dir: Vec3, bMin: Vec3, bMax: Vec3): Float? {
        var tMin = 0f
        var tMax = Float.POSITIVE_INFINITY

        val axes = listOf(
            Triple(origin.x, dir.x, bMin.x to bMax.x),
            Triple(origin.y, dir.y, bMin.y to bMax.y),
            Triple(origin.z, dir.z, bMin.z to bMax.z)
        )
        for ((o, d, bounds) in axes) {
            if (abs(d) < 1e-7f) {
                if (o < bounds.first || o > bounds.second) return null
            } else {
                var t1 = (bounds.first - o) / d
                var t2 = (bounds.second - o) / d
                if (t1 > t2) {
                    val tmp = t1; t1 = t2; t2 = tmp
                }
                tMin = max(tMin, t1)
                tMax = min(tMax, t2)
                if (tMin > tMax) return null
            }
        }
        return if (tMax >= 0f) tMin else null
    }

    private fun lookAtPose(eye: Vec3, target: Vec3, timestampMs: Long): CameraPose {
        // Camera forward is -Z, up is near +Y, right is +X
        val forward = (target - eye).normalized()
        val worldUp = if (abs(forward.y) > 0.95f) Vec3(0f, 0f, -1f) else Vec3(0f, 1f, 0f)
        val right = forward.cross(worldUp).normalized()
        val up = right.cross(forward).normalized()
        // Basis columns of camera->world rotation: [right, up, -forward]
        val m00 = right.x; val m01 = up.x; val m02 = -forward.x
        val m10 = right.y; val m11 = up.y; val m12 = -forward.y
        val m20 = right.z; val m21 = up.z; val m22 = -forward.z

        val trace = m00 + m11 + m22
        val qx: Float
        val qy: Float
        val qz: Float
        val qw: Float
        if (trace > 0f) {
            val s = sqrt(trace + 1f) * 2f
            qw = 0.25f * s
            qx = (m21 - m12) / s
            qy = (m02 - m20) / s
            qz = (m10 - m01) / s
        } else if (m00 > m11 && m00 > m22) {
            val s = sqrt(1f + m00 - m11 - m22) * 2f
            qw = (m21 - m12) / s
            qx = 0.25f * s
            qy = (m01 + m10) / s
            qz = (m02 + m20) / s
        } else if (m11 > m22) {
            val s = sqrt(1f + m11 - m00 - m22) * 2f
            qw = (m02 - m20) / s
            qx = (m01 + m10) / s
            qy = 0.25f * s
            qz = (m12 + m21) / s
        } else {
            val s = sqrt(1f + m22 - m00 - m11) * 2f
            qw = (m10 - m01) / s
            qx = (m02 + m20) / s
            qy = (m12 + m21) / s
            qz = 0.25f * s
        }

        return CameraPose(
            position = eye,
            qx = qx,
            qy = qy,
            qz = qz,
            qw = qw,
            isArCoreTracked = true,
            timestampMs = timestampMs
        )
    }
}
