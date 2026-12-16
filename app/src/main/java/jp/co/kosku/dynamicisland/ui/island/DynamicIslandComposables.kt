package jp.co.kosku.dynamicisland.ui.island

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.co.kosku.dynamicisland.AppContainer
import jp.co.kosku.dynamicisland.core.settings.IslandSettingsState
import jp.co.kosku.dynamicisland.domain.model.AppNotificationItem
import jp.co.kosku.dynamicisland.domain.model.IslandContent
import jp.co.kosku.dynamicisland.domain.model.IslandUiState
import jp.co.kosku.dynamicisland.lyrics.model.LookupState
import jp.co.kosku.dynamicisland.lyrics.model.LyricsUiState
import jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot
import jp.co.kosku.dynamicisland.lyrics.sync.LyricsSyncAdjustments
import jp.co.kosku.dynamicisland.lyrics.sync.PositionResolver
import jp.co.kosku.dynamicisland.ui.lyrics.CollapsedLyricLine
import jp.co.kosku.dynamicisland.ui.lyrics.LyricsView
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Locale

private val IslandBlack = Color(0xFF050507)
private val AccentBlue = Color(0xFF8AB4FF)
private val TextPrimary = Color(0xFFF2F4F8)
private val TextSecondary = Color(0xFFB3B9C7)
private val TextMuted = Color(0xFF7A8090)
private val DividerColor = Color(0xFF23252D)
private val CardColor = Color(0xFF15161C)
private val ArtworkRingTrack = Color(0x33FFFFFF)
private const val LYRICS_TICK_INTERVAL_MS = 33L

private val IslandColorScheme = darkColorScheme(
    primary = AccentBlue,
    onPrimary = Color.Black,
    background = IslandBlack,
    onBackground = TextPrimary,
    surface = IslandBlack,
    onSurface = TextPrimary,
    surfaceVariant = CardColor,
    onSurfaceVariant = TextSecondary,
    outline = Color(0xFF3A3D49)
)

/**
 * Root of the overlay UI. The WindowManager surface wraps the visible island
 * content so touches outside the island reach the app underneath.
 */
@Composable
fun DynamicIslandRoot(
    container: AppContainer,
    onResizeWindow: (widthPx: Int, heightPx: Int, reason: String) -> Boolean,
    onTransitioningChange: (Boolean) -> Unit = {}
) {
    val state by container.islandState.collectAsState()
    val artwork by container.artwork.collectAsState()
    val settings by container.settings.state.collectAsState()

    IslandTicker(container = container, state = state)

    val primary = state.primary
    if (primary is IslandContent.Idle && primary.hideCompletely) {
        LaunchedEffect(Unit) {
            onResizeWindow(1, 1, "hidden-idle")
        }
        return
    }

    var expanded by remember { mutableStateOf(false) }
    var preparingExpansion by remember { mutableStateOf(false) }
    var preparingCollapse by remember { mutableStateOf(false) }
    var preparedExpandedSize by remember { mutableStateOf(IntSize.Zero) }
    var preparedCollapsedSize by remember { mutableStateOf(IntSize.Zero) }
    var expandedWindowReady by remember { mutableStateOf(false) }
    var transitionGeneration by remember { mutableStateOf(0) }
    var stableIslandSize by remember { mutableStateOf(IntSize.Zero) }
    var measuredStableSize by remember { mutableStateOf(IntSize.Zero) }
    var measuredStableRevision by remember { mutableStateOf(0) }
    var pendingShrinkSize by remember { mutableStateOf<IntSize?>(null) }
    val latestIslandSize = remember { IslandSizeHolder() }
    val canExpand = primary !is IslandContent.Idle
    val contentTransition = updateTransition(
        targetState = expanded && canExpand,
        label = "island-expanded-content"
    )

    // While the window is being resized / animated it can be larger than the visible
    // island. Disable incoming touches for that period so the transparent margin does
    // not swallow taps meant for the app underneath. The overlay service translates
    // this into WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.
    val windowTransitioning = preparingExpansion || preparingCollapse ||
        contentTransition.isRunning || pendingShrinkSize != null
    LaunchedEffect(windowTransitioning) {
        onTransitioningChange(windowTransitioning)
    }

    LaunchedEffect(canExpand) {
        if (!canExpand) {
            transitionGeneration++
            preparingExpansion = false
            preparingCollapse = false
            expandedWindowReady = false
            expanded = false
        }
    }

    // Always measure a fresh expanded endpoint before opening. In particular, never
    // reuse a size merely because the WindowManager already has the expanded bounds.
    LaunchedEffect(preparingExpansion, preparedExpandedSize, transitionGeneration, canExpand) {
        if (!preparingExpansion || !canExpand ||
            preparedExpandedSize.width <= 0 || preparedExpandedSize.height <= 0
        ) return@LaunchedEffect

        val generation = transitionGeneration
        val size = preparedExpandedSize
        val resized = onResizeWindow(size.width, size.height, "expand-start")
        if (resized && generation == transitionGeneration && preparingExpansion && canExpand) {
            expandedWindowReady = true
            expanded = true
            preparingExpansion = false
        } else if (generation == transitionGeneration) {
            preparingExpansion = false
        }
    }

    // The collapsed endpoint can change while expanded; measure it once on collapse,
    // then animate between two fixed endpoint layouts rather than squeezing content.
    LaunchedEffect(preparingCollapse, preparedCollapsedSize, transitionGeneration, canExpand) {
        if (!preparingCollapse || !canExpand ||
            preparedCollapsedSize.width <= 0 || preparedCollapsedSize.height <= 0
        ) return@LaunchedEffect
        val generation = transitionGeneration
        if (generation == transitionGeneration && preparingCollapse) {
            expanded = false
            preparingCollapse = false
        }
    }

    // Cancellation plus a generation check prevents stale collapse completion from shrinking.
    LaunchedEffect(
        transitionGeneration,
        expanded,
        preparingExpansion,
        preparingCollapse,
        expandedWindowReady
    ) {
        if (expanded || preparingExpansion || preparingCollapse || !expandedWindowReady) {
            return@LaunchedEffect
        }
        val generation = transitionGeneration
        snapshotFlow { !contentTransition.currentState && !contentTransition.isRunning }
            .first { it }
        withFrameNanos { }
        if (generation == transitionGeneration && !expanded &&
            !preparingExpansion && !preparingCollapse
        ) {
            expandedWindowReady = false
        }
    }

    // Growth applies immediately. Shrink waits for a quiet interval so lyrics updates
    // cannot cause repeated overlay resizes.
    LaunchedEffect(
        pendingShrinkSize,
        contentTransition.isRunning,
        preparingExpansion,
        preparingCollapse
    ) {
        val candidate = pendingShrinkSize ?: return@LaunchedEffect
        if (contentTransition.isRunning || preparingExpansion || preparingCollapse) {
            return@LaunchedEffect
        }
        delay(SHRINK_DEBOUNCE_MS)
        if (pendingShrinkSize == candidate && !contentTransition.isRunning &&
            !preparingExpansion && !preparingCollapse
        ) {
            stableIslandSize = candidate
            pendingShrinkSize = null
        }
    }

    // A transition can report its final size before isRunning flips to false.
    // Re-sample after a frame so the last stable endpoint is never missed.
    LaunchedEffect(
        contentTransition.isRunning,
        expanded,
        preparingExpansion,
        preparingCollapse
    ) {
        if (contentTransition.isRunning || preparingExpansion || preparingCollapse) {
            return@LaunchedEffect
        }
        withFrameNanos { }
        if (!contentTransition.isRunning && !preparingExpansion && !preparingCollapse) {
            measuredStableSize = latestIslandSize.value
            measuredStableRevision++
        }
    }

    LaunchedEffect(measuredStableRevision) {
        val size = measuredStableSize
        if (size.width <= 0 || size.height <= 0) return@LaunchedEffect
        if (expanded) preparedExpandedSize = size else preparedCollapsedSize = size

        if (stableIslandSize.width <= 0 || stableIslandSize.height <= 0) {
            stableIslandSize = size
            pendingShrinkSize = null
        } else {
            val grownSize = IntSize(
                maxOf(stableIslandSize.width, size.width),
                maxOf(stableIslandSize.height, size.height)
            )
            if (grownSize != stableIslandSize) stableIslandSize = grownSize
            pendingShrinkSize = size.takeIf {
                it.width < stableIslandSize.width || it.height < stableIslandSize.height
            }
        }
    }

    // Only stable sizes update the window; animation frames never call updateViewLayout.
    LaunchedEffect(stableIslandSize) {
        val size = stableIslandSize
        if (size.width > 0 && size.height > 0) {
            onResizeWindow(size.width, size.height, "stable-content")
        }
    }

    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val panelWidth = (configuration.screenWidthDp.dp - 24.dp).coerceIn(200.dp, 360.dp)
    val panelWidthPx = with(density) { panelWidth.roundToPx() }
    val screenHeightPx = with(density) { configuration.screenHeightDp.dp.roundToPx().coerceAtLeast(1) }
    val islandConstraints = Constraints(
        minWidth = 0,
        maxWidth = panelWidthPx,
        minHeight = 0,
        maxHeight = screenHeightPx
    )
    val maxDragPx = with(density) { 56.dp.toPx() }
    val dragX = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val interactionSource = remember { MutableInteractionSource() }

    MaterialTheme(colorScheme = IslandColorScheme) {
        SubcomposeLayout { rootConstraints ->
            val island = subcompose("visible-island") {
                // The opaque island body is a plain, non-animated layer outside the
                // content crossfade. Keeping it off Material Surface and outside the
                // transition guarantees the backdrop stays fully opaque while opening
                // and closing instead of transiently fading with the content.
                Box(
                    modifier = Modifier
                        .widthIn(max = panelWidth)
                        .graphicsLayer { translationX = dragX.value }
                        .clip(RoundedCornerShape(28.dp))
                        .background(IslandBlack)
                        .onSizeChanged { size ->
                            latestIslandSize.value = size
                            if (!contentTransition.isRunning && size.width > 0 && size.height > 0) {
                                when {
                                    preparingExpansion && !expanded -> preparedCollapsedSize = size
                                    preparingCollapse && expanded -> preparedExpandedSize = size
                                    !preparingExpansion && !preparingCollapse -> {
                                        measuredStableSize = size
                                        measuredStableRevision++
                                    }
                                }
                            }
                        }
                        .pointerInput(canExpand) {
                            if (!canExpand) return@pointerInput
                            detectHorizontalDragGestures(
                                onDragEnd = {
                                    scope.launch {
                                        dragX.animateTo(
                                            targetValue = 0f,
                                            animationSpec = spring(dampingRatio = 0.55f, stiffness = 380f)
                                        )
                                    }
                                },
                                onDragCancel = {
                                    scope.launch {
                                        dragX.animateTo(0f, spring(dampingRatio = 0.6f, stiffness = 400f))
                                    }
                                }
                            ) { change, dragAmount ->
                                change.consume()
                                val target = (dragX.value + dragAmount).coerceIn(-maxDragPx, maxDragPx)
                                scope.launch { dragX.snapTo(target) }
                            }
                        }
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            enabled = canExpand
                        ) {
                            transitionGeneration++
                            pendingShrinkSize = null
                            when {
                                preparingExpansion -> {
                                    preparingExpansion = false
                                    preparedExpandedSize = IntSize.Zero
                                }
                                preparingCollapse -> {
                                    preparingCollapse = false
                                    preparedCollapsedSize = IntSize.Zero
                                }
                                expanded -> {
                                    preparedCollapsedSize = IntSize.Zero
                                    preparingCollapse = true
                                }
                                canExpand -> {
                                    expandedWindowReady = false
                                    preparedExpandedSize = IntSize.Zero
                                    preparingExpansion = true
                                }
                            }
                        }
                ) {
                    CompositionLocalProvider(LocalContentColor provides TextPrimary) {
                        contentTransition.AnimatedContent(
                            transitionSpec = {
                                fadeIn(tween(120, delayMillis = 20)) togetherWith fadeOut(tween(90)) using
                                    SizeTransform(clip = true) { _, _ ->
                                        spring(dampingRatio = 0.8f, stiffness = 280f)
                                    }
                            },
                            contentAlignment = Alignment.TopCenter
                        ) { isExpanded ->
                            val endpointSize = when {
                                !contentTransition.isRunning -> IntSize.Zero
                                isExpanded -> preparedExpandedSize
                                else -> preparedCollapsedSize
                            }
                            val pinModifier = if (endpointSize.width > 0 && endpointSize.height > 0) {
                                Modifier.requiredSize(
                                    width = with(density) { endpointSize.width.toDp() },
                                    height = with(density) { endpointSize.height.toDp() }
                                )
                            } else Modifier
                            Box(modifier = pinModifier, contentAlignment = Alignment.TopCenter) {
                                if (isExpanded) {
                                    ExpandedContent(container, state, artwork, settings, panelWidth)
                                } else {
                                    CollapsedContent(container, state, artwork, settings)
                                }
                            }
                        }
                    }
                }
            }.single().measure(islandConstraints)

            val expandedPremeasure = if (preparingExpansion) {
                subcompose("expanded-endpoint-premeasure") {
                    ExpandedContentPremeasure(
                        container = container,
                        state = state,
                        artwork = artwork,
                        settings = settings,
                        width = panelWidth,
                        maxHeight = configuration.screenHeightDp.dp,
                        onMeasured = { preparedExpandedSize = it }
                    )
                }.single().measure(islandConstraints)
            } else null
            val collapsedPremeasure = if (preparingCollapse) {
                subcompose("collapsed-endpoint-premeasure") {
                    CollapsedContentPremeasure(
                        container = container,
                        state = state,
                        artwork = artwork,
                        settings = settings,
                        maxWidth = panelWidth,
                        maxHeight = configuration.screenHeightDp.dp,
                        onMeasured = { preparedCollapsedSize = it }
                    )
                }.single().measure(islandConstraints)
            } else null

            val rootWidth = island.width.coerceIn(rootConstraints.minWidth, rootConstraints.maxWidth)
            val rootHeight = island.height.coerceIn(rootConstraints.minHeight, rootConstraints.maxHeight)
            layout(rootWidth, rootHeight) {
                island.placeRelative((rootWidth - island.width) / 2, 0)
                expandedPremeasure?.place(0, 0)
                collapsedPremeasure?.place(0, 0)
            }
        }
    }
}

private class IslandSizeHolder(var value: IntSize = IntSize.Zero)

/** Debounce only size reductions; growth restores the visible content immediately. */
private const val SHRINK_DEBOUNCE_MS = 150L

/** Measures expanded content with finite bounds without resizing the parent window. */
@Composable
private fun ExpandedContentPremeasure(
    container: AppContainer,
    state: IslandUiState,
    artwork: ImageBitmap?,
    settings: IslandSettingsState,
    width: Dp,
    maxHeight: Dp,
    onMeasured: (IntSize) -> Unit
) {
    val density = LocalDensity.current
    val widthPx = with(density) { width.roundToPx() }
    val maxHeightPx = with(density) { maxHeight.roundToPx() }
    SubcomposeLayout { constraints ->
        val expanded = subcompose("expanded-content-premeasure") {
            Box(
                Modifier
                    .graphicsLayer { alpha = 0f }
                    .onSizeChanged(onMeasured)
            ) {
                ExpandedContent(container, state, artwork, settings, width)
            }
        }.single().measure(
            Constraints(
                minWidth = widthPx,
                maxWidth = widthPx,
                minHeight = 0,
                maxHeight = maxHeightPx.coerceAtLeast(1)
            )
        )
        layout(constraints.minWidth, constraints.minHeight) {
            // The premeasured subtree remains completely outside the current window bounds.
            expanded.place(-expanded.width, 0)
        }
    }
}

/** Composes a collapsed duplicate only during the one-shot collapse preparation. */
@Composable
private fun CollapsedContentPremeasure(
    container: AppContainer,
    state: IslandUiState,
    artwork: ImageBitmap?,
    settings: IslandSettingsState,
    maxWidth: Dp,
    maxHeight: Dp,
    onMeasured: (IntSize) -> Unit
) {
    val density = LocalDensity.current
    val maxWidthPx = with(density) { maxWidth.roundToPx() }
    val maxHeightPx = with(density) { maxHeight.roundToPx() }
    SubcomposeLayout { constraints ->
        val collapsed = subcompose("collapsed-content-premeasure") {
            Box(
                Modifier
                    .graphicsLayer { alpha = 0f }
                    .onSizeChanged(onMeasured)
            ) {
                CollapsedContent(container, state, artwork, settings)
            }
        }.single().measure(
            Constraints(
                minWidth = 0,
                maxWidth = maxWidthPx,
                minHeight = 0,
                maxHeight = maxHeightPx.coerceAtLeast(1)
            )
        )
        layout(constraints.minWidth, constraints.minHeight) {
            collapsed.place(-collapsed.width, 0)
        }
    }
}

/**
 * Battery-aware ticker.
 *
 * The media/timer state is read from [AppContainer], not from the currently displayed
 * [IslandUiState]. A transient source-only alert hides the media row, but playback (and
 * the PlaybackGate) must keep advancing. Likewise a timer can be in the secondary rows
 * and still needs its display refreshed.
 *
 *  - any playback or running timer -> 1 Hz baseline (keeps gate/timer alive)
 *  - lyrics visible + playing      -> additionally ~30 Hz interpolation (`withFrameMillis`)
 *  - paused / idle                 -> no polling at all
 */
@Composable
private fun IslandTicker(container: AppContainer, state: IslandUiState) {
    val media by container.media.collectAsState()
    val timer by container.timer.collectAsState()
    val mediaPlaying = media?.isPlaying == true
    val timerCandidate = timer?.takeIf { it.isRunningAt(container.clock.nowMs()) }
    // Secondary rows never render lyrics, so only the primary media slot needs 30 Hz.
    val lyricsVisible = (state.primary as? IslandContent.Media)?.lyricsUiState is LyricsUiState.Active

    LaunchedEffect(mediaPlaying, timerCandidate) {
        if (!mediaPlaying && timerCandidate == null) return@LaunchedEffect
        while (true) {
            delay(1_000L)
            container.tick()
            val now = container.clock.nowMs()
            val mediaStillPlaying = container.media.value?.isPlaying == true
            val timerStillRunning = container.timer.value?.isRunningAt(now) == true
            if (!mediaStillPlaying && !timerStillRunning) break
        }
    }

    LaunchedEffect(mediaPlaying, lyricsVisible) {
        if (!mediaPlaying || !lyricsVisible) return@LaunchedEffect
        var lastTickFrameMs = 0L
        while (true) {
            withFrameMillis { frameTimeMs ->
                if (frameTimeMs - lastTickFrameMs >= LYRICS_TICK_INTERVAL_MS) {
                    lastTickFrameMs = frameTimeMs
                    container.tick()
                }
            }
        }
    }
}

// ---- Collapsed ----

@Composable
private fun CollapsedContent(
    container: AppContainer,
    state: IslandUiState,
    artwork: ImageBitmap?,
    settings: IslandSettingsState
) {
    val headsUp = state.secondary
        .filterIsInstance<IslandContent.Notifications>()
        .firstOrNull()
        ?.headsUpAlert
    when (val primary = state.primary) {
        is IslandContent.Media -> CollapsedMedia(container, primary, artwork, settings, headsUp)
        is IslandContent.Timer -> CollapsedTimer(container, primary, headsUp)
        is IslandContent.Notifications -> CollapsedNotifications(container, primary)
        is IslandContent.Idle -> Box(Modifier.size(width = 32.dp, height = 20.dp))
    }
}

@Composable
private fun CollapsedMedia(
    container: AppContainer,
    media: IslandContent.Media,
    artwork: ImageBitmap?,
    settings: IslandSettingsState,
    headsUp: AppNotificationItem?
) {
    Row(
        modifier = Modifier.height(40.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ArtworkCircle(container, artwork, media.snapshot, 28.dp)
        PlaybackWaveform(
            isPlaying = media.snapshot.isPlaying,
            barColor = AccentBlue,
            modifier = Modifier.width(18.dp)
        )
        CollapsedMediaTickerLabel(
            container = container,
            media = media,
            settings = settings,
            modifier = Modifier.weight(1f, fill = false).widthIn(max = 180.dp)
        )
        headsUp?.let { NotificationBadge(container, it) }
    }
}

@Composable
private fun CollapsedMediaTickerLabel(
    container: AppContainer,
    media: IslandContent.Media,
    settings: IslandSettingsState,
    modifier: Modifier
) {
    val nowMs by container.nowElapsedMs.collectAsState()
    val lyrics = liveLyrics(media, nowMs)
    if (lyrics is LyricsUiState.Active) {
        CollapsedLyricLine(
            active = lyrics,
            positionMs = PositionResolver.resolve(media.snapshot, nowMs),
            wordSyncEnabled = settings.wordSyncEnabled,
            fontSize = 12.sp,
            modifier = modifier.widthIn(max = 172.dp)
        )
    } else {
        val title = media.snapshot.title.ifBlank { "再生中" }
        val artist = media.snapshot.artist
        Text(
            text = if (artist.isBlank()) title else "$title — $artist",
            color = TextPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier
        )
    }
}

@Composable
private fun CollapsedTimer(
    container: AppContainer,
    timer: IslandContent.Timer,
    headsUp: AppNotificationItem?
) {
    Row(
        modifier = Modifier.height(40.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Text(text = "⏱", color = Color(0xFFFFB74D), fontSize = 13.sp)
        CollapsedTimerValue(container, timer)
        if (timer.isCountUp) {
            Text(text = "経過", color = TextMuted, fontSize = 9.sp)
        }
        headsUp?.let { NotificationBadge(container, it) }
    }
}

@Composable
private fun CollapsedTimerValue(container: AppContainer, timer: IslandContent.Timer) {
    val nowMs by container.nowElapsedMs.collectAsState()
    Text(
        text = formatDuration(timerRemaining(timer, nowMs), alwaysShowHours = false),
        color = TextPrimary,
        fontSize = 14.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace
    )
}

@Composable
private fun CollapsedNotifications(container: AppContainer, notifications: IslandContent.Notifications) {
    val alert = notifications.headsUpAlert
    if (alert != null) {
        Row(
            modifier = Modifier.height(40.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HeadsUpInline(
                container = container,
                item = alert,
                modifier = Modifier.widthIn(max = 310.dp)
            )
        }
        return
    }
    Row(
        modifier = Modifier.height(40.dp).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        notifications.items.forEach { item ->
            AppIconFromContainer(container, item.packageName, item.appLabel, 22.dp)
        }
        if (notifications.overflowCount > 0) {
            Text(
                text = "+${notifications.overflowCount}",
                color = Color(0xFFD5DAE5),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun NotificationBadge(
    container: AppContainer,
    item: AppNotificationItem,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .size(24.dp)
            .clip(CircleShape)
            .background(AccentBlue.copy(alpha = 0.9f)),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(IslandBlack),
            contentAlignment = Alignment.Center
        ) {
            AppIconFromContainer(container, item.packageName, item.appLabel, 18.dp)
        }
    }
}

@Composable
private fun HeadsUpInline(
    container: AppContainer,
    item: AppNotificationItem,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        AppIconFromContainer(container, item.packageName, item.appLabel, 22.dp)
        Column(modifier = Modifier.weight(1f, fill = false)) {
            val label = notificationLabel(item)
            if (label.isNotBlank()) {
                Text(
                    text = label,
                    color = TextMuted,
                    fontSize = 9.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = notificationDetail(item),
                color = TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun notificationLabel(item: AppNotificationItem): String =
    item.appLabel.trim().takeUnless { it.isBlank() || it == item.packageName }.orEmpty()

private fun notificationDetail(item: AppNotificationItem): String {
    val title = item.title.trim().replace('\n', ' ')
    val text = item.text.trim().replace('\n', ' ')
    return listOf(title, text)
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(" — ")
        .ifBlank { "通知" }
}

// ---- Expanded ----

@Composable
private fun ExpandedContent(
    container: AppContainer,
    state: IslandUiState,
    artwork: ImageBitmap?,
    settings: IslandSettingsState,
    width: Dp
) {
    Column(
        modifier = Modifier.width(width).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        when (val primary = state.primary) {
            is IslandContent.Media -> ExpandedMedia(container, primary, artwork, settings)
            is IslandContent.Timer -> ExpandedTimer(container, primary)
            is IslandContent.Notifications -> ExpandedNotifications(container, primary)
            is IslandContent.Idle -> Unit
        }
        val secondary = state.secondary
        if (secondary.isNotEmpty()) {
            HorizontalDivider(color = DividerColor, thickness = 1.dp)
            secondary.forEach { content ->
                SecondaryRow(container, content, artwork)
            }
        }
        Text(
            text = "タップで折りたたむ",
            color = Color(0xFF5F6673),
            fontSize = 9.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )
    }
}

@Composable
private fun ExpandedMedia(
    container: AppContainer,
    media: IslandContent.Media,
    artwork: ImageBitmap?,
    settings: IslandSettingsState
) {
    val snapshot = media.snapshot
    val actions = media.actions
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ArtworkCircle(container, artwork, snapshot, 56.dp)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = snapshot.title.ifBlank { "再生中" },
                    color = TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = snapshot.artist.ifBlank { "不明なアーティスト" },
                    color = TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (snapshot.album.isNotBlank()) {
                    Text(
                        text = snapshot.album,
                        color = TextMuted,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            PlaybackWaveform(
                isPlaying = snapshot.isPlaying,
                barColor = AccentBlue,
                modifier = Modifier.width(20.dp)
            )
        }

        if (media.lyricsUiState is LyricsUiState.Active) {
            ExpandedMediaLyrics(container, media, settings)
        }

        ExpandedLyricsSyncControls(container, snapshot)

        ExpandedPlaybackProgress(container, snapshot, actions)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            ControlButton(
                glyph = "⏮",
                enabled = actions.canSkipPrevious,
                onClick = { container.skipPrevious() }
            )
            Spacer(Modifier.width(18.dp))
            PlayPauseButton(
                isPlaying = snapshot.isPlaying,
                enabled = actions.canPlayPause
            ) { container.togglePlayPause() }
            Spacer(Modifier.width(18.dp))
            ControlButton(
                glyph = "⏭",
                enabled = actions.canSkipNext,
                onClick = { container.skipNext() }
            )
        }
    }
}

@Composable
private fun ExpandedMediaLyrics(
    container: AppContainer,
    media: IslandContent.Media,
    settings: IslandSettingsState
) {
    val nowMs by container.nowElapsedMs.collectAsState()
    val lyrics = liveLyrics(media, nowMs)
    if (lyrics is LyricsUiState.Active) {
        LyricsView(
            active = lyrics,
            positionMs = PositionResolver.resolve(media.snapshot, nowMs),
            wordSyncEnabled = settings.wordSyncEnabled,
            maxVisibleLines = settings.maxVisibleLines,
            fontSize = settings.fontSizeSp.sp,
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
        )
    }
}

/**
 * Expanded-island lyrics controls. Offset adjustments move every lyric line and
 * word timestamp, are stored per normalized track identity, and are applied on
 * the next playback. Rejecting removes the selected provider for this song and
 * switches to the next provider (or hides lyrics when no timed result remains).
 */
@Composable
private fun ExpandedLyricsSyncControls(
    container: AppContainer,
    snapshot: MediaSnapshot
) {
    val lookup by container.lyrics.state.collectAsState()
    val found = lookup as? LookupState.Found ?: return
    if (found.identity != snapshot.track.key || !found.lyrics.isSynced) return
    val offsetMs by container.currentLyricsOffsetMs.collectAsState()
    val providerId = found.providerId

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardColor)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "歌詞同期",
                color = TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "（＋で遅らせる）",
                color = TextMuted,
                fontSize = 9.sp
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = formatLyricsOffset(offsetMs),
                color = if (offsetMs == 0L) TextMuted else AccentBlue,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SyncChipButton(
                text = "−0.25秒",
                enabled = offsetMs > LyricsSyncAdjustments.MIN_OFFSET_MS,
                onClick = {
                    container.adjustLyricsOffset(-LyricsSyncAdjustments.OFFSET_STEP_MS)
                }
            )
            SyncChipButton(
                text = "0に戻す",
                enabled = offsetMs != 0L,
                onClick = { container.resetLyricsOffset() }
            )
            SyncChipButton(
                text = "+0.25秒",
                enabled = offsetMs < LyricsSyncAdjustments.MAX_OFFSET_MS,
                onClick = {
                    container.adjustLyricsOffset(LyricsSyncAdjustments.OFFSET_STEP_MS)
                }
            )
        }
        SyncChipButton(
            text = "この歌詞を却下",
            enabled = providerId != null,
            onClick = { container.rejectCurrentLyrics() },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun SyncChipButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .height(30.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (enabled) Color(0xFF24252D) else Color(0xFF1A1C22))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (enabled) TextPrimary else TextMuted.copy(alpha = 0.55f),
            fontSize = 11.sp,
            maxLines = 1
        )
    }
}

private fun formatLyricsOffset(offsetMs: Long): String =
    if (offsetMs == 0L) {
        "0.00秒"
    } else {
        String.format(Locale.US, "%+.2f秒", offsetMs / 1000.0)
    }

@Composable
private fun ExpandedPlaybackProgress(
    container: AppContainer,
    snapshot: jp.co.kosku.dynamicisland.lyrics.model.MediaSnapshot,
    actions: jp.co.kosku.dynamicisland.domain.model.MediaActions
) {
    val nowMs by container.nowElapsedMs.collectAsState()
    val duration = snapshot.durationMs.coerceAtLeast(1L)
    val position = PositionResolver.resolve(snapshot, nowMs).coerceIn(0L, duration)
    var dragValue by remember(snapshot.track.key) { mutableStateOf<Float?>(null) }
    val fraction = dragValue ?: (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    Slider(
        value = fraction,
        onValueChange = { dragValue = it },
        onValueChangeFinished = {
            dragValue?.let { container.seekTo((it * duration).toLong()) }
            dragValue = null
        },
        enabled = actions.canSeek,
        colors = SliderDefaults.colors(
            thumbColor = Color.White,
            activeTrackColor = AccentBlue,
            inactiveTrackColor = Color(0xFF2E313B),
            disabledThumbColor = Color(0xFF8A8F9B),
            disabledActiveTrackColor = Color(0xFF4D5361),
            disabledInactiveTrackColor = Color(0xFF23252D)
        ),
        modifier = Modifier.fillMaxWidth()
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = formatTime(position),
            color = TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = formatTime(snapshot.durationMs),
            color = TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun ExpandedTimer(container: AppContainer, timer: IslandContent.Timer) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = timer.title,
            color = TextSecondary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(text = "⏱", color = Color(0xFFFFB74D), fontSize = 20.sp)
            ExpandedTimerValue(container, timer)
        }
        if (timer.isCountUp) {
            Text(text = "経過時間", color = TextMuted, fontSize = 10.sp)
        }
        if (timer.actions.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                timer.actions.forEach { action ->
                    OutlinedButton(
                        onClick = { container.fireNotificationAction(timer.key, action.index) },
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                    ) {
                        Text(text = action.title, fontSize = 12.sp, color = TextPrimary)
                    }
                }
            }
        }
    }
}

@Composable
private fun ExpandedTimerValue(container: AppContainer, timer: IslandContent.Timer) {
    val nowMs by container.nowElapsedMs.collectAsState()
    Text(
        text = formatDuration(timerRemaining(timer, nowMs), alwaysShowHours = true),
        color = TextPrimary,
        fontSize = 34.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace
    )
}

@Composable
private fun ExpandedNotifications(container: AppContainer, notifications: IslandContent.Notifications) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        val alert = notifications.headsUpAlert
        if (alert != null) NotificationAlertCard(container, alert)
        notifications.items
            .filterNot { it.key == alert?.key }
            .forEach { NotificationAlertCard(container, it) }
        if (notifications.overflowCount > 0) {
            Text(
                text = "他 ${notifications.overflowCount} 件の通知",
                color = TextMuted,
                fontSize = 10.sp
            )
        }
    }
}

@Composable
private fun SecondaryRow(
    container: AppContainer,
    content: IslandContent,
    artwork: ImageBitmap?
) {
    when (content) {
        is IslandContent.Media -> SecondaryMediaRow(container, content, artwork)
        is IslandContent.Timer -> SecondaryTimerRow(container, content)
        is IslandContent.Notifications -> SecondaryNotificationsRow(container, content)
        is IslandContent.Idle -> Unit
    }
}

@Composable
private fun SecondaryNotificationsRow(
    container: AppContainer,
    notifications: IslandContent.Notifications
) {
    val alert = notifications.headsUpAlert
    if (alert != null) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            NotificationAlertCard(container, alert)
            val others = (notifications.items.size + notifications.overflowCount - 1).coerceAtLeast(0)
            if (others > 0) {
                Text(
                    text = "他 $others 件の通知",
                    color = TextMuted,
                    fontSize = 10.sp
                )
            }
        }
        return
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        notifications.items.take(4).forEach { item ->
            AppIconFromContainer(container, item.packageName, item.appLabel, 18.dp)
        }
        val count = notifications.items.size + notifications.overflowCount
        Text(
            text = "通知 $count 件",
            color = TextSecondary,
            fontSize = 11.sp,
            modifier = Modifier.weight(1f)
        )
        Text(text = "（優先度: 低）", color = Color(0xFF5F6673), fontSize = 9.sp)
    }
}

@Composable
private fun NotificationAlertCard(container: AppContainer, item: AppNotificationItem) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardColor)
            .clickable { container.openNotification(item.key) }
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        AppIconFromContainer(container, item.packageName, item.appLabel, 26.dp)
        Column(modifier = Modifier.weight(1f)) {
            val label = notificationLabel(item)
            if (label.isNotBlank()) {
                Text(
                    text = label,
                    color = TextMuted,
                    fontSize = 9.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = item.title.ifBlank { item.text }.ifBlank { "(タイトルなし)" },
                color = TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (item.text.isNotBlank() && item.text != item.title) {
                Text(
                    text = item.text,
                    color = TextSecondary,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun SecondaryMediaRow(
    container: AppContainer,
    media: IslandContent.Media,
    artwork: ImageBitmap?
) {
    val nowMs by container.nowElapsedMs.collectAsState()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ArtworkCircle(container, artwork, media.snapshot, 20.dp)
        Text(
            text = listOf(
                media.snapshot.title.ifBlank { "再生中" },
                media.snapshot.artist
            ).filter { it.isNotBlank() }.joinToString(" · "),
            color = TextSecondary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = formatTime(PositionResolver.resolve(media.snapshot, nowMs)),
            color = TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun SecondaryTimerRow(container: AppContainer, timer: IslandContent.Timer) {
    val nowMs by container.nowElapsedMs.collectAsState()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(text = "⏱", color = Color(0xFFFFB74D), fontSize = 11.sp)
        Text(
            text = timer.title,
            color = TextSecondary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = formatDuration(timerRemaining(timer, nowMs), alwaysShowHours = false),
            color = TextPrimary,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun liveLyrics(media: IslandContent.Media, nowMs: Long): LyricsUiState {
    val cached = media.lyricsUiState as? LyricsUiState.Active ?: return LyricsUiState.Hidden
    if (!media.snapshot.isPlaying) return LyricsUiState.Hidden
    val timeline = media.timeline ?: return cached
    val at = timeline.at(PositionResolver.resolve(media.snapshot, nowMs))
    return remember(timeline, at.index) {
        LyricsUiState.Active(
            currentLine = at.current,
            previousLine = at.previous,
            nextLine = at.next,
            remainingMs = 0L,
            lineProgress = 0f,
            isInterlude = at.isInterlude
        )
    }
}

private fun timerRemaining(timer: IslandContent.Timer, nowMs: Long): Long = when {
    timer.isPaused -> timer.remainingMs.coerceAtLeast(0L)
    timer.isCountUp -> (nowMs - timer.baseTimeMs).coerceAtLeast(0L)
    else -> (timer.baseTimeMs - nowMs).coerceAtLeast(0L)
}

// ---- Shared small pieces ----

/**
 * Album art with a circular playback-progress indicator. The accent arc starts
 * empty and fills clockwise from the top in proportion to elapsed playback,
 * reaching a full ring at the end of the track. When the duration is unknown,
 * only the faint track ring is shown.
 */
@Composable
private fun ArtworkCircle(
    container: AppContainer,
    artwork: ImageBitmap?,
    snapshot: MediaSnapshot,
    size: Dp
) {
    val nowMs by container.nowElapsedMs.collectAsState()
    val elapsedFraction = PositionResolver.elapsedFraction(snapshot, nowMs)
    val stroke = (size * 0.08f).coerceIn(1.5.dp, 3.dp)
    val gap = (size * 0.055f).coerceIn(1.dp, 2.dp)
    val outerSize = size + (stroke + gap) * 2f

    Box(
        modifier = Modifier.size(outerSize),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val canvasSize = this.size
            val strokePx = stroke.toPx()
            val diameter = (canvasSize.minDimension - strokePx).coerceAtLeast(0f)
            val center = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
            val arcSize = Size(diameter, diameter)
            val arcTopLeft = Offset(
                center.x - diameter / 2f,
                center.y - diameter / 2f
            )
            drawCircle(
                color = ArtworkRingTrack,
                radius = diameter / 2f,
                center = center,
                style = Stroke(width = strokePx)
            )
            val sweep = elapsedFraction.coerceIn(0f, 1f) * 360f
            when {
                sweep >= FULL_ARC_SWEEP -> drawCircle(
                    color = AccentBlue,
                    radius = diameter / 2f,
                    center = center,
                    style = Stroke(width = strokePx)
                )
                sweep > 0f -> drawArc(
                    color = AccentBlue,
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
            }
        }
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(listOf(Color(0xFF2B2F3B), Color(0xFF15171E)))
                ),
            contentAlignment = Alignment.Center
        ) {
            if (artwork != null) {
                Image(
                    bitmap = artwork,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(text = "♪", color = Color(0xFFB8C6FF), fontSize = (size.value * 0.46f).sp)
            }
        }
    }
}

private const val FULL_ARC_SWEEP = 359.999f

@Composable
private fun PlaybackWaveform(
    isPlaying: Boolean,
    barColor: Color,
    modifier: Modifier = Modifier
) {
    if (isPlaying) {
        AnimatedPlaybackWaveform(barColor, modifier)
    } else {
        StaticPlaybackWaveform(barColor, modifier)
    }
}

/** Only composed while playing: otherwise the infinite transition would keep requesting frames. */
@Composable
private fun AnimatedPlaybackWaveform(barColor: Color, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "waveform")
    val amplitudes = List(BAR_COUNT) { index ->
        transition.animateFloat(
            initialValue = 0.25f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = 380 + index * 85,
                    easing = LinearEasing
                ),
                repeatMode = RepeatMode.Reverse
            ),
            label = "bar$index"
        )
    }
    Row(
        modifier = modifier.height(BAR_MAX_HEIGHT),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        amplitudes.forEach { amplitude ->
            PlaybackWaveformBar(amplitude.value, barColor)
        }
    }
}

@Composable
private fun StaticPlaybackWaveform(barColor: Color, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.height(BAR_MAX_HEIGHT),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        repeat(BAR_COUNT) { index ->
            PlaybackWaveformBar(0.28f + 0.06f * (index % 3), barColor)
        }
    }
}

@Composable
private fun PlaybackWaveformBar(fraction: Float, color: Color) {
    Box(
        modifier = Modifier
            .width(2.dp)
            .height(BAR_MAX_HEIGHT * fraction.coerceIn(0.12f, 1f))
            .clip(RoundedCornerShape(1.dp))
            .background(color)
    )
}

private val BAR_MAX_HEIGHT = 16.dp
private const val BAR_COUNT = 5

@Composable
private fun AppIconFromContainer(
    container: AppContainer,
    packageName: String,
    label: String,
    size: Dp
) {
    val revision by container.iconRevision.collectAsState()
    val icon = remember(packageName, revision) { container.appIcon(packageName) }
    AppIcon(icon, label, size)
}

@Composable
private fun AppIcon(icon: ImageBitmap?, label: String, size: Dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(0xFF24252D)),
        contentAlignment = Alignment.Center
    ) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = label,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(
                text = label.take(1).uppercase(Locale.ROOT),
                color = Color.White,
                fontSize = (size.value * 0.48f).sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun ControlButton(
    glyph: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = glyph,
            color = TextPrimary.copy(alpha = if (enabled) 1f else 0.3f),
            fontSize = 18.sp
        )
    }
}

@Composable
private fun PlayPauseButton(
    isPlaying: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(42.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = if (enabled) 1f else 0.28f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = if (isPlaying) "⏸" else "▶",
            color = Color.Black.copy(alpha = if (enabled) 1f else 0.5f),
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

// ---- Formatting ----

internal fun formatDuration(ms: Long, alwaysShowHours: Boolean): String {
    val totalSeconds = ms.coerceAtLeast(0L) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L || alwaysShowHours) {
        String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

internal fun formatTime(ms: Long): String {
    val totalSeconds = ms.coerceAtLeast(0L) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}
