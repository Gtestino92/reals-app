package com.reals.app.ui.matchmaking

import com.reals.app.core.time.ServerClockSnapshot
import com.reals.app.domain.model.HomeActiveInteractionsSummary

data class HomeScreenModel(
    val pendingActions: List<HomeActionItem>,
    val nextSteps: List<HomeNextStepItem>,
    val activeInteractionsSummary: HomeActiveInteractionsSummary?,
    val passiveNotices: List<HomePassiveNoticeItem>,
    val matchmaking: HomeMatchmakingUiState,
    val draftProfileWarning: DraftProfileHomeWarning? = null,
)

data class DraftProfileHomeWarning(
    val title: String,
    val message: String,
    val actionLabel: String,
)

sealed interface HomeActionItem {
    data class FirstChat(
        val matchId: String,
        val chatId: String,
        val partnerDisplayName: String?,
    ) : HomeActionItem

    data class VisualReview(
        val matchId: String,
        val partnerDisplayName: String?,
        val visualStartedAt: String? = null,
        val visualExpiresAt: String? = null,
    ) : HomeActionItem
}

sealed interface HomeNextStepItem {
    data class Scheduling(
        val connectionId: String,
        val matchId: String,
        val partnerDisplayName: String?,
        val requiresAction: Boolean = false,
        val createdAt: String? = null,
        val schedulingExpiresAt: String? = null,
    ) : HomeNextStepItem

    data class SecondChatScheduled(
        val connectionId: String,
        val matchId: String,
        val partnerDisplayName: String?,
        val chatId: String?,
        val chatStatus: String?,
        val availableAt: String?,
        val expiresAt: String?,
        val durationMinutes: Long?,
        val entryClosesAt: String? = null,
        val myAttendanceStatus: String? = null,
        val requiresAction: Boolean = false,
        /** Backend clock of the Home snapshot that produced this item (entry cutoff gating). */
        val serverClock: ServerClockSnapshot? = null,
    ) : HomeNextStepItem

    data class SecondChatAvailable(
        val connectionId: String,
        val matchId: String,
        val partnerDisplayName: String?,
        val chatId: String?,
        val chatStatus: String?,
        val availableAt: String?,
        val expiresAt: String?,
        val durationMinutes: Long?,
        val entryClosesAt: String? = null,
        val myAttendanceStatus: String? = null,
        val requiresAction: Boolean = false,
        /** Backend clock of the Home snapshot that produced this item (entry cutoff gating). */
        val serverClock: ServerClockSnapshot? = null,
    ) : HomeNextStepItem

    data class SecondChatExpired(
        val connectionId: String,
        val matchId: String,
        val partnerDisplayName: String?,
        val chatId: String?,
        val chatStatus: String?,
        val availableAt: String?,
        val entryClosesAt: String?,
        val expiresAt: String?,
        val durationMinutes: Long?,
        val myAttendanceStatus: String?,
        val requiresAction: Boolean = false,
    ) : HomeNextStepItem

    data class SecondChatReadOnly(
        val connectionId: String,
        val matchId: String,
        val partnerDisplayName: String?,
        val chatId: String?,
        val chatStatus: String?,
        val availableAt: String?,
        val expiresAt: String?,
        val readOnlyUntil: String?,
        val durationMinutes: Long?,
        val entryClosesAt: String? = null,
        val myAttendanceStatus: String? = null,
        val requiresAction: Boolean = false,
    ) : HomeNextStepItem

    data class Unknown(
        val connectionId: String,
        val matchId: String?,
        val rawState: String,
        val partnerDisplayName: String?,
        val requiresAction: Boolean = false,
    ) : HomeNextStepItem
}

sealed interface HomePassiveNoticeItem {
    data object SchedulingPreparing : HomePassiveNoticeItem
    data class Unknown(val rawType: String) : HomePassiveNoticeItem
}

data class HomeMatchmakingUiState(
    val inQueue: Boolean,
    val canSearch: Boolean,
    val blockedReason: HomeMatchmakingBlockedReasonUiState?,
)

data class HomeMatchmakingBlockedReasonUiState(
    val code: String,
    val message: String,
    val nextAvailableAt: String? = null,
)
