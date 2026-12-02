package com.example.viewmodel

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.capture.HybridKeyframeFilter
import com.example.capture.MediaPipeFaceMeasurement
import com.example.capture.MediaPipeFaceTracker
import com.example.capture.MonocularDepthEstimator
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
import com.example.model.ArTrackingStatus
import com.example.model.CameraPose
import com.example.model.CaptureMode
import com.example.model.CapturedFrame
import com.example.model.DebugLogEntry
import com.example.model.DetectedObjectBounds
import com.example.model.ExportFormat
import com.example.model.FaceBlendshapes
import com.example.model.FaceLandmarkSample
import com.example.model.FrameQualityReport
import com.example.model.ScanSession
import com.example.model.ScanType
import com.example.model.ViewportRenderMode
import com.example.reconstruction.DepthFuser
import com.example.reconstruction.FaceRigEngine
import com.example.reconstruction.FusedPoint
import com.example.reconstruction.MeshBuilder
import com.example.reconstruction.PipelineProgress
import com.example.reconstruction.RoomPipeline
import com.example.storage.SessionStore
import com.example.ui.components.ArCoreCapturedSample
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
import java.util.concurrent.atomic.AtomicBoolean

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
    val depthSourceLabel: String = "AI depth + ARCore scale",
    val midasAccelerator: String = "Loading…",
    val liveQuality: FrameQualityReport = FrameQualityReport(
        sharpnessScore = 0f,
        isBlurry = false,
        meanLuminance = 0f,
        isPoorLighting = false,
        specularRatio = 0f,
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
    val debugShowPointCloud: Boolean = false,
    val debugShowNormals: Boolean = false,
    val debugShowBoundsAxes: Boolean = false,
    val activePointCloud: List<FusedPoint> = emptyList(),
    val faceBlendshapes: FaceBlendshapes = FaceBlendshapes(),
    val faceLandmarkSample: FaceLandmarkSample? = null,
    val lastFaceMeasurement: MediaPipeFaceMeasurement? = null,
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
    private val monocularDepthEstimator = MonocularDepthEstimator(application)
    private val mediaPipeFaceTracker = MediaPipeFaceTracker(application)

    private val roomPipeline = RoomPipeline(
        sessionStore = sessionStore,
        qualityGuard = qualityGuard,
        keyframeFilter = keyframeFilter,
        depthFuser = depthFuser,
        meshBuilder = meshBuilder
    )

    val poseTracker = PoseTracker()
    val pipelineProgress: StateFlow<PipelineProgress> = roomPipeline.progress

    private val _uiState = MutableStateFlow(ScannerUiState())
    val uiState: StateFlow<ScannerUiState> = _uiState.asStateFlow()

    private val cellDistinctViewpoints = mutableMapOf<Int, MutableSet<String>>()
    private var buildJob: Job? = null
    private var hybridBurstJob: Job? = null
    private val faceInferenceBusy = AtomicBoolean(false)
    private val depthCaptureBusy = AtomicBoolean(false)

    init {
        loadInitialState()
        preloadDepthModel()
    }

    fun isLowRamDevice(): Boolean {
        val rt = Runtime.getRuntime()
        val freeMb = (rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())) / (1024L * 1024L)
        return freeMb < 96L
    }

    private fun preloadDepthModel() {
        viewModelScope.launch {
            runCatching { monocularDepthEstimator.preload() }
                .onSuccess { accel ->
                    _uiState.update { it.copy(midasAccelerator = accel) }
                    appendLog("DepthModel", "MiDaS small ready ($accel, bundled offline)")
                }
                .onFailure { err ->
                    _uiState.update { it.copy(midasAccelerator = "Unavailable") }
                    appendLog("DepthModel", "MiDaS load failed: ${err.message}", isWarning = true)
                }
        }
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
            _uiState.update {
                it.copy(
                    activeSession = currentRoom,
                    savedSessions = updatedSessions,
                    coverageReport = qualityGuard.checkMultiViewCoverage(
                        currentRoom.frames,
                        currentRoom.multiViewGridCounts
                    ),
                    faceLandmarkSample = FaceLandmarkSample(
                        fixedAnchors = emptyList(),
                        movablePoints = emptyList(),
                        normalizedHeadYawDeg = 0f,
                        normalizedHeadPitchDeg = 0f,
                        normalizedHeadRollDeg = 0f,
                        landmarkCount = 0,
                        isMediaPipeMeasured = false,
                        statusText = "Point front camera at face for MediaPipe measurement"
                    )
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
                _uiState.update {
                    it.copy(
                        activeSession = session,
                        savedSessions = all,
                        coverageReport = qualityGuard.checkMultiViewCoverage(
                            session.frames,
                            session.multiViewGridCounts
                        )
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
                    activeMesh = null,
                    activePointCloud = emptyList(),
                    meshIntegrity = null,
                    detectedObjectBounds = null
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
                    activePointCloud = emptyList(),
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
        if (!current.domeLocked && poseTracker.trackingStatus.value != ArTrackingStatus.TRACKING) {
            _uiState.update { it.copy(statusBanner = "Cannot lock dome: ARCore tracking not active") }
            return
        }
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

    fun onArCoreCaptureRejected(reason: String) {
        _uiState.update { it.copy(statusBanner = reason) }
        appendLog("ARCore", reason, isWarning = true)
    }

    fun onArCoreSampleCaptured(sample: ArCoreCapturedSample) {
        if (!depthCaptureBusy.compareAndSet(false, true)) {
            sample.bitmap.recycle()
            return
        }
        val isBurst = _uiState.value.isHybridStreaming
        viewModelScope.launch {
            try {
                ingestRealArCoreSample(sample, isBurst)
            } finally {
                if (!sample.bitmap.isRecycled) sample.bitmap.recycle()
                depthCaptureBusy.set(false)
            }
        }
    }

    fun toggleHybridBurst(requestArCoreCapture: () -> Unit) {
        if (_uiState.value.isHybridStreaming) {
            stopHybridBurst()
            return
        }
        if (poseTracker.trackingStatus.value != ArTrackingStatus.TRACKING) {
            _uiState.update { it.copy(statusBanner = "Hybrid capture paused: ARCore tracking not active") }
            return
        }
        val session = _uiState.value.activeSession ?: return
        if (session.captureMode != CaptureMode.HYBRID) {
            setCaptureMode(CaptureMode.HYBRID)
        }
        _uiState.update {
            it.copy(isHybridStreaming = true, statusBanner = "Hybrid capture active — sweep smoothly")
        }
        hybridBurstJob = viewModelScope.launch {
            var count = 0
            while (isActive && count < 20) {
                if (poseTracker.trackingStatus.value != ArTrackingStatus.TRACKING) {
                    _uiState.update {
                        it.copy(
                            isHybridStreaming = false,
                            statusBanner = "Hybrid capture paused: ARCore tracking lost"
                        )
                    }
                    appendLog("HybridSweep", "Paused capture because ARCore tracking was lost", isWarning = true)
                    break
                }
                requestArCoreCapture()
                count++
                delay(700L)
            }
            _uiState.update { it.copy(isHybridStreaming = false) }
        }
    }

    fun stopHybridBurst() {
        hybridBurstJob?.cancel()
        hybridBurstJob = null
        _uiState.update { it.copy(isHybridStreaming = false) }
    }

    private suspend fun ingestRealArCoreSample(sample: ArCoreCapturedSample, isHybridBurst: Boolean) {
        val session = _uiState.value.activeSession ?: return
        val pose = sample.pose
        if (!pose.isArCoreTracked) {
            _uiState.update { it.copy(statusBanner = "Skipped frame: ARCore pose not tracked") }
            return
        }

        val quality = withContext(Dispatchers.Default) { qualityGuard.evaluateBitmap(sample.bitmap) }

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
                it.copy(statusBanner = "Warning: Blurry frame (${quality.sharpnessScore.toInt()}) — recapture recommended")
            }
            appendLog("QualityGuard", "Motion blur warning on capture", isWarning = true)
        }

        val lowRam = isLowRamDevice()
        val pred = runCatching {
            monocularDepthEstimator.estimateRelativeInverseDepth(
                bitmap = sample.bitmap,
                outWidth = sample.intrinsics.width,
                outHeight = sample.intrinsics.height,
                lowRamMode = lowRam
            )
        }.onFailure { err ->
            appendLog("MiDaS", "Inference error: ${err.message}", isWarning = true)
            _uiState.update { it.copy(statusBanner = "Depth model error: ${err.message}") }
        }.getOrNull() ?: return

        val calibratedDepth = withContext(Dispatchers.Default) {
            DepthFuser.calibrateRelativeDepthWithArCore(
                relativeInverseDepth = pred.relativeInverseDepth,
                colorRgb = pred.colorRgb,
                width = pred.width,
                height = pred.height,
                pose = pose,
                intrinsics = sample.intrinsics,
                arPoints = sample.arPoints
            )
        }

        if (calibratedDepth == null) {
            val msg = "Skipped frame: insufficient ARCore point correspondences (<6) for metric scale"
            _uiState.update { it.copy(statusBanner = msg) }
            appendLog("ScaleCalib", msg, isWarning = true)
            return
        }

        val (finalDepth, specularCleanedCount) = withContext(Dispatchers.Default) {
            if (session.specularCleanupEnabled) {
                SpecularCleaner.cleanDepthMap(calibratedDepth)
            } else {
                calibratedDepth to 0
            }
        }

        val frameId = "f_${System.currentTimeMillis()}_${session.frames.size}"
        val depthFileName = "$frameId.depth"
        sessionStore.saveDepthMap(session.sessionId, depthFileName, finalDepth)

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
            captureMode = if (isHybridBurst) CaptureMode.HYBRID else session.captureMode,
            pose = pose,
            quality = quality,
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
                midasAccelerator = pred.acceleratorUsed,
                statusBanner = "Saved keyframe #${updatedSession.frames.size} · Calibrated via ${finalDepth.arPointCorrespondences} ARCore pts" +
                    if (specularCleanedCount > 0) " · Cleaned $specularCleanedCount glossy px" else ""
            )
        }
        appendLog(
            "Capture",
            "Frame ${updatedSession.frames.size}: MiDaS(${pred.acceleratorUsed}) + ${finalDepth.arPointCorrespondences} ARCore pts " +
                "(scale=${"%.2f".format(finalDepth.scaleFactor)}, shift=${"%.2f".format(finalDepth.shiftFactor)})"
        )
    }

    /**
     * Feeds live front-camera frames to MediaPipe Face Landmarker off the main thread.
     */
    fun onFaceAnalysisBitmap(bitmap: Bitmap) {
        if (_uiState.value.activeTab != AppTab.FACE) {
            bitmap.recycle()
            return
        }
        if (!faceInferenceBusy.compareAndSet(false, true)) {
            bitmap.recycle()
            return
        }
        viewModelScope.launch {
            try {
                val measurement = mediaPipeFaceTracker.detect(bitmap)
                if (measurement == null) {
                    _uiState.update { state ->
                        state.copy(
                            faceLandmarkSample = FaceLandmarkSample(
                                fixedAnchors = emptyList(),
                                movablePoints = emptyList(),
                                normalizedHeadYawDeg = 0f,
                                normalizedHeadPitchDeg = 0f,
                                normalizedHeadRollDeg = 0f,
                                landmarkCount = 0,
                                isMediaPipeMeasured = false,
                                statusText = "No face detected in camera frame"
                            )
                        )
                    }
                } else {
                    val rigResult = withContext(Dispatchers.Default) {
                        faceRigEngine.buildFromMeasurement(measurement)
                    }
                    _uiState.update { state ->
                        state.copy(
                            faceBlendshapes = measurement.blendshapes,
                            faceLandmarkSample = rigResult.sample,
                            lastFaceMeasurement = measurement,
                            activeMesh = rigResult.mesh,
                            meshIntegrity = rigResult.mesh.validateIntegrity()
                        )
                    }
                }
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
                faceInferenceBusy.set(false)
            }
        }
    }

    fun inspectCurrentFaceMeshInViewer() {
        val measurement = _uiState.value.lastFaceMeasurement ?: run {
            _uiState.update { it.copy(statusBanner = "Hold face in front camera for MediaPipe measurement first") }
            return
        }
        viewModelScope.launch {
            val rigResult = withContext(Dispatchers.Default) {
                faceRigEngine.buildFromMeasurement(measurement)
            }
            val integrity = rigResult.mesh.validateIntegrity()
            _uiState.update {
                it.copy(
                    activeMesh = rigResult.mesh,
                    activePointCloud = emptyList(),
                    meshIntegrity = integrity,
                    detectedObjectBounds = DetectedObjectBounds(
                        label = "MediaPipe Face Landmark Mesh (normalized unit space, non-metric)",
                        widthMeters = rigResult.mesh.computeBounds().widthMeters,
                        heightMeters = rigResult.mesh.computeBounds().heightMeters,
                        depthMeters = rigResult.mesh.computeBounds().depthMeters,
                        volumeLiters = 0f,
                        confidence = 1f
                    ),
                    activeTab = AppTab.VIEWER,
                    statusBanner = "Loaded measured MediaPipe mesh (${rigResult.sample.landmarkCount} landmarks, ${rigResult.mesh.triangleCount} tris)"
                )
            }
            appendLog("FaceRig", "Loaded MediaPipe landmark mesh (${rigResult.mesh.vertexCount}v, ${rigResult.mesh.triangleCount}t)")
        }
    }

    /**
     * Executes the full 6-stage "Build 3D Room" reconstruction pipeline on the active session.
     */
    fun build3DRoom() {
        val session = _uiState.value.activeSession ?: return
        if (buildJob?.isActive == true) return
        if (session.frames.isEmpty()) {
            _uiState.update {
                it.copy(statusBanner = "No captured keyframes yet. Capture real ARCore-tracked frames first.")
            }
            appendLog("Pipeline", "Cannot build: 0 ARCore keyframes captured", isWarning = true)
            return
        }

        buildJob = viewModelScope.launch {
            try {
                val output = roomPipeline.runBuild(
                    session = session,
                    smoothWallAiBoost = _uiState.value.aiSmoothWallBoost,
                    onLog = { msg -> appendLog("Pipeline", msg) }
                )
                val updated = session.copy(
                    lastBuiltMeshStats = output.summary,
                    updatedAtMs = System.currentTimeMillis()
                )
                sessionStore.saveSession(updated)
                val bounds = output.mesh.computeBounds()
                val objBounds = DetectedObjectBounds(
                    label = if (updated.scanType == ScanType.ROOM) "ARCore-Scaled Structural Room Shell" else "ARCore-Scaled 3D Object Mesh",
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
                        activePointCloud = output.rawPointCloud,
                        meshIntegrity = output.mesh.validateIntegrity(),
                        detectedObjectBounds = objBounds,
                        statusBanner = "Built ${output.summary.triangleCount} tris · ${output.summary.framesUsed} frames · ${output.summary.holesFilled} holes filled"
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
        _uiState.update { it.copy(renderMode = mode, debugShowPointCloud = false) }
    }

    fun toggleAiSmoothWallBoost() {
        _uiState.update { it.copy(aiSmoothWallBoost = !it.aiSmoothWallBoost) }
    }

    fun toggleDebugPointCloud() {
        _uiState.update { it.copy(debugShowPointCloud = !it.debugShowPointCloud) }
    }

    fun toggleDebugNormals() {
        _uiState.update { it.copy(debugShowNormals = !it.debugShowNormals) }
    }

    fun toggleDebugBoundsAxes() {
        _uiState.update { it.copy(debugShowBoundsAxes = !it.debugShowBoundsAxes) }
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
                    lastExportMessage = "Exported ${format.label}: ${outFile.name} (${"%.1f".format(sizeKb)} KB)"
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
        session.multiViewGridCounts.forEach { (cell, count) ->
            val set = cellDistinctViewpoints.getOrPut(cell) { mutableSetOf() }
            while (set.size < count) {
                set.add("restored_${cell}_${set.size}")
            }
        }
    }

    private fun computeVisibleGridCells(pose: CameraPose): List<Int> {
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

    private fun appendLog(tag: String, msg: String, isWarning: Boolean = false) {
        _uiState.update { state ->
            val next = (state.debugLogs + DebugLogEntry(System.currentTimeMillis(), tag, msg, isWarning))
                .takeLast(80)
            state.copy(debugLogs = next)
        }
    }

    override fun onCleared() {
        monocularDepthEstimator.close()
        mediaPipeFaceTracker.close()
        super.onCleared()
    }
}
