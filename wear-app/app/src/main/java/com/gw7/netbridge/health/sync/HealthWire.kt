package com.gw7.netbridge.health.sync

import org.json.JSONObject
import com.gw7.netbridge.health.background.HealthSettings
import com.gw7.netbridge.health.background.HeartRateMode
import com.gw7.netbridge.health.background.StressMode
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

data class HealthRecord(val id: String, val kind: String, val startMs: Long, val endMs: Long,
    val values: Map<String, Double>, val source: String, val quality: String, val payloadBase64: String? = null,
    val timeZoneIdentifier: String? = null)
data class HealthUserProfile(val heightCm: Double, val weightKg: Double, val sex: String, val age: Int)
data class HealthRemoteRequest(val id: String, val measurement: String? = null, val profile: HealthUserProfile? = null, val settings: HealthSettings? = null)

object HealthWire {
    const val MAX_BYTES = 40 * 1024
    internal const val MAX_BATCH_RECORDS = 16
    internal const val MAX_BATCH_BYTES = 12_000
    val measures = setOf("heartRate","spo2","skinTemp","hrv","stress","bia","mfbia","ecg","breathing","sweatLoss")
    internal const val SLEEP_OBSERVATION_V1 = "sleepObservationV1"
    internal const val SLEEP_END_OBSERVED_V1 = "sleepEndObservedV1"
    internal const val SLEEP_CONTEXT_V1 = "sleepContextV1"
    internal const val ACTIVITY_DAY_V1 = "activityDayV1"
    internal const val WORKOUT_SESSION_V1 = "workoutSessionV1"
    internal const val WATCH_CAPABILITIES_V1 = "watchCapabilitiesV1"
    internal const val DAYLIGHT_V1 = "daylight"
    internal val energyKinds = setOf(SLEEP_CONTEXT_V1, ACTIVITY_DAY_V1)
    internal val sleepKinds = setOf("sleepEpoch", "sleepSession", SLEEP_OBSERVATION_V1, SLEEP_CONTEXT_V1, SLEEP_END_OBSERVED_V1)
    internal const val OVERNIGHT_TEMPERATURE = "overnightTemperature"
    internal fun sanitizeForWire(r: HealthRecord): HealthRecord =
        if (r.kind == OVERNIGHT_TEMPERATURE) r.copy(values = r.values - "providerStatus") else r
    private val kinds = measures + setOf("steps","distance","floors","calories","overnightWindow","ppg","sleepState", WORKOUT_SESSION_V1, WATCH_CAPABILITIES_V1, DAYLIGHT_V1) + sleepKinds + OVERNIGHT_TEMPERATURE + ACTIVITY_DAY_V1
    private const val EPOCH = 30_000L
    private const val MAX_EPOCHS = 1_440L
    private const val PIXEL_WATCH_GENERATION = "pixelWatchGeneration"
    private val pixelWatchModel = Regex("(?:Google )?Pixel Watch(?: ([2-9]|[1-9][0-9]))?", RegexOption.IGNORE_CASE)
    private val pixelAttributedKinds = setOf("steps", "distance", "floors", "calories", "heartRate", "hrv", "spo2")

    internal fun withRecordingWatch(record: HealthRecord, manufacturer: String, model: String): HealthRecord {
        if (!manufacturer.equals("Google", ignoreCase = true) || record.source != "wear" ||
            record.quality != "measured" || record.kind !in pixelAttributedKinds || record.values.size >= 48 ||
            PIXEL_WATCH_GENERATION in record.values) return record
        val match = pixelWatchModel.matchEntire(model.trim()) ?: return record
        val generation = match.groupValues[1].toIntOrNull() ?: 1
        return record.copy(values = record.values + (PIXEL_WATCH_GENERATION to generation.toDouble()))
    }
    private val epochFields = setOf("sessionMs", "accSamples", "motionVariance", "hrMedianBpm", "hrMinBpm", "sdnnMs", "rmssdMs", "hrBins")
    private val sessionLimits = mapOf("epochs" to 1440L, "preEpochs" to 120L, "batteryStart" to 100L,
        "batteryEnd" to 100L, "charged" to 1L, "lockMs" to 45_000_000L, "batchMs" to 180_000L,
        "motionHz" to 100L, "lateIbi" to 1_000_000L, "ibiBatches" to 1_000_000L)
    internal fun legacySleep(r: HealthRecord) = when (r.kind) {
        "sleepSession" -> r.copy(values = r.values.filterKeys { it == "epochs" })
        "sleepEpoch" -> r.copy(values = r.values - "hrBins")
        SLEEP_END_OBSERVED_V1 -> error("Wake evidence has no legacy completion representation")
        SLEEP_OBSERVATION_V1 -> error("An incomplete observation has no legacy completion representation")
        else -> r
    }
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val key = Regex("[A-Za-z][A-Za-z0-9]{0,47}")
    private val required = setOf("id","kind","startMs","endMs","values","source","quality")

    private fun fullRateEcg(r: HealthRecord) = r.kind == "ecg" && r.values["sampleRateHz"] == 500.0

    fun validate(r: HealthRecord) = validate(r, localTemperature = false)

    private fun validate(r: HealthRecord, localTemperature: Boolean) {
        require(uuid.matches(r.id) && r.kind in kinds && r.startMs >= 0 && r.endMs >= r.startMs)
        require(r.source in setOf("wear","samsung","estimated","manual") && r.quality in setOf("measured","estimated","unknown"))
        require(r.values.size <= 48 && r.values.all { (k,v) -> key.matches(k) && v.isFinite() })
        r.values[PIXEL_WATCH_GENERATION]?.let { generation ->
            require(r.source == "wear" && r.quality == "measured" && r.kind in pixelAttributedKinds &&
                generation in 1.0..99.0 && generation % 1.0 == 0.0)
        }
        require(r.timeZoneIdentifier == null || r.kind in energyKinds && validTimeZone(r.timeZoneIdentifier))
        if (r.kind in energyKinds) validateEnergyContext(r)
        else if (r.kind == SLEEP_END_OBSERVED_V1) {
            require(r.source == "wear" && r.quality == "measured" && r.payloadBase64 == null &&
                r.startMs > 0L && r.startMs % EPOCH == 0L && r.endMs <= 9_007_199_254_740_991L &&
                r.endMs - r.startMs in 1L..(MAX_EPOCHS * EPOCH + EPOCH - 1L) &&
                r.values.keys == setOf("version", "wakeSource") && r.values["version"] == 1.0 &&
                r.values["wakeSource"] in setOf(1.0, 2.0, 3.0))
        }
        else if (r.kind == SLEEP_OBSERVATION_V1) validateSleepObservation(r)
        else if (r.kind in sleepKinds) validateSleep(r)
        else if (r.kind == WORKOUT_SESSION_V1) validateWorkoutSession(r)
        else if (r.kind == WATCH_CAPABILITIES_V1) validateWatchCapabilities(r)
        else if (r.kind == DAYLIGHT_V1) validateDaylight(r)
        if (r.kind == OVERNIGHT_TEMPERATURE) validateTemperature(r, localTemperature)
        val fullEcg = fullRateEcg(r)
        validateEcgQuality(r, fullEcg)
        val nativeEcgBytes = if (fullEcg) {
            // Native-rate records may be a complete 30s trace or a qualified
            // 25s trace. Both shapes are exact measured Int16 microvolts.
            val seconds = when (r.values["durationSec"]) {
                25.0 -> 25
                30.0 -> 30
                else -> throw IllegalArgumentException("Invalid native ECG duration")
            }
            val expectedBytes = seconds * 500 * 2
            val encodedLength = 4 * ((expectedBytes + 2) / 3)
            require(r.quality == "measured" && r.source in setOf("wear","samsung") &&
                r.endMs - r.startMs == seconds * 1000L &&
                r.values.keys.all { it in setOf("sampleRateHz","durationSec","bpm","signalQuality","badSqiPct") } &&
                r.values["bpm"]?.let { it in 30.0..200.0 } != false &&
                r.payloadBase64?.length == encodedLength)
            expectedBytes
        } else null
        r.payloadBase64?.let {
            require(r.kind in setOf("ecg","ppg","sleepEpoch", WORKOUT_SESSION_V1, WATCH_CAPABILITIES_V1) && (fullEcg || it.length in 4..32768))
            val bytes = Base64.getDecoder().decode(it)
            if (nativeEcgBytes != null) require(bytes.size == nativeEcgBytes)
            require(Base64.getEncoder().encodeToString(bytes) == it && (r.kind != "ecg" || bytes.size % 2 == 0))
            if (r.kind == WORKOUT_SESSION_V1 || r.kind == WATCH_CAPABILITIES_V1) {
                require(bytes.size <= 24 * 1024)
            }
            if (r.kind == "sleepEpoch") {
                require(bytes.size in 4..512 && bytes.size % 4 == 0)
                var previous = -1
                fun u16(i: Int) = (bytes[i].toInt() and 255) or ((bytes[i + 1].toInt() and 255) shl 8)
                for (i in bytes.indices step 4) {
                    val offset = u16(i)
                    require(offset > previous && offset < EPOCH && u16(i + 2) in 300..2_000)
                    previous = offset
                }
            }
        }
    }

    internal fun validTimeZone(zone: String): Boolean =
        zone.length in 1..64 && zone.all { it.code in 0..127 } && zone in ZoneId.getAvailableZoneIds()

    private fun validateEnergyContext(r: HealthRecord) {
        val v = r.values
        require(r.source == "wear" && r.quality == "measured" && r.payloadBase64 == null &&
            r.endMs <= 9_007_199_254_740_991L && v["version"] == 1.0)
        val duration = r.endMs - r.startMs
        if (r.kind == SLEEP_CONTEXT_V1) {
            require(v.keys == setOf("version", "role", "preEpochs", "activeEpochs", "confirmation"))
            val pre = requireNotNull(v["preEpochs"])
            val active = requireNotNull(v["activeEpochs"])
            require(r.startMs % EPOCH == 0L && duration % EPOCH == 0L &&
                duration / EPOCH in 1L..MAX_EPOCHS &&
                pre in 0.0..120.0 && pre % 1.0 == 0.0 &&
                active in 1.0..MAX_EPOCHS.toDouble() && active % 1.0 == 0.0 &&
                pre + active == (duration / EPOCH).toDouble() &&
                v["role"] in setOf(0.0, 1.0, 2.0) && v["confirmation"] in setOf(0.0, 1.0, 2.0))
            return
        }
        require(v.keys == setOf("version", "provider", "policy", "maxActiveDurationMs", "observedMs", "expectedMs", "complete"))
        val zone = ZoneId.of(requireNotNull(r.timeZoneIdentifier))
        val day = Instant.ofEpochMilli(r.startMs).atZone(zone).toLocalDate()
        val active = requireNotNull(v["maxActiveDurationMs"])
        require(duration > 0 && day.atStartOfDay(zone).toInstant().toEpochMilli() == r.startMs &&
            day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() == r.endMs &&
            active in 0.0..duration.toDouble() && active % 1.0 == 0.0 &&
            v["observedMs"] == duration.toDouble() && v["expectedMs"] == duration.toDouble() &&
            v["provider"] == 1.0 && v["policy"] == 0.0 && v["complete"] == 1.0)
    }

    /** Quality metadata is optional only as a pair; absent means unknown. */
    private fun validateEcgQuality(r: HealthRecord, nativeRate: Boolean) {
        val hasQuality = "signalQuality" in r.values
        val hasBadPct = "badSqiPct" in r.values
        if (!hasQuality && !hasBadPct) return
        require(nativeRate && hasQuality && hasBadPct)
        val percent = requireNotNull(r.values["badSqiPct"])
        val code = requireNotNull(r.values["signalQuality"])
        require(percent.isFinite() && percent in 0.0..100.0)
        // Only GOOD and FAIR are saveable. Poor or unavailable BPM/evidence
        // must remain a failed measurement rather than a measured record.
        require(when (code) {
            0.0 -> percent < 10.0
            1.0 -> percent in 10.0..25.0
            else -> false
        })
        require(r.values["bpm"]?.let { it.isFinite() && it in 30.0..200.0 } == true)
    }

    private fun validateWorkoutSession(r: HealthRecord) {
        require(r.source in setOf("wear", "samsung") && r.quality in setOf("measured", "estimated") &&
            r.endMs > r.startMs && r.endMs <= 9_007_199_254_740_991L)
        val v = r.values
        val mode = requireNotNull(v["workoutType"])
        require(mode in setOf(0.0, 1.0, 2.0, 3.0, 4.0, 5.0))
        val dur = requireNotNull(v["durationSec"])
        require(dur > 0.0 && dur <= 86_400.0)
        v["activeDurationMs"]?.let { require(it >= 0.0 && it <= (r.endMs - r.startMs).toDouble() + 1_000.0) }
        v["distanceMeters"]?.let { require(it in 0.0..500_000.0) }
        v["elevationGainMeters"]?.let { require(it in 0.0..20_000.0) }
        v["avgHrBpm"]?.let { require(it in 30.0..240.0) }
        v["maxHrBpm"]?.let { require(it in 30.0..240.0) }
        v["caloriesKcal"]?.let { require(it in 0.0..20_000.0) }
        v["steps"]?.let { require(it in 0.0..500_000.0) }
        v["sweatLossMl"]?.let { require(it in 0.0..20_000.0) }
        for (z in 1..5) v["zone${z}Sec"]?.let { require(it in 0.0..86_400.0) }
        v["gpsPoints"]?.let { require(it in 0.0..20_000.0 && it % 1.0 == 0.0) }
    }

    private fun validateWatchCapabilities(r: HealthRecord) {
        require(r.source == "wear" && r.quality == "measured" &&
            r.endMs <= 9_007_199_254_740_991L && r.values["version"] == 1.0 &&
            r.payloadBase64 != null)
    }

    private fun validateDaylight(r: HealthRecord) {
        require(r.source == "wear" && r.quality in setOf("measured", "estimated") &&
            r.payloadBase64 == null && r.endMs > r.startMs && r.endMs <= 9_007_199_254_740_991L)
        val minutes = requireNotNull(r.values["daylightMinutes"])
        require(minutes > 0.0 && minutes <= 1_440.0)
        r.values["luxMedian"]?.let { require(it in 0.0..200_000.0) }
        r.values["sampleCount"]?.let { require(it in 1.0..100_000.0 && it % 1.0 == 0.0) }
    }

    private fun validateTemperature(r: HealthRecord, local: Boolean) {
        require(r.kind == "overnightTemperature" && r.source == "samsung" && r.quality == "measured" &&
            r.payloadBase64 == null && r.startMs / 60_000 == r.endMs / 60_000 &&
            r.endMs <= 9_007_199_254_740_991L)
        val values = r.values
        val count = requireNotNull(values["sampleCount"])
        val ambientCount = requireNotNull(values["ambientSampleCount"])
        require(count in 1.0..4096.0 && count % 1 == 0.0 &&
            ambientCount in 0.0..count && ambientCount % 1 == 0.0 &&
            values["skinTempCelsius"]?.let { it in 10.0..45.0 } == true &&
            (values["ambientTempCelsius"] != null) == (ambientCount > 0) &&
            values["ambientTempCelsius"]?.let { it in -1_000_000.0..1_000_000.0 } != false)
        val keys = setOf("skinTempCelsius", "sampleCount", "ambientSampleCount") +
            if (ambientCount > 0) setOf("ambientTempCelsius") else emptySet()
        // Old local rows lack status. Never add this private field to transfer records.
        require(values.keys == keys || (local && values.keys == keys + "providerStatus" && values["providerStatus"] == 0.0))
    }

    /** Versioned incomplete prefix evidence, never a completed sleepSession. Integer wire
     * fields are exactly representable by both Kotlin Double and Swift Double. The score adapter
     * applies independent coverage, active epoch and missing-tail gates after full hydration. */
    private fun validateSleepObservation(r: HealthRecord) {
        val keys = setOf("version", "incomplete", "reason", "profile", "sessionMs", "preEpochs", "bedMs",
            "wakeMs", "wakeSource", "actualStopMs", "prefixEndMs", "committedEpochs", "expectedEndMs")
        val maxSafe = 9_007_199_254_740_991L
        require(r.source == "wear" && r.quality == "unknown" && r.payloadBase64 == null && r.values.keys == keys &&
            r.endMs <= maxSafe && r.startMs % EPOCH == 0L &&
            r.values.all { (_, n) -> n in 0.0..maxSafe.toDouble() && n % 1.0 == 0.0 })
        fun field(name: String) = requireNotNull(r.values[name]).toLong()
        require(field("version") == 1L && field("incomplete") == 1L && field("reason") == 1L &&
            field("wakeSource") == 1L && field("profile") == 0L)
        val session = field("sessionMs")
        val committed = field("committedEpochs")
        val pre = field("preEpochs")
        val bed = field("bedMs")
        val wake = field("wakeMs")
        val stop = field("actualStopMs")
        val prefix = field("prefixEndMs")
        val expected = field("expectedEndMs")
        val firstFull = ((bed + EPOCH - 1) / EPOCH) * EPOCH
        require(session == r.startMs && prefix == r.endMs && committed in 1L..MAX_EPOCHS && pre in 0L..120L && pre < committed &&
            prefix - session == committed * EPOCH && bed >= session && bed < minOf(prefix, wake) &&
            firstFull - session >= pre * EPOCH && prefix > firstFull && expected > firstFull &&
            expected == wake / EPOCH * EPOCH && expected - session <= MAX_EPOCHS * EPOCH &&
            prefix <= stop && wake <= stop && stop - session <= MAX_EPOCHS * EPOCH + EPOCH - 1)
    }

    private fun validateSleep(r: HealthRecord) {
        fun integer(key: String, max: Long): Long {
            val n = requireNotNull(r.values[key])
            require(n >= 0 && n <= max.toDouble() && n % 1.0 == 0.0)
            return n.toLong()
        }
        require(r.source == "wear" && r.endMs <= 9_007_199_254_740_991L && r.startMs % EPOCH == 0L)
        val duration = r.endMs - r.startMs
        if (r.kind == "sleepSession") {
            val n = integer("epochs", MAX_EPOCHS)
            for (key in r.values.keys) {
                if (key == "bedMs") require(integer(key, r.endMs) >= r.startMs)
                else integer(key, requireNotNull(sessionLimits[key]))
            }
            require((r.values["preEpochs"] ?: 0.0) < n && (r.values["motionHz"] ?: 1.0) >= 1.0)
            require(n > 0 && duration == n * EPOCH &&
                r.payloadBase64 == null && r.quality == "measured")
            return
        }
        val origin = integer("sessionMs", 9_007_199_254_740_991L)
        val samples = integer("accSamples", 750)
        require(duration == EPOCH && origin % EPOCH == 0L &&
            r.startMs - origin in 0L until MAX_EPOCHS * EPOCH && r.values.keys.all { it in epochFields })
        require(r.quality == "measured" || (r.quality == "unknown" && samples == 0L &&
            r.payloadBase64 == null && r.values.size == 2))
        r.values["motionVariance"]?.let { require(samples >= 675 && it in 0.0..120_000.0) }
        val median = r.values["hrMedianBpm"]
        if ("hrBins" in r.values) require(integer("hrBins", 6) >= 1 && median != null)
        val minimum = r.values["hrMinBpm"]
        require(median == null || median in 30.0..200.0)
        require(minimum == null || minimum in 30.0..(median ?: 200.0))
        for (key in listOf("sdnnMs", "rmssdMs")) r.values[key]?.let { require(it in 0.0..1700.0) }
        require(r.payloadBase64 == null || r.payloadBase64.length <= 684)
    }

    fun encodeRecord(record: HealthRecord, localTemperature: Boolean = false): String {
        validate(record, localTemperature)
        val vals = JSONObject()
        record.values.toSortedMap().forEach { (k,v) -> vals.put(k,v) }
        return JSONObject().apply {
            put("endMs",record.endMs); put("id",record.id); put("kind",record.kind)
            record.payloadBase64?.let { put("payloadBase64",it) }; put("quality",record.quality)
            put("source",record.source); put("startMs",record.startMs)
            record.timeZoneIdentifier?.let { put("timeZoneIdentifier", it) }
            put("values",vals)
        }.toString().replace("\\/","/")
    }

    fun decodeRecord(text: String, localTemperature: Boolean = false): HealthRecord {
        require(text.toByteArray().size <= MAX_BYTES)
        val o = parse(text)
        val keys = o.keys().asSequence().toSet()
        require(keys.containsAll(required) && (keys - required).all { it == "payloadBase64" || it == "timeZoneIdentifier" })
        val vals = o.getJSONObject("values"); require(vals.length() <= 48)
        return HealthRecord(o.str("id"),o.str("kind"),o.integer("startMs"),o.integer("endMs"),
            vals.keys().asSequence().associateWith { (vals.get(it) as Number).toDouble() },
            o.str("source"), o.str("quality"), if (o.has("payloadBase64")) o.str("payloadBase64") else null,
            if (o.has("timeZoneIdentifier")) o.str("timeZoneIdentifier") else null).also { validate(it, localTemperature) }
    }

    fun records(r: HealthRecord): ByteArray = records(listOf(r))
    fun records(list: List<HealthRecord>): ByteArray {
        require(list.size in 1..MAX_BATCH_RECORDS && (list.size == 1 || list.none(::fullRateEcg)))
        val body = list.joinToString(",", "{\"records\":[", "],\"type\":\"records\",\"v\":1}") { encodeRecord(it) }
        return body.toByteArray().also { require(it.size <= MAX_BYTES) }
    }
    fun ack(id: String): ByteArray {
        require(uuid.matches(id))
        return ("{\"ids\":[\""+id+"\"],\"type\":\"ack\",\"v\":1}").toByteArray()
    }
    fun isAck(bytes: ByteArray, id: String): Boolean = runCatching {
        require(bytes.size in 1..127)
        val o = parse(utf8(bytes)); exact(o,"ids","type","v")
        val ids = o.getJSONArray("ids")
        o.integer("v")==1L && o.str("type")=="ack" && ids.length()==1 && ids.get(0)==id
    }.getOrDefault(false)
    fun remote(bytes: ByteArray): HealthRemoteRequest {
        require(bytes.size in 1..1024)
        val o = parse(utf8(bytes))
        require(o.integer("v")==1L)
        val id = o.str("requestId").also { require(uuid.matches(it)) }
        return when(o.str("type")) {
            "measure" -> {
                exact(o,"v","type","requestId","measurement")
                HealthRemoteRequest(id, measurement=o.str("measurement").also { require(it in measures) })
            }
            "settings" -> {
                exact(o,"v","type","requestId","settings")
                val p = o.getJSONObject("settings")
                exact(p,"hr","stress","sleep","oxygen","temperature","start","end","high","low")
                fun number(key: String, range: LongRange) = p.integer(key).also { require(it in range) }.toInt()
                fun flag(key: String) = number(key,0L..1L) == 1
                fun hour(key: String) = number(key,-1L..23L).takeIf { it >= 0 }
                val high = number("high",0L..200L)
                val low = number("low",0L..60L)
                HealthRemoteRequest(id,settings=HealthSettings(
                    heartRateMode = HeartRateMode.valueOf(p.str("hr")), stressMode = StressMode.valueOf(p.str("stress")),
                    overnight = flag("sleep"), sleepSpo2 = flag("oxygen"), sleepSkinTemp = flag("temperature"),
                    scheduleStartHour = hour("start"), scheduleEndHour = hour("end"),
                    highAlert = high != 0, lowAlert = low != 0,
                    highBpm = if (high == 0) 120 else high, lowBpm = if (low == 0) 40 else low))
            }
            "profile" -> {
                exact(o,"v","type","requestId","profile")
                val p = o.getJSONObject("profile"); exact(p,"heightCm","weightKg","sex","age")
                val h = (p.get("heightCm") as Number).toDouble()
                val w = (p.get("weightKg") as Number).toDouble()
                val age = p.integer("age"); val sex = p.str("sex")
                require(h in 40.0..250.0 && w in 5.0..400.0 && age in 1..120 && sex in setOf("male","female","other","unknown"))
                HealthRemoteRequest(id, profile=HealthUserProfile(h,w,sex,age.toInt()))
            }
            else -> throw IllegalArgumentException()
        }
    }

    private fun utf8(b: ByteArray) = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString()
    private fun JSONObject.str(k: String) = get(k) as String
    private fun JSONObject.integer(k: String): Long = when(val v=get(k)) {
        is Int -> v.toLong()
        is Long -> v
        else -> throw IllegalArgumentException()
    }
    private fun exact(o: JSONObject,vararg keys:String) { require(o.keys().asSequence().toSet()==keys.toSet()) }
    // JsonReader rejects lenient syntax, duplicates, trailing garbage and unbounded nesting before JSONObject decoding.
    private fun parse(s: String): JSONObject {
        android.util.JsonReader(s.reader()).use { r ->
            fun read(depth: Int) {
                require(depth <= 5)
                when(r.peek()) {
                    android.util.JsonToken.BEGIN_OBJECT -> {
                        r.beginObject(); val seen = hashSetOf<String>()
                        while(r.hasNext()) { require(seen.size<50 && seen.add(r.nextName())); read(depth+1) }
                        r.endObject()
                    }
                    android.util.JsonToken.BEGIN_ARRAY -> {
                        r.beginArray(); var n=0; while(r.hasNext()) { require(++n<=16); read(depth+1) }; r.endArray()
                    }
                    android.util.JsonToken.STRING, android.util.JsonToken.NUMBER -> r.nextString()
                    else -> throw IllegalArgumentException()
                }
            }
            read(0); require(r.peek()==android.util.JsonToken.END_DOCUMENT)
        }
        return JSONObject(s)
    }
}
