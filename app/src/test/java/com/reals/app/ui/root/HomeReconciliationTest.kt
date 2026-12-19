package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.core.network.ApiResult
import com.reals.app.domain.model.HomeActiveInteractionsSummary
import com.reals.app.domain.model.HomeMatchmaking
import com.reals.app.domain.model.HomeSnapshot
import com.reals.app.domain.model.HomeSnapshotOwner
import com.reals.app.domain.model.HomeState
import com.reals.app.domain.model.HomeStatus
import com.reals.app.domain.model.ProfileSnapshot
import com.reals.app.domain.model.ProfileStatus
import com.reals.app.testutil.TestDomain
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeReconciliationTest {
    @Test
    fun `reconciled snapshot without a due boundary needs no follow-up`() {
        assertFalse(snapshot(reconciled = true, nextRefreshAt = T_PLUS_60).needsFollowUpRead())
        assertFalse(snapshot(reconciled = true, nextRefreshAt = null).needsFollowUpRead())
    }

    @Test
    fun `unreconciled snapshot needs a follow-up`() {
        assertTrue(snapshot(reconciled = false).needsFollowUpRead())
    }

    @Test
    fun `projected boundary due at baseline server time needs a follow-up including equality`() {
        assertTrue(snapshot(nextRefreshAt = T).needsFollowUpRead())
        assertTrue(snapshot(nextRefreshAt = T_MINUS_1).needsFollowUpRead())
    }

    @Test
    fun `missing baseline server time never marks a boundary due from local time`() {
        assertFalse(snapshot(nextRefreshAt = T_MINUS_1, serverTime = null).needsFollowUpRead())
    }

    @Test
    fun `remembered boundary is the earliest future boundary of projection and baseline marker`() {
        assertEquals(T_PLUS_30, snapshot(nextRefreshAt = T_PLUS_60, baselineMarker = T_PLUS_30).rememberedRefreshBoundary())
        assertEquals(T_PLUS_60, snapshot(nextRefreshAt = T_PLUS_60, baselineMarker = T).rememberedRefreshBoundary())
        assertNull(snapshot(nextRefreshAt = null, baselineMarker = T_MINUS_1).rememberedRefreshBoundary())
    }

    @Test
    fun `status reaches a remembered boundary at equal server time only`() {
        assertTrue(status(serverTime = T_PLUS_60).reachesBoundary(T_PLUS_60))
        assertFalse(status(serverTime = T_PLUS_30).reachesBoundary(T_PLUS_60))
        assertFalse(status(serverTime = T_PLUS_60).reachesBoundary(null))
    }

    @Test
    fun `settled read returns a settled follow-up after one unsettled snapshot`() = runBlocking {
        val second = snapshot(version = 9)
        var reads = 0
        val settled = readSettledHomeSnapshot(session) {
            reads++
            if (reads == 1) ApiResult.Success(snapshot(reconciled = false)) else ApiResult.Success(second)
        }
        assertEquals(2, reads)
        assertSame(second, (settled as ApiResult.Success).value)
    }

    @Test
    fun `unsettled snapshot is never confirmed when the follow-up fails`() = runBlocking {
        var reads = 0
        val result = readSettledHomeSnapshot(session) {
            reads++
            if (reads == 1) ApiResult.Success(snapshot(reconciled = false)) else ApiResult.Failure(ApiError.Network("offline"))
        }
        assertEquals(2, reads)
        assertEquals(ApiError.Network("offline"), (result as ApiResult.Failure).error)
    }

    @Test
    fun `persistently unsettled snapshots fail after the bounded attempts`() = runBlocking {
        var reads = 0
        val result = readSettledHomeSnapshot(session) {
            reads++
            // Alternate the two unsettled causes: version moved, and boundary due (equality).
            if (reads % 2 == 1) ApiResult.Success(snapshot(reconciled = false)) else ApiResult.Success(snapshot(nextRefreshAt = T))
        }
        assertEquals(MAX_HOME_SNAPSHOT_ATTEMPTS, reads)
        assertSame(HomeSnapshotUnsettled, (result as ApiResult.Failure).error)
    }

    @Test
    fun `settled read does not retry a failed first read`() = runBlocking {
        var reads = 0
        val result = readSettledHomeSnapshot(session) {
            reads++
            ApiResult.Failure(ApiError.Network("offline"))
        }
        assertEquals(1, reads)
        assertTrue(result is ApiResult.Failure)
    }

    @Test
    fun `snapshot for another owner fails without another read`() = runBlocking {
        val foreignCases = listOf(
            snapshot().copy(owner = owner.copy(userId = "user-2")),
            snapshot().copy(owner = owner.copy(profileId = "profile-2")),
            snapshot().copy(owner = owner.copy(status = ProfileStatus.Draft)),
            snapshot().copy(owner = null),
        )
        for (foreign in foreignCases) {
            var reads = 0
            val result = readSettledHomeSnapshot(session) {
                reads++
                ApiResult.Success(foreign)
            }
            assertEquals(foreign.toString(), 1, reads)
            assertSame(HomeSnapshotOwnerMismatch, (result as ApiResult.Failure).error)
        }
    }

    @Test
    fun `owner validation accepts a legitimate status transition and a missing profile`() {
        val draft = snapshot().let {
            it.copy(home = it.home.copy(profileStatus = ProfileStatus.Draft), owner = owner.copy(status = ProfileStatus.Draft))
        }
        assertTrue(draft.belongsTo(session))

        val withoutProfile = TestDomain.session().copy(profileSnapshot = ProfileSnapshot.Missing)
        val noProfileSnapshot = snapshot().let { it.copy(home = it.home.copy(profileStatus = null), owner = null) }
        assertTrue(noProfileSnapshot.belongsTo(withoutProfile))
        assertFalse(snapshot().belongsTo(withoutProfile))
    }

    @Test
    fun `status marker is remembered when earlier and still in the future`() {
        assertEquals(T_PLUS_30, status(serverTime = T, nextRefreshAt = T_PLUS_30).rememberAdvertisedBoundary(T_PLUS_60))
        assertEquals(T_PLUS_30, status(serverTime = T, nextRefreshAt = T_PLUS_30).rememberAdvertisedBoundary(null))
        assertEquals(T_PLUS_30, status(serverTime = T, nextRefreshAt = T_PLUS_60).rememberAdvertisedBoundary(T_PLUS_30))
        // A marker already due at the sample is not remembered: the sample itself is due.
        assertEquals(T_PLUS_60, status(serverTime = T_PLUS_30, nextRefreshAt = T_PLUS_30).rememberAdvertisedBoundary(T_PLUS_60))
        // A marker consumed elsewhere (no longer advertised) keeps the remembered boundary.
        assertEquals(T_PLUS_60, status(serverTime = T, nextRefreshAt = null).rememberAdvertisedBoundary(T_PLUS_60))
    }

    private fun snapshot(
        reconciled: Boolean = true,
        nextRefreshAt: String? = null,
        baselineMarker: String? = null,
        serverTime: String? = T,
        version: Long = 3,
    ) = HomeSnapshot(
        home = emptyHome,
        statusBefore = HomeStatus(version = version, dirty = false, nextRefreshAt = baselineMarker, serverTime = serverTime),
        nextRefreshAt = nextRefreshAt,
        reconciled = reconciled,
        owner = owner,
    )

    private fun status(serverTime: String, nextRefreshAt: String? = null) =
        HomeStatus(version = 3, dirty = false, nextRefreshAt = nextRefreshAt, serverTime = serverTime)

    private companion object {
        const val T_MINUS_1 = "2026-12-19T11:59:59Z"
        const val T = "2026-12-19T12:00:00Z"
        const val T_PLUS_30 = "2026-12-19T12:00:30Z"
        const val T_PLUS_60 = "2026-12-19T12:01:00Z"
        val session = TestDomain.session()
        val owner = HomeSnapshotOwner(profileId = "profile-1", userId = "user-1", status = ProfileStatus.Active)
        val emptyHome = HomeState(
            profileStatus = ProfileStatus.Active,
            matchmaking = HomeMatchmaking(inQueue = false, canSearch = true, blockedReason = null),
            activeInteractionsSummary = HomeActiveInteractionsSummary(
                activeInitialCount = 0,
                activeConnectionCount = 0,
                hasPendingSchedulingConnection = false,
                actionableConnectionCount = 0,
            ),
            pendingActions = emptyList(),
            nextSteps = emptyList(),
            passiveNotices = emptyList(),
        )
    }
}
