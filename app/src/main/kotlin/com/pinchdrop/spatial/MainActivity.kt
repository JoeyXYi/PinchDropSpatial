package com.pinchdrop.spatial

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.dsl.DefaultStage
import com.pico.spatial.ui.foundation.dsl.launch
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.closeStage
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal const val HAND_PERMISSION = "com.picovr.permission.HAND_TRACKING"
internal const val LOG_TAG = "PinchDropStage"

class MainActivity : SpatialLaunchActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        if (BuildConfig.DEBUG) {
            val app = application as PinchDropApplication
            app.debugMode = when (intent.getStringExtra("debugMode")) {
                "preview" -> DebugMode.PREVIEW
                "pickup" -> DebugMode.PICKUP
                "pickup-in-view" -> DebugMode.PICKUP_IN_VIEW
                "moving-pickup" -> DebugMode.MOVING_PICKUP
                "moving-pickup-stale-palm" -> DebugMode.MOVING_PICKUP_STALE_PALM
                "moving-pickup-sampled" -> DebugMode.MOVING_PICKUP_SAMPLED
                "phone" -> DebugMode.PHONE
                else -> null
            }
            val sceneId = if (app.debugMode != null) intent.getStringExtra("sceneId") else null
            app.debugScene = SceneCatalog.entries.firstOrNull { it.id == sceneId }
        }
        super.onCreate(savedInstanceState)
    }
}

class PinchDropApplication : Application() {
    internal var debugMode: DebugMode? = null
    internal var debugScene: SceneSpec? = null
    private val controlWindow = ControlWindow()

    override fun onCreate() {
        super.onCreate()
        launch {
            DefaultStage {
                PicoTheme {
                    PinchDropStage(debugMode, debugScene, controlWindow)
                }
            }
            registerControlWindow(controlWindow)
        }
    }
}

internal enum class DebugMode {
    PREVIEW, PICKUP, PICKUP_IN_VIEW, MOVING_PICKUP, MOVING_PICKUP_STALE_PALM, MOVING_PICKUP_SAMPLED, PHONE;

    val movingPickup: Boolean get() = this == MOVING_PICKUP || this == MOVING_PICKUP_STALE_PALM || this == MOVING_PICKUP_SAMPLED
    val usesVirtualHand: Boolean get() = this == PICKUP || this == PICKUP_IN_VIEW || movingPickup
}
internal enum class StageCommand {
    ALIGN_PHONE, ALIGN_CENTER, CANCEL_ALIGNMENT, VIRTUAL_PHOTO, PREVIEW, REPLAY, RESET;

    val usesHands: Boolean get() = this == ALIGN_PHONE || this == ALIGN_CENTER || this == VIRTUAL_PHOTO
}

@Composable
private fun PinchDropStage(
    requestedDebugMode: DebugMode?,
    requestedDebugScene: SceneSpec?,
    controlWindow: ControlWindow,
) {
    val debugMode = requestedDebugMode.takeIf { BuildConfig.DEBUG }
    val context = LocalContext.current
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val preferences = remember(context) { context.getSharedPreferences("pinchdrop_setup", Context.MODE_PRIVATE) }
    var scene by remember {
        mutableStateOf(requestedDebugScene.takeIf { debugMode != null } ?: SceneCatalog.default)
    }
    var renderRoot by remember { mutableStateOf<Entity?>(null) }
    var controlsExpanded by remember { mutableStateOf(true) }
    var viewingOnly by remember { mutableStateOf(false) }
    var closingStage by remember { mutableStateOf(false) }
    var sceneReady by remember { mutableStateOf(false) }
    var loadFailed by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var widthMm by remember { mutableIntStateOf(preferences.getInt("quick_width_mm", 69).coerceIn(35, 200)) }
    var rightHand by remember { mutableStateOf(preferences.getBoolean("right_hand", true)) }
    val distancePreference = "reveal_distance_cm_${scene.id}"
    val heightPreference = "reveal_height_cm_${scene.id}"
    var scenePlacement by remember(scene.id) {
        mutableStateOf(
            ScenePlacement(
                preferences.getInt(distancePreference, DEFAULT_SCENE_PLACEMENT.distanceCm).coerceIn(MIN_DISTANCE_CM, MAX_DISTANCE_CM),
                preferences.getInt(heightPreference, DEFAULT_SCENE_PLACEMENT.heightCm).coerceIn(MIN_HEIGHT_CM, MAX_HEIGHT_CM),
            ),
        )
    }
    var alignmentGuide by remember { mutableStateOf<AlignmentGuide?>(null) }
    var quickFallback by remember { mutableStateOf(false) }
    var stageEpoch by remember { mutableIntStateOf(0) }
    var command by remember { mutableStateOf<StageCommand?>(null) }
    var afterPermission by remember { mutableStateOf<StageCommand?>(null) }
    var status by remember { mutableStateOf(StageHint(R.string.model_loading)) }
    var permissionGranted by remember {
        mutableStateOf(context.checkSelfPermission(HAND_PERMISSION) == PackageManager.PERMISSION_GRANTED)
    }
    var handPermissionRequired by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    val tracking = remember { SpatialTracking() }
    val chimes = remember(context) { StageChimes(context) }
    DisposableEffect(chimes) { onDispose { chimes.close() } }

    fun readTrackingPermission() {
        permissionGranted = context.checkSelfPermission(HAND_PERMISSION) == PackageManager.PERMISSION_GRANTED
        handPermissionRequired = tracking.handPermissionRequired
    }

    fun openControlsWindow() {
        viewingOnly = false
        controlsExpanded = true
        navigator.openWindowContainer(CONTROLS_WINDOW_ID, CONTROLS_WINDOW_TAG)
    }

    BackHandler(enabled = started && !controlWindow.attached && !closingStage) {
        openControlsWindow()
        Log.i(LOG_TAG, "CONTROLS_WINDOW_RECOVER back")
    }

    DisposableEffect(lifecycle, tracking) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) stageEpoch++
            if (event == Lifecycle.Event.ON_RESUME) readTrackingPermission()
            started = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    DisposableEffect(started, renderRoot, tracking) {
        if (started && renderRoot != null) {
            tracking.start()
            handPermissionRequired = tracking.handPermissionRequired
        }
        onDispose { tracking.stop() }
    }

    LaunchedEffect(permissionGranted) {
        if (permissionGranted) {
            afterPermission?.let { command = it }
            afterPermission = null
        }
    }

    val footprint = when {
        alignmentGuide != null -> ControlFootprint.ALIGNMENT
        viewingOnly -> ControlFootprint.MINIMIZED
        controlsExpanded -> ControlFootprint.EXPANDED
        else -> ControlFootprint.COMPACT
    }
    LaunchedEffect(controlWindow, footprint) {
        controlWindow.footprint = footprint
        Log.i(LOG_TAG, "CONTROLS_FOOTPRINT $footprint ${footprint.widthDp}x${footprint.heightDp}dp")
    }

    LaunchedEffect(status.key) {
        if (status.key == R.string.pinch_collecting || status.key == R.string.reveal_opening) {
            controlsExpanded = false
        }
    }

    val controlsContent: @Composable () -> Unit = controls@{
        if (viewingOnly) {
            ReopenControlsButton {
                controlsExpanded = true
                viewingOnly = false
                Log.i(LOG_TAG, "CONTROLS_WINDOW_REOPEN")
            }
            return@controls
        }
        val controlsContext = LocalContext.current
        val permissionHost = remember(controlsContext) { controlsContext.findActivity() }
        val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            permissionGranted = granted
            if (!granted) {
                afterPermission = null
                permissionHost?.getSharedPreferences("pinchdrop_permissions", Context.MODE_PRIVATE)
                    ?.edit { putBoolean("requested_hand_tracking", true) }
            }
            Log.i(LOG_TAG, "HAND_PERMISSION ${if (granted) "GRANTED" else "DENIED"}")
        }
        val askForHands = {
            val launchRequest = { permissionLauncher.launch(HAND_PERMISSION) }
            if (permissionHost == null) launchRequest() else permissionHost.requestHandTracking(launchRequest)
        }
        StageControls(
            scene = scene,
            expanded = controlsExpanded,
            onExpandedChange = { controlsExpanded = it },
            hint = status,
            sceneReady = sceneReady,
            loadFailed = loadFailed,
            alignment = alignmentGuide,
            quickFallback = quickFallback,
            widthMm = widthMm,
            placement = scenePlacement.takeIf { status.key == R.string.reveal_done },
            rightHand = rightHand,
            showPermission = !permissionGranted && handPermissionRequired,
            onScene = { selected ->
                if (selected != scene) {
                    sceneReady = false
                    loadFailed = false
                    alignmentGuide = null
                    quickFallback = false
                    command = null
                    afterPermission = null
                    scene = selected
                }
            },
            onCommand = { action ->
                if (action.usesHands) readTrackingPermission()
                if (action.usesHands && !permissionGranted && handPermissionRequired) {
                    afterPermission = action
                    askForHands()
                } else {
                    afterPermission = null
                    command = action
                }
            },
            onWidthChange = { value ->
                widthMm = value.coerceIn(35, 200)
                preferences.edit { putInt("quick_width_mm", widthMm) }
            },
            onPlacementChange = { change ->
                val requested = scenePlacement.change()
                val placement = ScenePlacement(
                    requested.distanceCm.coerceIn(MIN_DISTANCE_CM, MAX_DISTANCE_CM),
                    requested.heightCm.coerceIn(MIN_HEIGHT_CM, MAX_HEIGHT_CM),
                )
                if (placement != scenePlacement) {
                    scenePlacement = placement
                    preferences.edit {
                        putInt(distancePreference, placement.distanceCm)
                        putInt(heightPreference, placement.heightCm)
                    }
                }
            },
            onToggleHand = {
                rightHand = !rightHand
                preferences.edit { putBoolean("right_hand", rightHand) }
                command = StageCommand.RESET
            },
            onPermission = askForHands,
            onRetry = { reloadKey++ },
            onHidePanel = {
                viewingOnly = true
                Log.i(LOG_TAG, "CONTROLS_WINDOW_HIDE")
            },
            onExit = {
                closingStage = true
                scope.launch {
                    navigator.closeWindowContainer(CONTROLS_WINDOW_ID, CONTROLS_WINDOW_TAG)
                    closeStage()
                }
            },
        )
    }
    val currentControls = rememberUpdatedState(controlsContent)
    DisposableEffect(controlWindow, navigator) {
        controlWindow.content = { currentControls.value() }
        onDispose {
            controlWindow.content = null
            runCatching { navigator.closeWindowContainer(CONTROLS_WINDOW_ID, CONTROLS_WINDOW_TAG) }
        }
    }
    LaunchedEffect(navigator, started) {
        if (started && !controlWindow.attached && !closingStage) {
            openControlsWindow()
            Log.i(LOG_TAG, "CONTROLS_WINDOW open")
        }
    }

    SpatialView(
        modifier = Modifier.fillMaxSize(),
        initial = { content, _ ->
            val world = Entity()
            content.addEntity(world)
            renderRoot = world
        },
    )

    val selectedScene = scene
    val requestedReload = reloadKey
    LaunchedEffect(renderRoot, selectedScene, requestedReload) {
        val world = renderRoot ?: return@LaunchedEffect
        sceneReady = false
        loadFailed = false
        alignmentGuide = null
        quickFallback = false
        status = StageHint(R.string.model_loading)
        var renderer: SpatialExperienceRenderer? = null
        var loaded = false
        val cadence = StageFrameCadence()
        val cadenceObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) cadence.reset()
        }
        lifecycle.addObserver(cadenceObserver)
        val loadStart = SystemClock.elapsedRealtime()
        Log.i(LOG_TAG, "SCENE_LOAD_START ${selectedScene.id}")
        try {
            renderer = SpatialExperienceRenderer(context, world)
            val photo = renderer.loadPhoto(selectedScene.photoAssetPath)
            val photoReady = SystemClock.elapsedRealtime()
            renderer.loadScene(selectedScene.modelAssetPath, selectedScene.motionAssetPath)
            val simulation = PickupSimulation(photo)
            var renderedPlacement = scenePlacement
            simulation.applyScenePlacement(renderedPlacement)
            if (scene != selectedScene || reloadKey != requestedReload || !world.valid) {
                Log.i(LOG_TAG, "SCENE_LOAD_SUPERSEDED ${selectedScene.id} elapsedMs=${SystemClock.elapsedRealtime() - loadStart}")
                return@LaunchedEffect
            }
            loaded = true
            sceneReady = true
            val loadEnd = SystemClock.elapsedRealtime()
            Log.i(LOG_TAG, "SCENE_READY ${selectedScene.id} loadMs=${loadEnd - loadStart} photoMs=${photoReady - loadStart} modelMs=${loadEnd - photoReady}")

            var pending = when (debugMode) {
                DebugMode.PREVIEW -> StageCommand.PREVIEW
                DebugMode.PHONE -> StageCommand.ALIGN_PHONE
                else -> null
            }
            var calibration: PhoneAlignment? = null
            var virtualPhoto = false
            var retainedHead: HeadPose? = null
            var debugStartedAt: Double? = null
            var debugInitialized = false
            var phoneRehearsal: PhoneRehearsal? = null
            var movingHand: MovingHandRehearsal? = null
            val captureClock = if (debugMode == DebugMode.MOVING_PICKUP_SAMPLED) RehearsalRevealClock() else null
            var phoneRehearsalAligned = false
            var previousStatus: PickupStatus? = null
            var alignmentError: Int? = null
            var permissionCheckAt = 0.0
            var activeEpoch = stageEpoch
            var viewingIdle = false
            while (world.valid) {
                if (activeEpoch != stageEpoch) {
                    cadence.reset()
                    if (calibration != null) {
                        alignmentError = R.string.align_interrupted
                        controlsExpanded = true
                    }
                    calibration = null
                    alignmentGuide = null
                    pending = null
                    retainedHead = null
                    // Choreographer may emit no frame while stopped. The epoch invalidates old samples on resume.
                    if (simulation.reveal == null) simulation.reset()
                    activeEpoch = stageEpoch
                    permissionCheckAt = 0.0
                }
                if (!started) {
                    snapshotFlow { started }.first { it }
                    continue
                }
                if (simulation.status == PickupStatus.REVEALED && calibration == null && pending == null && command == null) {
                    val placement = scenePlacement
                    val moved = placement != renderedPlacement
                    if (moved) simulation.applyScenePlacement(placement)
                    // A final mesh upload can outlive the animation. Reap it without tracking or transforming poses.
                    if (moved || renderer.hasPendingFinalUpload) {
                        renderer.render(simulation, retainedHead, showPhotoCard = virtualPhoto)
                    }
                    if (placement.distanceCm != renderedPlacement.distanceCm) {
                        Log.i(LOG_TAG, "SCENE_VIEW_DISTANCE scene=${selectedScene.id} distanceCm=${placement.distanceCm}")
                    }
                    if (placement.heightCm != renderedPlacement.heightCm) {
                        Log.i(LOG_TAG, "SCENE_VIEW_HEIGHT scene=${selectedScene.id} heightCm=${placement.heightCm}")
                    }
                    renderedPlacement = placement
                    if (renderer.hasPendingFinalUpload) {
                        withFrameNanos { }
                        continue
                    }
                    if (!viewingIdle) {
                        Log.i(LOG_TAG, "SCENE_VIEW_IDLE scene=${selectedScene.id}")
                        viewingIdle = true
                    }
                    val wasPanelVisible = controlWindow.visible
                    snapshotFlow {
                        !started || stageEpoch != activeEpoch || command != null ||
                            scenePlacement != placement || controlWindow.visible != wasPanelVisible
                    }.first { it }
                    if (started && !wasPanelVisible && controlWindow.visible) readTrackingPermission()
                    continue
                }
                viewingIdle = false
                val frameNanos = withFrameNanos { it }
                val callbackNanos = SystemClock.elapsedRealtimeNanos()
                val now = frameNanos / 1_000_000_000.0
                if (!started || stageEpoch != activeEpoch) continue
                if (now >= permissionCheckAt) {
                    readTrackingPermission()
                    tracking.retrySupportedPendingProviders()
                    permissionCheckAt = now + 0.75
                }
                // Tracking poses use Stage coordinates. Effects are parented to the SpatialView root.
                val trackedHead = tracking.headAt(now) ?: if (debugMode != null) DEBUG_HEAD else null
                val trackedHand = tracking.handAt(now, rightHand)
                val local = if (trackedHead != null || trackedHand != null) StageSpace(world) else null
                val head = trackedHead?.let { local?.head(it) }
                if (head != null) retainedHead = head
                var hand = trackedHand?.let { local?.hand(it) }
                command?.let {
                    pending = it
                    command = null
                }
                pending?.let { action ->
                    when (action) {
                        StageCommand.ALIGN_PHONE, StageCommand.ALIGN_CENTER -> if (head != null) {
                            simulation.clearPhotoPose()
                            virtualPhoto = false
                            alignmentError = null
                            calibration = PhoneAlignment(now, quick = action == StageCommand.ALIGN_CENTER)
                            pending = null
                        }
                        StageCommand.CANCEL_ALIGNMENT -> {
                            calibration = null
                            alignmentGuide = null
                            controlsExpanded = true
                            alignmentError = null
                            pending = null
                        }
                        StageCommand.VIRTUAL_PHOTO -> if (head != null) {
                            controlsExpanded = false
                            simulation.setPhotoPose(virtualPhotoPose(head, photo.aspect))
                            virtualPhoto = true
                            alignmentError = null
                            quickFallback = false
                            calibration = null
                            pending = null
                        }
                        StageCommand.PREVIEW -> if (head != null) {
                            simulation.clearPhotoPose()
                            simulation.showPreview(now, head)
                            virtualPhoto = false
                            alignmentError = null
                            quickFallback = false
                            calibration = null
                            pending = null
                        }
                        StageCommand.REPLAY -> {
                            simulation.reset()
                            alignmentError = null
                            quickFallback = false
                            calibration = null
                            pending = null
                        }
                        StageCommand.RESET -> {
                            simulation.clearPhotoPose()
                            virtualPhoto = false
                            alignmentError = null
                            quickFallback = false
                            calibration = null
                            if (debugMode?.usesVirtualHand == true) debugInitialized = true
                            pending = null
                        }
                    }
                }
                if (debugMode == DebugMode.PHONE && head != null) {
                    val rehearsal = phoneRehearsal ?: PhoneRehearsal(head, photo.aspect).also { phoneRehearsal = it }
                    val target = calibration?.guide?.target
                    hand = when {
                        target != null -> rehearsal.align(now, target)
                        phoneRehearsalAligned -> rehearsal.performPickup(now)
                        else -> null
                    }
                }
                if (debugMode?.usesVirtualHand == true && head != null) {
                    if (!debugInitialized) {
                        controlsExpanded = false
                        virtualPhoto = true
                        simulation.setPhotoPose(virtualPhotoPose(head, photo.aspect))
                        if (debugMode.movingPickup) {
                            movingHand = MovingHandRehearsal(head, now, freezePalmJoint = debugMode == DebugMode.MOVING_PICKUP_STALE_PALM)
                        }
                        debugInitialized = true
                        debugStartedAt = now
                        Log.i(LOG_TAG, "DEBUG_PICKUP virtual photo placed")
                    }
                    debugStartedAt?.let { debugStart ->
                        hand = movingHand?.sample(now, simulation.status) { marker ->
                            Log.i(LOG_TAG, "DEBUG_CARRY $marker")
                        } ?: simulatedHand(head, now - debugStart, centered = debugMode == DebugMode.PICKUP_IN_VIEW)
                    }
                }
                calibration?.let { run ->
                    val completedCorner = run.observe(now, hand, head)
                    if (completedCorner != null) Log.i(LOG_TAG, "MANUAL_ALIGNMENT_CORNER $completedCorner")
                    if (head != null && run.complete) {
                        val issue = run.apply(simulation, head, widthMm / 1_000f, photo.aspect)
                        calibration = null
                        alignmentError = issue?.message()
                        quickFallback = issue != null
                        if (issue == null) {
                            controlsExpanded = false
                            phoneRehearsalAligned = debugMode == DebugMode.PHONE
                            chimes.aligned()
                            Log.i(LOG_TAG, "MANUAL_ALIGNMENT complete")
                        } else {
                            controlsExpanded = true
                            Log.i(LOG_TAG, "MANUAL_ALIGNMENT rejected $issue")
                        }
                    } else if (run.expired(now)) {
                        calibration = null
                        alignmentError = R.string.align_tracking_retry
                        quickFallback = true
                        controlsExpanded = true
                    } else if (completedCorner != null) {
                        chimes.corner()
                    }
                }
                alignmentGuide = calibration?.guide
                val handForGesture = hand.takeIf { calibration == null }
                val placement = scenePlacement
                if (placement != renderedPlacement) simulation.applyScenePlacement(placement)
                val simulationNow = captureClock?.sample(now) { millis -> Log.i(LOG_TAG, "DEBUG_CARRY SAMPLE_$millis") } ?: now
                val simulationHand = if (simulationNow == now) handForGesture else handForGesture?.copy(observedAtSeconds = simulationNow)
                simulation.update(simulationNow, simulationHand, head)
                renderer.render(simulation, retainedHead, showPhotoCard = virtualPhoto)
                renderedPlacement = placement
                val phase = when (simulation.status) {
                    PickupStatus.COLLECTING -> StageFrameCadence.Phase.COLLECTING
                    PickupStatus.REVEALING -> StageFrameCadence.Phase.REVEALING
                    else -> null
                }
                cadence.observe(callbackNanos, phase)?.let { logFrameCadence(selectedScene.id, it) }
                if (simulation.status != previousStatus) {
                    Log.i(LOG_TAG, "PICKUP_STATUS ${simulation.status}")
                    previousStatus = simulation.status
                    when (simulation.status) {
                        PickupStatus.OPEN_TO_REVEAL -> chimes.gathered()
                        PickupStatus.REVEALING -> {
                            chimes.reveal()
                            captureClock?.start(now)
                            val seed = simulation.reveal?.center
                            if (seed != null) movingHand?.let { Log.i(LOG_TAG, "DEBUG_CARRY " + it.releaseEvidence(seed)) }
                        }
                        PickupStatus.REVEALED -> debugStartedAt = null
                        else -> Unit
                    }
                }
                status = statusHint(
                    headAvailable = head != null,
                    handAvailable = hand != null,
                    handPermissionMissing = !permissionGranted && handPermissionRequired &&
                        debugMode?.usesVirtualHand != true && debugMode != DebugMode.PHONE,
                    alignmentError = alignmentError,
                    waitingForCommand = pending != null,
                    status = simulation.status,
                )
            }
        } catch (cancelled: CancellationException) {
            if (!loaded) Log.i(LOG_TAG, "SCENE_LOAD_CANCELLED ${selectedScene.id} elapsedMs=${SystemClock.elapsedRealtime() - loadStart}")
            throw cancelled
        } catch (error: Exception) {
            Log.e(LOG_TAG, "SCENE_FAILED ${selectedScene.id} elapsedMs=${SystemClock.elapsedRealtime() - loadStart}", error)
            if (scene != selectedScene || reloadKey != requestedReload) return@LaunchedEffect
            sceneReady = false
            controlsExpanded = true
            alignmentGuide = null
            loadFailed = true
            status = StageHint(R.string.model_error)
        } finally {
            lifecycle.removeObserver(cadenceObserver)
            runCatching { renderer?.close() }.onFailure { Log.w(LOG_TAG, "Renderer cleanup failed", it) }
        }
    }
}

private fun PickupSimulation.applyScenePlacement(placement: ScenePlacement) {
    setRevealDistanceMeters(placement.distanceCm / 100f)
    setRevealHeightMeters(placement.heightCm / 100f)
}

private fun logFrameCadence(sceneId: String, report: StageFrameCadence.Report) {
    Log.i(
        LOG_TAG,
        String.format(
            Locale.US,
            "APP_FRAME_INTERVAL scene=%s phase=%s samples=%d observed=%d p50Ms=%.2f p95Ms=%.2f p99Ms=%.2f maxMs=%.2f",
            sceneId, report.phase, report.samples, report.observed,
            report.p50Nanos / 1_000_000.0, report.p95Nanos / 1_000_000.0,
            report.p99Nanos / 1_000_000.0, report.maxNanos / 1_000_000.0,
        ),
    )
}

/** All world entities use the root's identity scale. Translate both tracked hands and view orientation. */
private class StageSpace(root: Entity) {
    private val origin = root.convertPositionFrom(Vector3.ZERO, null).toVec3()
    private val basis = root.convertRotationFrom(Quat.identity(), null)

    fun head(value: HeadPose): HeadPose =
        HeadPose(point(value.position), direction(value.forward), direction(value.up))

    fun hand(value: TrackedHand): TrackedHand =
        TrackedHand(value.indexTip?.let(::point), value.thumbTip?.let(::point), value.palm?.let(::point), value.observedAtSeconds)

    private fun point(value: Vec3): Vec3 = origin + direction(value)

    private fun direction(value: Vec3): Vec3 = basis.rotateVector(Vector3(value.x, value.y, value.z)).toVec3()

    private fun Vector3.toVec3(): Vec3 = Vec3(x, y, z)
}

private fun statusHint(
    headAvailable: Boolean,
    handAvailable: Boolean,
    handPermissionMissing: Boolean,
    alignmentError: Int?,
    waitingForCommand: Boolean,
    status: PickupStatus,
): StageHint = when {
    waitingForCommand && !headAvailable -> StageHint(R.string.waiting_head)
    status == PickupStatus.REVEALING -> StageHint(R.string.reveal_opening)
    status == PickupStatus.REVEALED -> StageHint(R.string.reveal_done)
    handPermissionMissing && !waitingForCommand -> StageHint(R.string.permission_hand)
    !headAvailable -> StageHint(R.string.waiting_head)
    alignmentError != null -> StageHint(alignmentError)
    status == PickupStatus.NEEDS_PHOTO -> StageHint(R.string.phone_setup)
    !handAvailable -> StageHint(R.string.waiting_hand)
    status == PickupStatus.OPEN_HAND -> StageHint(R.string.lift_hand)
    status == PickupStatus.READY -> StageHint(R.string.pinch_ready)
    status == PickupStatus.COLLECTING -> StageHint(R.string.pinch_collecting)
    else -> StageHint(R.string.pinch_release)
}

private fun PhotoCornerIssue.message(): Int = when (this) {
    PhotoCornerIssue.CORNERS_TOO_CLOSE, PhotoCornerIssue.SHAPE_MISMATCH -> R.string.align_shape_retry
    PhotoCornerIssue.FACING_AWAY -> R.string.align_order_retry
    PhotoCornerIssue.INVALID_MEASUREMENT, PhotoCornerIssue.OUT_OF_REACH -> R.string.align_tracking_retry
}

private fun virtualPhotoPose(head: HeadPose, aspect: Float): PhotoPose {
    val forward = head.forward.normalizedOr(Vec3.FORWARD)
    val right = head.right
    val up = right.cross(forward).normalizedOr(Vec3.UP)
    val center = head.position + forward * 0.62f - up * 0.12f + right * 0.09f
    return PhotoPose(center, right, up, 0.20f, aspect)
}

private fun simulatedHand(head: HeadPose, seconds: Double, centered: Boolean): TrackedHand {
    // Keep the rehearsed palm in the same binocular view as the virtual photo.
    val palm = if (centered) {
        head.position + head.forward * 0.49f + head.right * 0.125f - head.up * 0.080f
    } else {
        head.position + head.forward * 0.45f + head.right * 0.23f - head.up * 0.26f
    }
    val index = palm + head.up * 0.061f
    val releaseAt = if (centered) 6.0 else 3.15
    val gap = if (seconds < 0.40 || seconds >= releaseAt) 0.082f else 0.015f
    return TrackedHand(index, index - head.up * gap, palm)
}

private fun Activity.requestHandTracking(launchRequest: () -> Unit) {
    val settings = getSharedPreferences("pinchdrop_permissions", Context.MODE_PRIVATE)
    if (settings.getBoolean("requested_hand_tracking", false) &&
        !shouldShowRequestPermissionRationale(HAND_PERMISSION)
    ) {
        val appPermissions = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        runCatching { startActivity(appPermissions) }.onFailure { launchRequest() }
    } else {
        launchRequest()
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal data class ScenePlacement(val distanceCm: Int, val heightCm: Int)

internal val MIN_DISTANCE_CM = (PickupSimulation.MIN_REVEAL_DISTANCE_METERS * 100f).roundToInt()
internal val MAX_DISTANCE_CM = (PickupSimulation.MAX_REVEAL_DISTANCE_METERS * 100f).roundToInt()
internal val MIN_HEIGHT_CM = (PickupSimulation.MIN_REVEAL_HEIGHT_METERS * 100f).roundToInt()
internal val MAX_HEIGHT_CM = (PickupSimulation.MAX_REVEAL_HEIGHT_METERS * 100f).roundToInt()
internal val DEFAULT_SCENE_PLACEMENT = ScenePlacement(
    (PickupSimulation.DEFAULT_REVEAL_DISTANCE_METERS * 100f).roundToInt(),
    (PickupSimulation.DEFAULT_REVEAL_HEIGHT_METERS * 100f).roundToInt(),
)
private val DEBUG_HEAD = HeadPose(Vec3(0f, 1.58f, 0f), Vec3.FORWARD, Vec3.UP)
