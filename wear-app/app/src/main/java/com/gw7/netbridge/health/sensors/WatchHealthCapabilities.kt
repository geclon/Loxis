package com.gw7.netbridge.health.sensors

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.LocationManager
import android.os.Build
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveMonitoringCapabilities
import androidx.health.services.client.data.UserActivityState
import com.gw7.netbridge.health.pixel.PixelProbeSensors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.TimeUnit
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.ipc.HealthCapabilities
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.sync.HealthRecord
import com.gw7.netbridge.health.sync.HealthWire
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

data class WatchCapabilitySnapshot(
    val version: Int = 1,
    val manufacturer: String,
    val model: String,
    val device: String,
    val osVersion: String,
    val sdkInt: Int,
    val supportedMeasures: List<String>,
    val supportedSensors: List<String>,
    val samsungTrackers: List<String>,
    val samsungPolicyBlocked: Boolean,
    // Absent in older payloads; empty means a completed public WHS capability query found none.
    val whsPassive: List<String>? = null,
)

object WatchHealthCapabilities {
    private const val PREFS_NAME = "loxis_watch_caps_v1"
    private const val KEY_LAST_FINGERPRINT = "lastFingerprintSha256"
    private const val MAX_PAYLOAD_BYTES = 24 * 1024

    suspend fun probe(
        context: Context, client: HealthPlatformClient,
        passiveSnapshot: PassiveMonitoringCapabilities? = null,
    ): WatchCapabilitySnapshot {
        val app = context.applicationContext
        val detected = client.capabilities()
        val samsungWatch = Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        val caps = if (samsungWatch) detected else detected.copy(samsung = emptySet(), samsungDiscoveryFailure = null)
        val sensorManager = app.getSystemService(SensorManager::class.java)
        val pm = app.packageManager

        val supportedSensors = mutableListOf<String>()
        if (sensorManager != null) {
            if (sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null) supportedSensors += "accelerometer"
            if (sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE) != null) supportedSensors += "heartRate"
            if (sensorManager.getDefaultSensor(Sensor.TYPE_HEART_BEAT) != null) supportedSensors += "heartBeat"
            if (sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE) != null) supportedSensors += "barometer"
            if (sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT) != null) supportedSensors += "ambientLight"
            if (sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null) supportedSensors += "stepCounter"
            if (sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null) supportedSensors += "gyroscope"
            if (sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null) supportedSensors += "magnetometer"
            supportedSensors += PixelProbeSensors.discover(sensorManager).keys.mapNotNull { it.capability }
        }
        val hasGps = runCatching { pm.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS) }.getOrDefault(false)
        if (hasGps) supportedSensors += "gps"
        if (hasGps && hasDualFrequencyGnss(app)) supportedSensors += "dualFreqGps"
        if (HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS in caps.samsung) supportedSensors += "skinTempContinuous"

        val supportedMeasures = buildSupportedMeasures(caps)

        return WatchCapabilitySnapshot(
            version = 1,
            manufacturer = sanitizeField(Build.MANUFACTURER),
            model = sanitizeField(Build.MODEL),
            device = sanitizeField(Build.DEVICE),
            osVersion = sanitizeField(Build.VERSION.RELEASE),
            sdkInt = Build.VERSION.SDK_INT,
            supportedMeasures = supportedMeasures,
            supportedSensors = supportedSensors.distinct().sorted(),
            samsungTrackers = caps.samsung.sorted(),
            samsungPolicyBlocked = samsungWatch && client.policyBlocked(),
            whsPassive = (passiveSnapshot ?: queryPassive(app))?.let(::passiveCapabilities),
        )
    }

    /** Metadata only: no passive listener registration or additional sampling. */
    private suspend fun queryPassive(context: Context): PassiveMonitoringCapabilities? = try {
        runInterruptible(Dispatchers.IO) {
            HealthServices.getClient(context).passiveMonitoringClient.getCapabilitiesAsync().get(3, TimeUnit.SECONDS)
        }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    internal fun passiveCapabilities(caps: PassiveMonitoringCapabilities): List<String> {
        val types = caps.supportedDataTypesPassiveMonitoring
        return buildList {
            if (DataType.HEART_RATE_BPM in types) add("heartRate")
            if (DataType.STEPS in types || DataType.STEPS_DAILY in types) add("steps")
            if (DataType.DISTANCE in types || DataType.DISTANCE_DAILY in types) add("distance")
            if (DataType.CALORIES in types || DataType.CALORIES_DAILY in types) add("calories")
            if (DataType.FLOORS in types || DataType.FLOORS_DAILY in types) add("floors")
            if (DataType.ELEVATION_GAIN in types || DataType.ELEVATION_GAIN_DAILY in types) add("elevationGain")
            if (UserActivityState.USER_ACTIVITY_ASLEEP in caps.supportedUserActivityStates) add("sleepDetection")
            // WHS 1.1.0 has no public abnormal-heart-rate HealthEvent.Type. Do not infer it from BPM.
        }.sorted()
    }

    internal fun buildSupportedMeasures(caps: HealthCapabilities): List<String> {
        val all = caps.all
        val out = mutableListOf<String>()
        if (HealthTrackers.HEART_RATE_CONTINUOUS in all) out += "heartRate"
        if (HealthTrackers.SPO2_ON_DEMAND in caps.samsung) out += "spo2"
        if (HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND in caps.samsung ||
            HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS in caps.samsung
        ) out += "skinTemp"
        if (HealthTrackers.HEART_BEAT_CONTINUOUS in all || HealthTrackers.HEART_RATE_CONTINUOUS in caps.samsung) {
            out += "hrv"
            out += "stress"
        }
        if (HealthTrackers.BIA_ON_DEMAND in caps.samsung) out += "bia"
        if (caps.hasMultiFrequencyBia) out += "mfbia"
        if (HealthTrackers.ECG_ON_DEMAND in caps.samsung) out += "ecg"
        out += "breathing"
        if (HealthTrackers.SWEAT_LOSS in caps.samsung) out += "sweatLoss"
        if (HealthTrackers.PPG_ON_DEMAND in caps.samsung || HealthTrackers.PPG_CONTINUOUS in caps.samsung) {
            out += "ppgOnDemand"
        }
        return out.distinct().sorted()
    }

    fun toHealthRecord(snapshot: WatchCapabilitySnapshot, nowMs: Long = System.currentTimeMillis()): HealthRecord {
        val payloadBase64 = encodePayload(snapshot)
        // A fingerprint identifies content, not a durable publication occurrence.
        // Returning to the same capabilities must never reuse an existing record ID.
        val id = UUID.randomUUID().toString()
        val measures = snapshot.supportedMeasures.toSet()
        val sensors = snapshot.supportedSensors.toSet()
        val values = linkedMapOf(
            "version" to snapshot.version.toDouble(),
            "sensorCount" to sensors.size.toDouble(),
            "measureCount" to measures.size.toDouble(),
            "hasBarometer" to flag("barometer" in sensors),
            "hasLight" to flag("ambientLight" in sensors),
            "hasGps" to flag("gps" in sensors),
            "hasMfbia" to flag("mfbia" in measures),
            "hasEcg" to flag("ecg" in measures),
            "hasSpo2" to flag("spo2" in measures),
            "hasBia" to flag("bia" in measures),
            "hasSkinTemp" to flag("skinTemp" in measures),
            "hasPpgOnDemand" to flag("ppgOnDemand" in measures),
            "hasSweatLoss" to flag("sweatLoss" in measures),
        )
        return HealthRecord(
            id = id,
            kind = HealthWire.WATCH_CAPABILITIES_V1,
            startMs = nowMs,
            endMs = nowMs,
            values = values,
            source = "wear",
            quality = "measured",
            payloadBase64 = payloadBase64,
        )
    }

    suspend fun publishIfChanged(
        context: Context,
        client: HealthPlatformClient,
        store: HealthRecordStore,
        nowMs: Long = System.currentTimeMillis(),
        passiveSnapshot: PassiveMonitoringCapabilities? = null,
        mayCommit: () -> Boolean = { true },
    ): Boolean {
        if (!mayCommit() || !store.settings().enabled) return false
        val snapshot = probe(context, client, passiveSnapshot)
        return publishSnapshotIfChanged(context, snapshot, store, nowMs, mayCommit)
    }

    internal suspend fun publishSnapshotIfChanged(
        context: Context,
        snapshot: WatchCapabilitySnapshot,
        store: HealthRecordStore,
        nowMs: Long = System.currentTimeMillis(),
        mayCommit: () -> Boolean = { true },
    ): Boolean {
        val fp = fingerprint(snapshot)
        // Queue, last fingerprint and latest metadata commit together. Concurrent
        // probes cannot both publish an unchanged snapshot, and revocation rolls back.
        return store.publishCapabilities(toHealthRecord(snapshot, nowMs), fp, mayCommit)
    }

    fun clearPublishedCache(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_LAST_FINGERPRINT).apply()
    }

    fun encodePayload(snapshot: WatchCapabilitySnapshot): String {
        val json = JSONObject()
            .put("version", snapshot.version)
            .put("manufacturer", snapshot.manufacturer)
            .put("model", snapshot.model)
            .put("device", snapshot.device)
            .put("osVersion", snapshot.osVersion)
            .put("sdkInt", snapshot.sdkInt)
            .put("supportedMeasures", JSONArray(snapshot.supportedMeasures))
            .put("supportedSensors", JSONArray(snapshot.supportedSensors))
            .put("samsungTrackers", JSONArray(snapshot.samsungTrackers))
            .put("samsungPolicyBlocked", snapshot.samsungPolicyBlocked)
        snapshot.whsPassive?.let { json.put("whsPassive", JSONArray(it.distinct().sorted())) }
        val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= MAX_PAYLOAD_BYTES) { "Watch capability payload exceeds $MAX_PAYLOAD_BYTES bytes" }
        return Base64.getEncoder().encodeToString(bytes)
    }

    fun decodePayload(payloadBase64: String): WatchCapabilitySnapshot {
        val bytes = Base64.getDecoder().decode(payloadBase64)
        require(bytes.size <= MAX_PAYLOAD_BYTES) { "Watch capability payload exceeds $MAX_PAYLOAD_BYTES bytes" }
        val obj = JSONObject(String(bytes, StandardCharsets.UTF_8))
        return WatchCapabilitySnapshot(
            version = obj.getInt("version"),
            manufacturer = obj.getString("manufacturer"),
            model = obj.getString("model"),
            device = obj.getString("device"),
            osVersion = obj.getString("osVersion"),
            sdkInt = obj.getInt("sdkInt"),
            supportedMeasures = obj.getJSONArray("supportedMeasures").toStringList(),
            supportedSensors = obj.getJSONArray("supportedSensors").toStringList(),
            samsungTrackers = obj.getJSONArray("samsungTrackers").toStringList(),
            samsungPolicyBlocked = obj.getBoolean("samsungPolicyBlocked"),
            whsPassive = if (!obj.has("whsPassive") || obj.isNull("whsPassive")) null
                else obj.getJSONArray("whsPassive").toStringList(),
        )
    }

    internal fun fingerprint(snapshot: WatchCapabilitySnapshot): String {
        val bytes = encodePayload(snapshot).toByteArray(StandardCharsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun hasDualFrequencyGnss(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            val lm = context.getSystemService(LocationManager::class.java) ?: return false
            val caps = lm.gnssCapabilities
            // Android 11+ exposes GnssCapabilities; dual-frequency / multi-band support is
            // surfaced via hasLowPowerMode / hasSatellitePvt / hasMsa on newer APIs, or
            // via reflection on hasDualFrequency / hasNavigationMessages when present.
            val method = caps.javaClass.methods.firstOrNull {
                it.parameterCount == 0 && (it.name == "hasDualFrequency" || it.name == "hasGnssAntennaInfo")
            }
            (method?.invoke(caps) as? Boolean) ?: false
        }.getOrDefault(false)
    }

    private fun sanitizeField(raw: String?): String =
        (raw ?: "unknown").trim().replace(Regex("[^A-Za-z0-9 ._\\-/+]"), "").take(64).ifEmpty { "unknown" }

    private fun flag(present: Boolean): Double = if (present) 1.0 else 0.0

    private fun JSONArray.toStringList(): List<String> =
        List(length()) { i -> getString(i) }
}
