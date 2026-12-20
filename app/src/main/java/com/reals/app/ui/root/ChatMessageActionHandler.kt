package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.core.security.TextSafety
import com.reals.app.domain.model.ChatAudioUnavailableReason
import com.reals.app.domain.model.ChatExitRequestStatus
import com.reals.app.domain.model.ChatMessage
import com.reals.app.domain.model.ChatMessageReactionType
import com.reals.app.domain.model.ChatMessageReply
import com.reals.app.domain.model.ChatMessageType
import com.reals.app.domain.model.ChatReplyDraft
import com.reals.app.domain.model.ChatReplyTarget
import com.reals.app.domain.model.toOptimisticReply
import com.reals.app.domain.model.toReplyTarget
import com.reals.app.domain.model.ChatStatus
import com.reals.app.domain.model.ChatType
import com.reals.app.domain.model.isFirstChatDecisionOnly
import com.reals.app.domain.model.toReplyTargetOrNull
import com.reals.app.ui.chat.firstChatLifecycleUiState
import java.io.File

internal object ChatMessageActionHandler {
    fun prepareFirstChatSend(
        current: RealsRootUiState.FirstChat,
        content: String,
        replyDraft: ChatReplyDraft? = null,
    ): ChatMessageSendPreparation<RealsRootUiState.FirstChat> {
        if (current.loading || current.refreshing || current.sending || current.audioUpload.uploading || current.actionLoading) {
            return ChatMessageSendPreparation.Ignored
        }
        if (current.hasPendingExitRequest()) {
            return ChatMessageSendPreparation.Ignored
        }
        val chat = current.chat ?: return ChatMessageSendPreparation.Ignored
        if (chat.isFirstChatDecisionOnly()) {
            return ChatMessageSendPreparation.Ignored
        }
        if (replyDraft.targetsUnavailableAudio(current.messages, current.session.user.id)) return ChatMessageSendPreparation.Ignored
        return prepareSend(
            content = content,
            replyDraft = replyDraft,
            chatId = chat.id,
            senderId = current.session.user.id,
            invalidState = {
                current.copy(
                    error = invalidMessageError(),
                    message = null,
                )
            },
            pendingState = { optimisticMessage ->
                current.copy(
                    optimisticMessages = current.optimisticMessages + optimisticMessage,
                    sending = true,
                    audioUpload = current.audioUpload.copy(error = null, completedClientMessageId = null),
                    error = null,
                    message = null,
                )
            },
        )
    }

    fun prepareFirstChatAudioSend(
        current: RealsRootUiState.FirstChat,
        filePath: String,
        clientMessageId: String,
        replyDraft: ChatReplyDraft? = null,
    ): ChatAudioSendPreparation<RealsRootUiState.FirstChat> {
        if (
            current.loading ||
            current.refreshing ||
            current.sending ||
            current.audioUpload.uploading ||
            current.actionLoading ||
            current.guidanceActionLoading ||
            current.manualBlock.loading ||
            current.hasPendingExitRequest()
        ) {
            return ChatAudioSendPreparation.Ignored
        }
        val chat = current.chat ?: return ChatAudioSendPreparation.Ignored
        if (chat.isFirstChatDecisionOnly()) {
            return ChatAudioSendPreparation.Ignored
        }
        val matchingDraft = current.audioDraft?.takeIf {
            it.filePath == filePath && it.clientMessageId == clientMessageId
        }

        if (matchingDraft?.sendPayloadLocked != true && replyDraft.targetsUnavailableAudio(current.messages, current.session.user.id)) {
            return ChatAudioSendPreparation.Ignored
        }
        val lockedReplyTo = if (matchingDraft?.sendPayloadLocked == true) {
            matchingDraft.sendReplyTo
        } else {
            replyDraft?.toOptimisticReply()
        }

        val lockedDraft = matchingDraft?.let { draft ->
            if (draft.sendPayloadLocked) {
                draft
            } else {
                draft.copy(
                    sendReplyTo = lockedReplyTo,
                    sendPayloadLocked = true,
                )
            }
        }
        return prepareAudioSend(
            filePath = filePath,
            clientMessageId = clientMessageId,
            chatId = chat.id,
            senderId = current.session.user.id,
            maxFileSizeBytes = chat.audioPolicy?.maxFileSizeBytes,
            maxDurationMillis = chat.audioPolicy?.maxDurationMillis,
            draftDurationMillis = current.audioDraft?.takeIf {
                it.filePath == filePath && it.clientMessageId == clientMessageId
            }?.durationMillis,
            policyEnabled = chat.audioPolicy?.enabled == true,
            unavailableReason = chat.audioPolicy?.unavailableReason,
            invalidState = { error, nonRetryable ->
                current.copy(
                    audioUpload = ChatAudioUploadUiState(error = error, nonRetryable = nonRetryable),
                    error = null,
                    message = null,
                )
            },
            pendingState = { optimisticMessage ->
                current.copy(
                    optimisticMessages = current.optimisticMessages + optimisticMessage,
                    audioUpload = ChatAudioUploadUiState(uploading = true),
                    error = null,
                    message = null,
                    audioDraft = lockedDraft,
                )
            },
            replyTo = lockedReplyTo,
        )
    }

    fun prepareSecondChatSend(
        current: RealsRootUiState.SecondChat,
        content: String,
        replyDraft: ChatReplyDraft? = null,
    ): ChatMessageSendPreparation<RealsRootUiState.SecondChat> {
        if (current.loading || current.refreshing || current.sending || current.audioUpload.uploading || current.actionLoading) {
            return ChatMessageSendPreparation.Ignored
        }
        // Writable, not merely active: an elapsed terminal claim or inactivity deadline rejects the write (B1).
        if (current.lifecycle.status != null && !current.lifecycle.timingPresentation().writable) {
            return ChatMessageSendPreparation.Ignored
        }
        val chat = current.chat ?: return ChatMessageSendPreparation.Ignored
        if (replyDraft.targetsUnavailableAudio(current.messages, current.session.user.id)) return ChatMessageSendPreparation.Ignored
        return prepareSend(
            content = content,
            replyDraft = replyDraft,
            chatId = chat.id,
            senderId = current.session.user.id,
            invalidState = {
                current.copy(
                    error = invalidMessageError(),
                    message = null,
                )
            },
            pendingState = { optimisticMessage ->
                current.copy(
                    optimisticMessages = current.optimisticMessages + optimisticMessage,
                    sending = true,
                    audioUpload = current.audioUpload.copy(error = null, completedClientMessageId = null),
                    error = null,
                    message = null,
                )
            },
        )
    }

    fun prepareSecondChatAudioSend(
        current: RealsRootUiState.SecondChat,
        filePath: String,
        clientMessageId: String,
        replyDraft: ChatReplyDraft? = null,
    ): ChatAudioSendPreparation<RealsRootUiState.SecondChat> {
        if (
            current.loading ||
            current.refreshing ||
            current.sending ||
            current.audioUpload.uploading ||
            current.actionLoading ||
            current.manualBlock.loading ||
            current.lifecycle.status != null && !current.lifecycle.timingPresentation().writable
        ) {
            return ChatAudioSendPreparation.Ignored
        }
        val chat = current.chat ?: return ChatAudioSendPreparation.Ignored
        val audioPolicy = current.lifecycle.status?.audioPolicy ?: chat.audioPolicy
        val matchingDraft = current.audioDraft?.takeIf {
            it.filePath == filePath && it.clientMessageId == clientMessageId
        }

        if (matchingDraft?.sendPayloadLocked != true && replyDraft.targetsUnavailableAudio(current.messages, current.session.user.id)) {
            return ChatAudioSendPreparation.Ignored
        }
        val lockedReplyTo = if (matchingDraft?.sendPayloadLocked == true) {
            matchingDraft.sendReplyTo
        } else {
            replyDraft?.toOptimisticReply()
        }

        val lockedDraft = matchingDraft?.let { draft ->
            if (draft.sendPayloadLocked) {
                draft
            } else {
                draft.copy(
                    sendReplyTo = lockedReplyTo,
                    sendPayloadLocked = true,
                )
            }
        }
        return prepareAudioSend(
            filePath = filePath,
            clientMessageId = clientMessageId,
            chatId = chat.id,
            senderId = current.session.user.id,
            maxFileSizeBytes = audioPolicy?.maxFileSizeBytes,
            maxDurationMillis = audioPolicy?.maxDurationMillis,
            draftDurationMillis = current.audioDraft?.takeIf {
                it.filePath == filePath && it.clientMessageId == clientMessageId
            }?.durationMillis,
            policyEnabled = audioPolicy?.enabled == true,
            unavailableReason = audioPolicy?.unavailableReason,
            invalidState = { error, nonRetryable ->
                current.copy(
                    audioUpload = ChatAudioUploadUiState(error = error, nonRetryable = nonRetryable),
                    error = null,
                    message = null,
                )
            },
            pendingState = { optimisticMessage ->
                current.copy(
                    optimisticMessages = current.optimisticMessages + optimisticMessage,
                    audioUpload = ChatAudioUploadUiState(uploading = true),
                    error = null,
                    message = null,
                    audioDraft = lockedDraft,
                )
            },
            replyTo = lockedReplyTo,
        )
    }

    fun retryFirstChat(
        current: RealsRootUiState.FirstChat,
        localId: String,
    ): RealsRootUiState.FirstChat =
        if (current.hasPendingExitRequest()) {
            current
        } else if (current.chat?.isFirstChatDecisionOnly() == true) {
            current
        } else {
            current.copy(
                optimisticMessages = current.optimisticMessages.withoutOptimisticMessage(localId),
            )
        }

    fun retrySecondChat(
        current: RealsRootUiState.SecondChat,
        localId: String,
    ): RealsRootUiState.SecondChat = current.copy(
        optimisticMessages = current.optimisticMessages.withoutOptimisticMessage(localId),
    )

    /**
     * Retry of a failed Second Chat text message, under the same gates as a new send (busy state and B1
     * writability). Null when refused: the failed message, its content and every draft stay exactly as they are.
     */
    fun prepareSecondChatTextRetry(
        current: RealsRootUiState.SecondChat,
        localId: String,
    ): SecondChatTextRetryPreparation? {
        if (current.loading || current.refreshing || current.sending || current.audioUpload.uploading || current.actionLoading) {
            return null
        }
        if (current.lifecycle.status != null && !current.lifecycle.timingPresentation().writable) return null
        if (current.chat == null) return null
        val failed = current.optimisticMessages.firstOrNull { it.localId == localId } ?: return null
        if (failed.messageType != OptimisticOutgoingMessageType.Text) return null
        return SecondChatTextRetryPreparation(
            pendingState = current.copy(
                optimisticMessages = current.optimisticMessages.markOptimisticMessageSending(localId),
                sending = true,
                error = null,
                message = null,
            ),
            failedMessage = failed,
        )
    }

    fun prepareFirstChatReaction(
        current: RealsRootUiState.FirstChat,
        messageId: String,
    ): ChatReactionPreparation<RealsRootUiState.FirstChat> {
        val cleanMessageId = messageId.trim()
        if (cleanMessageId.isBlank()) return ChatReactionPreparation.Ignored
        if (
            current.loading ||
            current.actionLoading ||
            current.manualBlock.loading ||
            current.hasPendingExitRequest()
        ) {
            return ChatReactionPreparation.Ignored
        }
        val chat = current.chat ?: return ChatReactionPreparation.Ignored
        if (chat.chatType != ChatType.FirstChat || chat.status != ChatStatus.Active) {
            return ChatReactionPreparation.Ignored
        }
        if (chat.isFirstChatDecisionOnly()) return ChatReactionPreparation.Ignored
        if (firstChatLifecycleUiState(chat)?.expired == true) return ChatReactionPreparation.Ignored
        if (!current.messageCanReceiveReaction(cleanMessageId)) return ChatReactionPreparation.Ignored

        return ChatReactionPreparation.Accepted(
            pendingState = current.copy(
                reaction = current.reaction.withPendingReaction(cleanMessageId),
            ),
            chatId = chat.id,
            messageId = cleanMessageId,
        )
    }

    fun prepareSecondChatReaction(
        current: RealsRootUiState.SecondChat,
        messageId: String,
    ): ChatReactionPreparation<RealsRootUiState.SecondChat> {
        val cleanMessageId = messageId.trim()
        if (cleanMessageId.isBlank()) return ChatReactionPreparation.Ignored
        if (
            current.loading ||
            current.actionLoading ||
            current.manualBlock.loading ||
            // Writable, not merely active: a reaction is an ordinary write (B1).
            !current.lifecycle.timingPresentation().writable
        ) {
            return ChatReactionPreparation.Ignored
        }
        val chat = current.chat ?: return ChatReactionPreparation.Ignored
        if (!current.messageCanReceiveReaction(cleanMessageId)) return ChatReactionPreparation.Ignored

        return ChatReactionPreparation.Accepted(
            pendingState = current.copy(
                reaction = current.reaction.withPendingReaction(cleanMessageId),
            ),
            chatId = chat.id,
            messageId = cleanMessageId,
        )
    }

    private fun <T> prepareSend(
        content: String,
        replyDraft: ChatReplyDraft?,
        chatId: String,
        senderId: String,
        invalidState: () -> T,
        pendingState: (OptimisticOutgoingMessage) -> T,
    ): ChatMessageSendPreparation<T> {
        val cleanContent = TextSafety.normalizeMultiline(content, maxLength = 1_000)
        if (cleanContent.isBlank() || TextSafety.containsHtmlLikeMarkup(cleanContent)) {
            return ChatMessageSendPreparation.Rejected(invalidState())
        }

        val optimisticMessage = newOptimisticOutgoingMessage(
            chatId = chatId,
            senderId = senderId,
            content = cleanContent,
            replyTo = replyDraft?.toOptimisticReply(),
        )
        return ChatMessageSendPreparation.Accepted(
            pendingState = pendingState(optimisticMessage),
            cleanContent = cleanContent,
            localId = optimisticMessage.localId,
            replyTo = replyDraft?.toReplyTarget(),
        )
    }

    private fun <T> prepareAudioSend(
        filePath: String,
        clientMessageId: String,
        chatId: String,
        senderId: String,
        maxFileSizeBytes: Long?,
        maxDurationMillis: Long?,
        draftDurationMillis: Long?,
        replyTo: ChatMessageReply?,
        policyEnabled: Boolean,
        unavailableReason: ChatAudioUnavailableReason?,
        invalidState: (ApiError, Boolean) -> T,
        pendingState: (OptimisticOutgoingMessage) -> T,
    ): ChatAudioSendPreparation<T> {
        if (!policyEnabled) {
            return ChatAudioSendPreparation.Rejected(
                invalidState(audioPolicyUnavailableError(unavailableReason), true)
            )
        }
        val file = File(filePath)
        if (clientMessageId.isBlank() || !file.isFile || file.length() <= 0L) {
            return ChatAudioSendPreparation.Rejected(
                invalidState(ApiError.Unexpected("La grabación no es válida."), true)
            )
        }
        if (maxFileSizeBytes != null && file.length() > maxFileSizeBytes) {
            return ChatAudioSendPreparation.Rejected(
                invalidState(ApiError.Unexpected("La grabación supera el tamaño permitido."), true)
            )
        }
        if (draftDurationMillis == null || draftDurationMillis < 1_000L) {
            return ChatAudioSendPreparation.Rejected(
                invalidState(ApiError.Unexpected("La grabación quedó demasiado corta. Intentá nuevamente."), true)
            )
        }
        if (maxDurationMillis != null && draftDurationMillis > maxDurationMillis) {
            return ChatAudioSendPreparation.Rejected(
                invalidState(ApiError.Unexpected("La grabación supera la duración permitida."), true)
            )
        }
        val optimisticMessage = newOptimisticOutgoingAudioMessage(
            chatId = chatId,
            senderId = senderId,
            clientMessageId = clientMessageId,
            durationMillis = draftDurationMillis,
            replyTo = replyTo,
        )
        return ChatAudioSendPreparation.Accepted(
            pendingState = pendingState(optimisticMessage),
            chatId = chatId,
            file = file,
            clientMessageId = clientMessageId,
            replyTo = replyTo?.toReplyTargetOrNull(),
        )
    }

    private fun invalidMessageError(): ApiError =
        ApiError.Unexpected("El mensaje no es válido.")

    private fun audioPolicyUnavailableError(reason: ChatAudioUnavailableReason?): ApiError =
        ApiError.Unexpected(
            when (reason) {
                ChatAudioUnavailableReason.GuidanceRequired ->
                    "Respondan la pregunta actual para habilitar audios."
                ChatAudioUnavailableReason.GuidanceNotAvailable ->
                    "Los audios se habilitarán al avanzar en las preguntas."
                ChatAudioUnavailableReason.LimitReached ->
                    "Ya enviaste el audio disponible en este chat."
                ChatAudioUnavailableReason.WaitingForBoth ->
                    "El audio se habilita cuando ambas personas hayan ingresado."
                ChatAudioUnavailableReason.WaitingDelay ->
                    "El audio todavía no está disponible."
                ChatAudioUnavailableReason.ChatNotWritable ->
                    "Este chat no admite nuevos mensajes."
                ChatAudioUnavailableReason.FeatureDisabled ->
                    "Los audios no están disponibles."
                is ChatAudioUnavailableReason.Unknown,
                null -> "El audio no está disponible en este momento."
            }
        )

    private fun RealsRootUiState.FirstChat.hasPendingExitRequest(): Boolean =
        exitRequests.any { it.status == ChatExitRequestStatus.Pending }

    private fun RealsRootUiState.FirstChat.messageCanReceiveReaction(messageId: String): Boolean =
        messageCanReceiveReaction(
            messageId = messageId,
            currentUserId = session.user.id,
            messages = messages,
            pendingMessageIds = reaction.pendingMessageIds,
        )

    private fun RealsRootUiState.SecondChat.messageCanReceiveReaction(messageId: String): Boolean =
        messageCanReceiveReaction(
            messageId = messageId,
            currentUserId = session.user.id,
            messages = messages,
            pendingMessageIds = reaction.pendingMessageIds,
        )

    private fun messageCanReceiveReaction(
        messageId: String,
        currentUserId: String,
        messages: List<ChatMessage>,
        pendingMessageIds: Set<String>,
    ): Boolean {
        if (messageId in pendingMessageIds) return false
        val message = messages.firstOrNull { it.id == messageId } ?: return false
        if (message.senderId == currentUserId) return false
        if (message.reactionType != null) return false
        if (message.presentation is com.reals.app.domain.model.ChatMessagePresentation.Unsupported) return false
        return messageId in reactableIncomingMessageIds(messages, currentUserId)
    }
}

internal sealed interface ChatMessageSendPreparation<out T> {
    data class Accepted<T>(
        val pendingState: T,
        val cleanContent: String,
        val localId: String,
        val replyTo: com.reals.app.domain.model.ChatReplyTarget?,
    ) : ChatMessageSendPreparation<T>

    data class Rejected<T>(
        val state: T,
    ) : ChatMessageSendPreparation<T>

    data object Ignored : ChatMessageSendPreparation<Nothing>
}

internal sealed interface ChatAudioSendPreparation<out T> {
    data class Accepted<T>(
        val pendingState: T,
        val chatId: String,
        val file: File,
        val clientMessageId: String,
        val replyTo: ChatReplyTarget?,
    ) : ChatAudioSendPreparation<T>

    data class Rejected<T>(
        val state: T,
    ) : ChatAudioSendPreparation<T>

    data object Ignored : ChatAudioSendPreparation<Nothing>
}

internal data class SecondChatTextRetryPreparation(
    val pendingState: RealsRootUiState.SecondChat,
    val failedMessage: OptimisticOutgoingMessage,
)

internal sealed interface ChatReactionPreparation<out T> {
    data class Accepted<T>(
        val pendingState: T,
        val chatId: String,
        val messageId: String,
        val reactionType: ChatMessageReactionType = ChatMessageReactionType.Heart,
    ) : ChatReactionPreparation<T>

    data object Ignored : ChatReactionPreparation<Nothing>
}

internal fun ChatReactionUiState.withPendingReaction(messageId: String): ChatReactionUiState =
    copy(pendingMessageIds = pendingMessageIds + messageId)

internal fun ChatReactionUiState.withoutPendingReaction(messageId: String): ChatReactionUiState =
    copy(pendingMessageIds = pendingMessageIds - messageId)

private fun ChatReplyDraft?.targetsUnavailableAudio(messages: List<ChatMessage>, userId: String): Boolean =
    this is ChatReplyDraft.Message && (messages.any { it.id == targetId && it.withdrawn } ||
        (messageType == ChatMessageType.Audio && senderId != userId &&
            messages.none { it.id == targetId && it.audio?.isUsable == true }))
