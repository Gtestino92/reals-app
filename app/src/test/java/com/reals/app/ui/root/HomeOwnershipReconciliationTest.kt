package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.data.dto.HomeMatchmakingResponseDto
import com.reals.app.data.dto.HomeResponseDto
import com.reals.app.data.dto.HomeSnapshotProfileResponseDto
import com.reals.app.data.dto.HomeSnapshotResponseDto
import com.reals.app.data.mapper.toDomain
import com.reals.app.data.repository.ChatRepository
import com.reals.app.data.repository.MatchmakingRepository
import com.reals.app.data.repository.MeRepository
import com.reals.app.di.HomeFeatureDependencies
import com.reals.app.domain.model.ProfileSnapshot
import com.reals.app.domain.model.ProfileStatus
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
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

/**
 * Home read ownership (R1), unsettled snapshots (R2) and queue mutation reconciliation with
 * owner validation (R3), using controlled suspended responses.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeOwnershipReconciliationTest {
    private val openedFirstChats = mutableListOf<String>()
    private val sessionReloads = mutableListOf<String>()

    // -- R1: ownership ---------------------------------------------------------------

    @Test
    fun `obsolete foreground success after navigation neither installs nor routes`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(inQueue = false, withFirstChat = true))
            beforeGetHomeResponse = { gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3, inQueue = true))
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        state.value = RealsRootUiState.Checking
        gate.complete(Unit)
        advanceUntilIdle()

        assertSame(RealsRootUiState.Checking, state.value)
        assertTrue(openedFirstChats.isEmpty())
    }

    @Test
    fun `obsolete foreground failure never touches a replacement session`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += backendErrorResponse(500, "SERVER_ERROR")
            beforeGetHomeResponse = { gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        // Same user, fresh authentication session.
        val replacement = readyWith(version = 3, session = replacementSession)
        state.value = replacement
        gate.complete(Unit)
        advanceUntilIdle()

        assertSame(replacement, state.value)
    }

    @Test
    fun `older overlapping foreground read cannot overwrite a newer one`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var reads = 0
        val api = FakeRealsApi().apply {
            // Responses are taken after the hook: the newer read takes the first one.
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            homeSnapshotResponseQueue += snapshotDto(version = 5)
            beforeGetHomeResponse = { if (++reads == 1) gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        coordinator.refreshHomeState()
        runCurrent()
        assertEquals(9L, (state.value as RealsRootUiState.Ready).home.homeStatusVersion)

        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(9L, ready.home.homeStatusVersion)
        assertEquals(false, ready.home.homeLoading)
    }

    @Test
    fun `obsolete profile management return status starts no fallback read`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 8, serverTime = T))
            beforeGetHomeStatusResponse = { gate.await() }
        }
        val start = readyWith(version = 7).copy(editingActiveProfile = true)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.closeProfileManagementWithHomeReload(start)
        runCurrent()
        val replacement = readyWith(version = 7, session = replacementSession)
        state.value = replacement
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("getHomeStatus"), api.calls)
        assertSame(replacement, state.value)
    }

    @Test
    fun `silent poll is bound to the owner that started it`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 8, serverTime = T))
            beforeGetHomeStatusResponse = { gate.await() }
        }
        val start = readyWith(version = 7)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.pollHomeStateSilently()
        runCurrent()
        val replacement = start.copy(session = replacementSession)
        state.value = replacement
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("getHomeStatus"), api.calls)
        assertSame(replacement, state.value)
    }

    @Test
    fun `delayed old mutation failure cannot overwrite a newer Home`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            connectionDismissalResponse = backendErrorResponse(500, "SERVER_ERROR")
            beforeDismissSecondChatResponse = { gate.await() }
            homeSnapshotResponseQueue += snapshotDto(version = 9)
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.dismissSecondChatFromHome("connection-1")
        runCurrent()
        coordinator.refreshHomeState()
        advanceUntilIdle()
        assertEquals(9L, (state.value as RealsRootUiState.Ready).home.homeStatusVersion)

        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(9L, ready.home.homeStatusVersion)
        assertNull(ready.home.homeError)
    }

    // -- R1a: Ready-to-Ready navigation ----------------------------------------------------

    @Test
    fun `delayed foreground success after Activity Back keeps the newer surface and unrelated state`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3).onSurface(HomeSurface.Pending))
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        // System Back on Activity, then an unrelated same-owner update.
        coordinator.showHomeSurface(HomeSurface.Overview)
        val saved = ProfileManagementState(profileUpdateMessage = "Guardado")
        state.value = (state.value as RealsRootUiState.Ready).copy(profileOp = saved)
        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(HomeSurface.Overview, ready.home.surface)
        assertEquals(saved, ready.profileOp)
        assertEquals(9L, ready.home.homeStatusVersion)
        assertEquals(false, ready.home.homeLoading)
    }

    @Test
    fun `delayed foreground failure after switching to Activity keeps Activity`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += backendErrorResponse(500, "SERVER_ERROR")
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        coordinator.showHomeSurface(HomeSurface.Pending)
        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(HomeSurface.Pending, ready.home.surface)
        assertSame(start.home.homeState, ready.home.homeState)
        assertEquals(HomeReconcileNeed.Home, ready.home.homeReconcile)
        assertNotNull(ready.home.homeError)
    }

    @Test
    fun `navigating away during a foreground read skips automatic engagement entry`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(inQueue = false, withFirstChat = true))
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(inQueue = false, withFirstChat = true))
            beforeGetHomeResponse = { gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3, inQueue = true))
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        coordinator.showHomeSurface(HomeSurface.Pending)
        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertTrue(openedFirstChats.isEmpty())
        assertEquals(HomeSurface.Pending, ready.home.surface)
        assertEquals(9L, ready.home.homeStatusVersion)

        // Control: without navigation the same read enters the engagement.
        state.value = readyWith(version = 3, inQueue = true)
        coordinator.refreshHomeState()
        advanceUntilIdle()
        assertEquals(1, openedFirstChats.size)
    }

    @Test
    fun `opening profile management during a foreground read keeps management open`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        state.value = (state.value as RealsRootUiState.Ready).copy(
            editingActiveProfile = true,
            profileManagementDestination = ProfileManagementDestination.Profile,
        )
        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertTrue(ready.editingActiveProfile)
        assertEquals(ProfileManagementDestination.Profile, ready.profileManagementDestination)
        assertEquals(9L, ready.home.homeStatusVersion)
    }

    @Test
    fun `profile management return after reopening management neither closes it nor starts the fallback read`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            // A version change does not confirm the retained Home: a fallback read would follow.
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 8, serverTime = T))
            beforeGetHomeStatusResponse = { gate.await() }
        }
        val start = readyWith(version = 7).copy(
            editingActiveProfile = true,
            profileManagementDestination = ProfileManagementDestination.Profile,
        )
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.closeProfileManagementWithHomeReload(start)
        runCurrent()
        state.value = (state.value as RealsRootUiState.Ready).copy(
            profileManagementDestination = ProfileManagementDestination.Search,
        )
        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(listOf("getHomeStatus"), api.calls)
        assertTrue(ready.editingActiveProfile)
        assertEquals(ProfileManagementDestination.Search, ready.profileManagementDestination)
        assertEquals(false, ready.home.homeLoading)
        assertSame(start.home.homeState, ready.home.homeState)
        assertEquals(HomeReconcileNeed.Home, ready.home.homeReconcile)
    }

    @Test
    fun `profile management return full read after reopening management installs Home without closing it`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 7, reconcile = HomeReconcileNeed.Home).copy(
            editingActiveProfile = true,
            profileManagementDestination = ProfileManagementDestination.Profile,
        )
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.closeProfileManagementWithHomeReload(start)
        runCurrent()
        state.value = (state.value as RealsRootUiState.Ready).copy(
            profileManagementDestination = ProfileManagementDestination.Search,
        )
        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertTrue(ready.editingActiveProfile)
        assertEquals(ProfileManagementDestination.Search, ready.profileManagementDestination)
        assertEquals(9L, ready.home.homeStatusVersion)
        assertEquals(HomeReconcileNeed.None, ready.home.homeReconcile)
    }

    @Test
    fun `owner change after an unsettled first foreground read sends no second read`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 4, reconciled = false)
            homeSnapshotResponseQueue += snapshotDto(version = 5)
            beforeGetHomeResponse = { gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        val replacement = readyWith(version = 3, session = replacementSession)
        state.value = replacement
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("getHomeSnapshot"), api.calls)
        assertSame(replacement, state.value)
    }

    @Test
    fun `owner change after an unsettled first poll read sends no second read`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 4, serverTime = T))
            homeSnapshotResponseQueue += snapshotDto(version = 4, reconciled = false)
            homeSnapshotResponseQueue += snapshotDto(version = 5)
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.pollHomeStateSilently()
        runCurrent()
        val replacement = start.copy(session = replacementSession)
        state.value = replacement
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("getHomeStatus", "getHomeSnapshot"), api.calls)
        assertSame(replacement, state.value)
    }

    @Test
    fun `replaced authentication discards a foreground read and its follow-up`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var authenticationLive = true
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 4, reconciled = false)
            homeSnapshotResponseQueue += snapshotDto(version = 5)
            beforeGetHomeResponse = { gate.await() }
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this, isSessionCurrent = { authenticationLive })

        coordinator.refreshHomeState()
        runCurrent()
        val loading = state.value
        authenticationLive = false
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("getHomeSnapshot"), api.calls)
        assertSame(loading, state.value)
    }

    @Test
    fun `cancellation pending during the admission follow-up read suppresses automatic entry`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            enqueueResponse = Response.success(TestDtos.queueStatus(inQueue = true))
            // Matched while the follow-up read was in flight.
            homeSnapshotResponseQueue += snapshotDto(version = 4, home = homeDto(inQueue = false, withFirstChat = true))
            beforeGetHomeResponse = { gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.enqueueMatchmaking(location)
        runCurrent()
        coordinator.cancelMatchmakingSearch()
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(openedFirstChats.isEmpty())
        // No membership remains, so nothing is left; the engagement stays visible on Home.
        assertEquals(listOf("enqueueMatchmaking", "getHomeSnapshot"), api.calls)
        assertEquals(4L, (state.value as RealsRootUiState.Ready).home.homeStatusVersion)
    }

    @Test
    fun `cancellation pending during the admission follow-up read leaves after it`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var reads = 0
        val api = FakeRealsApi().apply {
            enqueueResponse = Response.success(TestDtos.queueStatus(inQueue = true))
            leaveQueueResponse = Response.success(TestDtos.queueStatus(inQueue = false))
            homeSnapshotResponseQueue += snapshotDto(version = 4, home = homeDto(inQueue = true))
            homeSnapshotResponseQueue += snapshotDto(version = 5, home = homeDto(inQueue = false))
            beforeGetHomeResponse = { if (++reads == 1) gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.enqueueMatchmaking(location)
        runCurrent()
        coordinator.cancelMatchmakingSearch()
        runCurrent()
        assertEquals(listOf("enqueueMatchmaking", "getHomeSnapshot"), api.calls)
        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(
            listOf("enqueueMatchmaking", "getHomeSnapshot", "leaveMatchmakingQueue", "getHomeSnapshot"),
            api.calls,
        )
        assertEquals(MatchmakingSearchUiPhase.Idle, ready.home.matchmakingSearchPhase)
    }

    @Test
    fun `late cancellation does not act once a newer Home operation superseded the admission`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var reads = 0
        val api = FakeRealsApi().apply {
            enqueueResponse = Response.success(TestDtos.queueStatus(inQueue = true))
            // The admission follow-up read is held; the newer refresh takes the first response.
            homeSnapshotResponseQueue += snapshotDto(version = 5, home = homeDto(inQueue = true))
            homeSnapshotResponseQueue += snapshotDto(version = 4, home = homeDto(inQueue = true))
            beforeGetHomeResponse = { if (++reads == 1) gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.enqueueMatchmaking(location)
        runCurrent()
        coordinator.cancelMatchmakingSearch()
        coordinator.refreshHomeState()
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        // The cancellation belonged to the superseded admission: it neither leaves nor installs.
        assertEquals(listOf("enqueueMatchmaking", "getHomeSnapshot", "getHomeSnapshot"), api.calls)
        assertEquals(5L, (state.value as RealsRootUiState.Ready).home.homeStatusVersion)
    }

    // -- R2: unsettled snapshots ---------------------------------------------------------

    @Test
    fun `failed follow-up keeps the last confirmed Home and blocks Search and auto entry`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 4, reconciled = false, home = homeDto(inQueue = false, withFirstChat = true))
            homeSnapshotResponseQueue += backendErrorResponse(500, "SERVER_ERROR")
        }
        val start = readyWith(version = 3, inQueue = true)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(listOf("getHomeSnapshot", "getHomeSnapshot"), api.calls)
        assertSame(start.home.homeState, ready.home.homeState)
        assertEquals(3L, ready.home.homeStatusVersion)
        assertEquals(HomeReconcileNeed.Home, ready.home.homeReconcile)
        assertNotNull(ready.home.homeError)
        assertTrue(openedFirstChats.isEmpty())
    }

    @Test
    fun `persistently unsettled required poll keeps the confirmed Home but requires reconciliation`() = runTest {
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 4, serverTime = T))
            homeSnapshotResponseQueue += snapshotDto(version = 4, reconciled = false)
            homeSnapshotResponseQueue += snapshotDto(version = 5, reconciled = false)
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)

        coordinator(api, state, this).pollHomeStateSilently()
        advanceUntilIdle()

        assertEquals(listOf("getHomeStatus", "getHomeSnapshot", "getHomeSnapshot"), api.calls)
        val ready = state.value as RealsRootUiState.Ready
        // Confirmed content stays; the status proved it stale, so Search and auto entry are blocked.
        assertSame(start.home.homeState, ready.home.homeState)
        assertSame(start.home.screenModel, ready.home.screenModel)
        assertEquals(3L, ready.home.homeStatusVersion)
        assertEquals(HomeReconcileNeed.Home, ready.home.homeReconcile)
        assertSame(HomeSnapshotUnsettled, ready.home.homeError)
        assertEquals(false, ready.home.homeLoading)
        assertEquals(MatchmakingSearchUiPhase.Idle, ready.home.matchmakingSearchPhase)
    }

    @Test
    fun `failed required poll recovers on a clean status after the refresh need was consumed elsewhere`() = runTest {
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 3, dirty = true, serverTime = T))
            homeSnapshotResponseQueue += backendErrorResponse(500, "SERVER_ERROR")
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.pollHomeStateSilently()
        advanceUntilIdle()
        assertEquals(HomeReconcileNeed.Home, (state.value as RealsRootUiState.Ready).home.homeReconcile)

        // Another client consumed the refresh need: same version, clean, no marker.
        api.homeStatusResponse = Response.success(TestDtos.homeStatus(version = 3, serverTime = T))
        api.homeSnapshotResponseQueue += snapshotDto(version = 3)
        coordinator.pollHomeStateSilently()
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(listOf("getHomeStatus", "getHomeSnapshot", "getHomeStatus", "getHomeSnapshot"), api.calls)
        assertEquals(HomeReconcileNeed.None, ready.home.homeReconcile)
        assertNull(ready.home.homeError)
    }

    @Test
    fun `failed required poll keeps the newly advertised boundary`() = runTest {
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 4, nextRefreshAt = T_PLUS_30, serverTime = T))
            homeSnapshotResponseQueue += backendErrorResponse(503, "UNAVAILABLE")
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))

        coordinator(api, state, this).pollHomeStateSilently()
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(T_PLUS_30, ready.home.homeRefreshBoundary)
        assertEquals(HomeReconcileNeed.Home, ready.home.homeReconcile)
    }

    @Test
    fun `failed required poll preserves an uncertain queue write`() = runTest {
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 4, serverTime = T))
            homeSnapshotResponseQueue += backendErrorResponse(500, "SERVER_ERROR")
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3, reconcile = HomeReconcileNeed.Queue))

        coordinator(api, state, this).pollHomeStateSilently()
        advanceUntilIdle()

        assertEquals(HomeReconcileNeed.Queue, (state.value as RealsRootUiState.Ready).home.homeReconcile)
    }

    @Test
    fun `failed status read changes nothing`() = runTest {
        val api = FakeRealsApi().apply {
            homeStatusResponse = backendErrorResponse(503, "UNAVAILABLE")
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)

        coordinator(api, state, this).pollHomeStateSilently()
        advanceUntilIdle()

        assertEquals(listOf("getHomeStatus"), api.calls)
        assertSame(start, state.value)
    }

    @Test
    fun `required reconciliation forces a full read on an unchanged status and a confirmed read clears it`() = runTest {
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 3, serverTime = T))
            homeSnapshotResponseQueue += snapshotDto(version = 3)
        }
        val start = readyWith(version = 3, reconcile = HomeReconcileNeed.Home)
        val state = MutableStateFlow<RealsRootUiState>(start)

        coordinator(api, state, this).pollHomeStateSilently()
        advanceUntilIdle()

        assertEquals(listOf("getHomeStatus", "getHomeSnapshot"), api.calls)
        assertEquals(HomeReconcileNeed.None, (state.value as RealsRootUiState.Ready).home.homeReconcile)
    }

    @Test
    fun `marker advertised by status is remembered and triggers a read after it is consumed elsewhere`() = runTest {
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 3, nextRefreshAt = T_PLUS_30, serverTime = T))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.pollHomeStateSilently()
        advanceUntilIdle()
        assertEquals(T_PLUS_30, (state.value as RealsRootUiState.Ready).home.homeRefreshBoundary)

        // Another device consumed the marker; the boundary is reached at equal server time.
        api.homeStatusResponse = Response.success(TestDtos.homeStatus(version = 3, nextRefreshAt = null, serverTime = T_PLUS_30))
        api.homeSnapshotResponseQueue += snapshotDto(version = 3)
        coordinator.pollHomeStateSilently()
        advanceUntilIdle()

        assertEquals(listOf("getHomeStatus", "getHomeStatus", "getHomeSnapshot"), api.calls)
    }

    @Test
    fun `snapshot for another profile is not installed and does not change the session status`() = runTest {
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(
                version = 9,
                home = homeDto(inQueue = false).copy(profileStatus = "DRAFT"),
                owner = HomeSnapshotProfileResponseDto(id = "profile-2", userId = "user-1", status = "DRAFT"),
            )
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)

        coordinator(api, state, this).refreshHomeState()
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(listOf("getHomeSnapshot"), api.calls)
        assertSame(start.home.homeState, ready.home.homeState)
        assertSame(HomeSnapshotOwnerMismatch, ready.home.homeError)
        assertEquals(HomeReconcileNeed.Home, ready.home.homeReconcile)
        assertEquals(ProfileStatus.Active, (ready.session.profileSnapshot as ProfileSnapshot.Found).profile.status)
        assertTrue(sessionReloads.isEmpty())
    }

    // -- R3: queue mutations -----------------------------------------------------------------

    @Test
    fun `lost admission acknowledgment reconciles and keeps Search blocked until explicit recovery`() = runTest {
        val api = FakeRealsApi().apply {
            enqueueResponse = backendErrorResponse(503, "UNAVAILABLE")
            homeSnapshotResponseQueue += snapshotDto(version = 4)
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = false))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.enqueueMatchmaking(location)
        advanceUntilIdle()

        val blocked = state.value as RealsRootUiState.Ready
        assertEquals(listOf("enqueueMatchmaking", "getHomeSnapshot", "getMatchmakingQueueStatus"), api.calls)
        assertEquals(HomeReconcileNeed.Queue, blocked.home.homeReconcile)
        assertNotNull(blocked.home.homeError)
        assertEquals(4L, blocked.home.homeStatusVersion)

        // Search is refused while the outcome is unknown; nothing is replayed.
        coordinator.enqueueMatchmaking(location)
        advanceUntilIdle()
        assertEquals(1, api.calls.count { it == "enqueueMatchmaking" })

        api.homeSnapshotResponseQueue += snapshotDto(version = 4)
        coordinator.refreshHomeState()
        advanceUntilIdle()

        val recovered = state.value as RealsRootUiState.Ready
        assertEquals(listOf("getHomeSnapshot", "getMatchmakingQueueStatus"), api.calls.takeLast(2))
        assertEquals(HomeReconcileNeed.None, recovered.home.homeReconcile)
        assertNull(recovered.home.homeError)
    }

    @Test
    fun `lost admission acknowledgment that committed shows the search without error`() = runTest {
        val api = FakeRealsApi().apply {
            enqueueResponse = backendErrorResponse(503, "UNAVAILABLE")
            homeSnapshotResponseQueue += snapshotDto(version = 4, home = homeDto(inQueue = true))
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = true))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))

        coordinator(api, state, this).enqueueMatchmaking(location)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(HomeReconcileNeed.None, ready.home.homeReconcile)
        assertNull(ready.home.homeError)
        assertEquals(MatchmakingSearchUiPhase.Searching, ready.home.matchmakingSearchPhase)
    }

    @Test
    fun `conflicting queue and Home samples keep the last confirmed Home`() = runTest {
        val api = FakeRealsApi().apply {
            enqueueResponse = backendErrorResponse(503, "UNAVAILABLE")
            homeSnapshotResponseQueue += snapshotDto(version = 4, home = homeDto(inQueue = false))
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = true))
        }
        val start = readyWith(version = 3)
        val state = MutableStateFlow<RealsRootUiState>(start)

        coordinator(api, state, this).enqueueMatchmaking(location)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertSame(start.home.homeState, ready.home.homeState)
        assertEquals(3L, ready.home.homeStatusVersion)
        assertEquals(HomeReconcileNeed.Queue, ready.home.homeReconcile)
        assertEquals(false, ready.home.homeLoading)
    }

    @Test
    fun `cancel during an in-flight admission waits for its outcome and then leaves`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            enqueueResponse = Response.success(TestDtos.queueStatus(inQueue = true))
            beforeEnqueueResponse = { gate.await() }
            leaveQueueResponse = Response.success(TestDtos.queueStatus(inQueue = false))
            homeSnapshotResponseQueue += snapshotDto(version = 5, home = homeDto(inQueue = false))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.enqueueMatchmaking(location)
        runCurrent()
        coordinator.cancelMatchmakingSearch()
        runCurrent()

        // The POST may already have committed: no local rollback is assumed.
        assertEquals(MatchmakingSearchUiPhase.JoiningQueue, (state.value as RealsRootUiState.Ready).home.matchmakingSearchPhase)
        assertEquals(listOf("enqueueMatchmaking"), api.calls)

        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(listOf("enqueueMatchmaking", "leaveMatchmakingQueue", "getHomeSnapshot"), api.calls)
        assertEquals(MatchmakingSearchUiPhase.Idle, ready.home.matchmakingSearchPhase)
        assertEquals(HomeReconcileNeed.None, ready.home.homeReconcile)
    }

    @Test
    fun `cancel during an admission that was definitely rejected does not leave`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            enqueueResponse = backendErrorResponse(400, "VALIDATION_ERROR")
            beforeEnqueueResponse = { gate.await() }
            homeSnapshotResponseQueue += snapshotDto(version = 3)
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.enqueueMatchmaking(location)
        runCurrent()
        coordinator.cancelMatchmakingSearch()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("enqueueMatchmaking", "getHomeSnapshot"), api.calls)
        assertEquals(MatchmakingSearchUiPhase.Idle, (state.value as RealsRootUiState.Ready).home.matchmakingSearchPhase)
    }

    @Test
    fun `lost leave acknowledgment with membership still shown keeps reconciliation required`() = runTest {
        val api = FakeRealsApi().apply {
            leaveQueueResponse = backendErrorResponse(503, "UNAVAILABLE")
            homeSnapshotResponseQueue += snapshotDto(version = 4, home = homeDto(inQueue = true))
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = true))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3, inQueue = true, phase = MatchmakingSearchUiPhase.Searching))

        coordinator(api, state, this).cancelMatchmakingSearch()
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(listOf("leaveMatchmakingQueue", "getHomeSnapshot", "getMatchmakingQueueStatus"), api.calls)
        assertEquals(HomeReconcileNeed.Queue, ready.home.homeReconcile)
        assertNotNull(ready.home.homeError)
    }

    @Test
    fun `lost leave acknowledgment that committed returns to idle without error`() = runTest {
        val api = FakeRealsApi().apply {
            leaveQueueResponse = backendErrorResponse(503, "UNAVAILABLE")
            homeSnapshotResponseQueue += snapshotDto(version = 4, home = homeDto(inQueue = false))
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = false))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3, inQueue = true, phase = MatchmakingSearchUiPhase.Searching))

        coordinator(api, state, this).cancelMatchmakingSearch()
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(HomeReconcileNeed.None, ready.home.homeReconcile)
        assertNull(ready.home.homeError)
        assertEquals(MatchmakingSearchUiPhase.Idle, ready.home.matchmakingSearchPhase)
    }

    @Test
    fun `confirmed leave verifies membership only when Home still reports it`() = runTest {
        val api = FakeRealsApi().apply {
            leaveQueueResponse = Response.success(TestDtos.queueStatus(inQueue = false))
            // Re-entry won after the DELETE: Home and queue both show membership.
            homeSnapshotResponseQueue += snapshotDto(version = 4, home = homeDto(inQueue = true))
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = true))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3, inQueue = true, phase = MatchmakingSearchUiPhase.Searching))

        coordinator(api, state, this).leaveMatchmakingQueue()
        advanceUntilIdle()

        assertEquals(listOf("leaveMatchmakingQueue", "getHomeSnapshot", "getMatchmakingQueueStatus"), api.calls)
        assertEquals(MatchmakingSearchUiPhase.Searching, (state.value as RealsRootUiState.Ready).home.matchmakingSearchPhase)
    }

    @Test
    fun `healthy admission keeps its request count`() = runTest {
        val api = FakeRealsApi().apply {
            enqueueResponse = Response.success(TestDtos.queueStatus(inQueue = true))
            homeSnapshotResponseQueue += snapshotDto(version = 4, home = homeDto(inQueue = true))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))

        coordinator(api, state, this).enqueueMatchmaking(location)
        advanceUntilIdle()

        assertEquals(listOf("enqueueMatchmaking", "getHomeSnapshot"), api.calls)
        assertEquals(MatchmakingSearchUiPhase.Searching, (state.value as RealsRootUiState.Ready).home.matchmakingSearchPhase)
    }

    // -- R1b/R2b: shared engagement gate ----------------------------------------------------

    @Test
    fun `held silent snapshot with a first chat installs onto the new surface without entering it`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 9, serverTime = T))
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(inQueue = false, withFirstChat = true))
            beforeGetHomeResponse = { gate.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3).onSurface(HomeSurface.Overview))
        val coordinator = coordinator(api, state, this)

        coordinator.pollHomeStateSilently()
        runCurrent()
        // The status read finished and the snapshot is held; the user switches to Activity.
        coordinator.showHomeSurface(HomeSurface.Pending)
        gate.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(listOf("getHomeStatus", "getHomeSnapshot"), api.calls)
        assertTrue(openedFirstChats.isEmpty())
        assertEquals(HomeSurface.Pending, ready.home.surface)
        assertEquals(9L, ready.home.homeStatusVersion)
        assertTrue(ready.home.screenModel!!.pendingActions.any { it is HomeActionItem.FirstChat })
    }

    @Test
    fun `silent snapshot with a first chat is not entered while queue reconciliation remains`() = runTest {
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 9, serverTime = T))
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(inQueue = false, withFirstChat = true))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3, reconcile = HomeReconcileNeed.Queue))

        coordinator(api, state, this).pollHomeStateSilently()
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertTrue(openedFirstChats.isEmpty())
        assertEquals(HomeReconcileNeed.Queue, ready.home.homeReconcile)
        assertEquals(9L, ready.home.homeStatusVersion)
        assertTrue(ready.home.screenModel!!.pendingActions.any { it is HomeActionItem.FirstChat })
    }

    @Test
    fun `uncertain admission whose confirmed follow-up shows a first chat keeps it on Home`() = runTest {
        val api = FakeRealsApi().apply {
            enqueueResponse = backendErrorResponse(503, "UNAVAILABLE")
            homeSnapshotResponseQueue += snapshotDto(version = 4, home = homeDto(inQueue = false, withFirstChat = true))
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = false))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))

        coordinator(api, state, this).enqueueMatchmaking(location)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(listOf("enqueueMatchmaking", "getHomeSnapshot", "getMatchmakingQueueStatus"), api.calls)
        assertTrue(openedFirstChats.isEmpty())
        assertEquals(HomeReconcileNeed.Queue, ready.home.homeReconcile)
        assertTrue(ready.home.screenModel!!.pendingActions.any { it is HomeActionItem.FirstChat })
    }

    @Test
    fun `healthy silent snapshot with a first chat still enters it`() = runTest {
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 9, serverTime = T))
            homeSnapshotResponseQueue += snapshotDto(version = 9, home = homeDto(inQueue = false, withFirstChat = true))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))

        coordinator(api, state, this).pollHomeStateSilently()
        advanceUntilIdle()

        assertEquals(listOf("getHomeStatus", "getHomeSnapshot"), api.calls)
        assertEquals(1, openedFirstChats.size)
    }

    // -- Retry presentation -----------------------------------------------------------------

    @Test
    fun `manual retry keeps the previous error visible until the read resolves`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val previous = ApiError.Network("offline")
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3).withHomeError(previous))
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        val retrying = state.value as RealsRootUiState.Ready
        assertTrue(retrying.home.homeLoading)
        assertEquals(previous, retrying.home.homeError)

        gate.complete(Unit)
        advanceUntilIdle()
        val ready = state.value as RealsRootUiState.Ready
        assertEquals(false, ready.home.homeLoading)
        assertNull(ready.home.homeError)
        assertEquals(listOf("getHomeSnapshot"), api.calls)
    }

    @Test
    fun `retry of a failed first Home load keeps its error without a screen model`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 9)
            beforeGetHomeResponse = { gate.await() }
        }
        val previous = ApiError.Network("offline")
        val failedFirstLoad = RealsRootUiState.Ready(
            session = defaultSession,
            home = HomeUiState(homeReconcile = HomeReconcileNeed.Home, homeError = previous),
        )
        val state = MutableStateFlow<RealsRootUiState>(failedFirstLoad)
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        val retrying = (state.value as RealsRootUiState.Ready).home
        assertTrue(retrying.homeLoading)
        assertNull(retrying.screenModel)
        assertEquals(previous, retrying.homeError)
        assertEquals(
            false,
            com.reals.app.ui.matchmaking.showsInitialHomeLoading(retrying.screenModel, retrying.homeLoading, retrying.homeError),
        )

        gate.complete(Unit)
        advanceUntilIdle()
        val loaded = (state.value as RealsRootUiState.Ready).home
        assertNull(loaded.homeError)
        assertNotNull(loaded.screenModel)
    }

    @Test
    fun `failed manual retry replaces the previous error`() = runTest {
        val api = FakeRealsApi().apply { homeSnapshotResponseQueue += backendErrorResponse(500, "SERVER_ERROR") }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3).withHomeError(ApiError.Network("offline")))

        coordinator(api, state, this).refreshHomeState()
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(false, ready.home.homeLoading)
        assertTrue(ready.home.homeError is ApiError.Backend)
    }

    @Test
    fun `queue recovery retry keeps the previous error until both reads agree`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeSnapshotResponseQueue += snapshotDto(version = 4)
            queueStatusResponse = Response.success(TestDtos.queueStatus(inQueue = false))
            beforeGetHomeResponse = { gate.await() }
        }
        val previous = ApiError.Network("offline")
        val state = MutableStateFlow<RealsRootUiState>(
            readyWith(version = 3, reconcile = HomeReconcileNeed.Queue).withHomeError(previous),
        )
        val coordinator = coordinator(api, state, this)

        coordinator.refreshHomeState()
        runCurrent()
        assertEquals(previous, (state.value as RealsRootUiState.Ready).home.homeError)

        gate.complete(Unit)
        advanceUntilIdle()
        val ready = state.value as RealsRootUiState.Ready
        assertNull(ready.home.homeError)
        assertEquals(HomeReconcileNeed.None, ready.home.homeReconcile)
    }

    // -- Helpers ------------------------------------------------------------------------------

    private fun RealsRootUiState.Ready.withHomeError(error: ApiError) = copy(home = home.copy(homeError = error))

    private val location = SearchLocationInput(latitude = -34.6, longitude = -58.4, accuracyMeters = 50)

    private fun homeDto(inQueue: Boolean, withFirstChat: Boolean = false): HomeResponseDto {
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
        home: HomeResponseDto = homeDto(inQueue = false),
        owner: HomeSnapshotProfileResponseDto? = HomeSnapshotProfileResponseDto(
            id = "profile-1",
            userId = "user-1",
            status = home.profileStatus ?: "ACTIVE",
        ),
    ): Response<HomeSnapshotResponseDto> = Response.success(
        HomeSnapshotResponseDto(
            home = home,
            profile = owner,
            statusBefore = TestDtos.homeStatus(version = version, serverTime = T),
            nextRefreshAt = null,
            reconciled = reconciled,
        ),
    )

    private fun readyWith(
        version: Long,
        inQueue: Boolean = false,
        phase: MatchmakingSearchUiPhase = MatchmakingSearchUiPhase.Idle,
        reconcile: HomeReconcileNeed = HomeReconcileNeed.None,
        session: ProvisionedSession = defaultSession,
    ): RealsRootUiState.Ready {
        val home = homeDto(inQueue = inQueue).toDomain()
        return RealsRootUiState.Ready(
            session = session,
            home = HomeUiState(
                homeState = home,
                homeStatusVersion = version,
                homeReconcile = reconcile,
                screenModel = HomeUiMapper().toScreenModel(
                    home = home,
                    localHidden = LocalHiddenInteractions(emptySet(), emptySet()),
                    localMatchmakingBlockedReason = null,
                ),
                matchmakingSearchPhase = phase,
            ),
        )
    }

    private val defaultSession = TestDomain.session()

    /** Same user, new authentication session (sign-in again). */
    private val replacementSession = TestDomain.session().copy(authenticationSessionId = "replacement-auth-session")

    private fun RealsRootUiState.Ready.onSurface(surface: HomeSurface) = copy(home = home.copy(surface = surface))

    private fun coordinator(
        api: FakeRealsApi,
        state: MutableStateFlow<RealsRootUiState>,
        scope: CoroutineScope,
        isSessionCurrent: (ProvisionedSession) -> Boolean = { true },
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
            onReloadActiveSession = { user -> sessionReloads += user.id },
            isSessionCurrent = isSessionCurrent,
        )
    }

    private companion object {
        const val T = "2026-12-19T12:00:00Z"
        const val T_PLUS_30 = "2026-12-19T12:00:30Z"
    }
}
