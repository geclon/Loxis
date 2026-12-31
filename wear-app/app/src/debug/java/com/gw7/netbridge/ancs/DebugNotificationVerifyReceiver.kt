package com.gw7.netbridge.ancs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.map.MapMasClient
import com.gw7.netbridge.map.ClassicIphoneLocator
import com.gw7.netbridge.map.PbapClient
import com.gw7.netbridge.map.PbapContactStore
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class DebugNotificationVerifyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext ?: context
        val client = AncsClient.get(app)
        val mac = intent.getStringExtra("device_mac")
        when (intent.action) {
            "com.loxis.wear.DEBUG_POST_IMESSAGE",
            "com.loxis.wear.DEBUG_POST_ANCS" -> {
                val bundleId = intent.getStringExtra("bundle_id")?.takeIf { it.isNotBlank() }
                    ?: AncsNotificationPoster.IMESSAGE
                val defaultAppName = when (bundleId) {
                    AncsNotificationPoster.IMESSAGE -> "Повідомлення"
                    "com.viber.voip" -> "Viber"
                    "com.apple.Fitness" -> "Fitness"
                    else -> bundleId.substringAfterLast('.')
                }
                val appName = intent.getStringExtra("app_name")?.takeIf { it.isNotBlank() } ?: defaultAppName
                val sender = intent.getStringExtra("sender")
                    ?: if (bundleId == AncsNotificationPoster.IMESSAGE) "+12025550103" else appName
                val recipient = intent.getStringExtra("recipient")?.let {
                    PbapContactStore.resolveDirectHandle(it) ?: return
                }
                val categoryId = intent.intExtra("category_id") ?: AncsCategoryId.SOCIAL.id
                val uid = intent.uid() ?: nextUid.getAndDecrement()
                if (uid !in 0..0xFFFF_FFFFL) return
                client.postDebugNotification(
                    uid = uid,
                    bundleId = bundleId,
                    appName = appName,
                    sender = sender,
                    message = intent.getStringExtra("message") ?: "Привіт! Тест iMessage",
                    categoryId = categoryId,
                    recipient = recipient
                )
            }
            "com.loxis.wear.DEBUG_MAP_PROBE" -> {
                val start = SystemClock.elapsedRealtime()
                runAsync("GW7MapProbe") {
                    fun report(stage: String) {
                        Log.i("GW7MapProbe", "$stage elapsedMs=${SystemClock.elapsedRealtime() - start}")
                    }
                    report("Starting MAS probe")
                    ClassicIphoneLocator.withObex(
                        app, ClassicIphoneLocator.MAP_MSE, MapMasClient.target, start + 8_000L,
                        client.currentPhone(), mac, onRfcommConnected = { report("RFCOMM connected") }
                    ) { report("MAS accepted OBEX CONNECT") }
                    report("MAS probe finished")
                }
            }
            "com.loxis.wear.DEBUG_MAP_PUSH" -> {
                val recipient = intent.getStringExtra("recipient")?.let { PbapContactStore.resolveDirectHandle(it) }
                val message = intent.getStringExtra("message")?.trim()
                if (recipient == null || message.isNullOrEmpty()) {
                    Log.w("GW7MapMas", "A valid recipient and message are required")
                    return
                }
                runAsync("GW7MapMas") {
                    MapMasClient.pushMessage(app, recipient, message, mac, client.currentPhone()).getOrThrow()
                    Log.i("GW7MapMas", "MAP push succeeded")
                }
            }
            "com.loxis.wear.DEBUG_PBAP_SYNC" -> runAsync("GW7Pbap") {
                val phone = client.currentPhone()
                val address = mac?.uppercase() ?: phone?.address
                val entries = withTimeout(8_500) {
                    PbapClient.pullContacts(app, mac, phone, timeoutMs = 8_000)
                }
                client.contacts.replace(address, entries)
                if (phone != null && address == phone.address) client.refreshRecipients(phone)
                Log.i("GW7Pbap", "Synced ${entries.size} contact names")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.uid(): Long? = extras?.get("uid")?.toString()?.toLongOrNull()

    @Suppress("DEPRECATION")
    private fun Intent.intExtra(key: String): Int? = extras?.get(key)?.toString()?.toIntOrNull()

    private fun runAsync(tag: String, action: suspend () -> Unit) {
        val pending = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                action()
            } catch (e: Exception) {
                Log.w(tag, "Debug verification failed", e)
            } finally {
                pending.finish()
                scope.cancel()
            }
        }
    }

    private companion object {
        val nextUid = AtomicLong(0xFFFF_FFFFL)
    }
}
