package com.gw7.netbridge.reminders

internal class ReminderSyncApplier(private val store: SyncedRemindersStore) {
    // The authenticated chunk receiver verifies the assembled SHA-256 before invoking this callback.
    fun applyBatchJson(bytes: ByteArray, batchId: String, hash: String): String =
        store.apply(ReminderDelta.decode(bytes, batchId), hash).toJson().toString()

    fun statusJson(): String = store.statusJson()
}
