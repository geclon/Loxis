package com.gw7.netbridge.map

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.LinkPowerReason
import com.gw7.netbridge.R
import com.gw7.netbridge.getStringOrFallback
import com.gw7.netbridge.ancs.AncsClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ImessageReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_IMESSAGE_REPLY) return
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString()?.trim()
        if (reply.isNullOrEmpty()) return
        val uid = intent.getLongExtra(EXTRA_UID, -1L)
        val token = intent.identifier ?: return
        val actionId = intent.getStringExtra(EXTRA_ACTION_ID) ?: "legacy:$token"
        val app = context.applicationContext ?: context
        val client = AncsClient.get(app)
        val (target, phone) = client.replyTarget(uid, token) ?: return
        val pending = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                BleCentralKeepAliveService.notifyActivity(LinkPowerReason.USER_ACTION)
                MapMasClient.pushMessage(
                    app, target.recipient, reply, preferredDevice = phone,
                    senderName = target.senderTitle, messageSnippet = target.messageSnippet,
                    actionId = actionId
                ) { result ->
                    val failure = result.exceptionOrNull()?.let {
                        Log.w("GW7MapMas", "Could not send iMessage reply", it)
                        app.getStringOrFallback(R.string.imessage_reply_failed, "Could not send: %1\$s", it.message?.take(120) ?: "MAP error")
                    }
                    client.completeReply(token, reply, failure)
                }
            } finally {
                pending.finish()
                scope.cancel()
            }
        }
    }

    companion object {
        const val ACTION_IMESSAGE_REPLY = "com.gw7.netbridge.ACTION_IMESSAGE_REPLY"
        const val KEY_REPLY = "key_imessage_reply"
        internal const val EXTRA_UID = "ancs_uid"
        internal const val EXTRA_ACTION_ID = "reply_action_id"
    }
}
