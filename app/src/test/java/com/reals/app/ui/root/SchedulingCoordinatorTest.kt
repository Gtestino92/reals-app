package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.core.network.BackendErrorCode
import com.reals.app.core.network.ErrorContext
import com.reals.app.core.network.backendErrorCode
import com.reals.app.core.network.toUserMessage
import com.reals.app.di.SchedulingFeatureDependencies
import com.reals.app.data.mapper.toDomain
import com.reals.app.domain.model.NegotiationStatus
import com.reals.app.domain.usecase.AcceptSchedulingProposalUseCase
import com.reals.app.domain.usecase.GetSchedulingSnapshotUseCase
import com.reals.app.core.time.ServerClockSnapshot
import com.reals.app.data.dto.SchedulingSnapshotResponseDto
import com.reals.app.domain.usecase.RejectPartnerSchedulingProposalsUseCase
import com.reals.app.domain.usecase.SubmitSchedulingProposalsUseCase
import com.reals.app.data.repository.SchedulingRepository
import com.reals.app.testutil.FakeAuthTokenProvider
import com.reals.app.testutil.FakeRealsApi
import com.reals.app.testutil.TestDomain
import com.reals.app.testutil.TestDtos
import com.reals.app.testutil.backendErrorResponse
import com.reals.app.testutil.testApiExecutor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class SchedulingCoordinatorTest {
    private val api = FakeRealsApi()
    private val coordinator = SchedulingCoordinator(schedulingDependencies(api))

    @Test
    fun `initial scheduling refresh success updates state`() = runBlocking {
        val state = coordinator.refresh(
            current = baseState().copy(
                returnHomeSurface = HomeSurface.Pending,
                loading = true,
                negotiation = null,
            ),
            silent = false,
        )

        assertEquals(false, state.loading)
        assertEquals(HomeSurface.Pending, state.returnHomeSurface)
        assertEquals(NegotiationStatus.Pending, state.negotiation?.status)
        assertEquals(1, state.proposals.size)
        assertEquals(60L, state.availability?.conflictWindowMinutes)
    }

    @Test
    fun `initial scheduling refresh negotiation failure does not request proposals`() = runBlocking {
        api.negotiationResponse = backendErrorResponse(
            statusCode = 404,
            code = "SCHEDULING_NEGOTIATION_NOT_FOUND",
        )

        val state = coordinator.refresh(
            current = baseState().copy(
                loading = true,
                negotiation = null,
            ),
            silent = false,
        )

        assertEquals(false, state.loading)
        assertEquals(false, state.refreshing)
        assertEquals(null, state.negotiation)
        assertEquals(listOf("getConnectionSchedulingSnapshot"), api.calls)
        assertEquals(ApiError.Backend::class, state.error!!::class)
    }

    @Test
    fun `initial scheduling snapshot failure installs no partial negotiation view`() = runBlocking {
        api.proposalsResponse = backendErrorResponse(
            statusCode = 500,
            code = "SCHEDULING_PROPOSALS_UNAVAILABLE",
        )

        val state = coordinator.refresh(
            current = baseState().copy(
                loading = true,
                negotiation = null,
            ),
            silent = false,
        )

        assertEquals(false, state.loading)
        assertEquals(false, state.refreshing)
        assertEquals(null, state.negotiation)
        assertEquals(emptyList<Any>(), state.proposals)
        assertEquals(null, state.availability)
        assertEquals(ApiError.Backend::class, state.error!!::class)
        assertEquals(listOf("getConnectionSchedulingSnapshot"), api.calls)
    }

    @Test
    fun `refresh availability failure preserves prior successful snapshot`() = runBlocking {
        val priorAvailability = TestDtos.schedulingAvailability(
            conflictWindowMinutes = 45,
            unavailableWindows = listOf(TestDtos.unavailableWindow()),
        ).toDomain()
        api.schedulingAvailabilityResponse = backendErrorResponse(
            statusCode = 503,
            code = "SCHEDULING_AVAILABILITY_UNAVAILABLE",
        )

        val state = coordinator.refresh(
            current = baseState().copy(availability = priorAvailability),
            silent = false,
        )

        assertEquals(false, state.loading)
        assertEquals(false, state.refreshing)
        assertEquals(NegotiationStatus.Pending, state.negotiation?.status)
        // One transaction: no part of the failed snapshot (such as fresh proposals) is installed.
        assertEquals(emptyList<Any>(), state.proposals)
        assertEquals(priorAvailability, state.availability)
        assertEquals(ApiError.Backend::class, state.error!!::class)
    }

    @Test
    fun `scheduling pending snapshot installs empty scheduling data without error`() = runBlocking {
        api.schedulingSnapshotResponse = Response.success(
            SchedulingSnapshotResponseDto(
                connection = TestDtos.connection(state = "SCHEDULING_PENDING"),
                negotiation = null,
                proposals = emptyList(),
                availability = null,
                serverTime = "2026-12-19T12:00:00Z",
            ),
        )

        val state = coordinator.refresh(baseState().copy(loading = true, negotiation = null), silent = false)

        assertEquals(false, state.loading)
        assertEquals(null, state.negotiation)
        assertEquals(emptyList<Any>(), state.proposals)
        assertEquals(null, state.error)
        assertEquals(1_797_681_600_000L, state.serverClockSnapshot?.serverTimeEpochMillis)
    }

    @Test
    fun `failed or clockless refresh keeps the previously installed server clock`() = runBlocking {
        val prior = ServerClockSnapshot(serverTimeEpochMillis = 1_000L, receivedAtElapsedRealtimeMillis = 10L)
        api.schedulingAvailabilityResponse = backendErrorResponse(statusCode = 503, code = "UNAVAILABLE")

        val failed = coordinator.refresh(baseState().copy(serverClockSnapshot = prior), silent = true)
        assertEquals(prior, failed.serverClockSnapshot)

        api.schedulingAvailabilityResponse = Response.success(TestDtos.schedulingAvailability())
        api.schedulingSnapshotServerTime = "not-a-time"
        val clockless = coordinator.refresh(baseState().copy(serverClockSnapshot = prior), silent = true)
        assertEquals(prior, clockless.serverClockSnapshot)
        assertEquals(NegotiationStatus.Pending, clockless.negotiation?.status)
    }

    @Test
    fun `refreshed availability replaces prior successful snapshot`() = runBlocking {
        val priorAvailability = TestDtos.schedulingAvailability(
            conflictWindowMinutes = 45,
        ).toDomain()
        api.schedulingAvailabilityResponse = Response.success(
            TestDtos.schedulingAvailability(
                conflictWindowMinutes = 75,
                unavailableWindows = listOf(TestDtos.unavailableWindow()),
            ),
        )

        val state = coordinator.refresh(
            current = baseState().copy(availability = priorAvailability),
            silent = false,
        )

        assertEquals(75L, state.availability?.conflictWindowMinutes)
        assertEquals(1, state.availability?.unavailableWindows?.size)
        assertEquals(null, state.error)
    }

    @Test
    fun `submit proposals success updates state`() = runBlocking {
        val current = baseState()
        val slots = listOf("2026-06-18T21:00:00Z")

        val state = coordinator.submitProposals(current, slots, onPending = {})

        assertEquals(false, state.submitting)
        assertEquals(null, state.submittingLabel)
        assertEquals("Enviamos tus horarios.", state.message)
        assertEquals(2, api.proposalsBody?.expectedRoundNumber)
        assertEquals(slots, api.proposalsBody?.proposedDateTimes)
    }

    @Test
    fun `submit proposals without negotiation does not call api`() = runBlocking {
        val state = coordinator.submitProposals(
            current = baseState().copy(negotiation = null),
            proposedDateTimes = listOf("2026-06-18T21:00:00Z"),
            onPending = {},
        )

        assertEquals(emptyList<String>(), api.calls)
        assertEquals(false, state.submitting)
        assertEquals(null, state.message)
        assertEquals(ApiError.Unexpected::class, state.error!!::class)
    }

    @Test
    fun `submit proposals failure keeps scheduling backend error`() = runBlocking {
        api.submitProposalsResponse = backendErrorResponse(
            statusCode = 409,
            code = "SCHEDULING_PROPOSALS_ALREADY_SUBMITTED",
            message = "raw backend message",
        )

        val state = coordinator.submitProposals(
            current = baseState(),
            proposedDateTimes = listOf("2026-06-18T21:00:00Z"),
            onPending = {},
        )
        val error = state.error as ApiError.Backend

        assertEquals(false, state.submitting)
        assertEquals(null, state.submittingLabel)
        assertEquals(BackendErrorCode.SchedulingProposalsAlreadySubmitted, error.backendErrorCode)
        assertEquals(
            "Ya enviaste tus horarios para ésta ronda.",
            error.toUserMessage(ErrorContext.Scheduling),
        )
        assertNull(state.message)
    }

    @Test
    fun `submit slot conflict remains primary and refreshes scheduling snapshot`() = runBlocking {
        api.submitProposalsResponse = backendErrorResponse(
            statusCode = 409,
            code = "SCHEDULING_SLOT_CONFLICT",
            message = "raw backend message",
        )
        api.schedulingAvailabilityResponse = Response.success(
            TestDtos.schedulingAvailability(
                unavailableWindows = listOf(TestDtos.unavailableWindow()),
            ),
        )

        val state = coordinator.submitProposals(
            current = baseState(),
            proposedDateTimes = listOf("2026-07-30T19:00:00-03:00"),
            onPending = {},
        )
        val error = state.error as ApiError.Backend

        assertEquals(BackendErrorCode.SchedulingSlotConflict, error.backendErrorCode)
        assertNull(state.message)
        assertEquals(NegotiationStatus.Pending, state.negotiation?.status)
        assertEquals(1, state.proposals.size)
        assertEquals(1, state.availability?.unavailableWindows?.size)
        assertEquals(
            listOf(
                "submitConnectionProposals",
                "getConnectionSchedulingSnapshot",
            ),
            api.calls,
        )
    }

    @Test
    fun `submit proposals publishes pending before request completes and clears feedback`() = runTest {
        val submitStarted = CompletableDeferred<Unit>()
        val releaseSubmit = CompletableDeferred<Unit>()
        api.beforeSubmitConnectionProposalsResponse = {
            submitStarted.complete(Unit)
            releaseSubmit.await()
        }
        val previousError = ApiError.Unexpected("old")
        val current = baseState().copy(
            returnHomeSurface = HomeSurface.Pending,
            submittingLabel = "Enviando horarios...",
            error = previousError,
            message = "mensaje anterior",
        )
        var pending: RealsRootUiState.Scheduling? = null

        val result = async {
            coordinator.submitProposals(
                current = current,
                proposedDateTimes = listOf("2026-06-18T21:00:00Z"),
                onPending = { pending = it },
            )
        }

        submitStarted.await()
        runCurrent()

        assertEquals(true, pending?.submitting)
        assertEquals(HomeSurface.Pending, pending?.returnHomeSurface)
        assertEquals("Enviando horarios...", pending?.submittingLabel)
        assertNull(pending?.error)
        assertNull(pending?.message)

        releaseSubmit.complete(Unit)
        val final = result.await()
        assertEquals(false, final.submitting)
        assertEquals(HomeSurface.Pending, final.returnHomeSurface)
    }

    @Test
    fun `invalid proposals error remains primary after successful refresh`() = runBlocking {
        api.submitProposalsResponse = backendErrorResponse(
            statusCode = 400,
            code = "SCHEDULING_INVALID_PROPOSALS",
            message = "raw backend message",
        )
        api.negotiationResponse = Response.success(TestDtos.negotiation("PENDING"))
        api.proposalsResponse = Response.success(listOf(TestDtos.proposal()))

        val state = coordinator.submitProposals(
            current = baseState(),
            proposedDateTimes = listOf("2026-06-18T21:00:00Z"),
            onPending = {},
        )
        val error = state.error as ApiError.Backend

        assertEquals(BackendErrorCode.SchedulingInvalidProposals, error.backendErrorCode)
        assertNull(state.message)
        assertEquals(NegotiationStatus.Pending, state.negotiation?.status)
        assertEquals(1, state.proposals.size)
    }

    @Test
    fun `round changed error remains primary after successful refresh`() = runBlocking {
        api.submitProposalsResponse = backendErrorResponse(
            statusCode = 409,
            code = "SCHEDULING_ROUND_CHANGED",
            message = "raw backend message",
        )
        api.negotiationResponse = Response.success(TestDtos.negotiation("PENDING"))
        api.proposalsResponse = Response.success(listOf(TestDtos.proposal()))

        val state = coordinator.submitProposals(
            current = baseState(),
            proposedDateTimes = listOf("2026-06-18T21:00:00Z"),
            onPending = {},
        )
        val error = state.error as ApiError.Backend

        assertEquals(BackendErrorCode.SchedulingRoundChanged, error.backendErrorCode)
        assertNull(state.message)
        assertEquals(NegotiationStatus.Pending, state.negotiation?.status)
    }

    @Test
    fun `submit refresh failure does not replace submit failure`() = runBlocking {
        api.submitProposalsResponse = backendErrorResponse(
            statusCode = 400,
            code = "SCHEDULING_INVALID_PROPOSALS",
            message = "raw backend message",
        )
        api.negotiationResponse = backendErrorResponse(
            statusCode = 404,
            code = "SCHEDULING_NEGOTIATION_NOT_FOUND",
        )

        val state = coordinator.submitProposals(
            current = baseState(),
            proposedDateTimes = listOf("2026-06-18T21:00:00Z"),
            onPending = {},
        )
        val error = state.error as ApiError.Backend

        assertEquals(BackendErrorCode.SchedulingInvalidProposals, error.backendErrorCode)
        assertNull(state.message)
    }

    @Test
    fun `accept proposal confirmed updates state`() = runBlocking {
        api.negotiationResponse = Response.success(TestDtos.negotiation("CONFIRMED"))

        val state = coordinator.acceptProposal(baseState(), "proposal-1", onPending = {})

        assertEquals(false, state.submitting)
        assertEquals("Horario confirmado.", state.message)
        assertEquals(NegotiationStatus.Confirmed, state.negotiation?.status)
    }

    @Test
    fun `proposal not available after acceptance remains primary after refresh`() = runBlocking {
        api.acceptProposalResponse = backendErrorResponse(
            statusCode = 409,
            code = "SCHEDULING_PROPOSAL_NOT_AVAILABLE",
        )
        api.negotiationResponse = Response.success(TestDtos.negotiation("PENDING"))
        api.proposalsResponse = Response.success(
            listOf(TestDtos.proposal("PENDING").copy(userId = "user-2")),
        )

        val state = coordinator.acceptProposal(baseState(), "proposal-1", onPending = {})
        val error = state.error as ApiError.Backend

        assertEquals(BackendErrorCode.SchedulingProposalNotAvailable, error.backendErrorCode)
        assertNull(state.message)
        assertEquals(1, state.proposals.size)
        assertEquals("user-2", state.proposals.single().userId)
    }

    @Test
    fun `accept slot conflict remains primary and refreshes scheduling snapshot`() = runBlocking {
        api.acceptProposalResponse = backendErrorResponse(
            statusCode = 409,
            code = "SCHEDULING_SLOT_CONFLICT",
        )
        api.negotiationResponse = Response.success(TestDtos.negotiation("PENDING"))
        api.proposalsResponse = Response.success(
            listOf(TestDtos.proposal("PENDING").copy(userId = "user-2")),
        )
        api.schedulingAvailabilityResponse = Response.success(
            TestDtos.schedulingAvailability(
                unavailableWindows = listOf(TestDtos.unavailableWindow()),
            ),
        )

        val state = coordinator.acceptProposal(baseState(), "proposal-1", onPending = {})
        val error = state.error as ApiError.Backend

        assertEquals(BackendErrorCode.SchedulingSlotConflict, error.backendErrorCode)
        assertNull(state.message)
        assertEquals(NegotiationStatus.Pending, state.negotiation?.status)
        assertEquals("user-2", state.proposals.single().userId)
        assertEquals(1, state.availability?.unavailableWindows?.size)
    }

    @Test
    fun `accept proposal publishes pending before request completes`() = runTest {
        val acceptStarted = CompletableDeferred<Unit>()
        val releaseAccept = CompletableDeferred<Unit>()
        api.beforeAcceptConnectionProposalResponse = {
            acceptStarted.complete(Unit)
            releaseAccept.await()
        }
        val current = baseState().copy(error = ApiError.Unexpected("old"), message = "old")
        var pending: RealsRootUiState.Scheduling? = null

        val result = async {
            coordinator.acceptProposal(current, "proposal-1", onPending = { pending = it })
        }

        acceptStarted.await()
        runCurrent()

        assertEquals(true, pending?.submitting)
        assertNull(pending?.error)
        assertNull(pending?.message)

        releaseAccept.complete(Unit)
        assertEquals(false, result.await().submitting)
    }

    @Test
    fun `reject partner proposals failed updates state`() = runBlocking {
        api.negotiationResponse = Response.success(TestDtos.negotiation("FAILED"))

        val state = coordinator.rejectPartnerProposals(baseState(), onPending = {})

        assertEquals(false, state.submitting)
        assertEquals("No hubo acuerdo.", state.message)
        assertEquals(NegotiationStatus.Failed, state.negotiation?.status)
        assertEquals(2, api.rejectPartnerProposalsBody?.expectedRoundNumber)
    }

    @Test
    fun `reject partner proposals same round updates state`() = runBlocking {
        api.negotiationResponse = Response.success(TestDtos.negotiation("PENDING").copy(roundNumber = 2))

        val state = coordinator.rejectPartnerProposals(baseState(), onPending = {})

        assertEquals(false, state.submitting)
        assertEquals("Rechazaste las opciones recibidas.", state.message)
        assertEquals(2, state.negotiation?.roundNumber)
    }

    @Test
    fun `reject partner proposals pending next round updates state`() = runBlocking {
        api.negotiationResponse = Response.success(TestDtos.negotiation("PENDING").copy(roundNumber = 3))
        val current = baseState().copy(
            negotiation = TestDtos.negotiation("PENDING").copy(roundNumber = 2).toDomain(),
        )

        val state = coordinator.rejectPartnerProposals(current, onPending = {})

        assertEquals(false, state.submitting)
        assertEquals("Ambas listas fueron rechazadas. Se abrio una nueva ronda.", state.message)
        assertEquals(3, state.negotiation?.roundNumber)
        assertEquals(NegotiationStatus.Pending, state.negotiation?.status)
        assertEquals(
            listOf(
                "rejectConnectionPartnerProposals",
                "getConnectionSchedulingSnapshot",
            ),
            api.calls,
        )
    }

    @Test
    fun `partner proposals unavailable remains primary after refresh`() = runBlocking {
        api.negotiationResponse = Response.success(TestDtos.negotiation("PENDING"))
        api.proposalsResponse = Response.success(listOf(TestDtos.proposal()))
        api.rejectPartnerProposalsResponse = backendErrorResponse(
            statusCode = 409,
            code = "SCHEDULING_PARTNER_PROPOSALS_NOT_AVAILABLE",
        )

        val state = coordinator.rejectPartnerProposals(baseState(), onPending = {})
        val error = state.error as ApiError.Backend

        assertEquals(BackendErrorCode.SchedulingPartnerProposalsNotAvailable, error.backendErrorCode)
        assertNull(state.message)
        assertEquals(NegotiationStatus.Pending, state.negotiation?.status)
    }

    @Test
    fun `reject partner proposals publishes pending before request completes`() = runTest {
        val rejectStarted = CompletableDeferred<Unit>()
        val releaseReject = CompletableDeferred<Unit>()
        api.beforeRejectConnectionPartnerProposalsResponse = {
            rejectStarted.complete(Unit)
            releaseReject.await()
        }
        val current = baseState().copy(error = ApiError.Unexpected("old"), message = "old")
        var pending: RealsRootUiState.Scheduling? = null

        val result = async {
            coordinator.rejectPartnerProposals(current, onPending = { pending = it })
        }

        rejectStarted.await()
        runCurrent()

        assertEquals(true, pending?.submitting)
        assertNull(pending?.error)
        assertNull(pending?.message)

        releaseReject.complete(Unit)
        assertEquals(false, result.await().submitting)
    }

    @Test
    fun `reject partner proposals without negotiation does not call api`() = runBlocking {
        val state = coordinator.rejectPartnerProposals(
            current = baseState().copy(negotiation = null),
            onPending = {},
        )

        assertEquals(emptyList<String>(), api.calls)
        assertEquals(false, state.submitting)
        assertEquals(null, state.message)
        assertEquals(ApiError.Unexpected::class, state.error!!::class)
    }

    // -- R4: acknowledgment versus reconciled state -----------------------------------------

    @Test
    fun `accept acknowledged but snapshot failed keeps the whole previous tuple and blocks actions`() = runBlocking {
        val previous = coherentState()
        api.acceptProposalResponse = Response.success(TestDtos.negotiation("CONFIRMED"))
        api.schedulingSnapshotResponse = backendErrorResponse(503, "UNAVAILABLE")

        val state = coordinator.acceptProposal(previous, "proposal-1", onPending = {})

        assertSame(previous.negotiation, state.negotiation)
        assertSame(previous.proposals, state.proposals)
        assertSame(previous.availability, state.availability)
        assertSame(previous.serverClockSnapshot, state.serverClockSnapshot)
        assertTrue(state.reconcileRequired)
        assertEquals(false, state.submitting)
        assertEquals(MUTATION_ACKNOWLEDGED_UNCONFIRMED, state.message)
        assertEquals(ApiError.Backend::class, state.error!!::class)
    }

    @Test
    fun `reject acknowledged with round rollover but snapshot failed does not show the new round`() = runBlocking {
        val previous = coherentState()
        api.rejectPartnerProposalsResponse = Response.success(TestDtos.negotiation("PENDING").copy(roundNumber = 3))
        api.schedulingSnapshotResponse = backendErrorResponse(503, "UNAVAILABLE")

        val state = coordinator.rejectPartnerProposals(previous, onPending = {})

        assertEquals(2, state.negotiation?.roundNumber)
        assertSame(previous.proposals, state.proposals)
        assertTrue(state.reconcileRequired)
        assertEquals(MUTATION_ACKNOWLEDGED_UNCONFIRMED, state.message)
    }

    @Test
    fun `failed mutation with failed snapshot keeps the mutation error primary and requires reconciliation`() = runBlocking {
        val previous = coherentState()
        api.submitProposalsResponse = backendErrorResponse(409, "SCHEDULING_SLOT_CONFLICT")
        api.schedulingSnapshotResponse = backendErrorResponse(503, "UNAVAILABLE")

        val state = coordinator.submitProposals(previous, listOf("2026-12-20T20:00:00Z"), onPending = {})

        assertEquals(BackendErrorCode.SchedulingSlotConflict, (state.error as ApiError.Backend).backendErrorCode)
        assertNull(state.message)
        assertSame(previous.negotiation, state.negotiation)
        assertTrue(state.reconcileRequired)
    }

    @Test
    fun `scheduling actions are refused without any request while reconciliation is required`() = runBlocking {
        val blocked = coherentState().copy(reconcileRequired = true)

        coordinator.submitProposals(blocked, listOf("2026-12-20T20:00:00Z"), onPending = {})
        coordinator.acceptProposal(blocked, "proposal-1", onPending = {})
        coordinator.rejectPartnerProposals(blocked, onPending = {})

        assertTrue(api.calls.isEmpty())
    }

    @Test
    fun `a successful snapshot replaces the tuple and clears required reconciliation`() = runBlocking {
        val state = coordinator.refresh(coherentState().copy(reconcileRequired = true), silent = true)

        assertEquals(false, state.reconcileRequired)
        assertEquals(1, state.proposals.size)
        assertNotNull(state.serverClockSnapshot)
    }

    @Test
    fun `invalid snapshots keep the previous tuple and require reconciliation`() = runBlocking {
        val invalid = listOf(
            "foreign connection" to snapshotDto(connection = TestDtos.connection().copy(id = "connection-9")),
            "foreign match" to snapshotDto(connection = TestDtos.connection().copy(matchId = "match-9")),
            "caller not a participant" to snapshotDto(connection = TestDtos.connection().copy(userAId = "user-7")),
            "malformed clock" to snapshotDto(serverTime = "not-a-time"),
            "negotiation of another connection" to snapshotDto(
                negotiation = TestDtos.negotiation("PENDING").copy(connectionId = "connection-9"),
            ),
            "missing negotiation after activation" to snapshotDto(negotiation = null),
            "missing availability after activation" to snapshotDto(availability = null),
            "availability on another clock" to snapshotDto(
                availability = TestDtos.schedulingAvailability(serverTime = "2026-12-19T11:59:00Z"),
            ),
            "proposal from a future round" to snapshotDto(proposals = listOf(TestDtos.proposal("PENDING").copy(roundNumber = 3))),
            "proposal of another connection" to snapshotDto(
                proposals = listOf(TestDtos.proposal("PENDING").copy(connectionId = "connection-9")),
            ),
            "pending with a negotiation" to snapshotDto(connection = TestDtos.connection(state = "SCHEDULING_PENDING")),
        )
        for ((case, response) in invalid) {
            val previous = coherentState()
            api.schedulingSnapshotResponse = response

            val state = coordinator.refresh(previous, silent = false)

            assertSame(case, previous.negotiation, state.negotiation)
            assertSame(case, previous.proposals, state.proposals)
            assertSame(case, previous.serverClockSnapshot, state.serverClockSnapshot)
            assertTrue(case, state.reconcileRequired)
            assertSame(case, SchedulingSnapshotInvalid, state.error)
        }
    }

    @Test
    fun `historical proposals and a closed connection remain valid`() = runBlocking {
        api.schedulingSnapshotResponse = snapshotDto(
            connection = TestDtos.connection(state = "CLOSED"),
            proposals = listOf(
                TestDtos.proposal("REJECTED").copy(id = "old", roundNumber = 1),
                TestDtos.proposal("PENDING").copy(userId = "user-2"),
            ),
        )

        val state = coordinator.refresh(coherentState(), silent = false)

        assertEquals(false, state.reconcileRequired)
        assertNull(state.error)
        assertEquals(listOf("old", "proposal-1"), state.proposals.map { it.id })
    }

    private fun coherentState() = baseState().copy(
        proposals = listOf(TestDtos.proposal("PENDING").toDomain()),
        availability = TestDtos.schedulingAvailability(serverTime = SNAPSHOT_TIME).toDomain(),
        serverClockSnapshot = ServerClockSnapshot(serverTimeEpochMillis = 1_000L, receivedAtElapsedRealtimeMillis = 10L),
    )

    private fun snapshotDto(
        connection: com.reals.app.data.dto.ConnectionResponseDto = TestDtos.connection(),
        negotiation: com.reals.app.data.dto.NegotiationResponseDto? = TestDtos.negotiation("PENDING"),
        proposals: List<com.reals.app.data.dto.ScheduleProposalResponseDto> = listOf(TestDtos.proposal("PENDING")),
        availability: com.reals.app.data.dto.SchedulingAvailabilityResponseDto? =
            TestDtos.schedulingAvailability(serverTime = SNAPSHOT_TIME),
        serverTime: String = SNAPSHOT_TIME,
    ): Response<SchedulingSnapshotResponseDto> = Response.success(
        SchedulingSnapshotResponseDto(
            connection = connection,
            negotiation = negotiation,
            proposals = proposals,
            availability = availability,
            serverTime = serverTime,
        ),
    )

    private fun baseState() = RealsRootUiState.Scheduling(
        session = TestDomain.session(),
        connectionId = "connection-1",
        matchId = "match-1",
        partnerName = "Alex",
        negotiation = TestDtos.negotiation("PENDING").copy(roundNumber = 2).toDomain(),
    )

    private fun schedulingDependencies(api: FakeRealsApi): SchedulingFeatureDependencies {
        val repository = SchedulingRepository(api, FakeAuthTokenProvider(), testApiExecutor())
        return SchedulingFeatureDependencies(
            getSnapshot = GetSchedulingSnapshotUseCase(repository),
            submitProposals = SubmitSchedulingProposalsUseCase(repository),
            acceptProposal = AcceptSchedulingProposalUseCase(repository),
            rejectPartnerProposals = RejectPartnerSchedulingProposalsUseCase(repository),
        )
    }

    private companion object {
        const val SNAPSHOT_TIME = "2026-12-19T12:00:00Z"
    }
}
