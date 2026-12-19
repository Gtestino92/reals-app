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
