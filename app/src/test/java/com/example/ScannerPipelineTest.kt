package com.example

import com.example.capture.HybridKeyframeFilter
import com.example.capture.QualityGuard
import com.example.exporters.GlbExporter
import com.example.exporters.ObjExporter
import com.example.exporters.PlyExporter
import com.example.exporters.StlExporter
import com.example.model.CameraPose
import com.example.model.CaptureMode
import com.example.model.CapturedFrame
import com.example.model.FaceBlendshapes
import com.example.model.ScanSession
import com.example.model.ScanType
import com.example.model.Vec3
import com.example.reconstruction.DepthFuser
import com.example.reconstruction.FaceRigEngine
import com.example.reconstruction.MeshBuilder
import com.example.reconstruction.RoomPipeline
import com.example.storage.SessionStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.cos
import kotlin.math.sin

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
            CapturedFrame("1", 1L, CaptureMode.PHOTO, CameraPose(yawDeg = 0f), sharpReport, true, 48, 36, "f1.depth", coveredGridCells = listOf(0, 1, 2, 3)),
            CapturedFrame("2", 2L, CaptureMode.PHOTO, CameraPose(yawDeg = 28f), sharpReport, true, 48, 36, "f2.depth", coveredGridCells = listOf(0, 1, 2, 3)),
            CapturedFrame("3", 3L, CaptureMode.PHOTO, CameraPose(yawDeg = 55f), sharpReport, true, 48, 36, "f3.depth", coveredGridCells = listOf(2, 3, 4, 5))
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
            CapturedFrame("1", 10L, CaptureMode.HYBRID, CameraPose(yawDeg = 0f), sharp, false, 48, 36, "a"),
            CapturedFrame("2", 20L, CaptureMode.HYBRID, CameraPose(yawDeg = 1f), sharp, false, 48, 36, "b"),
            CapturedFrame("3", 30L, CaptureMode.HYBRID, CameraPose(yawDeg = 30f), blurry, false, 48, 36, "c"),
            CapturedFrame("4", 40L, CaptureMode.HYBRID, CameraPose(yawDeg = 35f), sharp, false, 48, 36, "d")
        )
        val result = HybridKeyframeFilter().filterSessionKeyframes(frames, maxKeyframes = 10)
        assertEquals(2, result.selectedFrames.size)
        assertEquals(1, result.droppedBlurryCount)
        assertEquals(1, result.droppedRedundantCount)
    }

    @Test
    fun `room pipeline builds floor aligned mesh and exports GLB OBJ PLY STL`() = runTest {
        val tempDir = Files.createTempDirectory("meshcraft_test").toFile()
        try {
            val store = SessionStore(tempDir)
            val sessionId = "test_room_session"
            val sharp = QualityGuard().evaluateLumaPlane(
                ByteArray(64 * 64) { if (it % 2 == 0) 200.toByte() else 50.toByte() },
                64,
                64
            )

            val frames = mutableListOf<CapturedFrame>()
            for (i in 0 until 6) {
                val yaw = i * 25f
                val rad = Math.toRadians(yaw.toDouble()).toFloat()
                val pose = CameraPose(
                    position = Vec3(sin(rad) * 0.3f, 1.4f, -cos(rad) * 0.3f),
                    yawDeg = yaw,
                    pitchDeg = -10f
                )
                val depth = DepthFuser.estimateDepthFromBitmap(null, pose, ScanType.ROOM)
                val fname = "frame_$i.depth"
                store.saveDepthMap(sessionId, fname, depth)
                frames.add(
                    CapturedFrame(
                        id = "f$i",
                        timestampMs = 1000L + i,
                        captureMode = CaptureMode.HYBRID,
                        pose = pose,
                        quality = sharp,
                        specularCleaned = true,
                        depthWidth = depth.width,
                        depthHeight = depth.height,
                        depthFileName = fname,
                        coveredGridCells = listOf(i, i + 1)
                    )
                )
            }

            val session = ScanSession(
                sessionId = sessionId,
                title = "Test Room",
                scanType = ScanType.ROOM,
                captureMode = CaptureMode.HYBRID,
                createdAtMs = 1000L,
                updatedAtMs = 2000L,
                frames = frames
            )
            store.saveSession(session)
            val reloaded = store.loadSession(sessionId)
            assertNotNull(reloaded)
            assertEquals(6, reloaded!!.frames.size)

            val pipeline = RoomPipeline(store)
            val output = pipeline.runBuild(reloaded, smoothWallAiBoost = true)
            val integrity = output.mesh.validateIntegrity()
            assertTrue(integrity.isValid)
            assertTrue(output.mesh.triangleCount > 50)
            assertTrue(output.summary.floorAlignedAtYZero)

            val outDir = File(tempDir, "exports").apply { mkdirs() }
            val glbFile = GlbExporter.export(output.mesh, File(outDir, "room.glb"))
            val objFile = ObjExporter.export(output.mesh, File(outDir, "room.obj"))
            val plyFile = PlyExporter.export(output.mesh, File(outDir, "room.ply"))
            val stlFile = StlExporter.export(output.mesh, File(outDir, "room.stl"))

            val glbBytes = glbFile.readBytes()
            val magic = ByteBuffer.wrap(glbBytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
            assertEquals(0x46546C67, magic) // "glTF"

            assertTrue(objFile.readText().contains("v "))
            assertTrue(plyFile.readText().startsWith("ply\n"))

            val stlBytes = stlFile.readBytes()
            val stlTriCount = ByteBuffer.wrap(stlBytes, 80, 4).order(ByteOrder.LITTLE_ENDIAN).int
            assertEquals(output.mesh.triangleCount, stlTriCount)
            assertEquals(84 + output.mesh.triangleCount * 50, stlBytes.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `face rig isolates fixed anchors and produces valid mesh`() {
        val engine = FaceRigEngine(MeshBuilder())
        val sample = engine.analyzeAndNormalizeFace(
            rawPose = CameraPose(yawDeg = 18f, pitchDeg = -8f, rollDeg = 4f),
            requestedBlendshapes = FaceBlendshapes(jawOpen = 0.7f, mouthSmileLeft = 0.8f, mouthSmileRight = 0.8f)
        )
        assertEquals(6, sample.fixedAnchors.size)
        assertEquals(7, sample.movablePoints.size)

        val mesh = MeshBuilder().buildRiggedFaceMesh("FaceTest", FaceBlendshapes(jawOpen = 0.6f))
        assertTrue(mesh.validateIntegrity().isValid)
    }
}
