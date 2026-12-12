package com.gw7.netbridge.media

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.gw7.netbridge.R
import com.gw7.netbridge.ams.LivePhoneBridgeRegistry
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class NetBridgeVolumeOverlayActivity : ComponentActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private val dismiss = Runnable { finish() }
    private val refreshPoll: Runnable = object : Runnable {
        override fun run() {
            if (SystemClock.uptimeMillis() - lastLocalAdjustAtMs >= SYNC_SUPPRESS_AFTER_LOCAL_ADJUST_MS) {
                LivePhoneBridgeRegistry.requestVolumeRefresh()
            }
            handler.postDelayed(this, PHONE_REFRESH_INTERVAL_MS)
        }
    }

    private var lastNonZeroVolume = 8
    private var lastLocalAdjustAtMs = -SYNC_SUPPRESS_AFTER_LOCAL_ADJUST_MS

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())
        configureWindowTransitions()
        val initialVol = LivePhoneBridgeRegistry.observeState.value.volumeStep.coerceIn(0, MAX_VOLUME)
        if (initialVol > 0) lastNonZeroVolume = initialVol
        setContent { MaterialTheme { VolumeOverlay() } }
    }

    override fun onResume() {
        super.onResume()
        BezelAndOutputBridgeService.notifyOverlayState(true)
        window.decorView.requestFocus()
        LivePhoneBridgeRegistry.requestVolumeRefresh()
        handler.removeCallbacks(refreshPoll)
        handler.postDelayed(refreshPoll, PHONE_REFRESH_INTERVAL_MS)
        restartTimeout()
    }

    override fun onPause() {
        BezelAndOutputBridgeService.notifyOverlayState(false)
        handler.removeCallbacks(dismiss)
        handler.removeCallbacks(refreshPoll)
        super.onPause()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overridePendingTransition(0, 0)
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            val scroll = event.getAxisValue(MotionEvent.AXIS_SCROLL)
            if (scroll.isFinite() && scroll != 0f) {
                // Clockwise rotary input scrolls down and is reported as a negative axis value.
                val step = if (scroll < 0f) 1 else -1
                val detents = abs(scroll).roundToInt().coerceIn(1, MAX_VOLUME)
                repeat(detents) { adjust(step) }
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val delta = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> 1
            KeyEvent.KEYCODE_VOLUME_DOWN -> -1
            else -> return super.onKeyDown(keyCode, event)
        }
        adjust(delta)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || super.onKeyUp(keyCode, event)

    private fun configureWindowTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
    }

    private fun restartTimeout() {
        handler.removeCallbacks(dismiss)
        handler.postDelayed(dismiss, AUTO_DISMISS_MS)
    }

    private fun adjust(delta: Int) {
        lastLocalAdjustAtMs = SystemClock.uptimeMillis()
        LivePhoneBridgeRegistry.adjustVolume(delta)
        window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        restartTimeout()
    }

    private fun setVolume(step: Int): Boolean {
        restartTimeout()
        val clamped = step.coerceIn(0, MAX_VOLUME)
        lastLocalAdjustAtMs = SystemClock.uptimeMillis()
        if (clamped == LivePhoneBridgeRegistry.observeState.value.volumeStep) return false
        if (clamped > 0) lastNonZeroVolume = clamped
        LivePhoneBridgeRegistry.setVolumeStep(clamped)
        window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        return true
    }

    private fun toggleMute(currentVolume: Int) {
        if (currentVolume > 0) {
            lastNonZeroVolume = currentVolume
            setVolume(0)
        } else {
            setVolume(lastNonZeroVolume.coerceIn(1, MAX_VOLUME))
        }
    }

    @Composable
    private fun VolumeOverlay() {
        val state by LivePhoneBridgeRegistry.observeState.collectAsState()
        val volume = state.volumeStep.coerceIn(0, MAX_VOLUME)
        var previousVolume by remember { mutableIntStateOf(volume) }
        LaunchedEffect(volume) {
            if (volume != previousVolume) {
                previousVolume = volume
                if (volume > 0) lastNonZeroVolume = volume
                restartTimeout()
            }
        }

        var visible by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { visible = true }
        val enterAlpha by animateFloatAsState(
            targetValue = if (visible) 1f else 0f,
            animationSpec = tween(durationMillis = ENTER_FADE_MS),
            label = "volume_enter_alpha"
        )

        var isDragging by remember { mutableStateOf(false) }
        val arcStrokeWidth by animateDpAsState(
            targetValue = if (isDragging) PRESSED_ARC_WIDTH else NORMAL_ARC_WIDTH,
            animationSpec = spring(dampingRatio = 0.75f, stiffness = 300f),
            label = "volume_arc_width"
        )
        val visualSweep by animateFloatAsState(
            targetValue = ARC_SWEEP * volume / MAX_VOLUME.toFloat(),
            animationSpec = spring(dampingRatio = 1f, stiffness = 450f),
            label = "volume_sweep"
        )

        val mediaLabel = stringResource(R.string.volume_media_label)
        val muteDescription = stringResource(
            if (volume == 0) R.string.volume_unmute_desc else R.string.volume_mute_desc
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) {
                    val pressedWidthPx = PRESSED_ARC_WIDTH.toPx()
                    val innerSlopPx = 22.dp.toPx()
                    val outerSlopPx = 28.dp.toPx()
                    val touchRadiusPx = 24.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val radius = arcRadius(minOf(size.width, size.height).toFloat(), pressedWidthPx)
                        val dist = (down.position - center).getDistance()
                        if (dist < radius - innerSlopPx || dist > radius + outerSlopPx) {
                            return@awaitEachGesture
                        }

                        val travel = arcTravel(down.position - center)
                        val startTravel = clampDragTravel(travel, wasUpperHalf = false)
                        val nearestPoint = arcPoint(center, radius, startTravel)
                        if ((down.position - nearestPoint).getDistance() > touchRadiusPx) {
                            return@awaitEachGesture
                        }

                        down.consume()
                        isDragging = true
                        try {
                            var target = volumeStep(startTravel)
                            setVolume(target)
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed || change.isConsumed) break

                                val offset = change.position - center
                                val dragTravel = arcTravel(offset)
                                if (offset.getDistance() >= radius / 2f) {
                                    val clampedTravel = clampDragTravel(dragTravel, target >= MAX_VOLUME / 2)
                                    val step = volumeStep(clampedTravel)
                                    if (step != target) {
                                        target = step
                                        setVolume(step)
                                    }
                                }
                                change.consume()
                                restartTimeout()
                            }
                        } finally {
                            isDragging = false
                        }
                    }
                }
                .clearAndSetSemantics {
                    contentDescription = mediaLabel
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        current = volume.toFloat(),
                        range = 0f..MAX_VOLUME.toFloat(),
                        steps = MAX_VOLUME - 1
                    )
                    setProgress { setVolume(it.roundToInt().coerceIn(0, MAX_VOLUME)) }
                }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(enterAlpha)
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val strokePx = arcStrokeWidth.toPx()
                    val pressedWidthPx = PRESSED_ARC_WIDTH.toPx()
                    val radius = arcRadius(size.minDimension, pressedWidthPx)
                    val diameter = radius * 2f
                    val bounds = Size(diameter, diameter)
                    val origin = center - Offset(radius, radius)

                    drawArc(
                        color = TrackColor,
                        startAngle = ARC_START,
                        sweepAngle = ARC_SWEEP,
                        useCenter = false,
                        topLeft = origin,
                        size = bounds,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round)
                    )

                    if (visualSweep >= 0.5f) {
                        val fraction = (visualSweep / ARC_SWEEP).coerceIn(0f, 1f)
                        val t = ((fraction - 0.15f) / 0.10f).coerceIn(0f, 1f)
                        val tailColor = lerp(Color(0x78FFFFFF), Color(0x00FFFFFF), t)
                        val headColor = lerp(Color(0x78FFFFFF), Color(0xF0FFFFFF), t)
                        val posStart = GRADIENT_START_OFFSET_DEG / 360f
                        val posEnd = (GRADIENT_START_OFFSET_DEG + visualSweep) / 360f
                        val posMid = (posEnd - 0.025f).coerceIn(posStart, posEnd)

                        rotate(degrees = ARC_START - GRADIENT_START_OFFSET_DEG, pivot = center) {
                            val gradientBrush = Brush.sweepGradient(
                                0f to tailColor,
                                posStart to tailColor,
                                posMid to headColor,
                                posEnd to headColor,
                                1f to headColor,
                                center = center
                            )
                            drawArc(
                                brush = gradientBrush,
                                startAngle = GRADIENT_START_OFFSET_DEG,
                                sweepAngle = visualSweep,
                                useCenter = false,
                                topLeft = origin,
                                size = bounds,
                                style = Stroke(width = strokePx, cap = StrokeCap.Round)
                            )
                        }
                    }

                    val dragExpansionFraction =
                        ((arcStrokeWidth - NORMAL_ARC_WIDTH) / (PRESSED_ARC_WIDTH - NORMAL_ARC_WIDTH)).coerceIn(0f, 1f)
                    val thumbAlpha = if (visualSweep < 0.5f) 1f else dragExpansionFraction
                    if (thumbAlpha > 0.01f) {
                        drawCircle(
                            color = Color.White.copy(alpha = thumbAlpha),
                            radius = strokePx / 2f,
                            center = arcPoint(center, radius, visualSweep)
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 42.5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(55.dp)
                            .clip(CircleShape)
                            .clickable { toggleMute(volume) },
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            painter = painterResource(
                                if (volume == 0) R.drawable.ic_volume_media_mute else R.drawable.ic_volume_media
                            ),
                            contentDescription = muteDescription,
                            modifier = Modifier.size(36.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(17.5.dp))
                    Text(
                        text = mediaLabel,
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Normal,
                        textAlign = TextAlign.Center,
                        maxLines = 1
                    )
                }
            }
        }
    }

    internal companion object {
        const val MAX_VOLUME = 16
        const val ARC_START = 159f
        const val ARC_SWEEP = 222f
        private const val GRADIENT_START_OFFSET_DEG = 12f
        private const val ENTER_FADE_MS = 188
        private const val AUTO_DISMISS_MS = 4_000L
        private const val PHONE_REFRESH_INTERVAL_MS = 500L
        private const val SYNC_SUPPRESS_AFTER_LOCAL_ADJUST_MS = 1_200L

        private val NORMAL_ARC_WIDTH = 9.dp
        private val PRESSED_ARC_WIDTH = 21.dp
        private val TrackColor = Color(0x33FFFFFF)

        internal fun arcRadius(diameter: Float, pressedWidthPx: Float): Float =
            (diameter * 0.306f)
                .coerceAtMost(diameter / 2f - pressedWidthPx / 2f)
                .coerceAtLeast(0f)

        internal fun arcPoint(center: Offset, radius: Float, travel: Float): Offset {
            val radians = Math.toRadians((ARC_START + travel).toDouble())
            return center + Offset(radius * cos(radians).toFloat(), radius * sin(radians).toFloat())
        }

        internal fun arcTravel(offset: Offset): Float =
            (Math.toDegrees(atan2(offset.y.toDouble(), offset.x.toDouble())).toFloat() - ARC_START + 360f) % 360f

        internal fun clampDragTravel(travel: Float, wasUpperHalf: Boolean): Float = when {
            travel <= ARC_SWEEP -> travel
            travel <= (ARC_SWEEP + 360f) / 2f -> if (wasUpperHalf) ARC_SWEEP else 0f
            else -> 0f
        }

        internal fun volumeStep(travel: Float): Int =
            (MAX_VOLUME * travel.coerceIn(0f, ARC_SWEEP) / ARC_SWEEP).roundToInt().coerceIn(0, MAX_VOLUME)
    }
}
