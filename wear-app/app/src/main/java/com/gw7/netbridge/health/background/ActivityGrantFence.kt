package com.gw7.netbridge.health.background

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** An epoch of observed permission continuity; its timestamp is monotonic. An AppOps change
 * retires the epoch even if grant is already restored when the listener runs. */
internal data class ActivityGrantStamp(val token: String, val sinceElapsed: Long)
internal class ActivityGrantGeneration(processStart: Long) {
    private data class State(val granted: Boolean?, val stamp: ActivityGrantStamp)
    private val state = AtomicReference(State(null, ActivityGrantStamp(UUID.randomUUID().toString(),processStart)))
    fun changed(now: Long) {
        state.updateAndGet { old -> State(null, ActivityGrantStamp(UUID.randomUUID().toString(),
            maxOf(now,old.stamp.sinceElapsed))) }
    }
    fun observe(granted: Boolean, now: Long): ActivityGrantStamp? {
        while (true) {
            val old = state.get()
            val stamp = if (old.granted != null && old.granted != granted)
                ActivityGrantStamp(UUID.randomUUID().toString(),maxOf(now,old.stamp.sinceElapsed))
            else old.stamp
            if (state.compareAndSet(old,State(granted,stamp))) return if (granted) stamp else null
        }
    }
}

/** A genuinely unmapped runtime permission has no separate AppOp to check. A mapped
 * operation whose mode cannot be checked is unavailable, not an implicit grant. */
internal fun activityGrantAllowed(runtimeGranted: Boolean, mappedOp: String?, mode: Int?): Boolean =
    runtimeGranted && (mappedOp == null ||
        mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT)

/** Public own-UID AppOps observation plus a synchronous permission/mode check at every
 * access boundary. No privileged permission listener or periodic wake. Process recreation
 * always starts a new epoch; queued pre-process/pre-grant points are not wake/calibration
 * evidence. If an OEM fails to deliver an AppOps callback, only observed changes can be
 * proven by the synchronous checks; this is not a claim of atomic OS-wide permission fencing. */
internal object ActivityGrantFence {
    private fun processStart(): Long {
        val now = SystemClock.elapsedRealtime()
        return runCatching { Process.getStartElapsedRealtime() }.getOrDefault(now).coerceIn(0L,now)
    }
    @Volatile private var generation = ActivityGrantGeneration(processStart())
    private var watchedApp: Context? = null
    private var watchedOps: AppOpsManager? = null
    private var watchedOperation: String? = null
    private var watcher: AppOpsManager.OnOpChangedListener? = null

    @Synchronized private fun watch(app: Context, ops: AppOpsManager?, operation: String?) {
        if (watchedApp === app && watchedOperation == operation) return
        watcher?.let { old -> runCatching { watchedOps?.stopWatchingMode(old) } }
        if (watchedApp != null) generation = ActivityGrantGeneration(processStart())
        watchedApp = app
        watchedOps = ops
        watchedOperation = operation
        watcher = null
        if (ops == null || operation == null) return
        val observedGeneration = generation
        val listener = AppOpsManager.OnOpChangedListener { op, pkg ->
            if (op == operation &&
                (pkg.isNullOrEmpty() || pkg == app.packageName))
                observedGeneration.changed(SystemClock.elapsedRealtime())
        }
        runCatching { ops.startWatchingMode(operation,app.packageName,listener) }
            .onSuccess { watcher = listener }
    }

    fun invalidate() = generation.changed(SystemClock.elapsedRealtime())

    fun current(context: Context): ActivityGrantStamp? {
        val app = context.applicationContext
        val ops = app.getSystemService(AppOpsManager::class.java)
        // Public since API 23 (minSdk 30). The platform's permission-to-op map,
        // not a hidden constant or guessed operation string, chooses the own-app watch.
        val mapping = runCatching { AppOpsManager.permissionToOp(Manifest.permission.ACTIVITY_RECOGNITION) }
        val operation = mapping.getOrNull()
        watch(app,ops,operation)
        if (mapping.isFailure) return generation.observe(false,SystemClock.elapsedRealtime())
        val granted = app.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED
        val mode = if (operation == null) null else runCatching {
            ops?.unsafeCheckOpNoThrow(operation, app.applicationInfo.uid, app.packageName)
        }.getOrNull()
        // A documented null mapping means no associated AppOp; retain the direct
        // runtime-permission and process-generation fence, without claiming an op watcher.
        return generation.observe(activityGrantAllowed(granted,operation,mode),SystemClock.elapsedRealtime())
    }
}
