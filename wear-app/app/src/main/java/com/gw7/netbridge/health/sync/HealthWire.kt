package com.gw7.netbridge.health.sync

import org.json.JSONObject
import com.gw7.netbridge.health.background.HealthSettings
import com.gw7.netbridge.health.background.HeartRateMode
import com.gw7.netbridge.health.background.StressMode
import java.util.Base64
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

data class HealthRecord(val id: String, val kind: String, val startMs: Long, val endMs: Long,
    val values: Map<String, Double>, val source: String, val quality: String, val payloadBase64: String? = null)
data class HealthUserProfile(val heightCm: Double, val weightKg: Double, val sex: String, val age: Int)
data class HealthRemoteRequest(val id: String, val measurement: String? = null, val profile: HealthUserProfile? = null, val settings: HealthSettings? = null)

object HealthWire {
    const val MAX_BYTES = 40 * 1024
    internal const val MAX_BATCH_RECORDS = 16
    internal const val MAX_BATCH_BYTES = 12_000
    val measures = setOf("heartRate","spo2","skinTemp","hrv","stress","bia","mfbia","ecg","breathing","sweatLoss")
    internal val sleepKinds = setOf("sleepEpoch", "sleepSession")
    private val kinds = measures + setOf("steps","distance","floors","calories","overnightWindow","ppg","sleepState") + sleepKinds
    private const val EPOCH = 30_000L
    private const val MAX_EPOCHS = 1_440L
    private val epochFields = setOf("sessionMs", "accSamples", "motionVariance", "hrMedianBpm", "hrMinBpm", "sdnnMs", "rmssdMs")
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val key = Regex("[A-Za-z][A-Za-z0-9]{0,47}")
    private val required = setOf("id","kind","startMs","endMs","values","source","quality")

    fun validate(r: HealthRecord) {
        require(uuid.matches(r.id) && r.kind in kinds && r.startMs >= 0 && r.endMs >= r.startMs)
        require(r.source in setOf("wear","samsung","estimated","manual") && r.quality in setOf("measured","estimated","unknown"))
        require(r.values.size <= 48 && r.values.all { (k,v) -> key.matches(k) && v.isFinite() })
        if (r.kind in sleepKinds) validateSleep(r)
        r.payloadBase64?.let {
            require(r.kind in setOf("ecg","ppg","sleepEpoch") && it.length in 4..32768)
            val bytes = Base64.getDecoder().decode(it)
            require(Base64.getEncoder().encodeToString(bytes) == it && (r.kind != "ecg" || bytes.size % 2 == 0))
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
            require(n > 0 && duration == n * EPOCH && r.values.size == 1 &&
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
        val minimum = r.values["hrMinBpm"]
        require(median == null || median in 30.0..200.0)
        require(minimum == null || minimum in 30.0..(median ?: 200.0))
        for (key in listOf("sdnnMs", "rmssdMs")) r.values[key]?.let { require(it in 0.0..1700.0) }
        require(r.payloadBase64 == null || r.payloadBase64.length <= 684)
    }

    fun encodeRecord(record: HealthRecord): String {
        validate(record)
        val vals = JSONObject()
        record.values.toSortedMap().forEach { (k,v) -> vals.put(k,v) }
        return JSONObject().apply {
            put("endMs",record.endMs); put("id",record.id); put("kind",record.kind)
            record.payloadBase64?.let { put("payloadBase64",it) }; put("quality",record.quality)
            put("source",record.source); put("startMs",record.startMs); put("values",vals)
        }.toString().replace("\\/","/")
    }

    fun decodeRecord(text: String): HealthRecord {
        require(text.toByteArray().size <= MAX_BYTES)
        val o = parse(text)
        val keys = o.keys().asSequence().toSet()
        require(keys == required || keys == required + "payloadBase64")
        val vals = o.getJSONObject("values"); require(vals.length() <= 48)
        return HealthRecord(o.str("id"),o.str("kind"),o.integer("startMs"),o.integer("endMs"),
            vals.keys().asSequence().associateWith { (vals.get(it) as Number).toDouble() },
            o.str("source"),o.str("quality"),if(o.has("payloadBase64")) o.str("payloadBase64") else null).also(::validate)
    }

    fun records(r: HealthRecord): ByteArray = records(listOf(r))
    fun records(list: List<HealthRecord>): ByteArray {
        require(list.size in 1..MAX_BATCH_RECORDS)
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
