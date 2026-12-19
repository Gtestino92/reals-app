package com.reals.app.ui.root

import com.reals.app.data.dto.HomeMatchmakingResponseDto
import com.reals.app.data.dto.HomeSnapshotResponseDto
import com.reals.app.data.mapper.toDomain
import com.reals.app.data.repository.ChatRepository
import com.reals.app.data.repository.MatchmakingRepository
import com.reals.app.data.repository.MeRepository
import com.reals.app.di.HomeFeatureDependencies
import com.reals.app.domain.model.SearchLocationInput
import com.reals.app.domain.usecase.DismissSecondChatForConnectionUseCase
import com.reals.app.domain.usecase.EnqueueMatchmakingUseCase
import com.reals.app.domain.usecase.GetQueueStatusUseCase
import com.reals.app.domain.usecase.GetHomePendingUseCase
import com.reals.app.domain.usecase.GetHomeSnapshotUseCase
import com.reals.app.domain.usecase.GetHomeStatusUseCase
import com.reals.app.domain.usecase.LeaveQueueUseCase
import com.reals.app.testutil.FakeAuthTokenProvider
import com.reals.app.testutil.FakeRealsApi
import com.reals.app.testutil.TestDomain
import com.reals.app.testutil.TestDtos
import com.reals.app.testutil.testApiExecutor
import com.reals.app.testutil.testJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

/** Home snapshot adoption and status-first revalidation (ANDROID-RUNTIME-PARITY-01 C). */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeCoordinatorSnapshotTest {
    @Test
    fun `foreground load installs the baseline version so an unchanged status needs no full read`() = runTest {
        val api = FakeRealsApi().apply {
            homeResponse = Response.success(emptyHomeDto())
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 7, serverTime = T))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 3))
        val coordinator = coordinator(api, state, this)

        coordinator.loadHomeForReady(state.value as RealsRootUiState.Ready, publishLoadingState = false)
        assertEquals(7L, (state.value as RealsRootUiState.Ready).home.homeStatusVersion)

        coordinator.pollHomeStateSilently()
        advanceUntilIdle()

        assertEquals(listOf("getHomeSnapshot", "getHomeStatus"), api.calls)
    }

    @Test
    fun `queue admission reconciliation is followed by status-only polling`() = runTest {
        val api = FakeRealsApi().apply {
            queueResponse = Response.success(TestDtos.queueStatus(inQueue = true))
            homeResponse = Response.success(
                emptyHomeDto().copy(matchmaking = HomeMatchmakingResponseDto(inQueue = true, canSearch = false, blockedReason = null)),
            )
            // The admission bumped the Home version from 1 to 2 before the snapshot sampled it.
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 2, serverTime = T))
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 1))
        val coordinator = coordinator(api, state, this)

        coordinator.enqueueMatchmaking(SearchLocationInput(latitude = -34.6, longitude = -58.4, accuracyMeters = 50))
        advanceUntilIdle()
        coordinator.pollHomeStateSilently()
        advanceUntilIdle()

        assertEquals(1, api.calls.count { it == "getHomeSnapshot" })
        assertEquals(1, api.calls.count { it == "getHomeStatus" })
        assertEquals(MatchmakingSearchUiPhase.Searching, (state.value as RealsRootUiState.Ready).home.matchmakingSearchPhase)
    }

    @Test
    fun `unreconciled snapshot is replaced by one follow-up read before installation`() = runTest {
        val api = FakeRealsApi()
        api.homeSnapshotResponseQueue += snapshotDto(version = 4, reconciled = false)
        api.homeSnapshotResponseQueue += snapshotDto(version = 5, reconciled = true)
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = null))
        val coordinator = coordinator(api, state, this)

        coordinator.loadHomeForReady(state.value as RealsRootUiState.Ready, publishLoadingState = false)

        assertEquals(listOf("getHomeSnapshot", "getHomeSnapshot"), api.calls)
        assertEquals(5L, (state.value as RealsRootUiState.Ready).home.homeStatusVersion)
    }

    @Test
    fun `remembered boundary triggers a full read even after another device consumed the marker`() = runTest {
        val api = FakeRealsApi()
        api.homeSnapshotResponseQueue += snapshotDto(version = 7, nextRefreshAt = T_PLUS_60)
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = null))
        val coordinator = coordinator(api, state, this)
        coordinator.loadHomeForReady(state.value as RealsRootUiState.Ready, publishLoadingState = false)
        assertEquals(T_PLUS_60, (state.value as RealsRootUiState.Ready).home.homeRefreshBoundary)

        api.homeStatusResponse = Response.success(TestDtos.homeStatus(version = 7, nextRefreshAt = null, serverTime = T_PLUS_59))
        coordinator.pollHomeStateSilently()
        advanceUntilIdle()
        assertEquals(1, api.calls.count { it == "getHomeSnapshot" })

        api.homeStatusResponse = Response.success(TestDtos.homeStatus(version = 7, nextRefreshAt = null, serverTime = T_PLUS_60))
        coordinator.pollHomeStateSilently()
        advanceUntilIdle()
        assertEquals(2, api.calls.count { it == "getHomeSnapshot" })
    }

    @Test
    fun `silent result is not installed once a queue mutation owns Home`() = runTest {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 2, serverTime = T))
            beforeGetHomeResponse = { release.await() }
        }
        val initial = readyWith(version = 1)
        val state = MutableStateFlow<RealsRootUiState>(initial)
        val coordinator = coordinator(api, state, this)

        coordinator.pollHomeStateSilently()
        runCurrent()
        val mutating = initial.copy(home = initial.home.copy(homeLoading = true))
        state.value = mutating
        release.complete(Unit)
        advanceUntilIdle()

        assertSame(mutating, state.value)
    }

    @Test
    fun `silent result is not installed after navigation away from Home`() = runTest {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 2, serverTime = T))
            beforeGetHomeResponse = { release.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 1))
        val coordinator = coordinator(api, state, this)

        coordinator.pollHomeStateSilently()
        runCurrent()
        state.value = RealsRootUiState.Checking
        release.complete(Unit)
        advanceUntilIdle()

        assertSame(RealsRootUiState.Checking, state.value)
    }

    @Test
    fun `silent result installs over the current Home preserving its surface`() = runTest {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 2, serverTime = T))
            beforeGetHomeResponse = { release.await() }
        }
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 1))
        val coordinator = coordinator(api, state, this)

        coordinator.pollHomeStateSilently()
        runCurrent()
        coordinator.showHomeSurface(HomeSurface.Pending)
        release.complete(Unit)
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(HomeSurface.Pending, ready.home.surface)
        assertEquals(2L, ready.home.homeStatusVersion)
    }

    @Test
    fun `local notice is retired when the Home surface changes but errors stay`() = runTest {
        val error = com.reals.app.core.network.ApiError.Network("offline")
        val initial = readyWith(version = 1).let {
            it.copy(home = it.home.copy(homeMessage = "Eliminamos este segundo chat de tu Home.", homeError = error))
        }
        val state = MutableStateFlow<RealsRootUiState>(initial)
        val coordinator = coordinator(FakeRealsApi(), state, this)

        coordinator.showHomeSurface(HomeSurface.Overview)
        assertEquals("Eliminamos este segundo chat de tu Home.", (state.value as RealsRootUiState.Ready).home.homeMessage)
        coordinator.showHomeSurface(HomeSurface.Pending)

        val ready = state.value as RealsRootUiState.Ready
        assertNull(ready.home.homeMessage)
        assertSame(error, ready.home.homeError)
    }

    @Test
    fun `silent poll does not run while location resolution owns the queue lane`() = runTest {
        val api = FakeRealsApi()
        val state = MutableStateFlow<RealsRootUiState>(readyWith(version = 1))
        val coordinator = coordinator(api, state, this)
        coordinator.beginMatchmakingLocationResolution()

        coordinator.pollHomeStateSilently()
        advanceUntilIdle()

        assertTrue(api.calls.isEmpty())
        assertEquals(
            MatchmakingSearchUiPhase.ResolvingLocation,
            (state.value as RealsRootUiState.Ready).home.matchmakingSearchPhase,
        )
    }

    @Test
    fun `profile management return reuses the retained Home after one unchanged status read`() = runTest {
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 7, serverTime = T))
        }
        val start = readyWith(version = 7).copy(editingActiveProfile = true)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.closeProfileManagementWithHomeReload(start)
        runCurrent()
        // Search stays disabled while the return is verified; retained content stays visible.
        advanceUntilIdle()

        val ready = state.value as RealsRootUiState.Ready
        assertEquals(listOf("getHomeStatus"), api.calls)
        assertEquals(false, ready.editingActiveProfile)
        assertEquals(false, ready.home.homeLoading)
        assertSame(start.home.homeState, ready.home.homeState)
        assertEquals(7L, ready.home.homeStatusVersion)
    }

    @Test
    fun `profile management return keeps Search disabled until the status read completes`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 7, serverTime = T))
            beforeGetHomeStatusResponse = { gate.await() }
        }
        val start = readyWith(version = 7).copy(editingActiveProfile = true)
        val state = MutableStateFlow<RealsRootUiState>(start)
        val coordinator = coordinator(api, state, this)

        coordinator.closeProfileManagementWithHomeReload(start)
        runCurrent()
        val pending = state.value as RealsRootUiState.Ready
        assertTrue(pending.home.homeLoading)
        assertSame(start.home.screenModel, pending.home.screenModel)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(false, (state.value as RealsRootUiState.Ready).home.homeLoading)
    }

    @Test
    fun `profile management return reads the full Home when the status is not provably current`() = runTest {
        val cases = listOf(
            TestDtos.homeStatus(version = 8, serverTime = T),
            TestDtos.homeStatus(version = 7, dirty = true, serverTime = T),
            TestDtos.homeStatus(version = 7, nextRefreshAt = T, serverTime = T),
        )
        for (status in cases) {
            val api = FakeRealsApi().apply {
                homeStatusResponse = Response.success(status)
                homeResponse = Response.success(emptyHomeDto())
            }
            val start = readyWith(version = 7).copy(editingActiveProfile = true)
            val state = MutableStateFlow<RealsRootUiState>(start)
            val coordinator = coordinator(api, state, this)

            coordinator.closeProfileManagementWithHomeReload(start)
            advanceUntilIdle()

            assertEquals(status.toString(), listOf("getHomeStatus", "getHomeSnapshot"), api.calls)
            assertEquals(false, (state.value as RealsRootUiState.Ready).editingActiveProfile)
        }
    }

    @Test
    fun `profile management return reads the full Home after a remembered boundary or failed status`() = runTest {
        val boundaryApi = FakeRealsApi().apply {
            homeStatusResponse = Response.success(TestDtos.homeStatus(version = 7, serverTime = T_PLUS_60))
            homeResponse = Response.success(emptyHomeDto())
        }
        val start = readyWith(version = 7).let {
            it.copy(editingActiveProfile = true, home = it.home.copy(homeRefreshBoundary = T_PLUS_60))
        }
        val boundaryState = MutableStateFlow<RealsRootUiState>(start)
        coordinator(boundaryApi, boundaryState, this).closeProfileManagementWithHomeReload(start)
        advanceUntilIdle()
        assertEquals(listOf("getHomeStatus", "getHomeSnapshot"), boundaryApi.calls)

        val failedApi = FakeRealsApi().apply {
            homeStatusResponse = com.reals.app.testutil.backendErrorResponse(500, "SERVER_ERROR", "failed")
            homeResponse = Response.success(emptyHomeDto())
        }
        val failedStart = readyWith(version = 7).copy(editingActiveProfile = true)
        val failedState = MutableStateFlow<RealsRootUiState>(failedStart)
        coordinator(failedApi, failedState, this).closeProfileManagementWithHomeReload(failedStart)
        advanceUntilIdle()
        assertEquals(listOf("getHomeStatus", "getHomeSnapshot"), failedApi.calls)
        assertEquals(false, (failedState.value as RealsRootUiState.Ready).editingActiveProfile)
    }

    @Test
    fun `profile management return skips reuse for pending actions or a failed profile write`() = runTest {
        val withPendingAction = readyWith(version = 7).let {
            val home = it.home.homeState!!.copy(pendingActions = TestDtos.home().toDomain().pendingActions)
            it.copy(editingActiveProfile = true, home = it.home.copy(homeState = home))
        }
        val withFailedWrite = readyWith(version = 7).copy(
            editingActiveProfile = true,
            profileOp = ProfileManagementState(
                profileUpdateError = com.reals.app.core.network.ApiError.Network("offline"),
            ),
        )
        for (start in listOf(withPendingAction, withFailedWrite)) {
            val api = FakeRealsApi().apply {
                homeStatusResponse = Response.success(TestDtos.homeStatus(version = 7, serverTime = T))
                homeResponse = Response.success(emptyHomeDto())
            }
            val state = MutableStateFlow<RealsRootUiState>(start)
            coordinator(api, state, this).closeProfileManagementWithHomeReload(start)
            advanceUntilIdle()

            assertEquals(listOf("getHomeSnapshot"), api.calls)
        }
    }

    private fun emptyHomeDto() = TestDtos.home().copy(
        pendingActions = emptyList(),
        nextSteps = emptyList(),
        passiveNotices = emptyList(),
    )

    private fun snapshotDto(
        version: Long,
        reconciled: Boolean = true,
        nextRefreshAt: String? = null,
    ): Response<HomeSnapshotResponseDto> = Response.success(
        HomeSnapshotResponseDto(
            home = emptyHomeDto(),
            profile = com.reals.app.data.dto.HomeSnapshotProfileResponseDto(id = "profile-1", userId = "user-1", status = "ACTIVE"),
            statusBefore = TestDtos.homeStatus(version = version, serverTime = T),
            nextRefreshAt = nextRefreshAt,
            reconciled = reconciled,
        ),
    )

    private fun readyWith(version: Long?): RealsRootUiState.Ready {
        val home = emptyHomeDto().toDomain()
        return RealsRootUiState.Ready(
            session = TestDomain.session(),
            home = HomeUiState(
                homeState = home,
                homeStatusVersion = version,
                screenModel = com.reals.app.ui.matchmaking.HomeUiMapper().toScreenModel(
                    home = home,
                    localHidden = com.reals.app.ui.matchmaking.LocalHiddenInteractions(
                        hiddenFirstChatMatchIds = emptySet(),
                        hiddenVisualMatchIds = emptySet(),
                    ),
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
            onOpenFirstChat = { _, _, _ -> },
            onOpenSecondChat = { _, _, _, _ -> },
            onReloadActiveSession = { _ -> },
        )
    }

    private companion object {
        const val T = "2026-12-19T12:00:00Z"
        const val T_PLUS_59 = "2026-12-19T12:00:59Z"
        const val T_PLUS_60 = "2026-12-19T12:01:00Z"
    }
}
