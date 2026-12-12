package com.gw7.netbridge

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_CHAR_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_INTERVAL_CHAR_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_SERVICE_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MAX_PROBE_RETRIES
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.PROBE_BUSY_RETRY_DELAY_MS
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.KeepAliveIntervalCalculator.CONGESTED_REPROBE_DELAY_MS
import com.gw7.netbridge.KeepAliveIntervalCalculator.MAX_INCONCLUSIVE_REPROBES
import com.gw7.netbridge.KeepAliveIntervalCalculator.PROBE_SAMPLE_COUNT
import com.gw7.netbridge.KeepAliveIntervalCalculator.PROBE_WARMUP_COUNT
import com.gw7.netbridge.KeepAliveIntervalCalculator.SETTLE_REPROBE_DELAY_MS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [RecordingFeatureGatt::class])
@LooperMode(LooperMode.Mode.PAUSED)
class KeepAliveIntervalProberTest {
    private val service = BluetoothGattService(KEEPALIVE_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
    private val keepAlive = service.characteristic(KEEPALIVE_CHAR_UUID, BluetoothGattCharacteristic.PROPERTY_READ)
    private val interval = service.characteristic(
        KEEPALIVE_INTERVAL_CHAR_UUID, BluetoothGattCharacteristic.PROPERTY_WRITE
    )
    private val gatt = ShadowBluetoothGatt.newInstance(FeatureGattTestDevice(service).device)
    private val classifications = mutableListOf<String>()
    private val abandonedReads = mutableListOf<Boolean>()
    private var connectedAt = 0L
    private var reads = 0
    private var resumeInitialRead = false
    private var initialReadsResumed = 0
    private var retriesExhausted = 0
    private var setupSucceeded = 0
    private var writesFlushed = 0
    private val prober = KeepAliveIntervalProber(
        mainHandler = Handler(Looper.getMainLooper()),
        isDestroyed = { false },
        getActiveGatt = { gatt },
        isAdaptiveActive = { false },
        getVerifiedInterval = { null },
        getLinkConnectedAtElapsedMs = { connectedAt },
        canStartProbeRead = { true },
        getKeepAliveChar = { keepAlive },
        getIntervalChar = { interval },
        awaitKeepAliveRead = { reads++ },
        abandonKeepAliveRead = { _, inProgress -> abandonedReads.add(inProgress) },
        onIntervalClassified = { _, classification -> classifications.add(classification) },
        onInitialReadRetryExhausted = { retriesExhausted++ },
        resumeSetupRead = {
            if (resumeInitialRead) initialReadsResumed++
            resumeInitialRead
        },
        onSetupSucceeded = { setupSucceeded++ },
        flushIntervalWrite = { writesFlushed++ }
    )

    init {
        Shadow.extract<RecordingFeatureGatt>(gatt).apply {
            attributeReadValue = byteArrayOf()
            // The test delivers each read result with its own RTT.
            gattCallback = object : BluetoothGattCallback() {}
        }
    }

    @After
    fun closeLink() {
        prober.cancelAllTimers()
        gatt.close()
    }

    @Test
    fun warmupIsDiscardedAndFiveSamplesClassifyEachInterval() {
        startProbe()
        completeProbe(warmupMs = 100L, samplesMs = listOf(19L, 24L, 43L, 63L, 95L))
        assertEquals(listOf("15"), classifications)
        assertEquals(PROBE_WARMUP_COUNT + PROBE_SAMPLE_COUNT, reads)

        startProbe()
        completeProbe(warmupMs = 15L, samplesMs = listOf(52L, 60L, 64L, 66L, 75L))
        assertEquals(listOf("15", "30"), classifications)
        assertEquals(2 * (PROBE_WARMUP_COUNT + PROBE_SAMPLE_COUNT), reads)
        assertEquals(2, writesFlushed)
    }

    @Test
    fun defersThirtyMillisecondReportUntilSettledReprobe() {
        advance(1L)
        connectedAt = SystemClock.elapsedRealtime()
        startProbe()
        completeProbe(samplesMs = listOf(53L, 55L, 60L, 72L, 88L))
        assertTrue(classifications.isEmpty())

        advance(SETTLE_REPROBE_DELAY_MS - 1L)
        assertFalse(prober.probeInProgress)
        assertTrue(classifications.isEmpty())
        advance(1L)
        assertTrue(prober.probeInProgress)

        completeProbe(samplesMs = listOf(53L, 55L, 60L, 72L, 88L))
        assertEquals(listOf("30"), classifications)
    }

    @Test
    fun inconclusiveSamplesReprobeAtCongestedDelayUpToTheLimit() {
        val congested = listOf(42L, 44L, 68L, 110L, 160L)
        startProbe()
        repeat(MAX_INCONCLUSIVE_REPROBES) { attempt ->
            completeProbe(samplesMs = congested)
            assertEquals(attempt + 1, prober.inconclusiveReprobeCount)
            advance(CONGESTED_REPROBE_DELAY_MS - 1L)
            assertFalse(prober.probeInProgress)
            advance(1L)
            assertTrue(prober.probeInProgress)
        }
        completeProbe(samplesMs = congested)

        advance(CONGESTED_REPROBE_DELAY_MS)

        assertFalse(prober.probeInProgress)
        assertEquals(MAX_INCONCLUSIVE_REPROBES, prober.inconclusiveReprobeCount)
        assertEquals((MAX_INCONCLUSIVE_REPROBES + 1) * (PROBE_WARMUP_COUNT + PROBE_SAMPLE_COUNT), reads)
        assertTrue(classifications.isEmpty())
    }

    @Test
    fun exhaustedRetriesNotifyOwnerOfInitialReadFailure() {
        resumeInitialRead = true
        repeat(MAX_PROBE_RETRIES) { attempt ->
            prober.scheduleIntervalProbeRetry(gatt, "initial read failed")
            assertEquals(attempt, initialReadsResumed)
            advance(PROBE_BUSY_RETRY_DELAY_MS)
            assertEquals(attempt + 1, initialReadsResumed)
            assertEquals(0, retriesExhausted)
        }

        prober.pendingProbeOnFinish = true
        prober.scheduleIntervalProbeRetry(gatt, "initial read failed")
        assertEquals(1, retriesExhausted)
        assertFalse(prober.pendingProbeOnFinish)
        advance(PROBE_BUSY_RETRY_DELAY_MS)

        assertEquals(MAX_PROBE_RETRIES, initialReadsResumed)
        assertEquals(0, reads)
    }

    @Test
    fun stoppingAbandonsActiveReadAndCancelsAllLegacyTimers() {
        startProbe()
        completeProbe(samplesMs = listOf(42L, 44L, 68L, 110L, 160L))
        assertEquals(1, prober.inconclusiveReprobeCount)
        prober.scheduleSettledIntervalReprobe(gatt)
        prober.scheduleIntervalProbeRetry(gatt, "queued retry")
        prober.pendingProbeOnFinish = true
        resumeInitialRead = true
        startProbe()
        val readsBeforeStop = reads

        prober.stopLegacyProbes(gatt)

        assertEquals(listOf(true), abandonedReads)
        assertFalse(prober.probeInProgress)
        assertFalse(prober.initialProbeStartedForGatt)
        assertFalse(prober.pendingProbeOnFinish)
        assertEquals(0, prober.probeRetryCount)
        assertEquals(1, setupSucceeded)
        assertEquals(2, writesFlushed)
        advance(maxOf(SETTLE_REPROBE_DELAY_MS, CONGESTED_REPROBE_DELAY_MS, PROBE_BUSY_RETRY_DELAY_MS) + 1L)

        assertEquals(readsBeforeStop, reads)
        assertEquals(0, initialReadsResumed)
        assertTrue(classifications.isEmpty())
    }

    private fun startProbe() {
        assertTrue(prober.startIntervalRttProbe(gatt, keepAlive))
        assertTrue(prober.probeInProgress)
    }

    private fun completeProbe(warmupMs: Long = 20L, samplesMs: List<Long>) {
        assertEquals(PROBE_SAMPLE_COUNT, samplesMs.size)
        val classificationsBefore = classifications.size
        repeat(PROBE_WARMUP_COUNT) { completeRead(warmupMs) }
        samplesMs.dropLast(1).forEach(::completeRead)
        assertTrue(prober.probeInProgress)
        assertEquals(classificationsBefore, classifications.size)
        completeRead(samplesMs.last())
        assertFalse(prober.probeInProgress)
    }

    private fun completeRead(rttMs: Long) {
        val startNanos = ReflectionHelpers.getField<Long>(prober, "probeSampleStartNanos")
        assertTrue(
            prober.onProbeReadResult(gatt, keepAlive, BluetoothGatt.GATT_SUCCESS, startNanos + rttMs * 1_000_000L)
        )
    }
}
