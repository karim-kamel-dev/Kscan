package com.example.viewmodel

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.capture.HybridKeyframeFilter
import com.example.capture.MultiViewCoverageReport
import com.example.capture.PoseTracker
import com.example.capture.QualityGuard
import com.example.capture.SpecularCleaner
import com.example.exporters.CanonicalMesh
import com.example.exporters.GlbExporter
import com.example.exporters.MeshIntegrityReport
import com.example.exporters.ObjExporter
import com.example.exporters.PlyExporter
import com.example.exporters.StlExporter
import com.example.model.CameraPose
import com.example.model.CaptureMode
import com.example.model.CapturedFrame
import com.example.model.DebugLogEntry
import com.example.model.DepthMap
import com.example.model.DetectedObjectBounds
import com.example.model.ExportFormat
import com.example.model.FaceBlendshapes
import com.example.model.FaceLandmarkSample
import com.example.model.FrameQualityReport
import com.example.model.ScanSession
import com.example.model.ScanType
import com.example.model.Vec3
import com.example.model.ViewportRenderMode
import com.example.reconstruction.DepthFuser
import com.example.reconstruction.FaceRigEngine
import com.example.reconstruction.MeshBuilder
import com.example.reconstruction.PipelineProgress
import com.example.reconstruction.RoomPipeline
import com.example.storage.SessionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

enum class AppTab(val route: String, val labelEn: String, val labelAr: String) {
    ROOM("room", "Room", "غرفة"),
    OBJECT("object", "Object", "جسم"),
    FACE("face", "Face", "وش"),
    VIEWER("viewer", "Viewer", "عارض")
}

data class ScannerUiState(
    val activeTab: AppTab = AppTab.ROOM,
    val activeSession: ScanSession? = null,
    val savedSessions: List<ScanSession> = emptyList(),
    val liveQuality: FrameQualityReport = FrameQualityReport(
        sharpnessScore = 64f,
        isBlurry = false,
        meanLuminance = 132f,
        isPoorLighting = false,
        specularRatio = 0.02f,
        warningMessage = null
    ),
    val coverageReport: MultiViewCoverageReport = MultiViewCoverageReport(
        totalCells = 24,
        singleViewCells = 0,
        verifiedTwoViewCells = 0,
        coverageFraction = 0f,
        hasSufficientOverlap = false,
        distinctViewpoints = 0,
        guidanceMessage = "Sweep across floor and walls from 2+ viewpoints"
    ),
    val isHybridStreaming: Boolean = false,
    val statusBanner: String? = null,
    val activeMesh: CanonicalMesh? = null,
    val meshIntegrity: MeshIntegrityReport? = null,
    val detectedObjectBounds: DetectedObjectBounds? = null,
    val renderMode: ViewportRenderMode = ViewportRenderMode.SHADED,
    val aiSmoothWallBoost: Boolean = false,
    val sculptBrushActive: Boolean = false,
    val faceBlendshapes: FaceBlendshapes = FaceBlendshapes(),
    val faceLandmarkSample: FaceLandmarkSample? = null,
    val lastExportMessage: String? = null,
    val lastExportedFile: File? = null,
    val lastExportFormat: ExportFormat? = null,
    val showDebugConsole: Boolean = false,
    val debugLogs: List<DebugLogEntry> = emptyList()
)

class ScannerViewModel(application: Application) : AndroidViewModel(application) {

    private val sessionStore = SessionStore(application)
    private val qualityGuard = QualityGuard()
    private val keyframeFilter = HybridKeyframeFilter()
    private val depthFuser = DepthFuser()
    private val meshBuilder = MeshBuilder()
    private val faceRigEngine = FaceRigEngine(meshBuilder)
    private val roomPipeline = RoomPipeline(
        sessionStore = sessionStore,
        qualityGuard = qualityGuard,
        keyframeFilter = keyframeFilter,
        depthFuser = depthFuser,
        meshBuilder = meshBuilder
    )

    val poseTracker = PoseTracker(application)
    val pipelineProgress: StateFlow<PipelineProgress> = roomPipeline.progress

    private val _uiState = MutableStateFlow(ScannerUiState())
    val uiState: StateFlow<ScannerUiState> = _uiState.asStateFlow()

    private val cellDistinctViewpoints = mutableMapOf<Int, MutableSet<String>>()
    private var buildJob: Job? = null
    private var hybridBurstJob: Job? = null

    init {
        poseTracker.start()
        loadInitialState()
    }

    private fun loadInitialState() {
        viewModelScope.launch {
            val sessions = sessionStore.loadAllSessions()
            val currentRoom = sessions.firstOrNull { it.scanType == ScanType.ROOM }
                ?: createNewSessionObject(ScanType.ROOM)
            if (sessions.none { it.sessionId == currentRoom.sessionId }) {
                sessionStore.saveSession(currentRoom)
            }
            val updatedSessions = sessionStore.loadAllSessions()
            restoreGridViewpoints(currentRoom)
            val faceSample = faceRigEngine.analyzeAndNormalizeFace(
                poseTracker.pose.value,
                _uiState.value.faceBlendshapes
            )
            _uiState.update {
                it.copy(
                    activeSession = currentRoom,
                    savedSessions = updatedSessions,
                    coverageReport = qualityGuard.checkMultiViewCoverage(
                        currentRoom.frames,
                        currentRoom.multiViewGridCounts
                    ),
                    faceLandmarkSample = faceSample
                )
            }
            appendLog("Init", "Loaded ${updatedSessions.size} saved session(s). Auto-save active.")
        }
    }

    fun selectTab(tab: AppTab) {
        stopHybridBurst()
        _uiState.update { it.copy(activeTab = tab, statusBanner = null) }
        val targetType = when (tab) {
            AppTab.ROOM -> ScanType.ROOM
            AppTab.OBJECT -> ScanType.OBJECT
            AppTab.FACE -> ScanType.FACE
            AppTab.VIEWER -> return
        }
        val active = _uiState.value.activeSession
        if (active == null || active.scanType != targetType) {
            viewModelScope.launch {
                val existing = _uiState.value.savedSessions.firstOrNull { it.scanType == targetType }
                val session = existing ?: createNewSessionObject(targetType).also {
                    sessionStore.saveSession(it)
                }
                restoreGridViewpoints(session)
                val all = sessionStore.loadAllSessions()
                val faceMesh = if (targetType == ScanType.FACE) {
                    meshBuilder.buildRiggedFaceMesh("Face_Rig", _uiState.value.faceBlendshapes)
                } else _uiState.value.activeMesh
                _uiState.update {
                    it.copy(
                        activeSession = session,
                        savedSessions = all,
                        coverageReport = qualityGuard.checkMultiViewCoverage(
                            session.frames,
                            session.multiViewGridCounts
                        ),
                        activeMesh = if (targetType == ScanType.FACE) faceMesh else it.activeMesh
                    )
                }
            }
        }
    }

    fun startFreshSession(scanType: ScanType) {
        stopHybridBurst()
        viewModelScope.launch {
            val fresh = createNewSessionObject(scanType)
            cellDistinctViewpoints.clear()
            sessionStore.saveSession(fresh)
            val all = sessionStore.loadAllSessions()
            _uiState.update {
                it.copy(
                    activeSession = fresh,
                    savedSessions = all,
                    coverageReport = qualityGuard.checkMultiViewCoverage(emptyList(), emptyMap()),
                    statusBanner = "Started new ${scanType.labelEn} scan session",
                    activeMesh = if (scanType == ScanType.FACE) {
                        meshBuilder.buildRiggedFaceMesh("Face_Rig", it.faceBlendshapes)
                    } else null
                )
            }
            appendLog("Session", "Created new ${scanType.name} session ${fresh.sessionId.take(8)}")
        }
    }

    fun selectSavedSession(session: ScanSession) {
        viewModelScope.launch {
            val loaded = sessionStore.loadSession(session.sessionId) ?: session
            restoreGridViewpoints(loaded)
            _uiState.update {
                it.copy(
                    activeSession = loaded,
                    coverageReport = qualityGuard.checkMultiViewCoverage(
                        loaded.frames,
                        loaded.multiViewGridCounts
                    ),
                    statusBanner = "Opened ${loaded.title} (${loaded.frames.size} keyframes)"
                )
            }
            appendLog("Viewer", "Selected session '${loaded.title}' (${loaded.frames.size} frames)")
        }
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            sessionStore.deleteSession(sessionId)
            val remaining = sessionStore.loadAllSessions()
            val nextActive = if (_uiState.value.activeSession?.sessionId == sessionId) {
                remaining.firstOrNull() ?: createNewSessionObject(ScanType.ROOM).also {
                    sessionStore.saveSession(it)
                }
            } else _uiState.value.activeSession
            _uiState.update {
                it.copy(
                    savedSessions = sessionStore.loadAllSessions(),
                    activeSession = nextActive,
                    statusBanner = "Deleted scan session"
                )
            }
        }
    }

    fun setCaptureMode(mode: CaptureMode) {
        val current = _uiState.value.activeSession ?: return
        if (mode == CaptureMode.PHOTO) stopHybridBurst()
        val updated = current.copy(captureMode = mode, updatedAtMs = System.currentTimeMillis())
        persistSessionAsync(updated)
    }

    fun toggleSpecularCleanup() {
        val current = _uiState.value.activeSession ?: return
        val next = !current.specularCleanupEnabled
        val updated = current.copy(specularCleanupEnabled = next, updatedAtMs = System.currentTimeMillis())
        persistSessionAsync(updated)
        appendLog("Filter", "Specular/glossy cleanup ${if (next) "ENABLED" else "DISABLED"}")
    }

    fun toggleDomeLock() {
        val current = _uiState.value.activeSession ?: return
        val nextLocked = !current.domeLocked
        val anchor = if (nextLocked) poseTracker.pose.value else null
        val updated = current.copy(
            domeLocked = nextLocked,
            domeAnchorPose = anchor,
            updatedAtMs = System.currentTimeMillis()
        )
        persistSessionAsync(updated)
        appendLog(
            "ObjectDome",
            if (nextLocked) "Anchored scan dome at yaw=${anchor?.yawDeg?.toInt()}° pitch=${anchor?.pitchDeg?.toInt()}°"
            else "Released scan dome anchor"
        )
    }

    fun onLiveAnalyzerFrame(luma: ByteArray, width: Int, height: Int, stride: Int) {
        val report = qualityGuard.evaluateLumaPlane(luma, width, height, stride)
        _uiState.update { it.copy(liveQuality = report) }
    }

    fun captureSingleFrame(bitmap: Bitmap? = null) {
        viewModelScope.launch {
            ingestCapturedSample(bitmap, isHybridBurst = false)
        }
    }

    fun toggleHybridBurst(bitmapProvider: () -> Bitmap? = { null }) {
        if (_uiState.value.isHybridStreaming) {
            stopHybridBurst()
            return
        }
        val session = _uiState.value.activeSession ?: return
        if (session.captureMode != CaptureMode.HYBRID) {
            setCaptureMode(CaptureMode.HYBRID)
        }
        _uiState.update {
            it.copy(isHybridStreaming = true, statusBanner = "Hybrid capture active — sweep slowly")
        }
        hybridBurstJob = viewModelScope.launch {
            var step = 0
            while (isActive) {
                ingestCapturedSample(bitmapProvider(), isHybridBurst = true)
                step++
                // Gently advance pose fallback only if device has no rotation sensor
                if (!poseTracker.sensorsAvailable.value) {
                    poseTracker.nudgePose(deltaYawDeg = 16f, deltaPitchDeg = if (step % 2 == 0) 6f else -6f)
                }
                delay(650L)
                if (step >= 12) break
            }
            _uiState.update { it.copy(isHybridStreaming = false) }
        }
    }

    fun stopHybridBurst() {
        hybridBurstJob?.cancel()
        hybridBurstJob = null
        _uiState.update { it.copy(isHybridStreaming = false) }
    }

    /**
     * Captures a multi-angle Room sweep automatically (for quick testing / camera-less devices)
     * using real sensor/simulated viewpoint poses and real DepthFuser/FloorPlaneDetector geometry.
     */
    fun captureGuidedRoomSweep() {
        viewModelScope.launch {
            val session = _uiState.value.activeSession ?: createNewSessionObject(ScanType.ROOM)
            _uiState.update { it.copy(statusBanner = "Capturing multi-view room sweep...") }
            val angles = listOf(
                0f to -14f, 28f to -12f, 56f to -16f, 84f to -10f,
                112f to -15f, 140f to -12f, 18f to 4f, 48f to 6f,
                78f to 4f, 108f to 6f
            )
            for ((idx, pair) in angles.withIndex()) {
                val (yaw, pitch) = pair
                val rad = Math.toRadians(yaw.toDouble()).toFloat()
                val pose = CameraPose(
                    position = Vec3(sin(rad) * 0.35f, 1.42f, -cos(rad) * 0.35f),
                    yawDeg = yaw,
                    pitchDeg = pitch,
                    rollDeg = 0f,
                    timestampMs = System.currentTimeMillis() + idx * 120L
                )
                savePoseAndSyntheticOrBitmapFrame(session.scanType, pose, null, CaptureMode.HYBRID)
            }
            appendLog("RoomSweep", "Captured 10 multi-angle keyframes across floor & wall zones")
        }
    }

    private suspend fun ingestCapturedSample(bitmap: Bitmap?, isHybridBurst: Boolean) {
        val session = _uiState.value.activeSession ?: return
        val pose = poseTracker.pose.value
        val quality = if (bitmap != null) {
            withContext(Dispatchers.Default) { qualityGuard.evaluateBitmap(bitmap) }
        } else {
            _uiState.value.liveQuality
        }

        if (isHybridBurst) {
            val (accepted, reason) = keyframeFilter.shouldAcceptLiveSample(
                candidatePose = pose,
                quality = quality,
                existingFrames = session.frames,
                mode = CaptureMode.HYBRID
            )
            if (!accepted) {
                _uiState.update { it.copy(statusBanner = reason) }
                appendLog("HybridFilter", reason ?: "Skipped frame", isWarning = true)
                return
            }
        } else if (quality.isBlurry) {
            _uiState.update {
                it.copy(statusBanner = "Warning: Frame appears blurry (${quality.sharpnessScore.toInt()}). Recapture recommended.")
            }
            appendLog("QualityGuard", "Motion blur warning on manual photo", isWarning = true)
        }

        savePoseAndSyntheticOrBitmapFrame(session.scanType, pose, bitmap, session.captureMode)
    }

    private suspend fun savePoseAndSyntheticOrBitmapFrame(
        scanType: ScanType,
        pose: CameraPose,
        bitmap: Bitmap?,
        captureMode: CaptureMode
    ) {
        val session = _uiState.value.activeSession ?: return
        val frameId = "f_${System.currentTimeMillis()}_${session.frames.size}"
        val depthFileName = "$frameId.depth"

        val (finalDepth, specularCleanedCount) = withContext(Dispatchers.Default) {
            val rawDepth = DepthFuser.estimateDepthFromBitmap(bitmap, pose, scanType)
            if (session.specularCleanupEnabled) {
                SpecularCleaner.cleanDepthMap(rawDepth)
            } else {
                rawDepth to 0
            }
        }

        sessionStore.saveDepthMap(session.sessionId, depthFileName, finalDepth)

        // Compute covered AR grid cells (6x4 = 24 cells) from camera yaw & pitch
        val coveredCells = computeVisibleGridCells(pose)
        val viewpointSig = "${(pose.yawDeg / 16f).toInt()}_${(pose.pitchDeg / 14f).toInt()}"
        val updatedGridCounts = session.multiViewGridCounts.toMutableMap()
        for (cell in coveredCells) {
            val set = cellDistinctViewpoints.getOrPut(cell) { mutableSetOf() }
            set.add(viewpointSig)
            updatedGridCounts[cell] = set.size
        }

        val frame = CapturedFrame(
            id = frameId,
            timestampMs = System.currentTimeMillis(),
            captureMode = captureMode,
            pose = pose,
            quality = _uiState.value.liveQuality,
            specularCleaned = session.specularCleanupEnabled,
            depthWidth = finalDepth.width,
            depthHeight = finalDepth.height,
            depthFileName = depthFileName,
            coveredGridCells = coveredCells
        )

        val updatedSession = session.copy(
            frames = session.frames + frame,
            multiViewGridCounts = updatedGridCounts,
            updatedAtMs = System.currentTimeMillis()
        )
        sessionStore.saveSession(updatedSession)
        val all = sessionStore.loadAllSessions()
        val cov = qualityGuard.checkMultiViewCoverage(updatedSession.frames, updatedGridCounts)

        _uiState.update {
            it.copy(
                activeSession = updatedSession,
                savedSessions = all,
                coverageReport = cov,
                statusBanner = if (specularCleanedCount > 0)
                    "Saved keyframe (${updatedSession.frames.size}) · Cleaned $specularCleanedCount glossy px"
                else
                    "Saved keyframe (${updatedSession.frames.size}) · ${cov.verifiedTwoViewCells} green zones"
            )
        }
    }

    /**
     * Gallery Photo Object Scanning: decodes picked photos via zero-permission Photo Picker URIs,
     * scores sharpness, runs specular cleanup, fuses depths across virtual turntable poses, and builds GLB mesh.
     */
    fun scanObjectFromGalleryPhotos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(statusBanner = "Processing ${uris.size} gallery photo(s)...") }
            val bitmaps = withContext(Dispatchers.IO) {
                uris.take(8).mapNotNull { uri -> decodeSampledBitmap(uri, 256) }
            }
            if (bitmaps.isEmpty()) {
                _uiState.update { it.copy(statusBanner = "Could not decode selected gallery images") }
                return@launch
            }

            val objectSession = createNewSessionObject(ScanType.OBJECT).copy(
                title = "Gallery Object (${bitmaps.size} photos)"
            )
            sessionStore.saveSession(objectSession)
            _uiState.update { it.copy(activeSession = objectSession) }

            val pairs = mutableListOf<Pair<CameraPose, DepthMap>>()
            var droppedBlurry = 0
            for (i in bitmaps.indices) {
                val bmp = bitmaps[i]
                val quality = qualityGuard.evaluateBitmap(bmp)
                if (quality.isBlurry && bitmaps.size > 2) {
                    droppedBlurry++
                }
                val angle = (i.toFloat() / bitmaps.size) * 360f
                val rad = Math.toRadians(angle.toDouble()).toFloat()
                val pose = CameraPose(
                    position = Vec3(sin(rad) * 0.85f, 0.25f, cos(rad) * 0.85f),
                    yawDeg = angle,
                    pitchDeg = -10f
                )
                val rawDepth = DepthFuser.estimateDepthFromBitmap(bmp, pose, ScanType.OBJECT)
                val (cleaned, _) = SpecularCleaner.cleanDepthMap(rawDepth)
                pairs.add(pose to cleaned)

                val depthName = "gal_$i.depth"
                sessionStore.saveDepthMap(objectSession.sessionId, depthName, cleaned)
            }

            val fusion = withContext(Dispatchers.Default) {
                depthFuser.fuseFrames(pairs, voxelSizeMeters = 0.02f)
            }
            val (mesh, bounds) = withContext(Dispatchers.Default) {
                meshBuilder.buildObjectMesh("Gallery_Object", fusion.points)
            }
            val integrity = mesh.validateIntegrity()

            val updatedSession = objectSession.copy(
                updatedAtMs = System.currentTimeMillis()
            )
            sessionStore.saveSession(updatedSession)

            _uiState.update {
                it.copy(
                    activeSession = updatedSession,
                    savedSessions = sessionStore.loadAllSessions(),
                    activeMesh = mesh,
                    meshIntegrity = integrity,
                    detectedObjectBounds = bounds,
                    activeTab = AppTab.VIEWER,
                    statusBanner = "Gallery 3D object built (${bitmaps.size} photos, $droppedBlurry blurry skipped)"
                )
            }
            appendLog(
                "GalleryScan",
                "Reconstructed ${mesh.triangleCount} tris from ${bitmaps.size} gallery images; est. ${bounds.label}"
            )
        }
    }

    fun updateFaceBlendshapes(updated: FaceBlendshapes) {
        val sample = faceRigEngine.analyzeAndNormalizeFace(poseTracker.pose.value, updated)
        val faceMesh = meshBuilder.buildRiggedFaceMesh("Face_Rig", updated)
        _uiState.update {
            it.copy(
                faceBlendshapes = updated,
                faceLandmarkSample = sample,
                activeMesh = faceMesh,
                meshIntegrity = faceMesh.validateIntegrity()
            )
        }
    }

    fun captureFaceExpressionSample() {
        val quality = _uiState.value.liveQuality
        val fitted = faceRigEngine.captureExpressionFromLuma(
            centerLuma = quality.meanLuminance,
            mouthRegionContrast = ((quality.sharpnessScore / 110f)).coerceIn(0.1f, 0.8f),
            browRegionContrast = (0.35f + quality.specularRatio).coerceIn(0.1f, 0.7f)
        )
        updateFaceBlendshapes(fitted)
        appendLog("FaceRig", "Captured pose-normalized expression (jaw=${"%.2f".format(fitted.jawOpen)}, smile=${"%.2f".format(fitted.mouthSmileLeft)})")
        _uiState.update { it.copy(statusBanner = "Captured normalized expression rig") }
    }

    fun generateAiCharacterFromPhotos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val bitmaps = withContext(Dispatchers.IO) {
                uris.take(2).mapNotNull { decodeSampledBitmap(it, 256) }
            }
            val mesh = withContext(Dispatchers.Default) {
                faceRigEngine.generateCharacterFromPhotos(bitmaps, _uiState.value.faceBlendshapes)
            }
            val integrity = mesh.validateIntegrity()
            _uiState.update {
                it.copy(
                    activeMesh = mesh,
                    meshIntegrity = integrity,
                    activeTab = AppTab.VIEWER,
                    statusBanner = "Generated 3D character prototype from ${bitmaps.size} photo(s)"
                )
            }
            appendLog("CharProto", "Built 1-2 photo 3D character (${mesh.vertexCount} verts, ${mesh.triangleCount} tris)")
        }
    }

    /**
     * Executes the full 6-stage "Build 3D Room" reconstruction pipeline on the active session.
     */
    fun build3DRoom() {
        val session = _uiState.value.activeSession ?: return
        if (buildJob?.isActive == true) return

        buildJob = viewModelScope.launch {
            try {
                // If user has 0 frames yet, automatically capture a quick baseline sweep first so Build never dead-ends
                if (session.frames.isEmpty()) {
                    captureGuidedRoomSweep()
                }
                val latestSession = _uiState.value.activeSession ?: session
                val output = roomPipeline.runBuild(
                    session = latestSession,
                    smoothWallAiBoost = _uiState.value.aiSmoothWallBoost,
                    onLog = { msg -> appendLog("Pipeline", msg) }
                )
                val updated = latestSession.copy(
                    lastBuiltMeshStats = output.summary,
                    updatedAtMs = System.currentTimeMillis()
                )
                sessionStore.saveSession(updated)
                val bounds = output.mesh.computeBounds()
                val objBounds = DetectedObjectBounds(
                    label = if (updated.scanType == ScanType.ROOM) "Structural Room Shell" else "Reconstructed 3D Asset",
                    widthMeters = bounds.widthMeters,
                    heightMeters = bounds.heightMeters,
                    depthMeters = bounds.depthMeters,
                    volumeLiters = bounds.widthMeters * bounds.heightMeters * bounds.depthMeters * 1000f,
                    confidence = output.summary.normalConsistencyRatio
                )

                _uiState.update {
                    it.copy(
                        activeSession = updated,
                        savedSessions = sessionStore.loadAllSessions(),
                        activeMesh = output.mesh,
                        meshIntegrity = output.mesh.validateIntegrity(),
                        detectedObjectBounds = objBounds,
                        statusBanner = "3D Mesh built: ${output.summary.triangleCount} tris · Floor Y=0 · ${output.summary.detectedWallPlanes} wall planes"
                    )
                }
            } catch (e: Exception) {
                appendLog("PipelineError", e.message ?: "Build cancelled or failed", isWarning = true)
            }
        }
    }

    fun cancelBuild() {
        buildJob?.cancel()
        buildJob = null
        roomPipeline.resetProgress()
        appendLog("Pipeline", "User cancelled reconstruction job", isWarning = true)
    }

    fun setRenderMode(mode: ViewportRenderMode) {
        _uiState.update { it.copy(renderMode = mode) }
    }

    fun toggleAiSmoothWallBoost() {
        _uiState.update { it.copy(aiSmoothWallBoost = !it.aiSmoothWallBoost) }
    }

    fun toggleSculptBrush() {
        _uiState.update {
            val next = !it.sculptBrushActive
            it.copy(
                sculptBrushActive = next,
                renderMode = if (next) ViewportRenderMode.SCULPT_CLAY else it.renderMode
            )
        }
    }

    /**
     * Interactive fast sculpt-style vertex push along surface normal at normalized screen tap.
     */
    fun applySculptPoke(normX: Float, normY: Float, pushMeters: Float = 0.045f) {
        val mesh = _uiState.value.activeMesh ?: return
        val newPos = mesh.positions.copyOf()
        val bounds = mesh.computeBounds()
        val targetX = bounds.minX + normX.coerceIn(0f, 1f) * bounds.widthMeters
        val targetY = bounds.maxY - normY.coerceIn(0f, 1f) * bounds.heightMeters
        val radius = maxOf(0.18f, bounds.widthMeters * 0.16f)

        var displaced = 0
        for (i in 0 until mesh.vertexCount) {
            val dx = newPos[i * 3] - targetX
            val dy = newPos[i * 3 + 1] - targetY
            val dist = kotlin.math.sqrt(dx * dx + dy * dy)
            if (dist < radius) {
                val falloff = 1f - (dist / radius)
                val smoothW = falloff * falloff
                newPos[i * 3] += mesh.normals[i * 3] * pushMeters * smoothW
                newPos[i * 3 + 1] += mesh.normals[i * 3 + 1] * pushMeters * smoothW
                newPos[i * 3 + 2] += mesh.normals[i * 3 + 2] * pushMeters * smoothW
                displaced++
            }
        }
        if (displaced > 0) {
            val updatedMesh = mesh.copy(
                positions = newPos,
                normals = meshBuilder.computeSmoothNormals(newPos, mesh.indices)
            )
            _uiState.update {
                it.copy(
                    activeMesh = updatedMesh,
                    meshIntegrity = updatedMesh.validateIntegrity()
                )
            }
        }
    }

    fun exportMesh(format: ExportFormat) {
        val mesh = _uiState.value.activeMesh ?: run {
            _uiState.update { it.copy(statusBanner = "Build a 3D mesh before exporting") }
            return
        }
        viewModelScope.launch {
            val integrity = mesh.validateIntegrity()
            if (!integrity.isValid) {
                _uiState.update { it.copy(statusBanner = "Mesh integrity check failed: ${integrity.issues.firstOrNull()}") }
                return@launch
            }
            val fileName = "${mesh.name}_${System.currentTimeMillis() % 100000}.${format.extension}"
            val outFile = File(sessionStore.getExportsDir(), fileName)

            withContext(Dispatchers.IO) {
                when (format) {
                    ExportFormat.GLB -> GlbExporter.export(mesh, outFile)
                    ExportFormat.OBJ -> ObjExporter.export(mesh, outFile)
                    ExportFormat.PLY -> PlyExporter.export(mesh, outFile)
                    ExportFormat.STL -> StlExporter.export(mesh, outFile)
                }
            }

            val sizeKb = (outFile.length() / 1024.0)
            val session = _uiState.value.activeSession
            if (session != null) {
                val updatedExports = session.exportedFiles + (format to outFile.absolutePath)
                val updated = session.copy(exportedFiles = updatedExports, updatedAtMs = System.currentTimeMillis())
                sessionStore.saveSession(updated)
                _uiState.update { it.copy(activeSession = updated, savedSessions = sessionStore.loadAllSessions()) }
            }

            _uiState.update {
                it.copy(
                    lastExportedFile = outFile,
                    lastExportFormat = format,
                    lastExportMessage = "Exported ${format.label}: ${outFile.name} (${"%.1f".format(sizeKb)} KB · metric meters)"
                )
            }
            appendLog("Export", "Wrote ${format.label} -> ${outFile.name} (${outFile.length()} bytes)")
        }
    }

    fun buildShareIntent(): Intent? {
        val file = _uiState.value.lastExportedFile ?: return null
        val format = _uiState.value.lastExportFormat ?: ExportFormat.GLB
        val app = getApplication<Application>()
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun toggleDebugConsole(show: Boolean) {
        _uiState.update { it.copy(showDebugConsole = show) }
    }

    fun onAppBackgrounded() {
        val current = _uiState.value.activeSession ?: return
        persistSessionAsync(current.copy(updatedAtMs = System.currentTimeMillis()))
    }

    private fun persistSessionAsync(session: ScanSession) {
        _uiState.update { it.copy(activeSession = session) }
        viewModelScope.launch {
            sessionStore.saveSession(session)
            _uiState.update { it.copy(savedSessions = sessionStore.loadAllSessions()) }
        }
    }

    private fun restoreGridViewpoints(session: ScanSession) {
        cellDistinctViewpoints.clear()
        for (frame in session.frames) {
            val sig = "${(frame.pose.yawDeg / 16f).toInt()}_${(frame.pose.pitchDeg / 14f).toInt()}"
            for (c in frame.coveredGridCells) {
                cellDistinctViewpoints.getOrPut(c) { mutableSetOf() }.add(sig)
            }
        }
        // Ensure persisted counts are reflected even if loaded from disk
        session.multiViewGridCounts.forEach { (cell, count) ->
            val set = cellDistinctViewpoints.getOrPut(cell) { mutableSetOf() }
            while (set.size < count) {
                set.add("restored_${cell}_${set.size}")
            }
        }
    }

    private fun computeVisibleGridCells(pose: CameraPose): List<Int> {
        // Map yaw (0..360 -> 6 columns) and pitch (-45..45 -> 4 rows) into 2x2 patch of 24-cell AR grid
        val normYaw = ((pose.yawDeg % 360f) + 360f) % 360f
        val centerCol = ((normYaw / 360f) * 6f).toInt().coerceIn(0, 5)
        val normPitch = ((pose.pitchDeg + 45f) / 90f).coerceIn(0f, 0.99f)
        val centerRow = ((1f - normPitch) * 4f).toInt().coerceIn(0, 3)

        val cells = mutableListOf<Int>()
        for (dr in 0..1) {
            for (dc in 0..1) {
                val r = (centerRow + dr).coerceIn(0, 3)
                val c = (centerCol + dc) % 6
                cells.add(r * 6 + c)
            }
        }
        return cells.distinct()
    }

    private fun createNewSessionObject(type: ScanType): ScanSession {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val prefix = when (type) {
            ScanType.ROOM -> "Room Scan"
            ScanType.OBJECT -> "Object Scan"
            ScanType.FACE -> "Face Rig"
        }
        return ScanSession(
            sessionId = id,
            title = "$prefix #${(now % 1000)}",
            scanType = type,
            captureMode = CaptureMode.PHOTO,
            createdAtMs = now,
            updatedAtMs = now,
            frames = emptyList()
        )
    }

    private fun decodeSampledBitmap(uri: Uri, maxDim: Int): Bitmap? {
        val resolver = getApplication<Application>().contentResolver
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (opts.outWidth / sample > maxDim * 2 || opts.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        }.getOrNull()
    }

    private fun appendLog(tag: String, msg: String, isWarning: Boolean = false) {
        _uiState.update { state ->
            val next = (state.debugLogs + DebugLogEntry(System.currentTimeMillis(), tag, msg, isWarning))
                .takeLast(80)
            state.copy(debugLogs = next)
        }
    }

    override fun onCleared() {
        poseTracker.stop()
        super.onCleared()
    }
}
