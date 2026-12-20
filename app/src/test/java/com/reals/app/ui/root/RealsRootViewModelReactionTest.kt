package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.data.mapper.toDomain
import com.reals.app.domain.model.ChatMessage
import com.reals.app.domain.model.ChatMessageReactionType
import com.reals.app.testutil.FakeRealsApi
import com.reals.app.testutil.TestDomain
import com.reals.app.testutil.TestDtos
import com.reals.app.testutil.backendErrorResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class RealsRootViewModelReactionTest : ChatHistoryViewModelFixture() {
    @Test
    fun `first chat valid tap marks pending immediately without global loading`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = { release.await() }
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        runCurrent()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(setOf("incoming"), state.reaction.pendingMessageIds)
        assertFalse(state.sending)
        assertFalse(state.actionLoading)

        release.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `second chat valid tap marks pending immediately without global loading`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = { release.await() }
        }
        val viewModel = viewModel(api)
        viewModel.setState(secondChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToSecondChatMessage("incoming"))
        runCurrent()

        val state = viewModel.uiState.value as RealsRootUiState.SecondChat
        assertEquals(setOf("incoming"), state.reaction.pendingMessageIds)
        assertFalse(state.sending)
        assertFalse(state.actionLoading)

        release.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `two different first chat reactions complete independently in reverse order`() = runTest(dispatcher) {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = {
                if (lastPathId == "chat-1/a") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
            }
            chatMessageReactionResponse = Response.success(TestDtos.chatMessage("b", reactionType = "HEART", senderId = "other"))
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(
            message("a", senderId = "other"),
            message("b", "2026-06-18T21:01:00Z", senderId = "other"),
        )))

        assertTrue(viewModel.reactToFirstChatMessage("a"))
        firstStarted.await()
        assertTrue(viewModel.reactToFirstChatMessage("b"))
        advanceUntilIdle()
        api.chatMessageReactionResponse = Response.success(TestDtos.chatMessage("a", reactionType = "HEART", senderId = "other"))
        releaseFirst.complete(Unit)
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(state.reaction.pendingMessageIds.isEmpty())
        assertEquals(ChatMessageReactionType.Heart, state.messages.single { it.id == "a" }.reactionType)
        assertEquals(ChatMessageReactionType.Heart, state.messages.single { it.id == "b" }.reactionType)
        assertEquals(2, api.calls.count { it == "putChatMessageReaction" })
    }

    @Test
    fun `duplicate tap on same pending message is ignored`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = { release.await() }
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        runCurrent()
        assertFalse(viewModel.reactToFirstChatMessage("incoming"))
        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, api.calls.count { it == "putChatMessageReaction" })
    }

    @Test
    fun `canonical success merges heart and clears only that pending id`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            chatMessageReactionResponse = Response.success(TestDtos.chatMessage("a", reactionType = "HEART", senderId = "other"))
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(
            message("a", senderId = "other"),
            message("b", "2026-06-18T21:01:00Z", senderId = "other"),
        )).copy(reaction = ChatReactionUiState(setOf("b"))))

        assertTrue(viewModel.reactToFirstChatMessage("a"))
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(setOf("b"), state.reaction.pendingMessageIds)
        assertEquals(ChatMessageReactionType.Heart, state.messages.single { it.id == "a" }.reactionType)
    }

    @Test
    fun `one of two parallel first chat reactions can fail without clearing the successful one`() = runTest(dispatcher) {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = {
                if (lastPathId == "chat-1/a") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
            }
            chatMessageReactionResponse = backendErrorResponse(500, "SERVER_ERROR")
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(
            message("a", senderId = "other"),
            message("b", "2026-06-18T21:01:00Z", senderId = "other"),
        )))

        assertTrue(viewModel.reactToFirstChatMessage("a"))
        firstStarted.await()
        assertTrue(viewModel.reactToFirstChatMessage("b"))
        advanceUntilIdle()

        val afterFailure = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(setOf("a"), afterFailure.reaction.pendingMessageIds)
        assertEquals(null, afterFailure.messages.single { it.id == "b" }.reactionType)

        api.chatMessageReactionResponse = Response.success(TestDtos.chatMessage("a", reactionType = "HEART", senderId = "other"))
        releaseFirst.complete(Unit)
        advanceUntilIdle()

        val final = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(final.reaction.pendingMessageIds.isEmpty())
        assertEquals(ChatMessageReactionType.Heart, final.messages.single { it.id == "a" }.reactionType)
        assertEquals(null, final.messages.single { it.id == "b" }.reactionType)
        assertEquals(null, final.error)
        assertEquals(null, final.message)
    }

    @Test
    fun `failure clears pending silently without chat error or message`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            chatMessageReactionResponse = backendErrorResponse(409, "DOMAIN_CONFLICT")
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(state.reaction.pendingMessageIds.isEmpty())
        assertEquals(null, state.error)
        assertEquals(null, state.message)
    }

    @Test
    fun `optimistic reaction preserves unrelated chat feedback`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = { release.await() }
        }
        val viewModel = viewModel(api)
        val existingError = ApiError.Unexpected("previous error")
        viewModel.setState(
            firstChatState(
                messages = listOf(message("incoming", senderId = "other")),
                error = existingError,
                message = "previous message",
            ),
        )

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        runCurrent()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(setOf("incoming"), state.reaction.pendingMessageIds)
        assertEquals(existingError, state.error)
        assertEquals("previous message", state.message)

        release.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `ordinary reaction failure preserves unrelated chat feedback`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            chatMessageReactionResponse = backendErrorResponse(409, "DOMAIN_CONFLICT")
        }
        val viewModel = viewModel(api)
        val existingError = ApiError.Unexpected("previous error")
        viewModel.setState(
            firstChatState(
                messages = listOf(message("incoming", senderId = "other")),
                error = existingError,
                message = "previous message",
            ),
        )

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(state.reaction.pendingMessageIds.isEmpty())
        assertEquals(existingError, state.error)
        assertEquals("previous message", state.message)
    }

    @Test
    fun `reaction not available preserves unrelated chat feedback`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            chatMessageReactionResponse = backendErrorResponse(409, "CHAT_MESSAGE_REACTION_NOT_AVAILABLE")
            chatMessagesResponse = chatMessagesPayload(listOf(TestDtos.chatMessage("incoming", senderId = "other")))
        }
        val viewModel = viewModel(api)
        val existingError = ApiError.Unexpected("previous error")
        viewModel.setState(
            firstChatState(
                messages = listOf(message("incoming", senderId = "other")),
                error = existingError,
                message = "previous message",
            ),
        )

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(state.reaction.pendingMessageIds.isEmpty())
        assertEquals(existingError, state.error)
        assertEquals("previous message", state.message)
    }

    @Test
    fun `structural reaction failure installs structural chat error`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            chatMessageReactionResponse = backendErrorResponse(403, "USER_PAIR_BLOCKED")
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value is RealsRootUiState.Ready)
        assertEquals(1, api.calls.count { it == "getHomeSnapshot" })
    }

    @Test
    fun `reaction not available clears pending and runs reaction reconciliation`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            chatMessageReactionResponse = backendErrorResponse(409, "CHAT_MESSAGE_REACTION_NOT_AVAILABLE")
            chatMessagesResponse = chatMessagesPayload(listOf(
                TestDtos.chatMessage("incoming", reactionType = "HEART", senderId = "other"),
            ))
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(state.reaction.pendingMessageIds.isEmpty())
        assertEquals(ChatMessageReactionType.Heart, state.messages.single { it.id == "incoming" }.reactionType)
        assertTrue(api.calls.count { it == "getChatMessages" } >= 1)
    }

    @Test
    fun `pending heart survives stale first chat silent poll`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = { release.await() }
            chatMessagesResponse = chatMessagesPayload(listOf(TestDtos.chatMessage("incoming", senderId = "other")))
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        runCurrent()
        viewModel.refreshFirstChat(silent = true)
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(setOf("incoming"), state.reaction.pendingMessageIds)
        assertEquals(null, state.messages.single { it.id == "incoming" }.reactionType)

        release.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `stale poll null after reaction success cannot erase heart`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            chatMessageReactionResponse = Response.success(TestDtos.chatMessage("incoming", reactionType = "HEART", senderId = "other"))
            chatMessagesResponse = chatMessagesPayload(listOf(TestDtos.chatMessage("incoming", senderId = "other")))
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        advanceUntilIdle()
        viewModel.refreshFirstChat(silent = true)
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(ChatMessageReactionType.Heart, state.messages.single { it.id == "incoming" }.reactionType)
    }

    @Test
    fun `old first chat poll completing after put success cannot erase heart`() = runTest(dispatcher) {
        val pollStarted = CompletableDeferred<Unit>()
        val releasePoll = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforeGetChatMessagesResponse = {
                pollStarted.complete(Unit)
                releasePoll.await()
            }
            chatMessagesResponse = chatMessagesPayload(listOf(TestDtos.chatMessage("incoming", senderId = "other")))
            chatMessageReactionResponse = Response.success(TestDtos.chatMessage("incoming", reactionType = "HEART", senderId = "other"))
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        viewModel.refreshFirstChat(silent = true)
        pollStarted.await()
        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        runCurrent()

        var state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(ChatMessageReactionType.Heart, state.messages.single { it.id == "incoming" }.reactionType)

        releasePoll.complete(Unit)
        advanceUntilIdle()

        state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(ChatMessageReactionType.Heart, state.messages.single { it.id == "incoming" }.reactionType)
    }

    @Test
    fun `poll heart before put failure leaves canonical heart visible`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = { release.await() }
            chatMessageReactionResponse = backendErrorResponse(500, "SERVER_ERROR")
            chatMessagesResponse = chatMessagesPayload(listOf(TestDtos.chatMessage("incoming", reactionType = "HEART", senderId = "other")))
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        runCurrent()
        viewModel.refreshFirstChat(silent = true)
        runCurrent()
        release.complete(Unit)
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertTrue(state.reaction.pendingMessageIds.isEmpty())
        assertEquals(ChatMessageReactionType.Heart, state.messages.single { it.id == "incoming" }.reactionType)
    }

    @Test
    fun `late first chat reaction result is ignored after navigation away`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = { release.await() }
            chatMessageReactionResponse = Response.success(TestDtos.chatMessage("incoming", reactionType = "HEART", senderId = "other"))
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        runCurrent()
        viewModel.setState(RealsRootUiState.Ready(TestDomain.session()))
        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value is RealsRootUiState.Ready)
    }

    @Test
    fun `late first chat reaction result is ignored after another first chat opens`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = { release.await() }
            chatMessageReactionResponse = Response.success(TestDtos.chatMessage("incoming", reactionType = "HEART", senderId = "other"))
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        runCurrent()
        viewModel.setState(firstChatState(
            matchId = "match-2",
            chatId = "chat-2",
            messages = listOf(message("incoming", senderId = "other")),
        ))
        release.complete(Unit)
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals("chat-2", state.chatId)
        assertEquals(null, state.messages.single { it.id == "incoming" }.reactionType)
    }

    @Test
    fun `first chat audio url renewal completing after put success cannot erase heart`() = runTest(dispatcher) {
        val refreshStarted = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            chatMessagesResponse = chatMessagesPayload(listOf(TestDtos.audioChatMessage("incoming", senderId = "other")))
            chatMessageReactionResponse = Response.success(
                TestDtos.audioChatMessage("incoming", reactionType = "HEART", senderId = "other")
            )
        }
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = emptyList()))
        viewModel.loadHistory(api)
        api.beforeGetChatAudioUrlResponse = {
            refreshStarted.complete(Unit)
            releaseRefresh.await()
        }

        val audioRefresh = launch { viewModel.refreshFirstChatAudioUrl("incoming") }
        refreshStarted.await()
        assertTrue(viewModel.reactToFirstChatMessage("incoming"))
        runCurrent()
        releaseRefresh.complete(Unit)
        audioRefresh.join()
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.FirstChat
        assertEquals(ChatMessageReactionType.Heart, state.messages.single { it.id == "incoming" }.reactionType)
        assertEquals("https://renewed.test/incoming", state.messages.single { it.id == "incoming" }.audio?.url)
    }

    @Test
    fun `second chat active but not joined ignores reaction`() = runTest(dispatcher) {
        val viewModel = viewModel(FakeRealsApi())
        viewModel.setState(secondChatState(
            messages = listOf(message("incoming", senderId = "other")),
            lifecycle = SecondChatLifecycleUiState(
                status = activeSecondChatStatus(myAttendanceStatus = "PENDING").toDomain(),
                statusReceivedAtMillis = System.currentTimeMillis(),
            ),
        ))

        assertFalse(viewModel.reactToSecondChatMessage("incoming"))
    }

    @Test
    fun `pending second chat heart survives stale silent poll`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = { release.await() }
            chatMessagesResponse = chatMessagesPayload(listOf(TestDtos.chatMessage("incoming", senderId = "other")))
        }
        val viewModel = viewModel(api)
        viewModel.setState(secondChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToSecondChatMessage("incoming"))
        runCurrent()
        viewModel.refreshSecondChat(silent = true)
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.SecondChat
        assertEquals(setOf("incoming"), state.reaction.pendingMessageIds)
        assertEquals(null, state.messages.single { it.id == "incoming" }.reactionType)

        release.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `second chat reaction failure clears pending silently`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            chatMessageReactionResponse = backendErrorResponse(500, "SERVER_ERROR")
        }
        val viewModel = viewModel(api)
        viewModel.setState(secondChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToSecondChatMessage("incoming"))
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.SecondChat
        assertTrue(state.reaction.pendingMessageIds.isEmpty())
        assertEquals(null, state.error)
        assertEquals(null, state.message)
    }

    @Test
    fun `late second chat reaction result is ignored after another second chat opens`() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            beforePutChatMessageReactionResponse = { release.await() }
            chatMessageReactionResponse = Response.success(TestDtos.chatMessage("incoming", reactionType = "HEART", senderId = "other"))
        }
        val viewModel = viewModel(api)
        viewModel.setState(secondChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToSecondChatMessage("incoming"))
        runCurrent()
        viewModel.setState(secondChatState(
            connectionId = "connection-2",
            chatId = "chat-2",
            messages = listOf(message("incoming", senderId = "other")),
        ))
        release.complete(Unit)
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.SecondChat
        assertEquals("chat-2", state.chatId)
        assertEquals(null, state.messages.single { it.id == "incoming" }.reactionType)
    }

    @Test
    fun `second chat stale refresh cannot erase successful heart`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            chatMessageReactionResponse = Response.success(TestDtos.chatMessage("incoming", reactionType = "HEART", senderId = "other"))
            chatMessagesResponse = chatMessagesPayload(listOf(TestDtos.chatMessage("incoming", senderId = "other")))
        }
        val viewModel = viewModel(api)
        viewModel.setState(secondChatState(messages = listOf(message("incoming", senderId = "other"))))

        assertTrue(viewModel.reactToSecondChatMessage("incoming"))
        advanceUntilIdle()
        viewModel.refreshSecondChat(silent = true)
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.SecondChat
        assertEquals(ChatMessageReactionType.Heart, state.messages.single { it.id == "incoming" }.reactionType)
    }

    @Test
    fun `own outgoing message after partner block does not prevent reaction`() = runTest(dispatcher) {
        val api = FakeRealsApi()
        val viewModel = viewModel(api)
        viewModel.setState(firstChatState(messages = listOf(
            message("a", senderId = "other"),
            message("b", "2026-06-18T21:01:00Z", senderId = "other"),
            message("c", "2026-06-18T21:02:00Z", senderId = "user-1"),
        )))

        assertTrue(viewModel.reactToFirstChatMessage("a"))
    }

    @Test
    fun `new partner block makes old unreacted message ignored`() = runTest(dispatcher) {
        val viewModel = viewModel(FakeRealsApi())
        viewModel.setState(firstChatState(messages = listOf(
            message("a", senderId = "other"),
            message("b", "2026-06-18T21:01:00Z", senderId = "user-1"),
            message("c", "2026-06-18T21:02:00Z", senderId = "other"),
        )))

        assertFalse(viewModel.reactToFirstChatMessage("a"))
        assertTrue(viewModel.reactToFirstChatMessage("c"))
    }

    private fun message(
        id: String,
        sentAt: String = "2026-06-18T21:00:00Z",
        senderId: String,
    ): ChatMessage = ChatMessage(
        id = id,
        chatSessionId = "chat-1",
        senderId = senderId,
        content = "hola",
        sentAt = sentAt,
    )
}
