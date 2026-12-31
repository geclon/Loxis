package com.gw7.netbridge.reminders

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ReminderDeltaTest {
    @get:Rule val temp = TemporaryFolder()
    private val hash = "a".repeat(64)

    @Test
    fun appliesDeltaBySourceAndPersistsAckForReplayAfterRestart() {
        val file = File(temp.root, "reminders.json")
        val store = SyncedRemindersStore(file) { 123L }
        val applier = ReminderSyncApplier(store)
        val seed = batch("first", "phone-a", listOf(
            reminder("done", 1, true), reminder("late", 3), reminder("early", 2), reminder("undated", null)
        ))
        applier.applyBatchJson(seed, "first", hash)
        assertEquals(listOf("early", "late", "undated", "done"), store.items.value.map { it.reminderId })

        applier.applyBatchJson(batch("another", "phone-b", listOf(reminder("early", 1))), "another", hash)
        val edit = batch("edit", "phone-a", listOf(reminder("late", 4, true)), listOf("early"))
        val ack = JSONObject(applier.applyBatchJson(edit, "edit", hash))
        assertEquals(1, ack.getInt("appliedUpserts"))
        assertEquals(1, ack.getInt("appliedDeletions"))

        val reopened = SyncedRemindersStore(file) { 999L }
        val afterRestart = ReminderSyncApplier(reopened)
        assertEquals(ack.toString(), afterRestart.applyBatchJson(edit, "edit", hash))
        assertEquals(listOf("early", "undated", "done", "late"), reopened.items.value.map { it.reminderId })
        assertEquals(123L, JSONObject(afterRestart.statusJson()).getLong("lastSyncedMs"))
        assertThrows(IllegalArgumentException::class.java) {
            afterRestart.applyBatchJson(edit, "edit", "b".repeat(64))
        }
    }

    @Test
    fun rejectsDuplicateOrConflictingIdsBeforeAnyWrite() {
        val file = File(temp.root, "reminders.json")
        val store = SyncedRemindersStore(file)
        val applier = ReminderSyncApplier(store)
        val row = reminder("same", null)
        assertThrows(IllegalArgumentException::class.java) {
            applier.applyBatchJson(batch("bad", "phone", listOf(row, row)), "bad", hash)
        }
        assertThrows(IllegalArgumentException::class.java) {
            applier.applyBatchJson(batch("bad", "phone", listOf(row), listOf("same")), "bad", hash)
        }
        assertThrows(IllegalArgumentException::class.java) {
            applier.applyBatchJson(batch("bad", "phone", listOf(row)), "different", hash)
        }
        assertEquals(emptyList<SyncedReminder>(), store.items.value)
        assertEquals(false, file.exists())
    }

    @Test
    fun distinguishesAnEmptyLocalStoreFromAnUnreadableStore() {
        val file = File(temp.root, "reminders.json")
        assertEquals(true, SyncedRemindersStore(file).isReadable)
        val malformed = "{"
        file.writeText(malformed)
        val store = SyncedRemindersStore(file)
        assertEquals(false, store.isReadable)
        assertEquals(emptyList<SyncedReminder>(), store.items.value)
        assertThrows(org.json.JSONException::class.java) {
            ReminderSyncApplier(store).applyBatchJson(
                batch("valid", "phone", listOf(reminder("new", null))), "valid", hash
            )
        }
        assertEquals(malformed, file.readText())
    }

    private fun reminder(id: String, due: Long?, completed: Boolean = false) =
        SyncedReminder(id, id, null, due, null, 0, completed, "List", null, hash)

    private fun batch(id: String, source: String, upserts: List<SyncedReminder>, deletions: List<String> = emptyList()) =
        JSONObject().put("protocol", REMINDER_DELTA_PROTOCOL).put("batchId", id).put("deviceId", source)
            .put("upserts", JSONArray(upserts.map { it.toJson() })).put("deletions", JSONArray(deletions))
            .toString().encodeToByteArray()
}
