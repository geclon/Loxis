package com.gw7.netbridge.health.sync

import android.bluetooth.BluetoothGattCharacteristic as Ch
import android.content.Context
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
    @Test fun settingsAreOnlyAProposalAndCannotGrantSharing() {
        val json = """{"v":1,"requestId":"$id","type":"settings","settings":{"hr":"CONTINUOUS","stress":"MANUAL_ONLY","sleep":1,"oxygen":1,"temperature":0,"start":23,"end":7,"high":120,"low":0}}"""
        val proposed = HealthWire.remote(json.toByteArray()).settings!!
        assertFalse(proposed.enabled || proposed.rawPpg || proposed.passive)
        assertTrue(proposed.overnight && proposed.sleepSpo2 && proposed.highAlert)
        assertFalse(proposed.sleepSkinTemp)
        for (bad in listOf(json.replace("120","90"),json.replace("23","7"),json.replace("120","120,\"raw\":1")))
            assertThrows(IllegalArgumentException::class.java) { HealthWire.remote(bad.toByteArray()) }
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
            main.idleFor(java.time.Duration.ofSeconds(2))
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
    @Test fun addressRotationRequiresTheApprovedBond() {
        assertTrue(HealthWatchSync.matches("bond","bond","alias","bond"))
        assertTrue(HealthWatchSync.matches("bond","alias","bond","bond"))
        assertFalse(HealthWatchSync.matches("old","new","new","new"))
        assertFalse(HealthWatchSync.matches("bond","bond","other",null))
        assertFalse(HealthWatchSync.matches(null,"bond","bond","bond"))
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
            assertEquals("heartRate",HealthWatchSync.take(id)?.measurement)
            assertNull(HealthWatchSync.take(id))
            HealthWatchSync.disconnected(owner);HealthWatchSync.connected(c,owner,"phone"){}
            assertTrue(HealthWatchSync.remote(c,owner,"phone",cmd))
            assertFalse(HealthWatchSync.control(c,"phone",proof))
            assertNull(HealthWatchSync.pending.value)
        } finally {HealthWatchSync.setEnabled(c,false);HealthWatchSync.disconnected(owner)}
    }
}
