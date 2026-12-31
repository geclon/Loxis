package com.gw7.netbridge.health.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveMonitoringCapabilities
import androidx.health.services.client.data.UserActivityState
import com.gw7.netbridge.health.pixel.PixelProbeSensors
import java.util.Base64
import java.util.UUID
import java.nio.ByteBuffer
import org.json.JSONObject
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
import com.gw7.netbridge.health.ipc.HealthCapabilities
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.sync.HealthWire
import com.gw7.netbridge.health.sync.HealthWatchSync
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class WatchHealthCapabilitiesTest {
    private lateinit var ctx: Context
    private lateinit var store: HealthRecordStore

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        WatchHealthCapabilities.clearPublishedCache(ctx)
        store = HealthRecordStore(ctx)
        runBlocking { store.configure(HealthSettings(), 1_000_000L) }
    }

    @After
    fun tearDown() {
        WatchHealthCapabilities.clearPublishedCache(ctx)
        HealthRecordStore.closeForTest(ctx)
    }

    @Test
    fun encodeAndDecodePayloadRoundTripsAndValidatesOnWire() {
        val snapshot = WatchCapabilitySnapshot(
            version = 1,
            manufacturer = "Samsung",
            model = "Galaxy Watch7",
            device = "freshbl",
            osVersion = "14",
            sdkInt = 34,
            supportedMeasures = listOf("bia", "breathing", "ecg", "heartRate", "mfbia", "ppgOnDemand", "skinTemp", "spo2"),
            supportedSensors = listOf("accelerometer", "ambientLight", "barometer", "gps", "heartRate"),
            samsungTrackers = listOf(HealthTrackers.ECG_ON_DEMAND, HealthTrackers.PPG_ON_DEMAND, HealthTrackers.SPO2_ON_DEMAND),
            samsungPolicyBlocked = false,
        )

        val encoded = WatchHealthCapabilities.encodePayload(snapshot)
        val decoded = WatchHealthCapabilities.decodePayload(encoded)
        assertEquals(snapshot, decoded)

        val record = WatchHealthCapabilities.toHealthRecord(snapshot, nowMs = 1_700_000_000_000L)
        assertEquals(HealthWire.WATCH_CAPABILITIES_V1, record.kind)
        assertEquals("wear", record.source)
        assertEquals("measured", record.quality)
        assertEquals(1.0, record.values["version"])
        assertEquals(1.0, record.values["hasBarometer"])
        assertEquals(1.0, record.values["hasLight"])
        assertEquals(1.0, record.values["hasMfbia"])
        assertEquals(1.0, record.values["hasPpgOnDemand"])

        val wireJson = HealthWire.encodeRecord(record)
        assertEquals(record, HealthWire.decodeRecord(wireJson))
    }

    @Test
    fun buildSupportedMeasuresMapsSamsungAndPublicTrackers() {
        val caps = HealthCapabilities(
            samsung = setOf(
                HealthTrackers.HEART_RATE_CONTINUOUS,
                HealthTrackers.SPO2_ON_DEMAND,
                HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS,
                HealthTrackers.MF_BIA_ON_DEMAND,
                HealthTrackers.ECG_ON_DEMAND,
                HealthTrackers.SWEAT_LOSS,
                HealthTrackers.PPG_ON_DEMAND,
            ),
            public = setOf(HealthTrackers.ACCELEROMETER_CONTINUOUS),
        )
        val measures = WatchHealthCapabilities.buildSupportedMeasures(caps)
        assertTrue("heartRate" in measures)
        assertTrue("spo2" in measures)
        assertTrue("skinTemp" in measures)
        assertTrue("hrv" in measures)
        assertTrue("stress" in measures)
        assertTrue("mfbia" in measures)
        assertTrue("ecg" in measures)
        assertTrue("sweatLoss" in measures)
        assertTrue("ppgOnDemand" in measures)
        assertTrue("breathing" in measures)
    }

    @Test
    fun publishSnapshotIfChangedDeduplicatesUnchangedSnapshotsAndRespectsConsent() = runBlocking {
        val snapshot = WatchCapabilitySnapshot(
            version = 1,
            manufacturer = "Samsung",
            model = "Watch",
            device = "watch",
            osVersion = "14",
            sdkInt = 34,
            supportedMeasures = listOf("breathing", "heartRate"),
            supportedSensors = listOf("accelerometer", "barometer"),
            samsungTrackers = emptyList(),
            samsungPolicyBlocked = false,
        )

        val now = System.currentTimeMillis()
        // Consent disabled -> never publishes.
        assertFalse(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, snapshot, store, nowMs = now))
        assertTrue(store.pending(10).isEmpty())

        // Enable consent -> publishes once, then deduplicates identical fingerprint.
        store.configure(HealthSettings(enabled = true), now - 5_000L)
        assertTrue(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, snapshot, store, nowMs = now))
        assertFalse(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, snapshot, store, nowMs = now + 500L))
        assertEquals(1, store.pending(10).size)

        // Changed capability -> publishes new record.
        val updated = snapshot.copy(supportedMeasures = listOf("breathing", "ecg", "heartRate"))
        assertTrue(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, updated, store, nowMs = now + 1_000L))
        assertEquals(2, store.pending(10).size)
    }

    @Test
    fun probeDetectsAddedHardwareSensors() = runBlocking {
        val manager = shadowOf(ctx.getSystemService(SensorManager::class.java))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_PRESSURE))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_LIGHT))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_STEP_COUNTER))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_GYROSCOPE))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_MAGNETIC_FIELD))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT))
        // A colliding numeric vendor ID alone is NOT proof of capability.
        manager.addSensor(ShadowSensor.newInstance(PixelProbeSensors.HEART_RATE_EXTENDED))

        val client = com.gw7.netbridge.health.ipc.HealthPlatformClient(ctx)
        val snapshot = WatchHealthCapabilities.probe(ctx, client, PassiveMonitoringCapabilities(emptySet(), emptySet(), emptySet(), emptySet()))
        assertTrue("barometer" in snapshot.supportedSensors)
        assertTrue("ambientLight" in snapshot.supportedSensors)
        assertTrue("stepCounter" in snapshot.supportedSensors)
        assertTrue("gyroscope" in snapshot.supportedSensors)
        assertTrue("magnetometer" in snapshot.supportedSensors)
        assertTrue("offBodyDetect" in snapshot.supportedSensors)
        assertFalse("heartRateExtended" in snapshot.supportedSensors)
        assertEquals(emptyList<String>(), snapshot.whsPassive)
    }

    @Test
    fun optionalPassiveCapabilitiesAreBackwardCompatibleAndPartOfFingerprint() {
        val legacy = WatchCapabilitySnapshot(
            manufacturer = "Google", model = "Watch", device = "watch",
            osVersion = "16", sdkInt = 36, supportedMeasures = listOf("breathing"),
            supportedSensors = listOf("heartRateExtended", "publicSkinTemp"),
            samsungTrackers = emptyList(), samsungPolicyBlocked = false,
        )
        val encoded = WatchHealthCapabilities.encodePayload(legacy)
        val json = JSONObject(String(Base64.getDecoder().decode(encoded), Charsets.UTF_8))
        assertFalse(json.has("whsPassive"))
        assertEquals(null, WatchHealthCapabilities.decodePayload(encoded).whsPassive)

        val empty = legacy.copy(whsPassive = emptyList())
        assertEquals(empty, WatchHealthCapabilities.decodePayload(WatchHealthCapabilities.encodePayload(empty)))
        assertFalse(WatchHealthCapabilities.fingerprint(legacy) == WatchHealthCapabilities.fingerprint(empty))

        val known = legacy.copy(whsPassive = listOf("heartRate", "steps"))
        assertEquals(known, WatchHealthCapabilities.decodePayload(WatchHealthCapabilities.encodePayload(known)))
        assertEquals(WatchHealthCapabilities.fingerprint(known),
            WatchHealthCapabilities.fingerprint(known.copy(whsPassive = listOf("steps", "heartRate", "steps"))))
        assertFalse(WatchHealthCapabilities.fingerprint(empty) == WatchHealthCapabilities.fingerprint(known))
        assertFalse("hrv" in known.supportedMeasures)
        assertFalse("skinTemp" in known.supportedMeasures)
    }

    @Test
    fun passiveTokensComeOnlyFromPublicAdvertisedTypesAndStates() {
        val caps = PassiveMonitoringCapabilities(
            setOf(DataType.HEART_RATE_BPM, DataType.STEPS_DAILY, DataType.DISTANCE, DataType.CALORIES_DAILY,
                DataType.FLOORS, DataType.ELEVATION_GAIN_DAILY),
            emptySet(), emptySet(), setOf(UserActivityState.USER_ACTIVITY_ASLEEP),
        )
        assertEquals(listOf("calories", "distance", "elevationGain", "floors", "heartRate", "sleepDetection", "steps"),
            WatchHealthCapabilities.passiveCapabilities(caps))
        assertEquals(emptyList<String>(), WatchHealthCapabilities.passiveCapabilities(
            PassiveMonitoringCapabilities(emptySet(), setOf(DataType.STEPS_DAILY), emptySet(), emptySet()),
        ))
    }

    private fun pixelSnapshot(passive: List<String>?): WatchCapabilitySnapshot =
        WatchCapabilitySnapshot(manufacturer = "Google", model = "Pixel Watch 2", device = "aurora",
            osVersion = "16", sdkInt = 36, supportedMeasures = listOf("breathing", "heartRate"),
            supportedSensors = listOf("accelerometer", "heartRate"), samsungTrackers = emptyList(),
            samsungPolicyBlocked = false, whsPassive = passive)

    @Test
    fun offlineKnownUnknownKnownTransitionsAreUniqueEvenAtSameTimestamp() = runBlocking {
        val now = System.currentTimeMillis()
        store.configure(HealthSettings(enabled = true), now - 1_000L)
        val a = pixelSnapshot(listOf("heartRate", "steps"))
        val b = pixelSnapshot(null)
        assertTrue(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, a, store, now))
        assertFalse(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, a, store, now))
        assertTrue(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, b, store, now))
        assertTrue(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, a, store, now))
        val pending = store.pending(10)
        assertEquals(3, pending.size)
        assertEquals(3, pending.map { it.id }.distinct().size)
        assertEquals(listOf(a, b, a), pending.map { WatchHealthCapabilities.decodePayload(checkNotNull(it.payloadBase64)) })
        assertEquals(pending[0].payloadBase64, pending[2].payloadBase64)
        assertFalse(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, a, store, now))
    }

    @Test
    fun acknowledgedKnownUnknownKnownDoesNotReuseAnyAcknowledgedOccurrence() = runBlocking {
        val now = System.currentTimeMillis()
        store.configure(HealthSettings(enabled = true), now - 1_000L)
        val known = pixelSnapshot(listOf("heartRate"))
        val unknown = pixelSnapshot(null)
        val ids = mutableListOf<String>()
        for (snapshot in listOf(known, unknown, known)) {
            assertTrue(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, snapshot, store, now))
            val pending = store.pending(10).single()
            ids += pending.id
            assertTrue(store.acknowledgePeer("phone", pending.id))
            assertTrue(store.pending(10).isEmpty())
        }
        assertEquals(3, ids.distinct().size)
        assertFalse(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, known, store, now))
        assertTrue(store.pending(10).isEmpty())
    }

    @Test
    fun authorizedReplayCoalescesPendingThenCreatesNewOccurrenceOnlyForNewRequest() = runBlocking {
        val now = System.currentTimeMillis()
        store.configure(HealthSettings(enabled = true), now - 1_000L)
        val known = pixelSnapshot(listOf("heartRate"))
        val request = UUID.randomUUID().toString()
        assertEquals(HealthRecordStore.CapabilityReplay.NEED_SNAPSHOT, store.replayCapabilities("approvalA", request) { true })
        assertTrue(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, known, store, now))
        val initial = store.pending(10).single()
        assertEquals(HealthRecordStore.CapabilityReplay.ACCEPTED, store.replayCapabilities("approvalA", request) { true })
        assertEquals(initial, store.pending(10).single())
        assertTrue(store.acknowledgePeer("phone", initial.id))
        assertEquals(HealthRecordStore.CapabilityReplay.ACCEPTED, store.replayCapabilities("approvalA", request) { true })
        assertTrue(store.pending(10).isEmpty())

        val upgradedPhone = UUID.randomUUID().toString()
        assertEquals(HealthRecordStore.CapabilityReplay.QUEUED, store.replayCapabilities("approvalA", upgradedPhone) { true })
        val replayed = store.pending(10).single()
        assertFalse(initial.id == replayed.id)
        assertEquals(initial.payloadBase64, replayed.payloadBase64)
        assertFalse(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, known, store, now))
        assertTrue(store.acknowledgePeer("phone", replayed.id))
        assertEquals(HealthRecordStore.CapabilityReplay.ACCEPTED, store.replayCapabilities("approvalA", upgradedPhone) { true })
        assertTrue(store.pending(10).isEmpty())
    }

    @Test
    fun replayChecksRevocationWithinWriterAndIsBoundedWithoutRawRecordReplay() = runBlocking {
        val now = System.currentTimeMillis()
        store.configure(HealthSettings(enabled = true), now - 1_000L)
        assertTrue(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, pixelSnapshot(emptyList()), store, now))
        assertTrue(store.acknowledgePeer("phone", store.pending(10).single().id))
        val nonce = UUID.randomUUID().toString()
        var checks = 0
        assertEquals(HealthRecordStore.CapabilityReplay.REJECTED, store.replayCapabilities("approvalA", nonce) { ++checks == 1 })
        assertTrue(store.pending(10).isEmpty())
        repeat(4) { n ->
            val id = if (n == 0) nonce else UUID.randomUUID().toString()
            assertEquals(HealthRecordStore.CapabilityReplay.QUEUED, store.replayCapabilities("approvalA", id) { true })
            val record = store.pending(10).single()
            assertEquals(HealthWire.WATCH_CAPABILITIES_V1, record.kind)
            assertTrue(store.acknowledgePeer("phone", record.id))
        }
        assertEquals(HealthRecordStore.CapabilityReplay.REJECTED,
            store.replayCapabilities("approvalA", UUID.randomUUID().toString()) { true })
        assertTrue(store.pending(10).isEmpty())
        store.clear()
        assertEquals(HealthRecordStore.CapabilityReplay.NEED_SNAPSHOT,
            store.replayCapabilities("approvalB", UUID.randomUUID().toString()) { true })
    }

    @Test
    fun replayControlIsPinnedAndOldPeerTokensCannotRequestOrReadAfterApprovalSwitch() {
        val now = System.currentTimeMillis()
        val a = Any()
        val b = Any()
        val again = Any()
        val request = UUID.randomUUID()
        val command = ByteBuffer.allocate(17).put(8.toByte())
            .putLong(request.mostSignificantBits).putLong(request.leastSignificantBits).array()
        runBlocking {
            store.configure(HealthSettings(enabled = true), now - 1_000)
            assertTrue(WatchHealthCapabilities.publishSnapshotIfChanged(ctx, pixelSnapshot(listOf("steps")), store, now))
        }
        HealthWatchSync.setEnabled(ctx, false)
        HealthWatchSync.connected(ctx, a, "phoneA") {}
        try {
            assertFalse(HealthWatchSync.control(ctx, "phoneA", command))
            assertTrue(HealthWatchSync.setEnabled(ctx, true, "phoneA"))
            val oldToken = checkNotNull(HealthWatchSync.activityToken(ctx, "phoneA"))
            assertFalse(HealthWatchSync.control(ctx, "phoneA", ByteArray(17).also { it[0] = 8 }, oldToken))
            assertTrue(HealthWatchSync.control(ctx, "phoneA", command, oldToken))
            val initial = runBlocking { store.pending(10).single() }
            runBlocking { assertTrue(store.acknowledgePeer("phoneA", initial.id)) }
            HealthWatchSync.disconnected(a)
            HealthWatchSync.connected(ctx, b, "phoneB") {}
            assertFalse(HealthWatchSync.control(ctx, "phoneB", command))
            assertFalse(HealthWatchSync.control(ctx, "phoneA", command, oldToken))
            assertTrue(HealthWatchSync.setEnabled(ctx, true, "phoneB"))
            assertFalse(HealthWatchSync.control(ctx, "phoneA", command))
            assertTrue(HealthWatchSync.control(ctx, "phoneB", command))
            val second = runBlocking { store.pending(10).single() }
            assertFalse(initial.id == second.id)
            assertEquals(initial.payloadBase64, second.payloadBase64)
            runBlocking { assertTrue(store.acknowledgePeer("phoneB", second.id)) }

            HealthWatchSync.disconnected(b)
            HealthWatchSync.connected(ctx, again, "phoneA") {}
            assertFalse(HealthWatchSync.control(ctx, "phoneA", command, oldToken))
            assertFalse(HealthWatchSync.control(ctx, "phoneA", command))
            assertTrue(HealthWatchSync.setEnabled(ctx, true, "phoneA"))
            assertTrue(HealthWatchSync.control(ctx, "phoneA", command))
            val third = runBlocking { store.pending(10).single() }
            assertEquals(3, listOf(initial.id, second.id, third.id).distinct().size)
            assertEquals(initial.payloadBase64, third.payloadBase64)
            assertTrue(HealthWatchSync.control(ctx, "phoneA", byteArrayOf(3, 0))) // unchanged legacy rewind
            assertFalse(HealthWatchSync.control(ctx, "phoneB", command))
        } finally {
            HealthWatchSync.setEnabled(ctx, false)
            HealthWatchSync.disconnected(a)
            HealthWatchSync.disconnected(b)
            HealthWatchSync.disconnected(again)
            runBlocking { store.configure(HealthSettings(), System.currentTimeMillis()) }
        }
    }
}
