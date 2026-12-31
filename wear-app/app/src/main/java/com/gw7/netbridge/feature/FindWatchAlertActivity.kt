package com.gw7.netbridge.feature

import android.animation.ValueAnimator
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material3.MaterialTheme as M3Theme
import com.gw7.netbridge.R
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.ui.WatchAction
import com.gw7.netbridge.ui.WatchGlyph
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class FindWatchAlertActivity : ComponentActivity() {
    private val scope = MainScope()
    private val find by lazy { FeatureSuite.get(this).find }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            NetBridgeWearTheme {
                val state by find.state.collectAsState()
                WatchFinderAlert(state.vibrationStartedAtMs, find::stopIncomingFind)
            }
        }
        scope.launch { find.state.collect { if (!it.incomingActive) finish() } }
    }

    override fun onResume() {
        super.onResume()
        find.retriggerForegroundVibrationIfActive()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) find.retriggerForegroundVibrationIfActive()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

@Composable
private fun WatchFinderAlert(vibrationStartedAtMs: Long?, stop: () -> Unit) {
    val alertColor = M3Theme.colorScheme.tertiary
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        Column(
            Modifier.align(Alignment.Center).width(maxWidth * .70f)
                .heightIn(max = maxHeight - 53.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(7.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            WatchVibrationDrawing(vibrationStartedAtMs, alertColor)
            Text(stringResource(R.string.wear_find_watch), color = alertColor,
                textAlign = TextAlign.Center, style = MaterialTheme.typography.title3,
                fontWeight = FontWeight.SemiBold)
            WatchAction(stringResource(R.string.wear_stop_signal), glyph = WatchGlyph.Stop,
                primary = true, onClick = stop)
        }
        TimeText()
    }
}

@Composable
private fun WatchVibrationDrawing(startedAtMs: Long?, tint: Color) {
    var phase by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(startedAtMs) {
        phase = 1f
        if (startedAtMs == null || !ValueAnimator.areAnimatorsEnabled()) return@LaunchedEffect
        while (true) {
            withFrameNanos {
                val cycle = (SystemClock.elapsedRealtime() - startedAtMs)
                    .coerceAtLeast(0) % (FIND_VIBRATION_ON_MS + FIND_VIBRATION_GAP_MS)
                phase = (cycle.toFloat() / FIND_VIBRATION_ON_MS).coerceAtMost(1f)
            }
        }
    }

    Canvas(Modifier.size(94.dp, 60.dp)) {
        val wave = sin(phase * PI).toFloat()
        val shake = sin(phase * 6 * PI).toFloat() * wave
        val stroke = 1.7.dp.toPx()
        val face = 15.dp.toPx()
        val anchor = center
        for (side in listOf(-1, 1)) {
            for (ring in 0..1) {
                val radius = (21f + ring * 6f + wave * (1f + ring)).dp.toPx()
                val alpha = .13f + wave * if (ring == 0) .72f else .38f
                drawArc(tint.copy(alpha = alpha), if (side < 0) 155f else -25f, 50f, false,
                    anchor - Offset(radius, radius), Size(radius * 2, radius * 2),
                    style = Stroke(stroke, cap = StrokeCap.Round))
            }
        }
        translate(left = 2.8.dp.toPx() * shake) {
            rotate(shake * 6f) {
                val bandWidth = 14.dp.toPx()
                val bandTop = anchor - Offset(bandWidth / 2, 26.dp.toPx())
                drawRoundRect(tint.copy(alpha = .31f), bandTop, Size(bandWidth, 52.dp.toPx()),
                    CornerRadius(4.dp.toPx()))
                drawCircle(Color(0xFF1B1B1A), face)
                drawCircle(tint, face, style = Stroke(stroke))
                drawCircle(tint.copy(alpha = .25f), 11.dp.toPx(), style = Stroke(1.dp.toPx()))
                drawLine(tint, anchor, anchor + Offset(-4.dp.toPx(), -4.dp.toPx()), stroke, StrokeCap.Round)
                drawLine(tint, anchor, anchor + Offset(6.dp.toPx(), -3.dp.toPx()), stroke, StrokeCap.Round)
                drawLine(tint, anchor + Offset(face + 1.dp.toPx(), -5.dp.toPx()),
                    anchor + Offset(face + 1.dp.toPx(), -2.dp.toPx()), stroke, StrokeCap.Round)
            }
        }
    }
}
