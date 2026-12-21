package com.gw7.netbridge.ancs

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.gw7.netbridge.R
import com.gw7.netbridge.getStringOrFallback

internal object AncsTapIntent {
    fun make(context: Context, key: AncsActionKey, kind: Int, confirm: Boolean): PendingIntent {
        val action = when(kind) {
            AncsTap.LOCAL -> AncsDismissReceiver.ACTION_LOCAL
            AncsProtocol.ACTION_ID_POSITIVE -> AncsDismissReceiver.ACTION_ACCEPT_NOTIFICATION
            else -> AncsDismissReceiver.ACTION_DISMISS_NOTIFICATION
        }
        val intent = Intent(context, if (confirm) AncsActionActivity::class.java else AncsDismissReceiver::class.java)
            .setAction(action).setData(Uri.Builder().scheme("loxis-action").authority("ancs")
                .appendPath(key.session).appendPath(key.uid.toString()).appendPath(key.revision.toString())
                .appendPath(key.token).appendPath(kind.toString()).build())
        return if (confirm) PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
               else PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    fun parse(intent: Intent): AncsTap? {
        val uri = intent.data ?: return null // Includes obsolete pre-upgrade intents.
        val p = uri.pathSegments
        if (uri.scheme != "loxis-action" || uri.authority != "ancs" || p.size != 5) return null
        val uid = p[1].toLongOrNull()?.takeIf { it in 0..0xffffffffL } ?: return null
        val rev = p[2].toLongOrNull()?.takeIf { it > 0 } ?: return null
        val kind = when(intent.action) {
            AncsDismissReceiver.ACTION_LOCAL -> AncsTap.LOCAL
            AncsDismissReceiver.ACTION_ACCEPT_NOTIFICATION -> AncsProtocol.ACTION_ID_POSITIVE
            AncsDismissReceiver.ACTION_DISMISS_NOTIFICATION -> AncsProtocol.ACTION_ID_NEGATIVE
            else -> return null
        }
        if (p[4] != kind.toString()) return null
        return AncsTap(AncsActionKey(p[0], uid, rev, p[3]), kind)
    }
}

class AncsDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val tap = AncsTapIntent.parse(intent)
        if (tap == null || !AncsClient.get(context).handleTap(tap, confirmed = false)) {
            if (intent.action != ACTION_LOCAL)
                Toast.makeText(context, context.getStringOrFallback(R.string.ancs_action_unavailable, "Notification no longer available"), Toast.LENGTH_SHORT).show()
        }
    }
    companion object {
        const val ACTION_LOCAL = "com.gw7.netbridge.ancs.LOCAL"
        const val ACTION_DISMISS_NOTIFICATION = "com.gw7.netbridge.ancs.DISMISS_NOTIFICATION"
        const val ACTION_ACCEPT_NOTIFICATION = "com.gw7.netbridge.ancs.ACCEPT_NOTIFICATION"
    }
}

/** Generic action semantics cannot be inferred from positive/negative. Confirm the verb from iOS. */
class AncsActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tap = AncsTapIntent.parse(intent)
        val client = AncsClient.get(this)
        val label = tap?.let(client::confirmationLabel)
        if (tap == null || label.isNullOrBlank()) {
            Toast.makeText(this, getStringOrFallback(R.string.ancs_action_unavailable, "Notification no longer available"), Toast.LENGTH_SHORT).show()
            finish(); return
        }
        AlertDialog.Builder(this).setTitle(getStringOrFallback(R.string.ancs_action_confirm, "Perform on iPhone?"))
            .setMessage(label).setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setPositiveButton(label) { _, _ ->
                if (!client.handleTap(tap, confirmed = true))
                    Toast.makeText(this, getStringOrFallback(R.string.ancs_action_unavailable, "Notification no longer available"), Toast.LENGTH_SHORT).show()
                finish()
            }.setOnCancelListener { finish() }.show()
    }
}
