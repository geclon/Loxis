package com.gw7.netbridge.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.LocalReduceMotion
import androidx.wear.compose.foundation.SwipeToDismissValue
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonColors
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ButtonGroup
import androidx.wear.compose.material3.ButtonGroupDefaults
import androidx.wear.compose.material3.ButtonGroupScope
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.ColorScheme as M3ColorScheme
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.MaterialTheme as M3Theme
import androidx.wear.compose.material3.MotionScheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScreenScaffoldDefaults
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.SwitchButtonDefaults
import androidx.wear.compose.material3.SwipeToDismissBox
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.dynamicColorScheme
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.gw7.netbridge.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal val bridgeColors = Colors(
    primary = Color(0xFF8DE8CF),
    primaryVariant = Color(0xFF60BEAC),
    secondary = Color(0xFFB4C9FF),
    background = Color.Black,
    surface = Color(0xFF14181B),
    error = Color(0xFFFFB4AA),
    onPrimary = Color(0xFF072821),
    onSecondary = Color(0xFF172548),
    onBackground = Color(0xFFF2F6F7),
    onSurface = Color(0xFFF2F6F7),
    onSurfaceVariant = Color(0xFFA8B5BD)
)

private val bridgeM3Fallback = M3ColorScheme(
    primary = Color(0xFF8DE8CF),
    primaryDim = Color(0xFF60BEAC),
    primaryContainer = Color(0xFF1C3531),
    onPrimary = Color(0xFF072821),
    onPrimaryContainer = Color(0xFFD2FAF0),
    secondary = Color(0xFFB4C9FF),
    secondaryDim = Color(0xFF8EA7EA),
    secondaryContainer = Color(0xFF1E273B),
    onSecondary = Color(0xFF142246),
    onSecondaryContainer = Color(0xFFDFE8FF),
    tertiary = Color(0xFFFFC8A8),
    tertiaryDim = Color(0xFFE0A583),
    tertiaryContainer = Color(0xFF3A241B),
    onTertiary = Color(0xFF38190B),
    onTertiaryContainer = Color(0xFFFFE5D6),
    surfaceContainerLow = Color(0xFF101316),
    surfaceContainer = Color(0xFF161A1E),
    surfaceContainerHigh = Color(0xFF20262B),
    onSurface = Color(0xFFF2F6F7),
    onSurfaceVariant = Color(0xFFA8B5BD),
    outline = Color(0xFF5C6870),
    outlineVariant = Color(0xFF2B3238),
    background = Color.Black,
    onBackground = Color(0xFFF2F6F7),
    error = Color(0xFFFFB4AA),
    errorDim = Color(0xFFD9877C),
    errorContainer = Color(0xFF3B1B18),
    onError = Color(0xFF470E09),
    onErrorContainer = Color(0xFFFFDAD5)
)

@Composable
internal fun NetBridgeWearTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val m3Scheme = remember(context) {
        (dynamicColorScheme(context) ?: bridgeM3Fallback).copy(background = Color.Black)
    }
    val legacyColors = remember(m3Scheme) {
        Colors(
            primary = m3Scheme.primary,
            primaryVariant = m3Scheme.primaryDim,
            secondary = m3Scheme.secondary,
            secondaryVariant = m3Scheme.secondaryDim,
            background = Color.Black,
            surface = m3Scheme.surfaceContainer,
            error = m3Scheme.error,
            onPrimary = m3Scheme.onPrimary,
            onSecondary = m3Scheme.onSecondary,
            onBackground = m3Scheme.onBackground,
            onSurface = m3Scheme.onSurface,
            onSurfaceVariant = m3Scheme.onSurfaceVariant,
            onError = m3Scheme.onError
        )
    }
    M3Theme(colorScheme = m3Scheme, motionScheme = MotionScheme.expressive()) {
        MaterialTheme(colors = legacyColors, content = content)
    }
}

@Composable
internal fun WatchRoute(
    route: String,
    onBack: (() -> Unit)?,
    content: @Composable (String) -> Unit
) {
    val reduceMotion = LocalReduceMotion.current
    BackHandler(enabled = onBack != null) { onBack?.invoke() }
    val dismissState = rememberSwipeToDismissBoxState()
    LaunchedEffect(route) {
        if (dismissState.currentValue != SwipeToDismissValue.Default) {
            dismissState.snapTo(SwipeToDismissValue.Default)
        }
    }
    SwipeToDismissBox(
        state = dismissState,
        backgroundScrimColor = Color.Black,
        contentScrimColor = Color.Black,
        userSwipeEnabled = onBack != null,
        onDismissed = { onBack?.invoke() }
    ) { isBackground ->
        if (isBackground) {
            Box(Modifier.fillMaxSize().background(Color.Black))
        } else {
            Crossfade(
                targetState = route,
                animationSpec = if (reduceMotion) snap() else tween(220),
                label = "watch route"
            ) { page ->
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    content(page)
                }
            }
        }
    }
}

@Composable
internal fun WatchPage(content: ScalingLazyListScope.() -> Unit) {
    val state = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val screen = LocalConfiguration.current
    val inset = (screen.screenWidthDp * if (screen.isScreenRound) 0.08f else 0.05f).dp
    val vertical = (screen.screenHeightDp * if (screen.isScreenRound) 0.16f else 0.12f).dp
    AppScaffold(
        modifier = Modifier.fillMaxSize(),
        timeText = { TimeText() },
        containerColor = Color.Black
    ) {
        ScreenScaffold(
            scrollState = state,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = inset, end = inset, top = vertical, bottom = vertical),
            scrollIndicator = { ScrollIndicator(state = state) }
        ) { padding ->
            ScalingLazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = state,
                autoCentering = null,
                contentPadding = padding,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(state),
                content = content
            )
        }
    }
}

@Composable
internal fun WatchExpressivePage(
    edgeButton: (@Composable BoxScope.() -> Unit)? = null,
    content: TransformingLazyColumnScope.() -> Unit
) {
    val state = rememberTransformingLazyColumnState()
    val screen = LocalConfiguration.current
    val inset = (screen.screenWidthDp * if (screen.isScreenRound) 0.08f else 0.05f).dp
    val vertical = (screen.screenHeightDp * if (screen.isScreenRound) 0.16f else 0.12f).dp
    val basePadding = PaddingValues(start = inset, end = inset, top = vertical, bottom = vertical)
    AppScaffold(
        modifier = Modifier.fillMaxSize(),
        timeText = { TimeText() },
        containerColor = Color.Black
    ) {
        if (edgeButton != null) {
            ScreenScaffold(
                scrollState = state,
                edgeButton = edgeButton,
                modifier = Modifier.fillMaxSize(),
                contentPadding = basePadding,
                scrollIndicator = { ScrollIndicator(state = state) },
                edgeButtonSpacing = ScreenScaffoldDefaults.EdgeButtonSpacing
            ) { padding ->
                TransformingLazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = state,
                    contentPadding = padding,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(state),
                    content = content
                )
            }
        } else {
            ScreenScaffold(
                scrollState = state,
                modifier = Modifier.fillMaxSize(),
                contentPadding = basePadding,
                scrollIndicator = { ScrollIndicator(state = state) }
            ) { padding ->
                TransformingLazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = state,
                    contentPadding = padding,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(state),
                    content = content
                )
            }
        }
    }
}

@Composable
internal fun TransformingLazyColumnItemScope.WatchListAction(
    label: String,
    detail: String? = null,
    glyph: WatchGlyph? = null,
    enabled: Boolean = true,
    primary: Boolean = false,
    detailCharging: Boolean = false,
    onClick: () -> Unit
) {
    val spec = rememberTransformationSpec()
    WatchAction(
        label = label,
        detail = detail,
        glyph = glyph,
        enabled = enabled,
        primary = primary,
        detailCharging = detailCharging,
        modifier = Modifier.transformedHeight(this, spec),
        transformation = SurfaceTransformation(spec),
        onClick = onClick
    )
}

@Composable
internal fun WatchButtonGroup(
    modifier: Modifier = Modifier,
    spacing: Dp = ButtonGroupDefaults.Spacing,
    expansionWidth: Dp = ButtonGroupDefaults.ExpansionWidth,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    transformation: SurfaceTransformation? = null,
    content: @Composable ButtonGroupScope.() -> Unit
) {
    val reduceMotion = LocalReduceMotion.current
    ButtonGroup(
        modifier = modifier.fillMaxWidth(),
        spacing = spacing,
        expansionWidth = if (reduceMotion) 0.dp else expansionWidth,
        contentPadding = contentPadding,
        transformation = transformation,
        content = content
    )
}

@Composable
internal fun WatchEdgeAction(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonSize: EdgeButtonSize = EdgeButtonSize.Small,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    border: BorderStroke? = null,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit
) {
    EdgeButton(
        onClick = onClick,
        modifier = modifier,
        buttonSize = buttonSize,
        enabled = enabled,
        colors = colors,
        border = border,
        interactionSource = interactionSource,
        content = content
    )
}

@Composable
internal fun WatchArcValue(
    value: String,
    caption: String,
    fraction: Float?,
    modifier: Modifier = Modifier
) {
    val scheme = M3Theme.colorScheme
    val reduceMotion = LocalReduceMotion.current
    val animatedFraction by animateFloatAsState(
        targetValue = fraction?.coerceIn(0f, 1f) ?: 1f,
        animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.82f, stiffness = 220f),
        label = "arc fraction"
    )
    val wavePhase = if (reduceMotion) {
        null
    } else {
        val transition = rememberInfiniteTransition(label = "arc wave")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2f * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 3600, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "arc wave phase"
        )
    }
    val ringBrush = remember(scheme.primary, scheme.secondary, scheme.tertiary) {
        Brush.sweepGradient(listOf(scheme.primary, scheme.secondary, scheme.tertiary, scheme.primary))
    }
    Box(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(134.dp)) {
            val trackStroke = 6.dp.toPx()
            val radius = (size.minDimension - trackStroke * 2.2f) / 2f
            val centerPt = Offset(size.width / 2f, size.height / 2f)
            val startDeg = 135f
            val totalSweep = 270f
            val arcTopLeft = Offset(centerPt.x - radius, centerPt.y - radius)
            val arcSize = Size(radius * 2f, radius * 2f)
            drawArc(
                color = scheme.surfaceContainerHigh,
                startAngle = startDeg,
                sweepAngle = totalSweep,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = trackStroke, cap = StrokeCap.Round)
            )
            val progress = if (fraction == null) 1f else animatedFraction.coerceIn(0f, 1f)
            val sweep = totalSweep * progress
            val phase = wavePhase?.value ?: 0f
            if (sweep > 0.5f) {
                val segments = if (reduceMotion) 36 else 72
                val amplitude = if (reduceMotion) 0f else if (fraction == null) 2.2.dp.toPx() else 1.7.dp.toPx()
                val path = Path()
                for (i in 0..segments) {
                    val t = i.toFloat() / segments.toFloat()
                    val angleRad = Math.toRadians((startDeg + sweep * t).toDouble())
                    val taper = minOf(1f, t * 8f, (1f - t) * 8f)
                    val wave = sin(t * progress * 10.0 * PI + phase).toFloat() * amplitude * taper
                    val r = radius + wave
                    val x = centerPt.x + cos(angleRad).toFloat() * r
                    val y = centerPt.y + sin(angleRad).toFloat() * r
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(
                    path = path,
                    brush = ringBrush,
                    style = Stroke(width = trackStroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
            if (fraction != null) {
                val angle = Math.toRadians((startDeg + sweep).toDouble())
                val marker = centerPt + Offset(cos(angle).toFloat(), sin(angle).toFloat()) * radius
                drawCircle(scheme.background, trackStroke, marker)
                drawCircle(scheme.primary, trackStroke * 0.7f, marker)
            }
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.padding(horizontal = 24.dp)
        ) {
            Text(
                text = value,
                style = TextStyle(
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum"
                ),
                color = scheme.primary,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = caption,
                style = MaterialTheme.typography.caption2,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun WatchHeading(title: String, pageTitle: Boolean = false) {
    val scheme = M3Theme.colorScheme
    Text(
        title,
        modifier = Modifier.fillMaxWidth().padding(top = if (pageTitle) 0.dp else 10.dp, bottom = 2.dp)
            .semantics { heading() },
        textAlign = if (pageTitle) TextAlign.Center else TextAlign.Start,
        style = if (pageTitle) MaterialTheme.typography.title2 else MaterialTheme.typography.caption1,
        fontWeight = FontWeight.SemiBold,
        color = if (pageTitle) scheme.onBackground else scheme.primary
    )
}

@Composable
internal fun WatchDetail(text: String, centered: Boolean = false, charging: Boolean = false) {
    val modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)
    val color = M3Theme.colorScheme.onSurfaceVariant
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
    WatchPanel(modifier = Modifier, transformation = null, content = content)
}

@Composable
internal fun WatchPanel(
    modifier: Modifier = Modifier,
    transformation: SurfaceTransformation? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val scheme = M3Theme.colorScheme
    val shape = RoundedCornerShape(22.dp)
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        colors = CardDefaults.cardColors(
            containerColor = scheme.surfaceContainer,
            contentColor = scheme.onSurface,
            titleColor = scheme.onSurface
        ),
        border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.45f)),
        contentPadding = PaddingValues(horizontal = 13.dp, vertical = 11.dp),
        transformation = transformation
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(5.dp),
            content = content
        )
    }
}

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
    WatchAction(
        label = label,
        detail = detail,
        glyph = glyph,
        enabled = enabled,
        primary = primary,
        detailCharging = detailCharging,
        modifier = Modifier,
        transformation = null,
        interactionSource = null,
        onClick = onClick
    )
}

@Composable
internal fun WatchAction(
    label: String,
    detail: String? = null,
    glyph: WatchGlyph? = null,
    enabled: Boolean = true,
    primary: Boolean = false,
    detailCharging: Boolean = false,
    modifier: Modifier = Modifier,
    transformation: SurfaceTransformation? = null,
    interactionSource: MutableInteractionSource? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
    iconSize: Dp = 21.dp,
    onClick: () -> Unit
) {
    val scheme = M3Theme.colorScheme
    val reduceMotion = LocalReduceMotion.current
    val haptic = LocalHapticFeedback.current
    val interaction = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val corner by animateDpAsState(
        targetValue = if (pressed && enabled) 14.dp else 26.dp,
        animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.65f, stiffness = 500f),
        label = "action corner"
    )
    val pressScale by animateFloatAsState(
        targetValue = if (pressed && enabled && !reduceMotion) 0.97f else 1f,
        animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.7f, stiffness = 520f),
        label = "action scale"
    )
    val containerColor = when {
        primary && enabled -> scheme.primary
        primary -> scheme.surfaceContainerLow
        else -> scheme.surfaceContainer
    }
    val foreground = if (primary && enabled) scheme.onPrimary else scheme.onSurface
    val shape = RoundedCornerShape(corner)
    val tint = foreground.copy(alpha = if (enabled) 1f else .45f)
    val iconTint = when {
        primary && enabled -> scheme.onPrimary
        enabled -> scheme.primary
        else -> tint
    }
    val actionModifier = modifier
        .fillMaxWidth()
        .heightIn(min = 50.dp)
        .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
    val colors = if (primary) {
        ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = foreground,
            secondaryContentColor = foreground.copy(alpha = 0.76f),
            iconColor = iconTint,
            disabledContainerColor = containerColor,
            disabledContentColor = tint,
            disabledSecondaryContentColor = tint.copy(alpha = 0.76f),
            disabledIconColor = tint
        )
    } else {
        ButtonDefaults.filledTonalButtonColors(
            containerColor = containerColor,
            contentColor = foreground,
            secondaryContentColor = foreground.copy(alpha = 0.76f),
            iconColor = iconTint,
            disabledContainerColor = containerColor,
            disabledContentColor = tint,
            disabledSecondaryContentColor = tint.copy(alpha = 0.76f),
            disabledIconColor = tint
        )
    }
    val triggerClick: () -> Unit = {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onClick()
    }
    val iconSlot: (@Composable BoxScope.() -> Unit)? = if (glyph != null) {
        { WatchIcon(glyph, tint = iconTint, modifier = Modifier.size(iconSize)) }
    } else {
        null
    }
    val secondarySlot: (@Composable RowScope.() -> Unit)? = if (detail != null) {
        {
            val detailColor = tint.copy(alpha = tint.alpha * .76f)
            if (detailCharging) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(detail, style = MaterialTheme.typography.caption2, color = detailColor)
                    WatchChargingIcon(detailColor)
                }
            } else {
                Text(detail, style = MaterialTheme.typography.caption2, color = detailColor)
            }
        }
    } else {
        null
    }
    val labelSlot: @Composable RowScope.() -> Unit = {
        Text(
            label,
            style = MaterialTheme.typography.button,
            fontWeight = FontWeight.Medium,
            color = tint,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
    if (primary) {
        Button(
            onClick = triggerClick,
            modifier = actionModifier,
            secondaryLabel = secondarySlot,
            icon = iconSlot,
            enabled = enabled,
            shape = shape,
            colors = colors,
            contentPadding = contentPadding,
            interactionSource = interaction,
            transformation = transformation,
            label = labelSlot
        )
    } else {
        FilledTonalButton(
            onClick = triggerClick,
            modifier = actionModifier,
            secondaryLabel = secondarySlot,
            icon = iconSlot,
            enabled = enabled,
            shape = shape,
            colors = colors,
            contentPadding = contentPadding,
            interactionSource = interaction,
            transformation = transformation,
            label = labelSlot
        )
    }
}

@Composable
internal fun WatchSwitch(label: String, checked: Boolean, detail: String? = null, change: (Boolean) -> Unit) {
    WatchSwitch(
        label = label,
        checked = checked,
        detail = detail,
        modifier = Modifier,
        transformation = null,
        change = change
    )
}

@Composable
internal fun WatchSwitch(
    label: String,
    checked: Boolean,
    detail: String? = null,
    modifier: Modifier = Modifier,
    transformation: SurfaceTransformation? = null,
    change: (Boolean) -> Unit
) {
    val scheme = M3Theme.colorScheme
    val reduceMotion = LocalReduceMotion.current
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val corner by animateDpAsState(
        targetValue = if (pressed) 14.dp else 26.dp,
        animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.65f, stiffness = 500f),
        label = "switch corner"
    )
    val pressScale by animateFloatAsState(
        targetValue = if (pressed && !reduceMotion) 0.97f else 1f,
        animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.7f, stiffness = 520f),
        label = "switch scale"
    )
    val background by animateColorAsState(
        if (checked) scheme.primaryContainer else scheme.surfaceContainer,
        animationSpec = if (reduceMotion) snap() else tween(180),
        label = "toggle surface"
    )
    val foreground by animateColorAsState(
        if (checked) scheme.onPrimaryContainer else scheme.onSurface,
        animationSpec = if (reduceMotion) snap() else tween(180),
        label = "toggle content"
    )
    SwitchButton(
        checked = checked,
        onCheckedChange = { next ->
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            change(next)
        },
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .graphicsLayer { scaleX = pressScale; scaleY = pressScale },
        shape = RoundedCornerShape(corner),
        colors = SwitchButtonDefaults.switchButtonColors(
            checkedContainerColor = background,
            checkedContentColor = foreground,
            checkedSecondaryContentColor = foreground.copy(alpha = 0.76f),
            checkedThumbColor = scheme.primary,
            checkedTrackColor = scheme.primary.copy(alpha = 0.35f),
            checkedTrackBorderColor = scheme.primary,
            uncheckedContainerColor = background,
            uncheckedContentColor = foreground,
            uncheckedSecondaryContentColor = foreground.copy(alpha = 0.76f),
            uncheckedThumbColor = scheme.onSurfaceVariant,
            uncheckedTrackColor = scheme.surfaceContainerHigh,
            uncheckedTrackBorderColor = scheme.outline
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        interactionSource = interaction,
        transformation = transformation,
        secondaryLabel = if (detail != null) {
            { Text(detail, style = MaterialTheme.typography.caption2, color = foreground.copy(alpha = 0.76f)) }
        } else {
            null
        },
        label = {
            Text(label, style = MaterialTheme.typography.button, fontWeight = FontWeight.Medium, color = foreground)
        }
    )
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

internal enum class LinkTone { Idle, Joining, Ready, Attention }

@Composable
internal fun WatchConnectionStatus(title: String, status: String, tone: LinkTone, detail: String? = null,
                                   wifi: Boolean = false, channelClosed: Boolean = false,
                                   phoneBattery: String? = null, phoneCharging: Boolean = false) {
    val scheme = M3Theme.colorScheme
    val reduceMotion = LocalReduceMotion.current
    val color by animateColorAsState(
        targetValue = when (tone) {
            LinkTone.Ready -> scheme.primary
            LinkTone.Joining -> if (channelClosed) scheme.tertiary else scheme.secondary
            LinkTone.Attention -> scheme.tertiary
            LinkTone.Idle -> scheme.onSurfaceVariant
        },
        animationSpec = if (reduceMotion) snap() else tween(260),
        label = "link tint"
    )
    val closure by animateFloatAsState(
        targetValue = when (tone) {
            LinkTone.Ready -> 1f
            LinkTone.Joining -> .55f
            LinkTone.Attention, LinkTone.Idle -> 0f
        },
        animationSpec = if (reduceMotion) snap() else tween(440),
        label = "link closure"
    )
    val pulse = if (!reduceMotion && tone == LinkTone.Joining) {
        val transition = rememberInfiniteTransition(label = "link pulse")
        val value by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1400), RepeatMode.Reverse),
            label = "link pulse alpha"
        )
        value
    } else {
        0f
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        WatchHeading(title, pageTitle = true)
        Canvas(Modifier.size(56.dp)) {
            val stroke = 2.dp.toPx()
            val surfaceRadius = 24.dp.toPx() + pulse * 2.5.dp.toPx()
            drawCircle(color.copy(alpha = .09f + .08f * closure + .05f * pulse), surfaceRadius)
            drawCircle(color.copy(alpha = .18f + .14f * closure + .10f * pulse), surfaceRadius, style = Stroke(1.dp.toPx()))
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
            Text(detail, textAlign = TextAlign.Center, color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.caption1, fontSize = 13.sp)
        }
        if (phoneBattery != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val tint = scheme.onSurfaceVariant
                Text(phoneBattery, color = tint, style = MaterialTheme.typography.caption1, fontSize = 13.sp)
                if (phoneCharging) WatchChargingIcon(tint)
            }
        }
    }
}

@Composable
internal fun WatchTransferLine(fraction: Float?, verified: Boolean, verifiedLabel: String) {
    val scheme = M3Theme.colorScheme
    val reduceMotion = LocalReduceMotion.current
    val progress by animateFloatAsState(
        targetValue = fraction?.coerceIn(0f, 1f) ?: 0f,
        animationSpec = if (reduceMotion) snap() else tween(280),
        label = "file progress"
    )
    Crossfade(verified, animationSpec = if (reduceMotion) snap() else tween(240), label = "file outcome") { complete ->
        if (complete) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                WatchIcon(WatchGlyph.Check, tint = scheme.primary, modifier = Modifier.size(16.dp))
                Text(verifiedLabel, color = scheme.primary, style = MaterialTheme.typography.caption1)
            }
        } else {
            Box(Modifier.fillMaxWidth().height(20.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                    val corner = CornerRadius(size.height / 2)
                    drawRoundRect(scheme.surfaceContainerHigh, cornerRadius = corner)
                    if (progress > 0f) {
                        drawRoundRect(
                            brush = Brush.horizontalGradient(listOf(scheme.primary, scheme.secondary)),
                            size = Size(size.width * progress, size.height),
                            cornerRadius = corner
                        )
                    }
                }
            }
        }
    }
}
