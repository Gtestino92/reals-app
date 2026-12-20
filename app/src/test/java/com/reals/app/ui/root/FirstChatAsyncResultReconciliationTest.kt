package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.core.network.BackendErrorCode
import com.reals.app.core.network.ErrorContext
import com.reals.app.core.network.backendErrorCode
import com.reals.app.core.network.toUserMessage
import com.reals.app.core.time.ServerClockSnapshot
import com.reals.app.data.dto.MatchResponseDto
import com.reals.app.data.mapper.toDomain
import com.reals.app.data.preferences.InMemoryFirstChatUnansweredSuggestionDismissalStore
import com.reals.app.domain.model.ChatContinueDecision
import com.reals.app.domain.model.ChatDecisionState
import com.reals.app.domain.model.ChatExitRequestStatus
import com.reals.app.domain.model.isFirstChatDecisionOnly
import com.reals.app.testutil.FakeRealsApi
import com.reals.app.testutil.TestDomain
import com.reals.app.testutil.TestDtos
import com.reals.app.testutil.backendErrorResponse
import com.reals.app.ui.chat.firstChatUnansweredSuggestionState
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class FirstChatAsyncResultReconciliationTest {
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
    fun `older silent refresh cannot erase newer approval participation error`() = runTest(dispatcher) {
        val refreshGate = CompletableDeferred<Unit>()
        val refreshStarted = CompletableDeferred<Unit>()
        val decisionGate = CompletableDeferred<Unit>()
        val decisionStarted = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            chatResponse = Response.success(chatDto(serverTime = S2, lastMessageAt = S2))
            chatMessagesResponse = Response.success(TestDtos.chatMessagesArrayPayload(emptyList()))
            exitRequestsResponse = Response.success(emptyList())
            beforeGetFirstChatForMatchResponse = {
                refreshStarted.complete(Unit)
                withContext(NonCancellable) {
                    refreshGate.await()
                }
            }
            matchResponse = approvalParticipationRequiredResponse()
            beforeSubmitChatDecisionResponse = {
                decisionStarted.complete(Unit)
                decisionGate.await()
            }
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(serverTime = S1, lastMessageAt = S1))

        viewModel.refreshFirstChat(silent = true)
        runCurrent()
        refreshStarted.await()

        viewModel.submitFirstChatDecision(ChatContinueDecision.Approved)
        runCurrent()
        decisionStarted.await()

        decisionGate.complete(Unit)
        runCurrent()

        val actionState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertFalse(actionState.actionLoading)
        assertApprovalParticipationRequired(actionState.error)

        refreshGate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertFalse(finalState.actionLoading)
        assertApprovalParticipationRequired(finalState.error)
        assertEquals(null, finalState.message)
        assertFalse(api.calls.contains("getMatch"))
    }

    @Test
    fun `older silent refresh cannot restore stale prior feedback after newer approval error`() = runTest(dispatcher) {
        val refreshGate = CompletableDeferred<Unit>()
        val refreshStarted = CompletableDeferred<Unit>()
        val decisionGate = CompletableDeferred<Unit>()
        val decisionStarted = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            chatResponse = Response.success(chatDto(serverTime = S2, lastMessageAt = S2))
            chatMessagesResponse = Response.success(TestDtos.chatMessagesArrayPayload(emptyList()))
            exitRequestsResponse = Response.success(emptyList())
            beforeGetFirstChatForMatchResponse = {
                refreshStarted.complete(Unit)
                withContext(NonCancellable) {
                    refreshGate.await()
                }
            }
            matchResponse = approvalParticipationRequiredResponse()
            beforeSubmitChatDecisionResponse = {
                decisionStarted.complete(Unit)
                decisionGate.await()
            }
        }
        val viewModel = viewModel(api)
        viewModel.setState(
            firstChatState(serverTime = S1, lastMessageAt = S1).copy(
                error = ApiError.Unexpected("old feedback"),
                message = "Mensaje viejo",
            )
        )

        viewModel.refreshFirstChat(silent = true)
        runCurrent()
        refreshStarted.await()

        viewModel.submitFirstChatDecision(ChatContinueDecision.Approved)
        runCurrent()
        decisionStarted.await()

        val pendingState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(pendingState.actionLoading)
        assertEquals(null, pendingState.error)
        assertEquals(null, pendingState.message)

        decisionGate.complete(Unit)
        runCurrent()

        val actionState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertFalse(actionState.actionLoading)
        assertApprovalParticipationRequired(actionState.error)
        assertEquals(null, actionState.message)

        refreshGate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertFalse(finalState.actionLoading)
        assertApprovalParticipationRequired(finalState.error)
        assertEquals(null, finalState.message)
        assertFalse(api.calls.contains("getMatch"))
    }

    @Test
    fun `silent refresh preserves current feedback when no newer action occurred`() = runTest(dispatcher) {
        val currentError = ApiError.Unexpected("current feedback")
        val currentMessage = "Mensaje actual"
        val api = FakeRealsApi().apply {
            chatResponse = Response.success(chatDto(serverTime = S2, lastMessageAt = S2))
            chatMessagesResponse = Response.success(TestDtos.chatMessagesArrayPayload(emptyList()))
            exitRequestsResponse = Response.success(emptyList())
        }
        val viewModel = viewModel(api)
        viewModel.setState(
            firstChatState(serverTime = S1, lastMessageAt = S1).copy(
                error = currentError,
                message = currentMessage,
            )
        )

        viewModel.refreshFirstChat(silent = true)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(currentError, finalState.error)
        assertEquals(currentMessage, finalState.message)
        assertEquals(S2, finalState.chat?.lastMessageAt)
    }

    @Test
    fun `explicit approval action can replace previous feedback`() = runTest(dispatcher) {
        val decisionGate = CompletableDeferred<Unit>()
        val decisionStarted = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            matchResponse = approvalParticipationRequiredResponse()
            beforeSubmitChatDecisionResponse = {
                decisionStarted.complete(Unit)
                decisionGate.await()
            }
        }
        val viewModel = viewModel(api)
        viewModel.setState(
            firstChatState(serverTime = S1, lastMessageAt = S1).copy(
                error = ApiError.Unexpected("old feedback"),
                message = "Mensaje viejo",
            )
        )

        viewModel.submitFirstChatDecision(ChatContinueDecision.Approved)
        runCurrent()
        decisionStarted.await()

        val pendingState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(pendingState.actionLoading)
        assertEquals(null, pendingState.error)
        assertEquals(null, pendingState.message)

        decisionGate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertFalse(finalState.actionLoading)
        assertApprovalParticipationRequired(finalState.error)
        assertEquals(null, finalState.message)
    }

    @Test
    fun `silent refresh cannot erase dismissed unanswered suggestion period`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val refreshStarted = CompletableDeferred<Unit>()
        val store = InMemoryFirstChatUnansweredSuggestionDismissalStore()
        val api = FakeRealsApi().apply {
            exitRequestsResponse = Response.success(emptyList())
            chatMessagesResponse = Response.success(TestDtos.chatMessagesArrayPayload(listOf(ownMessageDto())))
            beforeGetFirstChatForMatchResponse = {
                refreshStarted.complete(Unit)
                gate.await()
            }
        }
        val viewModel = viewModel(api, store)
        viewModel.setState(eligibleFirstChatState())

        viewModel.refreshFirstChat(silent = true)
        runCurrent()
        refreshStarted.await()

        val period = "own:own-1"
        viewModel.dismissFirstChatUnansweredSuggestion(period)
        runCurrent()

        assertEquals(period, store.dismissedPeriod("user-1", "chat-1"))
        assertEquals(period, (viewModel.uiState.value as RealsRootUiState.FirstChat).dismissedUnansweredPeriodReference)

        gate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(period, finalState.dismissedUnansweredPeriodReference)
        assertFalse(
            firstChatUnansweredSuggestionState(
                chat = finalState.chat,
                currentUserId = "user-1",
                confirmedMessages = finalState.messages,
                pendingExitRequest = finalState.exitRequests.firstOrNull {
                    it.status == ChatExitRequestStatus.Pending
                },
                estimatedServerNowMillis = millis("2026-06-18T21:03:30Z"),
                dismissedPeriodReference = finalState.dismissedUnansweredPeriodReference,
                mutualExitActionAvailable = true,
            ).visible
        )
    }

    @Test
    fun `text send completion cannot erase dismissed unanswered suggestion period`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val sendStarted = CompletableDeferred<Unit>()
        val store = InMemoryFirstChatUnansweredSuggestionDismissalStore()
        val api = FakeRealsApi().apply {
            exitRequestsResponse = Response.success(emptyList())
            chatMessageResponse = Response.success(ownMessageDto(id = "sent-1", sentAt = "2026-06-18T21:04:00Z"))
            chatMessagesResponse = Response.success(TestDtos.chatMessagesArrayPayload(emptyList()))
            beforeSendChatMessageResponse = {
                sendStarted.complete(Unit)
                gate.await()
            }
        }
        val viewModel = viewModel(api, store)
        viewModel.setState(eligibleFirstChatState())

        assertTrue(viewModel.sendFirstChatMessage("hola"))
        runCurrent()
        sendStarted.await()
        assertTrue((viewModel.uiState.value as RealsRootUiState.FirstChat).sending)

        val period = "own:own-1"
        viewModel.dismissFirstChatUnansweredSuggestion(period)
        runCurrent()

        gate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(period, store.dismissedPeriod("user-1", "chat-1"))
        assertEquals(period, finalState.dismissedUnansweredPeriodReference)
        assertFalse(finalState.sending)
        assertTrue(finalState.optimisticMessages.isEmpty())
        assertTrue(finalState.messages.any { it.id == "sent-1" })
    }

    @Test
    fun `post acknowledgement preserves fresher concurrently refreshed existing message`() = runTest(dispatcher) {
        val sendGate = CompletableDeferred<Unit>()
        val sendStarted = CompletableDeferred<Unit>()
        val oldAudio = TestDtos.audioChatMessage(id = "audio-1", url = "https://old.test/audio").toDomain()
        val freshAudio = TestDtos.audioChatMessage(id = "audio-1", url = "https://fresh.test/audio").toDomain()
        val api = FakeRealsApi().apply {
            exitRequestsResponse = Response.success(emptyList())
            chatMessageResponse = Response.success(
                ownMessageDto(id = "sent-1", sentAt = "2026-06-18T21:04:00Z")
            )
            beforeSendChatMessageResponse = {
                sendStarted.complete(Unit)
                sendGate.await()
            }
        }
        val viewModel = viewModel(api)
        val displayed = firstChatState(serverTime = S1, lastMessageAt = S1)
        viewModel.setState(displayed.copy(
            chat = displayed.chat?.copy(expiresAt = "2099-01-01T00:00:00Z", inactivityExpiresAt = null),
            messages = listOf(oldAudio),
        ))

        assertTrue(viewModel.sendFirstChatMessage("hola"))
        runCurrent()
        sendStarted.await()

        api.chatAudioUrlResponder = { chatId, messageId ->
            Response.success(com.reals.app.data.dto.ChatAudioUrlResponseDto(chatId, messageId, "https://fresh.test/audio"))
        }
        assertEquals("https://fresh.test/audio", viewModel.refreshFirstChatAudioUrl("audio-1"))
        assertFalse("getChatMessages" in api.calls)
        val refreshedState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(refreshedState.sending)
        assertEquals("https://fresh.test/audio", refreshedState.messages.single { it.id == "audio-1" }.audio?.url)

        api.chatMessagesResponse = Response.success(TestDtos.chatMessagesArrayPayload(emptyList()))
        sendGate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertFalse(finalState.sending)
        assertTrue(finalState.optimisticMessages.isEmpty())
        assertEquals("https://fresh.test/audio", finalState.messages.single { it.id == "audio-1" }.audio?.url)
        assertTrue(finalState.messages.any { it.id == "sent-1" })
        assertEquals(freshAudio, finalState.messages.single { it.id == "audio-1" })
    }

    @Test
    fun `post acknowledgement from previous first chat cannot mutate current first chat`() = runTest(dispatcher) {
        val sendGate = CompletableDeferred<Unit>()
        val sendStarted = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            exitRequestsResponse = Response.success(emptyList())
            chatMessageResponse = Response.success(
                ownMessageDto(id = "sent-previous", sentAt = "2026-06-18T21:04:00Z")
            )
            chatMessagesResponse = Response.success(TestDtos.chatMessagesArrayPayload(emptyList()))
            beforeSendChatMessageResponse = {
                sendStarted.complete(Unit)
                sendGate.await()
            }
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(serverTime = S1, lastMessageAt = S1))

        assertTrue(viewModel.sendFirstChatMessage("hola"))
        runCurrent()
        sendStarted.await()

        val currentOtherChat = firstChatState(serverTime = S1, lastMessageAt = S1).copy(
            matchId = "match-2",
            chatId = "chat-2",
            chat = chatDto(serverTime = S1, lastMessageAt = S1).copy(id = "chat-2", matchId = "match-2").toDomain(),
            messages = listOf(ownMessageDto(id = "other-message").copy(chatSessionId = "chat-2").toDomain()),
        )
        viewModel.setState(currentOtherChat)

        sendGate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals("match-2", finalState.matchId)
        assertEquals("chat-2", finalState.chatId)
        assertEquals(listOf("other-message"), finalState.messages.map { it.id })
        assertFalse(finalState.messages.any { it.id == "sent-previous" })
    }

    @Test
    fun `second first chat text send remains blocked until post send reconciliation completes`() = runTest(dispatcher) {
        val messagesRefreshStarted = CompletableDeferred<Unit>()
        val snapshotRefreshStarted = CompletableDeferred<Unit>()
        val releaseMessagesRefresh = CompletableDeferred<Unit>()
        val releaseSnapshotRefresh = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            exitRequestsResponse = Response.success(emptyList())
            chatMessageResponse = Response.success(
                ownMessageDto(id = "sent-1", sentAt = "2026-06-18T21:04:00Z")
            )
            chatMessagesResponse = Response.success(TestDtos.chatMessagesArrayPayload(emptyList()))
            beforeGetChatMessagesResponse = {
                messagesRefreshStarted.complete(Unit)
                releaseMessagesRefresh.await()
            }
            beforeGetFirstChatForMatchResponse = {
                snapshotRefreshStarted.complete(Unit)
                releaseSnapshotRefresh.await()
            }
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(serverTime = S1, lastMessageAt = S1))

        assertTrue(viewModel.sendFirstChatMessage("hola"))
        runCurrent()
        messagesRefreshStarted.await()
        snapshotRefreshStarted.await()

        val acknowledgedState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(acknowledgedState.sending)
        assertTrue(acknowledgedState.optimisticMessages.isEmpty())
        assertTrue(acknowledgedState.messages.any { it.id == "sent-1" })
        assertFalse(viewModel.sendFirstChatMessage("otra"))

        releaseMessagesRefresh.complete(Unit)
        releaseSnapshotRefresh.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertFalse(finalState.sending)
        assertEquals(1, api.calls.count { it == "sendChatMessage" })
    }

    @Test
    fun `older refresh result cannot regress newer displayed chat and server clock`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val refreshStarted = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            chatResponse = Response.success(chatDto(serverTime = S2, lastMessageAt = S2))
            exitRequestsResponse = Response.success(emptyList())
            beforeGetFirstChatForMatchResponse = {
                refreshStarted.complete(Unit)
                gate.await()
            }
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(serverTime = S1, lastMessageAt = S1))

        viewModel.refreshFirstChat(silent = false)
        runCurrent()
        refreshStarted.await()

        viewModel.setState(firstChatState(serverTime = S3, lastMessageAt = S3).copy(
            historyOwner = (viewModel.uiState.value as RealsRootUiState.FirstChat).historyOwner,
            refreshing = true,
        ))

        gate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertFalse(finalState.refreshing)
        assertEquals(S3, finalState.chat?.lastMessageAt)
        assertEquals(millis(S3), finalState.serverClockSnapshot?.serverTimeEpochMillis)
    }

    @Test
    fun `newer refresh result installs returned chat and server clock while preserving dismissal`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val refreshStarted = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            chatResponse = Response.success(chatDto(serverTime = S3, lastMessageAt = S3))
            exitRequestsResponse = Response.success(emptyList())
            beforeGetFirstChatForMatchResponse = {
                refreshStarted.complete(Unit)
                gate.await()
            }
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(serverTime = S1, lastMessageAt = S1))

        viewModel.refreshFirstChat(silent = false)
        runCurrent()
        refreshStarted.await()

        val period = "own:own-1"
        viewModel.setState(firstChatState(serverTime = S1, lastMessageAt = S1).copy(
            historyOwner = (viewModel.uiState.value as RealsRootUiState.FirstChat).historyOwner,
            refreshing = true,
            dismissedUnansweredPeriodReference = period,
        ))

        gate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertFalse(finalState.refreshing)
        assertEquals(S3, finalState.chat?.lastMessageAt)
        assertEquals(millis(S3), finalState.serverClockSnapshot?.serverTimeEpochMillis)
        assertEquals(period, finalState.dismissedUnansweredPeriodReference)
    }

    @Test
    fun `older in-flight refresh cannot regress newer decision-only snapshot`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val refreshStarted = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            chatResponse = Response.success(
                chatDto(
                    serverTime = S1,
                    lastMessageAt = S1,
                    myDecision = "PENDING",
                    partnerDecision = "PENDING",
                )
            )
            exitRequestsResponse = Response.success(emptyList())
            beforeGetFirstChatForMatchResponse = {
                refreshStarted.complete(Unit)
                gate.await()
            }
        }
        val viewModel = viewModel(api)
        viewModel.setState(
            firstChatState(
                serverTime = S1,
                lastMessageAt = S1,
                myDecision = "PENDING",
                partnerDecision = "PENDING",
            )
        )

        viewModel.refreshFirstChat(silent = false)
        runCurrent()
        refreshStarted.await()

        viewModel.setState(
            firstChatState(
                serverTime = S2,
                lastMessageAt = S2,
                myDecision = "PENDING",
                partnerDecision = "APPROVED",
            ).copy(refreshing = true)
        )

        gate.complete(Unit)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(finalState.chat?.isFirstChatDecisionOnly() == true)
        assertEquals(ChatDecisionState.Pending, finalState.chat?.myDecision)
        assertEquals(ChatDecisionState.Approved, finalState.chat?.partnerDecision)
        assertEquals(millis(S2), finalState.serverClockSnapshot?.serverTimeEpochMillis)
    }

    @Test
    fun `equal server time still preserves first-chat decision progression`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            chatResponse = Response.success(
                chatDto(
                    serverTime = S1,
                    lastMessageAt = S1,
                    myDecision = "PENDING",
                    partnerDecision = "APPROVED",
                )
            )
            exitRequestsResponse = Response.success(emptyList())
        }
        val viewModel = viewModel(api)
        viewModel.setState(
            firstChatState(
                serverTime = S1,
                lastMessageAt = S1,
                myDecision = "PENDING",
                partnerDecision = "PENDING",
            )
        )

        viewModel.refreshFirstChat(silent = false)
        advanceUntilIdle()

        val finalState = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(finalState.chat?.isFirstChatDecisionOnly() == true)
        assertEquals(ChatDecisionState.Pending, finalState.chat?.myDecision)
        assertEquals(ChatDecisionState.Approved, finalState.chat?.partnerDecision)
        assertEquals(millis(S1), finalState.serverClockSnapshot?.serverTimeEpochMillis)
    }

    private fun viewModel(
        api: FakeRealsApi,
        store: InMemoryFirstChatUnansweredSuggestionDismissalStore =
            InMemoryFirstChatUnansweredSuggestionDismissalStore(),
    ): RealsRootViewModel =
        RealsRootViewModel(rootViewModelTestDependencies(api, store), autoRefreshSession = false)

    private fun RealsRootViewModel.setState(state: RealsRootUiState) {
        val field = RealsRootViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field.get(this) as MutableStateFlow<RealsRootUiState>
        stateFlow.value = state
    }

    private fun eligibleFirstChatState(): RealsRootUiState.FirstChat =
        firstChatState(serverTime = "2026-06-18T21:03:30Z", lastMessageAt = "2026-06-18T21:01:00Z").copy(
            messages = listOf(ownMessageDto(sentAt = "2026-06-18T21:01:00Z").toDomain()),
        )

    private fun firstChatState(
        serverTime: String,
        lastMessageAt: String,
        myDecision: String? = "PENDING",
        partnerDecision: String? = "PENDING",
    ): RealsRootUiState.FirstChat {
        val chat = chatDto(
            serverTime = serverTime,
            lastMessageAt = lastMessageAt,
            myDecision = myDecision,
            partnerDecision = partnerDecision,
        ).toDomain()
        return RealsRootUiState.FirstChat(
            session = TestDomain.session(),
            matchId = "match-1",
            chatId = chat.id,
            match = TestDtos.match("CHAT_ACTIVE").toDomain(),
            chat = chat,
            serverClockSnapshot = ServerClockSnapshot(
                serverTimeEpochMillis = millis(serverTime),
                receivedAtElapsedRealtimeMillis = 0L,
            ),
        )
    }

    private fun chatDto(
        serverTime: String,
        lastMessageAt: String,
        myDecision: String? = "PENDING",
        partnerDecision: String? = "PENDING",
    ) = TestDtos.chat(
        serverTime = serverTime,
        myDecision = myDecision,
        partnerDecision = partnerDecision,
    ).copy(lastMessageAt = lastMessageAt)

    private fun ownMessageDto(
        id: String = "own-1",
        sentAt: String = "2026-06-18T21:01:00Z",
    ) = TestDtos.chatMessage(id).copy(sentAt = sentAt)

    private fun approvalParticipationRequiredResponse() =
        backendErrorResponse<MatchResponseDto>(
            statusCode = 409,
            code = "FIRST_CHAT_APPROVAL_PARTICIPATION_REQUIRED",
            message = "Conflict",
        )

    private fun assertApprovalParticipationRequired(error: ApiError?) {
        val backendError = error as ApiError.Backend
        assertEquals(BackendErrorCode.FirstChatApprovalParticipationRequired, backendError.backendErrorCode)
        assertEquals(
            "Ambas personas tienen que participar un poco más antes de avanzar.",
            backendError.toUserMessage(ErrorContext.Chat),
        )
    }

    private fun millis(value: String): Long = Instant.parse(value).toEpochMilli()

    private companion object {
        const val S1 = "2026-06-18T21:01:00Z"
        const val S2 = "2026-06-18T21:02:00Z"
        const val S3 = "2026-06-18T21:03:00Z"
    }
}
