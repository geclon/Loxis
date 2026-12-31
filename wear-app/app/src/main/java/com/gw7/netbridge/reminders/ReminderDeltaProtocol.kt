package com.gw7.netbridge.reminders

import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import org.json.JSONObject

internal const val REMINDER_DELTA_PROTOCOL = "gw7-reminders-delta-v1"

internal data class SyncedReminder(
    val reminderId: String,
    val title: String,
    val notes: String?,
    val dueAtMs: Long?,
    val dueDay: String?,
    val priority: Int,
    val isCompleted: Boolean,
    val calendarTitle: String,
    val lastModifiedMs: Long?,
    val contentHash: String
) {
    fun toJson() = JSONObject().put("reminderId", reminderId).put("title", title)
        .put("notes", notes).put("dueAtMs", dueAtMs).put("dueDay", dueDay).put("priority", priority)
        .put("isCompleted", isCompleted).put("calendarTitle", calendarTitle)
        .put("lastModifiedMs", lastModifiedMs).put("contentHash", contentHash)

    companion object {
        fun fromJson(item: JSONObject): SyncedReminder {
            val due = item.optionalLong("dueAtMs")
            val day = item.optionalString("dueDay")
            if (day != null) {
                val date = try {
                    LocalDate.parse(day)
                } catch (_: DateTimeParseException) {
                    throw IllegalArgumentException("Invalid reminder due date")
                }
                require(due == date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            }
            val priority = item.optionalLong("priority")
            require(priority != null && priority in 0L..9L)
            return SyncedReminder(
                item.getString("reminderId").also(::validateReminderId),
                item.getString("title"), item.optionalString("notes"), due, day, priority.toInt(),
                item.get("isCompleted") as? Boolean ?: throw IllegalArgumentException("Invalid completion value"),
                item.getString("calendarTitle"), item.optionalLong("lastModifiedMs"),
                item.getString("contentHash").also { require(hashPattern.matches(it)) }
            )
        }
    }
}

internal data class ReminderDelta(
    val batchId: String,
    val deviceId: String,
    val upserts: List<SyncedReminder>,
    val deletions: List<String>
) {
    companion object {
        fun decode(bytes: ByteArray, expectedBatchId: String): ReminderDelta {
            val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            require(json.getString("protocol") == REMINDER_DELTA_PROTOCOL)
            val batchId = json.getString("batchId")
            val deviceId = json.getString("deviceId")
            require(batchId == expectedBatchId && identifierPattern.matches(batchId))
            require(identifierPattern.matches(deviceId))
            val upserts = json.getJSONArray("upserts").let { array ->
                List(array.length()) { SyncedReminder.fromJson(array.getJSONObject(it)) }
            }
            val deletions = json.getJSONArray("deletions").let { array ->
                List(array.length()) { array.getString(it).also(::validateReminderId) }
            }
            val ids = HashSet<String>()
            require(upserts.all { ids.add(it.reminderId) } && deletions.all(ids::add))
            require(ids.isNotEmpty())
            return ReminderDelta(batchId, deviceId, upserts, deletions)
        }
    }
}

internal data class ReminderDeltaAck(
    val batchId: String, val verifiedSha256: String, val appliedUpserts: Int, val appliedDeletions: Int
) {
    fun toJson() = JSONObject().put("status", "ok").put("batchId", batchId)
        .put("verifiedSha256", verifiedSha256).put("appliedUpserts", appliedUpserts)
        .put("appliedDeletions", appliedDeletions)

    companion object {
        fun fromJson(json: JSONObject) = ReminderDeltaAck(
            json.getString("batchId"), json.getString("verifiedSha256"),
            json.getInt("appliedUpserts"), json.getInt("appliedDeletions")
        )
    }
}

private val identifierPattern = Regex("[A-Za-z0-9_-]{1,64}")
private val hashPattern = Regex("[0-9a-f]{64}")

private fun validateReminderId(id: String) {
    require(id.isNotBlank() && id.length <= 1024)
}

private fun JSONObject.optionalString(key: String): String? = if (isNull(key)) null else getString(key)

private fun JSONObject.optionalLong(key: String): Long? = when (val value = opt(key)) {
    null, JSONObject.NULL -> null
    is Int -> value.toLong()
    is Long -> value
    else -> throw IllegalArgumentException("Invalid numeric field")
}
