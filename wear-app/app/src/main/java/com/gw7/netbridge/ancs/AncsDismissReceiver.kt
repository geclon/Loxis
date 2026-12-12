package com.gw7.netbridge.ancs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AncsDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uid = intent.getLongExtra(EXTRA_UID, -1L)
        if (uid !in 0..0xFFFF_FFFFL) return
        when (intent.action) {
            ACTION_DISMISS_NOTIFICATION -> AncsClient.get(context).dismissOnPhone(uid)
            ACTION_ACCEPT_NOTIFICATION -> AncsClient.get(context).acceptOnPhone(uid)
        }
    }

    companion object {
        const val ACTION_DISMISS_NOTIFICATION = "com.gw7.netbridge.ancs.DISMISS_NOTIFICATION"
        const val ACTION_ACCEPT_NOTIFICATION = "com.gw7.netbridge.ancs.ACCEPT_NOTIFICATION"
        const val EXTRA_UID = "com.gw7.netbridge.ancs.UID"
    }
}
