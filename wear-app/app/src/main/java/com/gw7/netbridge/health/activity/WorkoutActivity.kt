package com.gw7.netbridge.health.activity

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.LocalContentColor
import androidx.wear.compose.material3.MaterialTheme as M3Theme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.R
import com.gw7.netbridge.ui.WatchAction
import com.gw7.netbridge.ui.WatchArcValue
import com.gw7.netbridge.ui.WatchButtonGroup
import com.gw7.netbridge.ui.WatchEdgeAction
import com.gw7.netbridge.ui.WatchExpressivePage
import com.gw7.netbridge.ui.WatchGlyph
import com.gw7.netbridge.ui.WatchIcon
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchPanel
import com.gw7.netbridge.ui.WatchSwitch
import kotlin.math.roundToInt

/**
 * Dedicated Wear OS workout screen following calm OLED hierarchy (#000000 / #16181C),
 * crisp tabular numerals, and tactile Wear controls.
 */
class WorkoutActivity : ComponentActivity() {
    private var pendingFieldTest = false
    private var fieldGpsDenied by mutableStateOf(false)
    private var pendingStart: Triple<WorkoutMode, Boolean, Boolean>? = null
    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val pending = pendingStart ?: return@registerForActivityResult
        pendingStart = null
        val hasFine = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (pendingFieldTest && !hasFine) {
            fieldGpsDenied = true
            return@registerForActivityResult
        }
        WorkoutService.start(this, pending.first, pending.second && hasFine, pending.third, pendingFieldTest)
    }

    private fun startWithOptionalLocation(mode: WorkoutMode, wantsGps: Boolean, autoPauseOffBody: Boolean, fieldTest: Boolean) {
        pendingFieldTest = fieldTest
        fieldGpsDenied = false
        if (!wantsGps || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            WorkoutService.start(this, mode, wantsGps, autoPauseOffBody, fieldTest)
            return
        }
        pendingStart = Triple(mode, wantsGps, autoPauseOffBody)
        locationPermissionLauncher.launch(
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            NetBridgeWearTheme {
                WorkoutScreen()
            }
        }
    }

    @Composable
    private fun WorkoutScreen() {
        val live by WorkoutService.state.collectAsState()
        var selectedMode by remember { mutableStateOf(WorkoutMode.WALK) }
        var choosingMode by remember { mutableStateOf(false) }
        var confirmingCancel by remember { mutableStateOf(false) }
        var gpsEnabled by remember { mutableStateOf(false) }
        var fieldTest by remember { mutableStateOf(false) }
        var autoPauseOffBody by remember { mutableStateOf(false) }
        var summary by remember { mutableStateOf(TodayActivitySummary()) }
        var observedElevation by remember { mutableStateOf<Double?>(null) }

        val healthRevision by com.gw7.netbridge.health.background.HealthBackground.consentRevision.collectAsState()
        val offBodySupported = remember { getSystemService(android.hardware.SensorManager::class.java)
            ?.getDefaultSensor(android.hardware.Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT) != null }
        LaunchedEffect(live.phase, healthRevision) {
            if (live.phase == WorkoutPhase.IDLE || live.phase == WorkoutPhase.ERROR || live.phase == WorkoutPhase.FINISHED) {
                confirmingCancel = false
            }
            observedElevation = null
            if (live.phase == WorkoutPhase.IDLE || live.phase == WorkoutPhase.FINISHED) {
                summary = DailyActivityTracker.todaySummary(this@WorkoutActivity)
                observedElevation = com.gw7.netbridge.health.background.HealthRecordStore(this@WorkoutActivity).observedElevationGainToday()
            }
        }

        when (live.phase) {
            WorkoutPhase.IDLE, WorkoutPhase.ERROR -> {
                BackHandler(enabled = choosingMode) { choosingMode = false }
                key(choosingMode) {
                    val spec = rememberTransformationSpec()
                    WatchExpressivePage(
                        edgeButton = {
                            if (choosingMode) {
                                WatchEdgeAction(
                                    onClick = { choosingMode = false },
                                    buttonSize = EdgeButtonSize.Small,
                                    colors = ButtonDefaults.filledTonalButtonColors()
                                ) {
                                    Text(
                                        getString(R.string.wear_health_back),
                                        style = MaterialTheme.typography.button,
                                        color = LocalContentColor.current,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            } else {
                                WatchEdgeAction(
                                    onClick = {
                                        val consentForThisWorkout = autoPauseOffBody
                                        autoPauseOffBody = false
                                        startWithOptionalLocation(selectedMode, gpsEnabled && selectedMode.allowsRoute, consentForThisWorkout, fieldTest)
                                        fieldTest = false
                                        gpsEnabled = false
                                    },
                                    buttonSize = EdgeButtonSize.Medium
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        WatchIcon(WatchGlyph.Play, tint = M3Theme.colorScheme.onPrimary, modifier = Modifier.size(18.dp))
                                        Text(
                                            getString(R.string.wear_workout_start_mode, selectedMode.title()),
                                            style = MaterialTheme.typography.button,
                                            color = M3Theme.colorScheme.onPrimary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    ) {
                        if (choosingMode) {
                            item { WatchHeading(getString(R.string.wear_choose_workout), pageTitle = true) }
                            WorkoutMode.entries.forEach { mode ->
                                item {
                                    WatchAction(
                                        label = mode.title(),
                                        glyph = mode.glyph(),
                                        primary = selectedMode == mode,
                                        modifier = Modifier.transformedHeight(this, spec),
                                        transformation = SurfaceTransformation(spec)
                                    ) {
                                        selectedMode = mode
                                        fieldTest = false
                                        if (!mode.allowsRoute) gpsEnabled = false
                                        choosingMode = false
                                    }
                                }
                            }
                        } else {
                            item { WatchHeading(getString(R.string.wear_workout_title), pageTitle = true) }
                            item {
                                WatchAction(
                                    label = selectedMode.title(),
                                    detail = getString(R.string.wear_choose_workout),
                                    glyph = selectedMode.glyph(),
                                    modifier = Modifier.transformedHeight(this, spec),
                                    transformation = SurfaceTransformation(spec)
                                ) {
                                    choosingMode = true
                                }
                            }
                            if (fieldGpsDenied) item { WatchDetail(getString(R.string.workout_trial_permission), centered = true) }
                            if (live.statusMessage.isNotBlank()) item { WatchDetail(live.statusMessage, centered = true) }
                            if (selectedMode.allowsRoute) item {
                                WatchSwitch(
                                    label = getString(R.string.wear_workout_gps_route),
                                    checked = gpsEnabled,
                                    detail = if (gpsEnabled) getString(R.string.wear_workout_gps_track) else getString(R.string.wear_workout_gps_off),
                                    modifier = Modifier.transformedHeight(this, spec),
                                    transformation = SurfaceTransformation(spec)
                                ) { gpsEnabled = it; if (!it) fieldTest = false }
                            }
                            if (gpsEnabled && selectedMode == WorkoutMode.RUN) item {
                                WatchSwitch(
                                    label = getString(R.string.wear_workout_cooper),
                                    checked = fieldTest,
                                    detail = getString(R.string.wear_workout_cooper_hint),
                                    modifier = Modifier.transformedHeight(this, spec),
                                    transformation = SurfaceTransformation(spec)
                                ) { fieldTest = it }
                            }
                            if (offBodySupported) {
                                item {
                                    WatchSwitch(
                                        label = getString(R.string.wear_workout_off_body_pause),
                                        checked = autoPauseOffBody,
                                        detail = getString(R.string.wear_workout_off_body_hint),
                                        modifier = Modifier.transformedHeight(this, spec),
                                        transformation = SurfaceTransformation(spec)
                                    ) { autoPauseOffBody = it }
                                }
                            }
                            item { WatchDetail(getString(R.string.wear_workout_today, summary.activeMinutes, summary.workoutsCount), centered = true) }
                            observedElevation?.let { gain -> item { WatchDetail(getString(R.string.wear_workout_elevation_observed, gain.roundToInt()), centered = true) } }
                        }
                    }
                }
            }

            WorkoutPhase.PREPARING, WorkoutPhase.ACTIVE, WorkoutPhase.PAUSED -> {
                val sec = live.activeDurationMs / 1000L
                val clock = "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)
                val kmText = getString(R.string.wear_workout_km, live.distanceMeters / 1000.0)
                val paceText = live.paceSecPerKm?.let { p -> getString(R.string.wear_workout_pace, p / 60, p % 60) }
                    ?: getString(R.string.wear_workout_pace_missing)
                val hrText = live.currentHrBpm?.let { getString(R.string.wear_workout_hr, it) }
                    ?: getString(R.string.wear_workout_hr_missing)
                val zoneColor = zoneAccent(live.currentHrZone)

                BackHandler(enabled = confirmingCancel) { confirmingCancel = false }
                if (confirmingCancel) {
                    val spec = rememberTransformationSpec()
                    WatchExpressivePage(
                        edgeButton = {
                            WatchEdgeAction(
                                onClick = { confirmingCancel = false },
                                buttonSize = EdgeButtonSize.Medium
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    WatchIcon(WatchGlyph.Back, tint = M3Theme.colorScheme.onPrimary, modifier = Modifier.size(18.dp))
                                    Text(
                                        getString(R.string.wear_health_back),
                                        style = MaterialTheme.typography.button,
                                        color = M3Theme.colorScheme.onPrimary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    ) {
                        item { WatchHeading(getString(R.string.wear_workout_discard), pageTitle = true) }
                        item {
                            WatchAction(
                                label = getString(R.string.wear_workout_discard),
                                glyph = WatchGlyph.Delete,
                                modifier = Modifier.transformedHeight(this, spec),
                                transformation = SurfaceTransformation(spec)
                            ) {
                                confirmingCancel = false
                                WorkoutService.sendAction(this@WorkoutActivity, WorkoutService.ACTION_CANCEL)
                            }
                        }
                    }
                    return
                }
                val spec = rememberTransformationSpec()
                WatchExpressivePage {
                    item { WatchHeading(live.mode.title(), pageTitle = true) }
                    item {
                        val goal = live.trialElapsedMs?.takeIf { live.cooperTest && !live.trialInterrupted }
                        WatchArcValue(
                            value = clock,
                            caption = when (live.phase) {
                                WorkoutPhase.PREPARING -> getString(R.string.wear_workout_preparing)
                                WorkoutPhase.PAUSED -> getString(R.string.wear_workout_paused)
                                else -> getString(R.string.wear_workout_elapsed)
                            },
                            fraction = goal?.let { it / 720_000f }
                        )
                    }
                    if (live.statusMessage.isNotBlank()) item { WatchDetail(live.statusMessage, centered = true) }
                    if (live.offBodyWarning) item { WatchDetail(getString(R.string.wear_workout_off_body), centered = true) }
                    item {
                        val pauseInteraction = remember { MutableInteractionSource() }
                        val finishInteraction = remember { MutableInteractionSource() }
                        val groupPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        WatchButtonGroup(
                            modifier = Modifier.transformedHeight(this, spec),
                            transformation = SurfaceTransformation(spec)
                        ) {
                            if (live.phase != WorkoutPhase.PREPARING) {
                                if (live.phase == WorkoutPhase.PAUSED) {
                                    WatchAction(
                                        label = getString(R.string.wear_workout_resume),
                                        glyph = WatchGlyph.Play,
                                        primary = true,
                                        contentPadding = groupPadding,
                                        iconSize = 18.dp,
                                        modifier = Modifier.weight(1f).animateWidth(pauseInteraction),
                                        interactionSource = pauseInteraction
                                    ) {
                                        WorkoutService.sendAction(this@WorkoutActivity, WorkoutService.ACTION_RESUME)
                                    }
                                } else {
                                    WatchAction(
                                        label = getString(R.string.wear_workout_pause),
                                        glyph = WatchGlyph.Pause,
                                        primary = true,
                                        contentPadding = groupPadding,
                                        iconSize = 18.dp,
                                        modifier = Modifier.weight(1f).animateWidth(pauseInteraction),
                                        interactionSource = pauseInteraction
                                    ) {
                                        WorkoutService.sendAction(this@WorkoutActivity, WorkoutService.ACTION_PAUSE)
                                    }
                                }
                            }
                            WatchAction(
                                label = getString(R.string.wear_workout_finish_save),
                                glyph = WatchGlyph.Check,
                                contentPadding = groupPadding,
                                iconSize = 18.dp,
                                modifier = Modifier.weight(1f).animateWidth(finishInteraction),
                                interactionSource = finishInteraction
                            ) {
                                WorkoutService.sendAction(this@WorkoutActivity, WorkoutService.ACTION_FINISH)
                            }
                        }
                    }
                    if (live.cooperTest) item {
                        val trial = live.trialElapsedMs
                        val note = when {
                            live.trialInterrupted -> getString(R.string.workout_trial_interrupted)
                            trial == null -> getString(R.string.workout_trial_waiting)
                            trial >= 720_000L -> getString(R.string.workout_trial_observed)
                            else -> getString(R.string.workout_trial_clock, trial / 60_000, (trial / 1000) % 60)
                        }
                        WatchDetail(note, centered = true)
                    }
                    item { WatchDetail("$kmText · $paceText", centered = true) }
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color(0xFF16181C))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(getString(R.string.wear_workout_heart_rate), style = MaterialTheme.typography.caption2, color = MaterialTheme.colors.onSurfaceVariant)
                                Text(
                                    hrText,
                                    style = MaterialTheme.typography.title3.copy(fontFeatureSettings = "tnum"),
                                    color = zoneColor,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(zoneColor.copy(alpha = 0.18f))
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = live.currentHrZone?.let { "Z$it" } ?: "Z-",
                                    style = MaterialTheme.typography.caption1,
                                    fontWeight = FontWeight.Bold,
                                    color = zoneColor
                                )
                            }
                        }
                    }
                    item {
                        WatchPanel(
                            modifier = Modifier.transformedHeight(this, spec),
                            transformation = SurfaceTransformation(spec)
                        ) {
                            Text(
                                text = getString(R.string.wear_workout_elevation_steps, live.elevationGainMeters.roundToInt(), live.steps),
                                style = MaterialTheme.typography.caption1.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colors.onSurfaceVariant
                            )
                            live.cadenceSpm?.let { WatchDetail(getString(R.string.wear_workout_cadence, it)) }
                            if (live.gpsEnabled) {
                                Text(
                                    text = getString(R.string.wear_workout_gps_points, live.gpsPointsCount),
                                    style = MaterialTheme.typography.caption2.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colors.onSurfaceVariant
                                )
                            }
                        }
                    }
                    item {
                        WatchAction(
                            label = getString(R.string.wear_workout_cancel),
                            glyph = WatchGlyph.Stop,
                            modifier = Modifier.transformedHeight(this, spec),
                            transformation = SurfaceTransformation(spec)
                        ) { confirmingCancel = true }
                    }
                }
            }

            WorkoutPhase.FINISHED -> {
                val sec = live.activeDurationMs / 1000L
                val clock = "%d:%02d".format(sec / 60, sec % 60)
                val km = getString(R.string.wear_workout_km, live.distanceMeters / 1000.0)
                val spec = rememberTransformationSpec()
                WatchExpressivePage(
                    edgeButton = {
                        WatchEdgeAction(
                            onClick = {
                                WorkoutService.resetToIdle()
                                finish()
                            },
                            buttonSize = EdgeButtonSize.Medium
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                WatchIcon(WatchGlyph.Check, tint = M3Theme.colorScheme.onPrimary, modifier = Modifier.size(18.dp))
                                Text(
                                    getString(R.string.wear_workout_done),
                                    style = MaterialTheme.typography.button,
                                    color = M3Theme.colorScheme.onPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                ) {
                    item { WatchHeading(getString(R.string.wear_workout_saved_mode, live.mode.title()), pageTitle = true) }
                    item {
                        WatchPanel(
                            modifier = Modifier.transformedHeight(this, spec),
                            transformation = SurfaceTransformation(spec)
                        ) {
                            Text(getString(R.string.wear_workout_duration, clock), style = MaterialTheme.typography.body2, color = Color.White)
                            Text(getString(R.string.wear_workout_distance, km), style = MaterialTheme.typography.body2, color = MaterialTheme.colors.primary)
                            live.avgHrBpm?.let {
                                Text(
                                    getString(
                                        R.string.wear_workout_avg_hr,
                                        getString(R.string.wear_workout_hr, it),
                                        live.maxHrBpm ?: it
                                    ),
                                    style = MaterialTheme.typography.caption1,
                                    color = MaterialTheme.colors.onSurfaceVariant
                                )
                            }
                            Text(getString(R.string.wear_workout_elevation, live.elevationGainMeters.roundToInt()), style = MaterialTheme.typography.caption1, color = MaterialTheme.colors.onSurfaceVariant)
                            if (live.splits.isNotEmpty()) {
                                Text(getString(R.string.wear_workout_splits, live.splits.size), style = MaterialTheme.typography.caption2, color = MaterialTheme.colors.onSurfaceVariant)
                            }
                        }
                    }
                    item {
                        WatchDetail(
                            getString(R.string.wear_workout_fitness_only),
                            centered = true
                        )
                    }
                }
            }
        }
    }

    private fun WorkoutMode.title(): String = getString(
        when (this) {
            WorkoutMode.WALK -> R.string.wear_workout_walk
            WorkoutMode.RUN -> R.string.wear_workout_run
            WorkoutMode.CYCLE -> R.string.wear_workout_cycle
            WorkoutMode.INDOOR_RUN -> R.string.wear_workout_treadmill
            WorkoutMode.STRENGTH -> R.string.wear_workout_strength
            WorkoutMode.FREE -> R.string.wear_workout_free
        }
    )

    private fun WorkoutMode.glyph(): WatchGlyph = when (this) {
        WorkoutMode.WALK -> WatchGlyph.Walk
        WorkoutMode.RUN, WorkoutMode.INDOOR_RUN -> WatchGlyph.Run
        WorkoutMode.CYCLE -> WatchGlyph.Cycle
        WorkoutMode.STRENGTH -> WatchGlyph.Strength
        WorkoutMode.FREE -> WatchGlyph.Workout
    }

    private fun zoneAccent(zone: Int?): Color = when (zone) {
        1 -> Color(0xFF8DB9FF)
        2 -> Color(0xFF38D9A9)
        3 -> Color(0xFFFFD166)
        4 -> Color(0xFFFF9F43)
        5 -> Color(0xFFFF5C7A)
        else -> Color(0xFFADBDC8)
    }
}
