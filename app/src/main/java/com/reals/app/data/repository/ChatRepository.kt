package com.reals.app.data.repository

import com.reals.app.core.network.ApiExecutor
import com.reals.app.core.network.ApiResult
import com.reals.app.core.network.map
import com.reals.app.data.api.AuthTokenProvider
import com.reals.app.data.api.RealsApi
import com.reals.app.data.dto.ChatExitRequestCreateRequestDto
import com.reals.app.data.dto.ChatMessageResponseDto
import com.reals.app.data.dto.ChatMessagesResponseDto
import com.reals.app.data.dto.ChatSafetyCancellationRequestDto
import com.reals.app.data.dto.PutMessageReactionRequestDto
import com.reals.app.data.dto.SecondChatCompletionDecisionRequestDto
import com.reals.app.data.dto.SendMessageRequestDto
import com.reals.app.data.dto.SendMessageReplyToRequestDto
import com.reals.app.data.mapper.toDomain
import com.reals.app.domain.model.Chat
import com.reals.app.domain.model.ChatAudioUrl
import com.reals.app.domain.model.ChatReplyTarget
import com.reals.app.domain.model.CounterpartAudioAccess
import com.reals.app.domain.model.SecondChatCompletionDecision
import com.reals.app.domain.model.ChatExitOutcome
import com.reals.app.domain.model.ChatExitReason
import com.reals.app.domain.model.ChatExitRequest
import com.reals.app.domain.model.ChatMessage
import com.reals.app.domain.model.ChatMessageReactionType
import com.reals.app.domain.model.FirstChatGuidance
import com.reals.app.domain.model.SecondChatStatus
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.serialization.SerializationException
import retrofit2.Response

private fun okhttp3.Headers.counterpartAudioAccess(): CounterpartAudioAccess =
    when (values("X-Reals-Counterpart-Audio-Access").singleOrNull()) {
        "ALLOWED" -> CounterpartAudioAccess.ALLOWED
        "RESTRICTED" -> CounterpartAudioAccess.RESTRICTED
        else -> CounterpartAudioAccess.UNKNOWN
    }

class ChatRepository(
    private val api: RealsApi,
    private val json: Json,
    tokenProvider: AuthTokenProvider,
    apiExecutor: ApiExecutor,
    private val historyDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AuthenticatedRepository(tokenProvider, apiExecutor) {
    private companion object {
        const val CHAT_MESSAGES_PAGE_LIMIT = 500
    }

    suspend fun getChat(chatId: String): ApiResult<Chat> =
        authorizedCall { authorization -> api.getChat(authorization, chatId) }
            .map { it.toDomain() }

    suspend fun getSecondChatForConnection(connectionId: String): ApiResult<Chat> =
        authorizedCall { authorization -> api.getSecondChatForConnection(authorization, connectionId) }
            .map { it.toDomain() }

    suspend fun getSecondChatStatus(connectionId: String): ApiResult<SecondChatStatus> =
        authorizedCall { authorization -> api.getSecondChatStatus(authorization, connectionId) }
            .map { it.toDomain() }

    suspend fun joinSecondChat(connectionId: String): ApiResult<SecondChatStatus> =
        authorizedCall { authorization -> api.joinSecondChat(authorization, connectionId) }
            .map { it.toDomain() }

    suspend fun createSecondChatNoShowClaim(connectionId: String): ApiResult<SecondChatStatus> =
        authorizedCall { authorization -> api.createSecondChatNoShowClaim(authorization, connectionId) }
            .map { it.toDomain() }

    suspend fun createSecondChatCompletionRequest(connectionId: String): ApiResult<SecondChatStatus> =
        authorizedCall { authorization -> api.createSecondChatCompletionRequest(authorization, connectionId) }
            .map { it.toDomain() }

    suspend fun decideSecondChatCompletionRequest(
        connectionId: String,
        requestId: String,
        decision: SecondChatCompletionDecision,
    ): ApiResult<SecondChatStatus> =
        authorizedCall { authorization ->
            api.decideSecondChatCompletionRequest(
                authorization = authorization,
                connectionId = connectionId,
                requestId = requestId,
                body = SecondChatCompletionDecisionRequestDto(decision.rawValue),
            )
        }.map { it.toDomain() }

    suspend fun createSecondChatInactivityClaim(connectionId: String): ApiResult<SecondChatStatus> =
        authorizedCall { authorization -> api.createSecondChatInactivityClaim(authorization, connectionId) }
            .map { it.toDomain() }

    suspend fun dismissSecondChatForConnection(connectionId: String): ApiResult<Boolean> =
        authorizedCall { authorization -> api.dismissSecondChatForConnection(authorization, connectionId) }
            .map { it.dismissed }

    suspend fun getMessages(
        chatId: String,
        afterMessageId: String? = null,
        onAccess: (CounterpartAudioAccess) -> Unit,
    ): ApiResult<List<ChatMessage>> = authorizedCall { authorization ->
        val response = api.getChatMessages(
            authorization, chatId, afterMessageId, afterMessageId, CHAT_MESSAGES_PAGE_LIMIT,
        )
        if (!response.isSuccessful) {
            Response.error(checkNotNull(response.errorBody()), response.raw())
        } else {
            response.body().use { body ->
                currentCoroutineContext().ensureActive()
                onAccess(response.headers().counterpartAudioAccess())
                val messages = withContext(historyDispatcher) {
                    val payload = checkNotNull(body).string()
                    try {
                        json.parseToJsonElement(payload).toMessageDtos().map { it.toDomain() }
                    } catch (_: IllegalArgumentException) {
                        // Serialization exceptions may include excerpts containing a signed URL.
                        throw SerializationException("Respuesta de mensajes inválida.")
                    }
                }
                Response.success(messages)
            }
        }
    }

    /**
     * One participant audio read URL (`GET .../messages/{messageId}/audio-url`). [onAccess] receives the
     * `X-Reals-Counterpart-Audio-Access` header of a successful response only; the URL is never logged.
     */
    suspend fun getAudioUrl(
        chatId: String,
        messageId: String,
        onAccess: (CounterpartAudioAccess) -> Unit,
    ): ApiResult<ChatAudioUrl> = authorizedCall { authorization ->
        val response = api.getChatAudioUrl(authorization, chatId, messageId)
        if (response.isSuccessful) {
            currentCoroutineContext().ensureActive()
            onAccess(response.headers().counterpartAudioAccess())
        }
        response
    }.map { ChatAudioUrl(chatId = it.chatId, messageId = it.messageId, url = it.url) }

    suspend fun sendMessage(
        chatId: String,
        content: String,
        clientMessageId: String,
        replyTo: ChatReplyTarget? = null,
    ): ApiResult<ChatMessage> =
        authorizedCall { authorization ->
            api.sendChatMessage(
                authorization = authorization,
                chatId = chatId,
                body = SendMessageRequestDto(
                    clientMessageId = clientMessageId,
                    content = content,
                    replyTo = replyTo?.toRequestDto(),
                ),
            )
        }.map { it.toDomain() }

    suspend fun sendAudioMessage(
        chatId: String,
        file: File,
        clientMessageId: String,
        replyTo: ChatReplyTarget? = null,
    ): ApiResult<ChatMessage> =
        authorizedCall { authorization ->
            val textPlain = "text/plain".toMediaType()

            api.sendChatAudioMessage(
                authorization = authorization,
                chatId = chatId,
                file = MultipartBody.Part.createFormData(
                    name = "file",
                    filename = file.name.ensureM4aExtension(),
                    body = file.asRequestBody(CHAT_AUDIO_MEDIA_TYPE.toMediaType()),
                ),
                clientMessageId = clientMessageId.toRequestBody(textPlain),
                replyToType = replyTo
                    ?.type
                    ?.rawValue
                    ?.toRequestBody(textPlain),
                replyToTargetId = replyTo
                    ?.targetId
                    ?.toRequestBody(textPlain),
            )
        }.map { it.toDomain() }
    
    suspend fun putMessageReaction(
        chatId: String,
        messageId: String,
        reactionType: ChatMessageReactionType,
    ): ApiResult<ChatMessage> =
        authorizedCall { authorization ->
            api.putChatMessageReaction(
                authorization = authorization,
                chatId = chatId,
                messageId = messageId,
                body = PutMessageReactionRequestDto(reactionType.rawValue),
            )
        }.map { it.toDomain() }

    suspend fun requestNextFirstChatGuidanceQuestion(chatId: String): ApiResult<FirstChatGuidance> =
        authorizedCall { authorization ->
            api.requestNextFirstChatGuidanceQuestion(
                authorization = authorization,
                chatId = chatId,
            )
        }.map { it.toDomain() }

    suspend fun getExitRequests(chatId: String): ApiResult<List<ChatExitRequest>> =
        authorizedCall { authorization -> api.getChatExitRequests(authorization, chatId) }
            .map { requests -> requests.map { it.toDomain() } }

    suspend fun requestMutualExit(
        chatId: String,
        reason: ChatExitReason?,
        details: String?,
    ): ApiResult<ChatExitRequest> =
        authorizedCall { authorization ->
            api.requestChatExit(
                authorization = authorization,
                chatId = chatId,
                body = exitBody(reason, details),
            )
        }.map { it.toDomain() }

    suspend fun acceptExitRequest(chatId: String, exitRequestId: String): ApiResult<ChatExitOutcome> =
        authorizedCall { authorization -> api.acceptChatExitRequest(authorization, chatId, exitRequestId) }
            .map { it.toDomain() }

    suspend fun rejectExitRequest(chatId: String, exitRequestId: String): ApiResult<ChatExitOutcome> =
        authorizedCall { authorization -> api.rejectChatExitRequest(authorization, chatId, exitRequestId) }
            .map { it.toDomain() }

    suspend fun timeoutExitRequest(chatId: String, exitRequestId: String): ApiResult<ChatExitOutcome> =
        authorizedCall { authorization -> api.timeoutChatExitRequest(authorization, chatId, exitRequestId) }
            .map { it.toDomain() }

    suspend fun cancelChat(
        chatId: String,
        reason: ChatExitReason?,
        details: String?,
    ): ApiResult<ChatExitOutcome> =
        authorizedCall { authorization ->
            api.cancelChat(
                authorization = authorization,
                chatId = chatId,
                body = exitBody(reason, details),
            )
        }.map { it.toDomain() }

    suspend fun safetyCancelChat(
        chatId: String,
        reason: ChatExitReason,
        details: String,
        blockUser: Boolean,
    ): ApiResult<ChatExitOutcome> =
        authorizedCall { authorization ->
            api.safetyCancelChat(
                authorization = authorization,
                chatId = chatId,
                body = ChatSafetyCancellationRequestDto(
                    reason = reason.rawValue,
                    details = details.trim(),
                    blockUser = blockUser,
                ),
            )
        }.map { it.toDomain() }

    private fun exitBody(reason: ChatExitReason?, details: String?): ChatExitRequestCreateRequestDto =
        ChatExitRequestCreateRequestDto(
            reason = reason?.rawValue,
            details = details?.trim()?.ifBlank { null },
        )

    private fun JsonElement.toMessageDtos(): List<ChatMessageResponseDto> =
        if (this is JsonArray) {
            json.decodeFromJsonElement<List<ChatMessageResponseDto>>(this)
        } else {
            json.decodeFromJsonElement<ChatMessagesResponseDto>(this).messages
        }
}

private const val CHAT_AUDIO_MEDIA_TYPE = "audio/mp4"

private fun ChatReplyTarget.toRequestDto(): SendMessageReplyToRequestDto =
    SendMessageReplyToRequestDto(
        type = type.rawValue,
        targetId = targetId,
    )

private fun String.ensureM4aExtension(): String =
    if (endsWith(".m4a", ignoreCase = true)) this else "$this.m4a"
