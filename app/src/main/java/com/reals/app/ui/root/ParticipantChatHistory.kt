package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.core.network.ApiResult
import com.reals.app.core.network.isUserPairBlocked
import com.reals.app.core.network.map
import com.reals.app.domain.model.ChatMessage
import com.reals.app.domain.model.ChatMessageType
import com.reals.app.domain.model.ChatStatus
import com.reals.app.domain.model.CounterpartAudioAccess
import com.reals.app.domain.usecase.GetChatAudioUrlUseCase
import com.reals.app.domain.usecase.GetChatMessagesUseCase
import com.reals.app.ui.chat.firstChatLifecycleUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Confined to the coordinator caller (Main). Each chat entry owns a new instance.
// Playback listeners are attached only for the lifetime of the composed session.
class ChatHistoryOwner(
    /** Monotonic milliseconds for the audio-renewal bounds; injectable for deterministic tests. */
    private val monotonicClock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    internal var access = CounterpartAudioAccess.UNKNOWN
        private set
    private val withdrawalListeners = mutableSetOf<() -> Unit>()
    private var generation = 0L
    private var participant: Pair<String, String>? = null
    private var needsBoundedRead = false
    internal var lifecycleRefreshScheduled = false
    private val audioRenewals = mutableMapOf<String, CompletableDeferred<ChatAudioRenewal?>>()
    private val lastAudioRenewalStart = mutableMapOf<String, Long>()
    private val audioRenewalStarts = ArrayDeque<Long>()
    private var audioRenewalRetryAtMillis = Long.MIN_VALUE

    internal fun observeWithdrawal(listener: () -> Unit): () -> Unit {
        withdrawalListeners.add(listener)
        return { withdrawalListeners.remove(listener) }
    }

    internal fun recheckPlayback() {
        withdrawalListeners.toList().forEach { it() }
    }

    internal fun withholdUntilFreshHistory() {
        if (access == CounterpartAudioAccess.RESTRICTED) return
        generation++
        access = CounterpartAudioAccess.UNKNOWN
        needsBoundedRead = true
        recheckPlayback()
    }

    internal fun restrict() {
        if (access == CounterpartAudioAccess.RESTRICTED) return
        access = CounterpartAudioAccess.RESTRICTED
        recheckPlayback()
    }

    internal suspend fun <T> observeResult(result: ApiResult<T>, onChanged: (ChatHistoryOwner) -> Unit): ApiResult<T> {
        currentCoroutineContext().ensureActive()
        if (result is ApiResult.Failure && result.error.isBlockedMediaConflict()) {
            restrict()
            onChanged(this)
        }
        return result
    }

    internal suspend fun read(
        getMessages: GetChatMessagesUseCase,
        onChanged: (ChatHistoryOwner) -> Unit,
        onMediaConflict: (ChatHistoryOwner) -> Unit,
        userId: String,
        chatId: String,
        afterMessageId: String? = null,
    ): ApiResult<List<ChatMessage>> {
        val identity = userId to chatId
        if (participant == null) participant = identity
        if (participant != identity) throw CancellationException("Obsolete chat history")
        val started = generation
        var authorizedGeneration: Long? = null
        val cursor = afterMessageId.takeUnless { needsBoundedRead && access == CounterpartAudioAccess.ALLOWED }
        val result = getMessages(chatId, cursor) { observed ->
            if (access != CounterpartAudioAccess.RESTRICTED) {
                val previous = access
                when (observed) {
                    CounterpartAudioAccess.UNKNOWN -> {
                        withholdUntilFreshHistory()
                    }
                    CounterpartAudioAccess.RESTRICTED -> restrict()
                    CounterpartAudioAccess.ALLOWED -> if (started == generation) {
                        access = observed
                        authorizedGeneration = generation
                    }
                }
                if (previous != access) onChanged(this)
            }
        }
        observeResult(result, onChanged)
        if (result is ApiResult.Failure && result.error.isBlockedMediaConflict()) onMediaConflict(this)
        return result.map { rows ->
            if (authorizedGeneration == generation && cursor == null) needsBoundedRead = false
            rows.filter { it.chatSessionId == chatId }.map { row ->
                if (row.senderId == userId || row.messageType != ChatMessageType.Audio) row
                else protect(row.copy(historyGeneration = authorizedGeneration), userId)
            }
        }
    }

    /**
     * Renews the read URL of one displayed audio row with `GET .../messages/{messageId}/audio-url`, for playback
     * recovery only (never preventive, never a history read). Concurrent requests for the same message share one
     * call; each message waits [AUDIO_RENEWAL_MESSAGE_COOLDOWN_MILLIS] between starts, at most
     * [AUDIO_RENEWAL_MAX_STARTS] starts per [AUDIO_RENEWAL_WINDOW_MILLIS] (both counted from request start), and a
     * 429 blocks every renewal until its `Retry-After` (default 60 s) counted from the response's receipt, so a
     * slow response does not shorten the embargo; overlapping 429s keep the latest end. There is no retry loop here; the playback controller allows one recovery per
     * attempt.
     *
     * The access header can only withdraw: RESTRICTED restricts and a missing header withholds counterpart audio
     * until a fresh history read, while ALLOWED never reauthorizes, so an older ALLOWED cannot undo a newer
     * restriction. Counterpart URLs are returned only while access stayed ALLOWED in the generation that issued the
     * row and the request. A caller that joined a shared call revalidates its own row after awaiting it. The result
     * carries that ownership to publication ([canPublishRenewal]). Returns null on any doubt; the caller still checks
     * screen ownership before installing.
     */
    internal suspend fun renewAudioUrl(
        getAudioUrl: GetChatAudioUrlUseCase,
        onChanged: (ChatHistoryOwner) -> Unit,
        onMediaConflict: (ChatHistoryOwner) -> Unit,
        userId: String,
        chatId: String,
        row: ChatMessage,
    ): ChatAudioRenewal? {
        val messageId = row.id
        if (messageId.isBlank() || chatId.isBlank() || row.chatSessionId != chatId) return null
        if (row.messageType != ChatMessageType.Audio || row.withdrawn) return null
        if (participant != null && participant != userId to chatId) return null
        val counterpart = row.senderId != userId
        if (counterpart && (access != CounterpartAudioAccess.ALLOWED || row.historyGeneration != generation)) return null
        // The shared result was validated for the leader's row when it completed; this caller resumes later and
        // may hold a row of another generation, so it is checked again here.
        audioRenewals[messageId]?.let { shared -> return shared.await()?.takeIf { canPublishRenewal(it, row) } }
        val monotonicNowMillis = monotonicClock()
        if (monotonicNowMillis < audioRenewalRetryAtMillis) return null
        lastAudioRenewalStart[messageId]?.let { if (monotonicNowMillis - it < AUDIO_RENEWAL_MESSAGE_COOLDOWN_MILLIS) return null }
        while (audioRenewalStarts.isNotEmpty() && monotonicNowMillis - audioRenewalStarts.first() >= AUDIO_RENEWAL_WINDOW_MILLIS) {
            audioRenewalStarts.removeFirst()
        }
        if (audioRenewalStarts.size >= AUDIO_RENEWAL_MAX_STARTS) return null
        audioRenewalStarts.addLast(monotonicNowMillis)
        lastAudioRenewalStart[messageId] = monotonicNowMillis
        val shared = CompletableDeferred<ChatAudioRenewal?>()
        audioRenewals[messageId] = shared
        var renewed: ChatAudioRenewal? = null
        try {
            val started = generation
            val result = getAudioUrl(chatId, messageId) { observed ->
                val previous = access
                when (observed) {
                    CounterpartAudioAccess.RESTRICTED -> restrict()
                    CounterpartAudioAccess.UNKNOWN -> withholdUntilFreshHistory()
                    CounterpartAudioAccess.ALLOWED -> Unit
                }
                if (previous != access) onChanged(this)
            }
            observeResult(result, onChanged)
            when (result) {
                is ApiResult.Failure -> {
                    if (result.error.isBlockedMediaConflict()) onMediaConflict(this)
                    val error = result.error
                    if (error is ApiError.Backend && error.statusCode == 429) {
                        val waitMillis = (error.retryAfterSeconds ?: AUDIO_RENEWAL_DEFAULT_RETRY_AFTER_SECONDS) * 1_000L
                        val receivedAtMillis = monotonicClock()
                        audioRenewalRetryAtMillis = maxOf(audioRenewalRetryAtMillis, receivedAtMillis + waitMillis)
                    }
                }
                is ApiResult.Success -> {
                    val response = result.value
                    val authorized = !counterpart ||
                        (access == CounterpartAudioAccess.ALLOWED && generation == started && row.historyGeneration == generation)
                    if (response.chatId == chatId && response.messageId == messageId && authorized &&
                        response.url.isPlayableAudioUrl()
                    ) {
                        renewed = ChatAudioRenewal(
                            messageId = messageId,
                            url = response.url,
                            counterpart = counterpart,
                            ownerGeneration = started,
                            rowGeneration = row.historyGeneration,
                        )
                    }
                }
            }
            return renewed
        } finally {
            shared.complete(renewed)
            if (audioRenewals[messageId] === shared) audioRenewals.remove(messageId)
        }
    }

    /**
     * Whether [renewal] may still be installed on, or returned for, [row]: the same message and row generation and,
     * for counterpart audio, access still ALLOWED in the generation that issued both the row and the renewal.
     * Synchronous, so the caller checks it immediately before publishing.
     */
    internal fun canPublishRenewal(renewal: ChatAudioRenewal, row: ChatMessage): Boolean {
        if (row.id != renewal.messageId || row.withdrawn || row.historyGeneration != renewal.rowGeneration) return false
        if (!renewal.counterpart) return true
        return access == CounterpartAudioAccess.ALLOWED &&
            generation == renewal.ownerGeneration &&
            row.historyGeneration == generation
    }

    internal fun protect(row: ChatMessage, userId: String): ChatMessage {
        if (row.messageType != ChatMessageType.Audio || row.senderId == userId) return row
        if (access == CounterpartAudioAccess.ALLOWED && row.historyGeneration == generation) return row
        return ChatMessage(
            id = row.id, senderId = row.senderId, chatSessionId = row.chatSessionId,
            messageType = row.messageType, sentAt = row.sentAt, withdrawn = true,
        )
    }
}

/** A renewed URL with the ownership it was issued under; never persisted or logged. */
internal data class ChatAudioRenewal(
    val messageId: String,
    val url: String,
    val counterpart: Boolean,
    val ownerGeneration: Long,
    val rowGeneration: Long?,
)

internal const val AUDIO_RENEWAL_MESSAGE_COOLDOWN_MILLIS = 5_000L
internal const val AUDIO_RENEWAL_WINDOW_MILLIS = 60_000L
internal const val AUDIO_RENEWAL_MAX_STARTS = 6
internal const val AUDIO_RENEWAL_DEFAULT_RETRY_AFTER_SECONDS = 60L

private fun String.isPlayableAudioUrl(): Boolean =
    isNotBlank() && (startsWith("https://") || startsWith("http://"))

internal fun RealsRootUiState.FirstChat.canPlayHistory(): Boolean =
    chat?.status?.isOpenFirstChatStatus() == true &&
        firstChatLifecycleUiState(chat)?.expired != true

internal fun RealsRootUiState.SecondChat.canPlayHistory(): Boolean {
    val current = chat ?: return false
    val status = lifecycle.status ?: return false
    if (status.chatId != current.id || current.status != status.chatStatus) return false
    if (current.status == ChatStatus.Active) return !lifecycle.timingPresentation().locallyExpired
    return lifecycle.remainingReadOnlyMillis()?.let { it > 0 } == true
}

internal fun SecondChatLifecycleUiState.remainingReadOnlyMillis(nowMillis: Long = System.currentTimeMillis()): Long? {
    val current = status ?: return null
    if (current.chatStatus !in setOf(ChatStatus.Finished, ChatStatus.Expired, ChatStatus.Abandoned)) return null
    val until = current.readOnlyUntil ?: return null
    return current.remainingMillisFromServerSnapshot(until, statusReceivedAtMillis ?: return null, nowMillis)
}

internal fun ApiError.isBlockedMediaConflict(): Boolean =
    this is ApiError.Backend && statusCode == 409 && isUserPairBlocked()

internal val RealsRootUiState.chatHistoryOwner: ChatHistoryOwner?
    get() = when (this) {
        is RealsRootUiState.FirstChat -> historyOwner
        is RealsRootUiState.SecondChat -> historyOwner
        else -> null
    }

// Sender and message type are immutable for a confirmed ID. In particular an
// acknowledgement cannot reclassify a withdrawn partner row as our own audio.
private fun ChatHistoryOwner.protectRows(
    rows: List<ChatMessage>,
    displayed: List<ChatMessage>,
    userId: String,
): List<ChatMessage> {
    val previous = displayed.associateBy { it.id }
    return rows.map { row ->
        val known = previous[row.id]
        val candidate = if (known != null && (row.senderId != known.senderId || row.messageType != known.messageType)) {
            known
        } else row
        val protected = protect(candidate, userId)
        // Preserve a freshly recovered source when a coordinator carries an older generation.
        if (protected.withdrawn && known?.audio != null) protect(known, userId) else protected
    }
}

internal fun RealsRootUiState.protectChatHistory(displayed: RealsRootUiState? = null): RealsRootUiState = when (this) {
    is RealsRootUiState.FirstChat -> copy(
        counterpartAudioAccess = historyOwner.access,
        messages = historyOwner.protectRows(messages, (displayed as? RealsRootUiState.FirstChat)?.messages.orEmpty(), session.user.id),
    )
    is RealsRootUiState.SecondChat -> copy(
        counterpartAudioAccess = historyOwner.access,
        messages = historyOwner.protectRows(messages, (displayed as? RealsRootUiState.SecondChat)?.messages.orEmpty(), session.user.id),
    )
    else -> this
}
