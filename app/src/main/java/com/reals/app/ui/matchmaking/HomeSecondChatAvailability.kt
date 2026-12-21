package com.reals.app.ui.matchmaking

import com.reals.app.core.time.AndroidElapsedRealtimeClock
import com.reals.app.ui.common.formatBackendTime
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

private const val DEFAULT_SECOND_CHAT_DURATION_MINUTES = 120L

internal enum class SecondChatHomeState {
    Waiting,
    Preparing,
    Open,
    ReadOnly,
    ReadOnlyEnded,
    Expired,
}

internal data class HomeSecondChatPresentation(
    val state: SecondChatHomeState,
    val canOpenChat: Boolean,
    val canOpenPartnerProfile: Boolean,
    val canDismiss: Boolean,
    val primaryCtaLabel: String?,
)

internal fun HomeNextStepItem.canOpenSecondChatNow(
    nowMillis: Long = System.currentTimeMillis(),
    elapsedRealtimeMillis: Long = AndroidElapsedRealtimeClock.elapsedRealtimeMillis(),
): Boolean =
    secondChatHomePresentation(nowMillis, elapsedRealtimeMillis)?.canOpenChat == true

/**
 * [nowMillis] is the device clock used for `availableAt`, `expiresAt` and read-only windows;
 * [elapsedRealtimeMillis] is the monotonic clock used with the item's backend clock for the
 * whole active window (`availableAt`, `entryClosesAt`, `expiresAt`) of a known unjoined
 * participant ([unjoinedEntryWindow], [unjoinedServerNowMillis]).
 */
internal fun HomeNextStepItem.secondChatHomePresentation(
    nowMillis: Long,
    elapsedRealtimeMillis: Long = AndroidElapsedRealtimeClock.elapsedRealtimeMillis(),
): HomeSecondChatPresentation? =
    when (this) {
        is HomeNextStepItem.SecondChatScheduled,
        is HomeNextStepItem.SecondChatAvailable -> activeSecondChatPresentation(nowMillis, elapsedRealtimeMillis)
        is HomeNextStepItem.SecondChatExpired -> expiredSecondChatPresentation()
        is HomeNextStepItem.SecondChatReadOnly -> readOnlySecondChatPresentation(nowMillis)
        else -> null
    }

private fun HomeNextStepItem.activeSecondChatPresentation(
    nowMillis: Long,
    elapsedRealtimeMillis: Long,
): HomeSecondChatPresentation {
    // A known unjoined participant's window follows the backend clock, never the device clock;
    // joined, unknown-attendance and clockless items keep the device clock.
    val now = Instant.ofEpochMilli(unjoinedServerNowMillis(elapsedRealtimeMillis) ?: nowMillis)
    val availableAt = secondChatAvailableAtInstant()
    val expiresAt = secondChatExpiresAtInstant()
    val entry = unjoinedEntryWindow(elapsedRealtimeMillis)
    val state = when {
        expiresAt != null && !now.isBefore(expiresAt) -> SecondChatHomeState.Expired
        // A participant who has not joined may enter only before the cutoff (equality closes it).
        entry == UnjoinedEntryWindow.Closed -> SecondChatHomeState.Expired
        availableAt == null || now.isBefore(availableAt) -> SecondChatHomeState.Waiting
        // Without a backend clock or cutoff, Home does not authorize an unjoined entry.
        entry == UnjoinedEntryWindow.Unknown -> SecondChatHomeState.Preparing
        else -> SecondChatHomeState.Open
    }
    return HomeSecondChatPresentation(
        state = state,
        canOpenChat = state == SecondChatHomeState.Open,
        canOpenPartnerProfile = state != SecondChatHomeState.Expired,
        canDismiss = connectionIdForSecondChat().isNotBlank() &&
            (hasExpiredSecondChatStatus() || state == SecondChatHomeState.Expired),
        primaryCtaLabel = when (state) {
            SecondChatHomeState.Waiting -> secondChatAvailableAt()
                ?.let { "Disponible a las ${formatBackendTime(it)}" }
                ?: "Segundo chat pendiente"
            SecondChatHomeState.Preparing -> "Entrar al segundo chat"
            SecondChatHomeState.Open -> "Entrar al segundo chat"
            SecondChatHomeState.Expired -> "Segundo chat vencido"
            SecondChatHomeState.ReadOnly,
            SecondChatHomeState.ReadOnlyEnded -> null
        },
    )
}

private fun HomeNextStepItem.SecondChatExpired.expiredSecondChatPresentation(): HomeSecondChatPresentation =
    HomeSecondChatPresentation(
        state = SecondChatHomeState.Expired,
        canOpenChat = false,
        canOpenPartnerProfile = false,
        canDismiss = connectionId.isNotBlank(),
        primaryCtaLabel = null,
    )

private fun HomeNextStepItem.SecondChatReadOnly.readOnlySecondChatPresentation(
    nowMillis: Long,
): HomeSecondChatPresentation {
    val state = if (hasReadOnlySecondChatReference() && isReadOnlyWindowOpen(nowMillis)) {
        SecondChatHomeState.ReadOnly
    } else {
        SecondChatHomeState.ReadOnlyEnded
    }
    return HomeSecondChatPresentation(
        state = state,
        canOpenChat = state == SecondChatHomeState.ReadOnly,
        canOpenPartnerProfile = false,
        canDismiss = connectionId.isNotBlank(),
        primaryCtaLabel = if (state == SecondChatHomeState.ReadOnly) "Ver segundo chat" else null,
    )
}

internal enum class UnjoinedEntryWindow {
    /** Not a known unjoined attendance: joined (`ON_TIME`, `LATE`), missing or unknown. */
    NotApplicable,
    Open,
    Closed,
    /** Unjoined, but the cutoff or the backend clock is missing or malformed. */
    Unknown,
}

/**
 * Backend contract (`docs/commons/api.md` at backend `cf91fad`, Home second-chat next
 * steps): a participant who has not joined may enter only while
 * `serverTime < entryClosesAt`; a joined participant (`ON_TIME`, `LATE`) keeps the
 * conversation until the absolute expiry. The comparison uses the backend clock of the
 * Home snapshot that produced the item, advanced by monotonic elapsed time
 * ([elapsedRealtimeMillis]), never the device wall clock. For a known unjoined attendance
 * (`PENDING`, `NO_SHOW`), a missing or malformed cutoff or clock is [UnjoinedEntryWindow.Unknown]
 * and never authorizes entry. A missing or unknown attendance keeps the previous behavior;
 * the chat screen and the backend still enforce the cutoff.
 */
internal fun HomeNextStepItem.unjoinedEntryWindow(elapsedRealtimeMillis: Long): UnjoinedEntryWindow {
    val (entryClosesAt, attendance) = when (this) {
        is HomeNextStepItem.SecondChatScheduled -> entryClosesAt to myAttendanceStatus
        is HomeNextStepItem.SecondChatAvailable -> entryClosesAt to myAttendanceStatus
        else -> return UnjoinedEntryWindow.NotApplicable
    }
    if (attendance?.uppercase() !in UNJOINED_SECOND_CHAT_ATTENDANCE) return UnjoinedEntryWindow.NotApplicable
    val cutoff = entryClosesAt.toInstantOrNull() ?: return UnjoinedEntryWindow.Unknown
    val serverNow = unjoinedServerNowMillis(elapsedRealtimeMillis) ?: return UnjoinedEntryWindow.Unknown
    return if (serverNow < cutoff.toEpochMilli()) UnjoinedEntryWindow.Open else UnjoinedEntryWindow.Closed
}

/**
 * The estimated backend time for a known unjoined attendance (`PENDING`, `NO_SHOW`) whose item
 * carries the snapshot's backend clock; null otherwise (joined, missing or unknown attendance,
 * or no clock), where the device clock keeps applying.
 */
internal fun HomeNextStepItem.unjoinedServerNowMillis(elapsedRealtimeMillis: Long): Long? {
    val (attendance, clock) = when (this) {
        is HomeNextStepItem.SecondChatScheduled -> myAttendanceStatus to serverClock
        is HomeNextStepItem.SecondChatAvailable -> myAttendanceStatus to serverClock
        else -> return null
    }
    if (attendance?.uppercase() !in UNJOINED_SECOND_CHAT_ATTENDANCE) return null
    return clock?.estimatedServerTimeEpochMillis(elapsedRealtimeMillis)
}

private val UNJOINED_SECOND_CHAT_ATTENDANCE = setOf("PENDING", "NO_SHOW")

internal fun HomeNextStepItem.secondChatAvailableAt(): String? =
    when (this) {
        is HomeNextStepItem.SecondChatScheduled -> availableAt
        is HomeNextStepItem.SecondChatAvailable -> availableAt
        is HomeNextStepItem.SecondChatExpired -> availableAt
        is HomeNextStepItem.SecondChatReadOnly -> availableAt
        else -> null
    }

internal fun HomeNextStepItem.secondChatAvailableAtInstant(): Instant? =
    secondChatAvailableAt().toInstantOrNull()

internal fun HomeNextStepItem.secondChatExpiresAtInstant(): Instant? {
    val explicitExpiresAt = when (this) {
        is HomeNextStepItem.SecondChatScheduled -> expiresAt
        is HomeNextStepItem.SecondChatAvailable -> expiresAt
        is HomeNextStepItem.SecondChatExpired -> expiresAt
        is HomeNextStepItem.SecondChatReadOnly -> expiresAt
        else -> null
    }.toInstantOrNull()
    if (explicitExpiresAt != null) return explicitExpiresAt

    val availableAt = secondChatAvailableAtInstant() ?: return null
    return availableAt.plusSeconds(secondChatDurationMinutes() * 60L)
}

private fun HomeNextStepItem.secondChatRawExpiresAtInstant(): Instant? =
    when (this) {
        is HomeNextStepItem.SecondChatScheduled -> expiresAt
        is HomeNextStepItem.SecondChatAvailable -> expiresAt
        is HomeNextStepItem.SecondChatExpired -> expiresAt
        is HomeNextStepItem.SecondChatReadOnly -> expiresAt
        else -> null
    }.toInstantOrNull()

internal fun HomeNextStepItem.secondChatDurationMinutes(): Long =
    when (this) {
        is HomeNextStepItem.SecondChatScheduled -> durationMinutes
        is HomeNextStepItem.SecondChatAvailable -> durationMinutes
        is HomeNextStepItem.SecondChatExpired -> durationMinutes
        is HomeNextStepItem.SecondChatReadOnly -> durationMinutes
        else -> null
    } ?: DEFAULT_SECOND_CHAT_DURATION_MINUTES

internal fun HomeNextStepItem.hasOpenSecondChatReference(): Boolean =
    when (this) {
        is HomeNextStepItem.SecondChatScheduled ->
            chatId?.isNotBlank() == true && (chatStatus == "AVAILABLE" || chatStatus == "ACTIVE")
        is HomeNextStepItem.SecondChatAvailable ->
            chatId?.isNotBlank() == true && (chatStatus == "AVAILABLE" || chatStatus == "ACTIVE")
        else -> false
    }

internal fun HomeNextStepItem.hasExpiredSecondChatStatus(): Boolean =
    when (this) {
        is HomeNextStepItem.SecondChatScheduled -> chatStatus == "EXPIRED"
        is HomeNextStepItem.SecondChatAvailable -> chatStatus == "EXPIRED"
        is HomeNextStepItem.SecondChatExpired -> true
        is HomeNextStepItem.SecondChatReadOnly -> chatStatus == "EXPIRED"
        else -> false
    }

internal fun HomeNextStepItem.connectionIdForSecondChat(): String = when (this) {
    is HomeNextStepItem.SecondChatScheduled -> connectionId
    is HomeNextStepItem.SecondChatAvailable -> connectionId
    is HomeNextStepItem.SecondChatExpired -> connectionId
    is HomeNextStepItem.SecondChatReadOnly -> connectionId
    else -> ""
}

private fun HomeNextStepItem.SecondChatReadOnly.hasReadOnlySecondChatReference(): Boolean =
    chatId?.isNotBlank() == true && chatStatus in listOf("EXPIRED", "FINISHED", "ABANDONED")

private fun HomeNextStepItem.SecondChatReadOnly.isReadOnlyWindowOpen(nowMillis: Long): Boolean {
    val readOnlyUntilInstant = readOnlyUntil.toInstantOrNull() ?: return false
    return Instant.ofEpochMilli(nowMillis).isBefore(readOnlyUntilInstant)
}

internal fun HomeNextStepItem.isSecondChatExpiredForHome(nowMillis: Long): Boolean {
    val expiresAt = secondChatRawExpiresAtInstant() ?: secondChatExpiresAtInstant() ?: return false
    return !Instant.ofEpochMilli(nowMillis).isBefore(expiresAt)
}

internal fun String?.toInstantOrNull(): Instant? =
    this?.let { value ->
        try {
            OffsetDateTime.parse(value).toInstant()
        } catch (_: DateTimeParseException) {
            null
        }
    }
