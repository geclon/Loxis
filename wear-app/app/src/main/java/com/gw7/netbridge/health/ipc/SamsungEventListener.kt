package com.gw7.netbridge.health.ipc

import android.os.Binder
import android.os.IBinder
import android.os.Parcel

internal class SamsungEventListener(
    private val tracker: String, private val uid: Int,
    private val publish: (SensorBatch) -> Unit,
    private val fail: (HealthClientException) -> Unit,
    private val flushed: () -> Unit
) : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) { reply?.writeString(DESCRIPTOR); return true }
        if (code !in 1..3) return super.onTransact(code, data, reply, flags)
        if (Binder.getCallingUid() != uid) throw SecurityException("Unexpected callback UID")
        try {
            data.enforceInterface(DESCRIPTOR)
            when (code) {
                1 -> { val batch = decode(data, tracker); publish(batch) }
                2 -> {
                    val ordinal = data.readInt()
                    check(data.dataAvail() == 0)
                    fail(when (ordinal) {
                        0 -> HealthClientException(HealthFailure.PERMISSION_DENIED, "Samsung sensor permission denied")
                        1 -> HealthClientException(HealthFailure.SDK_POLICY_ERROR, SAMSUNG_POLICY_GUIDANCE)
                        else -> protocol("Unknown Samsung error")
                    })
                }
                3 -> { check(data.dataAvail() == 0); flushed() }
            }
            reply?.writeNoException()
        } catch (e: RuntimeException) { fail(protocol("Malformed Samsung callback")); reply?.writeException(e) }
        return true
    }
    companion object {
        const val DESCRIPTOR = "com.samsung.android.service.health.tracking.IServiceEventListener"
        private fun serviceValue(name: String?) = name != null &&
            name.startsWith(SamsungTrackerBinder.PACKAGE + ".") && name.endsWith(".ServiceValue")

        fun decode(data: Parcel, tracker: String): SensorBatch {
            fun count(max: Int): Int { check(data.dataAvail() >= 4); return data.readInt().also { check(it in 0..max) } }
            val accelerometer = tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS
            val samples = List(count(if (accelerometer) 32_768 else 4096)) {
                check(data.dataAvail() >= 16 && data.readInt() == 1)
                val timestamp = data.readLong(); check(timestamp >= 0)
                val size = count(if (accelerometer) 3 else 4096)
                if (accelerometer) check(size == 3)
                val values = List(size) { index ->
                    check(data.dataAvail() >= 20 && data.readInt() == 4)
                    val afterTag = data.dataPosition()
                    // Android writes either a class string or a bounded byte length and class string.
                    // A shadow Parcel may reject a speculative string read on an integer.
                    val direct = try { data.readString() } catch (_: RuntimeException) { null }
                        catch (_: AssertionError) { null }
                    val end = if (serviceValue(direct)) null else {
                        data.setDataPosition(afterTag)
                        val length = data.readInt()
                        check(length in 20..data.dataAvail())
                        val limit = data.dataPosition() + length
                        check(serviceValue(data.readString()))
                        limit
                    }
                    check(data.dataAvail() >= 16)
                    val integer = data.readInt(); val floating = data.readFloat(); data.readLong()
                    if (end != null) check(data.dataPosition() == end)
                    when (tracker) {
                        HealthTrackers.HEART_RATE_CONTINUOUS -> SensorValue(intValue = integer)
                        HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS, HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND -> if (index < 2) SensorValue(floatValue = floating) else SensorValue(intValue = integer)
                        HealthTrackers.ECG_ON_DEMAND -> if (index == 0 || index >= 4) SensorValue(floatValue = floating) else SensorValue(intValue = integer)
                        HealthTrackers.BIA_ON_DEMAND -> if (index == 0) SensorValue(intValue = integer) else SensorValue(floatValue = floating)
                        HealthTrackers.MFBIA_ON_DEMAND, HealthTrackers.MF_BIA_ON_DEMAND -> if (index == 8) SensorValue(intValue = integer) else SensorValue(floatValue = floating)
                        HealthTrackers.SWEAT_LOSS -> if (index == 0) SensorValue(floatValue = floating) else SensorValue(intValue = integer)
                        else -> SensorValue(intValue = integer)
                    }
                }
                val minimum = when (tracker) {
                    HealthTrackers.HEART_RATE_CONTINUOUS -> 4
                    HealthTrackers.SPO2_ON_DEMAND -> 2
                    HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND, HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS, HealthTrackers.ACCELEROMETER_CONTINUOUS -> 3
                    HealthTrackers.ECG_ON_DEMAND -> 4
                    HealthTrackers.PPG_CONTINUOUS, HealthTrackers.PPG_ON_DEMAND -> 6
                    HealthTrackers.BIA_ON_DEMAND -> 12
                    HealthTrackers.MFBIA_ON_DEMAND, HealthTrackers.MF_BIA_ON_DEMAND -> 10
                    HealthTrackers.SWEAT_LOSS -> 2
                    else -> throw protocol("No typed data layout for tracker")
                }
                check(values.size >= minimum)
                if (tracker == HealthTrackers.SPO2_ON_DEMAND) check(values.size <= 4)
                else if (tracker == HealthTrackers.ECG_ON_DEMAND) check(values.size <= 6)
                else if (tracker != HealthTrackers.HEART_RATE_CONTINUOUS &&
                    tracker != HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS &&
                    tracker != HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND) check(values.size == minimum)
                SensorSample(tracker, timestamp, values, SensorSource.SAMSUNG)
            }
            check(data.dataAvail() == 0)
            return SensorBatch(tracker, SensorSource.SAMSUNG, samples)
        }
    }
}

internal const val SAMSUNG_POLICY_GUIDANCE = "Samsung Health Sensor access was declined. For development testing, open Settings → Apps → Health Platform or Health Sensor Service. Tap its title about ten times, select Developer mode, review Samsung’s terms, and enable it. Return here and tap Retry."
