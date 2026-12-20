package com.reals.app.ui.root

import com.reals.app.data.mapper.toDomain
import com.reals.app.domain.model.ChatExitReason
import com.reals.app.domain.model.ChatStatus
import com.reals.app.domain.model.SecondChatCompletionDecision
import com.reals.app.domain.model.SecondChatResolutionRequest
import com.reals.app.domain.model.SecondChatResolutionRequestType
import com.reals.app.domain.model.SecondChatStatus
import com.reals.app.testutil.FakeRealsApi
import com.reals.app.testutil.TestDomain
import com.reals.app.testutil.TestDtos
import com.reals.app.testutil.backendErrorResponse
import java.time.Instant
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class SecondChatTimingPresentationTest {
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
    fun `joined active second chat before warning window is genuinely active`() {
        val presentation = lifecycle(
            serverTime = "2026-06-18T21:00:00Z",
            absoluteExpiresAt = "2026-06-18T21:11:00Z",
            receivedAtMillis = 1_000L,
        ).timingPresentation(nowMillis = 1_000L)

        assertTrue(presentation.genuinelyActive)
        assertFalse(presentation.locallyExpired)
        assertFalse(presentation.showAbsoluteExpiryWarning)
    }

    @Test
    fun `joined active second chat warns throughout final ten minutes`() {
        fun warningAt(nowMillis: Long): Boolean = lifecycle(
            serverTime = "2026-06-18T21:00:00Z",
            absoluteExpiresAt = "2026-06-18T21:11:00Z",
            receivedAtMillis = 1_000L,
        ).timingPresentation(nowMillis = nowMillis).showAbsoluteExpiryWarning

        assertFalse(warningAt(1_000L))
        assertTrue(warningAt(61_000L))
        assertTrue(warningAt(301_000L))
        assertTrue(warningAt(361_000L))
        assertTrue(warningAt(421_000L))
    }

    @Test
    fun `joined active second chat at absolute deadline is locally expired`() {
        val lifecycle = lifecycle(
            serverTime = "2026-06-18T21:00:00Z",
            absoluteExpiresAt = "2026-06-18T21:10:00Z",
            receivedAtMillis = 1_000L,
        )

        val presentation = lifecycle.timingPresentation(nowMillis = 601_000L)

        assertTrue(presentation.locallyExpired)
        assertFalse(presentation.genuinelyActive)
    }

    @Test
    fun `server synchronized remaining time decreases with local elapsed time`() {
        val status = status(
            serverTime = "2026-06-18T21:00:00Z",
            absoluteExpiresAt = "2026-06-18T21:30:00Z",
        )

        val initial = status.remainingMillisFromServerSnapshot(
            targetTime = status.absoluteExpiresAt,
            statusReceivedAtMillis = 1_000L,
            nowMillis = 1_000L,
        )
        val later = status.remainingMillisFromServerSnapshot(
            targetTime = status.absoluteExpiresAt,
            statusReceivedAtMillis = 1_000L,
            nowMillis = 61_000L,
        )

        assertEquals(1_800_000L, initial)
        assertEquals(1_740_000L, later)
    }

    @Test
    fun `pending unjoined second chat before scheduled time presents not available yet`() {
        withDefaultTimeZone("UTC") {
            val presentation = status(
                serverTime = "2026-06-18T20:59:00Z",
                absoluteExpiresAt = "2026-06-18T23:00:00Z",
                scheduledAt = "2026-06-18T21:00:00Z",
                entryClosesAt = "2026-06-18T21:20:00Z",
                canJoin = false,
                myAttendanceStatus = "PENDING",
                chatId = null,
                chatStatus = null,
            ).entryAvailabilityPresentation(
                statusReceivedAtMillis = 1_000L,
                nowMillis = 1_000L,
            )

            assertEquals(SecondChatEntryAvailabilityState.BeforeStart, presentation?.state)
            assertEquals("Todavía no está disponible", presentation?.title)
            assertEquals("El segundo chat abre a las 21:00.", presentation?.message)
        }
    }

    @Test
    fun `pending unjoined second chat after entry closes presents expired entry`() {
        val presentation = status(
            serverTime = "2026-06-18T21:21:00Z",
            absoluteExpiresAt = "2026-06-18T23:00:00Z",
            scheduledAt = "2026-06-18T21:00:00Z",
            entryClosesAt = "2026-06-18T21:20:00Z",
            canJoin = false,
            myAttendanceStatus = "PENDING",
            chatId = null,
            chatStatus = null,
        ).entryAvailabilityPresentation(
            statusReceivedAtMillis = 1_000L,
            nowMillis = 1_000L,
        )

        assertEquals(SecondChatEntryAvailabilityState.EntryClosed, presentation?.state)
        assertEquals("Segundo chat vencido", presentation?.title)
        assertEquals("La ventana para entrar terminó.", presentation?.message)
    }

    @Test
    fun `no show second chat after entry closes without chat presents expired entry`() {
        val presentation = status(
            serverTime = "2026-06-18T21:21:00Z",
            absoluteExpiresAt = "2026-06-18T23:00:00Z",
            scheduledAt = "2026-06-18T21:00:00Z",
            entryClosesAt = "2026-06-18T21:20:00Z",
            canJoin = false,
            myAttendanceStatus = "NO_SHOW",
            chatId = null,
            chatStatus = null,
        ).entryAvailabilityPresentation(
            statusReceivedAtMillis = 1_000L,
            nowMillis = 1_000L,
        )

        assertEquals(SecondChatEntryAvailabilityState.EntryClosed, presentation?.state)
        assertEquals("Segundo chat vencido", presentation?.title)
        assertEquals("La ventana para entrar terminó.", presentation?.message)
    }

    @Test
    fun `pending second chat inside entry window remains joinable`() {
        val presentation = status(
            serverTime = "2026-06-18T21:05:00Z",
            absoluteExpiresAt = "2026-06-18T23:00:00Z",
            scheduledAt = "2026-06-18T21:00:00Z",
            entryClosesAt = "2026-06-18T21:20:00Z",
            canJoin = true,
            myAttendanceStatus = "PENDING",
            chatId = null,
            chatStatus = null,
        ).entryAvailabilityPresentation(
            statusReceivedAtMillis = 1_000L,
            nowMillis = 1_000L,
        )

        assertEquals(SecondChatEntryAvailabilityState.Joinable, presentation?.state)
    }

    @Test
    fun `on time and late attendance are joined after entry closes`() {
        listOf("ON_TIME", "LATE").forEach { attendance ->
            val presentation = status(
                serverTime = "2026-06-18T21:21:00Z",
                absoluteExpiresAt = "2026-06-18T23:00:00Z",
                scheduledAt = "2026-06-18T21:00:00Z",
                entryClosesAt = "2026-06-18T21:20:00Z",
                canJoin = false,
                myAttendanceStatus = attendance,
                chatId = "chat-1",
                chatStatus = "ACTIVE",
            ).entryAvailabilityPresentation(
                statusReceivedAtMillis = 1_000L,
                nowMillis = 1_000L,
            )

            assertEquals(SecondChatEntryAvailabilityState.Joined, presentation?.state)
        }
    }

    @Test
    fun `unknown attendance after cutoff falls back unavailable`() {
        val presentation = status(
            serverTime = "2026-06-18T21:21:00Z",
            absoluteExpiresAt = "2026-06-18T23:00:00Z",
            scheduledAt = "2026-06-18T21:00:00Z",
            entryClosesAt = "2026-06-18T21:20:00Z",
            canJoin = false,
            myAttendanceStatus = "NEW_STATUS",
            chatId = null,
            chatStatus = null,
        ).entryAvailabilityPresentation(
            statusReceivedAtMillis = 1_000L,
            nowMillis = 1_000L,
        )

        assertEquals(SecondChatEntryAvailabilityState.Unavailable, presentation?.state)
        assertEquals("Segundo chat no disponible", presentation?.title)
    }

    @Test
    fun `return home after partner cutoff stays locked before entry closes`() {
        val canReturn = status(
            serverTime = "2026-06-18T21:19:59Z",
            absoluteExpiresAt = "2026-06-18T23:00:00Z",
            myAttendanceStatus = "ON_TIME",
            partnerAttendanceStatus = "PENDING",
        ).canReturnHomeAfterPartnerEntryCutoff(
            statusReceivedAtMillis = 1_000L,
            nowMillis = 1_000L,
        )

        assertFalse(canReturn)
    }

    @Test
    fun `return home after partner cutoff unlocks exactly at entry closes`() {
        val canReturn = status(
            serverTime = "2026-06-18T21:20:00Z",
            absoluteExpiresAt = "2026-06-18T23:00:00Z",
            myAttendanceStatus = "ON_TIME",
            partnerAttendanceStatus = "PENDING",
        ).canReturnHomeAfterPartnerEntryCutoff(
            statusReceivedAtMillis = 1_000L,
            nowMillis = 1_000L,
        )

        assertTrue(canReturn)
    }

    @Test
    fun `return home after partner cutoff unlocks late attendee after entry closes`() {
        val canReturn = status(
            serverTime = "2026-06-18T21:21:00Z",
            absoluteExpiresAt = "2026-06-18T23:00:00Z",
            myAttendanceStatus = "LATE",
            partnerAttendanceStatus = "PENDING",
        ).canReturnHomeAfterPartnerEntryCutoff(
            statusReceivedAtMillis = 1_000L,
            nowMillis = 1_000L,
        )

        assertTrue(canReturn)
    }

    @Test
    fun `return home after partner cutoff unlocks when partner is no show`() {
        val canReturn = status(
            serverTime = "2026-06-18T21:21:00Z",
            absoluteExpiresAt = "2026-06-18T23:00:00Z",
            myAttendanceStatus = "ON_TIME",
            partnerAttendanceStatus = "NO_SHOW",
        ).canReturnHomeAfterPartnerEntryCutoff(
            statusReceivedAtMillis = 1_000L,
            nowMillis = 1_000L,
        )

        assertTrue(canReturn)
    }

    @Test
    fun `return home after partner cutoff stays locked when partner joined`() {
        listOf("ON_TIME", "LATE").forEach { partnerAttendance ->
            val canReturn = status(
                serverTime = "2026-06-18T21:21:00Z",
                absoluteExpiresAt = "2026-06-18T23:00:00Z",
                myAttendanceStatus = "ON_TIME",
                partnerAttendanceStatus = partnerAttendance,
            ).canReturnHomeAfterPartnerEntryCutoff(
                statusReceivedAtMillis = 1_000L,
                nowMillis = 1_000L,
            )

            assertFalse(canReturn)
        }
    }

    @Test
    fun `return home after partner cutoff does not apply when current user never joined`() {
        listOf("PENDING", "NO_SHOW").forEach { myAttendance ->
            val canReturn = status(
                serverTime = "2026-06-18T21:21:00Z",
                absoluteExpiresAt = "2026-06-18T23:00:00Z",
                myAttendanceStatus = myAttendance,
                partnerAttendanceStatus = "ON_TIME",
            ).canReturnHomeAfterPartnerEntryCutoff(
                statusReceivedAtMillis = 1_000L,
                nowMillis = 1_000L,
            )

            assertFalse(canReturn)
        }
    }

    @Test
    fun `return home after partner cutoff fails closed for invalid entry cutoff`() {
        val canReturn = status(
            serverTime = "2026-06-18T21:21:00Z",
            absoluteExpiresAt = "2026-06-18T23:00:00Z",
            entryClosesAt = "not-a-date",
            myAttendanceStatus = "ON_TIME",
            partnerAttendanceStatus = "PENDING",
        ).canReturnHomeAfterPartnerEntryCutoff(
            statusReceivedAtMillis = 1_000L,
            nowMillis = 1_000L,
        )

        assertFalse(canReturn)
    }

    @Test
    fun `return home after partner cutoff uses synchronized server elapsed time`() {
        val canReturn = status(
            serverTime = "2026-06-18T21:19:50Z",
            absoluteExpiresAt = "2026-06-18T23:00:00Z",
            entryClosesAt = "2026-06-18T21:20:00Z",
            myAttendanceStatus = "ON_TIME",
            partnerAttendanceStatus = "PENDING",
        ).canReturnHomeAfterPartnerEntryCutoff(
            statusReceivedAtMillis = 1_000L,
            nowMillis = 11_000L,
        )

        assertTrue(canReturn)
    }

    @Test
    fun `replacing snapshot resets elapsed origin`() {
        val oldLifecycle = lifecycle(
            serverTime = "2026-06-18T21:00:00Z",
            absoluteExpiresAt = "2026-06-18T21:10:00Z",
            receivedAtMillis = 1_000L,
        )
        val freshLifecycle = oldLifecycle.withStatusSnapshot(
            ReceivedSecondChatStatus(
                status = status(
                    serverTime = "2026-06-18T21:09:00Z",
                    absoluteExpiresAt = "2026-06-18T21:10:00Z",
                ),
                receivedAtMillis = 61_000L,
            )
        )

        assertEquals(60_000L, freshLifecycle.timingPresentation(nowMillis = 61_000L).remainingMillis)
    }

    @Test
    fun `resolution presentation exposes completion action from backend flag`() {
        val presentation = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            canRequestMutualCompletion = true,
        ).resolutionPresentation(currentUserId = "user-1", nowMillis = 1_000L)

        assertEquals("Finalizar de com\u00fan acuerdo", presentation.createCompletion?.label)
        assertTrue(presentation.createCompletion?.enabled == true)
        assertNull(presentation.activeRequest)
    }

    @Test
    fun `completion cooldown suppresses creation action and can request refresh at expiry`() {
        val lifecycle = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            canRequestMutualCompletion = true,
            mutualCompletionCooldownUntil = "2026-06-18T21:10:10Z",
        )

        val coolingDown = lifecycle.resolutionPresentation(
            currentUserId = "user-1",
            nowMillis = 1_000L,
        )
        val ended = lifecycle.resolutionPresentation(
            currentUserId = "user-1",
            nowMillis = 11_000L,
        )

        assertNull(coolingDown.createCompletion)
        assertEquals(10_000L, coolingDown.completionCooldown?.remainingMillis)
        assertNull(ended.createCompletion)
        assertEquals("completion-cooldown:2026-06-18T21:10:10Z", ended.completionCooldown?.refreshKey)
    }

    @Test
    fun `resolution presentation exposes inactivity action from backend flag`() {
        val presentation = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            canClaimPartnerInactivity = true,
        ).resolutionPresentation(currentUserId = "user-1", nowMillis = 1_000L)

        assertEquals("La otra persona no respondi\u00f3", presentation.createInactivityClaim?.label)
        assertTrue(presentation.createInactivityClaim?.enabled == true)
    }

    @Test
    fun `active resolution request suppresses new creation actions`() {
        val request = TestDtos.secondChatResolutionRequest(
            type = "MUTUAL_COMPLETION",
            expiresAt = "2026-06-18T21:11:00Z",
        ).toDomain()

        val presentation = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            canRequestMutualCompletion = true,
            canClaimPartnerInactivity = true,
            activeResolutionRequest = request,
        ).resolutionPresentation(currentUserId = "user-1", nowMillis = 1_000L)

        assertNull(presentation.createCompletion)
        assertNull(presentation.createInactivityClaim)
        assertEquals("request-1", presentation.activeRequest?.requestId)
    }

    @Test
    fun `pending mutual completion renders requester and responder roles distinctly`() {
        val request = TestDtos.secondChatResolutionRequest(
            type = "MUTUAL_COMPLETION",
            requesterUserId = "user-1",
            responderUserId = "user-2",
            expiresAt = "2026-06-18T21:11:00Z",
        ).toDomain()
        val lifecycle = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            activeResolutionRequest = request,
        )

        val requester = lifecycle.resolutionPresentation("user-1", nowMillis = 1_000L).activeRequest
        val responder = lifecycle.resolutionPresentation("user-2", nowMillis = 1_000L).activeRequest

        assertEquals(SecondChatResolutionRole.Requester, requester?.role)
        assertFalse(requester?.showAcceptRejectControls == true)
        assertEquals(SecondChatResolutionRole.Responder, responder?.role)
        assertTrue(responder?.showAcceptRejectControls == true)
        assertTrue(responder?.controlsEnabled == true)
    }

    @Test
    fun `locally expired mutual completion disables decision controls and requests refresh`() {
        val request = TestDtos.secondChatResolutionRequest(
            id = "completion-1",
            type = "MUTUAL_COMPLETION",
            requesterUserId = "user-1",
            responderUserId = "user-2",
            expiresAt = "2026-06-18T21:11:00Z",
        ).toDomain()

        val activeRequest = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            activeResolutionRequest = request,
        ).resolutionPresentation("user-2", nowMillis = 61_000L).activeRequest

        assertTrue(activeRequest?.locallyExpired == true)
        assertFalse(activeRequest?.controlsEnabled == true)
        assertEquals("resolution:completion-1:2026-06-18T21:11:00Z", activeRequest?.refreshKey)
    }

    @Test
    fun `pending inactivity renders requester and responder roles distinctly`() {
        val request = TestDtos.secondChatResolutionRequest(
            type = "PARTNER_INACTIVITY",
            requesterUserId = "user-1",
            responderUserId = "user-2",
            expiresAt = "2026-06-18T21:11:00Z",
        ).toDomain()
        val lifecycle = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            activeResolutionRequest = request,
        )

        val requester = lifecycle.resolutionPresentation("user-1", nowMillis = 1_000L).activeRequest
        val responder = lifecycle.resolutionPresentation("user-2", nowMillis = 1_000L).activeRequest

        assertEquals(SecondChatResolutionRole.Requester, requester?.role)
        assertFalse(requester?.showAcceptRejectControls == true)
        assertEquals(SecondChatResolutionRole.Responder, responder?.role)
        assertTrue(responder?.message?.contains("Respond\u00e9 antes") == true)
        assertFalse(responder?.showAcceptRejectControls == true)
    }

    @Test
    fun `mutual completion expired at receipt stops blocking and shows requester cooldown`() {
        // Equality belongs to expiry: expiresAt == serverTime is expired (backend `!expiresAt.isAfter(now)`).
        val request = TestDtos.secondChatResolutionRequest(
            id = "completion-1",
            type = "MUTUAL_COMPLETION",
            requesterUserId = "user-1",
            responderUserId = "user-2",
            expiresAt = "2026-06-18T21:10:00Z",
        ).toDomain()
        val requesterView = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            activeResolutionRequest = request,
            mutualCompletionCooldownUntil = "2026-06-18T21:11:00Z",
            canClaimPartnerInactivity = true,
        )
        val responderView = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            activeResolutionRequest = request,
            canRequestMutualCompletion = true,
        )

        val requester = requesterView.resolutionPresentation("user-1", nowMillis = 1_000L)
        val responder = responderView.resolutionPresentation("user-2", nowMillis = 1_000L)

        assertTrue(requesterView.status!!.isExpiredMutualCompletionAtReceipt())
        assertFalse(requesterView.status!!.hasBlockingResolutionRequest())
        assertNull(requester.activeRequest)
        assertNull(requester.createCompletion)
        assertEquals(60_000L, requester.completionCooldown?.remainingMillis)
        assertTrue(requester.createInactivityClaim?.enabled == true)
        assertNull(responder.activeRequest)
        assertTrue(responder.createCompletion?.enabled == true)
        assertTrue(requesterView.timingPresentation(1_000L).writable)
    }

    @Test
    fun `live mutual completion one second before expiry still blocks and keeps the responder prompt`() {
        val request = TestDtos.secondChatResolutionRequest(
            type = "MUTUAL_COMPLETION",
            requesterUserId = "user-1",
            responderUserId = "user-2",
            expiresAt = "2026-06-18T21:10:01Z",
        ).toDomain()
        val view = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            activeResolutionRequest = request,
        )

        assertTrue(view.status!!.hasBlockingResolutionRequest())
        assertTrue(view.resolutionPresentation("user-2", nowMillis = 1_000L).activeRequest?.controlsEnabled == true)
    }

    @Test
    fun `elapsed terminal claims and inactivity deadline pause writes without ending the active chat`() {
        val inactivityClaim = TestDtos.secondChatResolutionRequest(
            type = "PARTNER_INACTIVITY",
            expiresAt = "2026-06-18T21:10:30Z",
        ).toDomain()
        val noShowClaim = TestDtos.secondChatResolutionRequest(
            type = "PARTNER_NO_SHOW",
            expiresAt = "2026-06-18T21:10:30Z",
        ).toDomain()
        fun timing(
            nowMillis: Long,
            claim: SecondChatResolutionRequest? = null,
            noShow: SecondChatResolutionRequest? = null,
            inactivityClosesAt: String? = null,
            lastMessageSenderId: String? = "user-1",
        ) = lifecycle(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            activeResolutionRequest = claim,
            activeNoShowClaim = noShow,
            inactivityClosesAt = inactivityClosesAt,
            lastMessageSenderId = lastMessageSenderId,
        ).timingPresentation(nowMillis)

        // Live claim: still writable (a new message cancels it).
        assertTrue(timing(nowMillis = 30_999L, claim = inactivityClaim).writable)
        // Local time advancing past the claim deadline after receipt.
        val elapsed = timing(nowMillis = 31_000L, claim = inactivityClaim)
        assertTrue(elapsed.genuinelyActive)
        assertFalse(elapsed.writable)
        assertFalse(timing(nowMillis = 31_000L, noShow = noShowClaim).writable)
        // Automatic inactivity applies only once a message exists.
        assertTrue(timing(nowMillis = 30_999L, inactivityClosesAt = "2026-06-18T21:10:30Z").writable)
        assertFalse(timing(nowMillis = 31_000L, inactivityClosesAt = "2026-06-18T21:10:30Z").writable)
        assertTrue(
            timing(nowMillis = 31_000L, inactivityClosesAt = "2026-06-18T21:10:30Z", lastMessageSenderId = null).writable
        )
    }

    @Test
    fun `terminal read only status exposes no resolution actions`() {
        val presentation = lifecycle(
            chatStatus = "FINISHED",
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            receivedAtMillis = 1_000L,
            readOnlyUntil = "2026-06-18T23:00:00Z",
            canRequestMutualCompletion = true,
            canClaimPartnerInactivity = true,
        ).resolutionPresentation(currentUserId = "user-1", nowMillis = 1_000L)

        assertNull(presentation.createCompletion)
        assertNull(presentation.createInactivityClaim)
        assertNull(presentation.activeRequest)
    }

    @Test
    fun `initial load installs status with matching receipt timestamp`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus().copy(serverTime = "2026-06-18T21:02:00Z")
            )
        }
        val coordinator = coordinator(api, mutableListOf(123L))

        val result = coordinator.load(
            session = TestDomain.session(),
            connectionId = "connection-1",
            matchId = "match-1",
            partnerName = "Alex",
            joinIfAllowed = false,
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals("2026-06-18T21:02:00Z", state.lifecycle.status?.serverTime)
        assertEquals(123L, state.lifecycle.statusReceivedAtMillis)
    }

    @Test
    fun `refresh installs status with matching receipt timestamp`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus().copy(serverTime = "2026-06-18T21:03:00Z")
            )
        }
        val coordinator = coordinator(api, mutableListOf(456L))

        val result = coordinator.refresh(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T23:00:00Z",
                    receivedAtMillis = 111L,
                )
            ),
            silent = true,
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals("2026-06-18T21:03:00Z", state.lifecycle.status?.serverTime)
        assertEquals(456L, state.lifecycle.statusReceivedAtMillis)
    }

    @Test
    fun `join success installs join status with its own receipt timestamp`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            secondChatStatusResponseQueue = mutableListOf(
                Response.success(
                    TestDtos.secondChatStatus(
                        chatId = null,
                        myAttendanceStatus = "PENDING",
                        canJoin = true,
                    ).copy(serverTime = "2026-06-18T21:00:00Z")
                ),
                Response.success(
                    TestDtos.secondChatStatus().copy(serverTime = "2026-06-18T21:01:00Z")
                ),
            )
        }
        val coordinator = coordinator(api, mutableListOf(100L, 200L))

        val result = coordinator.load(
            session = TestDomain.session(),
            connectionId = "connection-1",
            matchId = "match-1",
            partnerName = "Alex",
            joinIfAllowed = true,
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals("2026-06-18T21:01:00Z", state.lifecycle.status?.serverTime)
        assertEquals(200L, state.lifecycle.statusReceivedAtMillis)
    }

    @Test
    fun `join failure preserves initial status snapshot`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            secondChatStatusResponseQueue = mutableListOf(
                Response.success(
                    TestDtos.secondChatStatus(
                        chatId = null,
                        myAttendanceStatus = "PENDING",
                        canJoin = true,
                    ).copy(serverTime = "2026-06-18T21:00:00Z")
                ),
                backendErrorResponse(409, "SECOND_CHAT_ENTRY_CLOSED"),
            )
        }
        val coordinator = coordinator(api, mutableListOf(100L))

        val result = coordinator.load(
            session = TestDomain.session(),
            connectionId = "connection-1",
            matchId = "match-1",
            partnerName = "Alex",
            joinIfAllowed = true,
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals("2026-06-18T21:00:00Z", state.lifecycle.status?.serverTime)
        assertEquals(100L, state.lifecycle.statusReceivedAtMillis)
        assertFalse(state.lifecycle.joining)
    }

    @Test
    fun `stale home race does not join when status says entry closed`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus(
                    chatId = null,
                    myAttendanceStatus = "PENDING",
                    canJoin = false,
                    chatStatus = null,
                    serverTime = "2026-06-18T21:21:00Z",
                )
            )
        }
        val coordinator = coordinator(api, mutableListOf(100L))

        val result = coordinator.load(
            session = TestDomain.session(),
            connectionId = "connection-1",
            matchId = "match-1",
            partnerName = "Alex",
            joinIfAllowed = true,
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals(null, state.chat)
        assertEquals(SecondChatEntryAvailabilityState.EntryClosed, state.lifecycle.status?.entryAvailabilityPresentation(100L, 100L)?.state)
        assertFalse(api.calls.contains("joinSecondChat"))
    }

    @Test
    fun `no show claim success installs returned status snapshot`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus().copy(serverTime = "2026-06-18T21:04:00Z")
            )
        }
        val coordinator = coordinator(api, mutableListOf(777L))

        val result = coordinator.createNoShowClaim(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T23:00:00Z",
                    receivedAtMillis = 111L,
                    canClaimPartnerNoShow = true,
                )
            ),
            onPending = {},
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals("2026-06-18T21:04:00Z", state.lifecycle.status?.serverTime)
        assertEquals(777L, state.lifecycle.statusReceivedAtMillis)
    }

    @Test
    fun `creating completion installs returned status snapshot`() = runTest(dispatcher) {
        val request = TestDtos.secondChatResolutionRequest(
            type = "MUTUAL_COMPLETION",
            expiresAt = "2026-06-18T21:11:00Z",
        )
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus(
                    activeResolutionRequest = request,
                    serverTime = "2026-06-18T21:10:01Z",
                )
            )
        }
        val coordinator = coordinator(api, mutableListOf(999L, 1_000L))

        val result = coordinator.createCompletionRequest(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = 111L,
                    canRequestMutualCompletion = true,
                )
            ),
            onPending = {},
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals("2026-06-18T21:10:01Z", state.lifecycle.status?.serverTime)
        assertEquals(1_000L, state.lifecycle.statusReceivedAtMillis)
        assertEquals("request-1", state.lifecycle.status?.activeResolutionRequest?.id)
    }

    @Test
    fun `completion request after an expired request is sent because the backend permits it`() = runTest(dispatcher) {
        val expired = TestDtos.secondChatResolutionRequest(
            type = "MUTUAL_COMPLETION",
            requesterUserId = "user-2",
            responderUserId = "user-1",
            expiresAt = "2026-06-18T21:10:00Z",
        ).toDomain()
        val api = FakeRealsApi()
        val coordinator = coordinator(api, mutableListOf(1_000L, 1_001L, 1_002L))

        coordinator.createCompletionRequest(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = 1_000L,
                    activeResolutionRequest = expired,
                    canRequestMutualCompletion = true,
                )
            ),
            onPending = {},
        )

        assertEquals("createSecondChatCompletionRequest", api.calls.first())
    }

    @Test
    fun `live completion request blocks new completion and inactivity claims locally`() = runTest(dispatcher) {
        val live = TestDtos.secondChatResolutionRequest(
            type = "MUTUAL_COMPLETION",
            expiresAt = "2026-06-18T21:10:30Z",
        ).toDomain()
        val api = FakeRealsApi()
        val coordinator = coordinator(api, mutableListOf(1_000L, 1_000L))
        val current = secondChatState(
            lifecycle = lifecycle(
                serverTime = "2026-06-18T21:10:00Z",
                absoluteExpiresAt = "2026-06-18T22:00:00Z",
                receivedAtMillis = 1_000L,
                activeResolutionRequest = live,
                // Inconsistent permissive flags must not bypass a live request.
                canRequestMutualCompletion = true,
                canClaimPartnerInactivity = true,
            )
        )

        coordinator.createCompletionRequest(current, onPending = {})
        coordinator.createInactivityClaim(current, onPending = {})

        assertTrue(api.calls.isEmpty())
    }

    @Test
    fun `actions and sends are refused while an elapsed claim pauses writes`() = runTest(dispatcher) {
        val elapsedClaim = TestDtos.secondChatResolutionRequest(
            type = "PARTNER_INACTIVITY",
            expiresAt = "2026-06-18T21:10:30Z",
        ).toDomain()
        val api = FakeRealsApi()
        // Received before the claim deadline; local time then advances past it.
        val coordinator = coordinator(api, mutableListOf(31_000L))
        fun state(receivedAtMillis: Long) = secondChatState(
            lifecycle = lifecycle(
                serverTime = "2026-06-18T21:10:00Z",
                absoluteExpiresAt = "2026-06-18T22:00:00Z",
                receivedAtMillis = receivedAtMillis,
                activeResolutionRequest = elapsedClaim,
                canRequestMutualCompletion = true,
            )
        )

        coordinator.createCompletionRequest(state(receivedAtMillis = 1_000L), onPending = {})

        assertTrue(api.calls.isEmpty())
        // The send gate reads the wall clock: received 31 s ago, i.e. 1 s after the claim deadline.
        assertEquals(
            ChatMessageSendPreparation.Ignored,
            ChatMessageActionHandler.prepareSecondChatSend(state(System.currentTimeMillis() - 31_000L), "hola"),
        )
        assertTrue(
            ChatMessageActionHandler.prepareSecondChatSend(state(System.currentTimeMillis()), "hola")
                is ChatMessageSendPreparation.Accepted
        )
    }

    @Test
    fun `writable predicate pauses at exact claim no-show and inactivity deadlines but not for expired completion`() {
        fun writable(
            request: SecondChatResolutionRequest? = null,
            noShow: SecondChatResolutionRequest? = null,
            inactivityClosesAt: String? = null,
            nowMillis: Long = 5_000L,
        ) = status(
            serverTime = "2026-06-18T21:10:00Z",
            absoluteExpiresAt = "2026-06-18T22:00:00Z",
            activeResolutionRequest = request,
            activeNoShowClaim = noShow,
            inactivityClosesAt = inactivityClosesAt,
        ).secondChatTimingPresentation(statusReceivedAtMillis = 5_000L, nowMillis = nowMillis).writable

        fun claim(type: String, expiresAt: String) =
            TestDtos.secondChatResolutionRequest(type = type, expiresAt = expiresAt).toDomain()

        assertTrue(writable())
        // Deadline equal to the synchronized now: due, so writes pause.
        assertFalse(writable(request = claim("PARTNER_INACTIVITY", "2026-06-18T21:10:00Z")))
        assertFalse(writable(noShow = claim("PARTNER_NO_SHOW", "2026-06-18T21:10:00Z")))
        assertFalse(writable(inactivityClosesAt = "2026-06-18T21:10:00Z"))
        // One millisecond before each deadline: still writable.
        assertTrue(writable(request = claim("PARTNER_INACTIVITY", "2026-06-18T21:10:00.001Z")))
        assertTrue(writable(noShow = claim("PARTNER_NO_SHOW", "2026-06-18T21:10:00.001Z")))
        assertTrue(writable(inactivityClosesAt = "2026-06-18T21:10:00.001Z"))
        // ... and due once local time reaches it.
        assertFalse(writable(inactivityClosesAt = "2026-06-18T21:10:00.001Z", nowMillis = 5_001L))
        // An expired mutual-completion request never pauses writes.
        assertTrue(writable(request = claim("MUTUAL_COMPLETION", "2026-06-18T21:10:00Z")))
    }

    @Test
    fun `send reaction and failed text retry share the writable gate`() {
        for (case in WriteCase.entries) {
            val state = writeCaseState(case)
            val expected = case == WriteCase.Healthy || case == WriteCase.ExpiredCompletion
            assertEquals(
                "send $case",
                expected,
                ChatMessageActionHandler.prepareSecondChatSend(state, "hola") is ChatMessageSendPreparation.Accepted,
            )
            assertEquals(
                "reaction $case",
                expected,
                ChatMessageActionHandler.prepareSecondChatReaction(state, "partner") is ChatReactionPreparation.Accepted,
            )
            assertEquals("retry $case", expected, ChatMessageActionHandler.prepareSecondChatTextRetry(state, "failed-1") != null)
        }
    }

    @Test
    fun `refused retry and reaction leave the failed message and state untouched and send nothing`() =
        runTest(dispatcher) {
            for (case in listOf(WriteCase.ClaimDueAtEquality, WriteCase.InactivityDueAtEquality)) {
                val api = FakeRealsApi()
                val vm = viewModel(api)
                val state = writeCaseState(case)
                vm.setState(state)

                vm.retrySecondChatMessage("failed-1")
                assertFalse(vm.reactToSecondChatMessage("partner"))
                advanceUntilIdle()

                assertTrue(vm.uiState.value === state)
                assertEquals(
                    OutgoingMessageDeliveryState.Failed,
                    (vm.uiState.value as RealsRootUiState.SecondChat).optimisticMessages.single().deliveryState,
                )
                assertTrue(api.calls.isEmpty())
            }
        }

    @Test
    fun `healthy retry sends the failed text once`() = runTest(dispatcher) {
        val api = FakeRealsApi()
        val vm = viewModel(api)
        vm.setState(writeCaseState(WriteCase.Healthy))

        vm.retrySecondChatMessage("failed-1")
        vm.retrySecondChatMessage("failed-1")
        advanceUntilIdle()

        assertEquals(1, api.calls.count { it == "sendChatMessage" })
    }

    @Test
    fun `lifecycle 409 on a reaction reconciles through one guarded status refresh`() = runTest(dispatcher) {
        for ((code, refreshes) in listOf(
            "SECOND_CHAT_EXPIRED" to true,
            "CHAT_NOT_AVAILABLE" to true,
            "CHAT_MESSAGE_REACTION_NOT_AVAILABLE" to false,
        )) {
            val api = FakeRealsApi().apply {
                chatMessageReactionResponse = backendErrorResponse(409, code)
                chatMessagesResponse = Response.success(TestDtos.chatMessagesArrayPayload(emptyList()))
            }
            val vm = viewModel(api)
            vm.setState(writeCaseState(WriteCase.Healthy))

            assertTrue(vm.reactToSecondChatMessage("partner"))
            advanceUntilIdle()

            assertEquals(code, if (refreshes) 1 else 0, api.calls.count { it == "getSecondChatStatus" })
            val latest = vm.uiState.value as RealsRootUiState.SecondChat
            assertTrue(code, latest.reaction.pendingMessageIds.isEmpty())
        }
    }

    @Test
    fun `lifecycle 409 for a replaced chat instance sends no refresh`() = runTest(dispatcher) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val api = FakeRealsApi().apply {
            chatMessageReactionResponse = backendErrorResponse(409, "SECOND_CHAT_EXPIRED")
            beforePutChatMessageReactionResponse = { gate.await() }
        }
        val vm = viewModel(api)
        vm.setState(writeCaseState(WriteCase.Healthy))

        assertTrue(vm.reactToSecondChatMessage("partner"))
        advanceUntilIdle()
        vm.setState(writeCaseState(WriteCase.Healthy).copy(connectionId = "connection-2"))
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(0, api.calls.count { it == "getSecondChatStatus" })
    }

    @Test
    fun `completion request answered with a reconciled terminal outcome installs it without a pending request`() =
        runTest(dispatcher) {
            val api = FakeRealsApi().apply {
                secondChatStatusResponseQueue = mutableListOf(
                    Response.success(
                        TestDtos.secondChatStatus(
                            activeResolutionRequest = null,
                            chatStatus = "EXPIRED",
                            endedReason = "ABSOLUTE_TIMEOUT",
                            readOnlyUntil = "2026-06-19T21:10:00Z",
                            serverTime = "2026-06-18T22:00:00Z",
                        )
                    )
                )
                chatResponse = Response.success(
                    TestDtos.chat(status = "EXPIRED").copy(chatType = "SECOND_CHAT", readOnlyUntil = "2026-06-19T21:10:00Z")
                )
            }
            val coordinator = coordinator(api, mutableListOf(1_000L, 2_000L, 2_001L))

            val result = coordinator.createCompletionRequest(
                current = secondChatState(
                    lifecycle = lifecycle(
                        serverTime = "2026-06-18T21:10:00Z",
                        absoluteExpiresAt = "2026-06-18T22:00:00Z",
                        receivedAtMillis = 1_000L,
                        canRequestMutualCompletion = true,
                    )
                ),
                onPending = {},
            )

            val state = (result as SecondChatLoadResult.Show).state
            assertEquals(ChatStatus.Expired, state.lifecycle.status?.chatStatus)
            assertNull(state.lifecycle.status?.activeResolutionRequest)
            assertFalse(state.lifecycle.timingPresentation(2_000L).genuinelyActive)
            assertEquals(1, api.calls.count { it == "createSecondChatCompletionRequest" })
        }

    @Test
    fun `accepting completion installs returned terminal snapshot`() = runTest(dispatcher) {
        val request = TestDtos.secondChatResolutionRequest(
            id = "completion-1",
            type = "MUTUAL_COMPLETION",
            requesterUserId = "user-2",
            responderUserId = "user-1",
            expiresAt = "2026-06-18T21:11:00Z",
        )
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus(
                    chatStatus = "FINISHED",
                    endedReason = "SECOND_CHAT_MUTUAL_COMPLETION",
                    readOnlyUntil = "2026-06-18T22:00:00Z",
                    activeResolutionRequest = null,
                    serverTime = "2026-06-18T21:10:30Z",
                )
            )
            chatResponse = Response.success(
                TestDtos.chat(status = "FINISHED").copy(chatType = "SECOND_CHAT")
            )
        }
        val coordinator = coordinator(api, mutableListOf(1_200L, 1_200L, 1_201L))

        val result = coordinator.decideCompletionRequest(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = 111L,
                    activeResolutionRequest = request.toDomain(),
                )
            ),
            requestId = "completion-1",
            decision = SecondChatCompletionDecision.Accepted,
            onPending = {},
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals(ChatStatus.Finished, state.lifecycle.status?.chatStatus)
        assertEquals(1_201L, state.lifecycle.statusReceivedAtMillis)
        assertEquals("ACCEPTED", api.completionDecisionBody?.decision)
    }

    @Test
    fun `rejecting completion installs active snapshot with cooldown`() = runTest(dispatcher) {
        val request = TestDtos.secondChatResolutionRequest(
            id = "completion-1",
            type = "MUTUAL_COMPLETION",
            requesterUserId = "user-2",
            responderUserId = "user-1",
            expiresAt = "2026-06-18T21:11:00Z",
        )
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus(
                    activeResolutionRequest = null,
                    mutualCompletionCooldownUntil = "2026-06-18T21:11:30Z",
                    serverTime = "2026-06-18T21:10:30Z",
                )
            )
        }
        val coordinator = coordinator(api, mutableListOf(1_300L, 1_300L, 1_301L))

        val result = coordinator.decideCompletionRequest(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = 111L,
                    activeResolutionRequest = request.toDomain(),
                )
            ),
            requestId = "completion-1",
            decision = SecondChatCompletionDecision.Rejected,
            onPending = {},
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals(ChatStatus.Active, state.lifecycle.status?.chatStatus)
        assertNull(state.lifecycle.status?.activeResolutionRequest)
        assertEquals("2026-06-18T21:11:30Z", state.lifecycle.status?.mutualCompletionCooldownUntil)
        assertEquals(1_301L, state.lifecycle.statusReceivedAtMillis)
        assertEquals("REJECTED", api.completionDecisionBody?.decision)
    }

    @Test
    fun `creating inactivity claim installs returned snapshot`() = runTest(dispatcher) {
        val request = TestDtos.secondChatResolutionRequest(
            type = "PARTNER_INACTIVITY",
            expiresAt = "2026-06-18T21:11:00Z",
        )
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus(
                    activeResolutionRequest = request,
                    serverTime = "2026-06-18T21:10:10Z",
                )
            )
        }
        val coordinator = coordinator(api, mutableListOf(1_400L, 1_401L))

        val result = coordinator.createInactivityClaim(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = 111L,
                    canClaimPartnerInactivity = true,
                )
            ),
            onPending = {},
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals(SecondChatResolutionRequestType.PartnerInactivity, state.lifecycle.status?.activeResolutionRequest?.type)
        assertEquals(1_401L, state.lifecycle.statusReceivedAtMillis)
    }

    @Test
    fun `failed stale completion action refreshes authoritative status`() = runTest(dispatcher) {
        val refreshedRequest = TestDtos.secondChatResolutionRequest(
            type = "MUTUAL_COMPLETION",
            requesterUserId = "user-2",
            responderUserId = "user-1",
            expiresAt = "2026-06-18T21:11:00Z",
        )
        val api = FakeRealsApi().apply {
            secondChatStatusResponseQueue = mutableListOf(
                backendErrorResponse(409, "SECOND_CHAT_COMPLETION_REQUEST_ALREADY_PENDING"),
                Response.success(
                    TestDtos.secondChatStatus(
                        activeResolutionRequest = refreshedRequest,
                        serverTime = "2026-06-18T21:10:05Z",
                    )
                ),
            )
        }
        val coordinator = coordinator(api, mutableListOf(1_500L, 1_501L))

        val result = coordinator.createCompletionRequest(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = 111L,
                    canRequestMutualCompletion = true,
                )
            ),
            onPending = {},
        )

        val state = (result as SecondChatLoadResult.Show).state
        assertEquals("request-1", state.lifecycle.status?.activeResolutionRequest?.id)
        assertEquals(1_501L, state.lifecycle.statusReceivedAtMillis)
        assertEquals(listOf("createSecondChatCompletionRequest", "getSecondChatStatus", "getChat", "getChatMessages"), api.calls)
        assertTrue(state.error is com.reals.app.core.network.ApiError.Backend)
    }

    @Test
    fun `post message status success captures receipt before later requests`() = runTest(dispatcher) {
        var localClock = 2_000L
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus().copy(serverTime = "2026-06-18T21:05:00Z")
            )
            beforeGetChatMessagesResponse = { localClock = 9_000L }
            beforeGetChatResponse = { localClock = 9_000L }
        }
        val coordinator = SecondChatCoordinator(
            dependencies = rootViewModelTestDependencies(api).secondChat,
            nowMillis = { localClock },
        )

        val state = coordinator.sendMessage(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T23:00:00Z",
                    receivedAtMillis = 1_000L,
                )
            ),
            cleanContent = "hola",
            localId = "local-1",
        )

        assertEquals("2026-06-18T21:05:00Z", state.lifecycle.status?.serverTime)
        assertEquals(2_000L, state.lifecycle.statusReceivedAtMillis)
    }

    @Test
    fun `post message status without pending completion removes request immediately`() = runTest(dispatcher) {
        val request = TestDtos.secondChatResolutionRequest(
            type = "MUTUAL_COMPLETION",
            expiresAt = "2026-06-18T21:11:00Z",
        ).toDomain()
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus(
                    activeResolutionRequest = null,
                    serverTime = "2026-06-18T21:10:20Z",
                )
            )
        }
        val coordinator = coordinator(api, mutableListOf(2_200L))

        val state = coordinator.sendMessage(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = 111L,
                    activeResolutionRequest = request,
                )
            ),
            cleanContent = "hola",
            localId = "local-1",
        )

        assertNull(state.lifecycle.status?.activeResolutionRequest)
        assertEquals(2_200L, state.lifecycle.statusReceivedAtMillis)
    }

    @Test
    fun `post message status without pending inactivity claim removes request immediately`() = runTest(dispatcher) {
        val request = TestDtos.secondChatResolutionRequest(
            type = "PARTNER_INACTIVITY",
            expiresAt = "2026-06-18T21:11:00Z",
        ).toDomain()
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus(
                    activeResolutionRequest = null,
                    serverTime = "2026-06-18T21:10:20Z",
                )
            )
        }
        val coordinator = coordinator(api, mutableListOf(2_300L))

        val state = coordinator.sendMessage(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = 111L,
                    activeResolutionRequest = request,
                )
            ),
            cleanContent = "hola",
            localId = "local-1",
        )

        assertNull(state.lifecycle.status?.activeResolutionRequest)
        assertEquals(2_300L, state.lifecycle.statusReceivedAtMillis)
    }

    @Test
    fun `post message authoritative status removes inactivity claim CTA`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus(
                    canClaimPartnerInactivity = false,
                    lastMessageAt = "2026-06-18T21:10:20Z",
                    lastMessageSenderId = "user-1",
                    serverTime = "2026-06-18T21:10:20Z",
                )
            )
        }
        val coordinator = coordinator(api, mutableListOf(2_350L))

        val state = coordinator.sendMessage(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = 111L,
                    canClaimPartnerInactivity = true,
                )
            ),
            cleanContent = "hola",
            localId = "local-1",
        )

        assertEquals(false, state.lifecycle.status?.canClaimPartnerInactivity)
        assertNull(
            state.lifecycle.resolutionPresentation(
                currentUserId = state.session.user.id,
                nowMillis = 2_350L,
            ).createInactivityClaim
        )
        assertEquals(2_350L, state.lifecycle.statusReceivedAtMillis)
    }

    @Test
    fun `post message status failure retains previous status snapshot`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = backendErrorResponse(500, "SERVER_ERROR")
        }
        val coordinator = coordinator(api, mutableListOf(9_000L))

        val state = coordinator.sendMessage(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T23:00:00Z",
                    receivedAtMillis = 1_000L,
                )
            ),
            cleanContent = "hola",
            localId = "local-1",
        )

        assertEquals("2026-06-18T21:00:00Z", state.lifecycle.status?.serverTime)
        assertEquals(1_000L, state.lifecycle.statusReceivedAtMillis)
    }

    @Test
    fun `joined active second chat before deadline blocks fallback navigation`() = runTest(dispatcher) {
        val viewModel = viewModel(FakeRealsApi())
        val state = secondChatState(
            lifecycle = lifecycle(
                serverTime = "2026-06-18T21:00:00Z",
                absoluteExpiresAt = "2026-06-18T21:10:00Z",
                receivedAtMillis = System.currentTimeMillis(),
            ),
        )
        viewModel.setState(state)

        assertTrue(state.isJoinedActiveSecondChat())
        assertFalse(state.canHandleSystemBack())

        viewModel.closeSecondChat()
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value is RealsRootUiState.SecondChat)
    }

    @Test
    fun `joined active second chat before partner entry cutoff cannot return Home`() {
        val state = secondChatState(
            lifecycle = lifecycle(
                serverTime = "2026-06-18T21:19:59Z",
                absoluteExpiresAt = "2026-06-18T23:00:00Z",
                entryClosesAt = "2026-06-18T21:20:00Z",
                receivedAtMillis = 1_000L,
                myAttendanceStatus = "ON_TIME",
                partnerAttendanceStatus = "PENDING",
            ),
        )

        assertTrue(state.lifecycle.timingPresentation(nowMillis = 1_000L).genuinelyActive)
        assertFalse(state.canReturnHomeNow(nowMillis = 1_000L))
    }

    @Test
    fun `joined active second chat at partner entry cutoff can return Home`() = runTest(dispatcher) {
        val api = FakeRealsApi()
        val viewModel = viewModel(api)
        val state = secondChatState(
            lifecycle = lifecycle(
                serverTime = "2026-06-18T21:20:00Z",
                absoluteExpiresAt = "2026-06-18T23:00:00Z",
                entryClosesAt = "2026-06-18T21:20:00Z",
                receivedAtMillis = 1_000L,
                myAttendanceStatus = "ON_TIME",
                partnerAttendanceStatus = "PENDING",
            ),
        )
        viewModel.setState(state)

        assertTrue(state.lifecycle.timingPresentation(nowMillis = 1_000L).genuinelyActive)
        assertTrue(state.canReturnHomeNow(nowMillis = 1_000L))

        viewModel.closeSecondChat()
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value is RealsRootUiState.Ready)
        assertEquals(1, api.calls.count { it == "getHomeSnapshot" })
    }

    @Test
    fun `late joined second chat after partner entry cutoff can return Home`() {
        val state = secondChatState(
            lifecycle = lifecycle(
                serverTime = "2026-06-18T21:21:00Z",
                absoluteExpiresAt = "2026-06-18T23:00:00Z",
                receivedAtMillis = 1_000L,
                myAttendanceStatus = "LATE",
                partnerAttendanceStatus = "PENDING",
            ),
        )

        assertTrue(state.canReturnHomeNow(nowMillis = 1_000L))
    }

    @Test
    fun `joined second chat after partner no show cutoff can return Home`() {
        listOf("ON_TIME", "LATE").forEach { myAttendance ->
            val state = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:21:00Z",
                    absoluteExpiresAt = "2026-06-18T23:00:00Z",
                    receivedAtMillis = 1_000L,
                    myAttendanceStatus = myAttendance,
                    partnerAttendanceStatus = "NO_SHOW",
                ),
            )

            assertTrue(state.canReturnHomeNow(nowMillis = 1_000L))
        }
    }

    @Test
    fun `both joined active second chat after entry cutoff cannot return Home`() {
        listOf("ON_TIME", "LATE").forEach { partnerAttendance ->
            val state = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:21:00Z",
                    absoluteExpiresAt = "2026-06-18T23:00:00Z",
                    receivedAtMillis = 1_000L,
                    myAttendanceStatus = "ON_TIME",
                    partnerAttendanceStatus = partnerAttendance,
                ),
            )

            assertTrue(state.lifecycle.timingPresentation(nowMillis = 1_000L).genuinelyActive)
            assertFalse(state.canReturnHomeNow(nowMillis = 1_000L))
        }
    }

    @Test
    fun `terminal second chat can return Home through non-active policy`() {
        val state = secondChatState(
            lifecycle = lifecycle(
                chatStatus = "FINISHED",
                serverTime = "2026-06-18T21:21:00Z",
                absoluteExpiresAt = "2026-06-18T23:00:00Z",
                receivedAtMillis = 1_000L,
                myAttendanceStatus = "ON_TIME",
                partnerAttendanceStatus = "ON_TIME",
            ),
            chatStatus = ChatStatus.Finished,
        )

        assertFalse(state.isJoinedActiveSecondChat())
        assertTrue(state.canReturnHomeNow(nowMillis = 1_000L))
    }

    @Test
    fun `invalid partner entry cutoff while genuinely active cannot return Home`() {
        val state = secondChatState(
            lifecycle = lifecycle(
                serverTime = "2026-06-18T21:21:00Z",
                absoluteExpiresAt = "2026-06-18T23:00:00Z",
                entryClosesAt = "not-a-date",
                receivedAtMillis = 1_000L,
                myAttendanceStatus = "ON_TIME",
                partnerAttendanceStatus = "PENDING",
            ),
        )

        assertTrue(state.lifecycle.timingPresentation(nowMillis = 1_000L).genuinelyActive)
        assertFalse(state.canReturnHomeNow(nowMillis = 1_000L))
    }

    @Test
    fun `system back uses partner entry cutoff return policy and busy guards`() {
        val receivedAtMillis = System.currentTimeMillis()
        val serverTime = Instant.ofEpochMilli(receivedAtMillis).toString()
        val entryClosesAt = Instant.ofEpochMilli(receivedAtMillis).toString()
        val absoluteExpiresAt = Instant.ofEpochMilli(receivedAtMillis + 7_200_000L).toString()
        val eligibleState = secondChatState(
            lifecycle = lifecycle(
                serverTime = serverTime,
                absoluteExpiresAt = absoluteExpiresAt,
                entryClosesAt = entryClosesAt,
                receivedAtMillis = receivedAtMillis,
                myAttendanceStatus = "ON_TIME",
                partnerAttendanceStatus = "PENDING",
            ),
        )

        assertTrue(eligibleState.canHandleSystemBack())
        listOf(
            eligibleState.copy(sending = true),
            eligibleState.copy(actionLoading = true),
            eligibleState.copy(audioUpload = ChatAudioUploadUiState(uploading = true)),
            eligibleState.copy(manualBlock = ManualBlockUiState(loading = true)),
        ).forEach { busyState ->
            assertFalse(busyState.canHandleSystemBack())
        }
    }

    @Test
    fun `system back stays blocked before partner entry cutoff`() {
        val receivedAtMillis = System.currentTimeMillis()
        val serverTime = Instant.ofEpochMilli(receivedAtMillis).toString()
        val entryClosesAt = Instant.ofEpochMilli(receivedAtMillis + 60_000L).toString()
        val absoluteExpiresAt = Instant.ofEpochMilli(receivedAtMillis + 7_200_000L).toString()
        val state = secondChatState(
            lifecycle = lifecycle(
                serverTime = serverTime,
                absoluteExpiresAt = absoluteExpiresAt,
                entryClosesAt = entryClosesAt,
                receivedAtMillis = receivedAtMillis,
                myAttendanceStatus = "ON_TIME",
                partnerAttendanceStatus = "PENDING",
            ),
        )

        assertFalse(state.canHandleSystemBack())
    }

    @Test
    fun `same active backend status after local deadline allows fallback navigation`() = runTest(dispatcher) {
        val api = FakeRealsApi()
        val viewModel = viewModel(api)
        val state = secondChatState(
            lifecycle = lifecycle(
                serverTime = "2026-06-18T21:00:00Z",
                absoluteExpiresAt = "2026-06-18T21:01:00Z",
                receivedAtMillis = System.currentTimeMillis() - 61_000L,
            ),
        )
        viewModel.setState(state)

        assertFalse(state.isJoinedActiveSecondChat())
        assertTrue(state.canHandleSystemBack())

        viewModel.closeSecondChat()
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value is RealsRootUiState.Ready)
        assertEquals(1, api.calls.count { it == "getHomeSnapshot" })
    }

    @Test
    fun `local absolute expiry routes Home only once`() = runTest(dispatcher) {
        val api = FakeRealsApi()
        val viewModel = viewModel(api)
        viewModel.setState(
            secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T21:01:00Z",
                    receivedAtMillis = System.currentTimeMillis() - 61_000L,
                ),
            )
        )

        viewModel.handleSecondChatLocalAbsoluteExpiry()
        viewModel.handleSecondChatLocalAbsoluteExpiry()
        advanceUntilIdle()

        val ready = viewModel.uiState.value as RealsRootUiState.Ready
        assertEquals("El segundo chat venci\u00f3.", ready.homeMessage)
        assertEquals(1, api.calls.count { it == "getHomeSnapshot" })
        assertFalse(api.calls.any { it == "safetyCancelChat" || it == "enqueueMatchmaking" })
    }

    @Test
    fun `local expiry routes Home when same chat becomes terminal before coroutine runs`() = runTest(dispatcher) {
        val api = FakeRealsApi()
        val viewModel = viewModel(api)
        viewModel.setState(
            secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T21:01:00Z",
                    receivedAtMillis = System.currentTimeMillis() - 61_000L,
                ),
            )
        )

        viewModel.handleSecondChatLocalAbsoluteExpiry()
        viewModel.setState(
            secondChatState(
                chatStatus = ChatStatus.Expired,
                lifecycle = lifecycle(
                    chatStatus = "EXPIRED",
                    serverTime = "2026-06-18T21:02:00Z",
                    absoluteExpiresAt = "2026-06-18T21:01:00Z",
                    receivedAtMillis = System.currentTimeMillis(),
                    readOnlyUntil = "2026-06-18T22:00:00Z",
                ),
            ).copy(historyOwner = (viewModel.uiState.value as RealsRootUiState.SecondChat).historyOwner)
        )
        advanceUntilIdle()

        val ready = viewModel.uiState.value as RealsRootUiState.Ready
        assertEquals("El segundo chat venci\u00f3.", ready.homeMessage)
        assertEquals(1, api.calls.count { it == "getHomeSnapshot" })
    }

    @Test
    fun `corrected active status aborts local expiry and allows later real expiry`() = runTest(dispatcher) {
        val api = FakeRealsApi()
        val viewModel = viewModel(api)
        val expired = secondChatState(
            lifecycle = lifecycle(
                serverTime = "2026-06-18T21:00:00Z",
                absoluteExpiresAt = "2026-06-18T21:01:00Z",
                receivedAtMillis = System.currentTimeMillis() - 61_000L,
            ),
        )
        viewModel.setState(expired)

        viewModel.handleSecondChatLocalAbsoluteExpiry()
        viewModel.setState(
            secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T21:10:00Z",
                    receivedAtMillis = System.currentTimeMillis(),
                ),
            )
        )
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value is RealsRootUiState.SecondChat)
        assertFalse(api.calls.contains("getHomeSnapshot"))

        viewModel.setState(expired)
        viewModel.handleSecondChatLocalAbsoluteExpiry()
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value is RealsRootUiState.Ready)
        assertEquals(1, api.calls.count { it == "getHomeSnapshot" })
    }

    @Test
    fun `stale local expiry callback cannot route another connection or chat`() = runTest(dispatcher) {
        val api = FakeRealsApi()
        val viewModel = viewModel(api)
        viewModel.setState(
            secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T21:01:00Z",
                    receivedAtMillis = System.currentTimeMillis() - 61_000L,
                ),
            )
        )

        viewModel.handleSecondChatLocalAbsoluteExpiry()
        viewModel.setState(
            secondChatState(
                connectionId = "connection-2",
                chatId = "chat-2",
                lifecycle = lifecycle(
                    connectionId = "connection-2",
                    chatId = "chat-2",
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T21:01:00Z",
                    receivedAtMillis = System.currentTimeMillis() - 61_000L,
                ),
            )
        )
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value is RealsRootUiState.SecondChat)
        assertFalse(api.calls.contains("getHomeSnapshot"))
    }

    @Test
    fun `late second chat action result cannot overwrite another chat`() = runTest(dispatcher) {
        val api = FakeRealsApi().apply {
            secondChatStatusResponse = Response.success(
                TestDtos.secondChatStatus(
                    activeResolutionRequest = TestDtos.secondChatResolutionRequest(
                        type = "MUTUAL_COMPLETION",
                        expiresAt = "2026-06-18T21:11:00Z",
                    ),
                    serverTime = "2026-06-18T21:10:05Z",
                )
            )
        }
        val viewModel = viewModel(api)
        viewModel.setState(
            secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = System.currentTimeMillis(),
                    canRequestMutualCompletion = true,
                ),
            )
        )

        viewModel.requestSecondChatCompletion()
        viewModel.setState(
            secondChatState(
                connectionId = "connection-2",
                chatId = "chat-2",
                lifecycle = lifecycle(
                    connectionId = "connection-2",
                    chatId = "chat-2",
                    serverTime = "2026-06-18T21:10:00Z",
                    absoluteExpiresAt = "2026-06-18T22:00:00Z",
                    receivedAtMillis = System.currentTimeMillis(),
                ),
            )
        )
        advanceUntilIdle()

        val state = viewModel.uiState.value as RealsRootUiState.SecondChat
        assertEquals("connection-2", state.connectionId)
        assertEquals("chat-2", state.chatId)
        assertNull(state.lifecycle.status?.activeResolutionRequest)
    }

    @Test
    fun `reopened terminal read only second chat allows Home and Back without auto route`() = runTest(dispatcher) {
        val viewModel = viewModel(FakeRealsApi())
        val state = secondChatState(
            chatStatus = ChatStatus.Expired,
            lifecycle = lifecycle(
                chatStatus = "EXPIRED",
                serverTime = "2026-06-18T21:00:00Z",
                absoluteExpiresAt = "2026-06-18T21:00:00Z",
                receivedAtMillis = System.currentTimeMillis(),
                readOnlyUntil = "2026-06-18T22:00:00Z",
            ),
        )
        viewModel.setState(state)

        assertFalse(state.isJoinedActiveSecondChat())
        assertTrue(state.canHandleSystemBack())

        viewModel.handleSecondChatLocalAbsoluteExpiry()
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value is RealsRootUiState.SecondChat)
    }

    @Test
    fun `reporting is available before active deadline`() = runTest(dispatcher) {
        val api = FakeRealsApi()
        val coordinator = SecondChatCoordinator(rootViewModelTestDependencies(api).secondChat)

        val result = coordinator.safetyCancel(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T21:10:00Z",
                    receivedAtMillis = System.currentTimeMillis(),
                ),
            ),
            reason = ChatExitReason.InappropriateBehavior,
            details = "detalle válido",
            blockUser = false,
            onPending = {},
        )

        assertTrue(result is SecondChatActionResult.ReturnHome)
        assertEquals(listOf("safetyCancelChat"), api.calls)
    }

    @Test
    fun `reporting is unavailable after local expiry and terminal read only`() = runTest(dispatcher) {
        val expiredApi = FakeRealsApi()
        val expiredCoordinator = SecondChatCoordinator(rootViewModelTestDependencies(expiredApi).secondChat)
        val expiredResult = expiredCoordinator.safetyCancel(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T21:01:00Z",
                    receivedAtMillis = System.currentTimeMillis() - 61_000L,
                ),
            ),
            reason = ChatExitReason.InappropriateBehavior,
            details = "detalle válido",
            blockUser = false,
            onPending = {},
        )

        val terminalApi = FakeRealsApi()
        val terminalCoordinator = SecondChatCoordinator(rootViewModelTestDependencies(terminalApi).secondChat)
        val terminalResult = terminalCoordinator.safetyCancel(
            current = secondChatState(
                chatStatus = ChatStatus.Expired,
                lifecycle = lifecycle(
                    chatStatus = "EXPIRED",
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T21:00:00Z",
                    receivedAtMillis = System.currentTimeMillis(),
                    readOnlyUntil = "2026-06-18T22:00:00Z",
                ),
            ),
            reason = ChatExitReason.InappropriateBehavior,
            details = "detalle válido",
            blockUser = false,
            onPending = {},
        )

        assertEquals(SecondChatActionResult.Ignore, expiredResult)
        assertEquals(SecondChatActionResult.Ignore, terminalResult)
        assertFalse(expiredApi.calls.contains("safetyCancelChat"))
        assertFalse(terminalApi.calls.contains("safetyCancelChat"))
    }

    @Test
    fun `manual blocking remains available in terminal read only state`() = runTest(dispatcher) {
        val api = FakeRealsApi()
        val coordinator = ManualBlockCoordinator(rootViewModelTestDependencies(api).manualBlock.blockMatchParticipant)

        val result = coordinator.block(
            current = secondChatState(
                chatStatus = ChatStatus.Expired,
                lifecycle = lifecycle(
                    chatStatus = "EXPIRED",
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T21:00:00Z",
                    receivedAtMillis = System.currentTimeMillis(),
                    readOnlyUntil = "2026-06-18T22:00:00Z",
                ),
            ),
            onPending = {},
        )

        assertTrue(result is ManualBlockResult.ReturnHome)
        assertEquals(listOf("blockMatchParticipant"), api.calls)
    }

    @Test
    fun `second chat message send is disabled at local expiry`() {
        val result = ChatMessageActionHandler.prepareSecondChatSend(
            current = secondChatState(
                lifecycle = lifecycle(
                    serverTime = "2026-06-18T21:00:00Z",
                    absoluteExpiresAt = "2026-06-18T21:01:00Z",
                    receivedAtMillis = System.currentTimeMillis() - 61_000L,
                ),
            ),
            content = "hola",
        )

        assertEquals(ChatMessageSendPreparation.Ignored, result)
    }

    @Test
    fun `first chat lifecycle countdown remains unchanged`() {
        val chat = TestDtos.chat().copy(
            expiresAt = "2026-06-18T21:05:00Z",
            inactivityExpiresAt = null,
        ).toDomain()

        val state = com.reals.app.ui.chat.firstChatLifecycleUiState(
            chat,
            Instant.parse("2026-06-18T21:04:30Z").toEpochMilli(),
        )

        assertEquals(30L, state?.remainingSeconds)
        assertTrue(state?.showCountdown == true)
    }

    private enum class WriteCase { Healthy, ClaimDueAtEquality, NoShowDueAtEquality, InactivityDueAtEquality, ExpiredCompletion }

    /** Received now (the handler gates read the wall clock); every deadline is equal to the server time. */
    private fun writeCaseState(case: WriteCase): RealsRootUiState.SecondChat {
        val serverTime = "2026-06-18T21:10:00Z"
        val state = secondChatState(
            lifecycle(
                serverTime = serverTime,
                absoluteExpiresAt = "2026-06-18T22:00:00Z",
                receivedAtMillis = System.currentTimeMillis(),
                activeResolutionRequest = when (case) {
                    WriteCase.ClaimDueAtEquality -> TestDtos.secondChatResolutionRequest(
                        type = "PARTNER_INACTIVITY", expiresAt = serverTime,
                    ).toDomain()
                    WriteCase.ExpiredCompletion -> TestDtos.secondChatResolutionRequest(
                        type = "MUTUAL_COMPLETION", expiresAt = serverTime,
                    ).toDomain()
                    else -> null
                },
                activeNoShowClaim = if (case == WriteCase.NoShowDueAtEquality) {
                    TestDtos.secondChatResolutionRequest(type = "PARTNER_NO_SHOW", expiresAt = serverTime).toDomain()
                } else {
                    null
                },
                inactivityClosesAt = if (case == WriteCase.InactivityDueAtEquality) serverTime else "2026-06-18T21:20:00Z",
            )
        )
        return state.copy(
            messages = listOf(TestDtos.chatMessage("partner", senderId = "other").toDomain()),
            optimisticMessages = listOf(
                OptimisticOutgoingMessage(
                    localId = "failed-1",
                    chatId = "chat-1",
                    senderId = "user-1",
                    content = "hola",
                    createdAtMillis = 1L,
                    deliveryState = OutgoingMessageDeliveryState.Failed,
                )
            ),
        )
    }

    private fun viewModel(api: FakeRealsApi): RealsRootViewModel =
        RealsRootViewModel(rootViewModelTestDependencies(api), autoRefreshSession = false)

    private fun coordinator(
        api: FakeRealsApi,
        times: MutableList<Long>,
    ): SecondChatCoordinator = SecondChatCoordinator(
        dependencies = rootViewModelTestDependencies(api).secondChat,
        nowMillis = {
            if (times.isEmpty()) error("No test timestamp queued.")
            times.removeAt(0)
        },
    )

    private fun lifecycle(
        connectionId: String = "connection-1",
        chatId: String? = "chat-1",
        serverTime: String,
        absoluteExpiresAt: String,
        receivedAtMillis: Long,
        chatStatus: String? = "ACTIVE",
        readOnlyUntil: String? = null,
        canClaimPartnerNoShow: Boolean = false,
        activeResolutionRequest: SecondChatResolutionRequest? = null,
        canRequestMutualCompletion: Boolean = false,
        mutualCompletionCooldownUntil: String? = null,
        canClaimPartnerInactivity: Boolean = false,
        entryClosesAt: String = "2026-06-18T21:20:00Z",
        myAttendanceStatus: String = "ON_TIME",
        partnerAttendanceStatus: String = "ON_TIME",
        activeNoShowClaim: SecondChatResolutionRequest? = null,
        inactivityClosesAt: String? = null,
        lastMessageSenderId: String? = "user-1",
    ): SecondChatLifecycleUiState = SecondChatLifecycleUiState(
        status = status(
            activeNoShowClaim = activeNoShowClaim,
            inactivityClosesAt = inactivityClosesAt,
            lastMessageSenderId = lastMessageSenderId,
            connectionId = connectionId,
            chatId = chatId,
            serverTime = serverTime,
            absoluteExpiresAt = absoluteExpiresAt,
            entryClosesAt = entryClosesAt,
            chatStatus = chatStatus,
            readOnlyUntil = readOnlyUntil,
            myAttendanceStatus = myAttendanceStatus,
            partnerAttendanceStatus = partnerAttendanceStatus,
            canClaimPartnerNoShow = canClaimPartnerNoShow,
            activeResolutionRequest = activeResolutionRequest,
            canRequestMutualCompletion = canRequestMutualCompletion,
            mutualCompletionCooldownUntil = mutualCompletionCooldownUntil,
            canClaimPartnerInactivity = canClaimPartnerInactivity,
        ),
        statusReceivedAtMillis = receivedAtMillis,
    )

    private fun status(
        connectionId: String = "connection-1",
        chatId: String? = "chat-1",
        serverTime: String,
        absoluteExpiresAt: String,
        scheduledAt: String = "2026-06-18T21:00:00Z",
        entryClosesAt: String = "2026-06-18T21:20:00Z",
        chatStatus: String? = "ACTIVE",
        readOnlyUntil: String? = null,
        myAttendanceStatus: String = "ON_TIME",
        partnerAttendanceStatus: String = "ON_TIME",
        canJoin: Boolean = false,
        canClaimPartnerNoShow: Boolean = false,
        activeResolutionRequest: SecondChatResolutionRequest? = null,
        canRequestMutualCompletion: Boolean = false,
        mutualCompletionCooldownUntil: String? = null,
        canClaimPartnerInactivity: Boolean = false,
        activeNoShowClaim: SecondChatResolutionRequest? = null,
        // No automatic inactivity deadline unless a test sets one (the shared fixture default is 21:10).
        inactivityClosesAt: String? = null,
        lastMessageSenderId: String? = "user-1",
    ): SecondChatStatus = TestDtos.secondChatStatus(
        chatId = chatId,
        activeNoShowClaim = activeNoShowClaim?.toDto(),
        inactivityClosesAt = inactivityClosesAt,
        lastMessageSenderId = lastMessageSenderId,
        scheduledAt = scheduledAt,
        entryClosesAt = entryClosesAt,
        chatStatus = chatStatus,
        readOnlyUntil = readOnlyUntil,
        myAttendanceStatus = myAttendanceStatus,
        partnerAttendanceStatus = partnerAttendanceStatus,
        canJoin = canJoin,
        canClaimPartnerNoShow = canClaimPartnerNoShow,
        activeResolutionRequest = activeResolutionRequest?.toDto(),
        canRequestMutualCompletion = canRequestMutualCompletion,
        mutualCompletionCooldownUntil = mutualCompletionCooldownUntil,
        canClaimPartnerInactivity = canClaimPartnerInactivity,
    ).copy(
        connectionId = connectionId,
        serverTime = serverTime,
        absoluteExpiresAt = absoluteExpiresAt,
    ).toDomain()

    private fun SecondChatResolutionRequest.toDto() = TestDtos.secondChatResolutionRequest(
        id = id,
        type = type.rawValue,
        requesterUserId = requesterUserId,
        responderUserId = responderUserId,
        status = status.rawValue,
        expiresAt = expiresAt,
    )

    private fun secondChatState(
        lifecycle: SecondChatLifecycleUiState,
        chatStatus: ChatStatus = ChatStatus.Active,
        connectionId: String = "connection-1",
        chatId: String = "chat-1",
    ): RealsRootUiState.SecondChat = RealsRootUiState.SecondChat(
        session = TestDomain.session(),
        connectionId = connectionId,
        matchId = "match-1",
        partnerName = "Alex",
        chatId = chatId,
        chat = TestDtos.chat(status = chatStatus.rawValue)
            .copy(id = chatId, chatType = "SECOND_CHAT")
            .toDomain(),
        lifecycle = lifecycle,
    )

    private fun RealsRootViewModel.setState(state: RealsRootUiState) {
        val field = RealsRootViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field.get(this) as MutableStateFlow<RealsRootUiState>
        stateFlow.value = state
    }

    private fun withDefaultTimeZone(id: String, block: () -> Unit) {
        val originalTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(id))
        try {
            block()
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }
}
