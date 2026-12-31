package com.gw7.netbridge.health.background

import org.json.JSONArray
import org.json.JSONObject

/**
 * Only a successful provider registration Future establishes this local proof.
 * It is a local access ledger, not a provider-guaranteed sequence number.
 * Identical replacement under continuous consent/grant may retain historyFrom;
 * new automatic sleep transitions must still follow the replacement's start.
 */
internal data class WhsRegistration(
    val token: String, val consent: String, val grant: String, val boot: Int, val zone: String,
    val revision: Long, val beganElapsed: Long, val beganWall: Long,
    val historyFrom: Long, val activity: Boolean = false, val routes: Set<String> = emptySet(),
    val confirmed: Boolean = false, val previousHistoryFrom: Long? = null,
    val previousActivity: Boolean = false, val previousRoutes: Set<String> = emptySet(),
) {
    fun encode(): String = JSONObject().put("token",token).put("consent",consent).put("grant",grant)
        .put("boot",boot).put("zone",zone).put("revision",revision).put("beganElapsed",beganElapsed)
        .put("beganWall",beganWall).put("historyFrom",historyFrom).put("activity",activity)
        .put("routes",JSONArray(routes.sorted())).put("confirmed",confirmed)
        .put("previousHistoryFrom",previousHistoryFrom ?: -1).put("previousActivity",previousActivity)
        .put("previousRoutes",JSONArray(previousRoutes.sorted())).toString()

    companion object {
        fun decode(raw: String?): WhsRegistration? = raw?.let {
            runCatching {
                val o=JSONObject(it)
                fun strings(name:String):Set<String> {
                    val a=o.getJSONArray(name)
                    return (0 until a.length()).map { i -> a.getString(i) }.toSet()
                }
                WhsRegistration(o.getString("token"),o.getString("consent"),o.getString("grant"),o.getInt("boot"),
                    o.getString("zone"),o.getLong("revision"),o.getLong("beganElapsed"),o.getLong("beganWall"),
                    o.getLong("historyFrom"),o.getBoolean("activity"),strings("routes"),o.getBoolean("confirmed"),
                    o.getLong("previousHistoryFrom").takeIf { v -> v >= 0L },o.getBoolean("previousActivity"),
                    strings("previousRoutes"))
            }.getOrNull()
        }
    }
}

internal data class ActivityEventAuthorization(
    val registration: WhsRegistration, val at: Long, val eventElapsed: Long, val receivedElapsed: Long,
    val kind: ActivityTransitionKind = ActivityTransitionKind.STRICT
)

internal data class PassiveCallbackAuthorization(
    val access: StepAccessScope, val revision: Long, val registration: WhsRegistration?,
    val receiptElapsed: Long, val receiptWall: Long
)

internal const val ACTIVITY_TRANSITION_FRESH_MS = 10L * 60_000L
internal const val ASLEEP_DELIVERY_MAX_MS = 90L * 60_000L
internal const val WAKE_DELIVERY_MAX_MS = 60L * 60_000L
internal const val ACTIVITY_WRITER_MAX_DELAY_MS = 10L * 60_000L
internal const val ACTIVE_ASLEEP_MAX_MS = 12L * 60L * 60_000L
internal const val ASLEEP_START_RETRY_MS = 30L * 60_000L

internal enum class ActivityTransitionKind(val asleep: Boolean?) {
    ASLEEP(true), AWAKE(false), UNKNOWN(null), STRICT(null);

    val deliveryLimit get() = when (this) {
        ASLEEP -> ASLEEP_DELIVERY_MAX_MS
        AWAKE -> WAKE_DELIVERY_MAX_MS
        UNKNOWN, STRICT -> ACTIVITY_TRANSITION_FRESH_MS
    }
    fun permits(state: Boolean?) = asleep == state
}

internal const val ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS = 5_000L

/** Wall-derived activity Instant is usable for a new transition only when consistent with
 * receipt/registration boot-time anchors and strictly nonfuture and recent. */
internal fun activityEventElapsed(registration: WhsRegistration, at: Long, receiptWall: Long,
    receiptElapsed: Long, grantSinceElapsed: Long, kind: ActivityTransitionKind = ActivityTransitionKind.STRICT): Long? {
    if (!registration.confirmed || !registration.activity || at < registration.beganWall) return null
    val age = receiptWall - at
    if (age !in 0L..kind.deliveryLimit || age > receiptElapsed) return null
    if (kotlin.math.abs((receiptWall-receiptElapsed) - (registration.beganWall-registration.beganElapsed)) >
        ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS) return null
    return (receiptElapsed-age).takeIf { it >= maxOf(registration.beganElapsed,grantSinceElapsed) }
}

internal enum class PassiveCoverageReason {
    REGISTRATION_UNPROVEN, REGISTRATION_CHANGED, ROUTE_UNPROVEN, PRE_GRANT_HISTORY,
    REGISTRATION_BOUNDARY, COLD_CONTINUITY_UNPROVEN, INVALID_CLOCK, ACCESS_RETIRED,
    DAILY_AGGREGATE_RECOVERED
}
internal enum class PassiveHistoryDisposition { LIVE, DAILY_RECOVERY, DROP }
internal data class PassiveHistoryDecision(val disposition: PassiveHistoryDisposition, val reason: PassiveCoverageReason? = null)
internal data class PassiveCoverageSummary(val droppedPointAttempts: Long, val recoveredDailyAggregates: Long,
    val reasons: Set<PassiveCoverageReason>) {
    // Ordinary WHS aggregate/delta feeds are not a certified Energy daily activity source.
    val completeForEnergy: Boolean get() = false
}

/** Date-independent proof in the provider's monotonic time base. A buffered point from an
 * unproven cold epoch cannot certify activity timing. A genuinely fresh DAILY endpoint
 * from a known authorized route can restore only an aggregate, not missing interval data. */
internal fun passiveHistoryDecision(auth: PassiveCallbackAuthorization, point: PassivePoint,
    registrationStillMatches: Boolean, currentConsent: String?): PassiveHistoryDecision {
    fun drop(reason: PassiveCoverageReason) = PassiveHistoryDecision(PassiveHistoryDisposition.DROP,reason)
    val r=auth.registration ?: return drop(PassiveCoverageReason.REGISTRATION_UNPROVEN)
    if (!registrationStillMatches || currentConsent!=r.consent)
        return drop(PassiveCoverageReason.REGISTRATION_CHANGED)
    if (!r.confirmed || r.boot!=auth.access.boot || r.zone!=auth.access.zone)
        return drop(PassiveCoverageReason.REGISTRATION_UNPROVEN)
    if ((point.kind + if (point.daily) ":daily" else ":delta") !in r.routes)
        return drop(PassiveCoverageReason.ROUTE_UNPROVEN)
    val end=point.elapsedEndMs ?: return drop(PassiveCoverageReason.INVALID_CLOCK)
    val span=point.end-point.start
    // WHS CALORIES_DAILY starts at local midnight. After a daytime reboot that start
    // legitimately precedes this boot. Admit only the documented start and a live
    // endpoint; the store still needs two authorized endpoints to derive a partial delta.
    val startsBeforeBoot = span > end
    if (point.bootSeq!=auth.access.boot || point.captureZone!=auth.access.zone || span<0 ||
        end !in 0L..auth.receiptElapsed || (startsBeforeBoot && !isMidnightCalorieCounter(point)) ||
        point.end != auth.receiptWall-(auth.receiptElapsed-end))
        return drop(PassiveCoverageReason.INVALID_CLOCK)
    if (end<auth.access.grantSinceElapsed || !point.daily && end-span<auth.access.grantSinceElapsed)
        return drop(PassiveCoverageReason.PRE_GRANT_HISTORY)
    val clockStable=kotlin.math.abs((auth.receiptWall-auth.receiptElapsed)-(r.beganWall-r.beganElapsed)) <=
        ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS
    val continuous=r.grant==auth.access.grantToken && r.revision==auth.revision && clockStable
    if (!continuous) {
        return if (point.daily && auth.receiptElapsed-end in 0L..ACTIVITY_TRANSITION_FRESH_MS)
            PassiveHistoryDecision(PassiveHistoryDisposition.DAILY_RECOVERY,PassiveCoverageReason.DAILY_AGGREGATE_RECOVERED)
        else drop(PassiveCoverageReason.COLD_CONTINUITY_UNPROVEN)
    }
    if (end<r.historyFrom || !point.daily && end-span<r.historyFrom)
        return drop(PassiveCoverageReason.REGISTRATION_BOUNDARY)
    return PassiveHistoryDecision(PassiveHistoryDisposition.LIVE)
}

/** Provider durations use elapsed time, while midnight uses civil time. Conversion can land a few
 * milliseconds to either side of midnight; use the endpoint's capture date, including on DST days. */
internal fun calorieDayStart(p: PassivePoint): Long? {
    if (!p.daily || p.kind != "calories" || p.captureZone.isEmpty()) return null
    val zone = runCatching { java.time.ZoneId.of(p.captureZone) }.getOrNull() ?: return null
    val date = java.time.Instant.ofEpochMilli(p.end).atZone(zone).toLocalDate()
    if (date.toString() != p.day) return null
    return date.atStartOfDay(zone).toInstant().toEpochMilli()
}
internal fun isMidnightCalorieCounter(p: PassivePoint): Boolean {
    val midnight = calorieDayStart(p) ?: return false
    return p.start in (midnight - ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS)..(midnight + ACTIVITY_CLOCK_OFFSET_TOLERANCE_MS)
}

/** Non-health diagnostic counters for attempts rejected before any writer may commit.
 * No timestamps, values, IDs, or raw samples leave this object. */
internal object PassiveCoverageAudit {
    private val counters=java.util.concurrent.atomic.AtomicLongArray(PassiveCoverageReason.entries.size)
    fun note(reason: PassiveCoverageReason, count: Long=1L) {
        if (count>0) counters.addAndGet(reason.ordinal,count)
    }
    fun snapshot(): Map<PassiveCoverageReason,Long> =
        PassiveCoverageReason.entries.associateWith { counters.get(it.ordinal) }
}
