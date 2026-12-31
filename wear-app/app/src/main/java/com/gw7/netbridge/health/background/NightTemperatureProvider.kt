package com.gw7.netbridge.health.background

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import com.gw7.netbridge.R
import com.gw7.netbridge.health.ipc.HealthCapabilities
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.measure.SamsungMeasurements
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.gw7.netbridge.health.ipc.HealthFailure
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlin.math.abs

internal enum class AuxiliaryAvailability(@androidx.annotation.StringRes val labelRes: Int) {
    UNSUPPORTED(R.string.health_feature_sensor_unsupported),
    PERMISSION_MISSING(R.string.health_feature_sensor_permission_needed),
    BACKGROUND_DENIED(R.string.health_feature_sensor_background_needed),
    POLICY_BLOCKED(R.string.health_feature_samsung_sensor_denied),
    TEMPORARILY_BUSY(R.string.health_feature_sensor_busy),
    AVAILABLE_PASSIVE(R.string.health_feature_sensor_available),
    AVAILABLE_CONTINUOUS(R.string.health_feature_sensor_available),
    AVAILABLE_FOREGROUND_SPOT(R.string.health_feature_sensor_manual_only),
    PROVIDER_FAILURE(R.string.health_feature_sensor_check_failed)
}

internal object NightAuxiliaryCapabilities {
    // No documented continuous/passive oxygen or complete daily active-duration/workout history
    // in the current supported routes. Spot measurements and step deltas are not substitutes.
    val oxygen = AuxiliaryAvailability.UNSUPPORTED
    val activityDay = AuxiliaryAvailability.UNSUPPORTED

    internal fun temperature(advertised: Boolean, blocked: Boolean, foreground: Boolean,
                             background: Boolean, busy: Boolean = false,
                             failure: HealthFailure? = null): AuxiliaryAvailability = when {
        blocked || failure == HealthFailure.SDK_POLICY_ERROR -> AuxiliaryAvailability.POLICY_BLOCKED
        failure == HealthFailure.BUSY -> AuxiliaryAvailability.TEMPORARILY_BUSY
        failure == HealthFailure.PERMISSION_DENIED -> AuxiliaryAvailability.PERMISSION_MISSING
        failure != null && failure != HealthFailure.UNSUPPORTED_TRACKER -> AuxiliaryAvailability.PROVIDER_FAILURE
        !advertised -> AuxiliaryAvailability.UNSUPPORTED
        !foreground -> AuxiliaryAvailability.PERMISSION_MISSING
        !background -> AuxiliaryAvailability.BACKGROUND_DENIED
        busy -> AuxiliaryAvailability.TEMPORARILY_BUSY
        else -> AuxiliaryAvailability.AVAILABLE_CONTINUOUS
    }

    internal fun temperature(context: Context, client: HealthPlatformClient,
                             capabilities: HealthCapabilities): AuxiliaryAvailability = temperature(
        HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS in capabilities.samsung,
        client.policyBlocked(),
        HealthPermissions.missingFor(context, HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS).isEmpty(),
        HealthPermissions.backgroundAllowedFor(context, HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS, SensorSource.SAMSUNG),
        HealthBackground.manual.value, capabilities.samsungDiscoveryFailure)

    suspend fun temperature(context: Context, client: HealthPlatformClient): AuxiliaryAvailability = try {
        temperature(context, client, client.capabilities())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        AuxiliaryAvailability.PROVIDER_FAILURE
    }
}

/** Genuine sensor-time minute means; invalid/empty buckets are absent, never zero. */
internal class TemperatureMinuteAccumulator(private val started: Long) {
    private var lastEvent = -1L
    private var minute = -1L
    private var firstValid = -1L
    private var lastValid = -1L
    private var count = 0
    private var ambientCount = 0
    private var sum = 0.0
    private var ambientSum = 0.0
    private var overflow = false

    companion object { internal const val MAX_MINUTE_SAMPLES = 4096 }

    private fun record(): HealthRecord? {
        if (count == 0 || overflow) return null
        return HealthRecord(stableId("nightAux/temperature/$minute"), "overnightTemperature",
            firstValid, lastValid, buildMap {
                put("skinTempCelsius", sum / count)
                put("sampleCount", count.toDouble())
                // Preserve the observed provider status. It is not a calibrated accuracy value.
                put("providerStatus", 0.0)
                put("ambientSampleCount", ambientCount.toDouble())
                if (ambientCount > 0) put("ambientTempCelsius", ambientSum / ambientCount)
            }, "samsung", "measured")
    }

    // No second point is required to close a completed minute at a normal stop.
    fun finish(cutoff: Long): HealthRecord? {
        if (minute < 0 || cutoff - minute < 60_000L) return null
        return record().also { reset(-1L) }
    }

    private fun reset(next: Long) {
        minute = next
        firstValid = -1
        lastValid = -1
        count = 0
        ambientCount = 0
        sum = 0.0
        ambientSum = 0.0
        overflow = false
    }

    /** Return a previous elapsed bucket only. Never re-time or merge delayed/duplicate points. */
    fun add(sample: SensorSample, now: Long): HealthRecord? {
        val t = sample.timestampMs
        if (sample.source != SensorSource.SAMSUNG ||
            sample.trackerType != HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS ||
            t < started || t < 0 || t > now || t <= lastEvent) return null
        lastEvent = t
        val slot = t - t % 60_000L
        val closed = if (minute != slot) record().also { reset(slot) } else null
        val values = SamsungMeasurements.terminal(sample) ?: return closed
        if (overflow) return closed
        if (count >= MAX_MINUTE_SAMPLES) {
            overflow = true
            return closed
        }
        if (count == 0) firstValid = t
        lastValid = t
        count++
        sum += values.getValue("celsius")
        values["ambientCelsius"]?.takeIf { it.isFinite() && abs(it) <= 1_000_000.0 }?.let {
            ambientSum += it
            ambientCount++
        }
        return closed
    }
}

/** A single active registration loses temperature permission for the
 * remainder of that session as soon as confirmed wrist contact changes.
 * Returning on-body must never revive buffered measurements. */
internal class NightTemperatureContactGate {
    @Volatile private var invalidated = false
    fun invalidate() { invalidated = true }
    fun valid(mayCollect: () -> Boolean) = !invalidated && mayCollect() && !invalidated
    fun finish(accumulator: TemperatureMinuteAccumulator, cutoff: Long, mayCollect: () -> Boolean): HealthRecord? =
        if (valid(mayCollect)) accumulator.finish(cutoff) else null
}

/** A separate, opt-in child of an existing sleep session, not a scheduler or a new wake source. */
internal class NightTemperatureProvider(
    private val context: Context,
    private val store: HealthRecordStore,
    private val client: HealthPlatformClient,
    private val config: HealthSettings,
) {
    @Volatile private var stop: Long? = null
    private val contact = NightTemperatureContactGate()
    fun stopAt(cutoff: Long) { stop = cutoff }
    fun invalidateContact() { contact.invalidate() }

    suspend fun run(mayCollect: () -> Boolean = { true }) {
        if (!config.enabled || !config.overnight || !config.sleepV2 || !config.nightTemperature) return
        val revision = HealthBackground.consentRevision.value
        val started = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val battery = context.getSystemService(BatteryManager::class.java)
        val tracker = HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS
        val captureJob = currentCoroutineContext().job
        fun live(): Boolean {
            val now = System.currentTimeMillis()
            return contact.valid(mayCollect) && !HealthBackground.manual.value && !client.policyBlocked() &&
                revision == HealthBackground.consentRevision.value && !battery.isCharging &&
                !sleepPowerPaused(context) && abs(now - (started + SystemClock.elapsedRealtime() - elapsed)) <= 2_000L &&
                HealthPermissions.backgroundAllowedFor(context, tracker, SensorSource.SAMSUNG)
        }
        suspend fun allowed() = live() && store.settings() == config && !store.paused(System.currentTimeMillis())
        try {
            if (!allowed()) return
            val caps = client.capabilities()
            if (NightAuxiliaryCapabilities.temperature(context, client, caps) != AuxiliaryAvailability.AVAILABLE_CONTINUOUS ||
                !allowed()) return
            val accumulator = TemperatureMinuteAccumulator(System.currentTimeMillis())
            try {
                client.batchesResolved(caps, tracker).takeWhile { allowed() }.collect { batch ->
                    val now = System.currentTimeMillis()
                    val records = batch.samples.mapNotNull { sample ->
                        if (!contact.valid(mayCollect) || sample.timestampMs >= (stop ?: Long.MAX_VALUE)) null
                        else accumulator.add(sample, now)
                    }
                    if (records.isNotEmpty() && (!allowed() || !store.appendNightAuxiliary(records, config, revision) {
                        captureJob.isActive && live() && records.all { it.endMs < (stop ?: Long.MAX_VALUE) }
                    })) {
                        throw StopAuxiliary()
                    }
                }
            } catch (e: CancellationException) {
                // Only an explicit capture cutoff permits a final write. An unplanned
                // cancellation, permission loss or provider error never fabricates an end.
                val final = stop?.let { contact.finish(accumulator, it, mayCollect) }
                if (final != null) withContext(NonCancellable) {
                    val deadline = SystemClock.elapsedRealtime() + 500L
                    withTimeoutOrNull(500L) {
                        if (allowed()) store.appendNightAuxiliary(listOf(final), config, revision) {
                            SystemClock.elapsedRealtime() < deadline && live() &&
                                stop?.let { final.endMs < it } == true
                        }
                    }
                }
                throw e
            }
        } catch (_: StopAuxiliary) {
            // A failed consent/storage gate ends this optional stream.
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Provider absent, busy, or failed. No retry polling or alternate spot route.
        }
    }
    private class StopAuxiliary : Exception()
}
