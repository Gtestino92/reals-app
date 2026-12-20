package com.reals.app.ui.root

import com.reals.app.core.network.ApiResult
import com.reals.app.core.network.ApiError
import com.reals.app.di.SchedulingFeatureDependencies
import com.reals.app.core.time.backendInstantOrNull
import com.reals.app.domain.model.ConnectionState
import com.reals.app.domain.model.NegotiationStatus
import com.reals.app.domain.model.SchedulingNegotiation
import com.reals.app.domain.model.SchedulingSnapshot

internal class SchedulingCoordinator(
    private val dependencies: SchedulingFeatureDependencies,
) {
    /**
     * Reads the consolidated scheduling snapshot. Negotiation, proposals, availability and
     * the server clock come from one backend transaction and are installed together, only
     * after [isCoherentFor] validates them. A failed read keeps the previous tuple; an
     * invalid one keeps it too and requires reconciliation before scheduling actions.
     */
    suspend fun refresh(
        current: RealsRootUiState.Scheduling,
        silent: Boolean,
    ): RealsRootUiState.Scheduling {
        val pending = current.copy(
            loading = current.negotiation == null && !silent,
            refreshing = current.negotiation != null,
            error = if (silent) current.error else null,
            message = if (silent) current.message else null,
        )

        return when (val snapshotResult = readSnapshot(current)) {
            is ApiResult.Failure -> pending.copy(
                loading = false,
                refreshing = false,
                error = if (silent) pending.error else snapshotResult.error,
                reconcileRequired = pending.reconcileRequired || snapshotResult.error === SchedulingSnapshotInvalid,
            )

            is ApiResult.Success -> pending.withSnapshot(snapshotResult.value).copy(
                loading = false,
                refreshing = false,
                error = if (silent) pending.error else null,
            )
        }
    }

    suspend fun submitProposals(
        current: RealsRootUiState.Scheduling,
        proposedDateTimes: List<String>,
        onPending: (RealsRootUiState.Scheduling) -> Unit,
    ): RealsRootUiState.Scheduling {
        if (current.reconcileRequired) return current.reconcileRequiredError()
        val expectedRoundNumber = current.negotiation?.roundNumber
            ?: return current.missingNegotiationError()
        val pending = current.copy(submitting = true, error = null, message = null)
        onPending(pending)

        val submitResult = dependencies.submitProposals(
            current.connectionId,
            expectedRoundNumber,
            proposedDateTimes,
        )
        return reconcileAfterMutation(pending, submitResult) { reconciled ->
            schedulingActionMessage(
                negotiation = reconciled.negotiation,
                pendingMessage = "Enviamos tus horarios.",
            )
        }
    }

    suspend fun acceptProposal(
        current: RealsRootUiState.Scheduling,
        proposalId: String,
        onPending: (RealsRootUiState.Scheduling) -> Unit,
    ): RealsRootUiState.Scheduling {
        if (current.reconcileRequired) return current.reconcileRequiredError()
        if (current.negotiation?.roundNumber == null) return current.missingNegotiationError()
        val pending = current.copy(submitting = true, error = null, message = null)
        onPending(pending)
        val acceptResult = dependencies.acceptProposal(current.connectionId, proposalId)
        return reconcileAfterMutation(pending, acceptResult) { reconciled ->
            schedulingActionMessage(
                negotiation = reconciled.negotiation,
                pendingMessage = "Aceptamos el horario.",
            )
        }
    }

    suspend fun rejectPartnerProposals(
        current: RealsRootUiState.Scheduling,
        onPending: (RealsRootUiState.Scheduling) -> Unit,
    ): RealsRootUiState.Scheduling {
        if (current.reconcileRequired) return current.reconcileRequiredError()
        val expectedRoundNumber = current.negotiation?.roundNumber
            ?: return current.missingNegotiationError()
        val pending = current.copy(submitting = true, error = null, message = null)
        onPending(pending)
        val rejectResult = dependencies.rejectPartnerProposals(
            current.connectionId,
            expectedRoundNumber,
        )
        return reconcileAfterMutation(pending, rejectResult) { reconciled ->
            rejectPartnerProposalsMessage(expectedRoundNumber, reconciled.negotiation)
        }
    }

    /**
     * The mutation response is only an acknowledgment: the screen shows what the following
     * validated snapshot says. If that snapshot cannot be read or is invalid, the previous
     * tuple stays unchanged (no new round with old proposals, availability or clock), actions
     * stay blocked until a snapshot succeeds, and success is not claimed beyond the
     * acknowledgment. A mutation is never retried.
     */
    private suspend fun reconcileAfterMutation(
        pending: RealsRootUiState.Scheduling,
        mutationResult: ApiResult<*>,
        successMessage: (RealsRootUiState.Scheduling) -> String,
    ): RealsRootUiState.Scheduling {
        val settled = pending.copy(submitting = false, submittingLabel = null)
        return when (val snapshotResult = readSnapshot(pending)) {
            is ApiResult.Success -> {
                val reconciled = settled.withSnapshot(snapshotResult.value)
                when (mutationResult) {
                    is ApiResult.Success -> reconciled.copy(error = null, message = successMessage(reconciled))
                    is ApiResult.Failure -> reconciled.copy(error = mutationResult.error, message = null)
                }
            }

            is ApiResult.Failure -> settled.copy(
                reconcileRequired = true,
                error = (mutationResult as? ApiResult.Failure)?.error ?: snapshotResult.error,
                message = if (mutationResult is ApiResult.Success) MUTATION_ACKNOWLEDGED_UNCONFIRMED else null,
            )
        }
    }

    private suspend fun readSnapshot(current: RealsRootUiState.Scheduling): ApiResult<SchedulingSnapshot> =
        when (val result = dependencies.getSnapshot(current.connectionId)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> if (result.value.isCoherentFor(current)) {
                result
            } else {
                ApiResult.Failure(SchedulingSnapshotInvalid)
            }
        }
}

internal const val MUTATION_ACKNOWLEDGED_UNCONFIRMED =
    "Recibimos tu respuesta, pero no pudimos actualizar la coordinaci\u00f3n. Actualiz\u00e1 para ver el estado actual."

/** A snapshot that does not belong to this screen or contradicts the scheduling contract. */
internal val SchedulingSnapshotInvalid =
    ApiError.Unexpected("No pudimos validar la coordinaci\u00f3n. Actualiz\u00e1 e intent\u00e1 nuevamente.")

/** Replaces the whole coherent tuple and clears any pending reconciliation. */
private fun RealsRootUiState.Scheduling.withSnapshot(snapshot: SchedulingSnapshot): RealsRootUiState.Scheduling =
    copy(
        negotiation = snapshot.negotiation,
        proposals = snapshot.proposals,
        availability = snapshot.availability,
        serverClockSnapshot = snapshot.serverClockSnapshot,
        reconcileRequired = false,
    )

/**
 * Validates a snapshot against the pinned contract for this screen: same connection and
 * match, the session user participates, the server time parses, and during
 * SCHEDULING_PENDING negotiation and availability are null with no proposals. In later
 * states (closed included) a negotiation of this connection exists, availability uses the
 * top-level clock, and every proposal belongs to this connection, to a participant and to
 * the current or an earlier round (historical proposals are valid).
 */
internal fun SchedulingSnapshot.isCoherentFor(screen: RealsRootUiState.Scheduling): Boolean {
    val clock = serverClockSnapshot ?: return false
    val participants = setOf(connection.userAId, connection.userBId)
    if (connection.id != screen.connectionId || connection.matchId != screen.matchId) return false
    if (screen.session.user.id !in participants) return false
    if (connection.state == ConnectionState.SchedulingPending) {
        return negotiation == null && availability == null && proposals.isEmpty()
    }
    val currentNegotiation = negotiation ?: return false
    val currentAvailability = availability ?: return false
    if (currentNegotiation.connectionId != screen.connectionId) return false
    val availabilityTime = currentAvailability.serverTime?.let { backendInstantOrNull(it) ?: return false }
    if (availabilityTime != null && availabilityTime.toEpochMilli() != clock.serverTimeEpochMillis) return false
    return proposals.all { proposal ->
        proposal.connectionId == screen.connectionId &&
            proposal.userId in participants &&
            proposal.roundNumber in 1..currentNegotiation.roundNumber
    }
}

private fun RealsRootUiState.Scheduling.reconcileRequiredError(): RealsRootUiState.Scheduling =
    copy(
        submitting = false,
        submittingLabel = null,
        error = error ?: SchedulingSnapshotInvalid,
        message = null,
    )

private fun RealsRootUiState.Scheduling.missingNegotiationError(): RealsRootUiState.Scheduling =
    copy(
        submitting = false,
        submittingLabel = null,
        error = ApiError.Unexpected("No encontramos la ronda actual. Actualizá la coordinación e intentá nuevamente."),
        message = null,
    )

private fun schedulingActionMessage(
    negotiation: SchedulingNegotiation?,
    pendingMessage: String,
): String = when (negotiation?.status) {
    NegotiationStatus.Confirmed -> "Horario confirmado."
    NegotiationStatus.Failed -> "No hubo acuerdo."
    else -> pendingMessage
}

private fun rejectPartnerProposalsMessage(
    previousRound: Int?,
    negotiation: SchedulingNegotiation?,
): String = when (negotiation?.status) {
    NegotiationStatus.Confirmed -> "Horario confirmado."
    NegotiationStatus.Failed -> "No hubo acuerdo."
    NegotiationStatus.Pending -> if (previousRound != null && negotiation.roundNumber > previousRound) {
        "Ambas listas fueron rechazadas. Se abrio una nueva ronda."
    } else {
        "Rechazaste las opciones recibidas."
    }
    else -> "Rechazaste las opciones recibidas."
}
