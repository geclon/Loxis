package com.gw7.netbridge.health.ipc

import com.gw7.netbridge.health.measure.SamsungMeasurements
import com.samsung.android.service.health.tracking.data.ServiceValue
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
                    assertEquals(if (code == 4) "HEART_RATE" else "SWEAT_LOSS", data.readString())
                }
                when (code) {
                    1 -> {
                        if (data.readInt() == 1) { assertEquals(170f,data.readFloat(),0f); assertEquals(65f,data.readFloat(),0f); assertEquals(0,data.readInt()); assertEquals(33,data.readInt()) }
                        assertEquals("RUNNING",data.readString())
                    }
                    2 -> assertNotNull(data.readStrongBinder())
                    6 -> assertEquals("START",data.readString())
                    7 -> { assertEquals("SPM",data.readString()); assertArrayEquals(floatArrayOf(120f),data.createFloatArray(),0f); assertArrayEquals(longArrayOf(1000),data.createLongArray()) }
                    8 -> assertEquals(listOf("GREEN","RED","IR"),data.createStringArrayList())
                }
                assertEquals(0,data.dataAvail())
                reply!!.writeNoException()
                if (code == 5) reply.writeStringList(listOf("HEART_RATE","SPO2","ECG","BIA","SKIN_TEMPERATURE","ACCELEROMETER","MFBIA_ON_DEMAND","MF_BIA_ON_DEMAND","invalid"))
                return true
            }
        }
        val client = SamsungTrackerBinder(remote,"com.loxis.wear")
        val tracker="SWEAT_LOSS"
        client.create(tracker,null,"RUNNING")
        client.create(tracker,TrackerUserProfile(170f,65f,0,33),"RUNNING")
        client.register(tracker,Binder()); client.unregister(tracker); client.flush("HEART_RATE_CONTINUOUS")
        assertEquals(
            setOf(
                HealthTrackers.HEART_RATE_CONTINUOUS,
                HealthTrackers.SPO2_ON_DEMAND,
                HealthTrackers.ECG_ON_DEMAND,
                HealthTrackers.BIA_ON_DEMAND,
                HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND,
                HealthTrackers.ACCELEROMETER_CONTINUOUS,
                HealthTrackers.MFBIA_ON_DEMAND,
                HealthTrackers.MF_BIA_ON_DEMAND,
            ),
            client.discover()
        )
        client.exerciseState(tracker,"START"); client.exerciseData(tracker,floatArrayOf(120f),longArrayOf(1000)); client.ppg(tracker)
        assertEquals(listOf(1,1,2,3,4,5,6,7,8),seen)
    }
    @Test fun onDemandTrackersUseShortWireNamesOnTx1To3() {
        val sent = mutableListOf<Pair<Int, String>>()
        val remote = object : Binder() {
            init { attachInterface(null, SamsungTrackerBinder.DESCRIPTOR) }
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(SamsungTrackerBinder.DESCRIPTOR)
                assertEquals("com.loxis.wear", data.readString())
                sent.add(code to data.readString()!!)
                reply!!.writeNoException()
                return true
            }
        }
        val client = SamsungTrackerBinder(remote, "com.loxis.wear")
        client.create(HealthTrackers.SPO2_ON_DEMAND, null, null)
        client.register(HealthTrackers.ECG_ON_DEMAND, Binder())
        client.unregister(HealthTrackers.BIA_ON_DEMAND)
        client.create(HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND, null, null)
        client.create(HealthTrackers.MFBIA_ON_DEMAND, null, null)
        assertEquals(listOf(1 to "SPO2", 2 to "ECG", 3 to "BIA", 1 to "SKIN_TEMPERATURE", 1 to "MFBIA_ON_DEMAND"), sent)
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
                val sample=SamsungEventListener.decode(p,HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND).samples.single()
                assertEquals(33f,sample.values[0].floatValue!!,0f); assertNull(sample.values[0].intValue); assertEquals(0,sample.values[2].intValue)
            } finally { p.recycle() }
        }
        val p=parcel(true,true)
        try { assertThrows(IllegalStateException::class.java) { SamsungEventListener.decode(p,HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND) } } finally { p.recycle() }
    }

    @Test fun parcelWriteListAndOptionalBeatArrays() {
        for (declared in listOf(-1, 0, 2, Int.MAX_VALUE)) {
            val p = Parcel.obtain()
            try {
                p.writeInt(1); p.writeInt(1); p.writeLong(1234)
                p.writeList(listOf(77, 779, 1, declared).map { com.samsung.android.service.health.tracking.data.ServiceValue(it) })
                p.setDataPosition(0)
                val sample = SamsungEventListener.decode(p, HealthTrackers.HEART_RATE_CONTINUOUS).samples.single()
                assertEquals(listOf(77,779,1,declared), sample.values.map { it.intValue })
                assertTrue(com.gw7.netbridge.health.measure.SamsungMeasurements.intervals(sample).isEmpty())
            } finally { p.recycle() }
        }
    }

    @Test fun writeListDecodesRealTrackerSlotTypesEndToEnd() {
        fun point(type: String, vararg fields: Number): SensorSample {
            val p = Parcel.obtain()
            try {
                p.writeInt(1); p.writeInt(1); p.writeLong(1000)
                p.writeList(fields.map { if (it is Int) ServiceValue(it,Float.NaN) else ServiceValue(-999,it.toFloat()) })
                p.setDataPosition(0)
                return SamsungEventListener.decode(p,type).samples.single()
            } finally { p.recycle() }
        }
        val hr = point(HealthTrackers.HEART_RATE_CONTINUOUS,74,811,1,3,801,0,814,1)
        assertEquals(listOf(801,null), SamsungMeasurements.intervals(hr))
        val oxygen = point(HealthTrackers.SPO2_ON_DEMAND,2,98,74,1)
        assertEquals(mapOf("percent" to 98.0,"bpm" to 74.0,"accuracy" to 1.0), SamsungMeasurements.terminal(oxygen))
        assertNull(SamsungMeasurements.terminal(point(HealthTrackers.SPO2_ON_DEMAND,-4,92)))
        for (tracker in listOf(HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS,HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND)) {
            assertEquals(mapOf("celsius" to 32.5,"ambientCelsius" to 21.0),
                SamsungMeasurements.terminal(point(tracker,32.5f,21f,0,99)))
        }
        val body = point(HealthTrackers.BIA_ON_DEMAND,0,24f,15f,40f,35f,22f,1500f,76f,50f,100f,450f,6.5f)
        assertEquals(100f,body.values[9].floatValue!!,0f)
        assertEquals(450.0,SamsungMeasurements.terminal(body)!!.getValue("impedanceOhm"),0.0)
        assertEquals(6.5,SamsungMeasurements.terminal(body)!!.getValue("impedanceDegrees"),0.0)
        val mf = point(HealthTrackers.MFBIA_ON_DEMAND,100f,1f,200f,2f,300f,3f,400f,4f,0,100f)
        assertEquals(100f,mf.values[9].floatValue!!,0f)
        assertEquals(4.0,SamsungMeasurements.terminal(mf)!!.getValue("impedance250KDegrees"),0.0)
    }
}
