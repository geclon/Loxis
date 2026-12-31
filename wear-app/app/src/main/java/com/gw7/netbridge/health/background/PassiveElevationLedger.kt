package com.gw7.netbridge.health.background

import java.time.Instant
import java.time.ZoneId

/** Local-only, source-fenced observation of climbing gain in meters, never floors.
 * A daily snapshot is cumulative, not an interval. If it covers unproven history,
 * retain a baseline and count only later increases. No splitting across midnight.
 */
internal data class PassiveElevationLedger(
    val scope: String,
    val day: String,
    val daily: Boolean,
    val endElapsedMs: Long,
    val cumulative: Double?,
    val observedMeters: Double?
) {
    fun encode(): String = listOf(scope, day, daily.toString(), endElapsedMs.toString(),
        cumulative?.toString() ?: "", observedMeters?.toString() ?: "").joinToString(";")

    companion object {
        // V1 used reconstructed wall endpoints. Never interpret them as boot time.
        const val KEY = "day:elevationGainV2"
        private const val MAX_METERS = 100_000.0

        fun decode(raw: String?): PassiveElevationLedger? = raw?.let {
            runCatching {
                val fields = it.split(";")
                require(fields.size == 6)
                PassiveElevationLedger(fields[0], fields[1], fields[2].toBooleanStrict(), fields[3].toLong(),
                    fields[4].takeIf(String::isNotEmpty)?.toDouble(),
                    fields[5].takeIf(String::isNotEmpty)?.toDouble()).also { ledger ->
                    require(ledger.endElapsedMs >= 0 && ledger.cumulative?.let { v -> v in 0.0..MAX_METERS } != false &&
                        ledger.observedMeters?.let { v -> v in 0.0..MAX_METERS } != false)
                }
            }.getOrNull()
        }

        fun update(previous: PassiveElevationLedger?, scope: String, today: String,
            zone: ZoneId, daily: Boolean, startMs: Long, endMs: Long, meters: Double,
            wholeSnapshotAuthorized: Boolean, endElapsedMs: Long): PassiveElevationLedger? {
            if (startMs < 0 || endMs < startMs || !meters.isFinite() || meters !in 0.0..MAX_METERS) return null
            val span = endMs-startMs
            if (endElapsedMs < span) return null
            val startElapsedMs = endElapsedMs-span
            val endDay = Instant.ofEpochMilli(endMs).atZone(zone).toLocalDate().toString()
            if (endDay != today) return null
            if (!daily && (startMs == endMs || Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate().toString() != today))
                return null
            val old = previous?.takeIf { it.scope == scope && it.day == today && it.daily == daily }
            // Wall time is only for local day assignment. The scope includes boot identity.
            if (old != null && (endElapsedMs <= old.endElapsedMs || !daily && startElapsedMs < old.endElapsedMs)) return null
            val observed = if (daily) {
                val baseline = old?.cumulative
                when {
                    baseline == null -> meters.takeIf { wholeSnapshotAuthorized }
                    meters < baseline -> return null // revised/reset value is not ascent
                    else -> (old?.observedMeters ?: 0.0) + (meters-baseline)
                }
            } else (old?.observedMeters ?: 0.0) + meters
            if (observed != null && observed !in 0.0..MAX_METERS) return null
            return PassiveElevationLedger(scope, today, daily, endElapsedMs, meters.takeIf { daily }, observed)
        }

        fun scope(auth: PassiveCallbackAuthorization): String {
            val r = requireNotNull(auth.registration)
            return stableId("elevation/${auth.access.boot}/${auth.access.zone}/${auth.access.grantToken}/" +
                "${auth.access.consent}/${r.consent}/${r.historyFrom}/${auth.revision}")
        }
    }
}
