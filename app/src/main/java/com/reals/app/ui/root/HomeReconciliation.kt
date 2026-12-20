package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.core.network.ApiResult
import com.reals.app.core.time.backendInstantOrNull
import com.reals.app.domain.model.HomeSnapshot
import com.reals.app.domain.model.HomeStatus
import com.reals.app.domain.model.ProfileSnapshot
import com.reals.app.domain.model.ProvisionedSession

/*
 * Home snapshot reconciliation (backend `GET /api/me/home/snapshot`).
 *
 * Every decision compares backend timestamps with backend server time; local wall-clock
 * advance never marks Home stale. The installed version is the baseline sampled before
 * projection, so a change committed during projection stays detectable by version.
 */

/**
 * One more snapshot is read before installation when the baseline did not reconcile
 * (the persisted version moved during projection) or the projected boundary is already
 * due at the baseline server time (equality included).
 */
internal fun HomeSnapshot.needsFollowUpRead(): Boolean =
    !reconciled || isDue(boundary = nextRefreshAt, serverTime = statusBefore.serverTime)

/**
 * The earliest advertised refresh boundary (projected or baseline marker) still in the
 * future at the baseline server time. It is remembered with the installed Home so a
 * later status sample can trigger a refresh even if the shared marker was consumed.
 * Boundaries already due at the sample were consumed by this projection.
 */
internal fun HomeSnapshot.rememberedRefreshBoundary(): String? {
    val serverTime = backendInstantOrNull(statusBefore.serverTime)
    return listOfNotNull(nextRefreshAt, statusBefore.nextRefreshAt)
        .mapNotNull { raw -> backendInstantOrNull(raw)?.let { instant -> raw to instant } }
        .filter { (_, instant) -> serverTime == null || instant.isAfter(serverTime) }
        .minByOrNull { (_, instant) -> instant }
        ?.first
}

/**
 * The earliest of [remembered] and this sample's advertised marker, when the marker is
 * still in the future at this sample's server time. A marker seen only in a status sample
 * is remembered because another device's snapshot can consume the shared marker before
 * this client reads Home again.
 */
internal fun HomeStatus.rememberAdvertisedBoundary(remembered: String?): String? {
    val serverInstant = backendInstantOrNull(serverTime)
    val advertised = backendInstantOrNull(nextRefreshAt)
        ?.takeIf { serverInstant == null || it.isAfter(serverInstant) }
        ?: return remembered
    val rememberedInstant = backendInstantOrNull(remembered) ?: return nextRefreshAt
    return if (advertised.isBefore(rememberedInstant)) nextRefreshAt else remembered
}

/** True when this status sample's server time has reached a remembered boundary. */
internal fun HomeStatus.reachesBoundary(boundary: String?): Boolean =
    isDue(boundary = boundary, serverTime = serverTime)

/**
 * Reads at most [MAX_HOME_SNAPSHOT_ATTEMPTS] snapshots and returns the first one that is
 * settled ([needsFollowUpRead] is false) and belongs to [owner]. An unsettled snapshot is
 * never returned as confirmed: a failed follow-up, or a follow-up that is still unsettled,
 * is a failure, so callers keep the last confirmed Home and require reconciliation.
 * A snapshot for another owner fails immediately without another read. The follow-up read
 * is skipped when [canContinue] reports that the caller no longer owns the result.
 */
internal suspend fun readSettledHomeSnapshot(
    owner: ProvisionedSession,
    canContinue: () -> Boolean = { true },
    read: suspend () -> ApiResult<HomeSnapshot>,
): ApiResult<HomeSnapshot> {
    repeat(MAX_HOME_SNAPSHOT_ATTEMPTS) { attempt ->
        // A follow-up read is dispatched only while the caller still owns the result.
        if (attempt > 0 && !canContinue()) return ApiResult.Failure(HomeReadSuperseded)
        when (val result = read()) {
            is ApiResult.Failure -> return result
            is ApiResult.Success -> {
                if (!result.value.belongsTo(owner)) return ApiResult.Failure(HomeSnapshotOwnerMismatch)
                if (!result.value.needsFollowUpRead()) return result
            }
        }
    }
    return ApiResult.Failure(HomeSnapshotUnsettled)
}

internal const val MAX_HOME_SNAPSHOT_ATTEMPTS = 2

/** The caller stopped owning the read before its follow-up attempt; nothing was read again. */
internal val HomeReadSuperseded = ApiError.Unexpected("Home read superseded before its follow-up.")

/** Two snapshots in a row were not reconciled or crossed a boundary while projecting. */
internal val HomeSnapshotUnsettled = ApiError.Unexpected("Home snapshot did not settle.")

/** The snapshot owner profile does not agree with the authenticated session. */
internal val HomeSnapshotOwnerMismatch = ApiError.Unexpected("Home snapshot owner does not match the session.")

/**
 * The owner profile is from the same transaction as the Home. It must belong to the
 * authenticated user and to the session's profile, and its status must agree with the
 * Home projection. A status change of the same profile (ACTIVE to DRAFT) is legitimate;
 * a different profile, or a profile appearing or disappearing, requires a session reload.
 */
internal fun HomeSnapshot.belongsTo(session: ProvisionedSession): Boolean {
    val sessionProfile = (session.profileSnapshot as? ProfileSnapshot.Found)?.profile
    val owner = owner ?: return sessionProfile == null && home.profileStatus == null
    return sessionProfile != null &&
        owner.userId == session.user.id &&
        owner.profileId == sessionProfile.id &&
        owner.status == home.profileStatus
}

private fun isDue(boundary: String?, serverTime: String?): Boolean {
    val boundaryInstant = backendInstantOrNull(boundary) ?: return false
    val serverInstant = backendInstantOrNull(serverTime) ?: return false
    return !serverInstant.isBefore(boundaryInstant)
}
