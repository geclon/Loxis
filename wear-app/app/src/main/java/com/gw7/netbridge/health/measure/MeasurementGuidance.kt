package com.gw7.netbridge.health.measure

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text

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
    "spo2" -> Color(0xFF4CC9F0)
    "bia", "mfbia" -> Color(0xFFB78BFF)
    "skinTemp" -> Color(0xFFFFA756)
    "hrv", "stress" -> Color(0xFF38D9A9)
    "breathing" -> Color(0xFF64DFDF)
    "sweatLoss" -> Color(0xFF48CAE4)
    "steps" -> Color(0xFFFF9F43)
    else -> Color(0xFF8DE8CF)
}

/** Original clean-room preparation hints tuned for the small round Galaxy Watch7 screen. */
internal fun measureGuide(key: String): MeasureGuide = when (key) {
    "heartRate" -> MeasureGuide(
        shortTitle = "Heart rate",
        subtitle = "20 s optical pulse check",
        steps = listOf(
            "1. Wear watch snug above wrist bone",
            "2. Sit calmly and keep wrist still"
        )
    )
    "ecg" -> MeasureGuide(
        shortTitle = "ECG",
        subtitle = "30 s single-lead waveform",
        steps = listOf(
            "1. Rest arm flat on table or lap",
            "2. Lightly touch top button with opposite fingertip",
            "3. Stay relaxed and still for 30 s"
        )
    )
    "spo2" -> MeasureGuide(
        shortTitle = "SpO2",
        subtitle = "Blood oxygen saturation",
        steps = listOf(
            "1. Fit watch snug above wrist bone",
            "2. Rest elbow on table near heart height",
            "3. Keep wrist completely still"
        )
    )
    "bia" -> MeasureGuide(
        shortTitle = "Body analysis",
        subtitle = "Body fat, muscle & water",
        steps = listOf(
            "1. Wear watch snug above wrist bone",
            "2. Raise arms slightly away from body",
            "3. Rest middle & ring fingers on both side buttons without touching hands"
        )
    )
    "mfbia" -> MeasureGuide(
        shortTitle = "Multi-frequency BIA",
        subtitle = "Multi-frequency impedance",
        steps = listOf(
            "1. Wear watch snug above wrist bone",
            "2. Raise arms slightly away from body",
            "3. Rest middle & ring fingers on both side buttons without touching hands"
        )
    )
    "skinTemp" -> MeasureGuide(
        shortTitle = "Skin temperature",
        subtitle = "Wrist skin temperature",
        steps = listOf(
            "1. Wear watch snugly for a few minutes",
            "2. Hold wrist still during the 30 s read"
        )
    )
    "hrv" -> MeasureGuide(
        shortTitle = "HRV",
        subtitle = "60 s beat-to-beat variability",
        steps = listOf(
            "1. Wear watch snug and sit comfortably",
            "2. Rest wrist still and breathe naturally for 60 s"
        )
    )
    "stress" -> MeasureGuide(
        shortTitle = "Stress check",
        subtitle = "60 s beat-to-beat variability",
        steps = listOf(
            "1. Wear watch snug and sit comfortably",
            "2. Rest wrist still and breathe naturally for 60 s"
        )
    )
    "breathing" -> MeasureGuide(
        shortTitle = "Breathing",
        subtitle = "4 s inhale · 6 s exhale",
        steps = listOf(
            "1. Sit upright and relax shoulders",
            "2. Inhale as ring expands, exhale as it shrinks"
        )
    )
    "sweatLoss" -> MeasureGuide(
        shortTitle = "Sweat loss",
        subtitle = "Running fluid-loss estimate",
        steps = listOf(
            "1. Wear watch snugly before starting",
            "2. Run at least 5 minutes, then tap Finish"
        )
    )
    "steps" -> MeasureGuide(
        shortTitle = "Steps",
        subtitle = "Daily movement",
        steps = listOf(
            "1. Wear the watch on your walking wrist",
            "2. Steps count automatically while you move"
        )
    )
    else -> {
        val label = key.ifBlank { "measure" }
        MeasureGuide(
            shortTitle = label.substring(0, 1).uppercase() + label.substring(1),
            subtitle = "Get ready",
            steps = listOf(
                "1. Wear the watch snug above your wrist bone",
                "2. Sit comfortably and keep your wrist still",
                "3. Follow the guidance shown on screen"
            )
        )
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
    val guide = measureGuide(key)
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
 * Paced breathing ring: seconds 0..3 expand the concentric rings (0.45 -> 1.0, "Inhale"),
 * seconds 4..9 contract them (1.0 -> 0.45, "Exhale"), with the phase label and countdown
 * centered. Smooth per-second tweening keeps the motion fluid on the wrist.
 */
@Composable
internal fun BreathingPaceRing(
    elapsedSec: Int,
    remainingSec: Int,
    accent: Color = measureAccent("breathing")
) {
    val cycle = ((elapsedSec % 10) + 10) % 10
    val inhaling = cycle < 4
    val targetScale = if (inhaling) {
        0.45f + 0.55f * ((cycle + 1) / 4f)
    } else {
        1f - 0.55f * ((cycle - 3) / 6f)
    }
    val scale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = tween(950),
        label = "breathScale"
    )
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(108.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val trackRadius = size.minDimension / 2f
            drawCircle(accent.copy(alpha = 0.14f), trackRadius, center, style = Stroke(1.dp.toPx()))
            val outer = trackRadius * 0.94f * scale
            drawCircle(accent.copy(alpha = 0.07f), outer * 0.9f, center)
            drawCircle(accent, outer, center, style = Stroke(3.dp.toPx()))
            drawCircle(accent.copy(alpha = 0.45f), outer * 0.7f, center, style = Stroke(2.dp.toPx()))
            drawCircle(accent.copy(alpha = 0.25f), outer * 0.42f, center, style = Stroke(1.5.dp.toPx()))
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Text(
                if (inhaling) "Inhale" else "Exhale",
                style = MaterialTheme.typography.caption2,
                color = MaterialTheme.colors.onSurfaceVariant,
                fontWeight = FontWeight.Medium
            )
            Text(
                "${remainingSec}s",
                style = MaterialTheme.typography.title2,
                color = accent,
                fontWeight = FontWeight.Bold
            )
        }
    }
}