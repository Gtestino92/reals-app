package com.reals.app.ui.chat

import com.reals.app.testutil.TestDtos
import com.reals.app.data.mapper.toDomain
import com.reals.app.ui.root.ChatAudioUploadUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAudioComposerUiStateTest {
    @Test
    fun `policy absent hides recording without affecting message rendering`() {
        val state = chatAudioComposerUiState(
            chat = TestDtos.chat(audioPolicy = null).toDomain(),
            canSendMessages = true,
            sendingMessage = false,
            audioUploading = false,
            recordingActive = false,
            loadingChatAction = false,
        )

        assertFalse(state.visible)
        assertFalse(state.startEnabled)
    }

    @Test
    fun `enabled policy allows recording when ordinary gates allow it`() {
        val state = chatAudioComposerUiState(
            chat = TestDtos.chat(audioPolicy = TestDtos.audioPolicy(enabled = true)).toDomain(),
            canSendMessages = true,
            sendingMessage = false,
            audioUploading = false,
            recordingActive = false,
            loadingChatAction = false,
        )

        assertTrue(state.visible)
        assertTrue(state.startEnabled)
    }

    @Test
    fun `enabled policy with in-flight text send disables recording without disabled copy`() {
        val state = chatAudioComposerUiState(
            chat = TestDtos.chat(audioPolicy = TestDtos.audioPolicy(enabled = true)).toDomain(),
            canSendMessages = true,
            sendingMessage = true,
            audioUploading = false,
            recordingActive = false,
            loadingChatAction = false,
        )

        assertTrue(state.visible)
        assertFalse(state.startEnabled)
        assertEquals(null, state.disabledCopy)
    }

    @Test
    fun `enabled policy with transient busy gates disables recording without disabled copy`() {
        val policy = TestDtos.audioPolicy(enabled = true)
        val states = listOf(
            chatAudioComposerUiState(
                chat = TestDtos.chat(audioPolicy = policy).toDomain(),
                canSendMessages = true,
                sendingMessage = false,
                audioUploading = true,
                recordingActive = false,
                loadingChatAction = false,
            ),
            chatAudioComposerUiState(
                chat = TestDtos.chat(audioPolicy = policy).toDomain(),
                canSendMessages = true,
                sendingMessage = false,
                audioUploading = false,
                recordingActive = true,
                loadingChatAction = false,
            ),
            chatAudioComposerUiState(
                chat = TestDtos.chat(audioPolicy = policy).toDomain(),
                canSendMessages = true,
                sendingMessage = false,
                audioUploading = false,
                recordingActive = false,
                loadingChatAction = true,
            ),
        )

        states.forEach { state ->
            assertTrue(state.visible)
            assertFalse(state.startEnabled)
            assertEquals(null, state.disabledCopy)
        }
    }

    @Test
    fun `enabled policy with messages disabled does not show generic audio unavailable copy`() {
        val state = chatAudioComposerUiState(
            chat = TestDtos.chat(audioPolicy = TestDtos.audioPolicy(enabled = true)).toDomain(),
            canSendMessages = false,
            sendingMessage = false,
            audioUploading = false,
            recordingActive = false,
            loadingChatAction = false,
        )

        assertTrue(state.visible)
        assertFalse(state.startEnabled)
        assertEquals(null, state.disabledCopy)
    }

    @Test
    fun `second chat status policy enables recording when chat policy is absent`() {
        val chat = TestDtos.chat(audioPolicy = null).copy(chatType = "SECOND_CHAT").toDomain()
        val lifecycle = com.reals.app.ui.root.SecondChatLifecycleUiState(
            status = TestDtos.secondChatStatus(
                audioPolicy = TestDtos.audioPolicy(enabled = true),
            ).toDomain(),
            statusReceivedAtMillis = 1L,
        )
        val state = chatAudioComposerUiState(
            chat = chat,
            audioPolicy = effectiveChatAudioPolicy(chat, lifecycle),
            canSendMessages = true,
            sendingMessage = false,
            audioUploading = false,
            recordingActive = false,
            loadingChatAction = false,
        )

        assertTrue(state.visible)
        assertTrue(state.startEnabled)
    }

    @Test
    fun `feature disabled hides recording control`() {
        val state = chatAudioComposerUiState(
            chat = TestDtos.chat(
                audioPolicy = TestDtos.audioPolicy(enabled = false, unavailableReason = "FEATURE_DISABLED"),
            ).toDomain(),
            canSendMessages = true,
            sendingMessage = false,
            audioUploading = false,
            recordingActive = false,
            loadingChatAction = false,
        )

        assertFalse(state.visible)
        assertFalse(state.startEnabled)
    }

    @Test
    fun `limit reached remains visible but disabled with copy`() {
        val state = chatAudioComposerUiState(
            chat = TestDtos.chat(
                audioPolicy = TestDtos.audioPolicy(enabled = false, unavailableReason = "LIMIT_REACHED", remainingMessages = 0),
            ).toDomain(),
            canSendMessages = true,
            sendingMessage = false,
            audioUploading = false,
            recordingActive = false,
            loadingChatAction = false,
        )

        assertTrue(state.visible)
        assertFalse(state.startEnabled)
        assertEquals("Ya enviaste el audio disponible en este chat.", state.disabledCopy)
    }

    @Test
    fun `audio duration formats positive subsecond as one second`() {
        assertEquals("0:00", formatAudioDuration(0))
        assertEquals("0:01", formatAudioDuration(838))
        assertEquals("0:07", formatAudioDuration(7_059))
    }

    @Test
    fun `recording elapsed duration floors subsecond as zero`() {
        assertEquals("0:00", formatRecordingElapsedDuration(0))
        assertEquals("0:00", formatRecordingElapsedDuration(838))
        assertEquals("0:07", formatRecordingElapsedDuration(7_059))
    }

    @Test
    fun `audio draft remains visible and deletable but cannot send when messages are disabled`() {
        val state = audioDraftComposerActionState(
            canSendMessages = false,
            uploadState = ChatAudioUploadUiState(),
        )

        assertTrue(state.visible)
        assertTrue(state.playbackAvailable)
        assertTrue(state.deleteAvailable)
        assertFalse(state.sendAvailable)
    }

    @Test
    fun `audio draft can send when messages are enabled and upload state allows it`() {
        val state = audioDraftComposerActionState(
            canSendMessages = true,
            uploadState = ChatAudioUploadUiState(),
        )

        assertTrue(state.visible)
        assertTrue(state.playbackAvailable)
        assertTrue(state.deleteAvailable)
        assertTrue(state.sendAvailable)
    }

    @Test
    fun `remaining capacity copy is server authoritative singular plural and hidden when not sendable`() {
        fun state(
            remaining: Int?,
            enabled: Boolean = true,
            reason: String? = null,
            canSend: Boolean = true,
            uploading: Boolean = false,
            settled: Boolean = true,
            sending: Boolean = false,
        ) = chatAudioComposerUiState(
            chat = TestDtos.chat(
                audioPolicy = TestDtos.audioPolicy(enabled = enabled, unavailableReason = reason, remainingMessages = remaining),
            ).toDomain(),
            canSendMessages = canSend,
            sendingMessage = sending,
            audioUploading = uploading,
            recordingActive = false,
            loadingChatAction = false,
            quotaSettled = settled,
        )

        assertEquals("Te queda 1 audio disponible.", state(1).capacityCopy)
        assertEquals("Te quedan 3 audios disponibles.", state(3).capacityCopy)
        // Stable across transient busy gates (no flicker while a text send is in flight).
        assertEquals("Te queda 1 audio disponible.", state(1, sending = true).capacityCopy)
        // Second Chat sends null: no count is invented.
        assertEquals(null, state(null).capacityCopy)
        assertEquals(null, state(0).capacityCopy)
        assertEquals(null, state(1, canSend = false).capacityCopy)
        assertEquals(null, state(1, uploading = true).capacityCopy)
        assertEquals(null, state(1, settled = false).capacityCopy)
        val limit = state(0, enabled = false, reason = "LIMIT_REACHED")
        assertEquals(null, limit.capacityCopy)
        assertEquals("Ya enviaste el audio disponible en este chat.", limit.disabledCopy)
        assertEquals(null, state(1, enabled = false, reason = "FEATURE_DISABLED").capacityCopy)
    }

    @Test
    fun `second chat countdown rounds minutes up above one minute then counts seconds`() {
        assertEquals("El segundo chat termina en 10 minutos. Al finalizar volverás a Home.", secondChatCountdownCopy(600_000L))
        assertEquals("El segundo chat termina en 10 minutos. Al finalizar volverás a Home.", secondChatCountdownCopy(540_001L))
        assertEquals("El segundo chat termina en 2 minutos. Al finalizar volverás a Home.", secondChatCountdownCopy(60_001L))
        assertEquals("El segundo chat termina en 60 segundos. Al finalizar volverás a Home.", secondChatCountdownCopy(60_000L))
        assertEquals("El segundo chat termina en 1 segundo. Al finalizar volverás a Home.", secondChatCountdownCopy(1L))
        assertEquals("El segundo chat termina en 0 segundos. Al finalizar volverás a Home.", secondChatCountdownCopy(-5L))
    }
}
