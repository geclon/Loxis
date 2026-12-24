package com.gw7.netbridge.health.ipc

import android.os.Binder
import android.os.Parcel
import android.os.IBinder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SamsungTrackerBinderTest {
    @Test fun allTransactionsUseExactPackageAndFieldOrder() {
        val seen = mutableListOf<Int>()
        val remote = object : Binder() {
            init { attachInterface(null, SamsungTrackerBinder.DESCRIPTOR) }
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(SamsungTrackerBinder.DESCRIPTOR)
                seen.add(code)
                if (code != 5) {
                    assertEquals("com.loxis.wear", data.readString())
                    assertEquals(if (code == 4) "HEART_RATE_CONTINUOUS" else "SWEAT_LOSS", data.readString())
                }
                when (code) {
                    1 -> {
                        if (data.readInt() == 1) { assertEquals(170f,data.readFloat(),0f); assertEquals(65f,data.readFloat(),0f); assertEquals(0,data.readInt()); assertEquals(33,data.readInt()) }
                        assertEquals("RUNNING",data.readString())
                    }
                    2 -> assertNotNull(data.readStrongBinder())
                    6 -> assertEquals("START",data.readString())
                    7 -> { assertEquals("STEP_PER_MINUTE",data.readString()); assertArrayEquals(floatArrayOf(120f),data.createFloatArray(),0f); assertArrayEquals(longArrayOf(1000),data.createLongArray()) }
                    8 -> assertEquals(listOf("GREEN","RED","IR"),data.createStringArrayList())
                }
                assertEquals(0,data.dataAvail())
                reply!!.writeNoException()
                if (code == 5) reply.writeStringList(listOf("MF_BIA_ON_DEMAND","invalid"))
                return true
            }
        }
        val client = SamsungTrackerBinder(remote,"com.loxis.wear")
        val tracker="SWEAT_LOSS"
        client.create(tracker,null,"RUNNING")
        client.create(tracker,TrackerUserProfile(170f,65f,0,33),"RUNNING")
        client.register(tracker,Binder()); client.unregister(tracker); client.flush("HEART_RATE_CONTINUOUS")
        assertEquals(setOf("MF_BIA_ON_DEMAND"),client.discover())
        client.exerciseState(tracker,"START"); client.exerciseData(tracker,floatArrayOf(120f),longArrayOf(1000)); client.ppg(tracker)
        assertEquals(listOf(1,1,2,3,4,5,6,7,8),seen)
    }
    @Test fun unexpectedDescriptorIsRejected() {
        assertThrows(HealthClientException::class.java) { SamsungTrackerBinder(Binder(),"com.loxis.wear") }
    }
    private fun parcel(prefixed: Boolean, invalid: Boolean = false): Parcel = Parcel.obtain().apply {
        writeInt(1); writeInt(1); writeLong(1234); writeInt(3)
        for (index in 0..2) {
            writeInt(4)
            val placeholder=dataPosition()
            if (prefixed) writeInt(0)
            val start=dataPosition()
            writeString("com.samsung.android.service.health.tracking.ServiceValue")
            writeInt(if (index == 2) 0 else 90); writeFloat(33f); writeLong(0)
            val end=dataPosition()
            if (prefixed) { setDataPosition(placeholder); writeInt(end-start + if (invalid) 4 else 0); setDataPosition(end) }
        }
        setDataPosition(0)
    }
    @Test fun bothLayoutsDecodeTypedSlotsAndRejectIncorrectLength() {
        for (prefixed in listOf(false,true)) {
            val p=parcel(prefixed)
            try {
                val sample=SamsungEventListener.decode(p,HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND,prefixed).samples.single()
                assertEquals(33f,sample.values[0].floatValue!!,0f); assertNull(sample.values[0].intValue); assertEquals(0,sample.values[2].intValue)
            } finally { p.recycle() }
        }
        val p=parcel(true,true)
        try { assertThrows(IllegalStateException::class.java) { SamsungEventListener.decode(p,HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND,true) } } finally { p.recycle() }
    }
}
