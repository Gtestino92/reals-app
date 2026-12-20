package com.reals.app.ui.root

import com.reals.app.data.dto.HomeMatchmakingResponseDto
import com.reals.app.data.dto.HomeResponseDto
import com.reals.app.data.dto.HomeSnapshotProfileResponseDto
import com.reals.app.data.dto.HomeSnapshotResponseDto
import com.reals.app.data.mapper.toDomain
import com.reals.app.data.repository.ChatRepository
import com.reals.app.data.repository.MatchmakingRepository
import com.reals.app.data.repository.MeRepository
import com.reals.app.di.HomeFeatureDependencies
import com.reals.app.domain.model.ProvisionedSession
import com.reals.app.domain.model.SearchLocationInput
import com.reals.app.domain.usecase.DismissSecondChatForConnectionUseCase
import com.reals.app.domain.usecase.EnqueueMatchmakingUseCase
import com.reals.app.domain.usecase.GetHomePendingUseCase
import com.reals.app.domain.usecase.GetHomeSnapshotUseCase
import com.reals.app.domain.usecase.GetHomeStatusUseCase
import com.reals.app.domain.usecase.GetQueueStatusUseCase
import com.reals.app.domain.usecase.LeaveQueueUseCase
import com.reals.app.testutil.FakeAuthTokenProvider
import com.reals.app.testutil.FakeRealsApi
import com.reals.app.testutil.TestDomain
import com.reals.app.testutil.TestDtos
import com.reals.app.testutil.backendErrorResponse
import com.reals.app.testutil.testApiExecutor
import com.reals.app.testutil.testJson
import com.reals.app.ui.matchmaking.HomeActionItem
import com.reals.app.ui.matchmaking.HomeUiMapper
import com.reals.app.ui.matchmaking.LocalHiddenInteractions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

/**
 * Retained Home across engagement screens (Option A): display-only seed, mandatory
 * revalidation, queue reconciliation independent of the display snapshot, owner binding.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeRetentionTest {
    private val openedFirstChats = mutableListOf<String>()
    private var liveAuthenticationSessionId: String? = defaultSession.authenticationSessionId

    // -- Display and revalidation ------------------------------------------------------------

    @Test
    fun `return shows the retained Home at once and the confirmed read replaces it`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHomeLaunched(this)
        runCurrent()

        val loading = state.value as RealsRootUiState.Ready
        assertSame(start.home.homeState, loading.home.homeState)
        assertEquals(3L, loading.home.homeStatusVersion)
        assertNotNull(loading.home.screenModel)
        // Actions and Search stay disabled until the authoritative read.
        assertTrue(loading.home.homeLoading)

        gate.complete(Unit)
        advanceUntilIdle()

        val confirmed = state.value as RealsRootUiState.Ready
        assertEquals(9L, confirmed.home.homeStatusVersion)
        assertFalse(confirmed.home.homeLoading)
        assertEquals(HomeReconcileNeed.None, confirmed.home.homeReconcile)
        assertEquals(listOf("getHomeSnapshot"), api.calls)
    }

    @Test
    fun `return without a retained Home keeps the initial loading state`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(firstChat())
        val coordinator = coordinator(api, state, this)

        coordinator.returnHomeLaunched(this)
        runCurrent()

        val loading = state.value as RealsRootUiState.Ready
        assertNull(loading.home.homeState)
        assertNull(loading.home.screenModel)
        assertTrue(loading.home.homeLoading)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(9L, (state.value as RealsRootUiState.Ready).home.homeStatusVersion)
    }

    @Test
    fun `failed return read keeps the retained Home and requires Home reconciliation`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += backendErrorResponse(500, "SERVER_ERROR")
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertSame(start.home.homeState, ready.home.homeState)
        assertEquals(3L, ready.home.homeStatusVersion)
        assertEquals(HomeReconcileNeed.Home, ready.home.homeReconcile)
        assertNotNull(ready.home.homeError)
        assertFalse(ready.home.homeLoading)
    }

    @Test
    fun `unsettled return reads keep the retained Home unconfirmed`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9, reconciled = false)
            homeSnapshotResponseQueue += snapshotDto(version = 10, reconciled = false)
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(3L, ready.home.homeStatusVersion)
        assertEquals(HomeReconcileNeed.Home, ready.home.homeReconcile)
        assertEquals(HomeSnapshotUnsettled, ready.home.homeError)
        assertEquals(listOf("getHomeSnapshot", "getHomeSnapshot"), api.calls)
    }

    @Test
    fun `a retained Home that still required a read returns unconfirmed until the read`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3, reconcile = HomeReconcileNeed.Home)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHomeLaunched(this)
        runCurrent()
        assertEquals(HomeReconcileNeed.Home, (state.value as RealsRootUiState.Ready).home.homeReconcile)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(HomeReconcileNeed.None, (state.value as RealsRootUiState.Ready).home.homeReconcile)
    }

    @Test
    fun `an engagement reload keeps its notice and intent and may drop the local Search blocker`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            homeSnapshotResponseQueue += snapshotDto(version = 10)
            beforeGetHomeResponse = { gate.await() }
        }
        val blocker = com.reals.app.core.network.ApiError.Unexpected("limit")
        val start = readyWith(version = 3).let { it.copy(home = it.home.copy(matchmakingBlockedReason = blocker)) }
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        launch { coordinator.returnHome(defaultSession, message = "Listo.", surface = HomeSurface.Pending) }
        runCurrent()
        val kept = state.value as RealsRootUiState.Ready
        assertEquals(blocker, kept.home.matchmakingBlockedReason)
        assertEquals("Listo.", kept.home.homeMessage)
        assertEquals(HomeSurface.Pending, kept.home.surface)
        gate.complete(Unit)
        advanceUntilIdle()

        val blockerDropped = CompletableDeferred<Unit>()
        api.beforeGetHomeResponse = { blockerDropped.await() }
        leaveFor(coordinator, state, start)
        launch { coordinator.returnHome(defaultSession, message = "Otro.", keepLocalMatchmakingBlocker = false) }
        runCurrent()
        val dropped = state.value as RealsRootUiState.Ready
        assertNull(dropped.home.matchmakingBlockedReason)
        assertSame(start.home.homeState, dropped.home.homeState)
        blockerDropped.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `every confirmed install refreshes the retained Home`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)
        coordinator.retainHomeFrom(start)

        // Back on Home, a confirmed refresh installs a newer Home; then a screen that was not
        // entered from Home (no capture) returns.
        coordinator.refreshHomeState()
        advanceUntilIdle()
        val installed = state.value as RealsRootUiState.Ready
        state.value = firstChat()
        val gate = CompletableDeferred<Unit>()
        api.homeSnapshotResponseQueue += snapshotDto(version = 10)
        api.beforeGetHomeResponse = { gate.await() }
        launch { coordinator.returnHome(defaultSession) }
        runCurrent()

        val loading = state.value as RealsRootUiState.Ready
        assertEquals(9L, loading.home.homeStatusVersion)
        assertSame(installed.home.homeState, loading.home.homeState)
        gate.complete(Unit)
        advanceUntilIdle()
    }

    // -- Routing -------------------------------------------------------------------------------

    @Test
    fun `retained pending first chat never routes while the return read is pending`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3, withFirstChat = true)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHomeLaunched(this, autoNavigateEngagements = true)
        runCurrent()

        assertTrue(state.value is RealsRootUiState.Ready)
        assertTrue(openedFirstChats.isEmpty())
        // The confirmed read no longer has the first chat: nothing is entered.
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(openedFirstChats.isEmpty())
        assertTrue(state.value is RealsRootUiState.Ready)
    }

    @Test
    fun `a failed return read never routes from the retained pending first chat`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += backendErrorResponse(503, "UNAVAILABLE")
        }
        val start = readyWith(version = 3, withFirstChat = true)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()

        assertTrue(openedFirstChats.isEmpty())
        val ready = state.value as RealsRootUiState.Ready
        assertTrue(ready.home.screenModel!!.pendingActions.any { it is HomeActionItem.FirstChat })
    }

    @Test
    fun `a confirmed return read keeps the existing Android first chat routing`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(withFirstChat = true))
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()

        assertEquals(listOf("match-1"), openedFirstChats)
    }

    @Test
    fun `a first chat hidden while away is not shown from the retained Home`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3, withFirstChat = true)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        // The chat terminated while away (RouteHome / ReturnHome with a hidden match).
        coordinator.hideFirstChatLocally("match-1")
        coordinator.returnHomeLaunched(this)
        runCurrent()

        val loading = state.value as RealsRootUiState.Ready
        assertTrue(loading.home.screenModel!!.pendingActions.none { it is HomeActionItem.FirstChat })
        assertSame(start.home.homeState, loading.home.homeState)
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(openedFirstChats.isEmpty())
    }

    // -- Queue reconciliation ------------------------------------------------------------------

    @Test
    fun `queue reconciliation survives a round trip and the return recovers the queue`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            homeSnapshotResponseQueue += snapshotDto(version = 10)
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = false))
        }
        val start = readyWith(version = 3, reconcile = HomeReconcileNeed.Queue)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHome(defaultSession, message = "Volviste.")
        advanceUntilIdle()

        val recovered = state.value as RealsRootUiState.Ready
        assertEquals(HomeReconcileNeed.None, recovered.home.homeReconcile)
        assertEquals("Volviste.", recovered.home.homeMessage)
        assertEquals(listOf("getHomeSnapshot", "getMatchmakingQueueStatus"), api.calls)

        // The confirmed recovery cleared the requirement: the next round trip reads Home only.
        val mark = api.calls.size
        leaveFor(coordinator, state, recovered)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()
        assertEquals(listOf("getHomeSnapshot"), api.calls.drop(mark))
    }

    @Test
    fun `queue reconciliation survives without any displayable Home`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = false))
        }
        val start = RealsRootUiState.Ready(
            session = defaultSession,
            home = HomeUiState(homeReconcile = HomeReconcileNeed.Queue, homeError = HomeQueueDisagreement),
        )
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()

        assertEquals(listOf("getHomeSnapshot", "getMatchmakingQueueStatus"), api.calls)
        assertEquals(HomeReconcileNeed.None, (state.value as RealsRootUiState.Ready).home.homeReconcile)
    }

    @Test
    fun `failed queue recovery keeps the requirement for the next return`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(inQueue = true))
            homeSnapshotResponseQueue += snapshotDto(version = 10)
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = false))
        }
        val start = readyWith(version = 3, reconcile = HomeReconcileNeed.Queue)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()
        // Home says queued, the queue says not: disagreement keeps the requirement.
        val disagreed = state.value as RealsRootUiState.Ready
        assertEquals(HomeReconcileNeed.Queue, disagreed.home.homeReconcile)
        assertSame(start.home.homeState, disagreed.home.homeState)

        // Leaving again from a state that lost the flag (for example, a fresh Ready) still recovers.
        state.value = firstChat()
        val mark = api.calls.size
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()
        assertEquals(listOf("getHomeSnapshot", "getMatchmakingQueueStatus"), api.calls.drop(mark))
        assertEquals(HomeReconcileNeed.None, (state.value as RealsRootUiState.Ready).home.homeReconcile)
    }

    @Test
    fun `a fresh Ready load for the owner recovers a retained queue requirement`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = false))
        }
        val start = readyWith(version = 3, reconcile = HomeReconcileNeed.Queue)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.loadHomeForReady(
            ready = RealsRootUiState.Ready(session = defaultSession, home = HomeUiState(homeLoading = true)),
            autoNavigateEngagements = true,
        )
        advanceUntilIdle()

        assertEquals(listOf("getHomeSnapshot", "getMatchmakingQueueStatus"), api.calls)
    }

    @Test
    fun `a queue write in flight when Home is left requires queue recovery on return`() = runTest {
        val enqueueGate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            enqueueResponse = Response.success(TestDtos.queueStatus(inQueue = true))
            beforeEnqueueResponse = { enqueueGate.await() }
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(inQueue = true))
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = true))
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.enqueueMatchmaking(location)
        runCurrent()
        leaveFor(coordinator, state, state.value as RealsRootUiState.Ready)
        enqueueGate.complete(Unit)
        runCurrent()
        val mark = api.calls.size
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()

        assertEquals(listOf("getHomeSnapshot", "getMatchmakingQueueStatus"), api.calls.drop(mark))
        val ready = state.value as RealsRootUiState.Ready
        assertEquals(HomeReconcileNeed.None, ready.home.homeReconcile)
        assertEquals(MatchmakingSearchUiPhase.Searching, ready.home.matchmakingSearchPhase)
    }

    // -- Ownership and invalidation -------------------------------------------------------------

    @Test
    fun `same uid with a replaced authentication session never sees the retained Home`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3, reconcile = HomeReconcileNeed.Queue)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        liveAuthenticationSessionId = replacementSession.authenticationSessionId
        state.value = RealsRootUiState.Checking
        coordinator.returnHomeLaunched(this, session = replacementSession)
        runCurrent()

        val loading = state.value as RealsRootUiState.Ready
        assertNull(loading.home.homeState)
        assertEquals(HomeReconcileNeed.None, loading.home.homeReconcile)
        gate.complete(Unit)
        advanceUntilIdle()
        // The old owner's queue requirement does not apply to the new authentication.
        assertEquals(listOf("getHomeSnapshot"), api.calls)
    }

    @Test
    fun `a stale authentication never reuses the retained Home`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        // Signed out or replaced underneath: the live id no longer matches.
        liveAuthenticationSessionId = "other"
        coordinator.returnHomeLaunched(this)
        runCurrent()

        assertNull((state.value as RealsRootUiState.Ready).home.homeState)
        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `clearing drops both the retained Home and the queue requirement`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
        }
        val start = readyWith(version = 3, reconcile = HomeReconcileNeed.Queue)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.clearRetainedHome()
        val gate = CompletableDeferred<Unit>()
        api.beforeGetHomeResponse = { gate.await() }
        coordinator.returnHomeLaunched(this)
        runCurrent()

        assertNull((state.value as RealsRootUiState.Ready).home.homeState)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("getHomeSnapshot"), api.calls)
    }

    @Test
    fun `a different profile owner replaces the retained values`() = runTest {
        val api = FakeRealsApi()
        val start = readyWith(version = 3, reconcile = HomeReconcileNeed.Queue)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)
        leaveFor(coordinator, state, start)

        val otherProfile = TestDomain.session().copy(
            profileSnapshot = com.reals.app.domain.model.ProfileSnapshot.Missing,
        )
        coordinator.retainHomeFrom(RealsRootUiState.Ready(session = otherProfile))
        val gate = CompletableDeferred<Unit>()
        api.homeSnapshotResponseQueue += snapshotDto(version = 9)
        api.beforeGetHomeResponse = { gate.await() }
        coordinator.returnHomeLaunched(this)
        runCurrent()

        assertNull((state.value as RealsRootUiState.Ready).home.homeState)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("getHomeSnapshot"), api.calls)
    }

    // -- Delayed and overlapping responses -----------------------------------------------------

    @Test
    fun `a delayed return read after entering another engagement does nothing`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(withFirstChat = true))
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHomeLaunched(this)
        runCurrent()
        val scheduling = RealsRootUiState.Scheduling(defaultSession, "connection-1", "match-3")
        state.value = scheduling
        gate.complete(Unit)
        advanceUntilIdle()

        assertSame(scheduling, state.value)
        assertTrue(openedFirstChats.isEmpty())
    }

    @Test
    fun `a delayed return read after Ready navigation installs data without routing`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(withFirstChat = true))
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHomeLaunched(this)
        runCurrent()
        coordinator.showHomeSurface(HomeSurface.Pending)
        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(HomeSurface.Pending, ready.home.surface)
        assertEquals(9L, ready.home.homeStatusVersion)
        assertTrue(openedFirstChats.isEmpty())
    }

    @Test
    fun `a notification during a return read supersedes it and the older result is rejected`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var reads = 0
        val api = FakeRealsApi().apply {
            // The newer read takes the first queued response (responses are taken after the hook).
            homeSnapshotResponseQueue += snapshotDto(version = 10)
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { if (++reads == 1) gate.await() }
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHomeLaunched(this)
        runCurrent()
        coordinator.refreshHomeState()
        runCurrent()
        assertEquals(10L, (state.value as RealsRootUiState.Ready).home.homeStatusVersion)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(10L, (state.value as RealsRootUiState.Ready).home.homeStatusVersion)
        assertEquals(2, api.calls.count { it == "getHomeSnapshot" })
    }

    @Test
    fun `silent polling never races the return read`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHomeLaunched(this)
        runCurrent()
        coordinator.pollHomeStateSilently()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("getHomeSnapshot"), api.calls)
    }

    // -- Affinity --------------------------------------------------------------------------------

    @Test
    fun `a complete owner affinity summary is retained and an incomplete one is not`() = runTest {
        val api = FakeRealsApi().apply { homeSnapshotResponseQueue += snapshotDto(version = 9) }
        val summary = AffinityHomeSummaryUiState(
            profileId = "profile-1",
            catalog = TestDtos.affinityQuestionCatalog().toDomain(),
            answers = emptyList(),
            loadAttempted = true,
        )
        val start = readyWith(version = 3).copy(affinityHomeSummary = summary)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()
        assertEquals(summary, (state.value as RealsRootUiState.Ready).affinityHomeSummary)

        // A summary still loading is not retained, but the complete one survives.
        val loadingSummary = (state.value as RealsRootUiState.Ready)
            .copy(affinityHomeSummary = AffinityHomeSummaryUiState(profileId = "profile-1", loading = true))
        api.homeSnapshotResponseQueue += snapshotDto(version = 10)
        leaveFor(coordinator, state, loadingSummary)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()
        assertEquals(summary, (state.value as RealsRootUiState.Ready).affinityHomeSummary)

        // A summary for another profile is never adopted.
        val foreign = (state.value as RealsRootUiState.Ready).copy(
            affinityHomeSummary = summary.copy(profileId = "profile-other"),
        )
        api.homeSnapshotResponseQueue += snapshotDto(version = 11)
        leaveFor(coordinator, state, foreign)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()
        assertEquals(summary, (state.value as RealsRootUiState.Ready).affinityHomeSummary)
    }

    @Test
    fun `an affinity summary with a questionnaire write in flight is not retained`() = runTest {
        val api = FakeRealsApi().apply { homeSnapshotResponseQueue += snapshotDto(version = 9) }
        val summary = AffinityHomeSummaryUiState(
            profileId = "profile-1",
            catalog = TestDtos.affinityQuestionCatalog().toDomain(),
            loadAttempted = true,
        )
        val start = readyWith(version = 3).copy(
            affinityHomeSummary = summary,
            affinityQuestionnaire = AffinityQuestionnaireUiState(
                profileId = "profile-1",
                mutation = AffinityAnswerMutationUiState(questionId = "MUSIC_DISCOVERY_001", pendingAnswerCode = "LOW"),
            ),
        )
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        leaveFor(coordinator, state, start)
        coordinator.returnHome(defaultSession)
        advanceUntilIdle()

        assertEquals(AffinityHomeSummaryUiState(), (state.value as RealsRootUiState.Ready).affinityHomeSummary)
    }

    // -- Helpers -------------------------------------------------------------------------------

    private fun leaveFor(
        coordinator: HomeCoordinator,
        state: MutableStateFlow<RealsRootUiState>,
        ready: RealsRootUiState.Ready,
    ) {
        coordinator.retainHomeFrom(ready)
        state.value = firstChat()
    }

    private fun HomeCoordinator.returnHomeLaunched(
        scope: CoroutineScope,
        session: ProvisionedSession = defaultSession,
        autoNavigateEngagements: Boolean = false,
    ) {
        scope.launch { returnHome(session, autoNavigateEngagements = autoNavigateEngagements) }
    }

    private fun firstChat() = RealsRootUiState.FirstChat(session = defaultSession, matchId = "match-1")

    private val location = SearchLocationInput(latitude = -34.6, longitude = -58.4, accuracyMeters = 50)

    private fun homeDto(inQueue: Boolean = false, withFirstChat: Boolean = false): HomeResponseDto {
        val base = TestDtos.home()
        return base.copy(
            matchmaking = HomeMatchmakingResponseDto(inQueue = inQueue, canSearch = !inQueue, blockedReason = null),
            pendingActions = if (withFirstChat) base.pendingActions.take(1) else emptyList(),
            nextSteps = emptyList(),
            passiveNotices = emptyList(),
        )
    }

    private fun snapshotDto(
        version: Long,
        reconciled: Boolean = true,
        home: HomeResponseDto = homeDto(),
    ): Response<HomeSnapshotResponseDto> = Response.success(
        HomeSnapshotResponseDto(
            home = home,
            profile = HomeSnapshotProfileResponseDto(id = "profile-1", userId = "user-1", status = "ACTIVE"),
            statusBefore = TestDtos.homeStatus(version = version, serverTime = T),
            nextRefreshAt = null,
            reconciled = reconciled,
        ),
    )

    private fun readyWith(
        version: Long,
        reconcile: HomeReconcileNeed = HomeReconcileNeed.None,
        withFirstChat: Boolean = false,
    ): RealsRootUiState.Ready {
        val home = homeDto(withFirstChat = withFirstChat).toDomain()
        return RealsRootUiState.Ready(
            session = defaultSession,
            home = HomeUiState(
                homeState = home,
                homeStatusVersion = version,
                homeReconcile = reconcile,
                screenModel = HomeUiMapper().toScreenModel(
                    home = home,
                    localHidden = LocalHiddenInteractions(emptySet(), emptySet()),
                    localMatchmakingBlockedReason = null,
                ),
            ),
        )
    }

    private fun coordinator(
        api: FakeRealsApi,
        state: MutableStateFlow<RealsRootUiState>,
        scope: CoroutineScope,
    ): HomeCoordinator {
        val tokenProvider = FakeAuthTokenProvider()
        val meRepository = MeRepository(api, tokenProvider, testApiExecutor())
        val matchmakingRepository = MatchmakingRepository(api, tokenProvider, testApiExecutor())
        val chatRepository = ChatRepository(api, testJson, tokenProvider, testApiExecutor())
        return HomeCoordinator(
            uiState = state,
            dependencies = HomeFeatureDependencies(
                enqueueMatchmaking = EnqueueMatchmakingUseCase(matchmakingRepository),
                getHomeSnapshot = GetHomeSnapshotUseCase(meRepository),
                getHomeStatus = GetHomeStatusUseCase(meRepository),
                getHomePending = GetHomePendingUseCase(meRepository),
                leaveQueue = LeaveQueueUseCase(matchmakingRepository),
                dismissSecondChat = DismissSecondChatForConnectionUseCase(chatRepository),
                getQueueStatus = GetQueueStatusUseCase(matchmakingRepository),
            ),
            scope = scope,
            onOpenFirstChat = { _, matchId, _ -> openedFirstChats += matchId },
            onOpenSecondChat = { _, _, _, _ -> },
            onReloadActiveSession = {},
            liveAuthenticationSessionId = { liveAuthenticationSessionId },
        )
    }

    private companion object {
        const val T = "2026-12-19T12:00:00Z"
        val defaultSession: ProvisionedSession = TestDomain.session()
        val replacementSession: ProvisionedSession =
            TestDomain.session().copy(authenticationSessionId = "replacement-auth-session")
    }
}
