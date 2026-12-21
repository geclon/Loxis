package com.gw7.netbridge.media

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateFormat
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.gw7.netbridge.R
import com.gw7.netbridge.ams.AmsClient
import com.gw7.netbridge.ams.AmsRemoteCommandId
import com.gw7.netbridge.ams.AmsRepeatMode
import com.gw7.netbridge.ams.AmsShuffleMode
import com.gw7.netbridge.ams.AmsTrackState
import com.gw7.netbridge.ams.IosAppCatalog
import com.gw7.netbridge.ams.LivePhoneBridgeRegistry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

class LoxisMediaPlayerActivity : ComponentActivity() {
    private var isResumedState by mutableStateOf(false)
    private var queueOpenState by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())
        setContent {
            MaterialTheme {
                MediaPlayerScreen(
                    isResumed = isResumedState,
                    queueOpen = queueOpenState,
                    onQueueOpenChange = { queueOpenState = it },
                    onOpenVolume = ::openVolumeOverlay,
                    onOpenAudioOutput = ::openAudioOutput
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isResumedState = true
        window.decorView.requestFocus()
    }

    override fun onPause() {
        isResumedState = false
        super.onPause()
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!queueOpenState &&
            event.actionMasked == MotionEvent.ACTION_SCROLL &&
            event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)
        ) {
            val scroll = event.getAxisValue(MotionEvent.AXIS_SCROLL)
            if (scroll.isFinite() && scroll != 0f) {
                // Match NetBridgeVolumeOverlayActivity: clockwise scrolls down as a negative axis value.
                val step = if (scroll < 0f) 1 else -1
                val detents = abs(scroll).roundToInt().coerceIn(1, NetBridgeVolumeOverlayActivity.MAX_VOLUME)
                repeat(detents) { LivePhoneBridgeRegistry.adjustVolume(step) }
                window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                openVolumeOverlay()
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!queueOpenState) {
            val delta = when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> 1
                KeyEvent.KEYCODE_VOLUME_DOWN -> -1
                else -> 0
            }
            if (delta != 0) {
                LivePhoneBridgeRegistry.adjustVolume(delta)
                window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                openVolumeOverlay()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        (!queueOpenState && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) ||
            super.onKeyUp(keyCode, event)

    private fun openVolumeOverlay() {
        runCatching {
            startActivity(
                Intent(this, NetBridgeVolumeOverlayActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            )
        }
    }

    private fun openAudioOutput() {
        val outputPanel = Intent("com.android.settings.panel.action.MEDIA_OUTPUT")
            .putExtra("com.android.settings.panel.extra.PACKAGE_NAME", packageName)
        val launched = runCatching { startActivity(outputPanel) }.isSuccess
        if (!launched) {
            runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }
    }
}

private data class PlayerOption(val label: Int, val active: Boolean, val onClick: () -> Unit)

@Composable
private fun MediaPlayerScreen(
    isResumed: Boolean,
    queueOpen: Boolean,
    onQueueOpenChange: (Boolean) -> Unit,
    onOpenVolume: () -> Unit,
    onOpenAudioOutput: () -> Unit
) {
    val state by LivePhoneBridgeRegistry.observeState.collectAsState()
    val track = state.track
    val controls = remember(track, state.queue.size) {
        resolveMediaPlayerControls(track, state.queue.isNotEmpty())
    }
    val dispatcher = LivePhoneBridgeMediaDispatcher
    val options = buildList {
        if (track != null) {
            if (controls.showLike) add(PlayerOption(
                if (track.liked) R.string.ams_action_dislike else R.string.ams_action_like,
                track.liked, dispatcher::toggleLike
            ))
            if (controls.showShuffle) {
                val on = track.shuffleMode != AmsShuffleMode.OFF
                add(PlayerOption(if (on) R.string.ams_action_shuffle_on else R.string.ams_action_shuffle,
                    on, dispatcher::toggleShuffle))
            }
            if (controls.showRepeat) {
                val on = track.repeatMode != AmsRepeatMode.OFF
                add(PlayerOption(if (on) R.string.ams_action_repeat_on else R.string.ams_action_repeat,
                    on, dispatcher::toggleRepeat))
            }
        }
    }
    val hasSheet = controls.showQueue || options.isNotEmpty()
    val view = LocalView.current
    val context = LocalContext.current
    val scroll = rememberScrollState()
    var jumpToQueue by remember { mutableStateOf(false) }
    val swipeThresholdPx = with(LocalDensity.current) { 36.dp.toPx() }
    val haptic = { view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK); Unit }
    val isRound = LocalConfiguration.current.isScreenRound

    LaunchedEffect(hasSheet, queueOpen) {
        if (!hasSheet && queueOpen) onQueueOpenChange(false)
    }
    BackHandler(enabled = queueOpen) { onQueueOpenChange(false) }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize()
            .then(if (isRound) Modifier.clip(CircleShape) else Modifier)
            .background(Color.Black)
    ) {
        val diameter = minOf(maxWidth, maxHeight)
        val scale = (diameter.value / 198f).coerceIn(0.84f, 1.22f)

        if (queueOpen && hasSheet) {
            UpNextQueueOverlay(
                options = options,
                jumpToQueue = jumpToQueue,
                queue = if (controls.showQueue) state.queue else emptyList(),
                activeQueueItemId = state.activeQueueItemId,
                scale = scale,
                onSelect = { item ->
                    haptic()
                    dispatcher.skipToQueueItem(item.id)
                    onQueueOpenChange(false)
                },
                onOption = { option -> haptic(); option.onClick() },
                onClose = { onQueueOpenChange(false) }
            )
        } else {
            PlayerBackground(state = state)
            // Keep fixed minimum bands so missing metadata cannot shift controls
            // while larger system fonts remain safely scrollable.
            val fits = scroll.maxValue == 0
            Column(
                modifier = Modifier.fillMaxSize()
                    .pointerInput(hasSheet, controls.showQueue, fits, swipeThresholdPx) {
                        if (!hasSheet || !fits) return@pointerInput
                        var dy = 0f
                        var opened = false
                        detectVerticalDragGestures(
                            onDragStart = { dy = 0f; opened = false },
                            onVerticalDrag = { _, delta ->
                                dy += delta
                                if (!opened && dy < -swipeThresholdPx) {
                                    opened = true
                                    jumpToQueue = controls.showQueue
                                    haptic()
                                    onQueueOpenChange(true)
                                }
                            }
                        )
                    }
                    .verticalScroll(scroll, enabled = !fits)
                    .padding(top = diameter * 0.048f, bottom = diameter * 0.085f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(Modifier.heightIn(min = diameter * 0.095f), contentAlignment = Alignment.Center) {
                    TopClockRow(scale)
                }

                Box(
                    Modifier.fillMaxWidth().heightIn(min = diameter * 0.21f),
                    contentAlignment = Alignment.Center
                ) {
                    if (track != null && (track.hasTrack || track.isPlaying)) {
                        val source = state.branding ?: IosAppCatalog.resolve(track.playerName)
                        val activeRow = if (state.activeQueueItemId >= 0L && track.title.isNotBlank() &&
                            track.artist.isBlank()
                        ) {
                            state.queue.firstOrNull {
                                it.id == state.activeQueueItemId && it.title.trim() == track.title.trim()
                            }
                        } else null
                        TrackInfoBlock(track, activeRow, source.displayLabel, source.iconResId, state.appIcon, diameter, scale)
                    } else {
                        Text(
                            text = stringResource(R.string.media_player_nothing_playing),
                            style = playerTextStyle(15f * scale, SecondaryTextColor),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.width(diameter * 0.72f)
                        )
                    }
                }

                Box(
                    Modifier.fillMaxWidth().heightIn(min = diameter * 0.31f),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy((9f * scale).dp)
                    ) {
                        SideTransportButton(
                            action = controls.leftAction,
                            left = true,
                            disc = diameter * 0.215f,
                            iconSize = (20f * scale).dp,
                            scale = scale
                        ) {
                            haptic()
                            dispatchSideAction(controls.leftAction, dispatcher)
                        }
                        val playing = track?.isPlaying == true
                        val commands = track?.supportedCommands.orEmpty()
                        val command = if (playing) AmsRemoteCommandId.PAUSE else AmsRemoteCommandId.PLAY
                        val playPauseEnabled = controls.canPlayPause && (commands.isEmpty() ||
                            command in commands || AmsRemoteCommandId.TOGGLE_PLAY_PAUSE in commands)
                        PlayPauseRingButton(
                            track = track,
                            isResumed = isResumed,
                            enabled = playPauseEnabled,
                            outerDiameter = diameter * 0.295f,
                            ringWidth = (5.5f * scale).dp,
                            iconSize = (26f * scale).dp
                        ) {
                            haptic()
                            dispatcher.togglePlayPause()
                        }
                        SideTransportButton(
                            action = controls.rightAction,
                            left = false,
                            disc = diameter * 0.215f,
                            iconSize = (20f * scale).dp,
                            scale = scale
                        ) {
                            haptic()
                            dispatchSideAction(controls.rightAction, dispatcher)
                        }
                    }
                }

                Box(
                    Modifier.fillMaxWidth().heightIn(min = diameter * 0.22f),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(diameter * 0.16f)
                    ) {
                        FloatingIconButton(
                            icon = R.drawable.ic_player_audio_output,
                            label = stringResource(R.string.media_player_audio_output),
                            enabled = true,
                            iconSize = (25f * scale).dp
                        ) {
                            haptic()
                            onOpenAudioOutput()
                        }
                        FloatingIconButton(
                            icon = if (state.volumeStep <= 0) R.drawable.ic_player_volume_mute else R.drawable.ic_player_volume,
                            label = stringResource(R.string.media_player_volume),
                            enabled = state.active,
                            iconSize = (25f * scale).dp
                        ) {
                            haptic()
                            onOpenVolume()
                        }
                    }
                }
            }

            if (hasSheet) {
                val sheetLabel = buildList {
                    if (controls.showQueue) add(context.getString(R.string.media_player_up_next))
                    options.forEach { add(context.getString(it.label)) }
                }.joinToString(", ")
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = (8f * scale).dp)
                        .size(width = 48.dp, height = 22.dp)
                        .clip(RoundedCornerShape(50))
                        .clickable(role = Role.Button) {
                            jumpToQueue = false
                            haptic()
                            onQueueOpenChange(true)
                        }
                        .semantics { contentDescription = sheetLabel },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = (20f * scale).dp, height = (3.5f * scale).dp)
                            .background(Color.White, RoundedCornerShape(50))
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerBackground(state: LivePhoneBridgeRegistry.State) {
    val art = state.artwork
    val bitmap = remember(art, state.artworkIsReal) {
        if (state.artworkIsReal) art?.asImageBitmap() else null
    }
    if (bitmap != null) {
        Image(bitmap, null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    } else {
        val start = Color(state.paletteStart ?: DefaultPaletteStart)
        val end = Color(state.paletteEnd ?: DefaultPaletteEnd)
        Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(start, end))))
    }
    // Keep the cover crisp and vivid while ensuring white chrome remains legible.
    Box(Modifier.fillMaxSize().drawWithCache {
        val vignette = Brush.verticalGradient(
            0f to Color(0x5A000000),
            0.30f to Color.Transparent,
            0.75f to Color.Transparent,
            1f to Color(0x52000000)
        )
        onDrawBehind {
            drawRect(UniformCoverScrim)
            drawRect(vignette)
        }
    })
}

private fun playerTextStyle(sizeSp: Float, tint: Color = Color.White) = TextStyle(
    color = tint,
    fontSize = sizeSp.sp,
    lineHeight = (sizeSp * 1.15f).sp,
    fontWeight = FontWeight.Normal,
    shadow = Shadow(Color(0x99000000), Offset(0f, 1f), 2f)
)

@Composable
private fun TopClockRow(scale: Float) {
    val context = LocalContext.current
    var clockText by remember(context) { mutableStateOf(formatClock(context)) }
    LaunchedEffect(context) {
        while (true) {
            clockText = formatClock(context)
            val now = System.currentTimeMillis()
            delay((60_000L - now % 60_000L).coerceIn(250L, 60_000L))
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Image(
            painter = painterResource(R.drawable.ic_player_phone_small),
            contentDescription = stringResource(R.string.media_player_phone_source),
            modifier = Modifier.size((13.5f * scale).dp),
            colorFilter = ColorFilter.tint(Color.White)
        )
        Spacer(Modifier.width((3f * scale).dp))
        Text(clockText, style = playerTextStyle(14f * scale), maxLines = 1)
    }
}

@Composable
private fun TrackInfoBlock(
    track: AmsTrackState,
    activeRow: AmsClient.DebugQueueEntry?,
    sourceLabel: String,
    sourceIconRes: Int,
    sourceIcon: Bitmap?,
    diameter: Dp,
    scale: Float
) {
    val title = track.title.trim().ifEmpty { sourceLabel }
    val subtitle = track.artist.trim()
        .ifEmpty { activeRow?.subtitle.orEmpty().trim() }
        .ifEmpty { track.album.trim() }
    val icon = remember(sourceIcon) { sourceIcon?.asImageBitmap() }
    var naturalTitleWidthPx by remember(title) { mutableIntStateOf(0) }

    Column(
        Modifier.semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.widthIn(max = diameter * 0.78f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            val iconModifier = Modifier
                .size((18f * scale).dp)
                .clip(RoundedCornerShape((5f * scale).dp))
            if (icon != null) {
                Image(icon, sourceLabel, modifier = iconModifier, contentScale = ContentScale.Crop)
            } else {
                Image(painterResource(sourceIconRes), sourceLabel, modifier = iconModifier, contentScale = ContentScale.Crop)
            }
            Spacer(Modifier.width((5f * scale).dp))
            BoxWithConstraints(modifier = Modifier.weight(1f, fill = false)) {
                val maxWidthPx = with(LocalDensity.current) { maxWidth.roundToPx() }
                val overflowing = naturalTitleWidthPx > maxWidthPx
                val fadeModifier = if (overflowing) {
                    Modifier
                        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                        .drawWithContent {
                            drawContent()
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    0f to Color.Black,
                                    0.80f to Color.Black,
                                    1f to Color.Transparent
                                ),
                                blendMode = BlendMode.DstIn
                            )
                        }
                } else Modifier
                Text(
                    text = title,
                    style = playerTextStyle(18f * scale),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                    onTextLayout = { result ->
                        if (result.size.width > naturalTitleWidthPx) {
                            naturalTitleWidthPx = result.size.width
                        }
                    },
                    modifier = fadeModifier.basicMarquee(
                        iterations = Int.MAX_VALUE,
                        initialDelayMillis = 2500
                    )
                )
            }
        }
        if (subtitle.isNotEmpty()) {
            Spacer(Modifier.height((2f * scale).dp))
            Text(
                text = subtitle,
                style = playerTextStyle(12.5f * scale, SubtitleTextColor),
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = diameter * 0.72f)
            )
        }
    }
}

@Composable
private fun PlayPauseRingButton(
    track: AmsTrackState?,
    isResumed: Boolean,
    enabled: Boolean,
    outerDiameter: Dp,
    ringWidth: Dp,
    iconSize: Dp,
    onClick: () -> Unit
) {
    val hasDuration = track != null && track.durationMs > 0L
    var fraction by remember(track) {
        mutableStateOf(
            if (hasDuration) computePlaybackProgress(track!!, SystemClock.elapsedRealtime()).fraction else 0f
        )
    }
    LaunchedEffect(track, isResumed, hasDuration) {
        if (!hasDuration || !isResumed || track?.isPlaying != true) {
            fraction = if (hasDuration) computePlaybackProgress(track!!, SystemClock.elapsedRealtime()).fraction else 0f
            return@LaunchedEffect
        }
        while (true) {
            fraction = computePlaybackProgress(track, SystemClock.elapsedRealtime()).fraction
            delay(PROGRESS_TICK_MS)
        }
    }

    val playing = track?.isPlaying == true
    val label = stringResource(if (playing) R.string.media_player_pause else R.string.media_player_play)
    val semanticsModifier = if (hasDuration) {
        Modifier.progressSemantics(fraction)
    } else Modifier

    Box(
        modifier = Modifier
            .size(maxOf(outerDiameter, 48.dp))
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .then(semanticsModifier),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(outerDiameter)
                .alpha(if (enabled) 1f else 0.47f),
            contentAlignment = Alignment.Center
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val strokePx = ringWidth.toPx()
                val innerRadius = (size.minDimension / 2f - strokePx).coerceAtLeast(0f)
                drawCircle(color = CenterDiscInnerColor, radius = innerRadius, center = center)

                val inset = strokePx / 2f
                val arcSize = Size(size.width - strokePx, size.height - strokePx)
                val topLeft = Offset(inset, inset)
                drawArc(
                    color = RingTrackColor,
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )

                val sweep = 360f * fraction
                if (hasDuration && sweep > 0.5f) {
                    rotate(degrees = -90f, pivot = center) {
                        val gradient = Brush.sweepGradient(
                            0f to RingBlueStart,
                            0.55f to RingBlueStart,
                            0.9f to RingBlueMid,
                            1f to RingBlueStart,
                            center = center
                        )
                        drawArc(
                            brush = gradient,
                            startAngle = 0f,
                            sweepAngle = sweep,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round)
                        )
                    }
                }
            }
            Image(
                painter = painterResource(if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play),
                contentDescription = null,
                modifier = Modifier.size(iconSize),
                colorFilter = ColorFilter.tint(Color.White)
            )
        }
    }
}

@Composable
private fun SideTransportButton(
    action: SideTransportAction,
    left: Boolean,
    disc: Dp,
    iconSize: Dp,
    scale: Float,
    onClick: () -> Unit
) {
    val (icon, label) = when (action) {
        SideTransportAction.PREVIOUS_TRACK -> R.drawable.ic_player_prev to R.string.media_player_previous
        SideTransportAction.NEXT_TRACK -> R.drawable.ic_player_next to R.string.media_player_next
        SideTransportAction.SKIP_BACKWARD -> R.drawable.ic_player_skip_back_10 to R.string.media_player_seek_back
        SideTransportAction.SKIP_FORWARD -> R.drawable.ic_player_skip_fwd_10 to R.string.media_player_seek_forward
        SideTransportAction.DISABLED -> if (left) R.drawable.ic_player_prev to R.string.media_player_previous
            else R.drawable.ic_player_next to R.string.media_player_next
    }
    val enabled = action != SideTransportAction.DISABLED
    val isSkip = action == SideTransportAction.SKIP_BACKWARD || action == SideTransportAction.SKIP_FORWARD
    val description = stringResource(label)
    Box(
        Modifier.size(maxOf(disc, 48.dp))
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.size(disc)
                .alpha(if (enabled) 1f else 0.42f)
                .background(SideDiscColor, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Image(
                painterResource(icon),
                null,
                modifier = Modifier.size(iconSize),
                colorFilter = ColorFilter.tint(Color.White)
            )
            if (isSkip) {
                Text(
                    text = "10",
                    color = Color.White,
                    fontSize = (7.5f * scale).sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun FloatingIconButton(
    icon: Int,
    label: String,
    enabled: Boolean,
    iconSize: Dp,
    onClick: () -> Unit
) {
    Box(
        Modifier.size(44.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        Image(
            painterResource(icon),
            null,
            modifier = Modifier.size(iconSize).alpha(if (enabled) 1f else 0.45f),
            colorFilter = ColorFilter.tint(Color.White)
        )
    }
}

@Composable
private fun UpNextQueueOverlay(
    options: List<PlayerOption>,
    jumpToQueue: Boolean,
    queue: List<AmsClient.DebugQueueEntry>,
    activeQueueItemId: Long,
    scale: Float,
    onSelect: (AmsClient.DebugQueueEntry) -> Unit,
    onOption: (PlayerOption) -> Unit,
    onClose: () -> Unit
) {
    // An upward swipe still goes straight to Up Next; the handle tap opens the
    // list from the start so supported options stay discoverable.
    val firstQueueIndex = if (options.isEmpty()) 1 else options.size + 2
    val listState = rememberScalingLazyListState(
        initialCenterItemIndex = if (jumpToQueue && queue.isNotEmpty()) firstQueueIndex else 0
    )
    ScalingLazyColumn(
        modifier = Modifier.fillMaxSize().background(Color(0xFF0E1417)),
        state = listState,
        contentPadding = PaddingValues(horizontal = (15f * scale).dp, vertical = (20f * scale).dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        item {
            Text(
                text = stringResource(if (options.isNotEmpty()) R.string.media_player_phone_source else R.string.media_player_up_next),
                style = playerTextStyle(14f * scale, SecondaryTextColor), textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
            )
        }
        items(options) { option ->
            Box(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(18.dp))
                    .background(if (option.active) QueueActiveBg else QueueItemBg)
                    .clickable(role = Role.Button) { onOption(option) }.padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(stringResource(option.label), style = playerTextStyle(15f * scale,
                    if (option.active) QueueActiveAccent else Color.White), textAlign = TextAlign.Center)
            }
        }
        if (options.isNotEmpty() && queue.isNotEmpty()) {
            item {
                Text(stringResource(R.string.media_player_up_next), style = playerTextStyle(14f * scale),
                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
            }
        }
        items(queue, key = { it.id }) { entry ->
            val active = entry.id == activeQueueItemId
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(18.dp))
                    .background(if (active) QueueActiveBg else QueueItemBg)
                    .clickable(role = Role.Button) { onSelect(entry) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = entry.title.ifBlank { entry.album },
                    color = if (active) QueueActiveAccent else Color.White, fontSize = (15f * scale).sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                if (entry.subtitle.isNotBlank()) {
                    Text(entry.subtitle, color = SecondaryTextColor, fontSize = (12f * scale).sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        item {
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(18.dp))
                .clickable(role = Role.Button, onClick = onClose), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.l_drop_back), style = playerTextStyle(14f * scale))
            }
        }
    }
}

private fun formatClock(context: android.content.Context): String {
    val pattern = if (DateFormat.is24HourFormat(context)) "H:mm" else "h:mm"
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date())
}

private const val PROGRESS_TICK_MS = 250L
private const val DefaultPaletteStart = 0xFF315456.toInt()
private const val DefaultPaletteEnd = 0xFF172329.toInt()
private val UniformCoverScrim = Color(0x45000000)
private val SideDiscColor = Color(0x78242428)
private val CenterDiscInnerColor = Color(0x42000000)
private val RingTrackColor = Color(0xAD262629)
private val RingBlueStart = Color(0xFF0A84FF)
private val RingBlueMid = Color(0xFF74C0FF)
private val SubtitleTextColor = Color(0xCCFFFFFF)
private val SecondaryTextColor = Color(0xFFEBF0ED)
private val QueueActiveAccent = Color(0xFF74C0FF)
private val QueueItemBg = Color(0xFF20292C)
private val QueueActiveBg = Color(0xFF1C2F42)
