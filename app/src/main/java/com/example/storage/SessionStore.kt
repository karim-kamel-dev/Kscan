package com.example.storage

import android.content.Context
import com.example.model.CameraIntrinsics
import com.example.model.CameraPose
import com.example.model.CaptureMode
import com.example.model.CapturedFrame
import com.example.model.DepthMap
import com.example.model.ExportFormat
import com.example.model.FrameQualityReport
import com.example.model.MeshSummary
import com.example.model.ScanSession
import com.example.model.ScanType
import com.example.model.Vec3
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Auto-saves and loads capture sessions, keyframes, camera poses, and binary depth maps on disk.
 * Uses atomic temp-file writes and pure binary DataOutputStream serialization for fast,
 * zero-dependency offline persistence across app restarts.
 */
class SessionStore(private val baseFilesDir: File) {

    constructor(context: Context) : this(context.filesDir)

    private val rootDir: File by lazy {
        File(baseFilesDir, "scan_sessions").apply { mkdirs() }
    }
    private val exportsRootDir: File by lazy {
        File(baseFilesDir, "exports").apply { mkdirs() }
    }
    private val ioMutex = Mutex()

    fun getExportsDir(): File = exportsRootDir

    fun getSessionDir(sessionId: String): File =
        File(rootDir, sessionId).apply { mkdirs() }

    suspend fun saveSession(session: ScanSession) = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val dir = getSessionDir(session.sessionId)
            val tmpFile = File(dir, "session.mc3d.tmp")
            val targetFile = File(dir, "session.mc3d")
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmpFile))).use { out ->
                writeSession(out, session)
            }
            if (targetFile.exists()) targetFile.delete()
            tmpFile.renameTo(targetFile)
        }
    }

    suspend fun saveDepthMap(sessionId: String, fileName: String, depthMap: DepthMap) =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                val dir = getSessionDir(sessionId)
                val file = File(dir, fileName)
                DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { out ->
                    out.writeInt(MAGIC_DEPTH_V2)
                    out.writeInt(depthMap.width)
                    out.writeInt(depthMap.height)
                    out.writeFloat(depthMap.intrinsics.fx)
                    out.writeFloat(depthMap.intrinsics.fy)
                    out.writeFloat(depthMap.intrinsics.cx)
                    out.writeFloat(depthMap.intrinsics.cy)
                    out.writeFloat(depthMap.scaleFactor)
                    out.writeFloat(depthMap.shiftFactor)
                    out.writeInt(depthMap.arPointCorrespondences)
                    val count = depthMap.width * depthMap.height
                    for (i in 0 until count) out.writeFloat(depthMap.depthsMeters[i])
                    for (i in 0 until count) out.writeFloat(depthMap.confidence[i])
                    for (i in 0 until count) out.writeInt(depthMap.colorRgb[i])
                }
            }
        }

    suspend fun loadDepthMap(sessionId: String, fileName: String): DepthMap? =
        withContext(Dispatchers.IO) {
            val file = File(getSessionDir(sessionId), fileName)
            if (!file.exists()) return@withContext null
            runCatching {
                DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
                    val magic = input.readInt()
                    if (magic != MAGIC_DEPTH && magic != MAGIC_DEPTH_V2) return@runCatching null
                    val w = input.readInt()
                    val h = input.readInt()
                    val count = w * h
                    if (w <= 0 || h <= 0 || count > 2_000_000) return@runCatching null
                    val intrinsics: CameraIntrinsics
                    val scaleFactor: Float
                    val shiftFactor: Float
                    val arCount: Int
                    if (magic == MAGIC_DEPTH_V2) {
                        intrinsics = CameraIntrinsics(
                            width = w,
                            height = h,
                            fx = input.readFloat(),
                            fy = input.readFloat(),
                            cx = input.readFloat(),
                            cy = input.readFloat()
                        )
                        scaleFactor = input.readFloat()
                        shiftFactor = input.readFloat()
                        arCount = input.readInt()
                    } else {
                        intrinsics = CameraIntrinsics(w, h)
                        scaleFactor = 1f
                        shiftFactor = 0f
                        arCount = 0
                    }
                    val depths = FloatArray(count) { input.readFloat() }
                    val conf = FloatArray(count) { input.readFloat() }
                    val colors = IntArray(count) { input.readInt() }
                    DepthMap(
                        width = w,
                        height = h,
                        depthsMeters = depths,
                        confidence = conf,
                        colorRgb = colors,
                        intrinsics = intrinsics,
                        scaleFactor = scaleFactor,
                        shiftFactor = shiftFactor,
                        arPointCorrespondences = arCount
                    )
                }
            }.getOrNull()
        }

    suspend fun loadAllSessions(): List<ScanSession> = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val dirs = rootDir.listFiles { f -> f.isDirectory } ?: return@withLock emptyList()
            dirs.mapNotNull { dir ->
                val file = File(dir, "session.mc3d")
                if (!file.exists()) null
                else runCatching {
                    DataInputStream(BufferedInputStream(FileInputStream(file))).use { readSession(it) }
                }.getOrNull()
            }.sortedByDescending { it.updatedAtMs }
        }
    }

    suspend fun loadSession(sessionId: String): ScanSession? = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            val file = File(getSessionDir(sessionId), "session.mc3d")
            if (!file.exists()) return@withLock null
            runCatching {
                DataInputStream(BufferedInputStream(FileInputStream(file))).use { readSession(it) }
            }.getOrNull()
        }
    }

    suspend fun deleteSession(sessionId: String) = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            File(rootDir, sessionId).deleteRecursively()
        }
    }

    private fun writeSession(out: DataOutputStream, session: ScanSession) {
        out.writeInt(MAGIC_SESSION)
        out.writeInt(2) // schema version
        out.writeUTF(session.sessionId)
        out.writeUTF(session.title)
        out.writeUTF(session.scanType.name)
        out.writeUTF(session.captureMode.name)
        out.writeLong(session.createdAtMs)
        out.writeLong(session.updatedAtMs)
        out.writeBoolean(session.specularCleanupEnabled)
        out.writeBoolean(session.domeLocked)
        out.writeFloat(session.metricScaleFactor)

        out.writeBoolean(session.domeAnchorPose != null)
        session.domeAnchorPose?.let { writePose(out, it) }

        out.writeInt(session.multiViewGridCounts.size)
        session.multiViewGridCounts.forEach { (cell, count) ->
            out.writeInt(cell)
            out.writeInt(count)
        }

        out.writeBoolean(session.lastBuiltMeshStats != null)
        session.lastBuiltMeshStats?.let { s ->
            out.writeInt(s.vertexCount)
            out.writeInt(s.triangleCount)
            out.writeFloat(s.widthMeters)
            out.writeFloat(s.heightMeters)
            out.writeFloat(s.depthMeters)
            out.writeBoolean(s.floorAlignedAtYZero)
            out.writeInt(s.detectedWallPlanes)
            out.writeFloat(s.normalConsistencyRatio)
            out.writeLong(s.buildDurationMs)
            out.writeInt(s.framesUsed)
            out.writeInt(s.coveragePercent)
            out.writeInt(s.holesFilled)
            out.writeUTF(s.depthSource)
        }

        out.writeInt(session.exportedFiles.size)
        session.exportedFiles.forEach { (fmt, path) ->
            out.writeUTF(fmt.name)
            out.writeUTF(path)
        }

        out.writeInt(session.frames.size)
        session.frames.forEach { f ->
            out.writeUTF(f.id)
            out.writeLong(f.timestampMs)
            out.writeUTF(f.captureMode.name)
            writePose(out, f.pose)
            out.writeFloat(f.quality.sharpnessScore)
            out.writeBoolean(f.quality.isBlurry)
            out.writeFloat(f.quality.meanLuminance)
            out.writeBoolean(f.quality.isPoorLighting)
            out.writeFloat(f.quality.specularRatio)
            out.writeUTF(f.quality.warningMessage ?: "")
            out.writeBoolean(f.specularCleaned)
            out.writeInt(f.depthWidth)
            out.writeInt(f.depthHeight)
            out.writeUTF(f.depthFileName)
            out.writeUTF(f.previewImagePath ?: "")
            out.writeInt(f.coveredGridCells.size)
            f.coveredGridCells.forEach { out.writeInt(it) }
        }
    }

    private fun readSession(input: DataInputStream): ScanSession? {
        if (input.readInt() != MAGIC_SESSION) return null
        val version = input.readInt() // schema version
        val sessionId = input.readUTF()
        val title = input.readUTF()
        val scanType = ScanType.valueOf(input.readUTF())
        val captureMode = CaptureMode.valueOf(input.readUTF())
        val createdAtMs = input.readLong()
        val updatedAtMs = input.readLong()
        val specularEnabled = input.readBoolean()
        val domeLocked = input.readBoolean()
        val metricScale = input.readFloat()
        val anchorPose = if (input.readBoolean()) readPose(input, version) else null

        val gridSize = input.readInt()
        val gridCounts = LinkedHashMap<Int, Int>(gridSize)
        repeat(gridSize) {
            gridCounts[input.readInt()] = input.readInt()
        }

        val stats = if (input.readBoolean()) {
            MeshSummary(
                vertexCount = input.readInt(),
                triangleCount = input.readInt(),
                widthMeters = input.readFloat(),
                heightMeters = input.readFloat(),
                depthMeters = input.readFloat(),
                floorAlignedAtYZero = input.readBoolean(),
                detectedWallPlanes = input.readInt(),
                normalConsistencyRatio = input.readFloat(),
                buildDurationMs = input.readLong(),
                framesUsed = if (version >= 2) input.readInt() else 0,
                coveragePercent = if (version >= 2) input.readInt() else 0,
                holesFilled = if (version >= 2) input.readInt() else 0,
                depthSource = if (version >= 2) input.readUTF() else "AI depth + ARCore scale"
            )
        } else null

        val expSize = input.readInt()
        val exports = LinkedHashMap<ExportFormat, String>(expSize)
        repeat(expSize) {
            val fmt = ExportFormat.valueOf(input.readUTF())
            exports[fmt] = input.readUTF()
        }

        val frameCount = input.readInt()
        val frames = ArrayList<CapturedFrame>(frameCount)
        repeat(frameCount) {
            val id = input.readUTF()
            val ts = input.readLong()
            val mode = CaptureMode.valueOf(input.readUTF())
            val pose = readPose(input, version)
            val sharpness = input.readFloat()
            val isBlurry = input.readBoolean()
            val meanLum = input.readFloat()
            val poorLight = input.readBoolean()
            val specRatio = input.readFloat()
            val warnRaw = input.readUTF()
            val specCleaned = input.readBoolean()
            val dw = input.readInt()
            val dh = input.readInt()
            val depthFile = input.readUTF()
            val previewRaw = input.readUTF()
            val cellCount = input.readInt()
            val cells = List(cellCount) { input.readInt() }

            frames.add(
                CapturedFrame(
                    id = id,
                    timestampMs = ts,
                    captureMode = mode,
                    pose = pose,
                    quality = FrameQualityReport(
                        sharpnessScore = sharpness,
                        isBlurry = isBlurry,
                        meanLuminance = meanLum,
                        isPoorLighting = poorLight,
                        specularRatio = specRatio,
                        warningMessage = warnRaw.ifEmpty { null }
                    ),
                    specularCleaned = specCleaned,
                    depthWidth = dw,
                    depthHeight = dh,
                    depthFileName = depthFile,
                    previewImagePath = previewRaw.ifEmpty { null },
                    coveredGridCells = cells
                )
            )
        }

        return ScanSession(
            sessionId = sessionId,
            title = title,
            scanType = scanType,
            captureMode = captureMode,
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs,
            frames = frames,
            multiViewGridCounts = gridCounts,
            specularCleanupEnabled = specularEnabled,
            domeLocked = domeLocked,
            domeAnchorPose = anchorPose,
            metricScaleFactor = metricScale,
            lastBuiltMeshStats = stats,
            exportedFiles = exports
        )
    }

    private fun writePose(out: DataOutputStream, pose: CameraPose) {
        out.writeFloat(pose.position.x)
        out.writeFloat(pose.position.y)
        out.writeFloat(pose.position.z)
        out.writeFloat(pose.qx)
        out.writeFloat(pose.qy)
        out.writeFloat(pose.qz)
        out.writeFloat(pose.qw)
        out.writeFloat(pose.yawDeg)
        out.writeFloat(pose.pitchDeg)
        out.writeFloat(pose.rollDeg)
        out.writeBoolean(pose.isArCoreTracked)
        out.writeLong(pose.timestampMs)
    }

    private fun readPose(input: DataInputStream, version: Int): CameraPose {
        val x = input.readFloat()
        val y = input.readFloat()
        val z = input.readFloat()
        val qx = if (version >= 2) input.readFloat() else 0f
        val qy = if (version >= 2) input.readFloat() else 0f
        val qz = if (version >= 2) input.readFloat() else 0f
        val qw = if (version >= 2) input.readFloat() else 1f
        val yaw = input.readFloat()
        val pitch = input.readFloat()
        val roll = input.readFloat()
        val tracked = if (version >= 2) input.readBoolean() else false
        val ts = input.readLong()
        return CameraPose(
            position = Vec3(x, y, z),
            qx = qx,
            qy = qy,
            qz = qz,
            qw = qw,
            yawDeg = yaw,
            pitchDeg = pitch,
            rollDeg = roll,
            isArCoreTracked = tracked,
            timestampMs = ts
        )
    }

    companion object {
        private const val MAGIC_DEPTH = 0x4D433344    // "MC3D"
        private const val MAGIC_DEPTH_V2 = 0x4D433345 // "MC3E" (includes intrinsics & calibration)
        private const val MAGIC_SESSION = 0x4D43534E  // "MCSN"
    }
}
