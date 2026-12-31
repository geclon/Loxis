package com.gw7.netbridge.health.ipc

import android.os.IBinder
import android.os.Parcel

internal class SamsungTrackerBinder(private val remote: IBinder, private val appId: String) {
    init { if (remote.interfaceDescriptor != DESCRIPTOR) throw protocol("Unexpected service descriptor") }
    private fun <T> call(code: Int, write: Parcel.() -> Unit, read: Parcel.() -> T): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.write()
            if (!remote.transact(code, data, reply, 0)) throw protocol("Transaction $code declined")
            reply.readException()
            val result = reply.read()
            if (reply.dataAvail() != 0) throw protocol("Unexpected reply data")
            return result
        } catch (error: HealthClientException) { throw error }
        catch (_: SecurityException) { throw HealthClientException(HealthFailure.PERMISSION_DENIED,"Samsung sensor permission denied") }
        catch (_: android.os.RemoteException) { throw HealthClientException(HealthFailure.SERVICE_DISCONNECTED,"Samsung sensor service disconnected") }
        catch (_: RuntimeException) { throw protocol("Malformed Samsung transaction reply") }
        finally { reply.recycle(); data.recycle() }
    }
    private fun invoke(code: Int, tracker: String, write: Parcel.() -> Unit = {}) = call(code, {
        writeString(appId); writeString(wireName(tracker)); write()
    }, { Unit })
    fun create(tracker: String, profile: TrackerUserProfile?, exercise: String?) = invoke(1, tracker) {
        writeInt(if (profile == null) 0 else 1)
        if (profile != null) { writeFloat(profile.heightCm); writeFloat(profile.weightKg); writeInt(profile.gender); writeInt(profile.age) }
        writeString(exercise)
    }
    fun register(tracker: String, listener: IBinder) = invoke(2, tracker) { writeStrongBinder(listener) }
    fun unregister(tracker: String) = invoke(3, tracker)
    fun flush(tracker: String) { require(tracker.endsWith("CONTINUOUS")); invoke(4, tracker) }
    fun discover(): Set<String> = call(5, {}, {
        createStringArrayList()?.mapNotNull { wire ->
            (FROM_WIRE[wire] ?: wire).takeIf { it in HealthTrackers.samsungTypes }
        }?.toSet() ?: throw protocol("Missing capabilities")
    })
    fun exerciseState(tracker: String, state: String) { require(state in setOf("START", "STOP")); invoke(6, tracker) { writeString(state) } }
    fun exerciseData(tracker: String, cadence: FloatArray, timestamps: LongArray) {
        require(cadence.size == timestamps.size && cadence.all { it.isFinite() && it >= 0 } && timestamps.all { it >= 0 })
        invoke(7, tracker) { writeString("SPM"); writeFloatArray(cadence); writeLongArray(timestamps) }
    }
    fun ppg(tracker: String) = invoke(8, tracker) { writeStringList(listOf("GREEN", "RED", "IR")) }
    companion object {
        const val PACKAGE = "com.samsung.android.service.health"
        const val SERVICE = "$PACKAGE.tracking.requesthandler.WearTrackerService"
        const val ACTION = "$PACKAGE.wear.sts.ACTION_SERVICE"
        const val DESCRIPTOR = "$PACKAGE.tracking.IClientEventListener"
        // WearTrackerService sends/accepts short wire tokens for legacy continuous/on-demand trackers.
        private val TO_WIRE = mapOf(
            HealthTrackers.HEART_RATE_CONTINUOUS to "HEART_RATE",
            HealthTrackers.ACCELEROMETER_CONTINUOUS to "ACCELEROMETER",
            HealthTrackers.ECG_ON_DEMAND to "ECG",
            HealthTrackers.SPO2_ON_DEMAND to "SPO2",
            HealthTrackers.BIA_ON_DEMAND to "BIA",
            HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND to "SKIN_TEMPERATURE",
        )
        private val FROM_WIRE = TO_WIRE.entries.associate { (logical, wire) -> wire to logical }
        internal fun wireName(tracker: String): String = TO_WIRE[tracker] ?: tracker
    }
}
internal fun protocol(message: String) = HealthClientException(HealthFailure.PROTOCOL_ERROR, message)
