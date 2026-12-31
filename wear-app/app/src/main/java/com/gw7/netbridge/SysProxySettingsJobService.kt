package com.gw7.netbridge

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.util.Log

/**
 * Zero-battery-drain `JobService` triggered by the system whenever `Settings.Global` keys
 * controlling Wear SysProxy are modified (e.g. overwritten by GMS / Wear OS Comms).
 */
class SysProxySettingsJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        if (WearSysProxySettingsEnforcer.isRuntimeTypeKickInProgress()) {
            Log.i(TAG, "TriggerContentUri fired during SysProxy recovery kick; deferring enforcement")
            return false
        }
        Log.i(TAG, "TriggerContentUri fired; re-checking Wear SysProxy settings")
        // Enforce BEFORE re-arming so any corrective write does not re-trigger the next watch job.
        WearSysProxySettingsEnforcer.ensureApplied(this)
        schedule(this)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        schedule(this)
        return false
    }

    companion object {
        private const val TAG = "SysProxySettingsJob"
        const val JOB_ID = 7301

        fun cancel(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            scheduler.cancel(JOB_ID)
        }

        fun schedule(context: Context): Boolean {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
            val component = ComponentName(context, SysProxySettingsJobService::class.java)
            val builder = JobInfo.Builder(JOB_ID, component)
                .setTriggerContentUpdateDelay(0L)
                .setTriggerContentMaxDelay(500L)

            val watchedKeys = arrayOf(
                WearSysProxySettingsEnforcer.KEY_RUNTIME_TYPE,
                WearSysProxySettingsEnforcer.KEY_FORCE_BLE_MODE,
                WearSysProxySettingsEnforcer.KEY_PAIRED_DEVICE_OS_TYPE
            )
            for (key in watchedKeys) {
                val uri = Settings.Global.getUriFor(key) ?: continue
                builder.addTriggerContentUri(
                    JobInfo.TriggerContentUri(
                        uri,
                        JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
                    )
                )
            }

            val result = scheduler.schedule(builder.build())
            val ok = result == JobScheduler.RESULT_SUCCESS
            Log.i(TAG, "Scheduled TriggerContentUri job (id=$JOB_ID, success=$ok)")
            return ok
        }
    }
}
