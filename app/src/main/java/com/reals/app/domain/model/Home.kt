package com.reals.app.domain.model

import com.reals.app.core.time.ServerClockSnapshot

data class HomeState(
    val profileStatus: ProfileStatus?,
    val matchmaking: HomeMatchmaking,
    val activeInteractionsSummary: HomeActiveInteractionsSummary,
    val pendingActions: List<HomePendingAction>,
    val nextSteps: List<HomeNextStep>,
    val passiveNotices: List<HomePassiveNotice>,
    /**
     * Backend clock of the snapshot that produced this Home (`statusBefore.serverTime`)
     * with the monotonic receipt time, so it travels with the Home data it describes.
     * Null when the response had no parseable server time.
     */
    val serverClock: ServerClockSnapshot? = null,
)

/**
 * Full Home with the status sampled before projection. [statusBefore] describes the
 * baseline, including its original deadline; [nextRefreshAt] is the projected
 * boundary; [reconciled] is false when the persisted version moved during projection.
 */
data class HomeSnapshot(
    val home: HomeState,
    val statusBefore: HomeStatus,
    val nextRefreshAt: String?,
    val reconciled: Boolean,
    /** Owner profile from the same transaction; null when the account has no profile. */
    val owner: HomeSnapshotOwner? = null,
)

data class HomeSnapshotOwner(
    val profileId: String,
    val userId: String,
    val status: ProfileStatus?,
)

data class HomeStatus(
    val version: Long,
    val dirty: Boolean,
    val nextRefreshAt: String?,
    val serverTime: String?,
)

data class HomePendingState(
    val version: Long,
    val pendingActions: List<HomePendingAction>,
    val nextSteps: List<HomeNextStep>,
    val passiveNotices: List<HomePassiveNotice>,
    val serverTime: String,
)

data class HomeMatchmaking(
    val inQueue: Boolean,
    val canSearch: Boolean,
    val blockedReason: HomeMatchmakingBlockedReason?,
)

data class HomeMatchmakingBlockedReason(
    val code: String,
    val message: String,
    val nextAvailableAt: String? = null,
)

data class HomeActiveInteractionsSummary(
    val activeInitialCount: Int,
    val activeConnectionCount: Int,
    val hasPendingSchedulingConnection: Boolean,
    val actionableConnectionCount: Int,
)

sealed interface HomePendingAction {
    data class FirstChat(
        val matchId: String,
        val chatId: String,
        val partner: ChatPartner?,
    ) : HomePendingAction

    data class VisualReview(
        val matchId: String,
        val partner: ChatPartner?,
        val visualStartedAt: String? = null,
        val visualExpiresAt: String? = null,
    ) : HomePendingAction

    data class Unknown(
        val rawType: String,
    ) : HomePendingAction
}

sealed interface HomeNextStep {
    data class Scheduling(
        val connectionId: String,
        val matchId: String,
        val partner: ChatPartner?,
        val requiresAction: Boolean = false,
        val createdAt: String? = null,
        val schedulingExpiresAt: String? = null,
    ) : HomeNextStep

    data class SecondChatScheduled(
        val connectionId: String,
        val matchId: String,
        val partner: ChatPartner?,
        val secondChat: HomeChat?,
        val requiresAction: Boolean = false,
    ) : HomeNextStep

    data class SecondChatAvailable(
        val connectionId: String,
        val matchId: String,
        val partner: ChatPartner?,
        val secondChat: HomeChat?,
        val requiresAction: Boolean = false,
    ) : HomeNextStep

    data class SecondChatExpired(
        val connectionId: String,
        val matchId: String,
        val partner: ChatPartner?,
        val secondChat: HomeChat?,
        val requiresAction: Boolean = false,
    ) : HomeNextStep

    data class SecondChatReadOnly(
        val connectionId: String,
        val matchId: String,
        val partner: ChatPartner?,
        val secondChat: HomeChat?,
        val requiresAction: Boolean = false,
    ) : HomeNextStep

    data class Unknown(
        val rawType: String,
        val connectionId: String?,
        val matchId: String?,
        val partner: ChatPartner?,
        val requiresAction: Boolean = false,
    ) : HomeNextStep
}

sealed interface HomePassiveNotice {
    data object SchedulingPreparing : HomePassiveNotice
    data class Unknown(val rawType: String) : HomePassiveNotice
}

data class HomeChat(
    val chatId: String?,
    val chatType: ChatType?,
    val chatStatus: ChatStatus?,
    val availableAt: String,
    val expiresAt: String,
    val readOnlyUntil: String?,
    val durationMinutes: Long,
    val partner: ChatPartner?,
    val entryClosesAt: String? = null,
    val myAttendanceStatus: SecondChatAttendanceStatus? = null,
)
