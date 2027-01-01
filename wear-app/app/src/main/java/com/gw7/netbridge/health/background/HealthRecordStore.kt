package com.gw7.netbridge.health.background

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.gw7.netbridge.health.sync.HealthWatchSync
import com.gw7.netbridge.health.sync.HealthRecord
import com.gw7.netbridge.health.sync.HealthWire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** Private, credential-protected, no-backup append queue. Consent, dedup, counters and ACKs are
 * committed using SQLite WAL (NORMAL sync), not separate JSON/pointer writes. */
class HealthRecordStore internal constructor(context: Context, private val provenanceWall: () -> Long) {
    constructor(context: Context) : this(context, System::currentTimeMillis)
    private val app = context.applicationContext
    private val helper = db(app)
    init { PendingPreWake.restore(app) }
    private fun notifySync() { HealthWatchSync.recordsAvailable(app) }
    companion object {
        private const val LOCAL_TEMPERATURE = "nightAux"
        private const val SHARED_TEMPERATURE = "nightAuxShared"
        private const val TEMPERATURE_MODES = "mode IN ('$LOCAL_TEMPERATURE','$SHARED_TEMPERATURE')"
        private val pool = mutableMapOf<String, SQLiteOpenHelper>()
        @Synchronized internal fun closeForTest(ctx: Context) {
            pool.remove(File(ctx.applicationContext.noBackupFilesDir, "loxis-health-v1.db").absolutePath)?.close()
        }
        @Synchronized private fun db(ctx: Context): SQLiteOpenHelper {
            val app = ctx.applicationContext
            val name = File(app.noBackupFilesDir, "loxis-health-v1.db").absolutePath
            return pool.getOrPut(name) { object : SQLiteOpenHelper(app, name, null, 1) {
                override fun onConfigure(db: SQLiteDatabase) {
                    db.enableWriteAheadLogging()
                    db.execSQL("PRAGMA synchronous=NORMAL")
                    db.rawQuery("PRAGMA secure_delete=ON",null).use { check(it.moveToFirst()) }
                }
                override fun onCreate(db: SQLiteDatabase) {
                    db.execSQL("CREATE TABLE kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
                    db.execSQL("CREATE TABLE queue (id TEXT PRIMARY KEY, mode TEXT NOT NULL, created INTEGER NOT NULL, bytes INTEGER NOT NULL, record TEXT NOT NULL)")
                    db.execSQL("CREATE TABLE seen (id TEXT PRIMARY KEY, created INTEGER NOT NULL)")
                    db.execSQL("CREATE INDEX seen_time ON seen(created)")
                    db.execSQL("CREATE INDEX queue_time ON queue(created)")
                }
                override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = error("Unknown health store version")
            } }
        }
    }

    private suspend fun <T> tx(work: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try { work(db).also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }
    private fun SQLiteDatabase.key(k: String): String? =
        rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(k)).use { if (it.moveToFirst()) it.getString(0) else null }
    private fun SQLiteDatabase.put(k: String, v: Any) =
        execSQL("INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)", arrayOf(k,v.toString()))
    private fun SQLiteDatabase.settings(): HealthSettings = key("settings")?.let { text ->
        HealthSettings.fromJson(JSONObject(text))
    } ?: HealthSettings()

    suspend fun saveProfile(profile: com.gw7.netbridge.health.sync.HealthUserProfile, acceptedAt: Long = System.currentTimeMillis()): Boolean {
        val remote = kotlin.coroutines.coroutineContext[HealthWatchSync.RemoteChange]
        return tx { d ->
            require(profile.heightCm in 40.0..250.0 && profile.weightKg in 5.0..400.0 && profile.age in 1..120 && profile.sex in setOf("female", "male"))
            if (remote != null && !remote.valid()) return@tx false
            if (!d.settings().enabled || acceptedAt < (d.key("masterSince")?.toLongOrNull() ?: Long.MAX_VALUE)) return@tx false
            d.put("profile.v1", JSONObject().put("heightCm", profile.heightCm).put("weightKg", profile.weightKg).put("sex", profile.sex).put("age", profile.age))
            true
        }
    }
    suspend fun profile(): com.gw7.netbridge.health.sync.HealthUserProfile? = tx { d ->
        if (!d.settings().enabled) return@tx null
        d.key("profile.v1")?.let { JSONObject(it) }?.let { com.gw7.netbridge.health.sync.HealthUserProfile(it.getDouble("heightCm"), it.getDouble("weightKg"), it.getString("sex"), it.getInt("age")) }
            ?.takeIf { it.heightCm in 40.0..250.0 && it.weightKg in 5.0..400.0 && it.age in 1..120 && it.sex in setOf("female", "male") }
    }
    suspend fun deleteProfile() { tx { it.delete("kv", "k=?", arrayOf("profile.v1")) } }

    // Separate from hrv.baseline.v1: automatic HRV records must not displace manual,
    // comparable paired sessions. The key is private and erased with other health data.
    private fun SQLiteDatabase.stressHistory(): List<StressBaseline.Observation> {
        val entries = key("stress.baseline.v2")?.let {
            runCatching { org.json.JSONArray(it) }.getOrNull()
        } ?: return emptyList()
        return (0 until entries.length().coerceAtMost(120)).mapNotNull { i ->
            runCatching {
                val value = entries.getJSONObject(i)
                StressBaseline.Observation(value.getString("id"), value.getLong("start"),
                    value.getLong("end"), value.getString("source"), value.getDouble("bpm"),
                    value.getDouble("rmssd"))
            }.getOrNull()
        }
    }

    private fun SQLiteDatabase.saveStressHistory(history: List<StressBaseline.Observation>) {
        if (history.isEmpty()) {
            delete("kv", "k=?", arrayOf("stress.baseline.v2"))
            return
        }
        val array = org.json.JSONArray()
        history.forEach {
            array.put(JSONObject().put("id", it.id).put("start", it.startMs).put("end", it.endMs)
                .put("source", it.source).put("bpm", it.bpm).put("rmssd", it.rmssdMs))
        }
        val text = array.toString()
        if (key("stress.baseline.v2") != text) put("stress.baseline.v2", text)
    }

    private fun stressObservation(record: HealthRecord, scored: Boolean = false): StressBaseline.Observation? {
        if (record.kind != "stress" || record.payloadBase64 != null ||
            record.values.containsKey("stressAutomaticHrvOnly")) return null
        // Raw manual measurements are unknown until scored; estimated inputs are
        // not allowed to masquerade as measured pairs. A legitimately scored
        // record may train the next session after the append succeeds.
        if (record.quality == "estimated") {
            val pairs = record.values["stressBaselinePairs"] ?: return null
            val score = record.values["stressIndexV2"] ?: return null
            if (!scored || pairs !in 7.0..30.0 || pairs % 1.0 != 0.0 ||
                score !in 0.0..100.0 || score % 5.0 != 0.0) return null
        } else if (record.quality !in setOf("measured", "unknown")) return null
        return StressBaseline.Observation(record.id, record.startMs, record.endMs, record.source,
            record.values["stressIbiMeanBpm"] ?: return null, record.values["rmssdMs"] ?: return null)
    }

    // Only the explicit foreground measurement opts into the experimental paired model.
    suspend fun stressWithBaseline(record: HealthRecord, manual: Boolean = false): HealthRecord = tx { d ->
        require(record.kind == "stress")
        val values = record.values.toMutableMap()
        // Recompute these fields rather than trusting previously attached derived values.
        values.remove("stressIndexV2")
        values.remove("variabilityRelativePercent")
        values.remove("stressAutomaticHrvOnly")
        if (!manual) values["stressAutomaticHrvOnly"] = 1.0
        if (!manual || record.quality !in setOf("measured", "unknown")) values.remove("stressIbiMeanBpm")
        val now = System.currentTimeMillis()
        val current = if (manual && d.settings().enabled &&
            record.startMs >= (d.key("masterSince")?.toLongOrNull() ?: Long.MAX_VALUE))
            stressObservation(record.copy(values = values)) else null
        val assessment = StressBaseline.assess(current, if (current != null) d.stressHistory() else emptyList(), now)
        values["stressBaselinePairs"] = assessment.pairs.toDouble()
        // Compatibility for older peers: only compare against the same paired history.
        values["baselineSessions"] = assessment.pairs.toDouble()
        assessment.relativeRmssdPercent?.let { values["variabilityRelativePercent"] = it }
        assessment.score?.let { values["stressIndexV2"] = it }
        record.copy(values = values, quality = if (assessment.score != null) "estimated" else "unknown")
    }

    internal suspend fun expire() { tx { purge(it,System.currentTimeMillis()) } }
    suspend fun settings(): HealthSettings {
        recoverPendingWake()
        return tx { it.settings() }
    }
    internal suspend fun configure(settings: HealthSettings, now: Long) {
        kotlin.coroutines.coroutineContext[HealthWatchSync.RemoteChange]?.let { remote ->
            check(remote.previous.enabled && this.settings() == remote.previous && remote.valid())
        }
        val exportMutation = HealthWatchSync.beginLocalDataMutation()
        try {
        if (!settings.enabled) HealthWatchSync.setEnabled(app,false)
        val wakeRevoked = tx { d ->
        NightCaptureAudit.clear()
        NightPhaseAudit.clear()
        val before = d.settings()
        val s = if (!settings.enabled) HealthSettings() else settings.copy(rawPpg=settings.rawPpg && settings.overnight,
            sleepV2=settings.sleepV2 && settings.overnight, nightTemperature=settings.nightTemperature && settings.overnight && settings.sleepV2,
            shareNightTemperature = settings.nightTemperatureSharing)
        if (!s.enabled || (before.overnight && !s.overnight) || (before.sleepV2 && !s.sleepV2)) {
            com.gw7.netbridge.diagnostics.WearDiagnosticLog.clearHealth()
        }
        if (!s.enabled) {
            d.delete("queue", null, null); d.delete("seen", null, null); d.delete("kv", null, null)
        } else {
            if (!before.enabled) d.put("masterSince",now)
            if (before.overnight != s.overnight || before.sleepV2 != s.sleepV2 || before.scheduleStartHour != s.scheduleStartHour ||
                before.scheduleEndHour != s.scheduleEndHour) {
                if (before.overnight && s.overnight && before.sleepV2 && s.sleepV2)
                    d.preWake(before)?.let { d.put("preWakeAt", it) }
                d.put("wakeHoldUntil", 0)
            }
            if (before.overnight != s.overnight || before.sleepV2 != s.sleepV2) {
                d.delete("kv", "k=?", arrayOf("preWakeAt"))
                d.delete("kv", "k IN (?,?)", arrayOf("preLastAsleepAt", "sleepStopThrough"))
            }
            if (before.passive != s.passive) {
                d.put("passiveSince",now); d.delete("seen",null,null)
                d.execSQL("DELETE FROM kv WHERE k LIKE 'day:%' OR k LIKE 'rawEnd:%' OR k LIKE 'dayEnd:%' OR k='hrLast'")
                if (!s.passive) d.delete("queue","mode=?",arrayOf("passive"))
            }
            if (before.overnight != s.overnight) {
                d.put("nightSince",now); d.put("sleepAt",0); d.put("asleep",false)
                if (!s.overnight) d.delete("queue","mode=?",arrayOf("overnight"))
            }
            if (before.sleepV2 != s.sleepV2 || (s.sleepV2 && d.key("v2Since") == null)) {
                d.put("v2Since", now)
                // Revoke buffered samples from the previous capture mode without deleting its history.
                d.put("nightSince", now)
                if (s.rawPpg) d.put("rawSince", now)
                if (!s.sleepV2) d.delete("queue", "mode=?", arrayOf("sleepV2"))
            }
            if (before.nightTemperature != s.nightTemperature || (s.nightTemperature && d.key("nightTemperatureSince") == null)) {
                d.put("nightTemperatureSince", now)
                if (!s.nightTemperature) d.delete("queue", TEMPERATURE_MODES, null)
            }
            if (before.nightTemperatureSharing != s.nightTemperatureSharing) {
                if (s.nightTemperatureSharing) d.put("nightTemperatureShareSince", now)
                else {
                    d.delete("kv", "k=?", arrayOf("nightTemperatureShareSince"))
                    d.delete("queue", "mode=?", arrayOf(SHARED_TEMPERATURE))
                }
            }
            if (before.rawPpg != s.rawPpg) {
                d.put("rawSince",now); if(!s.rawPpg) d.delete("queue","mode=?",arrayOf("raw"))
            }
            if (!before.enabled || before.heartRateMode != s.heartRateMode || before.stressMode != s.stressMode)
                d.put("monitorSince",now)
            if (before != s) d.delete("kv", "k IN (?,?,?,?,?)", arrayOf("whsRegistration", "whsConsentGeneration",
                "sleepActivityProof", "daytimeSleepAt", "daytimeWakeProof"))
            d.put("settings", s.json())
        }
        PendingPreWake.generation().takeIf {
            !s.enabled || before.overnight != s.overnight || before.sleepV2 != s.sleepV2
        }?.also { generation ->
            // Random control ID only; if process death follows this commit
            // but precedes journal deletion, recovery must not re-apply it.
            generation.token?.let { d.put("handledWakeControl", it.id) }
        }
        }
        wakeRevoked?.let(PendingPreWake::revoke)
        } finally { HealthWatchSync.endLocalDataMutation(app, exportMutation) }
    }

    private fun purge(d: SQLiteDatabase, now: Long) {
        d.delete("queue","created<?",arrayOf((now-14*DAY).toString()))
        d.delete("seen","created<?",arrayOf((now-14*DAY).toString()))
        if (d.key("stress.baseline.v2") != null)
            d.saveStressHistory(StressBaseline.retained(d.stressHistory(), now))
    }

    private fun insert(d: SQLiteDatabase, r: HealthRecord, mode: String, now: Long): Boolean {
        val localTemperature = r.kind == HealthWire.OVERNIGHT_TEMPERATURE
        val stored = HealthWire.withRecordingWatch(r, android.os.Build.MANUFACTURER, android.os.Build.MODEL)
        val json = HealthWire.encodeRecord(stored, localTemperature = localTemperature)
        d.rawQuery("SELECT record FROM queue WHERE id=?", arrayOf(r.id)).use {
            if (it.moveToFirst()) {
                val previous = it.getString(0)
                // A matching retry must leave the original legacy record untouched.
                return previous == json || (stored != r && previous == HealthWire.encodeRecord(r, localTemperature = localTemperature))
            }
        }
        val bytes = json.toByteArray(Charsets.UTF_8).size
        if (r.kind == HealthWire.SLEEP_OBSERVATION_V1 || r.kind == HealthWire.SLEEP_END_OBSERVED_V1) {
            // Old clients cannot ACK these records; reserve the rest of the
            // queue for existing data instead of accumulating hidden proofs.
            d.rawQuery("SELECT count(*),coalesce(sum(bytes),0) FROM queue WHERE mode='sleepV2' AND instr(record, ?) > 0", arrayOf("\"kind\":\"${r.kind}\"")).use {
                it.moveToFirst()
                if (it.getLong(0) >= 64 || it.getLong(1) + bytes > 128L * 1024L) return false
            }
        }
        // Both auxiliary modes share a quota separate from the main queue.
        val local = mode == LOCAL_TEMPERATURE || mode == SHARED_TEMPERATURE
        val partition = if (local) TEMPERATURE_MODES else "NOT ($TEMPERATURE_MODES)"
        d.rawQuery("SELECT count(*),coalesce(sum(bytes),0) FROM queue WHERE $partition",null).use {
            it.moveToFirst()
            // An unsynced epoch every 30 s must not consume the last space for manual readings,
            // legacy peers, or a session marker. Never evict another record to admit an epoch.
            val epoch = r.kind == "sleepEpoch"
            val rowLimit = if (local) 8_192 else if (epoch) 7_168 else 8_192
            val byteLimit = (if (local) 4L else if (epoch) 7L else 8L) * 1024 * 1024
            if (it.getLong(0) >= rowLimit || it.getLong(1) + bytes > byteLimit) return false
        }
        d.insertOrThrow("queue",null, ContentValues().apply {
            put("id",r.id); put("mode",mode); put("created",now); put("bytes",bytes); put("record",json)
        })
        return true
    }

    private fun appendInTx(d: SQLiteDatabase, record: HealthRecord, monitoring: HealthSettings?, now: Long,
                           allowSleepObservation: Boolean = false, allowSleepContext: Boolean = false, allowWakeEvidence: Boolean = false): Boolean {
        val s = d.settings()
        if (record.kind == HealthWire.OVERNIGHT_TEMPERATURE ||
            (record.kind == HealthWire.SLEEP_OBSERVATION_V1 && !allowSleepObservation) ||
            (record.kind == HealthWire.SLEEP_END_OBSERVED_V1 && !allowWakeEvidence) ||
            (record.kind == HealthWire.SLEEP_CONTEXT_V1 && !allowSleepContext)) return false
        if (monitoring != null && (s != monitoring || record.startMs < (d.key("monitorSince")?.toLongOrNull() ?: 0L))) return false
        val mode = when (record.kind) { "overnightWindow" -> "overnight"; "sleepEpoch", "sleepSession", HealthWire.SLEEP_OBSERVATION_V1, HealthWire.SLEEP_CONTEXT_V1, HealthWire.SLEEP_END_OBSERVED_V1 -> "sleepV2"; HealthWire.ACTIVITY_DAY_V1 -> "passive"; "ppg" -> "raw"; else -> "manual" }
        if (!s.enabled || (mode == "overnight" && (!s.overnight || s.sleepV2)) ||
            (mode == "passive" && !s.passive) || (mode == "sleepV2" && (!s.overnight || !s.sleepV2)) || (mode == "raw" && (!s.rawPpg || s.sleepV2))) return false
        val since = d.key(when(mode) { "manual" -> "masterSince"; "passive" -> "passiveSince"; "raw" -> "rawSince"; "sleepV2" -> "v2Since"; else -> "nightSince" })?.toLongOrNull() ?: return false
        if (mode == "sleepV2") {
            // Check the session origin too: after clear or opt-out/in, a late callback can have a
            // new epoch timestamp but still belong to an old, now-revoked collection session.
            val origin = if (record.kind == "sleepEpoch") record.values["sessionMs"]?.toLong() ?: return false else record.startMs
            if (origin < since || now < (d.key("pauseUntil")?.toLongOrNull() ?: 0L)) return false
        }
        if (record.startMs < since || record.endMs !in (now-14*DAY)..(now+1000)) return false
        val inserted = insert(d,record,mode,now)
        if (inserted && record.kind in setOf("hrv", "stress")) {
            val rmssd = record.values["rmssdMs"]
            if (rmssd != null && rmssd.isFinite() && rmssd > 0) {
                val old = d.key("hrv.baseline.v1")?.let { org.json.JSONArray(it) } ?: org.json.JSONArray()
                val entries = (0 until old.length()).map { old.getJSONObject(it) }.filter { it.getLong("at") >= now-14*DAY && it.getString("id") != record.id }
                val updated = org.json.JSONArray()
                entries.takeLast(29).forEach { updated.put(it) }
                updated.put(JSONObject().put("id",record.id).put("at",record.endMs).put("rmssd",rmssd))
                d.put("hrv.baseline.v1",updated)
            }
        }
        if (inserted && monitoring == null && record.kind == "stress" &&
            record.values["stressBaselinePairs"] != null) {
            // A background record, legacy record or failed append cannot train this model.
            stressObservation(record, scored = true)?.let {
                d.saveStressHistory(StressBaseline.remember(d.stressHistory(), it, now))
            }
        }
        return inserted
    }
    private class BatchRejectedException : RuntimeException()
    suspend fun append(record: HealthRecord, monitoring: HealthSettings? = null): Boolean =
        appendBatch(listOf(record), monitoring, notify = true)
    suspend fun appendBatch(records: List<HealthRecord>, monitoring: HealthSettings? = null, notify: Boolean = true): Boolean {
        if (records.isEmpty()) return true
        val ok = try {
            tx { d ->
                val now = System.currentTimeMillis()
                purge(d, now)
                for (record in records) {
                    if (!appendInTx(d, record, monitoring, now)) throw BatchRejectedException()
                }
                true
            }
        } catch (_: BatchRejectedException) {
            false
        }
        if (ok && notify) notifySync()
        return ok
    }
    // A capability occurrence has a new immutable ID. Keep the fingerprint only
    // as local content suppression, not as a record ID. Persist cache + queue
    // atomically so an ACK, crash or competing capability probe cannot strand it.
    internal suspend fun publishCapabilities(record: HealthRecord, fingerprint: String,
                                              valid: () -> Boolean = { true }): Boolean {
        if (record.kind != HealthWire.WATCH_CAPABILITIES_V1 || record.payloadBase64 == null) return false
        val ok = try {
            tx { d ->
                if (!d.settings().enabled || !valid() || d.key("capability:fingerprint") == fingerprint) return@tx false
                val now = System.currentTimeMillis()
                purge(d, now)
                if (!appendInTx(d, record, null, now) || !valid()) throw BatchRejectedException()
                d.put("capability:fingerprint", fingerprint)
                d.put("capability:latest", HealthWire.encodeRecord(record))
                if (!valid()) throw BatchRejectedException()
                true
            }
        } catch (_: BatchRejectedException) { false }
        if (ok) notifySync()
        return ok
    }

    internal enum class CapabilityReplay { ACCEPTED, QUEUED, NEED_SNAPSHOT, REJECTED }

    /** Only an authorized encrypted mailbox request can invoke this path.
     * The receipt ledger belongs to the current local sharing approval, not an
     * arbitrary central address or an iPhone's untrusted metadata. No raw health
     * record is re-enqueued. A current pending occurrence already satisfies the replay.
     */
    internal suspend fun replayCapabilities(approval: String, requestId: String,
                                             valid: () -> Boolean): CapabilityReplay {
        val result = try {
            tx { d ->
                if (!d.settings().enabled || !valid()) return@tx CapabilityReplay.REJECTED
                val samePeer = d.key("capability:approval") == approval
                val recent = if (samePeer) d.key("capability:requests")?.split(',')?.filter(String::isNotEmpty).orEmpty()
                    else emptyList()
                if (requestId in recent) return@tx CapabilityReplay.ACCEPTED
                val latest = d.key("capability:latest")?.let { runCatching { HealthWire.decodeRecord(it) }.getOrNull() }
                    ?.takeIf { it.kind == HealthWire.WATCH_CAPABILITIES_V1 && it.payloadBase64 != null }
                    ?: return@tx CapabilityReplay.NEED_SNAPSHOT
                val now = System.currentTimeMillis()
                purge(d, now)
                val pending = d.rawQuery("SELECT 1 FROM queue WHERE id=?", arrayOf(latest.id)).use { it.moveToFirst() }
                val countStart = if (samePeer) d.key("capability:rateStart")?.toLongOrNull() else null
                val withinWindow = countStart != null && now >= countStart && now - countStart < 60_000
                val count = if (withinWindow) d.key("capability:rateCount")?.toIntOrNull() ?: 0 else 0
                if (!pending && count >= 4) return@tx CapabilityReplay.REJECTED
                val outcome = if (pending) CapabilityReplay.ACCEPTED else {
                    val occurrence = latest.copy(id = java.util.UUID.randomUUID().toString(), startMs = now, endMs = now)
                    if (!appendInTx(d, occurrence, null, now)) throw BatchRejectedException()
                    d.put("capability:latest", HealthWire.encodeRecord(occurrence))
                    d.put("capability:rateStart", if (withinWindow) checkNotNull(countStart) else now)
                    d.put("capability:rateCount", count + 1)
                    CapabilityReplay.QUEUED
                }
                if (pending && !samePeer) {
                    d.put("capability:rateStart", now)
                    d.put("capability:rateCount", 0)
                }
                if (!valid()) throw BatchRejectedException()
                d.put("capability:approval", approval)
                d.put("capability:requests", (recent.takeLast(31) + requestId).joinToString(","))
                if (!valid()) throw BatchRejectedException()
                outcome
            }
        } catch (_: BatchRejectedException) { CapabilityReplay.REJECTED }
        if (result == CapabilityReplay.QUEUED) notifySync()
        return result
    }

    /** Background still writes and the legacy HRV baseline are one revocable SQL
     * transaction. Manual and ECG keep the ordinary append API. The calling job and
     * capture ownership are checked after obtaining the SQLite writer and again
     * after insert/baseline changes; a revoked operation rolls back both. */
    internal suspend fun appendStill(record: HealthRecord, expected: HealthSettings, revision: Long,
                                     mayCommit: () -> Boolean): Boolean {
        val tracker = when (record.kind) {
            "heartRate" -> HealthTrackers.HEART_RATE_CONTINUOUS
            "stress" -> HealthTrackers.HEART_BEAT_CONTINUOUS
            else -> return false
        }
        if (tracker !in requestedStillTrackers(expected) || record.source != "wear") return false
        val caller = currentCoroutineContext().job
        val platform = HealthPlatformClient(app)
        fun allowed() = caller.isActive && mayCommit() && HealthBackground.consentRevision.value == revision &&
            !HealthBackground.manual.value && !powerPaused(app) && !platform.policyBlocked() &&
            HealthPermissions.backgroundAllowedFor(app, tracker, SensorSource.WEAR)
        if (!allowed()) return false
        val ok = try {
            tx { d ->
                val now = System.currentTimeMillis()
                if (!allowed() || d.settings() != expected || !expected.checkStill ||
                    now < (d.key("pauseUntil")?.toLongOrNull() ?: 0L)) return@tx false
                purge(d, now)
                if (!appendInTx(d, record, expected, now) || !allowed()) throw BatchRejectedException()
                true
            }
        } catch (_: BatchRejectedException) { false }
        if (ok) notifySync()
        return ok
    }

    /** Observed wake is independent of a drained, completed session. It never creates a session marker. */
    internal suspend fun appendObservedWake(record: HealthRecord, expected: HealthSettings, revision: Long,
                                            asleepProofAt: Long? = null, mayCommit: () -> Boolean = { true }): Boolean {
        if (record.kind != HealthWire.SLEEP_END_OBSERVED_V1 ||
            record.id != stableId("sleepV2/${record.startMs}/wakeObservedV1") ||
            runCatching { HealthWire.validate(record) }.isFailure) return false
        val caller = currentCoroutineContext().job
        fun authorized() = caller.isActive && HealthBackground.consentRevision.value == revision && mayCommit()
        val ok = try {
            tx { d ->
                if (!authorized() || d.settings() != expected) return@tx false
                if (record.values["wakeSource"] == 3.0 && verifiedWakeAt(d, record.startMs, asleepProofAt) != record.endMs) return@tx false
                val now = System.currentTimeMillis()
                purge(d, now)
                if (!appendInTx(d, record, expected, now, allowWakeEvidence = true) || !authorized())
                    throw BatchRejectedException()
                true
            }
        } catch (_: BatchRejectedException) { false }
        if (ok) notifySync()
        return ok
    }

    /** Commit only records belonging to the same still-consented capture generation.
     * The final epoch batch and session marker enter through this single transaction. */
    internal suspend fun appendNightBatch(records: List<HealthRecord>, expected: HealthSettings, revision: Long,
                                          notify: Boolean = true, wake: PendingPreWake.Token? = null,
                                          daytimeAsleepAt: Long? = null,
                                          unknownWakeAt: Long? = null,
                                          mayCommit: () -> Boolean = { true }): Boolean {
        if (records.isEmpty()) return true
        val ok = try {
            tx { d ->
                val now = System.currentTimeMillis()
                if (!mayCommit() || HealthBackground.consentRevision.value != revision || d.settings() != expected ||
                    !expected.enabled || !expected.overnight || !expected.sleepV2 ||
                    now < (d.key("pauseUntil")?.toLongOrNull() ?: 0L)) return@tx false
                if (daytimeAsleepAt != null) {
                    val state = daytimeSleepState(d, daytimeAsleepAt)
                    if (!state.asleep && state.wakeAt == null ||
                        state.wakeAt?.let { wakeAt -> records.any { it.endMs > wakeAt } } == true) return@tx false
                }
                val proof = records.filter { it.kind == "sleepObservationV1" }
                // Only the terminal transaction may publish this distinct
                // proof, never alongside a strict marker or an ordinary append.
                if (proof.isNotEmpty() && (!notify || proof.size != 1 || records.last() != proof.single() ||
                        records.any { it.kind == "sleepSession" })) return@tx false
                val context = records.singleOrNull { it.kind == HealthWire.SLEEP_CONTEXT_V1 }
                if (records.any { it.kind == HealthWire.SLEEP_CONTEXT_V1 } &&
                    (!notify || context == null || records.last() != context || proof.isNotEmpty())) return@tx false
                purge(d, now)
                for (record in records) {
                    if ((record.kind !in HealthWire.sleepKinds && record.kind != "heartRate") ||
                        !appendInTx(d, record, expected, now, allowSleepObservation = proof.isNotEmpty(),
                            allowSleepContext = context != null)) throw BatchRejectedException()
                }
                val confirmedMain =
                    context?.values?.get("role") == 1.0 && context.values.getValue("activeEpochs") >= 60.0 &&
                    context.values.getValue("confirmation") > 0.0 && records.any {
                        it.kind == "sleepSession" && it.startMs == context.startMs && it.endMs == context.endMs
                    }
                if (confirmedMain && wake?.provisional == true && !wake.recovered && PendingPreWake.current() === wake)
                    d.persistWake(expected, wake.at)
                if (confirmedMain && unknownWakeAt != null && expected.scheduleStartHour == null && daytimeAsleepAt == null) {
                    if (unknownWakeAfterSleep(d, unknownWakeAt) == unknownWakeAt) d.rememberPreWake(unknownWakeAt)
                    else if (d.key("asleep") != "false" || !activityStateProofValid(d, requireFreshRegistration = false) ||
                        d.preWake(expected)?.let { it >= unknownWakeAt } != true) throw BatchRejectedException()
                }
                if (!mayCommit() || HealthBackground.consentRevision.value != revision) throw BatchRejectedException()
                true
            }
        } catch (_: BatchRejectedException) { false }
        if (ok && notify) notifySync()
        return ok
    }

    private fun SQLiteDatabase.temperatureShareSince(): Long? =
        if (settings().nightTemperatureSharing) key("nightTemperatureShareSince")?.toLongOrNull() else null

    private fun SQLiteDatabase.transferModes(includeTemperature: Boolean): String {
        val since = if (includeTemperature) temperatureShareSince() else null
        val ordinary = "NOT ($TEMPERATURE_MODES)"
        return if (since == null) ordinary else
            "($ordinary OR (mode='$SHARED_TEMPERATURE' AND created >= $since))"
    }

    /** Temperature stays in the auxiliary partition. The insert mode is immutable across replays. */
    internal suspend fun appendNightAuxiliary(records: List<HealthRecord>, expected: HealthSettings,
                                              revision: Long, mayCommit: () -> Boolean = { true }): Boolean {
        if (records.isEmpty()) return true
        val result = try {
            tx { d ->
                val now = System.currentTimeMillis()
                if (!mayCommit() || HealthBackground.consentRevision.value != revision || d.settings() != expected ||
                    !expected.enabled || !expected.overnight || !expected.sleepV2 || !expected.nightTemperature ||
                    now < (d.key("pauseUntil")?.toLongOrNull() ?: 0L)) return@tx false to false
                val shareSince = d.temperatureShareSince()
                var notify = false
                val since = listOf("masterSince", "nightSince", "nightTemperatureSince").maxOf {
                    d.key(it)?.toLongOrNull() ?: Long.MAX_VALUE
                }
                purge(d, now)
                for (record in records) {
                    val share = shareSince != null && record.startMs >= shareSince && now >= shareSince
                    if (record.kind != HealthWire.OVERNIGHT_TEMPERATURE || record.startMs < since ||
                        record.endMs !in (now - 14 * DAY)..(now + 1_000L) ||
                        !insert(d, record, if (share) SHARED_TEMPERATURE else LOCAL_TEMPERATURE, now))
                        throw BatchRejectedException()
                    notify = notify || share
                }
                if (!mayCommit() || HealthBackground.consentRevision.value != revision) throw BatchRejectedException()
                true to notify
            }
        } catch (_: BatchRejectedException) { false to false }
        if (result.second) notifySync()
        return result.first
    }

    suspend fun pending(limit: Int, includeRaw: Boolean = true, skip: Set<String> = emptySet(), includeSleepV2: Boolean = true,
                        includeSleepObservation: Boolean = false, includeNightTemperature: Boolean = false,
                        includeEnergyContext: Boolean = false, includeWakeEvidence: Boolean = false): List<HealthRecord> = tx { d ->
        if (!d.settings().enabled || limit <= 0) return@tx emptyList()
        purge(d,System.currentTimeMillis())
        val allowEnergy = includeSleepV2 && includeEnergyContext
        val allowObservation = includeSleepV2 && includeSleepObservation
        val allowWake = allowObservation && includeWakeEvidence
        val shareSince = if (includeNightTemperature && includeSleepV2) d.temperatureShareSince() else null
        val filters = buildList {
            add(d.transferModes(shareSince != null))
            if (!includeRaw) add("mode != 'raw'")
            if (!includeSleepV2) add("mode != 'sleepV2'")
            // Queue uses canonical JSON encodings; filter hidden observations in SQL before
            // iterating/limiting the page. The decoded-kind guard also covers noncanonical rows.
            if (!allowEnergy) add(hideEnergyKinds)
            if (!allowWake) add(hideWakeEvidence)
            if (!allowObservation) add("instr(record,'\"kind\":\"${HealthWire.SLEEP_OBSERVATION_V1}\"') = 0")
        }
        val where = if (filters.isEmpty()) "" else filters.joinToString(" AND ", " WHERE ")
        // Sort across the whole backlog, including pre-upgrade ECG rows. Keep
        // FIFO within each class. Do not let a corrupt row poison the page.
        val order = """ ORDER BY CASE WHEN mode='raw' THEN 3 WHEN mode='sleepV2' THEN 2
            WHEN instr(record,'"kind":"ecg"') > 0 THEN 1 ELSE 0 END, rowid"""
        d.rawQuery("SELECT id,record,mode FROM queue"+where+order,null).use { c ->
            buildList {
                while (size < limit.coerceAtMost(128) && c.moveToNext()) {
                    val id = c.getString(0)
                    if (id in skip) continue
                    val json = c.getString(1)
                    val row = try { HealthWire.decodeRecord(json, localTemperature = c.getString(2) == SHARED_TEMPERATURE) } catch (_: Exception) { continue }
                    if (row.id != id || (row.kind == HealthWire.OVERNIGHT_TEMPERATURE &&
                        (c.getString(2) != SHARED_TEMPERATURE || shareSince == null || row.startMs < shareSince)) || (row.kind == "ppg" && !includeRaw) ||
                        (!includeSleepV2 && row.kind in HealthWire.sleepKinds) ||
                        (!allowWake && row.kind == HealthWire.SLEEP_END_OBSERVED_V1) ||
                        (!allowObservation && row.kind == HealthWire.SLEEP_OBSERVATION_V1) ||
                        (!allowEnergy && row.kind in HealthWire.energyKinds)) continue
                    if (row.kind == "ecg" || row.kind == "ppg") {
                        if (HealthWire.records(row).size > HealthWire.MAX_BYTES) continue
                        // Requery after each waveform so new vitals go next.
                        if (isEmpty()) add(row)
                        break
                    }
                    add(HealthWire.sanitizeForWire(row))
                }
            }
        }
    }
    suspend fun acknowledge(ids: Collection<String>) = tx { d ->
        ids.distinct().chunked(200).forEach { part ->
            d.delete("queue","NOT ($TEMPERATURE_MODES) AND id IN ("+part.joinToString(",") { "?" }+")",part.toTypedArray())
        }; Unit
    }
    /** Most recent committed peer receipt. Unknown IDs never create a new receipt. */
    private val hideWakeEvidence = """instr(record,'"kind":"sleepEndObservedV1"') = 0"""
    private val hideEnergyKinds = HealthWire.energyKinds.joinToString(" AND ") {
        """instr(record,'"kind":"$it"') = 0"""
    }

    internal suspend fun lastAcknowledged(peer:String, includeEnergyContext: Boolean = false, includeWakeEvidence: Boolean = false):String? = tx { d ->
        if (d.settings().enabled && d.key("ackPeer") == peer && (includeEnergyContext || d.key("ackIdEnergy") != "true") && (includeWakeEvidence || d.key("ackIdWake") != "true")) d.key("ackId") else null
    }
    internal suspend fun lastAcknowledgedBatch(peer: String, includeEnergyContext: Boolean = false, includeWakeEvidence: Boolean = false): String? = tx { d ->
        if (d.settings().enabled && d.key("ackPeer") == peer &&
            (includeEnergyContext || d.key("ackBatchEnergy") != "true") && (includeWakeEvidence || d.key("ackBatchWake") != "true")) d.key("ackBatchDigest") else null
    }
    // Called only after a complete envelope has been delivered. `valid` is a short generation
    // check, evaluated after acquiring the SQLite writer. If ownership changes while waiting for
    // that writer (even if the same ID has been recreated), no deletion or receipt is allowed.
    // Once the writer is acquired and the check passes, other clears/reinserts cannot interleave
    // with this transaction. An ACK accepted before revoke may finish against those old rows.
    private fun SQLiteDatabase.receiptPeer(peer: String) {
        if (key("ackPeer") != peer) delete("kv", "k IN (?,?)", arrayOf("ackId", "ackBatchDigest"))
        put("ackPeer", peer)
    }
    internal suspend fun acknowledgePeer(peer:String,id:String, includeNightTemperature: Boolean = false, includeEnergyContext: Boolean = false, includeWakeEvidence: Boolean = false, valid: () -> Boolean = { true }): Boolean = tx { d ->
        if (!d.settings().enabled || !valid()) return@tx false
        val energyFilter = (if (includeEnergyContext) "" else " AND $hideEnergyKinds") +
            (if (includeWakeEvidence) "" else " AND $hideWakeEvidence")
        if (d.delete("queue","${d.transferModes(includeNightTemperature)}$energyFilter AND id=?",arrayOf(id)) == 1) {
            d.receiptPeer(peer)
            d.put("ackId", id)
            d.put("ackIdEnergy", includeEnergyContext)
            d.put("ackIdWake", includeWakeEvidence)
            true
        } else d.key("ackPeer") == peer && d.key("ackId") == id &&
            (includeEnergyContext || d.key("ackIdEnergy") != "true") && (includeWakeEvidence || d.key("ackIdWake") != "true")
    }
    internal suspend fun acknowledgePeerBatch(peer: String, ids: List<String>, batchDigestHex: String,
                                              includeNightTemperature: Boolean = false,
                                              includeEnergyContext: Boolean = false, includeWakeEvidence: Boolean = false,
                                              valid: () -> Boolean = { true }): Boolean {
        if (ids.isEmpty()) return false
        return tx { d ->
            if (!d.settings().enabled || !valid()) return@tx false
            val energyFilter = (if (includeEnergyContext) "" else " AND $hideEnergyKinds") +
            (if (includeWakeEvidence) "" else " AND $hideWakeEvidence")
            var deleted = 0
            ids.distinct().chunked(200).forEach { part ->
                deleted += d.delete("queue", "${d.transferModes(includeNightTemperature)}$energyFilter AND id IN (" + part.joinToString(",") { "?" } + ")", part.toTypedArray())
            }
            if (deleted > 0) {
                d.receiptPeer(peer)
                d.put("ackBatchDigest", batchDigestHex)
                d.put("ackBatchEnergy", includeEnergyContext)
                d.put("ackBatchWake", includeWakeEvidence)
                true
            } else d.key("ackPeer") == peer && d.key("ackBatchDigest") == batchDigestHex &&
                (includeEnergyContext || d.key("ackBatchEnergy") != "true") && (includeWakeEvidence || d.key("ackBatchWake") != "true")
        }
    }

    /** Wipe all queued and derived local data. Disabling collection also revokes the master flag. */
    suspend fun clear() {
        HealthBackground.workoutAuthorization.retire()
        val exportMutation = HealthWatchSync.beginLocalDataMutation()
        try {
        NightCaptureAudit.clear()
        NightPhaseAudit.clear()
        com.gw7.netbridge.diagnostics.WearDiagnosticLog.clearHealth()
        val clearedWake = tx { d ->
        d.delete("queue",null,null); d.delete("seen",null,null)
        d.execSQL("DELETE FROM kv WHERE k LIKE 'capability:%'")
        d.execSQL("DELETE FROM kv WHERE k LIKE 'day:%' OR k LIKE 'rawEnd:%' OR k LIKE 'dayEnd:%' OR k IN ('hrLast','asleep','sleepAt','pauseUntil','ackPeer','ackId','ackBatchDigest','profile.v1','hrv.baseline.v1','stress.baseline.v2')")
        d.put("wakeHoldUntil", 0)
        d.delete("kv", "k IN (?,?,?)", arrayOf("preWakeAt", "preLastAsleepAt", "sleepStopThrough"))
        d.delete("kv", "k IN (?,?,?,?,?)", arrayOf("whsRegistration", "whsConsentGeneration",
            "sleepActivityProof", "daytimeSleepAt", "daytimeWakeProof"))
        // Reject buffered observations from before the wipe.
        val now=System.currentTimeMillis(); listOf("masterSince","passiveSince","nightSince","rawSince","v2Since","nightTemperatureSince").forEach { d.put(it,now) }
        PendingPreWake.generation().also { generation ->
            generation.token?.let { d.put("handledWakeControl", it.id) }
        }
        }
        PendingPreWake.revoke(clearedWake)
        } finally { HealthWatchSync.endLocalDataMutation(app, exportMutation) }
    }

    internal suspend fun pauseNight(until: Long) { tx { it.put("pauseUntil",until) } }
    internal suspend fun firstSleepSlot(): Long = tx { d ->
        val since = listOf("monitorSince","v2Since","nightSince").maxOf { d.key(it)?.toLongOrNull() ?: 0L }
        (since + 29_999L) / 30_000L * 30_000L
    }
    private fun SQLiteDatabase.rememberPreWake(at: Long) {
        put("preWakeAt", maxOf(at, key("preWakeAt")?.toLongOrNull() ?: 0L))
        if ((key("preLastAsleepAt")?.toLongOrNull() ?: 0L) <= at)
            delete("kv", "k=?", arrayOf("preLastAsleepAt"))
    }

    private fun SQLiteDatabase.preWake(s: HealthSettings): Long? =
        key("preWakeAt")?.toLongOrNull() ?: if (s.sleepV2 && s.scheduleStartHour == null)
            // Upgrading from the older automatic 30-minute hold need not
            // restart morning PRE. The persisted hold encoded an explicit wake.
            key("wakeHoldUntil")?.toLongOrNull()?.takeIf { it > 30 * 60_000L }?.minus(30 * 60_000L)
        else null

    internal suspend fun markAwake(now: Long, pending: PendingPreWake.Token? = null) {
        tx { d ->
            if (pending != null) {
                if (pending.provisional || PendingPreWake.current() !== pending ||
                    d.key("handledWakeControl") == pending.id) return@tx
                d.put("handledWakeControl", pending.id)
            }
            d.persistWake(d.settings(), now)
        }
    }

    private fun SQLiteDatabase.persistWake(s: HealthSettings, at: Long) {
        if (!s.enabled || !s.overnight || at < (key("nightSince")?.toLongOrNull() ?: at)) return
        val event = key("sleepAt")?.toLongOrNull() ?: 0L
        if (s.sleepV2) {
            rememberPreWake(at)
            if (at < event) return
        }
        delete("kv", "k=?", arrayOf("sleepActivityProof"))
        put("asleep", "false")
        put("sleepAt", maxOf(at, event))
        put("wakeHoldUntil", maxOf(wakeHoldUntil(s, at), key("wakeHoldUntil")?.toLongOrNull() ?: 0L))
    }

    internal suspend fun releaseProvisionalWake(token: PendingPreWake.Token) {
        require(token.provisional)
        tx { d ->
            if (PendingPreWake.current() !== token) return@tx
            val since = maxOf(token.sleepSince ?: Long.MAX_VALUE, d.key("nightSince")?.toLongOrNull() ?: Long.MAX_VALUE)
            if (since <= token.at) {
                d.put("sleepStopThrough", maxOf(token.at, d.key("sleepStopThrough")?.toLongOrNull() ?: 0L))
            }
            val event = d.key("sleepAt")?.toLongOrNull()
            if (event != null && event in since..token.at && d.key("asleep") == "true") {
                // Keep the passive transition proof separate from its automatic start
                // state, so a later independently observed awake can still be accepted.
                d.put("asleep", "unknown")
                d.delete("kv", "k=?", arrayOf("sleepActivityProof"))
            }
        }
        PendingPreWake.complete(token)
    }

    internal suspend fun recoverPendingWake() {
        val token = PendingPreWake.current()?.takeIf { it.recovered } ?: return
        if (token.provisional) releaseProvisionalWake(token)
        else {
            markAwake(token.at, token)
            PendingPreWake.complete(token)
        }
    }

    /** One durable preparation decision for schedule ticks and immediately
     * before an actual registration; settings/hold/replay state read atomically. */
    internal suspend fun preEligibility(expected: HealthSettings, now: Long,
                                         zone: ZoneId = ZoneId.systemDefault()): PreEligibility {
        recoverPendingWake()
        fun pendingBlock(generation: PendingPreWake.Generation) =
            expected.enabled && expected.overnight && expected.sleepV2 &&
            (generation.unreadable ||
                generation.token?.let { it.provisional || now < nextPreWindowAfterWake(expected, it.at, zone) } == true)
        // Don't wait for a blocked store to stop a new PRE registration.
        val before = PendingPreWake.generation()
        if (pendingBlock(before)) return PreEligibility.POST_WAKE
        val result = tx { d ->
            if (d.settings() != expected) return@tx PreEligibility.DISABLED
            if (now < (d.key("pauseUntil")?.toLongOrNull() ?: 0L)) return@tx PreEligibility.PAUSED
            val time = preTimeEligibility(expected, now, d.preWake(expected), zone)
            if (time == PreEligibility.READY && now < (d.key("wakeHoldUntil")?.toLongOrNull() ?: 0L))
                PreEligibility.WAKE_HOLD else time
        }
        val after = PendingPreWake.generation()
        return if (pendingBlock(after) || before !== after) PreEligibility.POST_WAKE else result
    }

    /** A wake pending SQLite must not re-start an old automatic ACTIVE
     * session either. A real new current-boot ASLEEP event is allowed to
     * start while the older transaction finishes. Explicit bed bypasses
     * this automatic scheduling decision, not its other consent gates. */
    internal suspend fun scheduledNightAllowed(expected: HealthSettings, now: Long,
        requireAuthorizedActivity: Boolean = false): Boolean {
        return automaticSleepMode(expected, now, requireAuthorizedActivity) != null
    }

    internal suspend fun automaticSleepMode(expected: HealthSettings, now: Long,
        requireAuthorizedActivity: Boolean = true): AutomaticSleepMode? =
        automaticSleepAdmission(expected, now, requireAuthorizedActivity)?.mode

    internal suspend fun automaticSleepAdmission(expected: HealthSettings, now: Long,
        requireAuthorizedActivity: Boolean = true): AutomaticSleepAdmission? {
        recoverPendingWake()
        val decision = tx { d ->
            val generation = PendingPreWake.generation()
            val token = generation.token
            val zone = ZoneId.systemDefault()
            val since = d.key("sleepAt")?.toLongOrNull()?.takeIf { d.key("asleep") == "true" }
            val stop = d.key("sleepStopThrough")?.toLongOrNull() ?: 0L
            val currentSleep = since != null && since > stop &&
                since >= now - android.os.SystemClock.elapsedRealtime() && now - since in 0L until ACTIVE_ASLEEP_MAX_MS
            val proofGrant = if (currentSleep && activityStateProofValid(d, requireFreshRegistration = true))
                currentRegistration(d)?.grant else null
            val verified = proofGrant != null
            val pendingBlock = expected.sleepV2 && (generation.unreadable || token?.provisional == true || token != null &&
                !(currentSleep && (!requireAuthorizedActivity || verified) && requireNotNull(since) > token.at) &&
                (expected.scheduleStartHour == null || now < wakeHoldUntil(expected, token.at)))
            val inside = expected.insideSchedule(Instant.ofEpochMilli(now).atZone(zone).hour)
            val daytime = currentSleep && expected.daytimeNapAllowed(Instant.ofEpochMilli(requireNotNull(since)).atZone(zone).hour)
            val mode = when {
                inside -> AutomaticSleepMode.SCHEDULED_NIGHT
                daytime && verified -> AutomaticSleepMode.WHS_DAYTIME_NAP
                expected.scheduleStartHour == null && currentSleep && (!requireAuthorizedActivity || verified) ->
                    AutomaticSleepMode.WHS_SLEEP.takeUnless { daytime }
                else -> null
            }
            generation to mode?.takeIf {
                expected.enabled && expected.overnight && d.settings() == expected && !pendingBlock &&
                    now >= (d.key("pauseUntil")?.toLongOrNull() ?: 0L) &&
                    now >= (d.key("wakeHoldUntil")?.toLongOrNull() ?: 0L)
            }?.let { AutomaticSleepAdmission(it, since.takeIf { verified }, zone, proofGrant) }
        }
        return decision.second.takeIf { PendingPreWake.generation() === decision.first }
    }

    internal suspend fun stillNapStoreAllowed(expected: HealthSettings, now: Long): Boolean = tx { d ->
        val generation = PendingPreWake.generation()
        d.settings() == expected && !generation.unreadable && generation.token == null &&
            now >= (d.key("pauseUntil")?.toLongOrNull() ?: 0L) &&
            now >= (d.key("wakeHoldUntil")?.toLongOrNull() ?: 0L) &&
            (d.key("sleepStopThrough")?.toLongOrNull()?.let { stop ->
                val nextSleep = d.key("sleepAt")?.toLongOrNull()
                now > stop && (d.key("asleep") != "true" || nextSleep != null && nextSleep > stop)
            } ?: true)
    }

    internal suspend fun holdingWake(now: Long) = tx { now < (it.key("wakeHoldUntil")?.toLongOrNull() ?: 0L) }
    internal suspend fun paused(now: Long) = tx { now < (it.key("pauseUntil")?.toLongOrNull() ?: 0L) }
    internal suspend fun asleepSince(): Long? = tx { d ->
        if (d.key("asleep") == "true" && (d.key("sleepActivityProof")==null ||
                activityStateProofValid(d,requireFreshRegistration=false))) d.key("sleepAt")?.toLongOrNull() else null
    }
    internal suspend fun verifiedAsleepSince(): Long? = tx { d ->
        if (d.key("asleep") == "true" && activityStateProofValid(d, requireFreshRegistration = false))
            d.key("sleepAt")?.toLongOrNull() else null
    }
    internal suspend fun observedWakeSince(session: Long): Boolean = tx { d ->
        d.key("asleep") == "false" && (d.key("sleepAt")?.toLongOrNull() ?: return@tx false) >= session
    }

    // This is an actual, authorized AWAKE transition, never an inferred
    // schedule end, timer, recovered journal entry, or WHS UNKNOWN.
    private fun verifiedWakeAt(d: SQLiteDatabase, since: Long, asleepProofAt: Long?): Long? =
        asleepProofAt?.let { daytimeSleepState(d, it).wakeAt }?.takeIf { it > since }

    internal suspend fun verifiedWakeAtSince(since: Long, asleepProofAt: Long?): Long? =
        tx { d -> verifiedWakeAt(d, since, asleepProofAt) }

    internal suspend fun observedUnknownAfterSleepSince(since: Long): Long? = tx { d ->
        unknownWakeAfterSleep(d, since)
    }

    private fun unknownWakeAfterSleep(d: SQLiteDatabase, since: Long): Long? {
        if (d.key("asleep") != "unknown") return null
        val at = d.key("sleepAt")?.toLongOrNull()?.takeIf { it >= since } ?: return null
        val proof = d.key("sleepActivityProof")?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        return at.takeIf {
            proof.optBoolean("afterAsleep") && proof.getLong("at") == at && activityProofValid(d, proof, at)
        }
    }
    internal data class DaytimeSleepState(val asleep: Boolean, val wakeAt: Long?)

    /** The single ACTIVE capture pins its proof before opening providers. Later
     * activity writes can replace the current state without erasing its wake. */
    internal suspend fun beginDaytimeSleepCapture(asleepAt: Long): Boolean = tx { d ->
        if (!verifiedSleepMatches(d, asleepAt)) return@tx false
        d.put("daytimeSleepAt", asleepAt)
        d.delete("kv", "k=?", arrayOf("daytimeWakeProof"))
        true
    }

    internal suspend fun daytimeSleepState(asleepAt: Long): DaytimeSleepState =
        tx { daytimeSleepState(it, asleepAt) }

    private fun verifiedSleepMatches(d: SQLiteDatabase, asleepAt: Long): Boolean =
        d.key("asleep") == "true" && d.key("sleepAt")?.toLongOrNull() == asleepAt &&
            activityStateProofValid(d, requireFreshRegistration = false)

    private fun daytimeSleepState(d: SQLiteDatabase, asleepAt: Long): DaytimeSleepState {
        if (d.key("daytimeSleepAt")?.toLongOrNull() != asleepAt) return DaytimeSleepState(false, null)
        val proof = d.key("daytimeWakeProof")?.let { runCatching { JSONObject(it) }.getOrNull() }
        val wake = proof?.getLong("at")?.takeIf { it > asleepAt && activityProofValid(d, proof, it) }
        return DaytimeSleepState(wake == null && verifiedSleepMatches(d, asleepAt), wake)
    }

    private fun currentRegistration(d: SQLiteDatabase) = WhsRegistration.decode(d.key("whsRegistration"))
    private fun registrationConsent(d: SQLiteDatabase) =
        d.key("whsConsentGeneration") ?: java.util.UUID.randomUUID().toString().also {
            d.put("whsConsentGeneration",it)
        }

    /** Invoked only when a real WHS registration is about to be issued. A pending write
     * cannot authorize a callback; the registration Future must actually complete. */
    internal suspend fun beginPassiveRegistration(): String? {
        val grant=ActivityGrantFence.current(app) ?: return null
        val boot=bootCount()
        val revision=HealthBackground.consentRevision.value
        val zone=ZoneId.systemDefault().id
        if (boot < 0) return null
        return tx { d ->
            if (!d.settings().let { it.enabled && (it.passive || it.overnight) } ||
                ActivityGrantFence.current(app)?.token != grant.token || bootCount()!=boot ||
                ZoneId.systemDefault().id!=zone || HealthBackground.consentRevision.value!=revision) return@tx null
            // Do not date the new registration before a possibly blocked writer.
            val elapsed=android.os.SystemClock.elapsedRealtime()
            val wall=provenanceWall()
            val consent=registrationConsent(d)
            val prior=currentRegistration(d)
            val previous=prior?.takeIf { it.confirmed && it.grant==grant.token &&
                it.consent==consent && it.boot==boot && it.zone==zone && it.revision==revision && registrationClockValid(it) }
            if (d.settings().passive && prior?.confirmed==true && previous==null)
                notePassiveCoverage(d,localDay(wall),zone,PassiveCoverageReason.COLD_CONTINUITY_UNPROVEN)
            val next=WhsRegistration(java.util.UUID.randomUUID().toString(),consent,grant.token,boot,zone,revision,
                elapsed,wall,elapsed,previousHistoryFrom=previous?.historyFrom,
                previousActivity=previous?.activity ?: false,previousRoutes=previous?.routes ?: emptySet())
            d.put("whsRegistration",next.encode())
            if (ActivityGrantFence.current(app)?.token != grant.token || HealthBackground.consentRevision.value!=revision)
                error("WHS access changed before registration")
            next.token
        }
    }

    internal suspend fun commitPassiveRegistration(token: String, activity: Boolean, passive: Boolean,
        routes: Set<String>, issuedElapsed:Long?=null): Boolean = tx { d ->
        val pending=currentRegistration(d)?.takeIf { it.token==token && !it.confirmed } ?: return@tx false
        val s=d.settings()
        if (!registrationCurrent(d,pending,allowPending=true) || !s.enabled ||
            passive != routes.isNotEmpty() || passive && !s.passive ||
            activity && !s.whsActivityDesired ||
            !passive && !activity) return@tx false
        val issued=issuedElapsed ?: pending.beganElapsed
        if (issued !in pending.beganElapsed..android.os.SystemClock.elapsedRealtime()) return@tx false
        val previous=pending.previousHistoryFrom?.takeIf { pending.previousActivity==activity && pending.previousRoutes==routes }
        val committed=pending.copy(beganElapsed=issued,beganWall=pending.beganWall+(issued-pending.beganElapsed),
            historyFrom=previous ?: issued,activity=activity,routes=routes,
            confirmed=true,previousHistoryFrom=null,previousRoutes=emptySet(),previousActivity=false)
        // A changed route/epoch cannot keep a prior HW pairing or wake-scale baseline.
        // An identical successful replacement retains proven same-grant raw continuity.
        if (previous==null && d.key("day:stepsIdentity")!=null)
            resetStepCalibration(d,committed.beganWall)
        d.put("whsRegistration",committed.encode())
        if (!registrationCurrent(d,committed)) error("WHS access changed before registration commit")
        true
    }

    internal suspend fun matchingCurrentPassiveRegistration(activity: Boolean, routes: Set<String>): Boolean =
        tx { d ->
            val reg = currentRegistration(d) ?: return@tx false
            reg.activity == activity && reg.routes == routes && registrationCurrent(d, reg) &&
                registrationClockValid(reg)
        }

    internal suspend fun hasCurrentActivityRegistration(): Boolean = tx { d ->
        val reg = currentRegistration(d) ?: return@tx false
        reg.activity && registrationCurrent(d, reg) && registrationClockValid(reg)
    }

    private fun registrationClockValid(reg: WhsRegistration): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        return now >= reg.beganElapsed &&
            kotlin.math.abs((provenanceWall() - now) - (reg.beganWall - reg.beganElapsed)) <=
                ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS
    }

    internal suspend fun clearPassiveRegistration() = tx { d ->
        d.delete("kv","k=?",arrayOf("whsRegistration"))
        Unit
    }

    private fun registrationCurrent(d: SQLiteDatabase, registration: WhsRegistration, allowPending: Boolean=false): Boolean =
        (registration.confirmed || allowPending) &&
            d.settings().let { it.enabled && (it.passive || it.overnight) } &&
            currentRegistration(d)?.token==registration.token &&
            d.key("whsConsentGeneration")==registration.consent && bootCount()==registration.boot &&
            ZoneId.systemDefault().id==registration.zone &&
            HealthBackground.consentRevision.value==registration.revision &&
            ActivityGrantFence.current(app)?.token==registration.grant

    internal suspend fun captureActivityAuthorization(at: Long, receiptWall: Long, receiptElapsed: Long,
        boot: Int, zone: String, grant: ActivityGrantStamp, revision: Long,
        kind: ActivityTransitionKind = ActivityTransitionKind.STRICT,
        reject: (SleepReason) -> Unit = {}): ActivityEventAuthorization? = tx { d ->
        fun denied(reason: SleepReason): ActivityEventAuthorization? {
            reject(reason)
            return null
        }
        val reg = currentRegistration(d) ?: return@tx denied(SleepReason.NO_REGISTRATION)
        if (!reg.confirmed) return@tx denied(SleepReason.REGISTRATION_PENDING)
        if (!reg.activity) return@tx denied(SleepReason.NO_REGISTRATION)
        if (reg.boot != boot || bootCount() != boot) return@tx denied(SleepReason.BOOT_CHANGED)
        if (reg.zone != zone || ZoneId.systemDefault().id != zone) return@tx denied(SleepReason.ZONE_CHANGED)
        if (reg.revision != revision || d.key("whsConsentGeneration") != reg.consent ||
            HealthBackground.consentRevision.value != revision) return@tx denied(SleepReason.CONSENT_CHANGED)
        if (ActivityGrantFence.current(app) == null) return@tx denied(SleepReason.NO_ACTIVITY_GRANT)
        if (reg.grant != grant.token || !registrationCurrent(d, reg)) return@tx denied(SleepReason.REGISTRATION_CHANGED)
        val age = receiptWall - at
        if (age < 0L) return@tx denied(SleepReason.FUTURE_EVENT)
        if (age > kind.deliveryLimit) return@tx denied(SleepReason.EVENT_TOO_OLD)
        if (!registrationClockValid(reg) ||
            kotlin.math.abs((receiptWall - receiptElapsed) - (reg.beganWall - reg.beganElapsed)) >
                ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS) return@tx denied(SleepReason.CLOCK_MISMATCH)
        if (receiptElapsed - age < grant.sinceElapsed) return@tx denied(SleepReason.BEFORE_GRANT)
        val eventElapsed = activityEventElapsed(reg, at, receiptWall, receiptElapsed, grant.sinceElapsed, kind)
            ?: return@tx denied(SleepReason.BEFORE_REGISTRATION)
        val result = ActivityEventAuthorization(reg, at, eventElapsed, receiptElapsed, kind)
        if (!activityAuthorizationValid(d, result, at, kind.asleep)) return@tx denied(SleepReason.WRITER_EXPIRED)
        result
    }

    private fun activityAuthorizationValid(d: SQLiteDatabase, authorization: ActivityEventAuthorization,
        at: Long, asleep: Boolean?): Boolean {
        val r=authorization.registration
        val nowElapsed=android.os.SystemClock.elapsedRealtime()
        val grant=ActivityGrantFence.current(app) ?: return false
        return authorization.at==at && at>=r.beganWall && authorization.kind.permits(asleep) && r.activity && registrationCurrent(d,r) &&
            grant.token==r.grant && authorization.eventElapsed>=maxOf(grant.sinceElapsed,r.beganElapsed) &&
            authorization.receivedElapsed - authorization.eventElapsed in 0L..authorization.kind.deliveryLimit &&
            nowElapsed - authorization.receivedElapsed in 0L..ACTIVITY_WRITER_MAX_DELAY_MS &&
            kotlin.math.abs((provenanceWall()-nowElapsed)-(r.beganWall-r.beganElapsed)) <=
                ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS
    }

    private fun activityProof(auth: ActivityEventAuthorization): JSONObject {
        val r=auth.registration
        return JSONObject().put("registration",r.token).put("consent",r.consent)
            .put("grant",r.grant).put("boot",r.boot).put("zone",r.zone).put("revision",r.revision)
            .put("at",auth.at).put("elapsed",auth.eventElapsed).put("receiptElapsed",auth.receivedElapsed)
    }

    private fun activityStateProofValid(d: SQLiteDatabase, requireFreshRegistration: Boolean): Boolean {
        val proof=d.key("sleepActivityProof")?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return false
        val at=d.key("sleepAt")?.toLongOrNull() ?: return false
        if (proof.getLong("at")!=at || !activityProofValid(d, proof, at)) return false
        if (!requireFreshRegistration) return true
        val reg=currentRegistration(d) ?: return false
        val now = android.os.SystemClock.elapsedRealtime()
        val eventElapsed = proof.getLong("elapsed")
        val receipt = proof.optLong("receiptElapsed", -1L)
        return reg.activity && registrationCurrent(d,reg) && reg.token==proof.getString("registration") &&
            at>=reg.beganWall && eventElapsed>=reg.beganElapsed && receipt in eventElapsed..now &&
            now - receipt <= ASLEEP_START_RETRY_MS
    }

    private fun activityProofValid(d: SQLiteDatabase, proof: JSONObject, at: Long): Boolean {
        val grant=ActivityGrantFence.current(app) ?: return false
        val eventElapsed=proof.getLong("elapsed")
        if (proof.getString("grant")!=grant.token || eventElapsed<grant.sinceElapsed ||
            proof.getInt("boot")!=bootCount() || proof.getString("zone")!=ZoneId.systemDefault().id ||
            proof.getString("consent")!=d.key("whsConsentGeneration") ||
            proof.getLong("revision")!=HealthBackground.consentRevision.value) return false
        val now = android.os.SystemClock.elapsedRealtime()
        return now - eventElapsed in 0L until ACTIVE_ASLEEP_MAX_MS &&
            kotlin.math.abs((provenanceWall() - now) - (at - eventElapsed)) <=
                ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS
    }

    private class ActivityAuthorizationChanged : RuntimeException()

    /** Commit control state separately: capacity/allocation of a passive history
     * notification must not roll back an actual wake or sleep transition. */
    internal suspend fun applyActivityState(at: Long, asleep: Boolean?, now: Long,
        authorization: ActivityEventAuthorization? = null, mayCommit: () -> Boolean = { true },
        rejected: (SleepReason) -> Unit = {}): Boolean {
        recoverPendingWake()
        return try { tx { d ->
        if (!mayCommit() || authorization != null && !activityAuthorizationValid(d,authorization,at,asleep)) {
            rejected(if (authorization != null &&
                android.os.SystemClock.elapsedRealtime() - authorization.receivedElapsed > ACTIVITY_WRITER_MAX_DELAY_MS)
                SleepReason.WRITER_EXPIRED else SleepReason.REGISTRATION_CHANGED)
            return@tx false
        }
        val s=d.settings()
        if (!s.enabled || (!s.passive && !s.overnight) || at < now-14*DAY || at > now+1000L) return@tx false
        val preWake = listOfNotNull(d.preWake(s), PendingPreWake.current()?.takeUnless { it.provisional }?.at).maxOrNull()
        // A *new* current-boot, non-future ASLEEP after an explicit/observed
        // V2 wake may open a new active session. Do not remove the distinct
        // PRE suppression, and do not turn old/duplicate callbacks into starts.
        val freshAfterWake = s.sleepV2 && asleep == true && preWake != null && at > preWake &&
            at in (now - android.os.SystemClock.elapsedRealtime())..now
        if (s.overnight && at >= (d.key("nightSince")?.toLongOrNull() ?: now) &&
            at > (d.key("sleepAt")?.toLongOrNull() ?: 0L) &&
            (asleep != true || at > (d.key("sleepStopThrough")?.toLongOrNull() ?: 0L)) &&
            (asleep != true || at >= (d.key("wakeHoldUntil")?.toLongOrNull() ?: 0L) || freshAfterWake)) {
            if (s.sleepV2) {
                if (asleep == true) {
                    d.put("preLastAsleepAt", at)
                    if (freshAfterWake) {
                        // Retain the wake instant if it came from the pre-v2
                        // hold migration before clearing the short hold.
                        d.put("preWakeAt", requireNotNull(preWake))
                        d.put("wakeHoldUntil", 0)
                    }
                } else if (asleep == false &&
                    (d.key("asleep") == "true" || d.key("preLastAsleepAt") != null)) {
                    // Unknown events are not wakes; following a real asleep
                    // observation only the first explicit awake arms the PRE hold.
                    d.rememberPreWake(at)
                }
            }
            val daytimeSleepAt = d.key("daytimeSleepAt")?.toLongOrNull()
            val proof = authorization?.let(::activityProof)
            if (authorization?.kind == ActivityTransitionKind.UNKNOWN && proof != null &&
                s.sleepV2 && s.scheduleStartHour == null) {
                // Keep the first authorized exit if WHS repeats UNKNOWN with a later timestamp.
                if (unknownWakeAfterSleep(d, 0L) != null) {
                    rejected(SleepReason.REPLAY)
                    return@tx false
                }
                if (d.key("asleep") == "true" && activityStateProofValid(d, requireFreshRegistration = false))
                    proof.put("afterAsleep", true)
            }
            if (daytimeSleepAt != null && at > daytimeSleepAt && d.key("daytimeWakeProof") == null) {
                if (asleep == false && proof != null) d.put("daytimeWakeProof", proof)
                if (asleep == true) d.delete("kv", "k=?", arrayOf("daytimeSleepAt"))
            }
            d.put("asleep", asleep?.toString() ?: "unknown"); d.put("sleepAt",at)
            if (proof != null) d.put("sleepActivityProof", proof)
            else d.delete("kv","k=?",arrayOf("sleepActivityProof")) // legacy fixture route only
            if (!mayCommit() || authorization != null && !activityAuthorizationValid(d,authorization,at,asleep)) throw ActivityAuthorizationChanged()
            return@tx true
        }
        // A valid replay may still retry outbox insert, but does not re-evaluate
        // production scheduling as a new activity transition.
        if (authorization != null) rejected(
            if (asleep == true && (at <= (d.key("sleepStopThrough")?.toLongOrNull() ?: 0L) ||
                    at < (d.key("wakeHoldUntil")?.toLongOrNull() ?: 0L))) SleepReason.WAKE_FENCE
            else SleepReason.REPLAY)
        authorization == null
        } } catch (_: ActivityAuthorizationChanged) {
            rejected(SleepReason.REGISTRATION_CHANGED)
            false
        }
    }

    /** The optional historical event stays retryable when capacity is
     * exhausted. Seen and insertion are atomic, with no tombstone on failure. */
    internal suspend fun enqueueActivityEvent(at: Long, asleep: Boolean?, now: Long,
        authorization: ActivityEventAuthorization? = null, mayCommit: () -> Boolean = { true }): Boolean = try { tx { d ->
        if (!mayCommit() || authorization != null && !activityAuthorizationValid(d,authorization,at,asleep)) return@tx false
        val s = d.settings()
        if (!s.enabled || !s.passive || asleep == null ||
            at < maxOf(d.key("passiveSince")?.toLongOrNull() ?: now, now-14*DAY) || at > now+1000L)
            return@tx false
        val id = stableId("sleep:"+at+":"+asleep)
        purge(d, now)
        if (!seen(d, id, now)) {
            if (!mayCommit() || authorization != null && !activityAuthorizationValid(d,authorization,at,asleep)) throw ActivityAuthorizationChanged()
            return@tx false
        }
        if (!insert(d, HealthRecord(id, "sleepState", at, at,
                mapOf("asleep" to if(asleep) 1.0 else 0.0), "wear", "unknown"), "passive", now)) {
            d.delete("seen", "id=?", arrayOf(id))
            if (!mayCommit() || authorization != null && !activityAuthorizationValid(d,authorization,at,asleep)) throw ActivityAuthorizationChanged()
            return@tx false
        }
        if (!mayCommit() || authorization != null && !activityAuthorizationValid(d,authorization,at,asleep)) throw ActivityAuthorizationChanged()
        true
    }.also { if(it) notifySync() } } catch (_: ActivityAuthorizationChanged) { false }

    // Preserve the caller/test contract: true means the history event was
    // enqueued, not merely that scheduling accepted the local transition.
    internal suspend fun activity(at: Long, asleep: Boolean?, now: Long): Boolean {
        if (!applyActivityState(at, asleep, now)) return false
        return enqueueActivityEvent(at, asleep, now)
    }

    private fun seen(d: SQLiteDatabase, id: String, now: Long): Boolean = d.insertWithOnConflict("seen",null,
        ContentValues().apply { put("id",id); put("created",now) },SQLiteDatabase.CONFLICT_IGNORE) != -1L

    private fun localDay(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    /** The daily counter survives delivery and restart. ACK removes queue rows only. */
    suspend fun observedStepsToday(): Int? = tx { d ->
        if (!d.settings().passive) return@tx null
        val day = d.key("day:steps")?.split(";") ?: return@tx null
        if (day[0] == localDay(System.currentTimeMillis())) day[2].toDouble().toInt() else null
    }
    suspend fun todaySteps(): Int = observedStepsToday() ?: 0

    /** Check the workout-only authorization again while holding the durable writer. */
    internal suspend fun appendAuthorizedWorkout(record: HealthRecord, authorized: () -> Boolean): Boolean {
        if (record.kind != HealthWire.WORKOUT_SESSION_V1) return false
        val ok = try {
            tx { d ->
                if (!authorized()) return@tx false
                val now = System.currentTimeMillis()
                purge(d, now)
                if (!appendInTx(d,record,null,now) || !authorized()) throw BatchRejectedException()
                true
            }
        } catch (_: BatchRejectedException) { false }
        if (ok) notifySync()
        return ok
    }

    /** May be partial; null is unknown/no authorized reading. No sensor poll. */
    internal suspend fun observedElevationGainToday(now: Long = System.currentTimeMillis()): Double? = tx { d ->
        val registration = currentRegistration(d) ?: return@tx null
        if (!registrationCurrent(d, registration) || !registrationClockValid(registration)) return@tx null
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val scope = access(d, now, bootCount(), ZoneId.systemDefault().id, create = false) ?: return@tx null
        val daily = "elevationGain:daily" in registration.routes
        if (!daily && "elevationGain:delta" !in registration.routes) return@tx null
        val auth = PassiveCallbackAuthorization(scope, HealthBackground.consentRevision.value, registration, elapsed, now)
        val ledger = PassiveElevationLedger.decode(d.key(PassiveElevationLedger.KEY))
            ?.takeIf { it.scope == PassiveElevationLedger.scope(auth) && it.day == scope.day && it.daily == daily }
        ledger?.observedMeters?.takeIf { passiveCallbackAccessValid(auth) }
    }

    private fun bootCount() = android.provider.Settings.Global.getInt(
        app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)

    private fun access(d: SQLiteDatabase, now: Long, boot: Int, zone: String,
        create: Boolean = true): StepAccessScope? {
        if (!d.settings().let { it.enabled && it.passive }) return null
        val grant = ActivityGrantFence.current(app)
        if (grant == null) {
            if (d.key("day:stepsAccess") != null || d.key("day:stepsIdentity") != null)
                resetStepCalibration(d,now, revoke = true)
            return null
        }
        val since = d.key("passiveSince")?.toLongOrNull() ?: return null
        if (d.key("day:stepsGrant") != grant.token) {
            if (d.key("day:stepsAccess") != null || d.key("day:stepsIdentity") != null) {
                // A process/permission epoch changed. Discard old calibration/cache even
                // if the app never received the Health Services permission-lost callback.
                val cutoff = now - (android.os.SystemClock.elapsedRealtime() - grant.sinceElapsed).coerceAtLeast(0L)
                resetStepCalibration(d,cutoff,revoke = true)
            }
            d.put("day:stepsGrant",grant.token)
        }
        val consent = d.key("day:stepsAccess") ?: if (create) {
            java.util.UUID.randomUUID().toString().also { d.put("day:stepsAccess",it) }
        } else return null
        return StepAccessScope(boot, Instant.ofEpochMilli(now).atZone(ZoneId.of(zone)).toLocalDate().toString(),
            zone, since, consent, grant.token, grant.sinceElapsed)
    }

    internal suspend fun passiveAccessScope(now: Long = System.currentTimeMillis(),
        boot: Int = bootCount(), zone: String = ZoneId.systemDefault().id): StepAccessScope? =
        tx { access(it,now,boot,zone) }

    internal suspend fun capturePassiveAuthorization(receiptWall: Long, receiptElapsed: Long,
        boot: Int, zone: String, grant: ActivityGrantStamp, revision: Long): PassiveCallbackAuthorization? = tx { d ->
        if (boot<0 || bootCount()!=boot || ZoneId.systemDefault().id!=zone ||
            HealthBackground.consentRevision.value!=revision ||
            ActivityGrantFence.current(app)?.token!=grant.token) return@tx null
        val scope=access(d,receiptWall,boot,zone)?.takeIf { it.grantToken==grant.token } ?: return@tx null
        val result=PassiveCallbackAuthorization(scope,revision,currentRegistration(d),receiptElapsed,receiptWall)
        result.takeIf { passiveCallbackAccessValid(it) }
    }

    private fun passiveCallbackAccessValid(auth: PassiveCallbackAuthorization): Boolean =
        ActivityGrantFence.current(app)?.token==auth.access.grantToken && bootCount()==auth.access.boot &&
            ZoneId.systemDefault().id==auth.access.zone && HealthBackground.consentRevision.value==auth.revision

    private fun coverageKey(day:String,zone:String) = "day:passiveCoverage:$day:" + stableId(zone)
    private fun notePassiveCoverage(d: SQLiteDatabase, day:String, zone:String, reason:PassiveCoverageReason,
        dropped:Boolean=false, recovered:Boolean=false) {
        val key=coverageKey(day,zone)
        val o=d.key(key)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val reasons=runCatching { o.getJSONArray("reasons") }.getOrElse { org.json.JSONArray() }
        if ((0 until reasons.length()).none { reasons.optString(it)==reason.name }) reasons.put(reason.name)
        o.put("reasons",reasons)
        fun increment(key:String, add:Boolean):Long {
            val old=o.optLong(key).coerceAtLeast(0L)
            return if (add && old<Long.MAX_VALUE) old+1L else old
        }
        o.put("droppedPointAttempts",increment("droppedPointAttempts",dropped))
        o.put("recoveredDailyAggregates",increment("recoveredDailyAggregates",recovered))
        d.put(key,o)
        // Bounded metadata only. Keep at most 64 day/zone summaries, no sample details.
        d.execSQL("DELETE FROM kv WHERE k LIKE 'day:passiveCoverage:%' AND k NOT IN " +
            "(SELECT k FROM kv WHERE k LIKE 'day:passiveCoverage:%' ORDER BY k DESC LIMIT 64)")
    }

    private fun noteCoverageForPoint(d:SQLiteDatabase, auth:PassiveCallbackAuthorization, p:PassivePoint,
        reason:PassiveCoverageReason, dropped:Boolean=false, recovered:Boolean=false) {
        val zone=ZoneId.of(auth.access.zone)
        val endpoint=p.elapsedEndMs
        val knownDay=p.bootSeq==auth.access.boot && p.captureZone==auth.access.zone &&
            endpoint!=null && endpoint in 0L..auth.receiptElapsed &&
            p.end==auth.receiptWall-(auth.receiptElapsed-endpoint)
        val last=Instant.ofEpochMilli(if(knownDay) p.end else auth.receiptWall).atZone(zone).toLocalDate()
        val first=if(knownDay && !p.daily && p.start<=p.end)
            Instant.ofEpochMilli(p.start).atZone(zone).toLocalDate() else last
        // Bound by retention; an uncertain clock is recorded against receipt day, not
        // invented historical dates. Counts mean rejected point attempts touching a day.
        var day=maxOf(first,last.minusDays(14))
        while (!day.isAfter(last)) {
            notePassiveCoverage(d,day.toString(),zone.id,reason,dropped,recovered)
            day=day.plusDays(1)
        }
    }

    internal suspend fun passiveCoverage(day:String,zone:String): PassiveCoverageSummary = tx { d ->
        val o=d.key(coverageKey(day,zone))?.let { JSONObject(it) }
        val reasons=o?.optJSONArray("reasons")
        PassiveCoverageSummary(o?.optLong("droppedPointAttempts") ?: 0L,
            o?.optLong("recoveredDailyAggregates") ?: 0L,
            (0 until (reasons?.length() ?: 0)).mapNotNull { i ->
                runCatching { PassiveCoverageReason.valueOf(requireNotNull(reasons).getString(i)) }.getOrNull()
            }.toSet())
    }

    private fun stepIdentity(d: SQLiteDatabase): StepIdentity? =
        d.key("day:stepsIdentity")?.let { JSONObject(it) }?.let {
            StepIdentity(StepAccessScope(it.getInt("boot"),it.getString("day"),it.getString("zone"),
                it.getLong("since"),it.getString("consent"),it.optString("grantToken"),
                it.optLong("grantSinceElapsed",0L)),it.getString("generation"))
        }

    private fun newStepIdentity(d: SQLiteDatabase, access: StepAccessScope): StepIdentity {
        clearStepWakeEvidence(d)
        d.delete("kv", "k IN (?,?)", arrayOf("day:stepsAnchor","day:stepsBaseline"))
        return StepIdentity(access,java.util.UUID.randomUUID().toString()).also {
            d.put("day:stepsIdentity", JSONObject().put("boot",access.boot).put("day",access.day)
                .put("zone",access.zone).put("since",access.since).put("consent",access.consent)
                .put("grantToken",access.grantToken).put("grantSinceElapsed",access.grantSinceElapsed)
                .put("generation",it.generation))
        }
    }

    private fun baselineFor(d: SQLiteDatabase, identity: StepIdentity): JSONObject? =
        d.key("day:stepsBaseline")?.let { JSONObject(it) }?.takeIf {
            it.optString("generation") == identity.generation
        }

    internal suspend fun stepSnapshotIdentity(now: Long = System.currentTimeMillis(), boot: Int = bootCount(),
        zone: String = ZoneId.systemDefault().id, requireCurrentRegistration:Boolean=false): StepIdentity? = tx { d ->
        val access = access(d,now,boot,zone)?.takeIf { it.boot >= 0 } ?: return@tx null
        if (requireCurrentRegistration && !registeredStepsCurrent(d)) return@tx null
        val stored = stepIdentity(d) ?: return@tx null
        if (stored.access != access) {
            // Observing a changed zone/day/boot/consent permanently retires the previous
            // generation, even if the wall clock/zone changes back before the next sample.
            newStepIdentity(d,access)
            return@tx null
        }
        stored.takeIf { baselineFor(d,it) != null }
    }

    private fun registeredStepsCurrent(d:SQLiteDatabase):Boolean =
        currentRegistration(d)?.let { r -> registrationCurrent(d,r) &&
            ("steps:daily" in r.routes || "steps:delta" in r.routes) } == true

    private fun wakeEvidenceKey(scale: StepWakeScale) = "day:wakeSteps:" + scale.name
    private fun clearStepWakeEvidence(d: SQLiteDatabase) {
        // Old C3 entries stored projected UI totals: never migrate them as evidence.
        d.delete("kv", "k=?", arrayOf("day:stepsEvidence"))
        d.execSQL("DELETE FROM kv WHERE k LIKE 'day:wakeSteps:%'")
    }

    /** Two absolute scales and an independent interval-delta scale. Do not mix the UI's
     * reconciled daily total with any of them, even when their values happen to coincide. */
    internal suspend fun observedStepEvidence(now: Long? = null,
        elapsed: Long? = null, boot: Int? = null, zone: String? = null,
        requireCurrentRegistration: Boolean = false): StepWakeEvidence? = tx { d ->
        if (requireCurrentRegistration && !registeredStepsCurrent(d)) return@tx null
        val writerWall=now ?: System.currentTimeMillis()
        val writerElapsed=elapsed ?: android.os.SystemClock.elapsedRealtime()
        val a = access(d,writerWall,boot ?: bootCount(),zone ?: ZoneId.systemDefault().id) ?: return@tx null
        val id = stepIdentity(d) ?: return@tx null
        if (id.access != a) {
            newStepIdentity(d,a)
            return@tx null
        }
        if (a.boot < 0) return@tx null
        val observations = StepWakeScale.entries.mapNotNull { scale ->
            val evidence = d.key(wakeEvidenceKey(scale))?.let { JSONObject(it) } ?: return@mapNotNull null
            val end = evidence.getLong("elapsed")
            if (evidence.getString("generation") != id.generation || end < a.grantSinceElapsed ||
                writerElapsed - end !in 0L..10_000L) return@mapNotNull null
            StepWakeObservation(id,evidence.getInt("count"),end,scale,evidence.getString("scaleGeneration"))
        }
        observations.takeIf { it.isNotEmpty() }?.let { StepWakeEvidence(id,it) }
    }

    /** Re-read the actually selected source while owning the writer, not the newest
     * timestamp of some other scale and not a clock captured before waiting for SQLite. */
    internal suspend fun confirmStepWake(claim: StepWakeObservation): StepWakeObservation? = tx { d ->
        if (!registeredStepsCurrent(d)) return@tx null
        val identity=stepIdentity(d)?.takeIf { it==claim.identity } ?: return@tx null
        val access=access(d,System.currentTimeMillis(),bootCount(),ZoneId.systemDefault().id,create=false)
            ?.takeIf { it==identity.access } ?: return@tx null
        val entry=d.key(wakeEvidenceKey(claim.scale))?.let { JSONObject(it) } ?: return@tx null
        if (entry.getString("generation")!=identity.generation ||
            entry.getString("scaleGeneration")!=claim.scaleGeneration) return@tx null
        val actual=StepWakeObservation(identity,entry.getInt("count"),entry.getLong("elapsed"),claim.scale,claim.scaleGeneration)
        if (actual.count<claim.count || actual.observedElapsedMs<claim.observedElapsedMs ||
            actual.observedElapsedMs<access.grantSinceElapsed ||
            !actual.isFreshAt(android.os.SystemClock.elapsedRealtime())) return@tx null
        if (ActivityGrantFence.current(app)?.token != access.grantToken ||
            bootCount()!=access.boot || ZoneId.systemDefault().id!=access.zone ||
            localDay(System.currentTimeMillis())!=access.day || !registeredStepsCurrent(d) ||
            !actual.isFreshAt(android.os.SystemClock.elapsedRealtime())) return@tx null
        actual
    }

    private fun rememberStepEvidence(d: SQLiteDatabase, id: StepIdentity, at: Long, elapsed: Long?,
        count: Double, scale: StepWakeScale, intervalStartElapsed: Long? = null) {
        if (elapsed == null || elapsed < id.access.grantSinceElapsed || count !in 0.0..Int.MAX_VALUE.toDouble() ||
            count != count.toInt().toDouble() ||
            Instant.ofEpochMilli(at).atZone(ZoneId.of(id.access.zone)).toLocalDate().toString() != id.access.day)
            return
        val key = wakeEvidenceKey(scale)
        val old = d.key(key)?.let { JSONObject(it) }?.takeIf { it.getString("generation") == id.generation }
        val oldEnd = old?.getLong("elapsed")
        if (oldEnd != null && elapsed < oldEnd) return
        val oldValue = old?.getInt("count")
        var generation = old?.getString("scaleGeneration") ?: java.util.UUID.randomUUID().toString()
        var observed = count.toInt()
        if (scale == StepWakeScale.WHS_DELTA) {
            // Only this source's disjoint actual increments count. A gap contributes zero;
            // an overlapping correction cannot establish the new interval's unseen tail.
            val start = intervalStartElapsed ?: return
            if (start < 0 || start > elapsed) return
            if (oldEnd != null) {
                if (elapsed == oldEnd) {
                    if (old != null && old.optLong("startElapsed") == start && old.optInt("intervalCount") == observed) return
                    generation = java.util.UUID.randomUUID().toString()
                } else if (start < oldEnd) {
                    generation = java.util.UUID.randomUUID().toString()
                } else {
                    val sum = oldValue!!.toLong() + observed
                    if (sum > Int.MAX_VALUE) return
                    observed = sum.toInt()
                }
            }
        } else if (oldEnd != null) {
            if (elapsed == oldEnd && oldValue == observed) return
            if (elapsed == oldEnd || observed < oldValue!!)
                generation = java.util.UUID.randomUUID().toString()
        }
        val entry = JSONObject().put("generation",id.generation).put("scaleGeneration",generation)
            .put("at",at).put("elapsed",elapsed).put("count",observed)
        if (scale == StepWakeScale.WHS_DELTA)
            entry.put("startElapsed",intervalStartElapsed).put("intervalCount",count.toInt())
        d.put(key,entry)
    }

    private fun rememberProviderWakeEvidence(d: SQLiteDatabase, point: PassivePoint, id: StepIdentity) {
        val elapsed = point.elapsedEndMs ?: return
        val scale = if (point.daily) StepWakeScale.WHS_DAILY else StepWakeScale.WHS_DELTA
        val modeKey = "day:wakeSteps:providerMode"
        val previous = d.key(modeKey)
        if (previous != scale.name) {
            val other = if (point.daily) StepWakeScale.WHS_DELTA else StepWakeScale.WHS_DAILY
            val prior = d.key(wakeEvidenceKey(other))?.let { JSONObject(it) }
            if (prior != null && elapsed <= prior.getLong("elapsed")) return
            // Switching provider counter semantics requires a fresh baseline, not a delta
            // against a previous daily count or a projected hardware/UI total.
            d.delete("kv","k IN (?,?)",arrayOf(wakeEvidenceKey(scale),wakeEvidenceKey(other)))
            d.put(modeKey,scale.name)
        }
        rememberStepEvidence(d,id,point.end,elapsed,point.value,scale,
            if (point.daily) null else elapsed - (point.end - point.start))
    }

    // The provider endpoint and the hardware observation are different times. Persist the actual
    // day total, not the projected UI value, for the next one-shot calibration.
    private fun rememberStepBaseline(d: SQLiteDatabase, p: PassivePoint, id: StepIdentity): Pair<StepIdentity, Boolean> {
        if (p.value > Int.MAX_VALUE || p.value != p.value.toLong().toDouble()) return id to false
        val old = baselineFor(d,id)
        if (old != null && (p.end < old.getLong("at") ||
                (p.end == old.getLong("at") && p.value <= old.getLong("count")))) return id to false
        val identity = if (old != null && p.value < old.getLong("count")) {
            // A revised lower provider counter is not additional waking steps.
            d.put("day:stepsResetAt",p.end)
            newStepIdentity(d,id.access)
        } else id
        d.put("day:stepsBaseline", JSONObject().put("day",identity.access.day).put("boot",p.bootSeq)
            .put("at",p.end).put("count",p.value.toLong()).put("generation",identity.generation))
        return identity to (d.key("day:stepsAnchor") == null)
    }

    private fun resetStepCalibration(d: SQLiteDatabase, at: Long, revoke: Boolean = false) {
        clearStepWakeEvidence(d)
        d.delete("kv", "k IN (?,?,?)", arrayOf("day:stepsAnchor","day:stepsBaseline","day:stepsIdentity"))
        if (revoke) d.delete("kv","k=?",arrayOf("day:stepsAccess"))
        d.put("day:stepsResetAt",at)
    }
    internal suspend fun stepPermissionLost(at: Long) {
        ActivityGrantFence.invalidate()
        tx {
            it.delete("kv","k=?",arrayOf("whsRegistration"))
            if (it.settings().passive) resetStepCalibration(it,at,revoke = true)
        }
    }

    private data class StepCommit(val changed: Boolean, val accepted: Boolean)

    internal suspend fun ingestHardwareSteps(shot: HardwareSteps, now: Long): Boolean =
        processHardwareSteps(shot,now,null,null).changed

    internal suspend fun acceptHardwareStepSnapshot(shot: HardwareSteps, now: Long, expected: StepIdentity,
        observedElapsedMs: Long, mayCommit: () -> Boolean = { true },
        requireCurrentRegistration:Boolean=false): Boolean =
        processHardwareSteps(shot,now,expected,observedElapsedMs,mayCommit,requireCurrentRegistration).accepted

    private suspend fun processHardwareSteps(shot: HardwareSteps, now: Long, expected: StepIdentity?,
        observedElapsedMs: Long?, mayCommit: () -> Boolean = { true },
        requireCurrentRegistration:Boolean=false): StepCommit = tx { d ->
        val rejected = StepCommit(false,false)
        fun allowed() = mayCommit() && (!requireCurrentRegistration || registeredStepsCurrent(d))
        if (!allowed()) return@tx rejected
        val zone = ZoneId.systemDefault().id
        val a = access(d,now,shot.bootSeq,zone) ?: return@tx rejected
        if (shot.bootSeq < 0 || shot.count !in 0L until 16_777_216L || shot.at !in (now - 10_000L)..now) return@tx rejected
        val identity = stepIdentity(d)?.takeIf { it.access == a } ?: return@tx rejected
        if (expected != null && (identity != expected || bootCount() != a.boot || observedElapsedMs == null ||
                observedElapsedMs < a.grantSinceElapsed ||
                android.os.SystemClock.elapsedRealtime() - observedElapsedMs !in 0L..10_000L)) return@tx rejected
        val day = a.day
        val baseline = baselineFor(d,identity) ?: return@tx rejected
        val baselineAt = baseline.getLong("at")
        if (day != localDay(shot.at) || baselineAt !in a.since..shot.at) return@tx rejected
        val base = baseline.getLong("count")
        val stored = d.key("day:steps")?.split(";") ?: return@tx rejected
        if (stored.first() != day) return@tx rejected
        val storedAt = stored[1].toLong()
        val total = stored[2].toDouble()
        val anchor = d.key("day:stepsAnchor")?.let { JSONObject(it) }?.takeIf {
            it.optString("generation") == identity.generation
        }
        val previousAt = anchor?.getLong("lastAt") ?: shot.at
        if (anchor != null && shot.at <= previousAt) return@tx rejected
        val priorRaw = d.key(wakeEvidenceKey(StepWakeScale.HARDWARE))?.let { JSONObject(it) }
            ?.takeIf { it.getString("generation") == identity.generation }
        if (priorRaw != null && observedElapsedMs != null && observedElapsedMs <= priorRaw.getLong("elapsed"))
            return@tx rejected
        if (anchor != null && shot.count < anchor.getLong("lastH") ||
            priorRaw != null && shot.count < priorRaw.getInt("count")) {
            // Same-boot hardware reset; a new authoritative provider endpoint is required.
            resetStepCalibration(d,shot.at)
            return@tx rejected
        }
        // A first paired observation is a lower bound, never a reconstruction of the
        // unknown gap between the provider endpoint and this hardware shot.
        val projected = anchor?.let { it.getLong("s") + shot.count - it.getLong("h") }
        val active = if (anchor == null || projected == null || base > projected)
            JSONObject().put("day",day).put("boot",shot.bootSeq).put("s",base).put("h",shot.count)
                .put("generation",identity.generation)
        else anchor
        if (projected != null && projected > Int.MAX_VALUE) return@tx rejected
        if (shot.at >= storedAt)
            d.put("day:stepsAnchor",active.put("lastH",shot.count).put("lastAt",shot.at))
        if (!allowed() || ActivityGrantFence.current(app)?.token != a.grantToken ||
            expected != null && (ZoneId.systemDefault().id != a.zone || bootCount() != a.boot))
            error("Step access changed before anchor commit")
        // Wake sees the actual hardware scale, even when WHS has caught up and the UI
        // projection needs a new anchor. No projected/UI total is ever a wake observation.
        // Physical counter reset above retires the scale; UI-only re-anchoring does not.
        rememberStepEvidence(d,identity,shot.at,observedElapsedMs,shot.count.toDouble(),StepWakeScale.HARDWARE)
        if (projected == null || projected < base || projected <= total || shot.at < storedAt) {
            if (!allowed() || ActivityGrantFence.current(app)?.token != a.grantToken)
                error("Step access changed before evidence commit")
            return@tx StepCommit(false,true)
        }
        val delta = projected - total
        val r = HealthRecord(stableId("steps/hardware/${shot.bootSeq}/${shot.at}/${shot.count}/$projected"),
            "steps",maxOf(storedAt,previousAt),shot.at,mapOf("steps" to delta, "dailyTotal" to projected.toDouble()),"wear","measured")
        purge(d,now)
        check(insert(d,r,"passive",now)) { "Queue full" }
        if (!allowed() || ActivityGrantFence.current(app)?.token != a.grantToken ||
            expected != null && (ZoneId.systemDefault().id != a.zone || bootCount() != a.boot))
            error("Step access changed before record commit")
        d.put("day:steps","$day;${shot.at};${projected.toDouble()}")
        StepCommit(true,true)
    }.also { if (it.changed) notifySync() }

    // Keep one monotonic total across both registrations. A daily observation
    // covers every delta through its endpoint, including already ACKed deltas.
    private fun steps(d: SQLiteDatabase, point: PassivePoint, now: Long, wakeEvidence: Boolean = true,
        requestCalibration: () -> Unit): PassivePoint? {
        val day = point.day.ifEmpty { localDay(point.end) }
        val old = d.key("day:steps")?.split(";")
        val end = old?.get(1)?.toLong() ?: 0L
        val total = if (old?.first() == day) old[2].toDouble() else 0.0
        val zone = ZoneId.systemDefault().id
        val scope = if (wakeEvidence && point.bootSeq >= 0 && day == localDay(now) && day == localDay(point.end) &&
            point.captureZone.ifEmpty { zone } == zone &&
            point.end >= (d.key("day:stepsResetAt")?.toLongOrNull() ?: 0L))
            access(d,now,point.bootSeq,zone) else null
        var identity = scope?.let { a ->
            stepIdentity(d)?.takeIf { it.access == a } ?: newStepIdentity(d,a)
        }
        if (point.daily && identity != null) {
            val (revised, needsCalibration) = rememberStepBaseline(d,point,identity)
            identity = revised
            if (needsCalibration) requestCalibration()
        }
        if (identity != null) rememberProviderWakeEvidence(d,point,identity)
        // The display/export total still reconciles both physical sources as before.
        if ((!point.daily && point.start < end) || (old?.first() != day && point.end < end)) return null
        // On upgrade or after raw-only intervals, send one authoritative snapshot even
        // when its delta is zero. Subsequent downward counter revisions are not new steps.
        val firstSnapshot = point.daily && d.key("day:stepsSnapshot") != day
        if (point.daily && !firstSnapshot && point.value < total) return null
        val next = when {
            !point.daily -> total + point.value
            point.end < end -> maxOf(total, point.value)
            else -> point.value
        }
        val cutoff = maxOf(end, point.end)
        d.put("day:steps", "$day;$cutoff;$next")
        if (firstSnapshot) d.put("day:stepsSnapshot", day)
        if (next <= total && !firstSnapshot) return null
        // A late correction proves the aggregate, not the time of steps already in the past.
        // Its observed cutoff remains monotonic; a zero-duration correction is not an exportable interval.
        val start = if (!point.daily) point.start else if (old?.first() == day) end else point.end
        return point.copy(start=start, end=cutoff, value=(next-total).coerceAtLeast(0.0), daily=false, day=day,
            dailyTotal=if (point.daily) next else null)
    }

    /** Reconcile actual WHS cumulative calories. A new access epoch can start mid-day: the
     * first endpoint is then only a baseline. Never fabricate the pre-grant portion of a day.
     * Old phones get the nonoverlapping kcal delta; new phones may also use the day total. */
    private fun calorieCounter(d: SQLiteDatabase, p: PassivePoint, auth: PassiveCallbackAuthorization,
        since: Long, recovery: Boolean): PassivePoint? {
        val registration = auth.registration ?: return null
        val midnight = calorieDayStart(p) ?: return null
        val rawEnd = d.key("rawEnd:calories")?.toLongOrNull() ?: 0L
        if (p.end <= rawEnd) return null
        val old = d.key("day:calories")?.split(";")
        val oldEnd = old?.get(1)?.toLongOrNull()
        val prior = old?.takeIf { it[0] == p.day }?.get(2)?.toDoubleOrNull()
        if (oldEnd != null && (p.end < oldEnd || p.end == oldEnd && (prior == null || p.value <= prior))) return null
        val accessKey = listOf(auth.access.consent, auth.access.grantToken, auth.access.boot, auth.access.zone,
            registration.consent, registration.historyFrom, auth.revision, recovery).joinToString("/")
        // A DAILY feed whose origin changes is not the same cumulative series. Allow only
        // tiny split-clock conversion jitter against the original anchor, not a rolling drift.
        val origin = d.key("day:calorieOrigin")?.toLongOrNull()
        val sameScope = d.key("day:calorieScope") == accessKey && origin != null &&
            p.start in (origin - ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS)..(origin + ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS)
        if (sameScope && prior != null && p.value < prior) return null
        val sinceWall = maxOf(since, auth.receiptWall - auth.receiptElapsed +
            maxOf(registration.historyFrom, auth.access.grantSinceElapsed))
        val wholeDay = !recovery && midnight >= sinceWall && p.start >= sinceWall && isMidnightCalorieCounter(p)
        val canDifference = !recovery && sameScope && prior != null && oldEnd != null &&
            oldEnd >= sinceWall && oldEnd >= rawEnd && (p.end > oldEnd || wholeDay)
        val delta = when {
            canDifference -> (p.value - requireNotNull(prior)).coerceAtLeast(0.0)
            wholeDay && prior == null && rawEnd <= midnight -> p.value
            else -> 0.0
        }
        val start = when {
            canDifference -> requireNotNull(oldEnd)
            // A first absolute endpoint does not establish hourly distribution.
            else -> p.end
        }
        d.put("day:calorieScope",accessKey)
        if (!sameScope) d.put("day:calorieOrigin",p.start)
        d.put("day:calories", "${p.day};${p.end};${p.value}")
        d.put("dayEnd:calories",maxOf(p.end,d.key("dayEnd:calories")?.toLongOrNull() ?: 0L))
        if (delta == 0.0 && (!wholeDay || sameScope && prior == p.value)) return null
        return p.copy(start=start,value=delta,daily=false,dailyTotal=if (wholeDay) p.value else null)
    }

    internal data class PassiveIngestResult(val storedRecords: Boolean, val needsStepCalibration: Boolean,
        val calorieRecords:Int = 0, val rejectedCalories:Int = 0)
    internal suspend fun ingest(points: List<PassivePoint>, now: Long): Boolean =
        ingestPassive(points,now).storedRecords

    internal suspend fun ingestPassive(points: List<PassivePoint>, now: Long,
        expectedAccess: StepAccessScope? = null,
        expectedCallback: PassiveCallbackAuthorization? = null): PassiveIngestResult = tx { d ->
        val s=d.settings(); if (!s.enabled || !s.passive) return@tx PassiveIngestResult(false,false)
        val authorizedAccess=expectedCallback?.access ?: expectedAccess
        if (authorizedAccess != null &&
            (access(d,now,bootCount(),ZoneId.systemDefault().id,create = false) != authorizedAccess ||
                expectedCallback != null && !passiveCallbackAccessValid(expectedCallback))) {
            PassiveCoverageAudit.note(PassiveCoverageReason.ACCESS_RETIRED,points.size.toLong())
            return@tx PassiveIngestResult(false,false)
        }
        purge(d,now)
        var needsCalibration = false
        var rejectedCalories = 0
        val since=maxOf(d.key("passiveSince")?.toLongOrNull() ?: return@tx PassiveIngestResult(false,false),now-14*DAY)
        var lastHr=d.key("hrLast")?.toLongOrNull() ?: -60_000L
        val accepted = mutableListOf<PassivePoint>()
        // Keep time/delta cursors and the corresponding enqueued output in ONE transaction.
        for (p in points.sortedWith(compareBy<PassivePoint>({ it.end }, { it.daily }, { -it.value }, { it.id }))) {
            if (p.end < since || p.end > now+1000L || p.end<p.start || !p.value.isFinite() || p.value<0) continue
            val decision = expectedCallback?.let { auth ->
                passiveHistoryDecision(auth,p,currentRegistration(d)?.token==auth.registration?.token,
                    d.key("whsConsentGeneration"))
            }
            if (decision?.disposition == PassiveHistoryDisposition.DROP) {
                val reason=requireNotNull(decision.reason)
                if (p.kind == "calories") rejectedCalories++
                PassiveCoverageAudit.note(reason)
                noteCoverageForPoint(d,requireNotNull(expectedCallback),p,reason,dropped=true)
                continue
            }
            if (expectedCallback == null && expectedAccess != null) {
                val endpoint = p.elapsedEndMs ?: continue
                if (endpoint < expectedAccess.grantSinceElapsed ||
                    !p.daily && endpoint - (p.end-p.start) < expectedAccess.grantSinceElapsed) continue
            }
            val recovery=decision?.disposition==PassiveHistoryDisposition.DAILY_RECOVERY
            if (p.kind=="heartRate" && (p.value !in 20.0..250.0 || p.end-lastHr<60_000L)) continue
            if (!p.daily && p.start < since) continue
            if (p.kind == "elevationGain") {
                // Wear-only aggregate: protected by provider history/grant fence, not exported.
                val auth = expectedCallback ?: continue
                val registration = auth.registration ?: continue
                val endpoint = p.elapsedEndMs ?: continue
                val zone = ZoneId.of(auth.access.zone)
                val wholeSnapshotAuthorized = !recovery && p.start >= since &&
                    Instant.ofEpochMilli(p.start).atZone(zone).toLocalDate().toString() == auth.access.day &&
                    endpoint - (p.end-p.start) >= maxOf(registration.historyFrom, auth.access.grantSinceElapsed)
                PassiveElevationLedger.update(PassiveElevationLedger.decode(d.key(PassiveElevationLedger.KEY)).takeUnless { recovery },
                    PassiveElevationLedger.scope(auth), auth.access.day, zone, p.daily,
                    p.start, p.end, p.value, wholeSnapshotAuthorized, endpoint)?.let { d.put(PassiveElevationLedger.KEY,it.encode()) }
                continue
            }
            if (!seen(d,p.id,now)) continue
            if (recovery) {
                val reason=PassiveCoverageReason.DAILY_AGGREGATE_RECOVERED
                PassiveCoverageAudit.note(reason)
                noteCoverageForPoint(d,requireNotNull(expectedCallback),p,reason,recovered=true)
            }
            if (p.kind == "steps") {
                val currentRegistrationBoundary = expectedCallback?.registration?.beganElapsed
                val endpoint=p.elapsedEndMs
                val wakeEligible=!recovery && (expectedCallback==null ||
                    currentRegistrationBoundary!=null && endpoint!=null && endpoint>=currentRegistrationBoundary &&
                    (p.daily || endpoint-(p.end-p.start)>=currentRegistrationBoundary))
                steps(d,p,now,wakeEvidence=wakeEligible) { needsCalibration = true }?.let {
                    // A recovered absolute total proves no interval coverage or wake/calibration.
                    accepted.add(if(recovery) it.copy(start=it.end) else it)
                }
                continue
            }
            if (p.kind == "calories" && p.daily && expectedCallback != null) {
                calorieCounter(d, p, expectedCallback, since, recovery)?.let(accepted::add)
                continue
            }
            if (p.kind=="heartRate") { lastHr=p.end; d.put("hrLast",lastHr) }
            val key="day:"+p.kind
            if (!p.daily) {
                if (p.kind!="heartRate") {
                    // A registration may change from daily counters to interval events.
                    // Never count an interval already represented by a daily delta.
                    if (p.start < (d.key("dayEnd:"+p.kind)?.toLongOrNull() ?: 0L)) continue
                    d.delete("kv","k=?",arrayOf(key))
                    d.put("rawEnd:"+p.kind,maxOf(p.end,d.key("rawEnd:"+p.kind)?.toLongOrNull() ?: 0L))
                }
                accepted.add(p); continue
            }
            if (p.end <= (d.key("rawEnd:"+p.kind)?.toLongOrNull() ?: 0L)) continue
            d.put("dayEnd:"+p.kind,maxOf(p.end,d.key("dayEnd:"+p.kind)?.toLongOrNull() ?: 0L))
            val old=d.key(key)?.split(";")
            if(old!=null && p.end <= old[1].toLong()) continue
            // A revised/downward cumulative counter is not new activity. Hold the high-water
            // mark until this local day ends, even if the sensor resets on reboot.
            if(old!=null && old[0]==p.day && p.value < old[2].toDouble()) continue
            d.put(key,p.day+";"+p.end+";"+p.value)
            val switchedFromRaw = p.start < (d.key("rawEnd:"+p.kind)?.toLongOrNull() ?: 0L)
            if (old!=null && old[0]==p.day) {
                if (p.value>old[2].toDouble() && old[1].toLong()>=since)
                    accepted.add(p.copy(start=if(recovery) p.end else old[1].toLong(),value=p.value-old[2].toDouble(),daily=false))
            } else if (p.value>0 && !switchedFromRaw) {
                accepted.add(p.copy(start=if (!recovery && p.start>=since) p.start else p.end,value=p.value,daily=false))
            }
        }
        val records=passiveRecords(accepted)
        for(r in records) check(insert(d,r,"passive",now)) { "Queue full" }
        // Roll back if permission or provider provenance changed while processing this
        // callback. A queued callback from a previous consent never creates a new token.
        if (authorizedAccess != null && (ActivityGrantFence.current(app)?.token != authorizedAccess.grantToken ||
                bootCount() != authorizedAccess.boot || ZoneId.systemDefault().id != authorizedAccess.zone ||
                expectedCallback != null && !passiveCallbackAccessValid(expectedCallback))) {
            PassiveCoverageAudit.note(PassiveCoverageReason.ACCESS_RETIRED,points.size.toLong())
            error("Passive access changed before commit")
        }
        // 14 days typically far below this ceiling; reject further points rather than lose dedup history.
        check(d.rawQuery("SELECT count(*) FROM seen",null).use { it.moveToFirst(); it.getInt(0)<=120_000 })
        PassiveIngestResult(records.isNotEmpty(),needsCalibration,records.count { it.kind == "calories" },rejectedCalories)
    }.also { if(it.storedRecords) notifySync() }
}
