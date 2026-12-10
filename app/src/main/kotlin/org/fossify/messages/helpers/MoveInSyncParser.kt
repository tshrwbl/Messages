@file:Suppress("MagicNumber")

package org.fossify.messages.helpers

import org.fossify.messages.models.MoveInSyncTrip
import org.fossify.messages.models.MoveInSyncTripType
import java.util.Calendar
import java.util.Locale

sealed class MoveInSyncParseOutcome {
    data object NotMoveInSync : MoveInSyncParseOutcome()
    data object Ignored : MoveInSyncParseOutcome()
    data class Parsed(val trip: MoveInSyncTrip) : MoveInSyncParseOutcome()
}

object MoveInSyncParser {
    private const val ONE_HOUR_MILLIS = 60L * 60L * 1000L
    private const val THREE_HOURS_MILLIS = 3L * ONE_HOUR_MILLIS
    private const val SIX_HOURS_MILLIS = 6L * ONE_HOUR_MILLIS
    private const val HOURS_IN_HALF_DAY = 12

    private val SENDER_KEYWORDS = listOf("MVSINC", "MISETS", "MOVINS")
    private val IGNORED_PHRASES = listOf(
        "verify your mobile number",
        "valid for 3 minutes"
    )

    private val OTP_REGEX = Regex("""\bOTP\s*[:\-]?\s*(\d{4,6})\b""", RegexOption.IGNORE_CASE)
    private val CAB_NO_REGEX = Regex("""CabNo\s*:\s*([A-Z0-9-]+)""", RegexOption.IGNORE_CASE)
    private val CAB_WORD_REGEX = Regex(
        """\bCab\s+([A-Z]{2}[-\s]?\d{1,2}[-\s]?[A-Z]{1,3}[-\s]?\d{3,4})\b""",
        RegexOption.IGNORE_CASE
    )
    private val CAB_PAREN_REGEX = Regex(
        """\(([A-Z]{2}[-\s]?\d{1,2}[-\s]?[A-Z]{1,3}[-\s]?\d{3,4})\)""",
        RegexOption.IGNORE_CASE
    )
    private val GENERIC_PLATE_REGEX = Regex(
        """\b([A-Z]{2}[-\s]?\d{1,2}[-\s]?[A-Z]{1,3}[-\s]?\d{3,4})\b""",
        RegexOption.IGNORE_CASE
    )
    private val SHORT_PLATE_TAIL_REGEX = Regex("""^[A-Z]{2}\d{1,2}([A-Z]{1,3}\d{3,4})$""")

    private val ROUTE_NO_REGEX = Regex(
        """\bRoute\s*No\s*[:\-]?\s*([A-Za-z0-9-]+)\b""",
        RegexOption.IGNORE_CASE
    )
    private val DROP_TIME_REGEX = Regex(
        """\bdrop\s+for\s*:\s*(\d{1,2}:\d{2}(?:\s*[AP]M)?)\b""",
        RegexOption.IGNORE_CASE
    )
    private val ETP_TIME_REGEX = Regex(
        """\bETP\s*:\s*(\d{1,2}:\d{2}(?:\s*[AP]M)?)\b""",
        RegexOption.IGNORE_CASE
    )
    private val PLANNED_TIME_REGEX = Regex(
        """Planned\s+pickup\s+time\s+(\d{1,2}:\d{2}(?:\s*[AP]M)?)""",
        RegexOption.IGNORE_CASE
    )
    private val CLOCK_TIME_REGEX = Regex(
        """^(\d{1,2}):(\d{2})(?:\s*(AM|PM))?$""",
        RegexOption.IGNORE_CASE
    )

    fun isMoveInSyncMessage(address: String, body: String): Boolean {
        val matchesSender = SENDER_KEYWORDS.any { address.contains(it, ignoreCase = true) }
        val matchesBody = body.contains("MoveInSync", ignoreCase = true)
        return matchesSender || matchesBody
    }

    fun parse(
        address: String,
        body: String,
        arrivalMillis: Long,
        threadId: Long,
        messageId: Long = 0L,
        existingActiveTrip: MoveInSyncTrip? = null
    ): MoveInSyncParseOutcome {
        if (!isMoveInSyncMessage(address, body)) {
            return MoveInSyncParseOutcome.NotMoveInSync
        }

        if (IGNORED_PHRASES.any { body.contains(it, ignoreCase = true) }) {
            return MoveInSyncParseOutcome.Ignored
        }

        val isDrop = body.contains("drop for", ignoreCase = true) ||
            body.contains("RouteNo", ignoreCase = true)
        val type = if (isDrop) MoveInSyncTripType.DROP else MoveInSyncTripType.PICKUP

        val otp = OTP_REGEX.find(body)?.groupValues?.get(1)
        val fullCarNumber = extractFullCarNumber(body)
        val shortCarNumber = fullCarNumber?.let(::formatShortCarNumber)
        val routeNumber = if (type == MoveInSyncTripType.DROP) {
            ROUTE_NO_REGEX.find(body)?.groupValues?.get(1)
        } else {
            null
        }

        val rawTimeText = extractTimeText(body, type)
        val parsedTargetMillis = rawTimeText?.let { computeTargetMillis(it, arrivalMillis) }

        val inheritedTime = if (parsedTargetMillis == null) {
            findInheritedTime(body, shortCarNumber, otp, arrivalMillis, existingActiveTrip)
        } else {
            null
        }

        val effectiveTimeText = rawTimeText ?: inheritedTime?.first
        val expiresAtMillis = when {
            parsedTargetMillis != null -> parsedTargetMillis + ONE_HOUR_MILLIS
            inheritedTime != null -> inheritedTime.second
            else -> arrivalMillis + THREE_HOURS_MILLIS
        }

        val errors = collectErrors(
            type = type,
            otp = otp,
            carNumber = shortCarNumber,
            routeNumber = routeNumber,
            hasValidTime = parsedTargetMillis != null || inheritedTime != null
        )

        val trip = MoveInSyncTrip(
            type = type,
            otp = otp,
            carNumber = shortCarNumber,
            fullCarNumber = fullCarNumber,
            routeNumber = routeNumber,
            timeText = effectiveTimeText,
            arrivalMillis = arrivalMillis,
            expiresAtMillis = expiresAtMillis,
            threadId = threadId,
            messageId = messageId,
            rawBody = body,
            parseErrors = errors
        )

        return MoveInSyncParseOutcome.Parsed(trip)
    }

    private fun extractFullCarNumber(body: String): String? {
        val raw = CAB_NO_REGEX.find(body)?.groupValues?.get(1)
            ?: CAB_WORD_REGEX.find(body)?.groupValues?.get(1)
            ?: CAB_PAREN_REGEX.find(body)?.groupValues?.get(1)
            ?: GENERIC_PLATE_REGEX.find(body)?.groupValues?.get(1)
        return raw?.trim()?.uppercase(Locale.US)
    }

    fun formatShortCarNumber(rawPlate: String): String {
        val compact = rawPlate.replace("-", "").replace(" ", "").uppercase(Locale.US)
        val tailMatch = SHORT_PLATE_TAIL_REGEX.matchEntire(compact)
        return tailMatch?.groupValues?.get(1) ?: compact
    }

    private fun extractTimeText(body: String, type: MoveInSyncTripType): String? {
        val raw = when (type) {
            MoveInSyncTripType.DROP -> DROP_TIME_REGEX.find(body)?.groupValues?.get(1)
            MoveInSyncTripType.PICKUP -> {
                ETP_TIME_REGEX.find(body)?.groupValues?.get(1)
                    ?: PLANNED_TIME_REGEX.find(body)?.groupValues?.get(1)
            }
        }
        return raw?.trim()
    }

    private fun computeTargetMillis(timeText: String, arrivalMillis: Long): Long? {
        val match = CLOCK_TIME_REGEX.matchEntire(timeText.trim()) ?: return null
        val rawHour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        val amPm = match.groupValues[3].uppercase(Locale.US)

        if (minute !in 0..59) return null
        val hour24 = when {
            amPm == "AM" -> if (rawHour == HOURS_IN_HALF_DAY) 0 else rawHour
            amPm == "PM" -> if (rawHour == HOURS_IN_HALF_DAY) HOURS_IN_HALF_DAY else rawHour + HOURS_IN_HALF_DAY
            else -> rawHour
        }
        if (hour24 !in 0..23) return null

        val cal = Calendar.getInstance().apply {
            timeInMillis = arrivalMillis
            set(Calendar.HOUR_OF_DAY, hour24)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        if (cal.timeInMillis < arrivalMillis - SIX_HOURS_MILLIS) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        return cal.timeInMillis
    }

    private fun findInheritedTime(
        body: String,
        shortCarNumber: String?,
        otp: String?,
        arrivalMillis: Long,
        existingActiveTrip: MoveInSyncTrip?
    ): Pair<String?, Long>? {
        if (existingActiveTrip == null) return null
        if (!existingActiveTrip.isActive(arrivalMillis)) return null
        if (existingActiveTrip.hasParseError) return null
        if (!body.contains("within", ignoreCase = true)) return null

        val sameCar = shortCarNumber != null && shortCarNumber == existingActiveTrip.carNumber
        val sameOtp = otp != null && otp == existingActiveTrip.otp
        return if (sameCar || sameOtp) {
            existingActiveTrip.timeText to existingActiveTrip.expiresAtMillis
        } else {
            null
        }
    }

    private fun collectErrors(
        type: MoveInSyncTripType,
        otp: String?,
        carNumber: String?,
        routeNumber: String?,
        hasValidTime: Boolean
    ): List<String> {
        val errors = ArrayList<String>()
        if (otp.isNullOrBlank()) errors.add("OTP missing")
        if (carNumber.isNullOrBlank()) errors.add("Cab No missing")
        if (!hasValidTime) {
            errors.add(if (type == MoveInSyncTripType.DROP) "Drop time missing" else "ETP missing")
        }
        if (type == MoveInSyncTripType.DROP && routeNumber.isNullOrBlank()) {
            errors.add("Route No missing")
        }
        return errors
    }
}
