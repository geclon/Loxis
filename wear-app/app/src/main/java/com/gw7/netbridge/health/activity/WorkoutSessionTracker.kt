package com.gw7.netbridge.health.activity

import androidx.health.services.client.data.ExerciseType
import androidx.health.services.client.data.HeartRateAccuracy
import com.gw7.netbridge.health.sensors.RollingStepCadence
import com.gw7.netbridge.health.sensors.WristContactWarning
import com.gw7.netbridge.health.sync.HealthRecord
import com.gw7.netbridge.health.sync.HealthWire
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.UUID
import kotlin.math.roundToInt

enum class WorkoutMode(val code: Int, val label: String, val exerciseType: ExerciseType) {
    WALK(0, "Walk", ExerciseType.WALKING),
    RUN(1, "Run", ExerciseType.RUNNING),
    CYCLE(2, "Cycle", ExerciseType.BIKING),
    INDOOR_RUN(3, "Treadmill", ExerciseType.RUNNING_TREADMILL),
    STRENGTH(4, "Strength", ExerciseType.STRENGTH_TRAINING),
    FREE(5, "Free workout", ExerciseType.WORKOUT);

    val allowsRoute: Boolean get() = this != INDOOR_RUN && this != STRENGTH

    companion object {
        fun fromCode(code: Int): WorkoutMode? = entries.firstOrNull { it.code == code }
    }
}

enum class WorkoutPhase { IDLE, PREPARING, ACTIVE, PAUSED, FINISHED, ERROR }

data class RoutePoint(
    val lat: Double,
    val lon: Double,
    val altM: Double?,
    val elapsedSec: Int,
    val hrBpm: Int?,
    val fixWallMs: Long? = null,
    val horizontalM: Double? = null,
    val verticalM: Double? = null,
    val segment: Long = 1
)

data class WorkoutSplit(
    val km: Int,
    val durationSec: Int,
    val avgHrBpm: Int?,
    val elevationDeltaM: Double
)

data class WorkoutLiveState(
    val mode: WorkoutMode = WorkoutMode.WALK,
    val phase: WorkoutPhase = WorkoutPhase.IDLE,
    val gpsEnabled: Boolean = true,
    val activeDurationMs: Long = 0L,
    val distanceMeters: Double = 0.0,
    val paceSecPerKm: Int? = null,
    val speedKmh: Double? = null,
    val currentHrBpm: Int? = null,
    val currentHrZone: Int? = null,
    val avgHrBpm: Int? = null,
    val maxHrBpm: Int? = null,
    val elevationGainMeters: Double = 0.0,
    val caloriesKcal: Double = 0.0,
    val steps: Int = 0,
    val zoneSeconds: LongArray = LongArray(5),
    val splits: List<WorkoutSplit> = emptyList(),
    val gpsPointsCount: Int = 0,
    val statusMessage: String = "",
    val savedRecordId: String? = null,
    val cadenceSpm: Int? = null,
    val cooperTest: Boolean = false,
    val trialElapsedMs: Long? = null,
    val trialInterrupted: Boolean = false,
    val offBodyWarning: Boolean = false
)

/**
 * Pure workout state & metrics engine. Computes active/paused duration, HR zones,
 * pace/speed, per-km splits, elevation gain, downsampled GPS route, and builds a
 * wire-validated `workoutSessionV1` [HealthRecord].
 */
internal class WorkoutMetricsEngine(
    val mode: WorkoutMode,
    private val userAge: Int? = null,
    private val startWallMs: Long = System.currentTimeMillis(),
    private val cooperTest: Boolean = false
) {
    private val maxHr: Double = (220 - (userAge?.takeIf { it in 10..100 } ?: 30)).toDouble()
    private var activeMs: Long = 0L
    private var runningSegmentStartMs: Long? = null
    private var paused: Boolean = false
    private var started: Boolean = false
    private var segment = 0L
    private var segmentElapsedMs: Long? = null
    fun activeSegment(): Long? = segment.takeIf { started && !paused }
    fun acceptsLocationAt(elapsedMs: Long): Boolean = activeSegment() != null &&
        (segmentElapsedMs?.let { elapsedMs >= it } ?: false)
    private val cadence = RollingStepCadence()
    private val wrist = WristContactWarning()

    fun beginCadence(elapsedMs: Long) { segmentElapsedMs = elapsedMs; cadence.reset(elapsedMs) }
    fun clearCadence() { cadence.reset() }
    fun onStepEvent(counter: Boolean, elapsedMs: Long, count: Int) {
        if (started && !paused && mode != WorkoutMode.CYCLE) cadence.accept(counter, elapsedMs, count)
    }
    fun onWristChange(onBody: Boolean?, elapsedMs: Long) { wrist.accept(onBody, elapsedMs) }
    fun offBodyWarning(elapsedMs: Long): Boolean = wrist.active(elapsedMs)

    private var distanceM: Double = 0.0
    private var lastDistanceTotalM: Double = 0.0
    private var distanceFromProvider = false
    fun useProviderDistance() { distanceFromProvider = true }
    private var elevationGainM: Double = 0.0
    private var calories: Double = 0.0
    private var lastCaloriesTotal = 0.0
    private var totalSteps: Int = 0
    private var lastStepsTotal: Int = 0
    private var sweatLossMl: Double? = null

    private var hrSum: Long = 0L
    private var hrCount: Int = 0
    private var maxHrObserved: Int? = null
    private var currentHr: Int? = null
    private var routeHrElapsedMs: Long? = null
    private var lastHrSampleMs: Long? = null
    private val zoneMs = LongArray(5)
    private var hrWatermark: Long? = null
    private var providerHrAvailable = true // Some providers do not report availability.
    private var trialStartIndex: Int? = null
    private var trialStartElapsed: Long? = null
    private var trialLastElapsed: Long? = null
    private var trialEndIndex: Int? = null
    private var trialHrCoverageMs = 0L
    private var trialInterrupted = false
    private fun zoneSeconds() = LongArray(5) { zoneMs[it] / 1000L }

    private var nextSplitKm: Int = 1
    private var splitStartActiveSec: Int = 0
    private var splitStartElevationM: Double = 0.0
    private var splitHrSum: Long = 0L
    private var splitHrCount: Int = 0
    private val splits = mutableListOf<WorkoutSplit>()

    private val rawRoute = mutableListOf<RoutePoint>()

    fun start(nowMs: Long = startWallMs) {
        if (started) return
        started = true
        segment++
        paused = false
        runningSegmentStartMs = nowMs
    }

    fun pause(nowMs: Long) {
        if (!started || paused) return
        runningSegmentStartMs?.let { segStart ->
            if (nowMs > segStart) activeMs += (nowMs - segStart)
        }
        runningSegmentStartMs = null
        if (trialStartIndex != null && trialEndIndex == null) trialInterrupted = true
        segmentElapsedMs = null // Queued provider updates cannot borrow a pre-pause clock anchor.
        lastHrSampleMs = null
        currentHr = null
        routeHrElapsedMs = null
        paused = true
        clearCadence()
    }

    fun resume(nowMs: Long) {
        if (!started || !paused) return
        segment++
        paused = false
        runningSegmentStartMs = nowMs
        lastHrSampleMs = null
    }

    fun currentActiveMs(nowMs: Long): Long {
        val live = if (!paused) runningSegmentStartMs?.let { maxOf(0L, nowMs - it) } ?: 0L else 0L
        return activeMs + live
    }

    fun clearRouteHeartRate(measuredElapsedMs: Long? = null) {
        if (measuredElapsedMs != null) {
            if (hrWatermark?.let { measuredElapsedMs < it } == true) return
            hrWatermark = measuredElapsedMs
        }
        routeHrElapsedMs = null
        currentHr = null
        lastHrSampleMs = null
    }

    fun onProviderHrAvailability(available: Boolean, receivedElapsedMs: Long) {
        if (!available) clearRouteHeartRate(receivedElapsedMs)
        if (available && !providerHrAvailable) hrWatermark = maxOf(hrWatermark ?: 0, receivedElapsedMs - 1)
        providerHrAvailable = available
    }

    fun onProviderHeartRate(bpm: Double, status: HeartRateAccuracy.SensorStatus?, measuredElapsedMs: Long) {
        if (!providerHrAvailable || !acceptsLocationAt(measuredElapsedMs)) return
        if (!bpm.isFinite() || bpm !in 30.0..240.0 || (status != null &&
                status != HeartRateAccuracy.SensorStatus.ACCURACY_LOW &&
                status != HeartRateAccuracy.SensorStatus.ACCURACY_MEDIUM &&
                status != HeartRateAccuracy.SensorStatus.ACCURACY_HIGH)) {
            clearRouteHeartRate(measuredElapsedMs)
            return
        }
        onHeartRate(bpm.roundToInt(), measuredElapsedMs)
    }

    fun onHeartRate(bpm: Int, measuredElapsedMs: Long) {
        if (!started || paused || !acceptsLocationAt(measuredElapsedMs)) return
        if (bpm !in 30..240) { clearRouteHeartRate(measuredElapsedMs); return }
        if (hrWatermark?.let { measuredElapsedMs <= it } == true) return
        hrWatermark = measuredElapsedMs
        currentHr = bpm
        routeHrElapsedMs = measuredElapsedMs
        hrSum += bpm
        hrCount += 1
        maxHrObserved = maxOf(maxHrObserved ?: bpm, bpm)
        splitHrSum += bpm
        splitHrCount += 1

        val prev = lastHrSampleMs
        lastHrSampleMs = measuredElapsedMs
        // A single point represents no duration. Never bridge a loss, pause or stale gap.
        if (prev != null) {
            val dt = measuredElapsedMs - prev
            if (dt in 1L..15_000L) {
                zoneMs[zoneForHr(bpm) - 1] += dt
                trialStartElapsed?.let { start ->
                    val overlap = minOf(measuredElapsedMs, start + 720_000L) - maxOf(prev, start)
                    if (overlap > 0L) trialHrCoverageMs += overlap
                }
            }
        }
    }

    fun zoneForHr(bpm: Int): Int {
        val ratio = bpm / maxHr
        return when {
            ratio < 0.60 -> 1
            ratio < 0.70 -> 2
            ratio < 0.80 -> 3
            ratio < 0.90 -> 4
            else -> 5
        }
    }

    // Provider cumulative values need a separate high-water cursor per metric.
    // A paused update advances the cursor, never the recorded active aggregate.
    fun onDistanceTotal(totalMeters: Double, nowMs: Long, providerActive: Boolean = true) {
        if (!started || !totalMeters.isFinite() || totalMeters < 0.0) return
        val clamped = maxOf(lastDistanceTotalM, totalMeters)
        val delta = clamped-lastDistanceTotalM
        lastDistanceTotalM = clamped
        // Provider distance is authoritative; a fallback GPS session never switches
        // sources after accumulating distance (splits would no longer match).
        if (!distanceFromProvider && distanceM > 0.0) return
        distanceFromProvider = true
        if (!paused && providerActive && delta > 0.0) {
            distanceM += delta
            checkSplits(nowMs)
        }
    }

    fun onDistanceDelta(deltaMeters: Double, nowMs: Long) {
        if (!started || !deltaMeters.isFinite() || deltaMeters <= 0.0 || paused || distanceFromProvider) return
        distanceM += deltaMeters
        checkSplits(nowMs)
    }

    fun onStepsTotal(steps: Int, providerActive: Boolean = true) {
        if (!started || steps < 0) return
        val clamped = maxOf(lastStepsTotal, steps)
        val delta = clamped-lastStepsTotal
        lastStepsTotal = clamped
        if (!paused && providerActive) totalSteps += delta
    }

    fun onCaloriesTotal(kcal: Double, providerActive: Boolean = true) {
        if (!started || !kcal.isFinite() || kcal < 0.0) return
        val clamped = maxOf(lastCaloriesTotal, kcal)
        val delta = clamped-lastCaloriesTotal
        lastCaloriesTotal = clamped
        if (!paused && providerActive) calories += delta
    }

    fun onElevationGain(deltaMeters: Double) {
        if (!deltaMeters.isFinite() || deltaMeters <= 0.0 || paused) return
        elevationGainM += deltaMeters
    }

    fun onSweatLoss(ml: Double) {
        if (ml.isFinite() && ml >= 0.0) sweatLossMl = ml
    }

    fun onLocation(lat: Double, lon: Double, altM: Double?, nowMs: Long,
                   fixWallMs: Long? = null, fixElapsedMs: Long? = null,
                   horizontalM: Double? = null, verticalM: Double? = null) {
        if (!started || !mode.allowsRoute || (fixElapsedMs != null && !acceptsLocationAt(fixElapsedMs)) || paused || !lat.isFinite() || !lon.isFinite()) return
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return
        val elapsedSec = (currentActiveMs(nowMs) / 1000L).toInt().coerceAtLeast(0)
        rawRoute.add(
            RoutePoint(
                lat = lat,
                lon = lon,
                altM = altM?.takeIf { it.isFinite() },
                elapsedSec = elapsedSec,
                hrBpm = currentHr?.takeIf { fixElapsedMs != null && routeHrElapsedMs?.let { t -> fixElapsedMs - t in 0L..5_000L } == true },
                fixWallMs = fixWallMs?.takeIf { it >= startWallMs && it <= nowMs },
                horizontalM = horizontalM?.takeIf { it.isFinite() && it >= 0 },
                verticalM = verticalM?.takeIf { it.isFinite() && it >= 0 },
                segment = segment
            )
        )
        if (cooperTest && mode == WorkoutMode.RUN && !trialInterrupted && trialEndIndex == null) {
            val p = rawRoute.last()
            val qualifiedGps = fixElapsedMs != null && p.fixWallMs != null && p.horizontalM?.let { it in 0.0..20.0 } == true
            val start = trialStartElapsed
            if (start == null && qualifiedGps && p.hrBpm != null) {
                trialStartIndex = rawRoute.lastIndex
                trialStartElapsed = fixElapsedMs
                trialLastElapsed = fixElapsedMs
            } else if (start != null) {
                // Retain invalidity even when the offending raw fix is removed by wire downsampling.
                if (!qualifiedGps || fixElapsedMs == null || fixElapsedMs - (trialLastElapsed ?: start) !in 1L..12_000L) {
                    trialInterrupted = true
                } else {
                    val wallDt = p.fixWallMs!! - rawRoute[trialStartIndex!!].fixWallMs!!
                    val dt = fixElapsedMs - start
                    if (kotlin.math.abs(wallDt - dt) > 1_000L) trialInterrupted = true
                    else if (dt >= 720_000L && wallDt >= 720_000L) trialEndIndex = rawRoute.lastIndex
                    trialLastElapsed = fixElapsedMs
                }
            }
        }
    }

    private fun checkSplits(nowMs: Long) {
        val activeSec = (currentActiveMs(nowMs) / 1000L).toInt()
        while (distanceM >= nextSplitKm * 1000.0) {
            val splitDur = (activeSec - splitStartActiveSec).coerceAtLeast(1)
            val avgSplitHr = if (splitHrCount > 0) (splitHrSum.toDouble() / splitHrCount).roundToInt() else null
            val elevDelta = (elevationGainM - splitStartElevationM).coerceAtLeast(0.0)
            splits.add(
                WorkoutSplit(
                    km = nextSplitKm,
                    durationSec = splitDur,
                    avgHrBpm = avgSplitHr,
                    elevationDeltaM = elevDelta
                )
            )
            splitStartActiveSec = activeSec
            splitStartElevationM = elevationGainM
            splitHrSum = 0L
            splitHrCount = 0
            nextSplitKm += 1
        }
    }

    fun downsampledRoute(maxPoints: Int = MAX_ROUTE_POINTS): List<RoutePoint> {
        if (rawRoute.size <= maxPoints) return rawRoute.toList()
        if (trialStartIndex == null) {
            val step = (rawRoute.size - 1).toDouble() / (maxPoints - 1).toDouble()
            return List(maxPoints) { rawRoute[(it * step).roundToInt()] }
        }
        // Retain the observed start and bracketing finish fixes of a dedicated trial.
        val pinned = sortedSetOf(0, rawRoute.lastIndex)
        trialStartIndex?.let { pinned.add(it) }
        trialEndIndex?.let { if (it > 0) pinned.add(it - 1); pinned.add(it) }
        val beginIdx = trialStartIndex
        val endIdx = trialEndIndex
        if (beginIdx != null && endIdx != null) {
            var anchor: Int = beginIdx
            for (i in (beginIdx + 1)..endIdx) {
                val gap = (rawRoute[i].fixWallMs ?: continue) - (rawRoute[anchor].fixWallMs ?: continue)
                if (gap > 10_000L && i - 1 > anchor) { anchor = i - 1; pinned.add(anchor) }
            }
        }
        if (pinned.size > maxPoints) {
            val step = (rawRoute.size - 1).toDouble() / (maxPoints - 1).toDouble()
            return List(maxPoints) { rawRoute[(it * step).roundToInt()] }
        }
        val remaining = maxPoints - pinned.size
        if (remaining > 0) {
            val step = (rawRoute.size - 1).toDouble() / (remaining + 1).toDouble()
            for (i in 1..remaining) pinned.add((i * step).roundToInt())
        }
        return pinned.map { rawRoute[it] }
    }

    fun snapshot(nowMs: Long, gpsEnabled: Boolean, phase: WorkoutPhase, statusMessage: String = "", elapsedMs: Long? = null): WorkoutLiveState {
        val curActiveMs = currentActiveMs(nowMs)
        val activeSec = curActiveMs / 1000.0
        val paceSec = if (distanceM >= 20.0 && activeSec > 0.0) {
            (activeSec / (distanceM / 1000.0)).roundToInt().coerceIn(60, 3600)
        } else null
        val speedKmh = if (activeSec > 0.0 && distanceM > 0.0) {
            (distanceM / 1000.0) / (activeSec / 3600.0)
        } else null
        val avgHr = if (hrCount > 0) (hrSum.toDouble() / hrCount).roundToInt() else null
        val liveHr = currentHr?.takeIf { elapsedMs == null ||
            routeHrElapsedMs?.let { elapsedMs - it in 0L..15_000L } == true }
        return WorkoutLiveState(
            mode = mode,
            phase = phase,
            gpsEnabled = gpsEnabled,
            activeDurationMs = curActiveMs,
            distanceMeters = distanceM,
            paceSecPerKm = paceSec,
            speedKmh = speedKmh,
            currentHrBpm = liveHr,
            currentHrZone = liveHr?.let(::zoneForHr),
            avgHrBpm = avgHr,
            maxHrBpm = maxHrObserved,
            elevationGainMeters = elevationGainM,
            caloriesKcal = calories,
            steps = totalSteps,
            zoneSeconds = zoneSeconds(),
            cooperTest = cooperTest && mode == WorkoutMode.RUN,
            trialElapsedMs = trialStartElapsed?.let { start -> ((trialLastElapsed ?: start) - start).coerceIn(0, 720_000) },
            trialInterrupted = trialInterrupted,
            splits = splits.toList(),
            gpsPointsCount = rawRoute.size,
            statusMessage = statusMessage,
            cadenceSpm = if (phase == WorkoutPhase.ACTIVE && !paused && mode != WorkoutMode.CYCLE) elapsedMs?.let(cadence::stepsPerMinute) else null,
            offBodyWarning = (phase == WorkoutPhase.ACTIVE || phase == WorkoutPhase.PAUSED) && elapsedMs?.let(wrist::active) == true
        )
    }

    fun buildRecord(endWallMs: Long, quality: String = "measured"): HealthRecord {
        if (!paused) pause(endWallMs)
        val finalEndMs = maxOf(endWallMs, startWallMs + 1_000L)
        val totalWallMs = (finalEndMs - startWallMs).coerceAtLeast(1_000L)
        val finalActiveMs = activeMs.coerceIn(1_000L, totalWallMs)
        val durationSec = (finalActiveMs / 1000.0).coerceIn(1.0, 86_400.0)
        val avgHr = if (hrCount > 0) (hrSum.toDouble() / hrCount).roundToInt().toDouble() else null

        var route = downsampledRoute(MAX_ROUTE_POINTS)
        var payloadB64 = encodePayloadBase64(route)
        while (Base64.getDecoder().decode(payloadB64).size > MAX_PAYLOAD_BYTES && route.size > 10) {
            route = downsampledRoute((route.size * 3) / 4)
            payloadB64 = encodePayloadBase64(route)
        }

        val values = linkedMapOf<String, Double>(
            "workoutType" to mode.code.toDouble(),
            "durationSec" to durationSec,
            "activeDurationMs" to finalActiveMs.toDouble(),
            "distanceMeters" to distanceM.coerceIn(0.0, 500_000.0),
            "elevationGainMeters" to elevationGainM.coerceIn(0.0, 20_000.0),
            "caloriesKcal" to calories.coerceIn(0.0, 20_000.0),
            "steps" to totalSteps.toDouble().coerceIn(0.0, 500_000.0),
            "gpsPoints" to route.size.toDouble()
        )
        avgHr?.let { values["avgHrBpm"] = it.coerceIn(30.0, 240.0) }
        maxHrObserved?.let { values["maxHrBpm"] = it.toDouble().coerceIn(30.0, 240.0) }
        sweatLossMl?.let { values["sweatLossMl"] = it.coerceIn(0.0, 20_000.0) }
        for (i in 0 until 5) {
            values["zone${i + 1}Sec"] = (zoneMs[i] / 1000.0).coerceIn(0.0, 86_400.0)
        }

        val record = HealthRecord(
            id = UUID.randomUUID().toString(),
            kind = HealthWire.WORKOUT_SESSION_V1,
            startMs = startWallMs,
            endMs = finalEndMs,
            values = values,
            source = "wear",
            quality = quality,
            payloadBase64 = payloadB64
        )
        HealthWire.validate(record)
        return record
    }

    private fun encodePayloadBase64(route: List<RoutePoint>): String {
        val splitsArr = JSONArray()
        for (s in splits) {
            splitsArr.put(
                JSONObject()
                    .put("km", s.km)
                    .put("durationSec", s.durationSec)
                    .apply { s.avgHrBpm?.let { put("avgHrBpm", it) } }
                    .put("elevationDeltaM", (s.elevationDeltaM * 10.0).roundToInt() / 10.0)
            )
        }
        val routeArr = JSONArray()
        val fixes = JSONArray()
        for (p in route) {
            val pt = JSONArray()
                .put((p.lat * 1_000_000.0).roundToInt() / 1_000_000.0)
                .put((p.lon * 1_000_000.0).roundToInt() / 1_000_000.0)
                .put(p.altM?.let { (it * 10.0).roundToInt() / 10.0 } ?: JSONObject.NULL)
                .put(p.elapsedSec)
                .put(p.hrBpm ?: JSONObject.NULL)
            routeArr.put(pt)
            fixes.put(JSONArray().put(p.fixWallMs ?: JSONObject.NULL)
                .put(p.horizontalM ?: JSONObject.NULL).put(p.verticalM ?: JSONObject.NULL).put(p.segment))
        }
        val root = JSONObject()
            .put("v", 1)
            .put("mode", mode.code)
            .put("splits", splitsArr)
            .put("route", routeArr)
            .put("routeFix", fixes)
        if (cooperTest && mode == WorkoutMode.RUN && !trialInterrupted && trialEndIndex != null && trialHrCoverageMs >= 576_000L) root.put("fieldTest", "cooper12")
        val bytes = root.toString().toByteArray(Charsets.UTF_8)
        return Base64.getEncoder().encodeToString(bytes)
    }

    companion object {
        internal const val MAX_ROUTE_POINTS = 300
        internal const val MAX_PAYLOAD_BYTES = 18 * 1024
    }
}
