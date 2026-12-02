package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.MeetingRoom
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.MeetingRoom
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.model.ScanType
import com.example.ui.DebugConsoleSheet
import com.example.ui.FaceScanScreen
import com.example.ui.ObjectScanScreen
import com.example.ui.RoomScanScreen
import com.example.ui.ViewerRoomPanel
import com.example.ui.theme.MeshCraftTheme
import com.example.viewmodel.AppTab
import com.example.viewmodel.ScannerViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MeshCraftTheme {
                MeshCraftApp()
            }
        }
    }
}

@Composable
fun MeshCraftApp(viewModel: ScannerViewModel = viewModel()) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val pose by viewModel.poseTracker.pose.collectAsStateWithLifecycle()
    val trackingStatus by viewModel.poseTracker.trackingStatus.collectAsStateWithLifecycle()
    val trackingDetail by viewModel.poseTracker.trackingDetail.collectAsStateWithLifecycle()
    val pointCloudCount by viewModel.poseTracker.lastPointCloudCount.collectAsStateWithLifecycle()
    val progress by viewModel.pipelineProgress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowRam = viewModel.isLowRamDevice()

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                viewModel.onAppBackgrounded()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val navItems = listOf(
        Triple(AppTab.ROOM, Icons.Filled.MeetingRoom, Icons.Outlined.MeetingRoom),
        Triple(AppTab.OBJECT, Icons.Filled.Category, Icons.Outlined.Category),
        Triple(AppTab.FACE, Icons.Filled.Face, Icons.Outlined.Face),
        Triple(AppTab.VIEWER, Icons.Filled.ViewInAr, Icons.Outlined.ViewInAr)
    )

    BackHandler(enabled = uiState.activeTab != AppTab.ROOM) {
        viewModel.selectTab(AppTab.ROOM)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 700.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                if (!useRail) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        navItems.forEach { (tab, filledIcon, outlinedIcon) ->
                            val selected = uiState.activeTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) filledIcon else outlinedIcon,
                                        contentDescription = "${tab.labelEn} (${tab.labelAr})"
                                    )
                                },
                                label = {
                                    Text(
                                        text = "${tab.labelEn}·${tab.labelAr}",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1
                                    )
                                },
                                modifier = Modifier.testTag("nav_tab_${tab.route}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail {
                        navItems.forEach { (tab, filledIcon, outlinedIcon) ->
                            val selected = uiState.activeTab == tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) filledIcon else outlinedIcon,
                                        contentDescription = "${tab.labelEn} (${tab.labelAr})"
                                    )
                                },
                                label = { Text("${tab.labelEn}·${tab.labelAr}", maxLines = 1) },
                                modifier = Modifier.testTag("nav_tab_${tab.route}")
                            )
                        }
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    when (uiState.activeTab) {
                        AppTab.ROOM -> RoomScanScreen(
                            uiState = uiState,
                            pose = pose,
                            poseTracker = viewModel.poseTracker,
                            trackingStatus = trackingStatus,
                            trackingDetail = trackingDetail,
                            pointCloudCount = pointCloudCount,
                            lowRamMode = lowRam,
                            onLumaFrame = viewModel::onLiveAnalyzerFrame,
                            onArCoreCapture = viewModel::onArCoreSampleCaptured,
                            onCaptureRejected = viewModel::onArCoreCaptureRejected,
                            onToggleHybridBurst = viewModel::toggleHybridBurst,
                            onSetCaptureMode = viewModel::setCaptureMode,
                            onToggleSpecular = viewModel::toggleSpecularCleanup,
                            onResetSession = { viewModel.startFreshSession(ScanType.ROOM) },
                            onOpenViewer = { viewModel.selectTab(AppTab.VIEWER) },
                            onOpenDebugConsole = { viewModel.toggleDebugConsole(true) }
                        )

                        AppTab.OBJECT -> ObjectScanScreen(
                            uiState = uiState,
                            pose = pose,
                            poseTracker = viewModel.poseTracker,
                            trackingStatus = trackingStatus,
                            trackingDetail = trackingDetail,
                            lowRamMode = lowRam,
                            onLumaFrame = viewModel::onLiveAnalyzerFrame,
                            onArCoreCapture = viewModel::onArCoreSampleCaptured,
                            onCaptureRejected = viewModel::onArCoreCaptureRejected,
                            onToggleDomeLock = viewModel::toggleDomeLock,
                            onToggleSpecular = viewModel::toggleSpecularCleanup,
                            onBuildObjectGlb = {
                                viewModel.selectTab(AppTab.VIEWER)
                                viewModel.build3DRoom()
                            },
                            onOpenDebugConsole = { viewModel.toggleDebugConsole(true) }
                        )

                        AppTab.FACE -> FaceScanScreen(
                            uiState = uiState,
                            blendshapes = uiState.faceBlendshapes,
                            landmarkSample = uiState.faceLandmarkSample,
                            riggedMesh = uiState.activeMesh,
                            onLumaFrame = viewModel::onLiveAnalyzerFrame,
                            onAnalysisBitmap = viewModel::onFaceAnalysisBitmap,
                            onInspectFaceInViewer = viewModel::inspectCurrentFaceMeshInViewer
                        )

                        AppTab.VIEWER -> ViewerRoomPanel(
                            uiState = uiState,
                            progress = progress,
                            onSelectSession = viewModel::selectSavedSession,
                            onDeleteSession = viewModel::deleteSession,
                            onBuild3DRoom = viewModel::build3DRoom,
                            onCancelBuild = viewModel::cancelBuild,
                            onSetRenderMode = viewModel::setRenderMode,
                            onToggleAiSmoothWall = viewModel::toggleAiSmoothWallBoost,
                            onToggleSculptBrush = viewModel::toggleSculptBrush,
                            onToggleDebugPointCloud = viewModel::toggleDebugPointCloud,
                            onToggleDebugNormals = viewModel::toggleDebugNormals,
                            onToggleDebugBoundsAxes = viewModel::toggleDebugBoundsAxes,
                            onSculptTap = viewModel::applySculptPoke,
                            onExport = viewModel::exportMesh,
                            onShareExport = {
                                viewModel.buildShareIntent()?.let { intent ->
                                    context.startActivity(android.content.Intent.createChooser(intent, "Share 3D Mesh"))
                                }
                            },
                            onOpenDebugConsole = { viewModel.toggleDebugConsole(true) }
                        )
                    }
                }
            }
        }
    }

    if (uiState.showDebugConsole) {
        DebugConsoleSheet(
            uiState = uiState,
            pose = pose,
            trackingStatus = trackingStatus,
            pointCloudCount = pointCloudCount,
            onDismiss = { viewModel.toggleDebugConsole(false) }
        )
    }
}
