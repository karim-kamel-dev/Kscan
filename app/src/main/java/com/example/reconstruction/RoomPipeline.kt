package com.example.reconstruction

import com.example.capture.HybridKeyframeFilter
import com.example.capture.QualityGuard
import com.example.exporters.CanonicalMesh
import com.example.model.CameraPose
import com.example.model.DepthMap
import com.example.model.MeshSummary
import com.example.model.ScanSession
import com.example.model.ScanType
import com.example.storage.SessionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

enum class PipelineStage(val label: String, val stepIndex: Int) {
    IDLE("Ready", 0),
    INGESTING("Ingesting Keyframes", 1),
    FUSING_DEPTH("Fusing Depth", 2),
    DETECTING_FLOOR("Detecting Floor & Walls", 3),
    BUILDING_MESH("Building Mesh", 4),
    EXPORTING("Validating & Preparing Export", 5),
    COMPLETED("Build Complete", 6),
    CANCELLED("Cancelled", 0),
    FAILED("Build Failed", 0)
}

data class PipelineProgress(
    val stage: PipelineStage = PipelineStage.IDLE,
    val fraction: Float = 0f,
    val detail: String = "Tap Build 3D Room to reconstruct",
    val isLowRamFallback: Boolean = false,
    val isRunning: Boolean = false
)

data class RoomBuildOutput(
    val mesh: CanonicalMesh,
    val summary: MeshSummary,
    val logs: List<String>,
    val rawPointCloud: List<FusedPoint> = emptyList()
)

/**
 * Orchestrates Stages 1–6 of the "Build 3D Room" reconstruction pipeline
 * with sequential memory-bounded chunks, coroutine cancellation, and low-RAM fallback.
 */
class RoomPipeline(
    private val sessionStore: SessionStore,
    private val qualityGuard: QualityGuard = QualityGuard(),
    private val keyframeFilter: HybridKeyframeFilter = HybridKeyframeFilter(),
    private val depthFuser: DepthFuser = DepthFuser(),
    private val floorDetector: FloorPlaneDetector = FloorPlaneDetector(),
    private val meshBuilder: MeshBuilder = MeshBuilder()
) {

    private val _progress = MutableStateFlow(PipelineProgress())
    val progress: StateFlow<PipelineProgress> = _progress.asStateFlow()

    fun resetProgress() {
        _progress.value = PipelineProgress()
    }

    suspend fun runBuild(
        session: ScanSession,
        smoothWallAiBoost: Boolean = false,
        onLog: (String) -> Unit = {}
    ): RoomBuildOutput = withContext(Dispatchers.Default) {
        val startMs = System.currentTimeMillis()
        val logs = mutableListOf<String>()
        fun log(msg: String) {
            logs.add(msg)
            onLog(msg)
        }

        try {
            val rt = Runtime.getRuntime()
            val freeMb = (rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())) / (1024L * 1024L)
            val lowRamFallback = freeMb < 96L
            val maxKeyframes = if (lowRamFallback) 12 else 24
            val voxelSize = when {
                lowRamFallback -> 0.08f
                session.scanType == ScanType.OBJECT -> 0.02f
                else -> 0.05f
            }

            // Stage 1: Frame & Pose Ingestion
            _progress.value = PipelineProgress(
                stage = PipelineStage.INGESTING,
                fraction = 0.12f,
                detail = "Filtering keyframes & loading ARCore poses (RAM budget ${freeMb}MB)...",
                isLowRamFallback = lowRamFallback,
                isRunning = true
            )
            coroutineContext.ensureActive()

            val filterResult = keyframeFilter.filterSessionKeyframes(session.frames, maxKeyframes = maxKeyframes)
            log(
                "Stage 1 [Ingest]: ${filterResult.selectedFrames.size}/${session.frames.size} keyframes kept " +
                    "(dropped ${filterResult.droppedBlurryCount} blurry, ${filterResult.droppedRedundantCount} redundant, " +
                    "${filterResult.droppedPoorLightCount} poor-light). LowRAM=$lowRamFallback"
            )

            val loadedPairs = ArrayList<Pair<CameraPose, DepthMap>>(filterResult.selectedFrames.size)
            for (frame in filterResult.selectedFrames) {
                coroutineContext.ensureActive()
                val loadedDepth = sessionStore.loadDepthMap(session.sessionId, frame.depthFileName)
                if (loadedDepth != null) {
                    val downsampled = if (lowRamFallback && loadedDepth.width > 64) {
                        downsampleDepthMap(
                            loadedDepth,
                            (loadedDepth.width / 2).coerceAtLeast(32),
                            (loadedDepth.height / 2).coerceAtLeast(24)
                        )
                    } else {
                        loadedDepth
                    }
                    loadedPairs.add(frame.pose to downsampled)
                }
            }

            if (loadedPairs.isEmpty()) {
                throw IllegalStateException("No valid ARCore-scaled keyframes available to build.")
            }

            // Stage 2: Depth Processing & TSDF Voxel Fusion
            _progress.value = PipelineProgress(
                stage = PipelineStage.FUSING_DEPTH,
                fraction = 0.36f,
                detail = "Masking edges & integrating ${loadedPairs.size} depth maps into TSDF volume...",
                isLowRamFallback = lowRamFallback,
                isRunning = true
            )
            coroutineContext.ensureActive()

            val fusionResult = depthFuser.fuseFrames(
                frames = loadedPairs,
                voxelSizeMeters = voxelSize,
                metricScale = session.metricScaleFactor,
                smoothWallDepthBoost = smoothWallAiBoost
            )
            log(
                "Stage 2 [TSDF Fusion]: ${fusionResult.points.size} surface voxels " +
                    "(raw=${fusionResult.rawProjectedCount}, edgeMasked=${fusionResult.maskedEdgeCount}, " +
                    "outliersRemoved=${fusionResult.removedOutliersCount}, voxel=${"%.3f".format(voxelSize)}m)"
            )

            // Stage 3: Floor Detection & Structural Plane Alignment
            _progress.value = PipelineProgress(
                stage = PipelineStage.DETECTING_FLOOR,
                fraction = 0.58f,
                detail = "Running RANSAC floor (Y=0), wall & ceiling plane detection...",
                isLowRamFallback = lowRamFallback,
                isRunning = true
            )
            coroutineContext.ensureActive()

            val alignment = floorDetector.alignFloorAndRegularizeWalls(
                points = fusionResult.points,
                smoothWallRegularization = true
            )
            log(
                "Stage 3 [RANSAC Planes]: floorDetected=${alignment.floorDetected}, " +
                    "ceiling=${alignment.ceilingPlane != null}, walls=${alignment.wallPlanes.size}, " +
                    "snappedPts=${alignment.snappedWallPointsCount}"
            )

            // Stage 4: Marching Cubes Surface Extraction, Hole Filling & Cleanup
            _progress.value = PipelineProgress(
                stage = PipelineStage.BUILDING_MESH,
                fraction = 0.78f,
                detail = "Running Marching Cubes, filling small holes & smoothing planes...",
                isLowRamFallback = lowRamFallback,
                isRunning = true
            )
            coroutineContext.ensureActive()

            val safeName = session.title.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "room_scan" }
            val builtResult = meshBuilder.buildMeshFromTsdf(
                name = safeName,
                tsdfVolume = fusionResult.tsdfVolume,
                alignment = alignment,
                floorDetector = floorDetector,
                applyCornerSafeSmoothing = true,
                applyPlaneRegularization = session.scanType == ScanType.ROOM,
                cameraPositions = loadedPairs.map { it.first.position }
            )
            val mesh = builtResult.mesh

            // Stage 5: Integrity Validation & Export Prep
            _progress.value = PipelineProgress(
                stage = PipelineStage.EXPORTING,
                fraction = 0.94f,
                detail = "Verifying winding consistency & ARCore scale...",
                isLowRamFallback = lowRamFallback,
                isRunning = true
            )
            coroutineContext.ensureActive()

            val integrity = mesh.validateIntegrity()
            val bounds = mesh.computeBounds()
            val durationMs = System.currentTimeMillis() - startMs
            val coverageReport = qualityGuard.checkMultiViewCoverage(
                session.frames,
                session.multiViewGridCounts
            )
            val coveragePct = (coverageReport.coverageFraction * 100f).toInt().coerceIn(0, 100)

            log(
                "Stage 4-5 [MarchingCubes/Verify]: verts=${mesh.vertexCount}, tris=${mesh.triangleCount}, " +
                    "holesFilled=${builtResult.holesFilled}, coverage=$coveragePct%, " +
                    "size=${"%.2f".format(bounds.widthMeters)}x${"%.2f".format(bounds.heightMeters)}x${"%.2f".format(bounds.depthMeters)}m, " +
                    "normalConsistency=${(integrity.consistentNormalRatio * 100).toInt()}%, valid=${integrity.isValid}"
            )

            val summary = MeshSummary(
                vertexCount = mesh.vertexCount,
                triangleCount = mesh.triangleCount,
                widthMeters = bounds.widthMeters,
                heightMeters = bounds.heightMeters,
                depthMeters = bounds.depthMeters,
                floorAlignedAtYZero = alignment.floorDetected || kotlin.math.abs(bounds.minY) < 0.05f,
                detectedWallPlanes = alignment.wallPlanes.size,
                normalConsistencyRatio = integrity.consistentNormalRatio,
                buildDurationMs = durationMs,
                framesUsed = loadedPairs.size,
                coveragePercent = coveragePct,
                holesFilled = builtResult.holesFilled,
                depthSource = "AI depth + ARCore scale"
            )

            _progress.value = PipelineProgress(
                stage = PipelineStage.COMPLETED,
                fraction = 1f,
                detail = "Built ${mesh.triangleCount} tris · ${loadedPairs.size} frames · ${builtResult.holesFilled} holes filled",
                isLowRamFallback = lowRamFallback,
                isRunning = false
            )

            RoomBuildOutput(
                mesh = mesh,
                summary = summary,
                logs = logs,
                rawPointCloud = fusionResult.rawPoints
            )
        } catch (ce: CancellationException) {
            _progress.value = PipelineProgress(
                stage = PipelineStage.CANCELLED,
                fraction = 0f,
                detail = "Reconstruction cancelled safely",
                isRunning = false
            )
            throw ce
        } catch (t: Throwable) {
            _progress.value = PipelineProgress(
                stage = PipelineStage.FAILED,
                fraction = 0f,
                detail = t.message ?: "Reconstruction error",
                isRunning = false
            )
            throw t
        }
    }

    private fun downsampleDepthMap(src: DepthMap, targetW: Int, targetH: Int): DepthMap {
        val depths = FloatArray(targetW * targetH)
        val conf = FloatArray(targetW * targetH)
        val colors = IntArray(targetW * targetH)
        for (y in 0 until targetH) {
            val sy = (y * src.height / targetH).coerceIn(0, src.height - 1)
            for (x in 0 until targetW) {
                val sx = (x * src.width / targetW).coerceIn(0, src.width - 1)
                val sIdx = sy * src.width + sx
                val dIdx = y * targetW + x
                depths[dIdx] = src.depthsMeters[sIdx]
                conf[dIdx] = src.confidence[sIdx]
                colors[dIdx] = src.colorRgb[sIdx]
            }
        }
        val sxScale = targetW.toFloat() / src.width
        val syScale = targetH.toFloat() / src.height
        return DepthMap(
            width = targetW,
            height = targetH,
            depthsMeters = depths,
            confidence = conf,
            colorRgb = colors,
            intrinsics = src.intrinsics.copy(
                width = targetW,
                height = targetH,
                fx = src.intrinsics.fx * sxScale,
                fy = src.intrinsics.fy * syScale,
                cx = src.intrinsics.cx * sxScale,
                cy = src.intrinsics.cy * syScale
            ),
            scaleFactor = src.scaleFactor,
            shiftFactor = src.shiftFactor,
            arPointCorrespondences = src.arPointCorrespondences
        )
    }
}
