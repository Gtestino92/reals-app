package com.reals.app.ui.root

import com.reals.app.core.network.ApiResult
import com.reals.app.core.time.backendInstantOrNull
import com.reals.app.domain.model.HomeSnapshot
import com.reals.app.domain.model.HomeStatus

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

/** True when this status sample's server time has reached a remembered boundary. */
internal fun HomeStatus.reachesBoundary(boundary: String?): Boolean =
    isDue(boundary = boundary, serverTime = serverTime)

/**
 * Reads a snapshot and, when [needsFollowUpRead], exactly one more. A failed follow-up
 * keeps the first successful snapshot: its older baseline version makes the next status
 * sample request a refresh, so nothing is hidden.
 */
internal suspend fun readSettledHomeSnapshot(
    read: suspend () -> ApiResult<HomeSnapshot>,
): ApiResult<HomeSnapshot> {
    val first = read()
    if (first !is ApiResult.Success || !first.value.needsFollowUpRead()) return first
    return when (val second = read()) {
        is ApiResult.Success -> second
        is ApiResult.Failure -> first
    }
}

private fun isDue(boundary: String?, serverTime: String?): Boolean {
    val boundaryInstant = backendInstantOrNull(boundary) ?: return false
    val serverInstant = backendInstantOrNull(serverTime) ?: return false
    return !serverInstant.isBefore(boundaryInstant)
}
