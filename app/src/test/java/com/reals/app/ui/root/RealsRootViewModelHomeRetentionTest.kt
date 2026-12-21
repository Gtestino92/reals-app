package com.reals.app.ui.root

import android.content.ContextWrapper
import com.reals.app.data.mapper.toDomain
import com.reals.app.data.repository.FirebaseAuthRepository
import com.reals.app.notifications.PushNotificationContract.TYPE_MATCH_FOUND
import com.reals.app.notifications.PushNotificationContract.TYPE_SECOND_CHAT_STARTED
import com.reals.app.testutil.FakeRealsApi
import com.reals.app.testutil.TestDomain
import com.reals.app.testutil.TestDtos
import com.reals.app.testutil.backendErrorResponse
import com.reals.app.ui.matchmaking.HomeUiMapper
import com.reals.app.ui.matchmaking.LocalHiddenInteractions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response

/**
 * Retained Home through the root ViewModel: capture on every engagement entry, return
 * without the skeleton, notification paths, invalidation and measured request counts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RealsRootViewModelHomeRetentionTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `return from first chat shows the retained Home and reads only the snapshot`() = runTest(dispatcher) {
        assertRetainedReturn(
            open = { api, viewModel ->
                api.beforeGetMatchResponse = { CompletableDeferred<Unit>().await() }
                api.beforeGetFirstChatForMatchResponse = { CompletableDeferred<Unit>().await() }
                viewModel.openFirstChat("match-1", "chat-1")
                RealsRootUiState.FirstChat::class.java
            },
            close = RealsRootViewModel::closeFirstChat,
        )
    }

    @Test
    fun `return from second chat shows the retained Home and reads only the snapshot`() = runTest(dispatcher) {
        assertRetainedReturn(
            open = { api, viewModel ->
                api.beforeGetSecondChatStatusResponse = { CompletableDeferred<Unit>().await() }
                viewModel.openSecondChat("connection-2", "match-4", "Second")
                RealsRootUiState.SecondChat::class.java
            },
            close = RealsRootViewModel::closeSecondChat,
        )
    }

    @Test
    fun `return from scheduling shows the retained Home and reads only the snapshot`() = runTest(dispatcher) {
        assertRetainedReturn(
            open = { api, viewModel ->
                api.beforeGetConnectionNegotiationResponse = { CompletableDeferred<Unit>().await() }
                api.beforeGetConnectionSchedulingAvailabilityResponse = { CompletableDeferred<Unit>().await() }
                viewModel.openScheduling("connection-1", "match-3", "Scheduling")
                RealsRootUiState.Scheduling::class.java
            },
            close = RealsRootViewModel::closeScheduling,
        )
    }

    @Test
    fun `return from visual approval shows the retained Home and reads only the snapshot`() = runTest(dispatcher) {
        assertRetainedReturn(
            open = { api, viewModel ->
                api.matchResponse = Response.success(TestDtos.match("VISUAL_PHASE"))
                api.beforeGetMatchResponse = { CompletableDeferred<Unit>().await() }
                viewModel.openVisualApproval("match-2")
                RealsRootUiState.VisualApproval::class.java
            },
            close = RealsRootViewModel::closeVisualApproval,
        )
    }

    @Test
    fun `without retention the return shows the skeleton and reloads the affinity summary`() = runTest(dispatcher) {
        // Baseline for the measured counts: nothing was retained (the state was set directly).
        val api = homeApi()
        val viewModel = viewModel(api)
        viewModel.setState(firstChat())

        val homeGate = CompletableDeferred<Unit>()
        api.beforeGetHomeResponse = { homeGate.await() }
        viewModel.closeFirstChat()
        runCurrent()
        val loading = viewModel.uiState.value as RealsRootUiState.Ready
        assertNull(loading.home.homeState)
        homeGate.complete(Unit)
        advanceUntilIdle()
        viewModel.loadAffinityHomeSummaryIfNeeded()
        advanceUntilIdle()

        assertEquals(
            listOf("getHomeSnapshot", "getAffinityQuestionCatalog", "getMyAffinityAnswers"),
            api.calls.filter { it.startsWith("getHome") || it.contains("Affinity") },
        )
    }

    @Test
    fun `external notification from an engagement returns to the retained Home`() = runTest(dispatcher) {
        val api = homeApi()
        val viewModel = viewModel(api)
        val ready = retainedReady()
        viewModel.setState(ready)
        api.beforeGetSecondChatStatusResponse = { CompletableDeferred<Unit>().await() }
        viewModel.openSecondChat("connection-2", "match-4", "Second")
        runCurrent()
        assertTrue(viewModel.uiState.value is RealsRootUiState.SecondChat)

        val homeGate = CompletableDeferred<Unit>()
        val mark = api.calls.size
        api.beforeGetHomeResponse = { homeGate.await() }
        viewModel.handleExternalNotificationOpened(TYPE_MATCH_FOUND)
        runCurrent()

        val loading = viewModel.uiState.value as RealsRootUiState.Ready
        assertSame(ready.home.homeState, loading.home.homeState)
        assertTrue(loading.home.homeLoading)
        homeGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("getHomeSnapshot"), api.calls.drop(mark).filter { it.startsWith("getHome") })
    }

    @Test
    fun `second chat started from Ready keeps the current Home visible during its read`() = runTest(dispatcher) {
        val api = homeApi()
        val viewModel = viewModel(api)
        val ready = retainedReady()
        viewModel.setState(ready)

        val homeGate = CompletableDeferred<Unit>()
        api.beforeGetHomeResponse = { homeGate.await() }
        viewModel.handleExternalNotificationOpened(TYPE_SECOND_CHAT_STARTED)
        runCurrent()

        val loading = viewModel.uiState.value as RealsRootUiState.Ready
        assertSame(ready.home.homeState, loading.home.homeState)
        assertTrue(loading.home.homeLoading)
        assertEquals(ready.affinityHomeSummary, loading.affinityHomeSummary)
        homeGate.complete(Unit)
        advanceUntilIdle()
        viewModel.loadAffinityHomeSummaryIfNeeded()
        advanceUntilIdle()
        assertEquals(listOf("getHomeSnapshot"), api.calls.filter { it.startsWith("getHome") || it.contains("Affinity") })
    }

    @Test
    fun `sign-out drops the retained Home`() = runTest(dispatcher) {
        val api = homeApi()
        val viewModel = viewModel(api)
        viewModel.setState(retainedReady())
        api.beforeGetSecondChatStatusResponse = { CompletableDeferred<Unit>().await() }
        viewModel.openSecondChat("connection-2", "match-4", "Second")
        runCurrent()

        viewModel.signOut()
        advanceUntilIdle()
        // A later return for the same owner (for example, a stale screen) finds nothing retained.
        viewModel.setState(firstChat())
        val homeGate = CompletableDeferred<Unit>()
        api.beforeGetHomeResponse = { homeGate.await() }
        viewModel.closeFirstChat()
        runCurrent()

        assertNull((viewModel.uiState.value as RealsRootUiState.Ready).home.homeState)
        homeGate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `a terminal restriction drops the retained Home`() = runTest(dispatcher) {
        val api = homeApi()
        val viewModel = viewModel(api)
        viewModel.setState(retainedReady())
        api.beforeGetSecondChatStatusResponse = { CompletableDeferred<Unit>().await() }
        viewModel.openSecondChat("connection-2", "match-4", "Second")
        runCurrent()

        viewModel.setState(RealsRootUiState.AccountSuspended(suspension = AccountSuspension.Temporary(null)))
        runCurrent()
        viewModel.setState(firstChat())
        val homeGate = CompletableDeferred<Unit>()
        api.beforeGetHomeResponse = { homeGate.await() }
        viewModel.closeFirstChat()
        runCurrent()

        assertNull((viewModel.uiState.value as RealsRootUiState.Ready).home.homeState)
        homeGate.complete(Unit)
        advanceUntilIdle()
    }

    // -- Helpers -------------------------------------------------------------------------------

    private suspend fun TestScope.assertRetainedReturn(
        open: (FakeRealsApi, RealsRootViewModel) -> Class<out RealsRootUiState>,
        close: RealsRootViewModel.() -> Unit,
    ) {
        val api = homeApi()
        val viewModel = viewModel(api)
        val ready = retainedReady()
        viewModel.setState(ready)

        val engagement = open(api, viewModel)
        runCurrent()
        assertTrue(engagement.isInstance(viewModel.uiState.value))

        val homeGate = CompletableDeferred<Unit>()
        val mark = api.calls.size
        api.beforeGetHomeResponse = { homeGate.await() }
        viewModel.close()
        runCurrent()

        // No skeleton: the retained Home is shown with actions disabled until the read.
        val loading = viewModel.uiState.value as RealsRootUiState.Ready
        assertSame(ready.home.homeState, loading.home.homeState)
        assertEquals(ready.home.homeStatusVersion, loading.home.homeStatusVersion)
        assertTrue(loading.home.homeLoading)
        assertEquals(ready.affinityHomeSummary, loading.affinityHomeSummary)

        homeGate.complete(Unit)
        advanceUntilIdle()
        // The Home screen asks for the affinity summary on each entry; the retained one answers.
        viewModel.loadAffinityHomeSummaryIfNeeded()
        advanceUntilIdle()

        val confirmed = viewModel.uiState.value as RealsRootUiState.Ready
        assertFalse(confirmed.home.homeLoading)
        assertEquals(7L, confirmed.home.homeStatusVersion)
        assertEquals(listOf("getHomeSnapshot"), api.calls.drop(mark).filter { it.startsWith("getHome") || it.contains("Affinity") })
    }

    @Test
    fun `an unconfirmed Home rejects every Home-origin engagement entry`() = runTest(dispatcher) {
        val confirmed = retainedReady()
        for (unconfirmed in listOf(
            confirmed.copy(home = confirmed.home.copy(homeLoading = true)),
            confirmed.copy(home = confirmed.home.copy(homeReconcile = HomeReconcileNeed.Home)),
            confirmed.copy(home = confirmed.home.copy(homeReconcile = HomeReconcileNeed.Queue)),
        )) {
            val api = homeApi()
            val viewModel = viewModel(api)
            viewModel.setState(unconfirmed)

            openEveryEngagement(viewModel)
            advanceUntilIdle()

            assertSame(unconfirmed, viewModel.uiState.value)
            assertTrue(api.calls.isEmpty())
        }
    }

    @Test
    fun `a failed or unsettled return keeps cached engagement entries display-only`() = runTest(dispatcher) {
        for (failure in listOf("failed", "unsettled")) {
            val api = homeApi()
            val viewModel = viewModel(api)
            viewModel.setState(retainedReady())
            api.beforeGetFirstChatForMatchResponse = { CompletableDeferred<Unit>().await() }
            api.beforeGetMatchResponse = { CompletableDeferred<Unit>().await() }
            viewModel.openFirstChat("match-1", "chat-1")
            runCurrent()
            if (failure == "failed") {
                api.homeResponse = backendErrorResponse(500, "SERVER_ERROR")
            } else {
                api.homeSnapshotReconciled = false
            }
            viewModel.closeFirstChat()
            advanceUntilIdle()

            val returned = viewModel.uiState.value as RealsRootUiState.Ready
            assertEquals(HomeReconcileNeed.Home, returned.home.homeReconcile)
            assertTrue(returned.home.homeError != null)
            val mark = api.calls.size
            openEveryEngagement(viewModel)
            advanceUntilIdle()
            assertSame(returned, viewModel.uiState.value)
            assertEquals(mark, api.calls.size)
        }
    }

    @Test
    fun `a confirmed Home keeps engagement entries enabled`() = runTest(dispatcher) {
        val api = homeApi()
        val viewModel = viewModel(api)
        viewModel.setState(retainedReady())
        api.beforeGetSecondChatStatusResponse = { CompletableDeferred<Unit>().await() }

        viewModel.openSecondChat("connection-2", "match-4", "Second")
        runCurrent()

        assertTrue(viewModel.uiState.value is RealsRootUiState.SecondChat)
    }

    private fun openEveryEngagement(viewModel: RealsRootViewModel) {
        viewModel.openFirstChat("match-1", "chat-1")
        viewModel.openSecondChat("connection-2", "match-4", "Second")
        viewModel.openVisualApproval("match-2")
        viewModel.openScheduling("connection-1", "match-3", "Scheduling")
        viewModel.openConnectionPartnerProfile("match-3")
        viewModel.dismissSecondChatFromHome("connection-2")
    }

    private fun homeApi() = FakeRealsApi().apply {
        homeResponse = Response.success(TestDtos.homeWithoutPendingEngagements())
        homeStatusResponse = Response.success(TestDtos.homeStatus(version = 7))
        affinityQuestionCatalogResponse = Response.success(TestDtos.affinityQuestionCatalog())
        affinityAnswersResponse = Response.success(TestDtos.affinityAnswers())
    }

    private fun retainedReady(): RealsRootUiState.Ready {
        val home = TestDtos.home().toDomain()
        return RealsRootUiState.Ready(
            session = TestDomain.session(),
            home = HomeUiState(
                homeState = home,
                homeStatusVersion = 3,
                screenModel = HomeUiMapper().toScreenModel(
                    home = home,
                    localHidden = LocalHiddenInteractions(emptySet(), emptySet()),
                    localMatchmakingBlockedReason = null,
                ),
            ),
            affinityHomeSummary = AffinityHomeSummaryUiState(
                profileId = (TestDomain.session().profileSnapshot as com.reals.app.domain.model.ProfileSnapshot.Found).profile.id,
                catalog = TestDtos.affinityQuestionCatalog().toDomain(),
                answers = emptyList(),
                loadAttempted = true,
            ),
        )
    }

    private fun firstChat() = RealsRootUiState.FirstChat(session = TestDomain.session(), matchId = "match-1")

    private fun viewModel(api: FakeRealsApi): RealsRootViewModel =
        RealsRootViewModel(
            rootViewModelTestDependencies(api = api, authRepositoryOverride = LiveSessionAuthRepository()),
            autoRefreshSession = false,
        )

    private fun RealsRootViewModel.setState(state: RealsRootUiState) {
        val field = RealsRootViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field.get(this) as MutableStateFlow<RealsRootUiState>
        stateFlow.value = state
    }

    /** The test session's authentication is the live one, so the retained Home is usable. */
    private class LiveSessionAuthRepository : FirebaseAuthRepository(ContextWrapper(null)) {
        override fun isConfigured(): Boolean = true

        override fun authenticationSessionId(): String = TestDomain.session().authenticationSessionId

        override fun hasSignedInUser(): Boolean = true

        override fun currentUserEmail(): String = "user@example.com"

        override fun signOut() = Unit
    }
}
