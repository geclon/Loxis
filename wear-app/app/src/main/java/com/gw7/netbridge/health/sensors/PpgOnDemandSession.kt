package com.gw7.netbridge.health.sensors

import android.content.Context
import com.gw7.netbridge.health.background.HealthBackground
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.ipc.HealthCapabilities
import com.gw7.netbridge.health.ipc.HealthClientException
import com.gw7.netbridge.health.ipc.HealthFailure
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID

data class PpgFrame(
    val green: Int,
    val red: Int,
    val ir: Int,
    val timestampMs: Long,
)

data class PpgOnDemandProgress(
    val elapsedSec: Int,
    val targetSec: Int,
    val frames: Int,
    val lastGreen: Int?,
    val lastRed: Int?,
    val lastIr: Int?,
)

/**
 * Pure bounded 25 Hz Green/Red/IR PPG collector.
 * Packs compact little-endian Int32 triples [green, red, ir], automatically falling back
 * to downscaled Int16 triples if raw Int32 would exceed 16 KB so the binary payload stays
 * strictly <= 24 KB (<= 32768 base64 chars).
 */
class PpgOnDemandCollector(
    val targetDurationSec: Int = DEFAULT_DURATION_SEC,
) {
    init {
        require(targetDurationSec in MIN_DURATION_SEC..MAX_DURATION_SEC) {
            "Duration must be in $MIN_DURATION_SEC..$MAX_DURATION_SEC seconds"
        }
    }

    private val maxFrames = targetDurationSec * SAMPLE_RATE_HZ
    private val frames = ArrayList<PpgFrame>(maxFrames)
    private var firstTimestampMs: Long? = null
    private var lastTimestampMs: Long? = null

    val frameCount: Int get() = frames.size
    val isComplete: Boolean get() = frames.size >= maxFrames

    fun addSample(sample: SensorSample): PpgFrame? {
        if (frames.size >= maxFrames) return null
        val green = sample.values.getOrNull(0)?.intValue ?: sample.values.getOrNull(0)?.floatValue?.toInt() ?: return null
        val red = sample.values.getOrNull(1)?.intValue ?: sample.values.getOrNull(1)?.floatValue?.toInt() ?: 0
        val ir = sample.values.getOrNull(2)?.intValue ?: sample.values.getOrNull(2)?.floatValue?.toInt() ?: 0
        val frame = PpgFrame(green = green, red = red, ir = ir, timestampMs = sample.timestampMs)
        return addFrame(frame)
    }

    fun addFrame(frame: PpgFrame): PpgFrame? {
        if (frames.size >= maxFrames) return null
        if (firstTimestampMs == null) firstTimestampMs = frame.timestampMs
        lastTimestampMs = frame.timestampMs
        frames += frame
        return frame
    }

    fun buildRecord(nowMs: Long = System.currentTimeMillis()): HealthRecord {
        require(frames.isNotEmpty()) { "No PPG frames collected" }
        val startMs = firstTimestampMs ?: nowMs
        val endMs = maxOf(startMs, lastTimestampMs ?: nowMs)
        val durationSec = frames.size.toDouble() / SAMPLE_RATE_HZ.toDouble()
        val greenMean = frames.map { it.green.toDouble() }.average()
        val redMean = frames.map { it.red.toDouble() }.average()
        val irMean = frames.map { it.ir.toDouble() }.average()
        val payloadBytes = packFrames(frames)
        require(payloadBytes.size <= MAX_BINARY_BYTES) { "Packed PPG payload exceeds $MAX_BINARY_BYTES bytes" }
        val payloadBase64 = Base64.getEncoder().encodeToString(payloadBytes)
        require(payloadBase64.length <= MAX_BASE64_CHARS) { "Base64 PPG payload exceeds $MAX_BASE64_CHARS chars" }

        return HealthRecord(
            id = UUID.randomUUID().toString(),
            kind = "ppg",
            startMs = startMs,
            endMs = endMs,
            values = linkedMapOf(
                "durationSec" to durationSec,
                "sampleRateHz" to SAMPLE_RATE_HZ.toDouble(),
                "frames" to frames.size.toDouble(),
                "channels" to CHANNELS.toDouble(),
                "greenMean" to greenMean,
                "redMean" to redMean,
                "irMean" to irMean,
                "onDemand" to 1.0,
            ),
            source = "samsung",
            quality = "measured",
            payloadBase64 = payloadBase64,
        )
    }

    companion object {
        const val SAMPLE_RATE_HZ = 25
        const val CHANNELS = 3
        const val MIN_DURATION_SEC = 10
        const val DEFAULT_DURATION_SEC = 15
        const val MAX_DURATION_SEC = 30
        const val INT32_THRESHOLD_BYTES = 16 * 1024
        const val MAX_BINARY_BYTES = 24 * 1024
        const val MAX_BASE64_CHARS = 32_768

        internal fun packFrames(frames: List<PpgFrame>): ByteArray {
            val int32Bytes = frames.size * CHANNELS * 4
            return if (int32Bytes <= INT32_THRESHOLD_BYTES) {
                val buf = ByteBuffer.allocate(int32Bytes).order(ByteOrder.LITTLE_ENDIAN)
                for (f in frames) {
                    buf.putInt(f.green)
                    buf.putInt(f.red)
                    buf.putInt(f.ir)
                }
                buf.array()
            } else {
                // Downscale to Int16 triples to stay strictly under 24 KB binary / 32768 base64.
                val maxAbs = frames.maxOfOrNull { f ->
                    maxOf(kotlin.math.abs(f.green), kotlin.math.abs(f.red), kotlin.math.abs(f.ir))
                } ?: 1
                val shift = if (maxAbs > Short.MAX_VALUE) {
                    var s = 0
                    var v = maxAbs
                    while (v > Short.MAX_VALUE) {
                        v = v ushr 1
                        s++
                    }
                    s
                } else 0
                val buf = ByteBuffer.allocate(frames.size * CHANNELS * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (f in frames) {
                    buf.putShort((f.green shr shift).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                    buf.putShort((f.red shr shift).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                    buf.putShort((f.ir shr shift).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                }
                buf.array()
            }
        }
    }
}

/**
 * Manual foreground-only 25 Hz Green/Red/IR PPG session runner.
 * Enforces separate explicit consent, HealthSettings.enabled, runtime permissions,
 * and Samsung SDK policy status.
 */
object PpgOnDemandSession {
    private const val PREFS_NAME = "loxis_ppg_ondemand_consent_v1"
    private const val KEY_CONSENT = "consented"

    fun hasConsent(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CONSENT, false)

    fun setConsent(context: Context, consented: Boolean) {
        prefs(context).edit().putBoolean(KEY_CONSENT, consented).apply()
    }

    fun resolveTracker(caps: HealthCapabilities): String? = when {
        HealthTrackers.PPG_ON_DEMAND in caps.samsung -> HealthTrackers.PPG_ON_DEMAND
        HealthTrackers.PPG_CONTINUOUS in caps.samsung -> HealthTrackers.PPG_CONTINUOUS
        else -> null
    }

    suspend fun run(
        context: Context,
        client: HealthPlatformClient,
        store: HealthRecordStore,
        durationSec: Int = PpgOnDemandCollector.DEFAULT_DURATION_SEC,
        onProgress: (PpgOnDemandProgress) -> Unit = {},
    ): HealthRecord {
        val app = context.applicationContext
        if (!hasConsent(app)) {
            throw HealthClientException(HealthFailure.PERMISSION_DENIED, "Explicit on-demand PPG consent is required")
        }
        if (!store.settings().enabled) {
            throw HealthClientException(HealthFailure.PERMISSION_DENIED, "Health collection is disabled")
        }
        if (client.policyBlocked()) {
            throw HealthClientException(HealthFailure.SDK_POLICY_ERROR, "Samsung Health Sensor SDK policy is blocked")
        }
        val caps = client.capabilities()
        val tracker = resolveTracker(caps)
            ?: throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "On-demand PPG sensor is unavailable on this watch")
        val missing = HealthPermissions.missingFor(app, tracker, SensorSource.SAMSUNG)
        if (missing.isNotEmpty()) {
            throw HealthClientException(HealthFailure.PERMISSION_DENIED, "Missing permissions: ${missing.joinToString()}")
        }

        val collector = PpgOnDemandCollector(durationSec)
        val timeoutMs = (durationSec + 10) * 1_000L

        return HealthBackground.manualSession(usesSensor = true) {
            withTimeoutOrNull(timeoutMs) {
                client.batchesResolved(caps, tracker, foregroundSpot = true)
                    .takeWhile { !collector.isComplete }
                    .collect { batch ->
                        for (sample in batch.samples) {
                            val frame = collector.addSample(sample) ?: continue
                            val elapsed = (collector.frameCount / PpgOnDemandCollector.SAMPLE_RATE_HZ)
                                .coerceAtMost(durationSec)
                            onProgress(
                                PpgOnDemandProgress(
                                    elapsedSec = elapsed,
                                    targetSec = durationSec,
                                    frames = collector.frameCount,
                                    lastGreen = frame.green,
                                    lastRed = frame.red,
                                    lastIr = frame.ir,
                                )
                            )
                            if (collector.isComplete) break
                        }
                    }
            }
            if (collector.frameCount == 0) {
                throw HealthClientException(HealthFailure.TIMEOUT, "No PPG frames received from sensor")
            }
            val record = collector.buildRecord()
            if (!store.append(record)) {
                throw HealthClientException(HealthFailure.SENSOR_FAILURE, "Could not save PPG record")
            }
            record
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
