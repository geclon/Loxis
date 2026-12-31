package com.gw7.netbridge.health.measure

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import androidx.wear.compose.material3.MaterialTheme as M3Theme
import androidx.wear.compose.foundation.LocalReduceMotion
import com.gw7.netbridge.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt

/**
 * Visual guidance for measurement screens: semantic accent colors, compact preparation
 * guides, hand-drawn vector icons and the paced breathing ring. Drawn entirely with
 * Compose Canvas primitives — no external icon libraries.
 */

internal data class MeasureGuide(
    val shortTitle: String,
    val subtitle: String,
    val steps: List<String>
)

/** Semantic metric accent for each measurement key (OLED-friendly, high contrast). */
internal fun measureAccent(key: String): Color = when (key) {
    "heartRate" -> Color(0xFFFF5C7A)
    "ecg" -> Color(0xFFFF4D6D)
    "spo2", "ppg" -> Color(0xFF4CC9F0)
    "bia", "mfbia" -> Color(0xFFB78BFF)
    "skinTemp" -> Color(0xFFFFA756)
    "hrv", "stress" -> Color(0xFF38D9A9)
    "breathing" -> Color(0xFF64DFDF)
    "sweatLoss" -> Color(0xFF48CAE4)
    "steps" -> Color(0xFFFF9F43)
    else -> Color(0xFF8DE8CF)
}

/** Original clean-room preparation hints tuned for the small round Galaxy Watch7 screen. */
internal fun measureGuide(key: String, context: Context): MeasureGuide = when (key) {
    "heartRate" -> MeasureGuide(
        shortTitle = context.getString(R.string.measure_guide_hr_title),
        subtitle = context.getString(R.string.measure_guide_hr_sub),
        steps = listOf(
            context.getString(R.string.measure_guide_hr_s1),
            context.getString(R.string.measure_guide_hr_s2)
        )
    )
    "ecg" -> MeasureGuide(
        shortTitle = context.getString(R.string.wear_measure_ecg),
        subtitle = context.getString(R.string.health_feature_ecg_subtitle),
        steps = listOf(
            context.getString(R.string.health_feature_ecg_step_one),
            context.getString(R.string.health_feature_ecg_step_two),
            context.getString(R.string.health_feature_ecg_step_three)
        )
    )
    "spo2" -> MeasureGuide(
        shortTitle = context.getString(R.string.measure_guide_spo2_title),
        subtitle = context.getString(R.string.measure_guide_spo2_sub),
        steps = listOf(
            context.getString(R.string.measure_guide_spo2_s1),
            context.getString(R.string.measure_guide_spo2_s2),
            context.getString(R.string.measure_guide_spo2_s3)
        )
    )
    "bia" -> MeasureGuide(
        shortTitle = context.getString(R.string.measure_guide_bia_title),
        subtitle = context.getString(R.string.measure_guide_bia_sub),
        steps = listOf(
            context.getString(R.string.measure_guide_bia_s1),
            context.getString(R.string.measure_guide_bia_s2),
            context.getString(R.string.measure_guide_bia_s3)
        )
    )
    "mfbia" -> MeasureGuide(
        shortTitle = context.getString(R.string.measure_guide_mfbia_title),
        subtitle = context.getString(R.string.measure_guide_mfbia_sub),
        steps = listOf(
            context.getString(R.string.measure_guide_bia_s1),
            context.getString(R.string.measure_guide_bia_s2),
            context.getString(R.string.measure_guide_bia_s3)
        )
    )
    "skinTemp" -> MeasureGuide(
        shortTitle = context.getString(R.string.measure_guide_temp_title),
        subtitle = context.getString(R.string.measure_guide_temp_sub),
        steps = listOf(
            context.getString(R.string.measure_guide_temp_s1),
            context.getString(R.string.measure_guide_temp_s2)
        )
    )
    "hrv" -> MeasureGuide(
        shortTitle = context.getString(R.string.measure_guide_hrv_title),
        subtitle = context.getString(R.string.measure_guide_hrv_sub),
        steps = listOf(
            context.getString(R.string.measure_guide_hrv_s1),
            context.getString(R.string.measure_guide_hrv_s2)
        )
    )
    "stress" -> MeasureGuide(
        shortTitle = context.getString(R.string.measure_guide_stress_title),
        subtitle = context.getString(R.string.measure_guide_stress_sub),
        steps = listOf(
            context.getString(R.string.measure_guide_hrv_s1),
            context.getString(R.string.measure_guide_hrv_s2)
        )
    )
    "breathing" -> MeasureGuide(
        shortTitle = context.getString(R.string.measure_guide_breath_title),
        subtitle = context.getString(R.string.measure_guide_breath_sub),
        steps = listOf(
            context.getString(R.string.measure_guide_breath_s1),
            context.getString(R.string.measure_guide_breath_s2)
        )
    )
    "sweatLoss" -> MeasureGuide(
        shortTitle = context.getString(R.string.measure_guide_sweat_title),
        subtitle = context.getString(R.string.measure_guide_sweat_sub),
        steps = listOf(
            context.getString(R.string.measure_guide_sweat_s1),
            context.getString(R.string.measure_guide_sweat_s2)
        )
    )
    "steps" -> MeasureGuide(
        shortTitle = context.getString(R.string.measure_guide_steps_title),
        subtitle = context.getString(R.string.measure_guide_steps_sub),
        steps = listOf(
            context.getString(R.string.measure_guide_steps_s1),
            context.getString(R.string.measure_guide_steps_s2)
        )
    )
    else -> {
        val label = key.ifBlank { "measure" }
        MeasureGuide(
            shortTitle = label.substring(0, 1).uppercase() + label.substring(1),
            subtitle = context.getString(R.string.measure_guide_default_sub),
            steps = listOf(
                context.getString(R.string.measure_guide_default_s1),
                context.getString(R.string.measure_guide_default_s2),
                context.getString(R.string.measure_guide_default_s3)
            )
        )
    }
}

internal fun ecgBpmLabel(value: Double?, context: Context? = null): String? =
    value?.takeIf { it.isFinite() && it > 0.0 }?.let {
        context?.getString(R.string.wear_workout_hr, it.roundToInt())
            ?: java.lang.String.format(java.util.Locale.getDefault(), "%.0f bpm", it)
    }

internal fun ecgSavedLabel(values: Map<String, Double>, context: Context? = null): String {
    fun whole(key: String): Int? = values[key]?.let { v -> v.toInt().takeIf { it > 0 && it.toDouble() == v } }
    val seconds = whole("durationSec")
    return if (seconds != null) {
        context?.getString(R.string.health_feature_ecg_saved_duration, seconds)
            ?: "Saved on this watch: $seconds s"
    } else {
        context?.getString(R.string.health_feature_ecg_saved) ?: "ECG saved on this watch"
    }
}

/** Signal-quality metadata is optional for older records; never infer it. */
internal fun ecgSignalQualityLabel(values: Map<String, Double>, context: Context? = null): String? {
    val quality = values["signalQuality"] ?: return null
    val pct = values["badSqiPct"]?.takeIf { it.isFinite() && it in 0.0..100.0 } ?: return null
    return when {
        quality == 0.0 && pct < 10.0 ->
            context?.getString(R.string.health_feature_ecg_signal_good) ?: "Signal quality: Good"
        quality == 1.0 && pct in 10.0..25.0 -> {
            val percent = ecgArtifactPercent(pct, context)
            context?.getString(R.string.health_feature_ecg_signal_fair, percent)
                ?: "Signal quality: Fair (artifacts)\nArtifacts detected in $percent of the evaluated trace."
        }
        else -> null // Poor or contradictory metadata must not be presented as a saved ECG.
    }
}

private fun ecgArtifactPercent(pct: Double, context: Context?): String =
    java.lang.String.format(context?.resources?.configuration?.locales?.get(0) ?: java.util.Locale.getDefault(), "%.1f%%", pct)

internal fun ecgPoorRecordingMessage(
    badSqiPct: Double? = null,
    bpmUnavailable: Boolean = false,
    context: Context? = null
): String {
    val pct = badSqiPct?.takeIf { it.isFinite() && it > 25.0 && it <= 100.0 }
    val reason = when {
        pct != null -> {
            val percent = ecgArtifactPercent(pct, context)
            context?.getString(R.string.health_feature_ecg_poor_artifacts, percent)
                ?: "Poor recording. Artifacts detected in $percent of the evaluated trace."
        }
        bpmUnavailable -> context?.getString(R.string.health_feature_ecg_poor_pulse)
            ?: "Poor recording. A reliable pulse rate was not available."
        else -> context?.getString(R.string.health_feature_ecg_poor_signal)
            ?: "Poor recording. No reliable ECG signal was captured."
    }
    val retry = context?.getString(R.string.health_feature_ecg_nothing_saved)
        ?: "Nothing saved. Keep the watch snug, rest your arms, touch the top button lightly, and retry."
    return "$reason $retry"
}

// This is progress toward a full trace, not a wall-clock deadline. Acquisition shows no countdown.
internal fun ecgCountdownLabel(live: Progress, context: Context? = null): String? =
    if (live.fraction > 0f && live.ecgSamplesMv.size >= 2) {
        context?.getString(R.string.health_feature_ecg_countdown, live.remaining) ?: "${live.remaining} s to target"
    } else null

// Fixed two-second horizontal window at the tracker's 500 Hz cadence; vertical scale is adaptive.
private const val ECG_PREVIEW_POINTS = 1_000
internal fun traceEcgPreview(samples: List<Float>, point: (x: Float, y: Float, begin: Boolean) -> Unit) {
    val first = (samples.size - ECG_PREVIEW_POINTS).coerceAtLeast(0)
    var low = Double.POSITIVE_INFINITY
    var high = Double.NEGATIVE_INFINITY
    for (i in first until samples.size) {
        val v = samples[i].toDouble()
        if (v.isFinite()) { low = minOf(low, v); high = maxOf(high, v) }
    }
    if (!low.isFinite()) return
    val middle = (low + high) / 2
    val span = (high - low).coerceAtLeast(1.0) // Never magnify a near-flat signal to fill the plot.
    var begin = true
    for (i in first until samples.size) {
        val v = samples[i]
        if (!v.isFinite()) { begin = true; continue }
        val x = 1f - (samples.lastIndex - i).toFloat() / (ECG_PREVIEW_POINTS - 1)
        val y = (0.5 - (v - middle) / span * 0.88).toFloat()
        point(x, y, begin)
        begin = false
    }
}

@Composable
internal fun EcgLiveReadout(live: Progress, accent: Color) {
    val countdown = ecgCountdownLabel(live, LocalContext.current)
    val traceDescription = stringResource(R.string.health_feature_ecg_live_accessibility)
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(countdown ?: stringResource(R.string.health_feature_ecg_waiting_signal),
            style = MaterialTheme.typography.title2, fontWeight = FontWeight.Bold, color = accent)
        // Only draw measured samples. No synthetic scan, glow or idle heartbeat animation.
        if (countdown != null) {
            Canvas(Modifier.fillMaxWidth().height(38.dp)
                .background(Color(0xFF19161D), RoundedCornerShape(10.dp))
                .padding(horizontal = 5.dp, vertical = 3.dp)
                .semantics { contentDescription = traceDescription }) {
                val path = Path()
                traceEcgPreview(live.ecgSamplesMv) { x, y, begin ->
                    if (begin) path.moveTo(x * size.width, y * size.height)
                    else path.lineTo(x * size.width, y * size.height)
                }
                drawPath(path, accent, style = Stroke(width = 1.4.dp.toPx(), join = StrokeJoin.Round))
            }
        }
        if (countdown != null) ecgBpmLabel(live.ecgBpm, LocalContext.current)?.let {
            Text(it, style = MaterialTheme.typography.caption1, color = MaterialTheme.colors.onBackground)
        }
        Text(live.guidance, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            textAlign = TextAlign.Center, style = MaterialTheme.typography.caption1, color = MaterialTheme.colors.onSurfaceVariant)
    }
}

/** The only bridge from the unit glyph square to physical pixels. No Android types in the geometry. */
internal interface MeasureGlyphSink {
    fun move(x: Float, y: Float)
    fun line(x: Float, y: Float)
    fun cubic(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float)
    fun close()
    fun paint(strokePx: Float, cutout: Boolean)
}

private const val GLYPH_BOX_FRACTION = 0.70f

internal fun traceMeasureGlyph(key: String, left: Float, top: Float, box: Float, sink: MeasureGlyphSink) {
    fun px(x: Float) = left + x * box
    fun py(y: Float) = top + y * box
    fun m(x: Float, y: Float) = sink.move(px(x), py(y))
    fun l(x: Float, y: Float) = sink.line(px(x), py(y))
    fun c(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float) =
        sink.cubic(px(x1), py(y1), px(x2), py(y2), px(x), py(y))
    fun paint(stroke: Float = 0f, cutout: Boolean = false) = sink.paint(stroke * box, cutout)
    fun circle(x: Float, y: Float, r: Float) {
        val k = 0.55228475f * r
        m(x + r, y)
        c(x + r, y + k, x + k, y + r, x, y + r)
        c(x - k, y + r, x - r, y + k, x - r, y)
        c(x - r, y - k, x - k, y - r, x, y - r)
        c(x + k, y - r, x + r, y - k, x + r, y)
        sink.close()
    }
    when (key) {
        "heartRate" -> {
            m(0.50f, 0.91f)
            c(0.40f, 0.81f, 0.04f, 0.56f, 0.04f, 0.33f)
            c(0.04f, 0.08f, 0.32f, 0.03f, 0.50f, 0.24f)
            c(0.68f, 0.03f, 0.96f, 0.08f, 0.96f, 0.33f)
            c(0.96f, 0.56f, 0.60f, 0.81f, 0.50f, 0.91f)
            sink.close(); paint()
        }
        "ecg" -> {
            m(0.06f, 0.55f); l(0.29f, 0.55f); l(0.37f, 0.65f); l(0.48f, 0.09f)
            l(0.59f, 0.88f); l(0.70f, 0.50f); l(0.76f, 0.55f); l(0.94f, 0.55f)
            paint(0.10f)
        }
        "spo2" -> {
            m(0.50f, 0.04f)
            c(0.42f, 0.18f, 0.13f, 0.44f, 0.13f, 0.61f)
            c(0.13f, 0.82f, 0.28f, 0.95f, 0.50f, 0.95f)
            c(0.72f, 0.95f, 0.87f, 0.82f, 0.87f, 0.61f)
            c(0.87f, 0.44f, 0.58f, 0.18f, 0.50f, 0.04f)
            sink.close(); paint()
            m(0.31f, 0.59f); c(0.31f, 0.69f, 0.38f, 0.76f, 0.46f, 0.77f)
            paint(0.085f, cutout = true)
        }
        "bia", "mfbia" -> {
            circle(0.5f, 0.17f, 0.115f)
            m(0.27f, 0.56f); c(0.29f, 0.41f, 0.35f, 0.33f, 0.45f, 0.33f)
            l(0.55f, 0.33f); c(0.65f, 0.33f, 0.71f, 0.41f, 0.73f, 0.56f)
            l(0.65f, 0.60f); l(0.60f, 0.52f); l(0.60f, 0.92f); l(0.52f, 0.92f)
            l(0.50f, 0.70f); l(0.48f, 0.92f); l(0.40f, 0.92f); l(0.40f, 0.52f)
            l(0.35f, 0.60f); sink.close(); paint()
            m(0.18f, 0.38f); c(0.10f, 0.47f, 0.10f, 0.62f, 0.18f, 0.71f)
            m(0.82f, 0.38f); c(0.90f, 0.47f, 0.90f, 0.62f, 0.82f, 0.71f)
            paint(0.075f)
            if (key == "mfbia") {
                m(0.08f, 0.30f); c(0.01f, 0.40f, 0.01f, 0.69f, 0.08f, 0.79f)
                m(0.92f, 0.30f); c(0.99f, 0.40f, 0.99f, 0.69f, 0.92f, 0.79f)
                paint(0.04f)
            }
        }
        "skinTemp" -> {
            m(0.29f, 0.62f); l(0.29f, 0.22f)
            c(0.29f, 0.01f, 0.56f, 0.01f, 0.56f, 0.22f); l(0.56f, 0.62f)
            c(0.78f, 0.79f, 0.60f, 0.95f, 0.43f, 0.95f)
            c(0.23f, 0.95f, 0.11f, 0.77f, 0.29f, 0.62f)
            sink.close(); paint()
            m(0.43f, 0.22f); l(0.43f, 0.41f); paint(0.075f, cutout = true)
            m(0.70f, 0.27f); l(0.83f, 0.27f); m(0.70f, 0.47f); l(0.78f, 0.47f); paint(0.065f)
        }
        "hrv" -> {
            m(0.06f, 0.39f); l(0.22f, 0.39f); l(0.31f, 0.14f); l(0.43f, 0.50f)
            l(0.54f, 0.28f); l(0.61f, 0.39f); l(0.93f, 0.39f)
            m(0.06f, 0.72f); l(0.35f, 0.72f); l(0.44f, 0.59f); l(0.55f, 0.86f)
            l(0.66f, 0.60f); l(0.73f, 0.72f); l(0.94f, 0.72f); paint(0.085f)
        }
        "stress" -> {
            m(0.08f, 0.34f); c(0.22f, 0.10f, 0.36f, 0.09f, 0.51f, 0.30f)
            c(0.65f, 0.47f, 0.78f, 0.48f, 0.92f, 0.25f)
            m(0.08f, 0.73f); c(0.22f, 0.49f, 0.36f, 0.48f, 0.51f, 0.69f)
            c(0.65f, 0.86f, 0.78f, 0.87f, 0.92f, 0.64f); paint(0.105f)
        }
        "breathing" -> {
            circle(0.50f, 0.50f, 0.424f); paint(0.083f)
            circle(0.50f, 0.50f, 0.235f); paint(0.073f)
            circle(0.50f, 0.50f, 0.077f); paint()
        }
        "sweatLoss" -> {
            m(0.59f, 0.07f); c(0.52f, 0.25f, 0.33f, 0.46f, 0.33f, 0.64f)
            c(0.33f, 0.81f, 0.45f, 0.92f, 0.61f, 0.92f)
            c(0.80f, 0.92f, 0.93f, 0.79f, 0.93f, 0.62f)
            c(0.93f, 0.44f, 0.71f, 0.22f, 0.59f, 0.07f)
            sink.close(); paint()
            m(0.08f, 0.34f); l(0.30f, 0.34f); m(0.05f, 0.53f); l(0.22f, 0.53f)
            m(0.11f, 0.71f); l(0.23f, 0.71f); paint(0.075f)
        }
        "steps" -> {
            // Alternating soles and detached heels read as footprints even on a 28dp badge.
            m(0.29f, 0.06f); c(0.46f, 0.06f, 0.49f, 0.30f, 0.42f, 0.49f)
            l(0.24f, 0.51f); c(0.19f, 0.37f, 0.10f, 0.09f, 0.29f, 0.06f)
            sink.close()
            m(0.25f, 0.59f); l(0.43f, 0.57f); c(0.46f, 0.76f, 0.26f, 0.78f, 0.25f, 0.59f)
            sink.close()
            m(0.76f, 0.28f); c(0.94f, 0.32f, 0.84f, 0.56f, 0.78f, 0.73f)
            l(0.60f, 0.70f); c(0.55f, 0.49f, 0.59f, 0.25f, 0.76f, 0.28f)
            sink.close()
            m(0.59f, 0.78f); l(0.77f, 0.81f); c(0.74f, 0.99f, 0.54f, 0.95f, 0.59f, 0.78f)
            sink.close(); paint()
        }
        "sync" -> {
            m(0.13f, 0.46f); c(0.15f, 0.14f, 0.56f, 0.04f, 0.79f, 0.29f); l(0.84f, 0.35f)
            m(0.84f, 0.14f); l(0.84f, 0.35f); l(0.63f, 0.35f)
            m(0.87f, 0.54f); c(0.85f, 0.86f, 0.44f, 0.96f, 0.21f, 0.71f); l(0.16f, 0.65f)
            m(0.16f, 0.86f); l(0.16f, 0.65f); l(0.37f, 0.65f); paint(0.102f)
        }
        "profile" -> {
            circle(0.50f, 0.26f, 0.20f)
            m(0.10f, 0.91f); c(0.10f, 0.67f, 0.27f, 0.52f, 0.50f, 0.52f)
            c(0.73f, 0.52f, 0.90f, 0.67f, 0.90f, 0.91f)
            sink.close(); paint()
        }
        "settings" -> {
            for (tooth in 0 until 8) {
                for (corner in 0 until 4) {
                    val theta = Math.toRadians(tooth * 45.0 + when (corner) {
                        0 -> -22.5; 1 -> -12.0; 2 -> 2.0; else -> 12.0
                    })
                    val radius = if (corner == 1 || corner == 2) 0.455f else 0.36f
                    val x = 0.5f + radius * kotlin.math.cos(theta).toFloat()
                    val y = 0.5f + radius * kotlin.math.sin(theta).toFloat()
                    if (tooth == 0 && corner == 0) m(x, y) else l(x, y)
                }
            }
            sink.close(); paint()
            circle(0.50f, 0.50f, 0.17f); paint(cutout = true)
        }
        else -> {
            circle(0.50f, 0.50f, 0.38f); paint(0.075f)
            circle(0.50f, 0.50f, 0.12f); paint()
        }
    }
}

private data class BadgePath(val path: Path, val cutout: Boolean, val strokePx: Float)

/** Metric glyphs are cached at the actual badge size, not redrawn as normalized 1px paths. */
@Composable
internal fun MeasureIconBadge(
    key: String,
    accent: Color = measureAccent(key),
    size: Dp = 30.dp
) {
    Spacer(Modifier.size(size).drawWithCache {
        val edge = this.size.minDimension
        val box = edge * GLYPH_BOX_FRACTION
        val bg = lerp(Color(0xFF1A1D24), accent, 0.13f)
        val paths = mutableListOf<BadgePath>()
        val sink = object : MeasureGlyphSink {
            var path = Path()
            override fun move(x: Float, y: Float) = path.moveTo(x, y)
            override fun line(x: Float, y: Float) = path.lineTo(x, y)
            override fun cubic(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float) =
                path.cubicTo(x1, y1, x2, y2, x, y)
            override fun close() = path.close()
            override fun paint(strokePx: Float, cutout: Boolean) {
                paths += BadgePath(path, cutout, strokePx)
                path = Path()
            }
        }
        traceMeasureGlyph(key, (this.size.width - box) / 2f, (this.size.height - box) / 2f, box, sink)
        onDrawBehind {
            drawCircle(bg, edge / 2f)
            for (part in paths) {
                drawPath(part.path, if (part.cutout) bg else accent,
                    style = if (part.strokePx == 0f) Fill
                    else Stroke(part.strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    })
}

/** Compact dark prep card: icon badge, metric subtitle and numbered posture/breathing steps. */
@Composable
internal fun MeasurePrepGuideCard(
    key: String,
    accent: Color = measureAccent(key)
) {
    val guide = measureGuide(key, LocalContext.current)
    val shape = RoundedCornerShape(24.dp)
    Column(
        Modifier.fillMaxWidth()
            .background(Color(0xFF15181E), shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            MeasureIconBadge(key, accent, 34.dp)
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    guide.shortTitle,
                    style = MaterialTheme.typography.title3,
                    color = MaterialTheme.colors.onBackground,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    guide.subtitle,
                    style = MaterialTheme.typography.caption2,
                    color = Color(0xFFC1C7D1)
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            guide.steps.forEach { step -> GuideStepRow(step, accent) }
        }
    }
}

@Composable
private fun GuideStepRow(step: String, accent: Color) {
    val number = step.takeWhile { it.isDigit() }
    val numbered = number.isNotEmpty() && step.getOrNull(number.length) == '.'
    val label = if (numbered) step.substring(number.length + 1).trim() else step
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (numbered) {
            Box(
                Modifier.size(15.dp)
                    .background(accent.copy(alpha = 0.16f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    number,
                    style = MaterialTheme.typography.caption2,
                    color = accent,
                    fontWeight = FontWeight.Bold
                )
            }
        } else {
            Box(
                Modifier.padding(top = 5.dp, start = 1.dp)
                    .size(4.dp)
                    .background(accent.copy(alpha = 0.6f), CircleShape)
            )
        }
        Text(
            label,
            style = MaterialTheme.typography.caption1,
            color = Color(0xFFE2E6EC)
        )
    }
}

/**
 * Tailored smooth live animation for every measurement type.
 * Respects system reduce-motion setting.
 */
@Composable
internal fun LiveMeasurementStage(
    key: String,
    value: String,
    caption: String,
    fraction: Float,
    accent: Color = measureAccent(key)
) {
    val reduceMotion = LocalReduceMotion.current
    val highlight = lerp(accent, M3Theme.colorScheme.primary, 0.45f)
    val ringBrush = androidx.compose.runtime.remember(accent, highlight) {
        Brush.sweepGradient(listOf(accent, highlight, accent))
    }
    val smoothFraction by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.84f, stiffness = 240f),
        label = "measureFraction"
    )
    val phase = if (reduceMotion) null else rememberInfiniteTransition(label = "liveMeasure_$key").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = when (key) {
                    "heartRate" -> 900
                    "ecg" -> 1100
                    "spo2" -> 2200
                    "skinTemp" -> 2800
                    "hrv", "stress" -> 2400
                    "bia", "mfbia" -> 1800
                    else -> 2000
                },
                easing = if (key == "heartRate") FastOutSlowInEasing else LinearEasing
            ),
            repeatMode = if (key == "heartRate" || key == "skinTemp") RepeatMode.Reverse else RepeatMode.Restart
        ),
        label = "phase"
    )

    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(132.dp)) {
            val p = phase?.value ?: 0.5f
            val center = Offset(size.width / 2f, size.height / 2f)
            val track = 5.5.dp.toPx()
            val radius = (size.minDimension - track * 3f) / 2f
            val startDeg = 135f
            val totalSweep = 270f
            val arcTopLeft = Offset(center.x - radius, center.y - radius)
            val arcSize = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f)

            when (key) {
                "heartRate" -> {
                    val beat = sin(p * PI).toFloat()
                    drawCircle(accent.copy(alpha = 0.08f + 0.14f * beat), radius * (0.76f + 0.18f * beat), center)
                    drawCircle(accent.copy(alpha = 0.22f * (1f - beat * 0.5f)), radius * (0.9f + 0.1f * beat), center, style = Stroke(2.dp.toPx()))
                }
                "spo2", "ppg" -> {
                    val r1 = radius * (0.45f + 0.55f * p)
                    val r2 = radius * (0.45f + 0.55f * ((p + 0.5f) % 1f))
                    drawCircle(accent.copy(alpha = 0.34f * (1f - p)), r1, center, style = Stroke(2.dp.toPx()))
                    drawCircle(accent.copy(alpha = 0.34f * (1f - ((p + 0.5f) % 1f))), r2, center, style = Stroke(2.dp.toPx()))
                }
                "sweatLoss" -> {
                    val wave = Path()
                    for (i in 0..40) {
                        val t = i / 40f
                        val x = center.x + radius * (t - 0.5f)
                        val y = center.y + radius * 0.68f + sin((t + p) * 2 * PI).toFloat() * 2.dp.toPx()
                        if (i == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
                    }
                    drawPath(wave, accent, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                }
                "bia", "mfbia" -> {
                    val sweep = p * 360f
                    drawArc(
                        brush = Brush.sweepGradient(listOf(Color.Transparent, accent.copy(alpha = 0.65f), Color.Transparent)),
                        startAngle = sweep,
                        sweepAngle = 110f,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                    )
                }
                "skinTemp" -> {
                    val warm = lerp(Color(0xFFFFB74D), Color(0xFFFF6E40), p)
                    drawCircle(warm.copy(alpha = 0.12f + 0.08f * p), radius * 0.88f, center)
                }
                "hrv", "stress" -> {
                    val wave = Path()
                    val pts = 48
                    for (i in 0..pts) {
                        val t = i / pts.toFloat()
                        val x = center.x - radius * 0.62f + t * radius * 1.24f
                        val env = sin(t * PI).toFloat()
                        val y = center.y + sin(t * 10f + p * 2f * PI.toFloat()).toFloat() * 7.dp.toPx() * env
                        if (i == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
                    }
                    drawPath(wave, accent.copy(alpha = 0.28f), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                }
                "ecg" -> {
                    val pulseR = radius * (0.52f + 0.44f * p)
                    drawCircle(accent.copy(alpha = 0.30f * (1f - p)), pulseR, center, style = Stroke(2.dp.toPx()))
                }
                else -> {
                    drawCircle(accent.copy(alpha = 0.08f), radius * 0.85f, center)
                }
            }

            drawArc(
                color = accent.copy(alpha = 0.18f),
                startAngle = startDeg,
                sweepAngle = totalSweep,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = track, cap = StrokeCap.Round)
            )
            val progress = smoothFraction.coerceIn(0f, 1f)
            if (progress > 0.005f) {
                val wavePath = Path()
                val segments = if (reduceMotion) 36 else 64
                val sweepAngle = totalSweep * progress
                for (i in 0..segments) {
                    val t = i.toFloat() / segments.toFloat()
                    val rad = Math.toRadians((startDeg + sweepAngle * t).toDouble())
                    val amp = if (reduceMotion) 0f else 1.4.dp.toPx()
                    val taper = minOf(1f, t * 8f, (1f - t) * 8f)
                    val rr = radius + sin((t * progress * 8.0 + p * 2.0) * PI).toFloat() * amp * taper
                    val x = center.x + cos(rad).toFloat() * rr
                    val y = center.y + sin(rad).toFloat() * rr
                    if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
                }
                drawPath(
                    wavePath,
                    brush = ringBrush,
                    style = Stroke(width = track, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
                val angle = Math.toRadians((startDeg + sweepAngle).toDouble())
                val marker = center + Offset(cos(angle).toFloat(), sin(angle).toFloat()) * radius
                drawCircle(Color.Black, track, marker)
                drawCircle(highlight, track * 0.7f, marker)
            }
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.padding(horizontal = 24.dp)
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.title1.copy(fontFeatureSettings = "tnum"),
                color = highlight,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 1
            )
            Text(
                text = caption,
                style = MaterialTheme.typography.caption2,
                color = MaterialTheme.colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 2
            )
        }
    }
}

/**
 * Paced breathing ring: seconds 0..3 expand the concentric petals (0.45 -> 1.0, Inhale),
 * seconds 4..9 contract them (1.0 -> 0.45, Exhale), respecting reduce motion.
 */
@Composable
internal fun BreathingPaceRing(
    elapsedSec: Int,
    remainingSec: Int,
    accent: Color = measureAccent("breathing")
) {
    val reduceMotion = LocalReduceMotion.current
    val cycle = ((elapsedSec % 10) + 10) % 10
    val inhaling = cycle < 4
    val targetScale = if (inhaling) {
        0.45f + 0.55f * ((cycle + 1) / 4f)
    } else {
        1f - 0.55f * ((cycle - 3) / 6f)
    }
    val scale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = if (reduceMotion) snap() else tween(1000, easing = LinearEasing),
        label = "breathScale"
    )
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(124.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val trackRadius = size.minDimension / 2f
            drawCircle(accent.copy(alpha = 0.14f), trackRadius, center, style = Stroke(1.dp.toPx()))
            val outer = trackRadius * 0.94f * scale
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = 0.2f + 0.1f * scale), accent.copy(alpha = 0.04f), Color.Transparent),
                    center = center,
                    radius = outer * 1.15f
                ),
                radius = outer * 1.1f,
                center = center
            )
            drawCircle(accent, outer, center, style = Stroke(2.8.dp.toPx()))
            drawCircle(accent.copy(alpha = 0.45f), outer * 0.7f, center, style = Stroke(2.dp.toPx()))
            drawCircle(accent.copy(alpha = 0.25f), outer * 0.42f, center, style = Stroke(1.5.dp.toPx()))
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Text(
                stringResource(if (inhaling) R.string.measure_breath_inhale else R.string.measure_breath_exhale),
                style = MaterialTheme.typography.caption2,
                color = MaterialTheme.colors.onSurfaceVariant,
                fontWeight = FontWeight.Medium
            )
            Text(
                stringResource(R.string.wear_measure_seconds, remainingSec),
                style = MaterialTheme.typography.title2.copy(fontFeatureSettings = "tnum"),
                color = accent,
                fontWeight = FontWeight.Bold
            )
        }
    }
}
