package com.gw7.netbridge.health.ipc

import android.content.Context
import kotlinx.coroutines.Deferred
import com.gw7.netbridge.health.background.ActiveMotionControl
import kotlinx.coroutines.flow.*

class HealthPlatformClient internal constructor(
    private val public: PublicSensorClient,
    private val samsung: SamsungTrackerConnection,
) {
    constructor(context: Context) : this(PublicSensorClient(context), SamsungTrackerConnection.get(context))

    // Samsung discovery is coalesced across clients. Public sensors remain dynamic.
    suspend fun capabilities(): HealthCapabilities {
        val publicTypes = public.getSupportedHealthTrackerTypes()
        return try {
            HealthCapabilities(samsung.discover(), publicTypes)
        } catch (e: HealthClientException) {
            HealthCapabilities(emptySet(), publicTypes, samsungDiscoveryFailure = e.reason)
        }
    }
    suspend fun sleepV2BeatRoute(): Pair<String, SensorSource>? {
        val publicTypes = public.getSupportedHealthTrackerTypes()
        if (HealthTrackers.ACCELEROMETER_CONTINUOUS !in publicTypes) return null
        if (HealthTrackers.HEART_BEAT_CONTINUOUS in publicTypes)
            return HealthTrackers.HEART_BEAT_CONTINUOUS to SensorSource.WEAR
        return sleepV2CardiacRoute(capabilities())
    }

    suspend fun supportsSleepV2(): Boolean = sleepV2BeatRoute() != null

    internal suspend fun supportsSleepV2(context: Context): Boolean {
        val caps = capabilities()
        return sleepV2MotionSource(context, caps) != null && sleepV2CardiacRoute(caps) != null
    }

    internal fun sleepV2CardiacRoute(caps: HealthCapabilities): Pair<String, SensorSource>? = when {
        HealthTrackers.HEART_BEAT_CONTINUOUS in caps.public ->
            HealthTrackers.HEART_BEAT_CONTINUOUS to SensorSource.WEAR
        !policyBlocked() && HealthTrackers.HEART_RATE_CONTINUOUS in caps.samsung ->
            HealthTrackers.HEART_RATE_CONTINUOUS to SensorSource.SAMSUNG
        HealthTrackers.HEART_RATE_CONTINUOUS in caps.public ->
            HealthTrackers.HEART_RATE_CONTINUOUS to SensorSource.WEAR
        else -> null
    }

    internal fun sleepV2MotionSource(context: Context, caps: HealthCapabilities): SensorSource? {
        val tracker = HealthTrackers.ACCELEROMETER_CONTINUOUS
        return when {
            tracker in caps.samsung && !policyBlocked() &&
                HealthPermissions.backgroundAllowedFor(context, tracker, SensorSource.SAMSUNG) -> SensorSource.SAMSUNG
            tracker in caps.public &&
                HealthPermissions.backgroundAllowedFor(context, tracker, SensorSource.WEAR) -> SensorSource.WEAR
            else -> null
        }
    }

    companion object {
        internal const val SLEEP_V2_ACCEL_PERIOD_US = 40_000
        internal const val SLEEP_V2_ACCEL_BATCH_US = 30_000_000
    }
    internal fun sleepV2Samples(tracker: String, epochClock: (Long) -> Long,
                               motionBatchUs: Int = SLEEP_V2_ACCEL_BATCH_US,
                               wakeUpMotion: Boolean = false,
                               finishOnFlush: Deferred<Unit>? = null,
                               mayFinishOnFlush: () -> Boolean = { true },
                               activeMotion: ActiveMotionControl? = null,
                               publicBeat: PublicBeatControl? = null,
                               onRegistered: () -> Unit = {}): Flow<SensorSample> {
        require(tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS || tracker == HealthTrackers.HEART_BEAT_CONTINUOUS ||
            tracker == HealthTrackers.HEART_RATE_CONTINUOUS)
        return public.samples(
            tracker,
            batchUs = if (tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS) motionBatchUs else 0,
            preferWakeUp = wakeUpMotion && tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS,
            accelerometerPeriodUs = SLEEP_V2_ACCEL_PERIOD_US,
            epochClock = epochClock,
            finishOnFlush = finishOnFlush,
            mayFinishOnFlush = mayFinishOnFlush,
            activeMotion = activeMotion,
            publicBeat = publicBeat,
            onRegistered = onRegistered
        )
    }
    suspend fun getSupportedHealthTrackerTypes(): Set<String> = capabilities().all
    fun policyBlocked() = samsung.blocked()
    internal fun sleepV2PolicyBlocked(): Boolean = policyBlocked() && !public.hasPublicSleepV2Sensors()
    fun retryPolicy() = samsung.retry()
    fun batches(trackerType: String, profile: TrackerUserProfile? = null, exerciseType: String? = null): Flow<SensorBatch> = flow {
        emitAll(batchesResolved(capabilities(), trackerType, profile, exerciseType))
    }

    // A snapshot selects a route, not permission. Each backend enforces live access.
    internal fun batchesResolved(caps: HealthCapabilities, trackerType: String, profile: TrackerUserProfile? = null,
        exerciseType: String? = null, foregroundSpot: Boolean = false, nightHr: SamsungNightHrControl? = null): Flow<SensorBatch> = flow {
        val vendor = caps.samsungName(trackerType)
        require(nightHr == null || ((trackerType == HealthTrackers.HEART_RATE_CONTINUOUS ||
            trackerType == HealthTrackers.ACCELEROMETER_CONTINUOUS) &&
            vendor != null && !foregroundSpot))
        when {
            vendor != null && nightHr != null -> emitAll(samsung.batches(vendor, profile, exerciseType, nightHr))
            vendor != null -> emitAll(samsung.batches(vendor, profile, exerciseType))
            trackerType in HealthTrackers.publicTypes -> emitAll(public.samples(trackerType, foregroundSpot = foregroundSpot).map { SensorBatch(trackerType, SensorSource.WEAR, listOf(it)) })
            trackerType in HealthTrackers.samsungTypes -> throw when {
                samsung.blocked() -> HealthClientException(HealthFailure.SDK_POLICY_ERROR, SAMSUNG_POLICY_GUIDANCE)
                caps.samsungDiscoveryFailure != null -> HealthClientException(caps.samsungDiscoveryFailure, "Samsung sensor discovery failed")
                else -> HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "This sensor is unavailable on this watch")
            }
            else -> throw HealthClientException(HealthFailure.UNSUPPORTED_TRACKER, "Unknown measurement")
        }
    }
    fun samples(trackerType: String, profile: TrackerUserProfile? = null, exerciseType: String? = null): Flow<SensorSample> = flow {
        batches(trackerType, profile, exerciseType).collect { batch -> batch.samples.forEach { emit(it) } }
    }
    suspend fun awaitRegistration(tracker: String) = samsung.awaitRegistration(tracker)
    suspend fun flush(tracker: String) = samsung.flush(tracker)
    suspend fun setExerciseState(tracker: String, state: String) = samsung.exerciseState(tracker, state)
    suspend fun setExerciseData(tracker: String, cadence: FloatArray, timestamps: LongArray) = samsung.exerciseData(tracker, cadence, timestamps)
}
