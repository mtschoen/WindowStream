package com.mtschoen.windowstream.viewer.xr

import android.view.Surface
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface as Material3Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mtschoen.windowstream.viewer.connection.ConnectionState
import com.mtschoen.windowstream.viewer.connection.ConnectionStatusText
import com.mtschoen.windowstream.viewer.control.StallCause
import com.mtschoen.windowstream.viewer.demo.stallCauseSuffix
import androidx.xr.compose.spatial.Subspace
import androidx.xr.compose.subspace.SpatialColumn
import androidx.xr.compose.subspace.SpatialExternalSurface
import androidx.xr.compose.subspace.SpatialPanel
import androidx.xr.compose.subspace.StereoMode
import androidx.xr.compose.subspace.layout.SubspaceModifier
import androidx.xr.compose.subspace.layout.height
import androidx.xr.compose.subspace.layout.movable
import androidx.xr.compose.subspace.layout.offset
import androidx.xr.compose.subspace.layout.rotate
import androidx.xr.compose.subspace.layout.width
import com.mtschoen.windowstream.viewer.control.WindowDescriptor

/**
 * The spatial window manager scene for the gxr (Android XR) flavor.
 *
 * Renders, inside a single [Subspace]:
 * - a persistent **drawer** panel listing the server's window catalogue; tapping
 *   a window spawns it (or is shown as already-open), plus the connection status
 *   and a retry control so a dropped connection is recoverable without leaving
 *   Full Space,
 * - one **window panel** per open stream - a movable [SpatialColumn] holding a
 *   2D chrome bar ([SpatialPanel], which captures input) above the video
 *   ([SpatialExternalSurface], which does not).
 *
 * All interaction is delegated upward via the callbacks; the Activity owns the
 * per-window runtime resources (decoder / sink / UDP) and the
 * [SpatialWindowManager] state. This composable is intentionally logic-free and
 * is excluded from coverage like the rest of the Compose-for-XR layer.
 *
 * Coordinate convention: the existing panels treat 1 meter as 1000 dp in
 * subspace units (`meters * 1000f`); reused here for offsets and sizes.
 */
@Composable
fun SpatialWindowManagerScene(
    windowCatalogue: Map<ULong, WindowDescriptor>,
    panels: List<SpatialPanelState>,
    connectionState: ConnectionState,
    onSpawn: (ULong) -> Unit,
    onClose: (ULong) -> Unit,
    onToggleMinimize: (ULong) -> Unit,
    onAdjustScale: (ULong, Float) -> Unit,
    onSurfaceProvided: (ULong, Surface) -> Unit,
    onSurfaceDestroyed: (ULong) -> Unit,
    onUndoClose: (ULong) -> Unit = {},
    onCommitClose: (ULong) -> Unit = {},
    onRequestHomeSpace: () -> Unit = {},
    onRetryRequested: () -> Unit = {},
) {
    // Placement is physical, not reading order: the subspace offset modifier mirrors x under
    // right-to-left locales, which would put the drawer on the right while still yawed left.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Subspace {
            // Drawer: an arm's reach away on a leftward bearing, yawed back toward
            // the origin so the user reads it square on rather than edge on. The
            // offset must precede the rotation; see DrawerPlacement for the yaw
            // sign and the modifier-order derivation.
            SpatialPanel(
                modifier = SubspaceModifier
                    .width((DrawerPlacement.WIDTH_METERS * METERS_TO_DP).dp)
                    .height((DrawerPlacement.HEIGHT_METERS * METERS_TO_DP).dp)
                    .offset(
                        x = (DRAWER_HORIZONTAL_OFFSET_METERS * METERS_TO_DP).dp,
                        z = (DRAWER_DEPTH_OFFSET_METERS * METERS_TO_DP).dp,
                    )
                    .rotate(yaw = DRAWER_FACING_YAW_DEGREES)
                    .movable()
            ) {
                WindowDrawerContent(
                    windowCatalogue = windowCatalogue,
                    panels = panels,
                    connectionState = connectionState,
                    onSpawn = onSpawn,
                    onClose = onClose,
                    onUndoClose = onUndoClose,
                    onCommitClose = onCommitClose,
                    onRequestHomeSpace = onRequestHomeSpace,
                    onRetryRequested = onRetryRequested,
                )
            }

            panels.forEachIndexed { index, panel ->
                val slotXMeters: Float = SpatialPanelLayout.computeSlotOffsetMeters(index, panels.size)
                WindowPanelColumn(
                    panel = panel,
                    slotXMeters = slotXMeters,
                    onClose = onClose,
                    onUndoClose = onUndoClose,
                    onCommitClose = onCommitClose,
                    onToggleMinimize = onToggleMinimize,
                    onAdjustScale = onAdjustScale,
                    onSurfaceProvided = onSurfaceProvided,
                    onSurfaceDestroyed = onSurfaceDestroyed,
                )
            }
        }
    }
}

@Composable
private fun WindowPanelColumn(
    panel: SpatialPanelState,
    slotXMeters: Float,
    onClose: (ULong) -> Unit,
    onUndoClose: (ULong) -> Unit,
    onCommitClose: (ULong) -> Unit,
    onToggleMinimize: (ULong) -> Unit,
    onAdjustScale: (ULong, Float) -> Unit,
    onSurfaceProvided: (ULong, Surface) -> Unit,
    onSurfaceDestroyed: (ULong) -> Unit,
) {
    val (panelWidthMeters, panelHeightMeters) = computePanelDimensionsMeters(
        panel.contentWidthPixels to panel.contentHeightPixels
    )
    val surfaceWidthDp: Float
    val surfaceHeightDp: Float
    if (panel.minimized) {
        // Keep the surface mounted (no decoder/surface-lifecycle churn) but tiny;
        // the stream is paused upstream so the frozen last frame costs no bandwidth.
        surfaceWidthDp = MINIMIZED_WIDTH_METERS * METERS_TO_DP
        surfaceHeightDp = (MINIMIZED_WIDTH_METERS / (panelWidthMeters / panelHeightMeters)) * METERS_TO_DP
    } else {
        surfaceWidthDp = panelWidthMeters * panel.scale * METERS_TO_DP
        surfaceHeightDp = panelHeightMeters * panel.scale * METERS_TO_DP
    }

    SpatialColumn(
        modifier = SubspaceModifier
            .offset(
                x = (slotXMeters * METERS_TO_DP).dp,
                z = (-PanelPlacement.DEFAULT_DISTANCE_METERS * METERS_TO_DP).dp,
            )
            .movable()
    ) {
        SpatialPanel(
            // No .height(): omitting it lets the SpatialPanel wrap to the measured
            // height of WindowChromeBar / WindowPendingCloseBar, so the panel cannot
            // clip the control row or the stalled-stream indicator row at any system
            // font scale (a fixed CHROME_HEIGHT_DP could not accommodate both at
            // large fontScale values). Confirmed via Android XR Jetpack Compose docs:
            // https://developer.android.com/develop/xr/jetpack-xr-sdk/ui-compose
            modifier = SubspaceModifier
                .width(surfaceWidthDp.dp.coerceAtLeast(CHROME_MIN_WIDTH_DP.dp))
        ) {
            if (panel.isPendingClose) {
                WindowPendingCloseBar(
                    panel = panel,
                    onUndoClose = onUndoClose,
                    onCommitClose = onCommitClose,
                )
            } else {
                WindowChromeBar(
                    panel = panel,
                    onClose = onClose,
                    onToggleMinimize = onToggleMinimize,
                    onAdjustScale = onAdjustScale,
                )
            }
        }

        if (!panel.isPendingClose) {
            SpatialExternalSurface(
                stereoMode = StereoMode.Mono,
                modifier = SubspaceModifier
                    .width(surfaceWidthDp.dp)
                    .height(surfaceHeightDp.dp)
            ) {
                onSurfaceCreated { providedSurface ->
                    onSurfaceProvided(panel.windowId, providedSurface)
                }
                onSurfaceDestroyed {
                    onSurfaceDestroyed(panel.windowId)
                }
            }
        }
    }
}

// ─── 2D content (rendered inside spatial panels) ──────────────────────────────

@Composable
private fun WindowDrawerContent(
    windowCatalogue: Map<ULong, WindowDescriptor>,
    panels: List<SpatialPanelState>,
    connectionState: ConnectionState,
    onSpawn: (ULong) -> Unit,
    onClose: (ULong) -> Unit,
    onUndoClose: (ULong) -> Unit,
    onCommitClose: (ULong) -> Unit,
    onRequestHomeSpace: () -> Unit,
    onRetryRequested: () -> Unit,
) {
    val panelsByWindowId: Map<ULong, SpatialPanelState> = panels.associateBy { it.windowId }
    val pendingClosePanels: List<SpatialPanelState> = panels.filter { it.isPendingClose }

    Material3Surface(color = MaterialTheme.colorScheme.surface) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Windows",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                val exitImmersiveInteractionSource = remember { MutableInteractionSource() }
                FilledTonalButton(
                    onClick = onRequestHomeSpace,
                    interactionSource = exitImmersiveInteractionSource,
                    modifier = Modifier
                        .defaultMinSize(
                            minWidth = EXIT_IMMERSIVE_MIN_WIDTH_DP.dp,
                            minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                        )
                        .hoverFocusOutline(exitImmersiveInteractionSource),
                ) {
                    Text("Exit Immersive", fontSize = 14.sp)
                }
            }

            ConnectionStatusRow(
                connectionState = connectionState,
                onRetryRequested = onRetryRequested,
            )

            for (pendingClosePanel in pendingClosePanels) {
                Material3Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Closed \"${pendingClosePanel.title}\"",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        val undoInteractionSource = remember { MutableInteractionSource() }
                        Button(
                            onClick = { onUndoClose(pendingClosePanel.windowId) },
                            interactionSource = undoInteractionSource,
                            modifier = Modifier
                                .defaultMinSize(
                                    minWidth = TEXT_BUTTON_MIN_WIDTH_DP.dp,
                                    minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                                )
                                .hoverFocusOutline(undoInteractionSource),
                        ) {
                            Text("Undo", fontSize = 14.sp)
                        }
                        val commitCloseInteractionSource = remember { MutableInteractionSource() }
                        FilledTonalButton(
                            onClick = { onCommitClose(pendingClosePanel.windowId) },
                            interactionSource = commitCloseInteractionSource,
                            modifier = Modifier
                                .defaultMinSize(
                                    minWidth = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                                    minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                                )
                                .hoverFocusOutline(commitCloseInteractionSource),
                        ) {
                            Text("×", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            if (windowCatalogue.isEmpty()) {
                Text(
                    text = "No windows available",
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            for ((windowId, descriptor) in windowCatalogue) {
                val panel: SpatialPanelState? = panelsByWindowId[windowId]
                val label: String = descriptor.title.ifBlank { descriptor.processName }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = label,
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // weight(1f) lets the title take remaining space and ellipsize
                        // instead of pushing the Open/Close button off the row.
                        modifier = Modifier.weight(1f),
                    )
                    when {
                        panel != null && panel.isPendingClose -> {
                            val undoInteractionSource = remember { MutableInteractionSource() }
                            Button(
                                onClick = { onUndoClose(windowId) },
                                interactionSource = undoInteractionSource,
                                modifier = Modifier
                                    .defaultMinSize(
                                        minWidth = TEXT_BUTTON_MIN_WIDTH_DP.dp,
                                        minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                                    )
                                    .hoverFocusOutline(undoInteractionSource),
                            ) {
                                Text("Undo", fontSize = 14.sp)
                            }
                        }
                        panel != null -> {
                            val closeInteractionSource = remember { MutableInteractionSource() }
                            FilledTonalButton(
                                onClick = { onClose(windowId) },
                                interactionSource = closeInteractionSource,
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f),
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                                modifier = Modifier
                                    .defaultMinSize(
                                        minWidth = TEXT_BUTTON_MIN_WIDTH_DP.dp,
                                        minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                                    )
                                    .hoverFocusOutline(closeInteractionSource),
                            ) {
                                Text("Close", fontSize = 14.sp)
                            }
                        }
                        else -> {
                            val openInteractionSource = remember { MutableInteractionSource() }
                            Button(
                                onClick = { onSpawn(windowId) },
                                interactionSource = openInteractionSource,
                                modifier = Modifier
                                    .defaultMinSize(
                                        minWidth = TEXT_BUTTON_MIN_WIDTH_DP.dp,
                                        minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                                    )
                                    .hoverFocusOutline(openInteractionSource),
                            ) {
                                Text("Open", fontSize = 14.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Connection status line and retry control for the spatial drawer. Wording and
 * enable state come from [ConnectionStatusText], the same pure logic the 2D
 * drawer ([com.mtschoen.windowstream.viewer.demo.WindowDrawerOverlay]) uses, so
 * a dropped connection is recoverable without exiting Full Space.
 *
 * The retry control is always laid out and ghosted when it does not apply,
 * matching [com.mtschoen.windowstream.viewer.demo.WindowDrawerOverlay]'s
 * convention of never popping controls in or out on transient state.
 */
@Composable
private fun ConnectionStatusRow(
    connectionState: ConnectionState,
    onRetryRequested: () -> Unit,
) {
    val isRetryable: Boolean = ConnectionStatusText.isRetryable(connectionState)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = ConnectionStatusText.describe(connectionState),
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        val retryInteractionSource = remember { MutableInteractionSource() }
        FilledTonalButton(
            onClick = onRetryRequested,
            enabled = isRetryable,
            interactionSource = retryInteractionSource,
            modifier = Modifier
                .defaultMinSize(
                    minWidth = TEXT_BUTTON_MIN_WIDTH_DP.dp,
                    minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                )
                .alpha(if (isRetryable) 1f else GHOSTED_ALPHA)
                .hoverFocusOutline(retryInteractionSource),
        ) {
            Text("Retry", fontSize = 14.sp)
        }
    }
}

@Composable
private fun WindowPendingCloseBar(
    panel: SpatialPanelState,
    onUndoClose: (ULong) -> Unit,
    onCommitClose: (ULong) -> Unit,
) {
    Material3Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Closed \"${panel.title}\"",
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            val undoInteractionSource = remember { MutableInteractionSource() }
            Button(
                onClick = { onUndoClose(panel.windowId) },
                interactionSource = undoInteractionSource,
                modifier = Modifier
                    .defaultMinSize(
                        minWidth = TEXT_BUTTON_MIN_WIDTH_DP.dp,
                        minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                    )
                    .hoverFocusOutline(undoInteractionSource),
            ) {
                Text("Undo", fontSize = 14.sp)
            }
            val commitCloseInteractionSource = remember { MutableInteractionSource() }
            FilledTonalButton(
                onClick = { onCommitClose(panel.windowId) },
                interactionSource = commitCloseInteractionSource,
                modifier = Modifier
                    .defaultMinSize(
                        minWidth = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                        minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                    )
                    .hoverFocusOutline(commitCloseInteractionSource),
            ) {
                Text("×", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun WindowChromeBar(
    panel: SpatialPanelState,
    onClose: (ULong) -> Unit,
    onToggleMinimize: (ULong) -> Unit,
    onAdjustScale: (ULong, Float) -> Unit,
) {
    Material3Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = panel.title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    // weight(1f) keeps the chrome buttons (-/+/minimize/x) on-row even
                    // when the window title is long.
                    modifier = Modifier.weight(1f),
                )
                if (!panel.minimized) {
                    val shrinkInteractionSource = remember { MutableInteractionSource() }
                    FilledTonalButton(
                        onClick = { onAdjustScale(panel.windowId, -SpatialPanelLayout.SCALE_STEP) },
                        interactionSource = shrinkInteractionSource,
                        modifier = Modifier
                            .defaultMinSize(
                                minWidth = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                                minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                            )
                            .hoverFocusOutline(shrinkInteractionSource),
                    ) {
                        Text("−", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                    val growInteractionSource = remember { MutableInteractionSource() }
                    FilledTonalButton(
                        onClick = { onAdjustScale(panel.windowId, SpatialPanelLayout.SCALE_STEP) },
                        interactionSource = growInteractionSource,
                        modifier = Modifier
                            .defaultMinSize(
                                minWidth = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                                minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                            )
                            .hoverFocusOutline(growInteractionSource),
                    ) {
                        Text("+", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                }
                val toggleMinimizeInteractionSource = remember { MutableInteractionSource() }
                FilledTonalButton(
                    onClick = { onToggleMinimize(panel.windowId) },
                    interactionSource = toggleMinimizeInteractionSource,
                    modifier = Modifier
                        .defaultMinSize(
                            minWidth = MINIMIZE_RESTORE_MIN_WIDTH_DP.dp,
                            minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                        )
                        .hoverFocusOutline(toggleMinimizeInteractionSource),
                ) {
                    Text(
                        text = if (panel.minimized) "Restore" else "Minimize",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                val closeInteractionSource = remember { MutableInteractionSource() }
                Button(
                    onClick = { onClose(panel.windowId) },
                    interactionSource = closeInteractionSource,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier
                        .defaultMinSize(
                            minWidth = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                            minHeight = HoverFocusAffordance.RECOMMENDED_TARGET_DP.dp,
                        )
                        .hoverFocusOutline(closeInteractionSource),
                ) {
                    Text("×", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }
            }
            if (panel.isStalled) {
                StallIndicator(cause = panel.stallCause)
            }
        }
    }
}

@Composable
private fun StallIndicator(cause: StallCause?) {
    Material3Surface(color = Color(0xFFB71C1C)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Source not rendering${stallCauseSuffix(cause)}",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Draws the shared hover/focus affordance: a border in the mid grey
 * [HoverFocusAffordance.OUTLINE_COLOR_ARGB] that appears while
 * [interactionSource] reports hovered or focused, using every button's
 * shared pill shape ([ButtonDefaults.shape]) so the outline traces the
 * control it surrounds. One colour for every control: the grey is tuned to
 * clear 3:1 against both the dark panel surface and the light primary fill
 * (see the constant), because a ring that matches either neighbour
 * disappears against it.
 * See [HoverFocusAffordance] for why a hand-ray or controller pointer drives
 * this with no XR-specific input plumbing: eye-tracking hover is drawn by
 * the system instead and withheld from the app for privacy.
 */
@Composable
private fun Modifier.hoverFocusOutline(interactionSource: MutableInteractionSource): Modifier {
    val isHovered: Boolean by interactionSource.collectIsHoveredAsState()
    val isFocused: Boolean by interactionSource.collectIsFocusedAsState()
    return if (HoverFocusAffordance.isActive(isHovered, isFocused)) {
        border(HoverFocusAffordance.BORDER_WIDTH_DP.dp, Color(HoverFocusAffordance.OUTLINE_COLOR_ARGB), ButtonDefaults.shape)
    } else {
        this
    }
}

private const val METERS_TO_DP: Float = 1000f
private val DRAWER_HORIZONTAL_OFFSET_METERS: Float = DrawerPlacement.horizontalOffsetMeters(
    DrawerPlacement.DEFAULT_DISTANCE_METERS,
    DrawerPlacement.DEFAULT_LEFTWARD_BEARING_DEGREES,
)
private val DRAWER_DEPTH_OFFSET_METERS: Float = DrawerPlacement.depthOffsetMeters(
    DrawerPlacement.DEFAULT_DISTANCE_METERS,
    DrawerPlacement.DEFAULT_LEFTWARD_BEARING_DEGREES,
)
private val DRAWER_FACING_YAW_DEGREES: Float = DrawerPlacement.facingYawDegrees(
    DrawerPlacement.DEFAULT_LEFTWARD_BEARING_DEGREES,
)
private const val CHROME_MIN_WIDTH_DP: Float = 460f
private const val MINIMIZED_WIDTH_METERS: Float = 0.3f
private const val GHOSTED_ALPHA: Float = 0.4f

// Wide button minimum widths. Height is unified to
// HoverFocusAffordance.RECOMMENDED_TARGET_DP for every control, wide or
// square, so hand-ray/controller pointing meets the same vertical target
// everywhere in the drawer and chrome bar rather than alternating between
// 48dp and 56dp row to row.
private const val EXIT_IMMERSIVE_MIN_WIDTH_DP: Float = 140f
private const val TEXT_BUTTON_MIN_WIDTH_DP: Float = 84f
private const val MINIMIZE_RESTORE_MIN_WIDTH_DP: Float = 100f

