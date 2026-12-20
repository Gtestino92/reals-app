package com.reals.app.ui.root

import com.reals.app.data.dto.ChatAudioUrlResponseDto
import com.reals.app.data.repository.ChatRepository
import com.reals.app.domain.model.ChatMessage
import com.reals.app.domain.model.CounterpartAudioAccess
import com.reals.app.domain.usecase.GetChatAudioUrlUseCase
import com.reals.app.domain.usecase.GetChatMessagesUseCase
import com.reals.app.testutil.FakeAuthTokenProvider
import com.reals.app.testutil.FakeRealsApi
import com.reals.app.testutil.TestDtos
import com.reals.app.testutil.backendErrorResponse
import com.reals.app.testutil.testApiExecutor
import com.reals.app.testutil.testJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.encodeToJsonElement
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

/**
 * Targeted audio URL renewal (`GET /api/chats/{chatId}/messages/{messageId}/audio-url`) on [ChatHistoryOwner],
 * with an explicit clock. Request counts are measured on [FakeRealsApi.calls].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatHistoryOwnerAudioRenewalTest {
    private val api = FakeRealsApi()
    private val repository = ChatRepository(api, testJson, FakeAuthTokenProvider(), testApiExecutor(), Dispatchers.Unconfined)
    private val getAudioUrl = GetChatAudioUrlUseCase(repository)
    private var clockMillis = 0L
    private val owner = ChatHistoryOwner { clockMillis }
    private var conflicts = 0

    private suspend fun loadHistory(vararg rows: com.reals.app.data.dto.ChatMessageResponseDto): List<ChatMessage> {
        api.chatMessagesResponse = Response.success(testJson.encodeToJsonElement(rows.toList()))
        val result = owner.read(GetChatMessagesUseCase(repository), {}, {}, USER, CHAT, null)
        return (result as com.reals.app.core.network.ApiResult.Success).value
    }

    /** Sets the injected monotonic clock to [nowMillis] (the request start), then renews. */
    private suspend fun renewal(row: ChatMessage, nowMillis: Long = 0L): ChatAudioRenewal? {
        clockMillis = nowMillis
        return owner.renewAudioUrl(getAudioUrl, {}, { conflicts++ }, USER, CHAT, row)
    }

    private suspend fun renew(row: ChatMessage, nowMillis: Long = 0L): String? = renewal(row, nowMillis)?.url

    private fun renewals() = api.calls.count { it == "getChatAudioUrl" }

    @Test
    fun `renews one counterpart row without a history read`() = runTest {
        val partner = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other")).single()
        val historyReads = api.calls.count { it == "getChatMessages" }

        assertEquals("https://renewed.test/partner", renew(partner))

        assertEquals(1, renewals())
        assertEquals("$CHAT/partner", api.lastPathId)
        assertEquals(historyReads, api.calls.count { it == "getChatMessages" })
        assertEquals(CounterpartAudioAccess.ALLOWED, owner.access)
    }

    @Test
    fun `invalid identities and rows send no request or are refused`() = runTest {
        val rows = loadHistory(
            TestDtos.audioChatMessage("partner", senderId = "other"),
            TestDtos.audioChatMessage("mine"),
            TestDtos.chatMessage("text"),
        )
        val partner = rows.single { it.id == "partner" }
        val text = rows.single { it.id == "text" }

        assertNull(renew(text))
        assertNull(renew(partner.copy(chatSessionId = "chat-2")))
        assertNull(renew(partner.copy(id = " ")))
        assertNull(owner.renewAudioUrl(getAudioUrl, {}, {}, USER, "chat-2", partner.copy(chatSessionId = "chat-2"))?.url)
        assertNull(renew(owner.protect(partner.copy(historyGeneration = null), USER)))
        assertEquals(0, renewals())

        api.chatAudioUrlResponder = { chatId, _ -> Response.success(ChatAudioUrlResponseDto(chatId, "another", "https://x.test/a")) }
        assertNull(renew(rows.single { it.id == "mine" }))
        api.chatAudioUrlResponder = { _, messageId -> Response.success(ChatAudioUrlResponseDto("chat-2", messageId, "https://x.test/a")) }
        assertNull(renew(partner))
        api.chatAudioUrlResponder = { chatId, messageId -> Response.success(ChatAudioUrlResponseDto(chatId, messageId, "javascript:alert(1)")) }
        assertNull(renew(partner, nowMillis = 5_000L))
        assertEquals(3, renewals())
    }

    @Test
    fun `concurrent requests for one audio share a single call`() = runTest {
        val partner = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other")).single()
        val gate = CompletableDeferred<Unit>()
        api.beforeGetChatAudioUrlResponse = { gate.await() }

        val first = async { renew(partner) }
        val second = async { renew(partner) }
        runCurrent()
        gate.complete(Unit)

        assertEquals("https://renewed.test/partner", first.await())
        assertEquals("https://renewed.test/partner", second.await())
        assertEquals(1, renewals())
    }

    @Test
    fun `per message cooldown and rolling window bound the starts`() = runTest {
        val rows = loadHistory(*(1..8).map { TestDtos.audioChatMessage("a$it", senderId = "other") }.toTypedArray())

        assertTrue(renew(rows[0], nowMillis = 0L) != null)
        assertNull(renew(rows[0], nowMillis = 4_999L))
        assertTrue(renew(rows[0], nowMillis = 5_000L) != null)
        (1..4).forEach { assertTrue(renew(rows[it], nowMillis = 10_000L) != null) }
        // Six starts inside 60 s: the seventh is refused without a request.
        assertNull(renew(rows[5], nowMillis = 59_999L))
        assertEquals(6, renewals())
        assertTrue(renew(rows[5], nowMillis = 60_000L) != null)
        assertEquals(7, renewals())
    }

    @Test
    fun `HTTP 429 blocks every renewal until Retry-After then defaults to sixty seconds`() = runTest {
        val rows = loadHistory(
            TestDtos.audioChatMessage("a", senderId = "other"),
            TestDtos.audioChatMessage("b", senderId = "other"),
            TestDtos.audioChatMessage("c", senderId = "other"),
        )
        api.chatAudioUrlResponder = { _, _ -> rateLimited(retryAfter = "30") }

        assertNull(renew(rows[0], nowMillis = 0L))
        api.chatAudioUrlResponder = { chatId, messageId ->
            Response.success(ChatAudioUrlResponseDto(chatId, messageId, "https://renewed.test/$messageId"))
        }
        assertNull(renew(rows[1], nowMillis = 29_999L))
        assertEquals(1, renewals())
        assertTrue(renew(rows[1], nowMillis = 30_000L) != null)

        api.chatAudioUrlResponder = { _, _ -> rateLimited(retryAfter = null) }
        assertNull(renew(rows[2], nowMillis = 40_000L))
        assertNull(renew(rows[0], nowMillis = 99_999L))
        assertEquals(3, renewals())
    }

    @Test
    fun `a delayed 429 counts Retry-After from receipt while the budget stays start based`() = runTest {
        val rows = loadHistory(
            TestDtos.audioChatMessage("a", senderId = "other"),
            TestDtos.audioChatMessage("b", senderId = "other"),
        )
        api.chatAudioUrlResponder = { _, _ -> rateLimited(retryAfter = "30") }
        // Sent at 0, answered at 50 s: the embargo ends at 80 s, not 30 s.
        api.beforeGetChatAudioUrlResponse = { clockMillis = 50_000L }
        assertNull(renew(rows[0], nowMillis = 0L))
        api.beforeGetChatAudioUrlResponse = {}
        api.chatAudioUrlResponder = { chatId, messageId ->
            Response.success(ChatAudioUrlResponseDto(chatId, messageId, "https://renewed.test/$messageId"))
        }

        assertNull(renew(rows[1], nowMillis = 79_999L))
        assertEquals(1, renewals())
        assertEquals("https://renewed.test/b", renew(rows[1], nowMillis = 80_000L))
        // The per-message cooldown is still counted from the start of the 429 request (0 s), so it has passed.
        assertEquals("https://renewed.test/a", renew(rows[0], nowMillis = 80_000L))
        assertEquals(3, renewals())
    }

    @Test
    fun `overlapping 429 responses keep the latest embargo end`() = runTest {
        val rows = loadHistory(
            TestDtos.audioChatMessage("a", senderId = "other"),
            TestDtos.audioChatMessage("b", senderId = "other"),
            TestDtos.audioChatMessage("c", senderId = "other"),
        )
        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        api.chatAudioUrlResponder = { _, messageId -> rateLimited(retryAfter = if (messageId == "a") "30" else "5") }
        api.beforeGetChatAudioUrlResponse = { if (api.lastPathId == "$CHAT/a") gateA.await() else gateB.await() }

        val a = async { renew(rows[0], nowMillis = 0L) }
        runCurrent()
        val b = async { renew(rows[1], nowMillis = 0L) }
        runCurrent()
        clockMillis = 10_000L
        gateA.complete(Unit)
        assertNull(a.await())
        // The shorter, later 429 (12 s + 5 s) cannot shorten the earlier embargo (10 s + 30 s).
        clockMillis = 12_000L
        gateB.complete(Unit)
        assertNull(b.await())

        api.beforeGetChatAudioUrlResponse = {}
        api.chatAudioUrlResponder = { chatId, messageId ->
            Response.success(ChatAudioUrlResponseDto(chatId, messageId, "https://renewed.test/$messageId"))
        }
        assertNull(renew(rows[2], nowMillis = 39_999L))
        assertEquals(2, renewals())
        assertEquals("https://renewed.test/c", renew(rows[2], nowMillis = 40_000L))
    }

    @Test
    fun `a missing Retry-After defaults to sixty seconds from receipt with an exact boundary`() = runTest {
        val rows = loadHistory(TestDtos.audioChatMessage("a", senderId = "other"), TestDtos.audioChatMessage("b", senderId = "other"))
        api.chatAudioUrlResponder = { _, _ -> rateLimited(retryAfter = null) }
        api.beforeGetChatAudioUrlResponse = { clockMillis = 7_000L }
        assertNull(renew(rows[0], nowMillis = 1_000L))
        api.beforeGetChatAudioUrlResponse = {}
        api.chatAudioUrlResponder = { chatId, messageId ->
            Response.success(ChatAudioUrlResponseDto(chatId, messageId, "https://renewed.test/$messageId"))
        }

        assertNull(renew(rows[1], nowMillis = 66_999L))
        assertEquals("https://renewed.test/b", renew(rows[1], nowMillis = 67_000L))
        assertEquals(2, renewals())
    }

    @Test
    fun `an older ALLOWED response cannot undo a newer restriction`() = runTest {
        val partner = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other")).single()
        val gate = CompletableDeferred<Unit>()
        api.beforeGetChatAudioUrlResponse = { gate.await() }

        val pending = async { renew(partner) }
        runCurrent()
        owner.restrict()
        gate.complete(Unit)

        assertNull(pending.await())
        assertEquals(CounterpartAudioAccess.RESTRICTED, owner.access)
        // Once restricted, counterpart audio is not even requested.
        assertNull(renew(partner, nowMillis = 10_000L))
        assertEquals(1, renewals())
    }

    @Test
    fun `withholding during the request discards a counterpart URL`() = runTest {
        val partner = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other")).single()
        val gate = CompletableDeferred<Unit>()
        api.beforeGetChatAudioUrlResponse = { gate.await() }

        val pending = async { renew(partner) }
        runCurrent()
        owner.withholdUntilFreshHistory()
        gate.complete(Unit)

        assertNull(pending.await())
    }

    @Test
    fun `restricted or missing header withdraws counterpart audio but keeps own audio renewable`() = runTest {
        val rows = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other"), TestDtos.audioChatMessage("mine"))
        api.chatAudioUrlHeaders = Headers.Builder().build()

        assertNull(renew(rows.single { it.id == "partner" }))
        assertEquals(CounterpartAudioAccess.UNKNOWN, owner.access)

        api.chatAudioUrlHeaders = Headers.Builder().add("X-Reals-Counterpart-Audio-Access", "RESTRICTED").build()
        assertEquals("https://renewed.test/mine", renew(rows.single { it.id == "mine" }))
        assertEquals(CounterpartAudioAccess.RESTRICTED, owner.access)
    }

    @Test
    fun `blocked pair conflict restricts and schedules lifecycle reconciliation`() = runTest {
        val partner = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other")).single()
        api.chatAudioUrlResponder = { _, _ -> backendErrorResponse(409, "USER_PAIR_BLOCKED") }

        assertNull(renew(partner))

        assertEquals(CounterpartAudioAccess.RESTRICTED, owner.access)
        assertEquals(1, conflicts)
    }

    @Test
    fun `a cancelled renewal applies no access decision and releases waiters`() = runTest {
        val partner = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other")).single()
        val gate = CompletableDeferred<Unit>()
        api.chatAudioUrlHeaders = Headers.Builder().add("X-Reals-Counterpart-Audio-Access", "RESTRICTED").build()
        api.beforeGetChatAudioUrlResponse = { gate.await() }

        val pending = async { renew(partner) }
        val waiter = async { renew(partner) }
        runCurrent()
        pending.cancel()
        gate.complete(Unit)
        runCurrent()

        assertNull(waiter.await())
        assertEquals(CounterpartAudioAccess.ALLOWED, owner.access)
    }

    @Test
    fun `a shared waiter revalidates its row after the leader completes`() = runTest {
        val partner = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other")).single()
        val gate = CompletableDeferred<Unit>()
        api.beforeGetChatAudioUrlResponse = { gate.await() }

        // The leader is validated at completion; access is withheld before the waiter resumes.
        val leader = async { renew(partner).also { owner.withholdUntilFreshHistory() } }
        val waiter = async { renew(partner) }
        runCurrent()
        gate.complete(Unit)

        assertEquals("https://renewed.test/partner", leader.await())
        assertNull(waiter.await())
        assertEquals(1, renewals())
    }

    @Test
    fun `UNKNOWN then fresh ALLOWED history while a renewal and a waiter are outstanding yields nothing`() = runTest {
        val old = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other")).single()
        val gate = CompletableDeferred<Unit>()
        api.beforeGetChatAudioUrlResponse = { gate.await() }

        val leader = async { renew(old) }
        runCurrent()
        owner.withholdUntilFreshHistory()
        val fresh = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other", url = "https://history.test/fresh"))
            .single()
        assertTrue(fresh.historyGeneration != old.historyGeneration)
        // The newly authorized row joins the call issued for the older generation and must not inherit it.
        val waiter = async { renew(fresh) }
        runCurrent()
        gate.complete(Unit)

        assertNull(leader.await())
        assertNull(waiter.await())
        assertEquals(1, renewals())
        api.beforeGetChatAudioUrlResponse = {}
        assertEquals("https://renewed.test/partner", renew(fresh, nowMillis = 5_000L))
    }

    @Test
    fun `a renewal from an older generation is never publishable on a newly authorized row`() = runTest {
        val rows = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other"), TestDtos.audioChatMessage("mine"))
        val old = rows.single { it.id == "partner" }
        val mine = rows.single { it.id == "mine" }
        val oldRenewal = checkNotNull(renewal(old))
        val mineRenewal = checkNotNull(renewal(mine))
        assertTrue(owner.canPublishRenewal(oldRenewal, old))

        owner.withholdUntilFreshHistory()
        val fresh = loadHistory(TestDtos.audioChatMessage("partner", senderId = "other")).single { it.id == "partner" }

        assertFalse(owner.canPublishRenewal(oldRenewal, old))
        assertFalse(owner.canPublishRenewal(oldRenewal, fresh))
        // Own audio is not generation-bound and stays publishable even when counterpart audio is restricted.
        owner.restrict()
        assertTrue(owner.canPublishRenewal(mineRenewal, mine))
        assertFalse(owner.canPublishRenewal(oldRenewal, fresh))
    }

    private fun rateLimited(retryAfter: String?): Response<ChatAudioUrlResponseDto> {
        val body = """{"code":"RATE_LIMIT_EXCEEDED","error":"RATE_LIMIT_EXCEEDED","message":"slow down"}"""
            .toResponseBody("application/json".toMediaType())
        val raw = okhttp3.Response.Builder()
            .code(429)
            .message("Too Many Requests")
            .protocol(Protocol.HTTP_1_1)
            .request(Request.Builder().url("http://localhost/").build())
            .apply { if (retryAfter != null) header("Retry-After", retryAfter) }
            .build()
        return Response.error(body, raw)
    }

    private companion object {
        const val USER = "user-1"
        const val CHAT = "chat-1"
    }
}
