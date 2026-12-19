package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.core.network.ApiResult
import com.reals.app.domain.model.HomeActiveInteractionsSummary
import com.reals.app.domain.model.HomeMatchmaking
import com.reals.app.domain.model.HomeSnapshot
import com.reals.app.domain.model.HomeState
import com.reals.app.domain.model.HomeStatus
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
    fun `settled read performs one follow-up and keeps the first snapshot if it fails`() = runBlocking {
        val first = snapshot(reconciled = false)
        val second = snapshot(reconciled = false, version = 9)
        var reads = 0
        val settled = readSettledHomeSnapshot {
            reads++
            if (reads == 1) ApiResult.Success(first) else ApiResult.Success(second)
        }
        assertEquals(2, reads)
        assertSame(second, (settled as ApiResult.Success).value)

        reads = 0
        val fallback = readSettledHomeSnapshot {
            reads++
            if (reads == 1) ApiResult.Success(first) else ApiResult.Failure(ApiError.Network("offline"))
        }
        assertEquals(2, reads)
        assertSame(first, (fallback as ApiResult.Success).value)
    }

    @Test
    fun `settled read does not retry a failed first read`() = runBlocking {
        var reads = 0
        val result = readSettledHomeSnapshot {
            reads++
            ApiResult.Failure(ApiError.Network("offline"))
        }
        assertEquals(1, reads)
        assertTrue(result is ApiResult.Failure)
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
    )

    private fun status(serverTime: String) =
        HomeStatus(version = 3, dirty = false, nextRefreshAt = null, serverTime = serverTime)

    private companion object {
        const val T_MINUS_1 = "2026-12-19T11:59:59Z"
        const val T = "2026-12-19T12:00:00Z"
        const val T_PLUS_30 = "2026-12-19T12:00:30Z"
        const val T_PLUS_60 = "2026-12-19T12:01:00Z"
        val emptyHome = HomeState(
            profileStatus = null,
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
