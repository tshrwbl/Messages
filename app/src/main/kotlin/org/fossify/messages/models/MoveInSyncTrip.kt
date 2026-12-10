package org.fossify.messages.models

enum class MoveInSyncTripType {
    PICKUP,
    DROP
}

data class MoveInSyncTrip(
    val type: MoveInSyncTripType,
    val otp: String?,
    val carNumber: String?,
    val fullCarNumber: String?,
    val routeNumber: String?,
    val timeText: String?,
    val arrivalMillis: Long,
    val expiresAtMillis: Long,
    val threadId: Long,
    val messageId: Long,
    val rawBody: String,
    val parseErrors: List<String> = emptyList()
) {
    val hasParseError: Boolean
        get() = parseErrors.isNotEmpty()

    fun isActive(nowMillis: Long = System.currentTimeMillis()): Boolean {
        return nowMillis < expiresAtMillis
    }
}
