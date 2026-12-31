package com.gw7.netbridge.health.sync

import android.bluetooth.BluetoothGattCharacteristic as Ch
import android.content.Context
import android.app.NotificationManager
import android.os.Looper
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
import com.gw7.netbridge.health.background.HeartRateMode
import com.gw7.netbridge.health.measure.MeasurementActivity
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows.shadowOf
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[34])
class HealthWireTest {
    val id="00000000-0000-4000-8000-000000000001"
    val row=HealthRecord(id,"heartRate",1,2,mapOf("bpm" to 72.0),"wear","measured")
    val json="""{"records":[{"endMs":2,"id":"00000000-0000-4000-8000-000000000001","kind":"heartRate","quality":"measured","source":"wear","startMs":1,"values":{"bpm":72}}],"type":"records","v":1}"""
    @Test fun identicalGoldenBytes() {
        assertEquals(json,HealthWire.records(row).decodeToString())
        assertEquals(row,HealthWire.decodeRecord(HealthWire.encodeRecord(row)))
        assertTrue(HealthWire.isAck(HealthWire.ack(id),id))
        assertFalse(HealthWire.isAck(HealthWire.ack(id),id.replace("1","2")))
    }

    @Test fun pixelAttributionOnlyLabelsMeasuredNativeRowsFromARecognizedWatch() {
        val recorded = HealthWire.withRecordingWatch(row, "Google", "Pixel Watch 2")
        assertEquals(2.0, recorded.values["pixelWatchGeneration"] ?: 0.0, 0.0)
        assertEquals(recorded, HealthWire.decodeRecord(HealthWire.encodeRecord(recorded)))
        assertEquals(row, HealthWire.withRecordingWatch(row, "Samsung", "Pixel Watch 2"))
        assertEquals(row, HealthWire.withRecordingWatch(row, "Google", "Pixel 8"))
        val estimate = row.copy(quality = "estimated")
        assertEquals(estimate, HealthWire.withRecordingWatch(estimate, "Google", "Pixel Watch 2"))
        assertThrows(IllegalArgumentException::class.java) {
            HealthWire.validate(recorded.copy(values = recorded.values + ("pixelWatchGeneration" to 2.5)))
        }
    }
    @Test fun samsungMeasurementsAndRealSizedPayloadsRoundTrip() {
        for (kind in HealthWire.measures) {
            val record = row.copy(kind=kind,source="samsung")
            assertEquals(record,HealthWire.decodeRecord(HealthWire.encodeRecord(record)))
        }
        for ((kind, bytes) in listOf("ecg" to 12500,"ecg" to 15000,"ppg" to 10240)) {
            val payload = java.util.Base64.getEncoder().encodeToString(ByteArray(bytes) { it.toByte() })
            val record = row.copy(kind=kind,source="samsung",payloadBase64=payload)
            assertEquals(record,HealthWire.decodeRecord(HealthWire.encodeRecord(record)))
            assertTrue(HealthWire.records(record).size < HealthWire.MAX_BYTES)
        }
    }
    private fun fullEcg(start: Long) = row.copy(kind = "ecg", source = "samsung", startMs = start, endMs = start + 30_000,
        values = mapOf("durationSec" to 30.0, "sampleRateHz" to 500.0, "bpm" to 199.99999999999997),
        payloadBase64 = "/".repeat(40_000)) // 15,000 little-endian -1 samples (max slash-escaping stress).

    @Test fun fullRateEcgHasAStrictStandaloneEnvelopeWithinExistingCap() {
        val r = fullEcg(Long.MAX_VALUE - 30_000L)
        val encoded = HealthWire.encodeRecord(r)
        assertEquals(40_247, encoded.toByteArray().size)
        assertEquals(40_284, HealthWire.records(r).size)
        assertTrue(HealthWire.records(r).size <= HealthWire.MAX_BYTES)
        assertEquals(r, HealthWire.decodeRecord(encoded))
        assertThrows(IllegalArgumentException::class.java) { HealthWire.records(listOf(row, r)) }
        for (bad in listOf(r.copy(kind = "ppg"), r.copy(source = "manual"), r.copy(quality = "estimated"),
            r.copy(endMs = r.endMs - 1), r.copy(values = r.values + ("durationSec" to 25.0)),
            r.copy(values = r.values + ("sampleRateHz" to 250.0)), r.copy(values = r.values + ("extra" to 0.0)),
            r.copy(values = r.values + ("bpm" to 201.0)), r.copy(payloadBase64 = null),
            r.copy(payloadBase64 = "/".repeat(32_768)), r.copy(payloadBase64 = "/".repeat(39_996)),
            r.copy(payloadBase64 = "AAAA".repeat(9_999) + "AAA="), r.copy(payloadBase64 = "/".repeat(40_004))))
            assertThrows(IllegalArgumentException::class.java) { HealthWire.encodeRecord(bad) }
    }

    @Test fun settingsCannotGrantSharing() {
        val json = """{"v":1,"requestId":"$id","type":"settings","settings":{"hr":"CONTINUOUS","stress":"MANUAL_ONLY","sleep":1,"oxygen":1,"temperature":0,"start":23,"end":7,"high":120,"low":0}}"""
        val proposed = HealthWire.remote(json.toByteArray()).settings!!
        assertFalse(proposed.enabled || proposed.rawPpg || proposed.passive)
        assertTrue(proposed.overnight && proposed.sleepSpo2 && proposed.highAlert)
        assertFalse(proposed.sleepSkinTemp)
        for (bad in listOf(json.replace("120","90"),json.replace("23","7"),json.replace("120","120,\"raw\":1")))
            assertThrows(IllegalArgumentException::class.java) { HealthWire.remote(bad.toByteArray()) }
    }
    @Test fun sleepWireChecksTimelineOriginMetricBoundsAndLittleEndianBeatTuples() {
        fun b64(vararg v: Int) = java.util.Base64.getEncoder().encodeToString(v.map { it.toByte() }.toByteArray())
        val values = mapOf("sessionMs" to 60_000.0, "accSamples" to 675.0, "motionVariance" to 0.1)
        val ep = row.copy(kind = "sleepEpoch", startMs = 90_000, endMs = 120_000, values = values,
            payloadBase64 = b64(0, 0, 44, 1, 47, 117, 208, 7))
        val end = row.copy(kind = "sleepSession", startMs = 60_000, endMs = 120_000, values = mapOf("epochs" to 2.0))
        val gap = ep.copy(quality = "unknown", values = mapOf("sessionMs" to 60_000.0, "accSamples" to 0.0), payloadBase64 = null)
        val marker = end.copy(values = end.values + mapOf("preEpochs" to 1.0, "bedMs" to 91_000.0,
            "batteryStart" to 83.0, "batteryEnd" to 80.0, "lockMs" to 25.0))
        assertEquals(end, HealthWire.legacySleep(marker))
        for (r in listOf(ep, end, marker, gap)) assertEquals(r, HealthWire.decodeRecord(HealthWire.encodeRecord(r)))
        for (bad in listOf(
            ep.copy(startMs = 90_001), ep.copy(endMs = 120_001), ep.copy(values = values + ("sessionMs" to 120_000.0)),
            ep.copy(values = values + ("sessionMs" to 60_000.5)), ep.copy(values = values + ("accSamples" to 674.0)),
            ep.copy(values = values + ("accSamples" to 751.0)), ep.copy(values = values + ("hrMinBpm" to 29.0)),
            ep.copy(values = values + ("motionVariance" to 120_001.0)),
            end.copy(startMs = 9_007_199_254_770_000, endMs = 9_007_199_254_830_000),
            ep.copy(values = values + ("sdnnMs" to -1.0)), ep.copy(values = values + ("fakeMetric" to 1.0)),
            ep.copy(source = "samsung"), ep.copy(quality = "estimated"), gap.copy(payloadBase64 = ep.payloadBase64),
            ep.copy(payloadBase64 = b64(48, 117, 44, 1)), ep.copy(payloadBase64 = b64(1, 0, 43, 1)),
            ep.copy(payloadBase64 = b64(1, 0, 44, 1, 1, 0, 44, 1)), ep.copy(payloadBase64 = "AAAA"),
            ep.copy(payloadBase64 = java.util.Base64.getEncoder().encodeToString(ByteArray(516))),
            end.copy(values = mapOf("epochs" to 1.0)), end.copy(endMs = 60_000 + 1_441L * 30_000, values = mapOf("epochs" to 1441.0)),
            end.copy(payloadBase64 = ep.payloadBase64)
        )) assertTrue("invalid: $bad", runCatching { HealthWire.encodeRecord(bad) }.isFailure)
    }

    @Test fun onlyNegotiatedPinnedRewindExposesSleepRecordsAndLocalRevocationInvalidatesCursor() {
        val c: Context = RuntimeEnvironment.getApplication()
        val store = HealthRecordStore(c)
        val owner = Any()
        val start = (System.currentTimeMillis() / 30_000 - 2) * 30_000
        val cfg = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
        val ep = row.copy(kind = "sleepEpoch", startMs = start, endMs = start + 30_000,
            values = mapOf("sessionMs" to start.toDouble(), "accSamples" to 0.0), quality = "unknown")
        runBlocking { store.configure(HealthSettings(), start); store.configure(cfg, start); assertTrue(store.append(ep, cfg)) }
        HealthWatchSync.connected(c, owner, "phone") {}
        try {
            assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
            fun rewind(flags: Int) = HealthWatchSync.control(c, "phone", byteArrayOf(3, flags.toByte(), 23, 0))
            assertFalse(HealthWatchSync.control(c, "other", byteArrayOf(3, 2)))
            assertFalse(HealthWatchSync.control(c, "phone", byteArrayOf(3, 4)))
            assertFalse(rewind(16))
            for (legacy in 0..1) {
                assertTrue(rewind(legacy))
                assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 23))
            }
            for (v2 in 2..3) {
                assertTrue(rewind(v2))
                assertEquals(1, HealthWatchSync.read(c, "phone", 23)!!.first().toInt())
            }
            HealthWatchSync.disconnected(owner)
            HealthWatchSync.connected(c, owner, "phone") {}
            assertNull(HealthWatchSync.read(c, "phone", 23))
            assertTrue(rewind(0))
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 23))
            assertTrue(rewind(2))
            assertEquals(1, HealthWatchSync.read(c, "phone", 23)!!.first().toInt())
            // Large-frame opt-in (bit 2) streams up to 500-byte payloads (505-byte ATT frame) at MTU=517.
            val largeRewind = byteArrayOf(3, 6, 5.toByte(), 2) // flags=2|4, mtu=517
            val beatBytes = java.nio.ByteBuffer.allocate(320).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
                for (beat in 0 until 80) { putShort((beat * 100).toShort()); putShort(800.toShort()) }
            }.array()
            val bigEpoch = row.copy(id = java.util.UUID.randomUUID().toString(), kind = "sleepEpoch",
                startMs = start, endMs = start + 30_000,
                values = mapOf("sessionMs" to start.toDouble(), "accSamples" to 700.0, "motionVariance" to 1.5),
                quality = "measured",
                payloadBase64 = java.util.Base64.getEncoder().encodeToString(beatBytes))
            runBlocking { store.acknowledgePeer("phone", ep.id); assertTrue(store.append(bigEpoch, cfg)) }
            assertTrue(HealthWatchSync.control(c, "phone", largeRewind))
            assertEquals(505, HealthWatchSync.read(c, "phone", 517)!!.size)
            // Legacy rewind (flags=2, no bit 2) still caps at 176-byte payload (181-byte ATT frame).
            assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 2, 5.toByte(), 2)))
            assertEquals(181, HealthWatchSync.read(c, "phone", 517)!!.size)
            runBlocking { store.configure(cfg.copy(sleepV2 = false), System.currentTimeMillis()) }
            assertNull(HealthWatchSync.read(c, "phone", 23))
            assertTrue(rewind(2))
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 23))
        } finally { HealthWatchSync.setEnabled(c, false); HealthWatchSync.disconnected(owner) }
    }

    @Test fun rejectsBadData(){
        for(r in listOf(row.copy(id="watch"),row.copy(values=mapOf("x" to Double.NaN)),
            row.copy(startMs=10),row.copy(payloadBase64="AA=="),row.copy(kind="ecg",payloadBase64="AA=="),
            row.copy(kind="ppg",payloadBase64="A".repeat(32772)))) assertTrue(runCatching {HealthWire.encodeRecord(r)}.isFailure)
        val text=HealthWire.encodeRecord(row)
        for(bad in listOf(text+"x",text.replace("\"endMs\":2","\"endMs\":2,\"endMs\":3"),text.replace("\"bpm\":72","\"bpm\":\"72\"")))
            assertTrue(runCatching {HealthWire.decodeRecord(bad)}.isFailure)
    }
    @Test fun mtu23Then185RewindAndDurableAck() {
        val c:Context=RuntimeEnvironment.getApplication();val owner=Any()
        val store=com.gw7.netbridge.health.background.HealthRecordStore(c)
        val now=System.currentTimeMillis()
        kotlinx.coroutines.runBlocking {
            store.configure(com.gw7.netbridge.health.background.HealthSettings(enabled=true),now-1000)
            assertTrue(store.append(row.copy(startMs=now,endMs=now)))
        }
        val wanted=HealthWire.records(row.copy(startMs=now,endMs=now));var signaled=false
        HealthWatchSync.connected(c,owner,"phone"){signaled=true}
        try {
            assertTrue(HealthWatchSync.setEnabled(c,true,"phone"))
            val main=org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            main.idleFor(java.time.Duration.ofMillis(599))
            assertFalse(signaled)
            main.idleFor(java.time.Duration.ofMillis(1))
            repeat(100){if(!signaled){Thread.sleep(10);main.idle()}}
            assertTrue(signaled)
            assertNull(HealthWatchSync.read(c,"other",23))
            for(mtu in listOf(23,185)) {
                assertTrue(HealthWatchSync.control(c,"phone",byteArrayOf(3,0)))
                val got=java.io.ByteArrayOutputStream();var at=0
                while(at<wanted.size){
                    val b=HealthWatchSync.read(c,"phone",mtu)!!
                    assertEquals(1,b[0].toInt());assertTrue(b.size<=mtu-2)
                    assertEquals(at,(b[1].toInt() and 255) or ((b[2].toInt() and 255) shl 8))
                    got.write(b,5,b.size-5);at+=b.size-5
                    if(at<wanted.size) assertTrue(HealthWatchSync.control(c,"phone",byteArrayOf(1,at.toByte(),(at shr 8).toByte())))
                }
                assertArrayEquals(wanted,got.toByteArray())
            }
            assertFalse(HealthWatchSync.control(c,"phone",ByteArray(17){2}))
            assertEquals(1,kotlinx.coroutines.runBlocking {store.pending(2).size})
            val u=java.util.UUID.fromString(id)
            val proof=java.nio.ByteBuffer.allocate(17).put(2).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array()
            assertTrue(HealthWatchSync.control(c,"phone",proof))
            assertTrue(kotlinx.coroutines.runBlocking {store.pending(2).isEmpty()})
            HealthWatchSync.disconnected(owner);HealthWatchSync.connected(c,owner,"phone"){}
            assertTrue(HealthWatchSync.control(c,"phone",proof))
            assertFalse(HealthWatchSync.control(c,"other",proof))
        } finally {HealthWatchSync.setEnabled(c,false);HealthWatchSync.disconnected(owner)}
    }
    @Test fun rewindLoadsBodyCompositionBeforeAnnouncementAndDrainsNextPage() {
        val c = RuntimeEnvironment.getApplication()
        val owner = Any()
        val store = HealthRecordStore(c)
        val now = System.currentTimeMillis()
        var signals = 0
        runBlocking { store.configure(HealthSettings(enabled = true), now - 1000) }
        HealthWatchSync.connected(c, owner, "phone") { signals++ }
        try {
            assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
            val records = List(17) { index ->
                if (index == 0) row.copy(kind = "bia", startMs = now, endMs = now,
                    values = mapOf("bodyFatPercent" to 22.5, "skeletalMuscleMassKg" to 31.0))
                else row.copy(id = java.util.UUID.randomUUID().toString(), startMs = now, endMs = now)
            }
            runBlocking { records.forEach { assertTrue(store.append(it)) } }
            assertFalse(HealthWatchSync.control(c, "other", byteArrayOf(3, 0)))
            assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 0)))
            for (record in records) {
                val data = java.io.ByteArrayOutputStream()
                val wanted = HealthWire.records(record)
                while (data.size() < wanted.size) {
                    val chunk = HealthWatchSync.read(c, "phone", 185)!!
                    assertEquals(1, chunk.first().toInt())
                    data.write(chunk, 5, chunk.size - 5)
                    if (data.size() < wanted.size) assertTrue(HealthWatchSync.control(c, "phone",
                        byteArrayOf(1, data.size().toByte(), (data.size() shr 8).toByte())))
                }
                assertArrayEquals(wanted, data.toByteArray())
                val uuid = java.util.UUID.fromString(record.id)
                val ack = java.nio.ByteBuffer.allocate(17).put(2).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()
                assertTrue(HealthWatchSync.control(c, "phone", ack))
            }
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 185))
            assertEquals(0, signals)
            HealthWatchSync.syncNow(c)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, signals)
        } finally {
            HealthWatchSync.setEnabled(c, false)
            HealthWatchSync.disconnected(owner)
            HealthRecordStore.closeForTest(c)
        }
    }

    @Test fun rawRequiresBothDevicesAndRevokedCommandsCannotRestoreConsent() {
        val c = RuntimeEnvironment.getApplication()
        val owner = Any()
        val store = HealthRecordStore(c)
        val now = System.currentTimeMillis()
        val original = HealthSettings(enabled = true, overnight = true, rawPpg = true)
        runBlocking {
            store.configure(original, now - 1000)
            assertTrue(store.append(row.copy(kind = "ppg", startMs = now, endMs = now, payloadBase64 = "AA==")))
        }
        HealthWatchSync.connected(c, owner, "phone") {}
        try {
            assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
            fun pull(raw: Byte): Int {
                assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, raw)))
                return HealthWatchSync.read(c, "phone", 185)!!.first().toInt()
            }
            assertEquals(0, pull(1))
            HealthWatchSync.setRawExportEnabled(c, true)
            assertEquals(0, pull(0))
            assertEquals(1, pull(1))
            HealthWatchSync.setRawExportEnabled(c, false)
            assertEquals(0, pull(1))

            val change = HealthWatchSync.RemoteChange(original) { HealthWatchSync.isEnabled(c) }
            HealthWatchSync.setEnabled(c, false)
            runBlocking(change) {
                assertFalse(store.saveProfile(HealthUserProfile(172.0, 67.0, "female", 30)))
                assertTrue(runCatching { store.configure(original.copy(passive = true), now) }.isFailure)
                assertEquals(original, store.settings())
            }
        } finally {
            HealthWatchSync.setEnabled(c, false)
            HealthWatchSync.disconnected(owner)
            HealthRecordStore.closeForTest(c)
        }
    }

    @Test fun confirmedProfileAndSettingsApplyWithLocalConsent() {
        val c = RuntimeEnvironment.getApplication()
        val store = HealthRecordStore(c)
        val owner = Any()
        val main = shadowOf(Looper.getMainLooper())
        fun confirm(json: String) {
            val bytes = json.toByteArray()
            bytes.toList().chunked(120).forEachIndexed { i, chunk ->
                val offset = i * 120
                val flags = (if (i == 0) 1 else 0) or (if (offset + chunk.size == bytes.size) 2 else 0)
                assertTrue(HealthWatchSync.remote(c, owner, "phone",
                    byteArrayOf(flags.toByte(), offset.toByte(), (offset shr 8).toByte()) + chunk.toByteArray()))
            }
            val proof = byteArrayOf(4) + MessageDigest.getInstance("SHA-256").digest(bytes).copyOf(16)
            assertTrue(HealthWatchSync.control(c, "phone", proof))
        }
        fun awaitChange(check: suspend () -> Boolean) {
            repeat(200) {
                main.idle()
                if (runBlocking { check() }) { main.idle(); return }
                Thread.sleep(10)
            }
            fail("Timed out waiting for confirmed watch change")
        }
        runBlocking { store.configure(HealthSettings(enabled = true, passive = true), System.currentTimeMillis() - 1000) }
        HealthWatchSync.connected(c, owner, "phone") {}
        try {
            assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
            confirm("""{"v":1,"requestId":"$id","type":"profile","profile":{"heightCm":172,"weightKg":67,"sex":"female","age":30}}""")
            awaitChange { store.profile() == HealthUserProfile(172.0, 67.0, "female", 30) }
            assertNull(HealthWatchSync.pending.value)
            val nextId = java.util.UUID.randomUUID()
            confirm("""{"v":1,"requestId":"$nextId","type":"settings","settings":{"hr":"MANUAL_ONLY","stress":"MANUAL_ONLY","sleep":0,"oxygen":0,"temperature":1,"start":-1,"end":-1,"high":0,"low":0}}""")
            awaitChange { store.settings().heartRateMode == HeartRateMode.MANUAL_ONLY }
            val settings = runBlocking { store.settings() }
            assertTrue(settings.enabled && settings.passive && settings.sleepSkinTemp)
            assertFalse(settings.rawPpg || settings.sleepSpo2)
            assertNull(HealthWatchSync.pending.value)
        } finally {
            HealthWatchSync.setEnabled(c, false)
            HealthWatchSync.disconnected(owner)
        }
    }

    @Test fun streamPrioritizesVitalsResumesAfterBreathingAndDefersRejectedRows() {
        val c = RuntimeEnvironment.getApplication()
        val store = HealthRecordStore(c)
        val owner = Any()
        val now = System.currentTimeMillis()
        val vital = row.copy(startMs=now,endMs=now)
        fun waveform(n: Int) = vital.copy(id=java.util.UUID.randomUUID().toString(),kind="ecg",
            payloadBase64=java.util.Base64.getEncoder().encodeToString(ByteArray(n) { it.toByte() }))
        val short = waveform(12500)
        val long = waveform(15000)
        runBlocking {
            store.configure(HealthSettings(enabled=true),now-1000)
            for (r in listOf(short,long,vital)) assertTrue(store.append(r))
        }
        HealthWatchSync.connected(c,owner,"phone") {}
        fun send(data: ByteArray) = HealthWatchSync.control(c,"phone",data)
        fun request(kind: String): String {
            val uid = java.util.UUID.randomUUID().toString()
            val data = """{"measurement":"$kind","requestId":"$uid","type":"measure","v":1}""".toByteArray()
            assertTrue(HealthWatchSync.remote(c,owner,"phone",byteArrayOf(3,0,0)+data))
            assertTrue(send(byteArrayOf(4)+MessageDigest.getInstance("SHA-256").digest(data).copyOf(16)))
            return uid
        }
        fun transfer(record: HealthRecord, interrupt: Boolean = false) {
            val expected = HealthWire.records(record)
            val out = java.io.ByteArrayOutputStream()
            repeat((expected.size+175)/176) { index ->
                val frame = HealthWatchSync.read(c,"phone",null)!!
                assertEquals(index*176,(frame[1].toInt() and 255) or ((frame[2].toInt() and 255) shl 8))
                out.write(frame,5,frame.size-5)
                if (interrupt && index == 2) {
                    assertArrayEquals(frame,HealthWatchSync.read(c,"phone",null,22))
                    val old = request("ecg")
                    assertTrue(send(byteArrayOf(5)))
                    val fresh = request("breathing")
                    assertNull(HealthWatchSync.take(old))
                    assertEquals("breathing",HealthWatchSync.take(fresh)?.measurement)
                    assertEquals("breathing",shadowOf(c).nextStartedActivity.getStringExtra(MeasurementActivity.EXTRA_REMOTE_MEASURE))
                }
            }
            assertArrayEquals(expected,out.toByteArray())
        }
        fun ack(record: HealthRecord) {
            val uuid = java.util.UUID.fromString(record.id)
            assertTrue(send(java.nio.ByteBuffer.allocate(17).put(2).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()))
        }
        try {
            assertTrue(HealthWatchSync.setEnabled(c,true,"phone"))
            val rewind = byteArrayOf(3,0,185.toByte(),0)
            assertTrue(send(rewind))
            assertEquals(21,HealthWatchSync.read(c,"phone",23)!!.size)
            assertTrue(send(rewind))
            transfer(vital)
            ack(vital)
            transfer(short,true)
            val late = vital.copy(id=java.util.UUID.randomUUID().toString(),kind="steps",values=mapOf("steps" to 31.0))
            runBlocking { assertTrue(store.append(late)) }
            assertFalse(send(byteArrayOf(6)+ByteArray(16)))
            assertTrue(send(byteArrayOf(6)+MessageDigest.getInstance("SHA-256").digest(HealthWire.records(short)).copyOf(16)))
            transfer(late)
            ack(late)
            transfer(long)
            ack(long)
            assertArrayEquals(byteArrayOf(0),HealthWatchSync.read(c,"phone",null))
            assertTrue(send(rewind))
            assertArrayEquals(byteArrayOf(0),HealthWatchSync.read(c,"phone",null))
            assertEquals(listOf(short),runBlocking { store.pending(16) })
        } finally {
            HealthWatchSync.setEnabled(c,false)
            HealthWatchSync.disconnected(owner)
            HealthRecordStore.closeForTest(c)
        }
    }

    @Test fun authenticatedWorkerRequestIsNotPresentedAfterDisconnect() {
        val app = RuntimeEnvironment.getApplication()
        val owner = Any()
        HealthWatchSync.setEnabled(app, false)
        HealthWatchSync.connected(app, owner, "phone") {}
        try {
            assertTrue(HealthWatchSync.setEnabled(app, true, "phone"))
            val d = """{"measurement":"heartRate","requestId":"$id","type":"measure","v":1}""".toByteArray()
            val confirm = byteArrayOf(4) + MessageDigest.getInstance("SHA-256").digest(d).copyOf(16)
            assertTrue(HealthWatchSync.control(app, "phone", byteArrayOf(5)))
            assertTrue(HealthWatchSync.remote(app, owner, "phone", byteArrayOf(3,0,0) + d))
            assertFalse(HealthWatchSync.control(app, "phone", ByteArray(17){4}))
            assertNull(HealthWatchSync.pending.value)
            val ack = java.util.concurrent.FutureTask<Boolean> { HealthWatchSync.control(app, "phone", confirm) }
            Thread(ack).start()
            assertTrue(ack.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(id, HealthWatchSync.pending.value?.id)
            HealthWatchSync.disconnected(owner)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(HealthWatchSync.pending.value)
            assertNull(shadowOf(app).nextStartedActivity)
            assertTrue(shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
                .none { it.channelId == "loxis_health_remote" })
        } finally {
            HealthWatchSync.setEnabled(app, false)
            HealthWatchSync.disconnected(owner)
        }
    }

    @Test fun addressRotationRequiresTheApprovedBond() {
        assertTrue(HealthWatchSync.matches("bond","bond","alias","bond"))
        assertTrue(HealthWatchSync.matches("bond","alias","bond","bond"))
        assertFalse(HealthWatchSync.matches("old","new","new","new"))
        assertFalse(HealthWatchSync.matches("bond","bond","other",null))
        assertFalse(HealthWatchSync.matches(null,"bond","bond","bond"))
    }
    @Test fun batchRewindPacksUpTo16NonWaveformRecordsAndHandlesSha256BatchAck() {
        val c: Context = RuntimeEnvironment.getApplication()
        val store = HealthRecordStore(c)
        val owner = Any()
        val start = (System.currentTimeMillis() / 30_000 - 20) * 30_000
        val cfg = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
        val epochs = (0 until 18).map { i ->
            row.copy(
                id = java.util.UUID.randomUUID().toString(),
                kind = "sleepEpoch",
                startMs = start + i * 30_000L,
                endMs = start + (i + 1) * 30_000L,
                values = mapOf("sessionMs" to start.toDouble(), "accSamples" to 0.0,
                    "hrMedianBpm" to 65.0, "hrBins" to 2.0),
                quality = "measured"
            )
        }
        val ecg = fullEcg(start).copy(id = java.util.UUID.randomUUID().toString())
        runBlocking {
            store.configure(HealthSettings(), start - 30_000)
            store.configure(cfg, start - 30_000)
            assertTrue(store.appendBatch(epochs + ecg, cfg, notify = false))
        }
        HealthWatchSync.connected(c, owner, "phone") {}
        fun readEnvelope(mtu: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            var total = Int.MAX_VALUE
            while (out.size() < total) {
                val frame = HealthWatchSync.read(c, "phone", mtu)!!
                assertEquals(1, frame[0].toInt())
                assertEquals(out.size(), (frame[1].toInt() and 255) or ((frame[2].toInt() and 255) shl 8))
                val advertised = (frame[3].toInt() and 255) or ((frame[4].toInt() and 255) shl 8)
                if (out.size() != 0) assertEquals(total, advertised)
                total = advertised
                out.write(frame, 5, frame.size - 5)
            }
            return out.toByteArray()
        }
        try {
            assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
            // flags = 2 (sleepV2) | 4 (largeFrames) | 8 (batchRecords) = 14, mtu = 517
            assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 14, 5.toByte(), 2)))
            // ECG has higher priority than sleepV2 and must stay in its own 1-record envelope.
            val ecgBytes = readEnvelope(517)
            assertArrayEquals(HealthWire.records(ecg), ecgBytes)
            val ecgUuid = java.util.UUID.fromString(ecg.id)
            assertTrue(HealthWatchSync.control(c, "phone",
                java.nio.ByteBuffer.allocate(17).put(2).putLong(ecgUuid.mostSignificantBits).putLong(ecgUuid.leastSignificantBits).array()))
            // Build 46494 requests flags 14 | 16. Older clients still receive the same
            // session and measured samples, without extension-only fields or altered IDs.
            val legacyEpochs = epochs.map { it.copy(values = it.values - "hrBins") }
            assertArrayEquals(HealthWire.records(legacyEpochs.take(16)), readEnvelope(517))
            assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 30, 5, 2)))
            // Rewinding before ACK must redeliver; the negotiated extension is present.
            val batchBytes = readEnvelope(517)
            assertTrue(batchBytes.size <= HealthWire.MAX_BATCH_BYTES)
            assertArrayEquals(HealthWire.records(epochs.take(16)), batchBytes)
            val digest = MessageDigest.getInstance("SHA-256").digest(batchBytes).copyOf(16)
            // 0x06 defer must be rejected for multi-record envelopes.
            assertFalse(HealthWatchSync.control(c, "phone", byteArrayOf(6) + digest))
            // Wrong 0x07 digest rejected.
            assertFalse(HealthWatchSync.control(c, "phone", ByteArray(17) { 7 }))
            // Valid 0x07 ACKs all 16 in one SQLite tx.
            val batchAck = byteArrayOf(7) + digest
            assertTrue(HealthWatchSync.control(c, "phone", batchAck))
            assertEquals(2, runBlocking { store.pending(32).size })
            // Remaining 2 epochs come in the next batched envelope.
            val tailBytes = readEnvelope(517)
            assertArrayEquals(HealthWire.records(epochs.drop(16)), tailBytes)
            val tailAck = byteArrayOf(7) + MessageDigest.getInstance("SHA-256").digest(tailBytes).copyOf(16)
            assertTrue(HealthWatchSync.control(c, "phone", tailAck))
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 517))
            assertTrue(runBlocking { store.pending(32).isEmpty() })
            // Idempotent replay of last batch ACK after reconnect succeeds.
            HealthWatchSync.disconnected(owner)
            HealthWatchSync.connected(c, owner, "phone") {}
            assertTrue(HealthWatchSync.control(c, "phone", tailAck))
            assertFalse(HealthWatchSync.control(c, "other", tailAck))
            // Legacy rewind without bit 3 (flags = 2) still sends 1 record at a time.
            runBlocking { assertTrue(store.appendBatch(epochs.take(2), cfg, notify = false)) }
            assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 2, 5.toByte(), 2)))
            assertArrayEquals(HealthWire.records(legacyEpochs[0]), readEnvelope(517))
        } finally {
            HealthWatchSync.setEnabled(c, false)
            HealthWatchSync.disconnected(owner)
            HealthRecordStore.closeForTest(c)
        }
    }
    @Test fun secureAttributeAndExplicitPeerConsent(){
        val ch=HealthGatt.service().getCharacteristic(HealthGatt.mailbox)
        assertEquals(Ch.PERMISSION_READ_ENCRYPTED or Ch.PERMISSION_WRITE_ENCRYPTED,ch.permissions)
        val c:Context=RuntimeEnvironment.getApplication();val owner=Any()
        HealthWatchSync.setEnabled(c,false); HealthWatchSync.connected(c,owner,"phone"){}
        try {
            assertFalse(HealthWatchSync.setEnabled(c,true,"other"))
            assertTrue(HealthWatchSync.setEnabled(c,true,"phone"))
            assertFalse(HealthWatchSync.control(c,"other",byteArrayOf(5)))
            assertTrue(HealthWatchSync.control(c,"phone",byteArrayOf(5)))
            val d="""{"measurement":"heartRate","requestId":"$id","type":"measure","v":1}""".toByteArray()
            val cmd=byteArrayOf(3,0,0)+d
            val proof=byteArrayOf(4)+MessageDigest.getInstance("SHA-256").digest(d).copyOf(16)
            assertFalse(HealthWatchSync.remote(c,owner,"other",cmd))
            assertTrue(HealthWatchSync.remote(c,owner,"phone",cmd))
            assertNull(HealthWatchSync.pending.value)
            assertFalse(HealthWatchSync.control(c,"other",proof))
            assertFalse(HealthWatchSync.control(c,"phone",ByteArray(17){4}))
            assertTrue(HealthWatchSync.control(c,"phone",proof))
            val activity = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
            assertEquals(MeasurementActivity::class.java.name, activity.component?.className)
            assertEquals("heartRate", activity.getStringExtra("loxis.extra.REMOTE_MEASURE"))
            val notification = shadowOf(c.getSystemService(NotificationManager::class.java)).allNotifications
                .single { it.channelId == "loxis_health_remote" }
            assertNotNull(notification.fullScreenIntent)
            assertEquals(60_000L, notification.timeoutAfter)
            assertEquals("heartRate",HealthWatchSync.take(id)?.measurement)
            assertNull(HealthWatchSync.take(id))
            HealthWatchSync.disconnected(owner);HealthWatchSync.connected(c,owner,"phone"){}
            assertTrue(HealthWatchSync.remote(c,owner,"phone",cmd))
            assertFalse(HealthWatchSync.control(c,"phone",proof))
            assertNull(HealthWatchSync.pending.value)
        } finally {HealthWatchSync.setEnabled(c,false);HealthWatchSync.disconnected(owner)}
    }

    @Test fun overnightTemperatureUsesClosedWireValuesAndAllowsSinglePoint() {
        val row = HealthRecord("00000000-0000-4000-8000-000000000001", HealthWire.OVERNIGHT_TEMPERATURE,
            12_000L, 12_000L, mapOf("skinTempCelsius" to 32.5, "sampleCount" to 2.0,
                "ambientSampleCount" to 1.0, "ambientTempCelsius" to -1_000_000.0), "samsung", "measured")
        val local = row.copy(values = row.values + ("providerStatus" to 0.0))
        val stored = HealthWire.encodeRecord(local, localTemperature = true)
        assertEquals(local, HealthWire.decodeRecord(stored, localTemperature = true))
        assertTrue(runCatching { HealthWire.decodeRecord(stored) }.isFailure)
        assertArrayEquals(HealthWire.records(row), HealthWire.records(HealthWire.sanitizeForWire(local)))
        for (bad in listOf(
            local, row.copy(endMs = 60_000L), row.copy(startMs = -1L),
            row.copy(startMs = 9_007_199_254_740_992L, endMs = 9_007_199_254_740_992L),
            row.copy(values = row.values + ("ambientTempCelsius" to -1_000_000.1)),
            row.copy(values = row.values + ("ambientSampleCount" to 0.0)),
            row.copy(values = row.values - "ambientTempCelsius"),
            row.copy(values = row.values + ("sampleCount" to 1.5)),
            row.copy(values = row.values + ("skinTempCelsius" to Double.NaN)),
            row.copy(values = row.values + ("extra" to 0.0)),
            row.copy(payloadBase64 = "AAAA"),
        )) assertTrue(runCatching { HealthWire.records(bad) }.isFailure)
    }


    @Test fun legacyRecordRejectsTimezoneEvenIfIana() {
        assertThrows(IllegalArgumentException::class.java) {
            HealthWire.validate(row.copy(timeZoneIdentifier = "Europe/Kyiv"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HealthWire.decodeRecord(HealthWire.encodeRecord(row).dropLast(1) + ",\"timeZoneIdentifier\":\"Europe/Kyiv\"}")
        }
    }

}
