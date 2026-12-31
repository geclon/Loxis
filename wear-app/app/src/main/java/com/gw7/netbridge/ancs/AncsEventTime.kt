package com.gw7.netbridge.ancs

import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

/** ANCS Date has no offset. Never silently use the watch zone to infer a delivery delay. */
internal data class AncsEventTime private constructor(
    val phoneLocal: LocalDateTime?,
    val receivedAtMillis: Long,
    val receivedElapsedMillis: Long,
    val sourceEpochMillis: Long?,
    val reliability: Reliability
) {
    enum class Reliability { MISSING, MALFORMED, UNZONED, AMBIGUOUS, CLOCK_SKEW, RELIABLE }

    fun updated(raw: String, confirmedPhoneZone: ZoneId? = null): AncsEventTime {
        val next = from(raw, receivedAtMillis, receivedElapsedMillis, confirmedPhoneZone)
        return when {
            next.reliability == Reliability.RELIABLE -> next
            reliability == Reliability.RELIABLE -> this
            next.reliability == Reliability.UNZONED -> next
            phoneLocal != null -> this
            else -> next
        }
    }

    companion object {
        private const val MAX_FUTURE_MS = 5L * 60_000L
        private val wireDate = Regex("[0-9]{8}T[0-9]{6}")
        private val formatter = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)

        fun from(raw: String, receivedAtMillis: Long, receivedElapsedMillis: Long, confirmedPhoneZone: ZoneId? = null): AncsEventTime {
            fun result(state: Reliability, phone: LocalDateTime? = null, epoch: Long? = null) =
                AncsEventTime(phone, receivedAtMillis, receivedElapsedMillis, epoch, state)
            if (raw.isEmpty()) return result(Reliability.MISSING)
            if (!wireDate.matches(raw)) return result(Reliability.MALFORMED)
            val phone = try { LocalDateTime.parse(raw, formatter).takeIf { it.year > 0 } }
                catch (_: DateTimeException) { null } ?: return result(Reliability.MALFORMED)
            val zone = confirmedPhoneZone ?: return result(Reliability.UNZONED, phone)
            // Gaps and duplicated local times at DST boundaries are not unambiguous timestamps.
            val offset = zone.rules.getValidOffsets(phone).singleOrNull() ?: return result(Reliability.AMBIGUOUS, phone)
            val epoch = phone.toInstant(offset).toEpochMilli()
            if (epoch - MAX_FUTURE_MS > receivedAtMillis) return result(Reliability.CLOCK_SKEW, phone)
            return result(Reliability.RELIABLE, phone, epoch)
        }
    }
}
