package eu.wohlben.qits.landing.pitch

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlin.math.roundToInt
import androidx.compose.ui.window.DialogProperties
import eu.wohlben.qits.landing.R
import eu.wohlben.qits.landing.agents.AgentSummary
import eu.wohlben.qits.landing.api.ApiResult
import eu.wohlben.qits.landing.panes.Loaded
import eu.wohlben.qits.landing.ui.ErrorText
import eu.wohlben.qits.landing.ui.Quiet
import eu.wohlben.qits.landing.ui.errorText
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val OUTLINE_DEFAULT = Color(0xFF38BDF8)
private val FILL_DEFAULT = Color(0x1438BDF8)
private val OUTLINE_SELECTED = Color(0xFFF59E0B)
private val FILL_SELECTED = Color(0x2EF59E0B)
private const val TOAST_DURATION_MS = 4_000L

private data class PendingCaptureRequest(
    val targetId: String,
    val screen: String,
    val label: String?,
    val cropRect: PixelRect,
)

/**
 * Compact floating action button that enters native UI element pick mode (qits-6183).
 * Placed on native Compose screens only (never over WebView) so it never collides with the
 * web app's own `<qits-capture-button>` or F7 workflow.
 */
@Composable
fun PitchCaptureButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SmallFloatingActionButton(
        onClick = onClick,
        modifier = modifier.testTag("pitch_capture_fab"),
        containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.94f),
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_pitch_capture),
            contentDescription = stringResource(R.string.pitch_capture_button),
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * Root coordinator wrapping the signed-in native UI:
 * - Provides [LocalPitchTargetRegistry] so every [Modifier.qitsPitchTarget] registers live window bounds.
 * - Manages pick mode overlay (highlighting registered targets and the tapped target), clean
 *   overlay-free [PixelCopy] capture cropped to target bounds, and the agent submission dialog.
 * - Exposes [onStartCapture] and [showCaptureButton] to [content] so the caller positions
 *   [PitchCaptureButton] inside its safe content area without covering navigation chrome.
 */
@Composable
fun PitchCaptureHost(
    currentScreen: String,
    agentsLoaded: Loaded<List<AgentSummary>>,
    onRefreshAgents: () -> Unit,
    activeVoiceAgentId: String?,
    activeTerminalAgentId: String?,
    submitter: AgentImageSubmitter?,
    pitchOverlay: PitchOverlayHandle? = null,
    registry: PitchTargetRegistry = remember { PitchTargetRegistry() },
    windowCapturer: PitchWindowCapturer = PixelCopyWindowCapturer,
    content: @Composable (showCaptureButton: Boolean, onStartCapture: () -> Unit, showPitchControls: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val density = LocalDensity.current.density
    val colorScheme = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) {
        PitchColorScheme.DARK
    } else {
        PitchColorScheme.LIGHT
    }
    val coroutineScope = rememberCoroutineScope()

    var pickMode by remember { mutableStateOf(false) }
    var selectedTargetId by remember { mutableStateOf<String?>(null) }
    var pendingRequest by remember { mutableStateOf<PendingCaptureRequest?>(null) }
    var capturedImage by remember { mutableStateOf<CapturedPitchImage?>(null) }
    var lastSelectedAgentId by remember { mutableStateOf<String?>(null) }
    var toastMessage by remember { mutableStateOf<String?>(null) }
    var toastIsError by remember { mutableStateOf(false) }

    val overlayState by (pitchOverlay?.state?.collectAsState() ?: remember { mutableStateOf(PitchOverlayState()) })
    val overlayStore = remember { PitchOverlayStore() }
    SideEffect {
        // Temporarily suppress superimposed pitch bitmaps during the 2-frame PixelCopy window so
        // captures always record the underlying native Compose UI cleanly.
        overlayStore.syncFrom(overlayState, forceSuppress = pendingRequest != null)
    }

    val startCapture: () -> Unit = {
        if (submitter != null) {
            selectedTargetId = null
            capturedImage = null
            toastMessage = null
            pickMode = true
        }
    }

    // Automatically dismiss non-error confirmation toasts after a few seconds.
    LaunchedEffect(toastMessage, toastIsError) {
        if (toastMessage != null && !toastIsError) {
            delay(TOAST_DURATION_MS)
            toastMessage = null
        }
    }

    // Wait two frames after pickMode turns off so the pick overlay is fully removed from the
    // Window surface before PixelCopy captures the underlying native Compose UI.
    LaunchedEffect(pendingRequest) {
        val request = pendingRequest ?: return@LaunchedEffect
        withFrameNanos { }
        withFrameNanos { }
        val activity = context.findActivity()
        val window = activity?.window
        if (window == null) {
            toastIsError = true
            toastMessage = resources.getString(R.string.pitch_capture_no_window)
            pendingRequest = null
            return@LaunchedEffect
        }
        val result = windowCapturer.capture(window, request.cropRect)
        pendingRequest = null
        result.fold(
            onSuccess = { pngBytes ->
                val metadata = PitchCaptureMetadata(
                    targetId = request.targetId,
                    screen = request.screen.ifBlank { currentScreen },
                    widthPx = request.cropRect.width,
                    heightPx = request.cropRect.height,
                    widthDp = pixelsToDp(request.cropRect.width, density),
                    heightDp = pixelsToDp(request.cropRect.height, density),
                    density = density,
                    colorScheme = colorScheme,
                    label = request.label,
                )
                capturedImage = CapturedPitchImage(pngBytes = pngBytes, metadata = metadata)
                if (agentsLoaded.value == null && !agentsLoaded.loading) {
                    onRefreshAgents()
                }
            },
            onFailure = { error ->
                toastIsError = true
                toastMessage = error.message ?: resources.getString(R.string.pitch_capture_failed)
            },
        )
    }

    BackHandler(enabled = pickMode) {
        pickMode = false
        selectedTargetId = null
    }

    CompositionLocalProvider(
        LocalPitchTargetRegistry provides registry,
        LocalPitchOverlayStore provides overlayStore,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            val showPitchControls = !pickMode && pendingRequest == null && capturedImage == null
            val showButton = submitter != null && showPitchControls
            content(showButton, startCapture, showPitchControls)

            if (pickMode) {
                val targets = registry.targets
                val selectedTarget = selectedTargetId?.let { id -> targets.firstOrNull { it.targetId == id } }
                val windowSize = context.findActivity()?.window?.decorView?.let { it.width to it.height }
                PitchPickOverlay(
                    targets = targets,
                    selectedTarget = selectedTarget,
                    density = density,
                    onTapPoint = { pointInWindow ->
                        val hit = registry.hitTest(pointInWindow)
                        if (hit != null) {
                            if (hit.targetId == selectedTargetId) {
                                // Second tap on the already-highlighted target captures immediately.
                                val crop = windowSize?.let { (w, h) ->
                                    calculateCropRect(hit.boundsInWindow, w, h)
                                }
                                if (crop != null) {
                                    pickMode = false
                                    selectedTargetId = null
                                    pendingRequest = PendingCaptureRequest(
                                        targetId = hit.targetId,
                                        screen = hit.screen.ifBlank { currentScreen },
                                        label = hit.label,
                                        cropRect = crop,
                                    )
                                }
                            } else {
                                selectedTargetId = hit.targetId
                            }
                        }
                    },
                    onConfirmTarget = { target ->
                        val crop = windowSize?.let { (w, h) ->
                            calculateCropRect(target.boundsInWindow, w, h)
                        }
                        if (crop != null) {
                            pickMode = false
                            selectedTargetId = null
                            pendingRequest = PendingCaptureRequest(
                                targetId = target.targetId,
                                screen = target.screen.ifBlank { currentScreen },
                                label = target.label,
                                cropRect = crop,
                            )
                        } else {
                            toastIsError = true
                            toastMessage = resources.getString(R.string.pitch_capture_empty_bounds)
                            pickMode = false
                            selectedTargetId = null
                        }
                    },
                    onCaptureFullScreen = {
                        val crop = windowSize?.let { (w, h) -> fullScreenCropRect(w, h) }
                        if (crop != null) {
                            val screenKey = currentScreen.ifBlank { "native" }
                            pickMode = false
                            selectedTargetId = null
                            pendingRequest = PendingCaptureRequest(
                                targetId = "screen.$screenKey",
                                screen = screenKey,
                                label = resources.getString(R.string.pitch_full_screen_label),
                                cropRect = crop,
                            )
                        } else {
                            toastIsError = true
                            toastMessage = resources.getString(R.string.pitch_capture_no_window)
                            pickMode = false
                            selectedTargetId = null
                        }
                    },
                    onCancel = {
                        pickMode = false
                        selectedTargetId = null
                    },
                )
            }

            val activeCapture = capturedImage
            if (activeCapture != null && submitter != null) {
                PitchSubmissionDialog(
                    capture = activeCapture,
                    agentsLoaded = agentsLoaded,
                    activeVoiceAgentId = activeVoiceAgentId,
                    lastSelectedAgentId = lastSelectedAgentId,
                    activeTerminalAgentId = activeTerminalAgentId,
                    onRefreshAgents = onRefreshAgents,
                    onRepick = {
                        capturedImage = null
                        selectedTargetId = null
                        pickMode = true
                    },
                    onDismiss = {
                        capturedImage = null
                    },
                    onSubmit = { agent, note, onResult ->
                        lastSelectedAgentId = agent.agentId
                        coroutineScope.launch {
                            when (val result = submitter.submit(agent.agentId, activeCapture, note)) {
                                is ApiResult.Ok -> {
                                    pitchOverlay?.trackSubmission(
                                        agentId = result.value.agentId,
                                        imagePathOrId = result.value.imagePath,
                                        targetId = activeCapture.metadata.targetId,
                                        screen = activeCapture.metadata.screen,
                                        label = activeCapture.metadata.label,
                                    )
                                    capturedImage = null
                                    toastIsError = false
                                    toastMessage = resources.getString(R.string.pitch_sent_to, agent.title)
                                    onResult(null)
                                }
                                is ApiResult.Refused -> {
                                    val msg = result.message?.takeIf { it.isNotBlank() }
                                        ?: resources.getString(R.string.error_refused, result.code)
                                    onResult(msg)
                                }
                                is ApiResult.Failed -> {
                                    onResult(result.reason)
                                }
                                ApiResult.SignedOut -> {
                                    capturedImage = null
                                    onResult(null)
                                }
                            }
                        }
                    },
                )
            }

            toastMessage?.let { message ->
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .testTag("pitch_submission_toast"),
                    shape = MaterialTheme.shapes.medium,
                    color = if (toastIsError) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.inverseSurface
                    },
                    contentColor = if (toastIsError) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.inverseOnSurface
                    },
                    shadowElevation = 6.dp,
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        TextButton(
                            onClick = { toastMessage = null },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.dismiss),
                                color = if (toastIsError) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.inversePrimary
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PitchPickOverlay(
    targets: List<PitchTarget>,
    selectedTarget: PitchTarget?,
    density: Float,
    onTapPoint: (Offset) -> Unit,
    onConfirmTarget: (PitchTarget) -> Unit,
    onCaptureFullScreen: () -> Unit,
    onCancel: () -> Unit,
) {
    var overlayOriginInWindow by remember { mutableStateOf(Offset.Zero) }
    var bannerAtTop by remember { mutableStateOf(false) }
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("pitch_pick_overlay")
            .onGloballyPositioned { coords ->
                if (coords.isAttached) {
                    overlayOriginInWindow = coords.positionInWindow()
                }
            }
            .background(Color.Black.copy(alpha = 0.24f))
            .pointerInput(targets, overlayOriginInWindow) {
                detectTapGestures { localOffset ->
                    onTapPoint(localOffset + overlayOriginInWindow)
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val defaultStrokePx = 1.5.dp.toPx()
            val selectedStrokePx = 3.dp.toPx()
            for (target in targets) {
                if (target.targetId == selectedTarget?.targetId) continue
                val left = target.boundsInWindow.left - overlayOriginInWindow.x
                val top = target.boundsInWindow.top - overlayOriginInWindow.y
                val size = Size(target.boundsInWindow.width, target.boundsInWindow.height)
                drawRect(
                    color = FILL_DEFAULT,
                    topLeft = Offset(left, top),
                    size = size,
                )
                drawRect(
                    color = OUTLINE_DEFAULT,
                    topLeft = Offset(left, top),
                    size = size,
                    style = Stroke(width = defaultStrokePx, pathEffect = dashEffect),
                )
            }
            if (selectedTarget != null) {
                val left = selectedTarget.boundsInWindow.left - overlayOriginInWindow.x
                val top = selectedTarget.boundsInWindow.top - overlayOriginInWindow.y
                val size = Size(selectedTarget.boundsInWindow.width, selectedTarget.boundsInWindow.height)
                drawRect(
                    color = FILL_SELECTED,
                    topLeft = Offset(left, top),
                    size = size,
                )
                drawRect(
                    color = OUTLINE_SELECTED,
                    topLeft = Offset(left, top),
                    size = size,
                    style = Stroke(width = selectedStrokePx),
                )
            }
        }

        // Compact targetId badges over visible registered targets (and prominent badge on selected).
        val minWidthPx = with(LocalDensity.current) { 96.dp.toPx() }
        val minHeightPx = with(LocalDensity.current) { 32.dp.toPx() }
        for (target in targets) {
            val isSelected = target.targetId == selectedTarget?.targetId
            if (!isSelected && (target.boundsInWindow.width < minWidthPx || target.boundsInWindow.height < minHeightPx)) {
                continue
            }
            val badgeX = (target.boundsInWindow.left - overlayOriginInWindow.x).roundToInt().coerceAtLeast(0)
            val badgeY = (target.boundsInWindow.top - overlayOriginInWindow.y).roundToInt().coerceAtLeast(0)
            Surface(
                modifier = Modifier
                    .offset { IntOffset(badgeX, badgeY) }
                    .padding(2.dp),
                shape = RoundedCornerShape(4.dp),
                color = if (isSelected) OUTLINE_SELECTED else Color(0xCC0F172A),
                contentColor = if (isSelected) Color.Black else Color.White,
            ) {
                Text(
                    text = target.targetId,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
        }

        // Floating control banner (dockable bottom/top so every target can be tapped unobstructed).
        Surface(
            modifier = Modifier
                .align(if (bannerAtTop) Alignment.TopCenter else Alignment.BottomCenter)
                .then(if (bannerAtTop) Modifier.statusBarsPadding() else Modifier.navigationBarsPadding())
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .fillMaxWidth()
                .testTag("pitch_pick_banner"),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
            tonalElevation = 6.dp,
            shadowElevation = 6.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (selectedTarget != null) {
                    val widthDp = pixelsToDp(selectedTarget.boundsInWindow.width.toInt(), density)
                    val heightDp = pixelsToDp(selectedTarget.boundsInWindow.height.toInt(), density)
                    Text(
                        text = selectedTarget.label?.takeIf { it.isNotBlank() } ?: selectedTarget.targetId,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${selectedTarget.targetId} · ${widthDp}×${heightDp} dp",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("pitch_pick_selected_label"),
                    )
                } else {
                    Text(
                        text = stringResource(R.string.pitch_pick_hint),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Quiet(pluralStringResource(R.plurals.pitch_pick_targets_count, targets.size, targets.size))
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (selectedTarget != null) {
                        Button(
                            onClick = { onConfirmTarget(selectedTarget) },
                            modifier = Modifier.testTag("pitch_pick_confirm"),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text(stringResource(R.string.pitch_capture_confirm))
                        }
                    }
                    OutlinedButton(
                        onClick = onCaptureFullScreen,
                        modifier = Modifier.testTag("pitch_pick_fullscreen"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(stringResource(R.string.pitch_capture_fullscreen))
                    }
                    TextButton(
                        onClick = { bannerAtTop = !bannerAtTop },
                        modifier = Modifier.testTag("pitch_pick_dock_toggle"),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(
                            stringResource(
                                if (bannerAtTop) R.string.pitch_banner_dock_bottom else R.string.pitch_banner_dock_top,
                            ),
                        )
                    }
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier.testTag("pitch_pick_cancel"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        }
    }
}

@Composable
private fun PitchSubmissionDialog(
    capture: CapturedPitchImage,
    agentsLoaded: Loaded<List<AgentSummary>>,
    activeVoiceAgentId: String?,
    lastSelectedAgentId: String?,
    activeTerminalAgentId: String?,
    onRefreshAgents: () -> Unit,
    onRepick: () -> Unit,
    onDismiss: () -> Unit,
    onSubmit: (agent: AgentSummary, note: String, onDone: (errorMessage: String?) -> Unit) -> Unit,
) {
    val shareable = remember(agentsLoaded.value) {
        shareableAgents(agentsLoaded.value.orEmpty())
    }
    var selectedAgentId by remember(capture) {
        mutableStateOf(
            preferredTargetAgentId(
                agents = agentsLoaded.value.orEmpty(),
                activeVoiceAgentId = activeVoiceAgentId,
                lastSelectedAgentId = lastSelectedAgentId,
                activeTerminalAgentId = activeTerminalAgentId,
            ),
        )
    }
    // Once agents finish loading (or change), pick a preferred agent if none is selected yet.
    LaunchedEffect(shareable, activeVoiceAgentId, lastSelectedAgentId, activeTerminalAgentId) {
        if (selectedAgentId == null || shareable.none { it.agentId == selectedAgentId }) {
            selectedAgentId = preferredTargetAgentId(
                agents = shareable,
                activeVoiceAgentId = activeVoiceAgentId,
                lastSelectedAgentId = lastSelectedAgentId,
                activeTerminalAgentId = activeTerminalAgentId,
            )
        }
    }

    val selectedAgent = shareable.firstOrNull { it.agentId == selectedAgentId }
    var agentMenuOpen by remember { mutableStateOf(false) }
    var note by remember(capture) { mutableStateOf("") }
    var sending by remember(capture) { mutableStateOf(false) }
    var submitError by remember(capture) { mutableStateOf<String?>(null) }

    val previewBitmap = remember(capture.pngBytes) {
        try {
            BitmapFactory.decodeByteArray(capture.pngBytes, 0, capture.pngBytes.size)?.asImageBitmap()
        } catch (_: Exception) {
            null
        }
    }

    Dialog(
        onDismissRequest = { if (!sending) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp)
                .testTag("pitch_submission_dialog"),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.pitch_dialog_title),
                    style = MaterialTheme.typography.titleLarge,
                )

                // Cropped PNG preview thumbnail.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 80.dp, max = 180.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                        .padding(6.dp)
                        .testTag("pitch_preview_container"),
                    contentAlignment = Alignment.Center,
                ) {
                    if (previewBitmap != null) {
                        Image(
                            bitmap = previewBitmap,
                            contentDescription = stringResource(R.string.pitch_preview_description, capture.metadata.targetId),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 168.dp),
                        )
                    } else {
                        Quiet(stringResource(R.string.pitch_preview_unavailable))
                    }
                }

                // Target metadata summary.
                Column(
                    modifier = Modifier.fillMaxWidth().testTag("pitch_submission_metadata"),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = capture.metadata.targetId,
                        style = MaterialTheme.typography.labelLarge,
                        fontFamily = FontFamily.Monospace,
                    )
                    val metaLine = stringResource(
                        R.string.pitch_metadata_summary,
                        capture.metadata.screen.ifBlank { "native" },
                        capture.metadata.widthDp,
                        capture.metadata.heightDp,
                        formatDensity(capture.metadata.density),
                        capture.metadata.colorScheme.wireValue,
                    )
                    Quiet(metaLine)
                }

                // Target agent picker.
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.pitch_target_agent_label),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        TextButton(
                            onClick = onRefreshAgents,
                            enabled = !sending && !agentsLoaded.loading,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(stringResource(R.string.agents_refresh))
                        }
                    }

                    when {
                        agentsLoaded.loading && agentsLoaded.value == null -> {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Quiet(stringResource(R.string.pitch_agents_loading))
                            }
                        }
                        agentsLoaded.error != null && shareable.isEmpty() -> {
                            ErrorText(errorText(agentsLoaded.error))
                        }
                        shareable.isEmpty() -> {
                            Quiet(stringResource(R.string.pitch_no_running_agents))
                        }
                        else -> {
                            Box(modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(
                                    onClick = { agentMenuOpen = true },
                                    enabled = !sending,
                                    modifier = Modifier.fillMaxWidth().testTag("pitch_agent_picker"),
                                ) {
                                    Text(
                                        text = selectedAgent?.let { agentPickerLabel(it) }
                                            ?: stringResource(R.string.pitch_select_agent),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                DropdownMenu(
                                    expanded = agentMenuOpen,
                                    onDismissRequest = { agentMenuOpen = false },
                                ) {
                                    shareable.forEach { agent ->
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text(
                                                        text = agent.title,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    val detail = listOfNotNull(
                                                        agent.harness.takeIf { it.isNotBlank() },
                                                        agent.project,
                                                        agent.statusSummary.takeIf { it.isNotBlank() },
                                                    ).joinToString(" · ")
                                                    if (detail.isNotEmpty()) {
                                                        Quiet(detail)
                                                    }
                                                }
                                            },
                                            onClick = {
                                                selectedAgentId = agent.agentId
                                                agentMenuOpen = false
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Optional note input.
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text(stringResource(R.string.pitch_note_label)) },
                    placeholder = { Text(stringResource(R.string.pitch_note_placeholder)) },
                    enabled = !sending,
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth().testTag("pitch_note_input"),
                )

                submitError?.let { error ->
                    ErrorText(
                        text = error,
                        modifier = Modifier.testTag("pitch_submit_error"),
                    )
                }

                // Dialog actions: Re-pick, Cancel, Send.
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextButton(
                        onClick = onRepick,
                        enabled = !sending,
                        modifier = Modifier.testTag("pitch_repick_button"),
                    ) {
                        Text(stringResource(R.string.pitch_repick))
                    }
                    TextButton(
                        onClick = onDismiss,
                        enabled = !sending,
                        modifier = Modifier.testTag("pitch_cancel_button"),
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                    Button(
                        onClick = {
                            val target = selectedAgent ?: return@Button
                            sending = true
                            submitError = null
                            onSubmit(target, note) { err ->
                                sending = false
                                submitError = err
                            }
                        },
                        enabled = !sending && selectedAgent != null,
                        modifier = Modifier.testTag("pitch_send_button"),
                    ) {
                        Text(
                            stringResource(
                                if (sending) R.string.pitch_sending else R.string.pitch_send,
                            ),
                        )
                    }
                }
            }
        }
    }
}

private fun agentPickerLabel(agent: AgentSummary): String {
    val suffix = listOfNotNull(agent.harness.takeIf { it.isNotBlank() }, agent.project)
        .joinToString(" · ")
    return if (suffix.isNotEmpty()) "${agent.title} ($suffix)" else agent.title
}

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
