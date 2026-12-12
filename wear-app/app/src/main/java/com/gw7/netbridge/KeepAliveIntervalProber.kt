package com.gw7.netbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MAX_PROBE_RETRIES
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.PROBE_BUSY_RETRY_DELAY_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TAG

internal class KeepAliveIntervalProber(
    private val mainHandler: Handler,
    private val isDestroyed: () -> Boolean,
    private val getActiveGatt: () -> BluetoothGatt?,
    private val isAdaptiveActive: () -> Boolean,
    private val getVerifiedInterval: () -> String?,
    private val getLinkConnectedAtElapsedMs: () -> Long,
    private val canStartProbeRead: () -> Boolean,
    private val getKeepAliveChar: (BluetoothGatt) -> BluetoothGattCharacteristic?,
    private val getIntervalChar: (BluetoothGatt) -> BluetoothGattCharacteristic?,
    private val awaitKeepAliveRead: (BluetoothGatt) -> Unit,
    private val abandonKeepAliveRead: (BluetoothGatt, Boolean) -> Unit,
    private val onIntervalClassified: (BluetoothGatt, String) -> Unit,
    private val onInitialReadRetryExhausted: () -> Unit,
    private val resumeSetupRead: (BluetoothGatt) -> Boolean,
    private val onSetupSucceeded: () -> Unit,
    private val flushIntervalWrite: (BluetoothGatt) -> Unit
) {
    private var probeGatt: BluetoothGatt? = null
    internal var probeInProgress: Boolean = false
    private var probeSampleStartNanos: Long = 0L
    private var probeWarmupRemaining = 0
    private val probeSamplesMs = mutableListOf<Long>()
    internal var initialProbeStartedForGatt: Boolean = false
    private var settledReprobeRunnable: Runnable? = null
    internal var inconclusiveReprobeCount = 0
    private var inconclusiveReprobeRunnable: Runnable? = null
    private var probeRetryRunnable: Runnable? = null
    internal var probeRetryCount: Int = 0
    internal var pendingProbeOnFinish: Boolean = false

    fun onProbeReadResult(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int, readCompletedNanos: Long): Boolean {
        if (probeInProgress && gatt === probeGatt) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(
                    TAG,
                    "Interval RTT probe read failed (status=$status, collected=${probeSamplesMs.size})"
                )
                resetState(resetInitialFlag = false)
                scheduleIntervalProbeRetry(gatt, "read status=$status")
                flushIntervalWrite(gatt)
                return true
            }
            val rttMs = ((readCompletedNanos - probeSampleStartNanos).coerceAtLeast(0L)) / 1_000_000L
            if (probeWarmupRemaining > 0) {
                probeWarmupRemaining--
            } else {
                probeSamplesMs.add(rttMs)
            }
            if (probeSamplesMs.size < KeepAliveIntervalCalculator.PROBE_SAMPLE_COUNT) {
                sendNextProbeRead(gatt, characteristic)
            } else {
                finishIntervalRttProbe(gatt)
                flushIntervalWrite(gatt)
            }
            return true
        }
        return false
    }

    private fun finishIntervalRttProbe(gatt: BluetoothGatt) {
        val samplesSnapshot = probeSamplesMs.toList()
        probeRetryCount = 0
        pendingProbeOnFinish = false
        cancelProbeRetry()
        resetState(resetInitialFlag = false)

        val interval = KeepAliveIntervalCalculator.classifySettledProbeSamples(samplesSnapshot)
        if (interval == null) {
            Log.i(TAG, "Interval RTT probe samples=${samplesSnapshot}ms -> inconclusive (congested/settling); skipping report")
            cancelSettledIntervalReprobe()
            scheduleInconclusiveIntervalReprobe(gatt)
            return
        }
        val settledElapsedMs = SystemClock.elapsedRealtime() - getLinkConnectedAtElapsedMs()
        if (interval == KeepAliveIntervalCalculator.INTERVAL_30MS && getLinkConnectedAtElapsedMs() > 0L &&
            settledElapsedMs < KeepAliveIntervalCalculator.SETTLE_REPROBE_DELAY_MS
        ) {
            Log.i(TAG, "Interval RTT probe samples=${samplesSnapshot}ms on a settling link; deferring 30ms report")
            if (settledReprobeRunnable == null) scheduleSettledIntervalReprobe(gatt)
            return
        }
        inconclusiveReprobeCount = 0
        cancelInconclusiveIntervalReprobe()
        Log.i(TAG, "Interval RTT probe samples=${samplesSnapshot}ms -> reporting ${interval}ms")
        onIntervalClassified(gatt, interval)
    }

    @SuppressLint("MissingPermission")
    internal fun startIntervalRttProbe(
        gatt: BluetoothGatt,
        keepAliveChar: BluetoothGattCharacteristic
    ): Boolean {
        if (isDestroyed() || gatt !== getActiveGatt() || probeInProgress || isAdaptiveActive()) return false
        getVerifiedInterval()?.let {
            onIntervalClassified(gatt, it)
            return true
        }
        if (!canStartProbeRead()) {
            pendingProbeOnFinish = true
            return false
        }
        if (getIntervalChar(gatt) == null) {
            Log.d(TAG, "KeepAlive interval char (7A1F0012) not present; skipping RTT probe")
            return false
        }
        probeGatt = gatt
        probeInProgress = true
        initialProbeStartedForGatt = true
        probeWarmupRemaining = KeepAliveIntervalCalculator.PROBE_WARMUP_COUNT
        probeSamplesMs.clear()
        sendNextProbeRead(gatt, keepAliveChar)
        return true
    }

    @SuppressLint("MissingPermission")
    private fun sendNextProbeRead(
        gatt: BluetoothGatt,
        keepAliveChar: BluetoothGattCharacteristic
    ) {
        if (isDestroyed() || gatt !== getActiveGatt() || !probeInProgress || gatt !== probeGatt) return
        probeSampleStartNanos = System.nanoTime()
        val readStarted = try {
            @Suppress("DEPRECATION")
            gatt.readCharacteristic(keepAliveChar)
        } catch (se: SecurityException) {
            Log.w(TAG, "Interval RTT probe readCharacteristic failed: ${se.message}")
            false
        }
        if (readStarted) {
            awaitKeepAliveRead(gatt)
        } else {
            Log.w(TAG, "Interval RTT probe readCharacteristic returned false")
            resetState(resetInitialFlag = false)
            scheduleIntervalProbeRetry(gatt, "probe readCharacteristic returned false")
            flushIntervalWrite(gatt)
        }
    }

    internal fun stopLegacyProbes(gatt: BluetoothGatt) {
        cancelSettledIntervalReprobe()
        cancelInconclusiveIntervalReprobe()
        cancelProbeRetry()
        abandonKeepAliveRead(gatt, probeInProgress)
        resetState(resetInitialFlag = true)
        onSetupSucceeded()
        flushIntervalWrite(gatt)
    }

    internal fun scheduleSettledIntervalReprobe(gatt: BluetoothGatt) {
        cancelSettledIntervalReprobe()
        if (isAdaptiveActive() || getVerifiedInterval() != null) return
        val task = object : Runnable {
            override fun run() {
                if (settledReprobeRunnable !== this || isDestroyed() || gatt !== getActiveGatt()) return
                if (probeInProgress) {
                    mainHandler.postDelayed(this, PROBE_BUSY_RETRY_DELAY_MS)
                    return
                }
                settledReprobeRunnable = null
                val keepAliveChar = getKeepAliveChar(gatt)
                if (keepAliveChar != null) {
                    startIntervalRttProbe(gatt, keepAliveChar)
                }
            }
        }
        settledReprobeRunnable = task
        mainHandler.postDelayed(task, KeepAliveIntervalCalculator.SETTLE_REPROBE_DELAY_MS)
    }

    internal fun cancelSettledIntervalReprobe() {
        settledReprobeRunnable?.let { mainHandler.removeCallbacks(it) }
        settledReprobeRunnable = null
    }

    private fun scheduleInconclusiveIntervalReprobe(gatt: BluetoothGatt) {
        if (isAdaptiveActive() || inconclusiveReprobeRunnable != null ||
            inconclusiveReprobeCount >= KeepAliveIntervalCalculator.MAX_INCONCLUSIVE_REPROBES
        ) return
        inconclusiveReprobeCount++
        val task = object : Runnable {
            override fun run() {
                if (inconclusiveReprobeRunnable !== this || isDestroyed() || gatt !== getActiveGatt()) return
                if (probeInProgress) {
                    mainHandler.postDelayed(this, PROBE_BUSY_RETRY_DELAY_MS)
                    return
                }
                inconclusiveReprobeRunnable = null
                val keepAliveChar = getKeepAliveChar(gatt) ?: return
                startIntervalRttProbe(gatt, keepAliveChar)
            }
        }
        inconclusiveReprobeRunnable = task
        mainHandler.postDelayed(task, KeepAliveIntervalCalculator.CONGESTED_REPROBE_DELAY_MS)
    }

    internal fun cancelInconclusiveIntervalReprobe() {
        inconclusiveReprobeRunnable?.let { mainHandler.removeCallbacks(it) }
        inconclusiveReprobeRunnable = null
    }

    internal fun scheduleIntervalProbeRetry(gatt: BluetoothGatt, reason: String) {
        if (isDestroyed() || gatt !== getActiveGatt() || isAdaptiveActive()) return
        if (probeRetryCount >= MAX_PROBE_RETRIES) {
            Log.w(TAG, "Interval RTT probe exhausted $MAX_PROBE_RETRIES retries ($reason)")
            pendingProbeOnFinish = false
            onInitialReadRetryExhausted()
            return
        }
        probeRetryCount++
        val attempt = probeRetryCount
        cancelProbeRetry()
        val task = object : Runnable {
            private var deferred = false

            override fun run() {
                if (probeRetryRunnable !== this || isDestroyed() || gatt !== getActiveGatt()) return
                if (probeInProgress && !deferred) {
                    deferred = true
                    mainHandler.postDelayed(this, PROBE_BUSY_RETRY_DELAY_MS)
                    return
                }
                probeRetryRunnable = null
                if (probeInProgress) return
                if (!deferred) {
                    Log.i(TAG, "Retrying interval RTT probe attempt $attempt/$MAX_PROBE_RETRIES ($reason)")
                }
                if (!resumeSetupRead(gatt)) {
                    val keepAliveChar = getKeepAliveChar(gatt) ?: return
                    startIntervalRttProbe(gatt, keepAliveChar)
                }
            }
        }
        probeRetryRunnable = task
        mainHandler.postDelayed(task, PROBE_BUSY_RETRY_DELAY_MS)
    }

    internal fun cancelProbeRetry() {
        probeRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        probeRetryRunnable = null
    }

    internal fun resetState(resetInitialFlag: Boolean) {
        probeGatt = null
        probeInProgress = false
        probeSampleStartNanos = 0L
        probeWarmupRemaining = 0
        probeSamplesMs.clear()
        if (resetInitialFlag) {
            initialProbeStartedForGatt = false
            probeRetryCount = 0
            pendingProbeOnFinish = false
        }
    }

    internal fun resumeDeferredProbe() {
        val gatt = getActiveGatt() ?: return
        if (!pendingProbeOnFinish) return
        pendingProbeOnFinish = false
        getKeepAliveChar(gatt)?.let {
            startIntervalRttProbe(gatt, it)
        }
    }

    fun cancelAllTimers() {
        cancelSettledIntervalReprobe()
        cancelProbeRetry()
        cancelInconclusiveIntervalReprobe()
    }
}
