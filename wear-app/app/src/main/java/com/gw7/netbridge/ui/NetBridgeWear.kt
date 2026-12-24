package com.gw7.netbridge.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.LocalContentColor
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.ToggleChip
import androidx.wear.compose.material.ToggleChipDefaults
import com.gw7.netbridge.R

internal val bridgeColors = Colors(
    primary = Color(0xFF8DE8CF),
    primaryVariant = Color(0xFF60BEAC),
    secondary = Color(0xFFB4C9FF),
    background = Color(0xFF06090C),
    surface = Color(0xFF17222B),
    error = Color(0xFFFFB4AA),
    onPrimary = Color(0xFF072821),
    onSecondary = Color(0xFF172548),
    onBackground = Color(0xFFF0F5F6),
    onSurface = Color(0xFFF0F5F6),
    onSurfaceVariant = Color(0xFFADBDC8)
)

@Composable
internal fun NetBridgeWearTheme(content: @Composable () -> Unit) {
    MaterialTheme(colors = bridgeColors, content = content)
}

@Composable
internal fun WatchPage(content: ScalingLazyListScope.() -> Unit) {
    val state = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val screen = LocalConfiguration.current
    val inset = (screen.screenWidthDp * if (screen.isScreenRound) 0.095f else 0.05f).dp
    val vertical = (screen.screenHeightDp * if (screen.isScreenRound) 0.16f else 0.12f).dp
    Scaffold(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colors.background),
        timeText = {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().height(38.dp).background(
                    Brush.verticalGradient(listOf(
                        bridgeColors.background,
                        bridgeColors.background,
                        bridgeColors.background.copy(alpha = 0.72f),
                        Color.Transparent
                    ))
                ))
                TimeText()
            }
        },
        positionIndicator = { PositionIndicator(scalingLazyListState = state) }
    ) {
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = state,
            autoCentering = null,
            contentPadding = PaddingValues(start = inset, end = inset, top = vertical, bottom = vertical),
            verticalArrangement = Arrangement.spacedBy(7.dp),
            content = content
        )
    }
}

@Composable
internal fun WatchHeading(title: String, pageTitle: Boolean = false) {
    Text(
        title,
        modifier = Modifier.fillMaxWidth().padding(top = if (pageTitle) 0.dp else 10.dp, bottom = 2.dp)
            .semantics { heading() },
        textAlign = if (pageTitle) TextAlign.Center else TextAlign.Start,
        style = if (pageTitle) MaterialTheme.typography.title2 else MaterialTheme.typography.caption1,
        fontWeight = FontWeight.SemiBold,
        color = if (pageTitle) MaterialTheme.colors.onBackground else MaterialTheme.colors.secondary
    )
}

@Composable
internal fun WatchDetail(text: String, centered: Boolean = false, charging: Boolean = false) {
    val modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)
    val color = MaterialTheme.colors.onSurfaceVariant
    if (charging) {
        Row(
            modifier,
            horizontalArrangement = if (centered) Arrangement.Center else Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text, style = MaterialTheme.typography.caption1, color = color)
            WatchChargingIcon(color)
        }
    } else {
        Text(
            text,
            modifier = modifier,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            style = MaterialTheme.typography.caption1,
            color = color
        )
    }
}

@Composable
internal fun WatchPanel(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colors.surface, shape)
            .border(1.dp, MaterialTheme.colors.onSurfaceVariant.copy(alpha = 0.15f), shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
        content = content
    )
}

internal enum class WatchGlyph { Files, Tools, People, Reminders, Reconnect, Diagnostics, Send, Check, FindPhone, Stop }

@Composable
internal fun WatchAction(
    label: String,
    detail: String? = null,
    glyph: WatchGlyph? = null,
    enabled: Boolean = true,
    primary: Boolean = false,
    detailCharging: Boolean = false,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colors
    val foreground = if (primary && enabled) colors.onPrimary else colors.onSurface
    val shape = RoundedCornerShape(24.dp)
    val tint = foreground.copy(alpha = if (enabled) 1f else .45f)
    Row(
        Modifier.fillMaxWidth().clip(shape)
            .background(if (primary && enabled) colors.primary else colors.surface)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 13.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (glyph != null) {
            CompositionLocalProvider(LocalContentColor provides tint) { WatchIcon(glyph) }
        }
        WatchControlText(label, detail, Modifier.weight(1f), tint, detailCharging)
    }
}

@Composable
internal fun WatchSwitch(label: String, checked: Boolean, detail: String? = null, change: (Boolean) -> Unit) {
    val colors = MaterialTheme.colors
    val background by animateColorAsState(
        if (checked) Color(0xFF203632) else colors.surface,
        animationSpec = tween(180), label = "toggle surface"
    )
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(background)
            .toggleable(value = checked, role = Role.Switch, onValueChange = change)
            .heightIn(min = 48.dp)
            .padding(horizontal = 13.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        WatchControlText(label, detail, Modifier.weight(1f), colors.onSurface)
        Icon(ToggleChipDefaults.switchIcon(checked), contentDescription = null,
            tint = if (checked) colors.primary else colors.onSurfaceVariant)
    }
}

@Composable
private fun WatchControlText(
    label: String,
    detail: String?,
    modifier: Modifier,
    color: Color,
    detailCharging: Boolean = false
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.button, fontWeight = FontWeight.Medium, color = color)
        if (detail != null) {
            val detailColor = color.copy(alpha = color.alpha * .76f)
            if (detailCharging) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(detail, style = MaterialTheme.typography.caption2, color = detailColor)
                    WatchChargingIcon(detailColor)
                }
            } else {
                Text(detail, style = MaterialTheme.typography.caption2, color = detailColor)
            }
        }
    }
}

@Composable
private fun WatchChargingIcon(tint: Color) {
    Icon(
        painter = painterResource(R.drawable.ic_battery_charging),
        contentDescription = stringResource(R.string.wear_iphone_battery_charging),
        modifier = Modifier.padding(start = 3.dp).size(13.dp),
        tint = tint
    )
}

@Composable
private fun WatchIcon(glyph: WatchGlyph) {
    val tint = LocalContentColor.current
    Canvas(Modifier.size(20.dp)) {
        fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
        val stroke = 1.55.dp.toPx()
        fun line(x: Float, y: Float, endX: Float, endY: Float) {
            drawLine(tint, point(x, y), point(endX, endY), stroke, StrokeCap.Round)
        }
        fun route(points: List<Offset>, closed: Boolean = false) {
            val path = Path().apply {
                moveTo(points.first().x, points.first().y)
                points.drop(1).forEach { lineTo(it.x, it.y) }
                if (closed) close()
            }
            drawPath(path, tint, style = Stroke(width = stroke, cap = StrokeCap.Round))
        }
        when (glyph) {
            WatchGlyph.Files -> route(listOf(
                point(.11f, .72f), point(.11f, .27f), point(.39f, .27f), point(.51f, .39f),
                point(.89f, .39f), point(.89f, .76f), point(.11f, .76f)
            ), closed = true)
            WatchGlyph.Tools -> {
                line(.18f, .31f, .82f, .31f)
                line(.18f, .69f, .82f, .69f)
                drawCircle(tint, 2.4.dp.toPx(), point(.39f, .31f))
                drawCircle(tint, 2.4.dp.toPx(), point(.64f, .69f))
            }
            WatchGlyph.People -> {
                drawCircle(tint, size.width * .17f, point(.50f, .34f), style = Stroke(stroke))
                drawArc(tint, 180f, 180f, false, point(.17f, .58f),
                    Size(size.width * .66f, size.height * .44f), style = Stroke(stroke, cap = StrokeCap.Round))
            }
            WatchGlyph.Reminders -> {
                route(listOf(point(.10f, .31f), point(.22f, .42f), point(.39f, .23f)))
                route(listOf(point(.10f, .66f), point(.22f, .77f), point(.39f, .58f)))
                line(.52f, .34f, .88f, .34f)
                line(.52f, .69f, .88f, .69f)
            }
            WatchGlyph.Reconnect -> {
                drawArc(tint, 42f, 270f, false, point(.18f, .18f),
                    Size(size.width * .64f, size.height * .64f), style = Stroke(stroke, cap = StrokeCap.Round))
                route(listOf(point(.79f, .17f), point(.78f, .38f), point(.57f, .38f)))
            }
            WatchGlyph.Diagnostics -> route(listOf(point(.07f, .54f), point(.31f, .54f), point(.44f, .24f),
                point(.58f, .77f), point(.71f, .54f), point(.93f, .54f)))
            WatchGlyph.Send -> route(listOf(point(.11f, .42f), point(.91f, .12f), point(.59f, .89f),
                point(.43f, .56f), point(.11f, .42f), point(.91f, .12f)))
            WatchGlyph.Check -> route(listOf(point(.17f, .53f), point(.39f, .73f), point(.84f, .29f)))
            WatchGlyph.FindPhone -> {
                drawRoundRect(tint, point(.31f, .13f), Size(size.width * .38f, size.height * .74f),
                    CornerRadius(2.dp.toPx()), style = Stroke(stroke))
                line(.46f, .73f, .54f, .73f)
                line(.12f, .39f, .12f, .61f)
                line(.88f, .39f, .88f, .61f)
            }
            WatchGlyph.Stop -> drawRoundRect(tint, point(.25f, .25f), Size(size.width * .50f, size.height * .50f),
                CornerRadius(2.dp.toPx()))
        }
    }
}

internal enum class LinkTone { Idle, Joining, Ready, Attention }

@Composable
internal fun WatchConnectionStatus(title: String, status: String, tone: LinkTone, detail: String? = null,
                                   wifi: Boolean = false, channelClosed: Boolean = false,
                                   phoneBattery: String? = null, phoneCharging: Boolean = false) {
    val color by animateColorAsState(
        targetValue = when (tone) {
            LinkTone.Ready -> MaterialTheme.colors.primary
            LinkTone.Joining -> if (channelClosed) Color(0xFFFFD56A) else MaterialTheme.colors.secondary
            LinkTone.Attention -> Color(0xFFFFCB92)
            LinkTone.Idle -> MaterialTheme.colors.onSurfaceVariant
        },
        animationSpec = tween(260), label = "link tint"
    )
    val closure by animateFloatAsState(
        targetValue = when (tone) {
            LinkTone.Ready -> 1f
            LinkTone.Joining -> .55f
            LinkTone.Attention, LinkTone.Idle -> 0f
        },
        animationSpec = tween(440), label = "link closure"
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        WatchHeading(title, pageTitle = true)
        Canvas(Modifier.size(52.dp)) {
            val stroke = 2.dp.toPx()
            val surfaceRadius = 23.dp.toPx()
            drawCircle(color.copy(alpha = .09f + .06f * closure), surfaceRadius)
            drawCircle(color.copy(alpha = .16f + .12f * closure), surfaceRadius, style = Stroke(1.dp.toPx()))
            if (wifi) {
                for (band in 1..3) {
                    val radius = (4 + band * 4.5f).dp.toPx()
                    val anchor = center + Offset(0f, 8.dp.toPx())
                    val intensity = ((closure - (band - 1) * .24f) * 2.4f).coerceIn(0f, 1f)
                    drawArc(color.copy(alpha = .27f + .73f * intensity), 228f, 84f, false,
                        anchor - Offset(radius, radius), Size(radius * 2, radius * 2),
                        style = Stroke(stroke, cap = StrokeCap.Round))
                }
                drawCircle(color, 1.7.dp.toPx(), center + Offset(0f, 8.dp.toPx()))
            } else {
                val spacing = (7f - 2.6f * closure).dp.toPx()
                val width = 14.dp.toPx()
                val height = 9.dp.toPx()
                rotate(-38f + (1f - closure) * 10f) {
                    for (side in listOf(-1, 1)) {
                        drawRoundRect(color, center + Offset(side * spacing - width / 2, -height / 2),
                            Size(width, height), CornerRadius(height / 2), style = Stroke(stroke))
                    }
                }
            }
        }
        Text(status, textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.title3, color = color)
        if (detail != null) {
            Text(detail, textAlign = TextAlign.Center, color = MaterialTheme.colors.onSurfaceVariant,
                style = MaterialTheme.typography.caption1, fontSize = 13.sp)
        }
        if (phoneBattery != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val tint = MaterialTheme.colors.onSurfaceVariant
                Text(phoneBattery, color = tint, style = MaterialTheme.typography.caption1, fontSize = 13.sp)
                if (phoneCharging) WatchChargingIcon(tint)
            }
        }
    }
}

@Composable
internal fun WatchTransferLine(fraction: Float?, verified: Boolean, verifiedLabel: String) {
    val progress by animateFloatAsState(
        targetValue = fraction?.coerceIn(0f, 1f) ?: 0f, animationSpec = tween(280), label = "file progress"
    )
    Crossfade(verified, animationSpec = tween(240), label = "file outcome") { complete ->
        if (complete) {
            androidx.compose.foundation.layout.Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                WatchIcon(WatchGlyph.Check)
                Text(verifiedLabel, color = MaterialTheme.colors.primary, style = MaterialTheme.typography.caption1)
            }
        } else {
            Box(Modifier.fillMaxWidth().height(20.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                    val corner = CornerRadius(size.height / 2)
                    drawRoundRect(bridgeColors.onSurfaceVariant.copy(alpha = .22f), cornerRadius = corner)
                    if (progress > 0) drawRoundRect(bridgeColors.primary,
                        size = Size(size.width * progress, size.height), cornerRadius = corner)
                }
            }
        }
    }
}
