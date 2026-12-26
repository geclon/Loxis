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
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** Private, credential-protected, no-backup append queue. Consent, dedup, counters and ACKs are
 * committed using SQLite WAL (NORMAL sync), not separate JSON/pointer writes. */
class HealthRecordStore(context: Context) {
    private val app = context.applicationContext
    private val helper = db(app)
    private fun notifySync() { HealthWatchSync.recordsAvailable(app) }
    companion object {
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

    suspend fun stressWithBaseline(record: HealthRecord): HealthRecord = tx { d ->
        require(record.kind == "stress")
        val list = d.key("hrv.baseline.v1")?.let { org.json.JSONArray(it) } ?: org.json.JSONArray()
        val previous = (0 until list.length()).map { list.getJSONObject(it) }
            .filter { it.getLong("at") >= record.startMs - 14*DAY }
            .map { it.getDouble("rmssd") }.filter { it.isFinite() && it > 0 }.sorted()
        val values = record.values.toMutableMap()
        values["baselineSessions"] = previous.size.toDouble()
        val rmssd = values["rmssdMs"]
        if (previous.size >= 7 && rmssd != null && rmssd > 0) {
            val median = (previous[(previous.size-1)/2] + previous[previous.size/2])/2
            values["variabilityRelativePercent"] = 100*(rmssd/median-1)
            record.copy(values=values,quality="estimated")
        } else record.copy(values=values,quality="unknown")
    }

    internal suspend fun expire() { tx { purge(it,System.currentTimeMillis()) } }
    suspend fun settings(): HealthSettings = tx { it.settings() }
    internal suspend fun configure(settings: HealthSettings, now: Long) {
        kotlin.coroutines.coroutineContext[HealthWatchSync.RemoteChange]?.let { remote ->
            check(remote.previous.enabled && this.settings() == remote.previous && remote.valid())
        }
        if (!settings.enabled) HealthWatchSync.setEnabled(app,false) else HealthWatchSync.invalidateLocalData(app)
        tx { d ->
        val before = d.settings()
        val s = if (!settings.enabled) HealthSettings() else settings.copy(rawPpg=settings.rawPpg && settings.overnight,
            sleepV2=settings.sleepV2 && settings.overnight)
        if (!s.enabled) {
            d.delete("queue", null, null); d.delete("seen", null, null); d.delete("kv", null, null)
        } else {
            if (!before.enabled) d.put("masterSince",now)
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
            if (before.rawPpg != s.rawPpg) {
                d.put("rawSince",now); if(!s.rawPpg) d.delete("queue","mode=?",arrayOf("raw"))
            }
            if (!before.enabled || before.heartRateMode != s.heartRateMode || before.stressMode != s.stressMode)
                d.put("monitorSince",now)
            d.put("settings", s.json())
        }
        Unit
        }
        HealthWatchSync.invalidateLocalData(app)
        if (settings.enabled) notifySync()
    }

    private fun purge(d: SQLiteDatabase, now: Long) {
        d.delete("queue","created<?",arrayOf((now-14*DAY).toString()))
        d.delete("seen","created<?",arrayOf((now-14*DAY).toString()))
    }

    private fun insert(d: SQLiteDatabase, r: HealthRecord, mode: String, now: Long): Boolean {
        val json = HealthWire.encodeRecord(r)
        d.rawQuery("SELECT record FROM queue WHERE id=?", arrayOf(r.id)).use {
            if (it.moveToFirst()) return it.getString(0) == json
        }
        val bytes = json.toByteArray(Charsets.UTF_8).size
        d.rawQuery("SELECT count(*),coalesce(sum(bytes),0) FROM queue",null).use {
            it.moveToFirst()
            // An unsynced epoch every 30 s must not consume the last space for manual readings,
            // legacy peers, or a session marker. Never evict another record to admit an epoch.
            val epoch = r.kind == "sleepEpoch"
            val rowLimit = if (epoch) 7_168 else 8_192
            val byteLimit = (if (epoch) 7L else 8L) * 1024 * 1024
            if (it.getLong(0) >= rowLimit || it.getLong(1) + bytes > byteLimit) return false
        }
        d.insertOrThrow("queue",null, ContentValues().apply {
            put("id",r.id); put("mode",mode); put("created",now); put("bytes",bytes); put("record",json)
        })
        return true
    }

    private fun appendInTx(d: SQLiteDatabase, record: HealthRecord, monitoring: HealthSettings?, now: Long): Boolean {
        val s = d.settings()
        if (monitoring != null && (s != monitoring || record.startMs < (d.key("monitorSince")?.toLongOrNull() ?: 0L))) return false
        val mode = when (record.kind) { "overnightWindow" -> "overnight"; "sleepEpoch", "sleepSession" -> "sleepV2"; "ppg" -> "raw"; else -> "manual" }
        if (!s.enabled || (mode == "overnight" && (!s.overnight || s.sleepV2)) ||
            (mode == "sleepV2" && (!s.overnight || !s.sleepV2)) || (mode == "raw" && (!s.rawPpg || s.sleepV2))) return false
        val since = d.key(when(mode) { "manual" -> "masterSince"; "raw" -> "rawSince"; "sleepV2" -> "v2Since"; else -> "nightSince" })?.toLongOrNull() ?: return false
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
    suspend fun pending(limit: Int, includeRaw: Boolean = true, skip: Set<String> = emptySet(), includeSleepV2: Boolean = true): List<HealthRecord> = tx { d ->
        if (!d.settings().enabled || limit <= 0) return@tx emptyList()
        purge(d,System.currentTimeMillis())
        val filters = buildList {
            if (!includeRaw) add("mode != 'raw'")
            if (!includeSleepV2) add("mode != 'sleepV2'")
        }
        val where = if (filters.isEmpty()) "" else filters.joinToString(" AND ", " WHERE ")
        // Sort across the whole backlog, including pre-upgrade ECG rows. Keep
        // FIFO within each class. Do not let a corrupt row poison the page.
        val order = """ ORDER BY CASE WHEN mode='raw' THEN 3 WHEN mode='sleepV2' THEN 2
            WHEN instr(record,'"kind":"ecg"') > 0 THEN 1 ELSE 0 END, rowid"""
        d.rawQuery("SELECT id,record FROM queue"+where+order,null).use { c ->
            buildList {
                while (size < limit.coerceAtMost(128) && c.moveToNext()) {
                    val id = c.getString(0)
                    if (id in skip) continue
                    val json = c.getString(1)
                    val row = try { HealthWire.decodeRecord(json) } catch (_: Exception) { continue }
                    if (row.id != id || (row.kind == "ppg" && !includeRaw) ||
                        (!includeSleepV2 && row.kind in HealthWire.sleepKinds)) continue
                    if (row.kind == "ecg" || row.kind == "ppg") {
                        if (HealthWire.records(row).size > HealthWire.MAX_BYTES) continue
                        // Requery after each waveform so new vitals go next.
                        if (isEmpty()) add(row)
                        break
                    }
                    add(row)
                }
            }
        }
    }
    suspend fun acknowledge(ids: Collection<String>) = tx { d ->
        ids.distinct().chunked(200).forEach { part ->
            d.delete("queue","id IN ("+part.joinToString(",") { "?" }+")",part.toTypedArray())
        }; Unit
    }
    /** Most recent committed peer receipt. Unknown IDs never create a new receipt. */
    internal suspend fun lastAcknowledged(peer:String):String? = tx { d ->
        if(d.settings().enabled && d.key("ackPeer")==peer) d.key("ackId") else null
    }
    internal suspend fun lastAcknowledgedBatch(peer: String): String? = tx { d ->
        if (d.settings().enabled && d.key("ackPeer") == peer) d.key("ackBatchDigest") else null
    }
    internal suspend fun acknowledgePeer(peer:String,id:String) {
        tx { d ->
            if(!d.settings().enabled) return@tx
            if(d.delete("queue","id=?",arrayOf(id))==1) {
                d.put("ackPeer",peer)
                d.put("ackId",id)
            }
        }
    }
    internal suspend fun acknowledgePeerBatch(peer: String, ids: List<String>, batchDigestHex: String) {
        if (ids.isEmpty()) return
        tx { d ->
            if (!d.settings().enabled) return@tx
            var deleted = 0
            ids.distinct().chunked(200).forEach { part ->
                deleted += d.delete("queue", "id IN (" + part.joinToString(",") { "?" } + ")", part.toTypedArray())
            }
            if (deleted > 0) {
                d.put("ackPeer", peer)
                d.put("ackBatchDigest", batchDigestHex)
            }
        }
    }

    /** Wipe all queued and derived local data. Disabling collection also revokes the master flag. */
    suspend fun clear() {
        HealthWatchSync.invalidateLocalData(app)
        tx { d ->
        d.delete("queue",null,null); d.delete("seen",null,null)
        d.execSQL("DELETE FROM kv WHERE k LIKE 'day:%' OR k LIKE 'rawEnd:%' OR k LIKE 'dayEnd:%' OR k IN ('hrLast','asleep','sleepAt','pauseUntil','ackPeer','ackId','ackBatchDigest','profile.v1','hrv.baseline.v1')")
        // Reject buffered observations from before the wipe.
        val now=System.currentTimeMillis(); listOf("masterSince","passiveSince","nightSince","rawSince","v2Since").forEach { d.put(it,now) }
        }
        HealthWatchSync.invalidateLocalData(app)
    }

    internal suspend fun pauseNight(until: Long) { tx { it.put("pauseUntil",until) } }
    internal suspend fun paused(now: Long) = tx { now < (it.key("pauseUntil")?.toLongOrNull() ?: 0L) }
    internal suspend fun asleepSince(): Long? = tx { d ->
        if (d.key("asleep") == "true") d.key("sleepAt")?.toLongOrNull() else null
    }
    /** An absent/unsupported activity event stops capture but does not certify a completed session. */
    internal suspend fun observedWakeSince(session: Long): Boolean = tx { d ->
        d.key("asleep") == "false" && (d.key("sleepAt")?.toLongOrNull() ?: return@tx false) >= session
    }
    internal suspend fun activity(at: Long, asleep: Boolean?, now: Long) = tx { d ->
        val s=d.settings()
        if (!s.enabled || (!s.passive && !s.overnight) || at < now-14*DAY || at > now+1000L) return@tx false
        if (s.overnight && at >= (d.key("nightSince")?.toLongOrNull() ?: now) &&
            at > (d.key("sleepAt")?.toLongOrNull() ?: 0L)) {
            d.put("asleep", asleep?.toString() ?: "unknown"); d.put("sleepAt",at)
        }
        if (!s.passive || asleep == null || at < (d.key("passiveSince")?.toLongOrNull() ?: now)) return@tx false
        val id=stableId("sleep:"+at+":"+asleep)
        if (!seen(d,id,now)) return@tx false
        purge(d,now)
        check(insert(d,HealthRecord(id,"sleepState",at,at,mapOf("asleep" to if(asleep) 1.0 else 0.0),"wear","unknown"),"passive",now)) { "Queue full" }
        true
    }.also { if(it) notifySync() }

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

    // The provider endpoint and the hardware observation are different times. Persist the actual
    // day total, not the projected UI value, for the next one-shot calibration.
    private fun rememberStepBaseline(d: SQLiteDatabase, p: PassivePoint, day: String) {
        if (p.bootSeq < 0 || p.value > Int.MAX_VALUE || p.value != p.value.toLong().toDouble()) return
        val old = d.key("day:stepsBaseline")?.let { JSONObject(it) }
        if (old != null && (p.end < old.getLong("at") ||
                (p.end == old.getLong("at") && p.value <= old.getLong("count")))) return
        if (p.end < (d.key("day:stepsResetAt")?.toLongOrNull() ?: 0L)) return
        if (old != null && day == old.getString("day") && p.value < old.getLong("count"))
            d.delete("kv", "k=?", arrayOf("day:stepsAnchor"))
        d.put("day:stepsBaseline", JSONObject().put("day",day).put("boot",p.bootSeq).put("at",p.end).put("count",p.value.toLong()))
    }

    private fun resetStepCalibration(d: SQLiteDatabase, at: Long) {
        d.delete("kv", "k IN (?,?)", arrayOf("day:stepsAnchor","day:stepsBaseline"))
        d.put("day:stepsResetAt",at)
    }
    internal suspend fun stepPermissionLost(at: Long) = tx { if (it.settings().passive) resetStepCalibration(it,at) }

    internal suspend fun ingestHardwareSteps(shot: HardwareSteps, now: Long): Boolean = tx { d ->
        val settings = d.settings()
        if (!settings.enabled || !settings.passive) return@tx false
        if (!HealthBackground.activityGranted(app)) { resetStepCalibration(d,now); return@tx false }
        if (shot.bootSeq < 0 || shot.count !in 0L until 16_777_216L || shot.at !in (now - 10_000L)..now) return@tx false
        val day = localDay(shot.at)
        val baseline = d.key("day:stepsBaseline")?.let { JSONObject(it) } ?: return@tx false
        val since = d.key("passiveSince")?.toLongOrNull() ?: return@tx false
        val baselineAt = baseline.getLong("at")
        if (day != localDay(now) || day != baseline.getString("day") || shot.bootSeq != baseline.getInt("boot") ||
            baselineAt !in since..shot.at) return@tx false
        val base = baseline.getLong("count")
        val stored = d.key("day:steps")?.split(";") ?: return@tx false
        if (stored.first() != day) return@tx false
        val storedAt = stored[1].toLong()
        val total = stored[2].toDouble()
        val anchor = d.key("day:stepsAnchor")?.let { JSONObject(it) }
            ?.takeIf { it.getString("day") == day && it.getInt("boot") == shot.bootSeq }
        val previousAt = anchor?.getLong("lastAt") ?: shot.at
        if (shot.at < previousAt) return@tx false
        if (anchor != null && shot.count < anchor.getLong("lastH")) {
            // Same-boot hardware reset. Never count its refilling range as new steps; we need a
            // provider observation whose endpoint follows this reset, not another cached callback.
            resetStepCalibration(d,shot.at)
            return@tx false
        }
        // Each paired observation is a lower bound: steps between an old batched provider endpoint
        // and this first hardware reading are unknown, not an interval we can fill retrospectively.
        val projected = anchor?.let { it.getLong("s") + shot.count - it.getLong("h") }
        val active = if (anchor == null || projected == null || base > projected)
            JSONObject().put("day",day).put("boot",shot.bootSeq).put("s",base).put("h",shot.count)
        else anchor
        d.put("day:stepsAnchor",active.put("lastH",shot.count).put("lastAt",shot.at))
        if (projected == null || projected <= total || shot.at < storedAt || projected > Int.MAX_VALUE) return@tx false
        val delta = projected - total
        val r = HealthRecord(stableId("steps/hardware/${shot.bootSeq}/${shot.at}/${shot.count}/$projected"),
            "steps",maxOf(storedAt,previousAt),shot.at,mapOf("steps" to delta, "dailyTotal" to projected.toDouble()),"wear","measured")
        purge(d,now)
        check(insert(d,r,"passive",now)) { "Queue full" }
        d.put("day:steps","$day;${shot.at};${projected.toDouble()}")
        true
    }.also { if (it) notifySync() }

    // Keep one monotonic total across both registrations. A daily observation
    // covers every delta through its endpoint, including already ACKed deltas.
    private fun steps(d: SQLiteDatabase, point: PassivePoint): PassivePoint? {
        val day = point.day.ifEmpty { localDay(point.end) }
        val old = d.key("day:steps")?.split(";")
        val end = old?.get(1)?.toLong() ?: 0L
        val total = if (old?.first() == day) old[2].toDouble() else 0.0
        if ((!point.daily && point.start < end) || (old?.first() != day && point.end < end)) return null
        if (point.daily) rememberStepBaseline(d,point,day)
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

    internal suspend fun ingest(points: List<PassivePoint>, now: Long) = tx { d ->
        val s=d.settings(); if (!s.enabled || !s.passive) return@tx false
        purge(d,now)
        val since=maxOf(d.key("passiveSince")?.toLongOrNull() ?: return@tx false,now-14*DAY)
        var lastHr=d.key("hrLast")?.toLongOrNull() ?: -60_000L
        val accepted = mutableListOf<PassivePoint>()
        // Keep time/delta cursors and the corresponding enqueued output in ONE transaction.
        for (p in points.sortedWith(compareBy<PassivePoint>({ it.end }, { it.daily }, { -it.value }, { it.id }))) {
            if (p.end < since || p.end > now+1000L || p.end<p.start || !p.value.isFinite() || p.value<0) continue
            if (p.kind=="heartRate" && (p.value !in 20.0..250.0 || p.end-lastHr<60_000L)) continue
            if (!p.daily && p.start < since) continue
            if (!seen(d,p.id,now)) continue
            if (p.kind == "steps") {
                steps(d,p)?.let(accepted::add)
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
                    accepted.add(p.copy(start=old[1].toLong(),value=p.value-old[2].toDouble(),daily=false))
            } else if (p.value>0 && !switchedFromRaw) {
                accepted.add(p.copy(start=if (p.start>=since) p.start else p.end,value=p.value,daily=false))
            }
        }
        val records=passiveRecords(accepted)
        for(r in records) check(insert(d,r,"passive",now)) { "Queue full" }
        // 14 days typically far below this ceiling; reject further points rather than lose dedup history.
        check(d.rawQuery("SELECT count(*) FROM seen",null).use { it.moveToFirst(); it.getInt(0)<=120_000 })
        records.isNotEmpty()
    }.also { if(it) notifySync() }
}
