package com.gw7.netbridge.health.ipc

import android.content.Context
import kotlinx.coroutines.flow.*

class HealthPlatformClient(context: Context) {
    private val public = PublicSensorClient(context)
    private val samsung = SamsungTrackerConnection.get(context)
    // Samsung discovery is coalesced across clients. Public sensors remain dynamic.
    suspend fun capabilities() = HealthCapabilities(
        try { samsung.discover() } catch (_: HealthClientException) { emptySet() },
        public.getSupportedHealthTrackerTypes(),
    )
    // Prefer public beat timing when present; otherwise allow Samsung WearTrackerService HR
    // (real NORMAL_IBI=0 beats only, never BPM-derived) when SDK policy is allowed.
    suspend fun sleepV2BeatRoute(): Pair<String, SensorSource>? {
        val publicTypes = public.getSupportedHealthTrackerTypes()
        if (HealthTrackers.ACCELEROMETER_CONTINUOUS !in publicTypes) return null
        if (HealthTrackers.HEART_BEAT_CONTINUOUS in publicTypes) {
            return HealthTrackers.HEART_BEAT_CONTINUOUS to SensorSource.WEAR
        }
        if (!policyBlocked() && HealthTrackers.HEART_RATE_CONTINUOUS in capabilities().samsung) {
            return HealthTrackers.HEART_RATE_CONTINUOUS to SensorSource.SAMSUNG
        }
        return null
    }
    suspend fun supportsSleepV2(): Boolean = sleepV2BeatRoute() != null
    companion object {
        internal const val SLEEP_V2_ACCEL_PERIOD_US = 38_000
        internal const val SLEEP_V2_ACCEL_BATCH_US = 8_000_000
    }
    internal fun sleepV2Samples(tracker: String, epochClock: (Long) -> Long): Flow<SensorSample> {
        require(tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS || tracker == HealthTrackers.HEART_BEAT_CONTINUOUS)
        return public.samples(
            tracker,
            batchUs = if (tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS) SLEEP_V2_ACCEL_BATCH_US else 0,
            accelerometerPeriodUs = SLEEP_V2_ACCEL_PERIOD_US,
            epochClock = epochClock
        )
    }
    suspend fun getSupportedHealthTrackerTypes(): Set<String> = capabilities().all
    fun policyBlocked() = samsung.blocked()
    fun retryPolicy() = samsung.retry()
    fun batches(trackerType: String, profile: TrackerUserProfile? = null, exerciseType: String? = null): Flow<SensorBatch> = flow {
        emitAll(batchesResolved(capabilities(), trackerType, profile, exerciseType))
    }

    // A snapshot selects a route, not permission. Each backend enforces live access.
    internal fun batchesResolved(caps: HealthCapabilities, trackerType: String, profile: TrackerUserProfile? = null,
        exerciseType: String? = null, foregroundSpot: Boolean = false): Flow<SensorBatch> = flow {
        val vendor = caps.samsungName(trackerType)
        when {
            vendor != null -> emitAll(samsung.batches(vendor, profile, exerciseType))
            trackerType in HealthTrackers.publicTypes -> emitAll(public.samples(trackerType, foregroundSpot = foregroundSpot).map { SensorBatch(trackerType, SensorSource.WEAR, listOf(it)) })
            trackerType in HealthTrackers.samsungTypes -> throw if (samsung.blocked()) HealthClientException(HealthFailure.SDK_POLICY_ERROR, SAMSUNG_POLICY_GUIDANCE)
                else HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "This sensor is unavailable on this watch")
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
