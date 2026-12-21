package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.core.network.ApiResult
import com.reals.app.core.network.BackendErrorCode
import com.reals.app.core.network.backendErrorCode
import com.reals.app.core.time.backendInstantOrNull
import com.reals.app.di.HomeFeatureDependencies
import com.reals.app.domain.model.BackendUser
import com.reals.app.domain.model.HomePendingAction
import com.reals.app.domain.model.HomeSnapshot
import com.reals.app.domain.model.HomeState
import com.reals.app.domain.model.HomeStatus
import com.reals.app.domain.model.ProfileStatus
import com.reals.app.domain.model.ProfileSnapshot
import com.reals.app.domain.model.ProfileOwnerKey
import com.reals.app.domain.model.ProvisionedSession
import com.reals.app.domain.model.profileOwnerKey
import com.reals.app.domain.model.sameProfileOwner
import com.reals.app.domain.model.SearchLocationInput
import com.reals.app.domain.model.VisualProfile
import com.reals.app.ui.matchmaking.HomeRoute
import com.reals.app.ui.matchmaking.HomeRouter
import com.reals.app.ui.matchmaking.HomeUiMapper
import com.reals.app.ui.matchmaking.LocalHiddenInteractions
import com.reals.app.ui.matchmaking.toHomeMatchmakingBlockedReasonUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Encapsulates the Home / matchmaking concerns of [RealsRootViewModel].
 *
 * Owns the matchmaking queue state, locally-hidden pending interactions, and the
 * shared [RealsRootUiState.Ready] home-loading pipeline. Other features can ask
 * the coordinator to reload home or return to home without knowing how the
 * routing or local bookkeeping works.
 */
internal class HomeCoordinator(
    private val uiState: MutableStateFlow<RealsRootUiState>,
    private val dependencies: HomeFeatureDependencies,
    private val scope: CoroutineScope,
    private val onOpenFirstChat: suspend (
        session: ProvisionedSession,
        matchId: String,
        chatId: String?,
    ) -> Unit,
    private val onOpenSecondChat: (
        session: ProvisionedSession,
        connectionId: String,
        matchId: String,
        partnerName: String?,
    ) -> Unit,
    private val onReloadActiveSession: suspend (user: BackendUser) -> Unit,
    private val pendingVisualReviewPhotoPrefetcher: PendingVisualReviewPhotoPrefetcher =
        NoOpPendingVisualReviewPhotoPrefetcher,
    private val getVisualProfile: (suspend (String) -> ApiResult<VisualProfile>)? = null,
    /** Live authentication check for a session handed to Home (sign-out or a new login fails it). */
    private val isSessionCurrent: (ProvisionedSession) -> Boolean = { true },
    /**
     * The live authentication session id. The retained Home is reused only while it equals
     * the returning session's id: [isSessionCurrent] is permissive for sessions it never saw.
     * Null (unknown) never reuses a retained Home.
     */
    private val liveAuthenticationSessionId: () -> String? = { null },
) {
    private val homeUiMapper = HomeUiMapper()
    private val homeRouter = HomeRouter()
    private var lastSearchLocation: SearchLocationInput? = null
    private var searchAttemptId = 0
    private var enqueueJob: Job? = null
    private var silentHomePollJob: Job? = null

    /**
     * Foreground Home work generation. Every foreground read or queue mutation starts a new
     * [HomeOperation]; an older one may no longer publish, route or start a fallback read.
     * Silent polls do not advance it and install only if it is unchanged.
     */
    private var homeGeneration = 0L

    /** The queue admission whose POST may be in flight; its outcome is never assumed. */
    private var admission: QueueAdmission? = null
    private val locallyHiddenPendingChatMatchIds = mutableSetOf<String>()
    private val locallyHiddenVisualMatchIds = mutableSetOf<String>()

    /**
     * The last confirmed Home of one owner, kept while an engagement screen replaces Ready.
     * Display-only: it seeds a return (no skeleton) and is never routed from.
     */
    private var retainedHome: RetainedHome? = null

    /**
     * The owner whose queue membership is uncertain (an uncertain queue write, a queue
     * disagreement, or a queue write in flight when Home was left). Independent of
     * [retainedHome]: it survives without a displayable Home and is cleared only by a
     * confirmed queue recovery or an owner invalidation. Nothing is replayed.
     */
    private var queueReconcileOwner: ProfileOwnerKey? = null

    /**
     * Queue writes (admission, leave, automatic re-entry) per owner: how many are still
     * outstanding and the [queueWriteSequence] of the last start or completion. A queue
     * recovery may clear uncertainty only from a sample taken with no write outstanding and
     * none started or completed during it ([QueueWriteMark.isSettledFor]).
     */
    private class QueueWriteTracker {
        var outstanding = 0
        var lastEvent = 0L
    }

    private val queueWrites = mutableMapOf<ProfileOwnerKey, QueueWriteTracker>()
    private var queueWriteSequence = 0L

    /** Queue-write state of one owner when a recovery started its reads. */
    private inner class QueueWriteMark(val owner: ProfileOwnerKey) {
        private val outstandingAtStart = queueWrites[owner]?.outstanding ?: 0
        private val sequenceAtStart = queueWriteSequence

        /** The sample followed every write of [owner] and no write started or ended during it. */
        fun isSettled(): Boolean =
            outstandingAtStart == 0 && (queueWrites[owner]?.lastEvent ?: 0L) <= sequenceAtStart
    }

    /**
     * Ownership of one foreground Home operation. It may publish only while it is the newest
     * operation, its session's authentication is still live, and only to the same
     * authenticated owner (session generation, user and profile). When the root state is not
     * a Ready Home, it may publish only if nothing has replaced the state it last published
     * or observed (navigation, sign-out, legal gate).
     *
     * A Ready result is merged onto the latest Ready state ([publish]): the operation owns the
     * Home data it read, while navigation and every other part changed by someone else after
     * the operation started are kept. Once the user navigates between Ready destinations, the
     * operation never navigates again (no route, no automatic engagement entry).
     */
    private inner class HomeOperation(
        val generation: Long,
        val session: ProvisionedSession,
        var expectedState: RealsRootUiState,
        /** Return and recovery operations also require the session's authentication to be the live one. */
        val requireLiveAuthentication: Boolean = false,
    ) {
        /** The Ready state the operation started from (or first published); concurrent changes are measured against it. */
        private var origin: RealsRootUiState.Ready? = expectedState as? RealsRootUiState.Ready
        private var expectedNavigation: HomeNavigation? = origin?.homeNavigation()
        private var navigatedAway = false

        /** A cancellation is pending: the operation must not enter an engagement automatically. */
        var autoEntrySuppressed = false

        fun isCurrent(): Boolean {
            if (generation != homeGeneration) return false
            if (!isSessionCurrent(session)) return false
            if (requireLiveAuthentication && liveAuthenticationSessionId() != session.authenticationSessionId) return false
            return when (val current = uiState.value) {
                is RealsRootUiState.Ready -> current.session.sameProfileOwner(session)
                else -> current === expectedState
            }
        }

        /** The user moved to another Ready destination after this operation started (sticky). */
        fun hasNavigatedAway(): Boolean {
            if (navigatedAway) return true
            val latest = uiState.value as? RealsRootUiState.Ready ?: return false
            val expected = expectedNavigation ?: return false
            if (latest.homeNavigation() != expected) navigatedAway = true
            return navigatedAway
        }

        fun canEnterEngagementAutomatically(): Boolean = !autoEntrySuppressed && !hasNavigatedAway()

        /** Callers check [isCurrent] first, synchronously. */
        fun publish(state: RealsRootUiState) {
            val next = if (state is RealsRootUiState.Ready) resolve(state) else state
            uiState.value = next
            expectedState = next
        }

        private fun resolve(ours: RealsRootUiState.Ready): RealsRootUiState.Ready {
            val theirs = uiState.value as? RealsRootUiState.Ready
            val base = origin
            if (theirs == null || base == null || !theirs.session.sameProfileOwner(ours.session)) {
                if (origin == null) origin = ours
                if (!navigatedAway) expectedNavigation = ours.homeNavigation()
                return ours
            }
            val merged = ours.mergedOnto(base = base, theirs = theirs, keepTheirNavigation = hasNavigatedAway())
            if (!navigatedAway) expectedNavigation = merged.homeNavigation()
            return merged
        }
    }

    private inner class QueueAdmission(val operation: HomeOperation) {
        var cancelRequested = false
        var cancelHandled = false
    }

    private fun beginHomeOperation(
        session: ProvisionedSession,
        requireLiveAuthentication: Boolean = false,
    ): HomeOperation {
        homeGeneration += 1
        return HomeOperation(homeGeneration, session, uiState.value, requireLiveAuthentication)
    }

    // -- Public API for RealsRootViewModel -------------------------------------

    fun beginMatchmakingLocationResolution() {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        searchAttemptId += 1
        uiState.value = current.copy(
            home = current.home.copy(
                matchmakingSearchPhase = MatchmakingSearchUiPhase.ResolvingLocation,
                homeError = null,
                homeMessage = null,
            ),
        )
    }

    fun failMatchmakingSearchPreparation() {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        uiState.value = current.copy(
            home = current.home.copy(
                matchmakingSearchPhase = MatchmakingSearchUiPhase.Failed,
                homeLoading = false,
            ),
        )
    }

    fun refreshHomeState() {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        if (current.home.homeReconcile == HomeReconcileNeed.Queue) {
            recoverQueueAndHome(current)
            return
        }

        scope.launch {
            loadHomeForReady(
                ready = current.copy(
                    // The previous error stays until the retry resolves (replaced by its
                    // result), so the error card and its retry action do not jump.
                    home = current.home.copy(
                        homeLoading = true,
                        homeMessage = null,
                    ),
                ),
                autoNavigateEngagements = current.home.screenModel?.matchmaking?.inQueue == true,
                retainErrorWhileLoading = true,
            )
        }
    }

    fun showHomeSurface(surface: HomeSurface) {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        if (current.home.surface == surface) return
        // Local notices belong to the surface where they were produced; errors stay because
        // they describe Home state that still needs recovery.
        val updated = current.copy(
            home = current.home.copy(surface = surface, homeMessage = null),
        )
        uiState.value = updated
        syncPendingVisualReviewPhotoPrefetch(updated)
    }

    fun cancelPendingVisualReviewPhotoPrefetch() {
        pendingVisualReviewPhotoPrefetcher.cancel()
    }

    /**
     * Status-first background revalidation. A full snapshot is read only when the
     * version changed or is unknown, the status is dirty, backend time reached the status
     * marker or a remembered boundary (equality included), or reconciliation is required.
     * The confirmed Home stays visible meanwhile. Results are bound to the polling owner
     * and to the foreground generation: any foreground load, queue mutation, navigation,
     * owner change or other Home installation in flight discards them. A failed status read
     * changes nothing. Once the status established that the retained Home must be refreshed,
     * a failed or unsettled snapshot keeps the confirmed content but marks it as requiring
     * reconciliation (Search and automatic entry blocked, no loading screen) and keeps the
     * advertised boundary; a later confirmed read clears it.
     */
    fun pollHomeStateSilently() {
        val start = uiState.value as? RealsRootUiState.Ready ?: return
        if (silentHomePollJob?.isActive == true) return
        if (start.home.hasForegroundHomeWork()) return
        if (!isSessionCurrent(start.session)) return
        val generation = homeGeneration
        val startNavigation = start.homeNavigation()
        // Sticky across ownership checks: once one sees changed navigation, the result is data only.
        var navigatedAway = false
        fun owned(): RealsRootUiState.Ready? {
            val latest = uiState.value as? RealsRootUiState.Ready ?: return null
            if (generation != homeGeneration || !isSessionCurrent(start.session)) return null
            if (!latest.session.sameProfileOwner(start.session)) return null
            if (latest.home.hasForegroundHomeWork()) return null
            if (latest.homeNavigation() != startNavigation) navigatedAway = true
            return latest
        }

        silentHomePollJob = scope.launch {
            val status = (dependencies.getHomeStatus() as? ApiResult.Success)?.value ?: return@launch
            val latest = owned() ?: return@launch

            val boundary = status.rememberAdvertisedBoundary(latest.home.homeRefreshBoundary)
            val requiresFullRefresh = latest.home.homeState == null ||
                latest.home.homeStatusVersion != status.version ||
                status.dirty ||
                status.isHomeWakeUpDue() ||
                status.reachesBoundary(boundary) ||
                latest.home.homeReconcile != HomeReconcileNeed.None
            if (!requiresFullRefresh) {
                if (boundary != latest.home.homeRefreshBoundary) {
                    uiState.value = latest.copy(home = latest.home.copy(homeRefreshBoundary = boundary))
                }
                return@launch
            }

            val snapshotResult = readSettledHomeSnapshot(
                owner = start.session,
                canContinue = { owned()?.canInstallSilentHomeFrom(latest) == true },
            ) { dependencies.getHomeSnapshot() }
            val current = owned() ?: return@launch
            if (!current.canInstallSilentHomeFrom(latest)) return@launch
            when (snapshotResult) {
                is ApiResult.Success -> publishHomeSuccess(
                    operation = null,
                    ready = current,
                    snapshot = snapshotResult.value,
                    autoNavigateEngagements = current.home.screenModel?.matchmaking?.inQueue == true,
                    // A confirmed read resolves a failed Home read, but never an uncertain queue write.
                    reconcile = current.home.homeReconcile.afterConfirmedHomeRead(),
                    mayEnterEngagement = !navigatedAway,
                )

                // The retained Home is known to be stale: keep it visible but unconfirmed.
                is ApiResult.Failure -> uiState.value = current.copy(
                    home = current.home.copy(
                        homeRefreshBoundary = status.rememberAdvertisedBoundary(current.home.homeRefreshBoundary),
                        homeReconcile = current.home.homeReconcile.afterFailedHomeRead(),
                        homeError = snapshotResult.error,
                    ),
                )
            }
        }
    }

    fun enqueueMatchmaking(location: SearchLocationInput) {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        searchAttemptId += 1
        enqueueMatchmakingForAttempt(current, location, searchAttemptId)
    }

    fun enqueueMatchmakingFromResolvedDeviceLocation(location: SearchLocationInput) {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        if (current.home.matchmakingSearchPhase != MatchmakingSearchUiPhase.ResolvingLocation) return
        enqueueMatchmakingForAttempt(current, location, searchAttemptId)
    }

    private fun enqueueMatchmakingForAttempt(
        current: RealsRootUiState.Ready,
        location: SearchLocationInput,
        attemptId: Int,
    ) {
        if (attemptId != searchAttemptId) return
        // An earlier POST may still commit; its outcome is reconciled before another attempt.
        if (admission != null) return
        if (current.home.homeReconcile != HomeReconcileNeed.None) return
        val operation = beginHomeOperation(current.session)
        val attempt = QueueAdmission(operation)
        admission = attempt
        enqueueJob = scope.launch {
            try {
                runAdmission(attempt, current, location)
            } finally {
                if (admission === attempt) admission = null
            }
        }
    }

    /**
     * One admission attempt, including the reconciliation of its outcome. The attempt stays
     * registered until the end, so a cancellation that arrives while the outcome is being
     * reconciled is still applied by leaving the queue afterwards.
     */
    private suspend fun runAdmission(
        attempt: QueueAdmission,
        current: RealsRootUiState.Ready,
        location: SearchLocationInput,
    ) {
        val operation = attempt.operation
        run {
            lastSearchLocation = location
            val pending = current.copy(
                home = current.home.copy(
                    homeLoading = true,
                    homeError = null,
                    homeMessage = null,
                    matchmakingBlockedReason = null,
                    matchmakingSearchPhase = MatchmakingSearchUiPhase.JoiningQueue,
                ),
            )
            operation.publish(pending)
            val result = trackQueueWrite(operation) { dependencies.enqueueMatchmaking(location) }
            if (!operation.isCurrent()) return

            if (attempt.cancelRequested) {
                attempt.cancelHandled = true
                if (result is ApiResult.Failure && result.error.isDefiniteRejection()) {
                    loadHomeFor(
                        operation = operation,
                        ready = pending.copy(
                            home = pending.home.copy(matchmakingSearchPhase = MatchmakingSearchUiPhase.Idle),
                        ),
                        publishLoadingState = false,
                        autoNavigateEngagements = false,
                    )
                } else {
                    // The user asked to cancel and the POST may have committed: leave explicitly.
                    leaveQueueAndReconcile(operation, pending)
                }
                return
            }

            when (result) {
                is ApiResult.Success -> loadHomeFor(
                    operation = operation,
                    ready = pending.copy(
                        home = pending.home.copy(
                            homeLoading = true,
                            homeMessage = null,
                            matchmakingSearchPhase = MatchmakingSearchUiPhase.Searching,
                        ),
                    ),
                    autoNavigateEngagements = true,
                )

                is ApiResult.Failure -> when {
                    result.error.isNormalMatchmakingAvailabilityError() -> {
                        val availabilityBlocked = pending.copy(
                            home = pending.home.copy(
                                screenModel = buildHomeScreenModel(
                                    home = pending.home.homeState,
                                    localMatchmakingBlockedReason = result.error,
                                ),
                                homeLoading = false,
                                homeError = null,
                                matchmakingBlockedReason = result.error,
                                matchmakingSearchPhase = MatchmakingSearchUiPhase.Failed,
                            ),
                        )
                        operation.publish(availabilityBlocked)
                        loadHomeFor(
                            operation = operation,
                            ready = availabilityBlocked,
                            publishLoadingState = false,
                            autoNavigateEngagements = false,
                        )
                    }

                    result.error.isDefiniteRejection() -> operation.publish(
                        pending.copy(
                            home = pending.home.copy(
                                screenModel = buildHomeScreenModel(
                                    home = pending.home.homeState,
                                    localMatchmakingBlockedReason = null,
                                ),
                                homeLoading = false,
                                homeError = result.error,
                                matchmakingBlockedReason = null,
                                matchmakingSearchPhase = MatchmakingSearchUiPhase.Failed,
                            ),
                        ),
                    )

                    else -> reconcileQueueAndHome(
                        operation = operation,
                        base = pending,
                        error = result.error,
                        intendedInQueue = true,
                        uncertainWrite = true,
                    )
                }
            }
        }
        applyLateCancellation(attempt)
    }

    /**
     * A cancellation requested while the admission outcome was being reconciled. The whole
     * admission (POST, follow-up reads) is one [HomeOperation], so the cancellation is bound
     * to it: it leaves the queue only while that operation is still current (no newer
     * search, leave, refresh or owner) and the reconciled Home still shows membership or an
     * unknown outcome. Automatic engagement entry is suppressed once cancellation is pending.
     */
    private fun applyLateCancellation(attempt: QueueAdmission) {
        if (!attempt.cancelRequested || attempt.cancelHandled) return
        attempt.cancelHandled = true
        if (!attempt.operation.isCurrent()) return
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        val queued = current.home.homeState?.matchmaking?.inQueue == true ||
            current.home.homeReconcile == HomeReconcileNeed.Queue
        if (queued) leaveMatchmakingQueue()
    }

    /**
     * Cancels the search. Before the admission POST is sent (location resolution) nothing
     * can have committed, so Home returns to idle. While the POST is in flight, cancellation
     * is recorded and applied after its outcome: a sent POST may have committed even if this
     * client never learns it, so the queue is left explicitly and then reconciled.
     */
    fun cancelMatchmakingSearch() {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        val inQueue = current.home.screenModel?.matchmaking?.inQueue == true ||
            current.home.homeState?.matchmaking?.inQueue == true

        val pendingAdmission = admission
        if (pendingAdmission != null && pendingAdmission.operation.isCurrent()) {
            searchAttemptId += 1
            pendingAdmission.cancelRequested = true
            pendingAdmission.operation.autoEntrySuppressed = true
            return
        }

        if (inQueue || current.home.matchmakingSearchPhase == MatchmakingSearchUiPhase.Searching) {
            searchAttemptId += 1
            leaveMatchmakingQueue()
            return
        }

        // Before the POST (location resolution), or a joining state with no POST from this
        // coordinator in flight, nothing can have committed.
        if (
            current.home.matchmakingSearchPhase == MatchmakingSearchUiPhase.ResolvingLocation ||
            current.home.matchmakingSearchPhase == MatchmakingSearchUiPhase.JoiningQueue
        ) {
            searchAttemptId += 1
            uiState.value = current.copy(
                home = current.home.copy(
                    homeLoading = false,
                    homeError = null,
                    homeMessage = null,
                    matchmakingSearchPhase = MatchmakingSearchUiPhase.Idle,
                ),
            )
        }
    }

    fun leaveMatchmakingQueue() {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        val operation = beginHomeOperation(current.session)

        scope.launch {
            val pending = current.copy(
                home = current.home.copy(
                    homeLoading = true,
                    homeError = null,
                    homeMessage = null,
                ),
            )
            operation.publish(pending)
            leaveQueueAndReconcile(operation, pending)
        }
    }

    /**
     * Sends the leave request and reconciles. A confirmed leave reads Home and verifies queue
     * membership only if Home still reports it (re-entry can win). A failed leave always
     * reconciles queue and Home; an unknown outcome keeps Search blocked until an explicit
     * refresh confirms it.
     */
    private suspend fun leaveQueueAndReconcile(
        operation: HomeOperation,
        pending: RealsRootUiState.Ready,
    ) {
        val result = trackQueueWrite(operation) { dependencies.leaveQueue() }
        if (!operation.isCurrent()) return
        val base = pending.copy(
            home = pending.home.copy(
                homeLoading = true,
                homeMessage = null,
                matchmakingSearchPhase = MatchmakingSearchUiPhase.Idle,
            ),
        )
        when (result) {
            is ApiResult.Success -> reconcileQueueAndHome(
                operation = operation,
                base = base,
                error = null,
                intendedInQueue = false,
                uncertainWrite = false,
                alwaysCheckQueue = false,
            )

            is ApiResult.Failure -> reconcileQueueAndHome(
                operation = operation,
                base = base,
                error = result.error,
                intendedInQueue = false,
                uncertainWrite = !result.error.isDefiniteRejection(),
            )
        }
    }

    /** Explicit recovery after an uncertain queue write: Home and queue must agree. */
    private fun recoverQueueAndHome(
        current: RealsRootUiState.Ready,
        requireLiveAuthentication: Boolean = false,
    ) {
        val operation = beginHomeOperation(current.session, requireLiveAuthentication)
        scope.launch {
            recoverQueueAndHomeFor(
                operation = operation,
                // As in refreshHomeState: the error stays until the recovery resolves.
                loading = current.copy(home = current.home.copy(homeLoading = true, homeMessage = null)),
            )
        }
    }

    /** [loading] already requires queue reconciliation; its caller notice and surface are kept. */
    private suspend fun recoverQueueAndHomeFor(operation: HomeOperation, loading: RealsRootUiState.Ready) {
        // A recovery superseded before it runs publishes no loading state and sends no read.
        if (!operation.isCurrent()) return
        operation.publish(loading)
        reconcileQueueAndHome(
            operation = operation,
            base = loading,
            error = null,
            intendedInQueue = null,
            uncertainWrite = false,
        )
    }

    /**
     * Reads Home and the queue and installs Home only when both belong to this owner and
     * agree on membership. The queue is skipped only when [alwaysCheckQueue] is false and
     * Home reports no membership. After an [uncertainWrite], agreement clears the
     * uncertainty only if it shows the intended effect ([intendedInQueue]); otherwise Search
     * stays blocked until an explicit refresh. [error] is shown unless the reconciled state
     * is the intended one. Disagreement or a failed read keeps the last confirmed Home with
     * reconciliation required. Nothing is replayed.
     */
    private suspend fun reconcileQueueAndHome(
        operation: HomeOperation,
        base: RealsRootUiState.Ready,
        error: ApiError?,
        intendedInQueue: Boolean?,
        uncertainWrite: Boolean,
        alwaysCheckQueue: Boolean = true,
        writeFollowUpAllowed: Boolean = true,
    ) {
        val writes = QueueWriteMark(operation.session.profileOwnerKey())
        val snapshotResult = readSettledHomeSnapshot(operation.session, operation::isCurrent) {
            dependencies.getHomeSnapshot()
        }
        if (!operation.isCurrent()) return
        val snapshot = (snapshotResult as? ApiResult.Success)?.value
        val queueResult = if (snapshot != null && (alwaysCheckQueue || snapshot.home.matchmaking.inQueue)) {
            dependencies.getQueueStatus()
        } else {
            null
        }
        if (!operation.isCurrent()) return

        val queue = (queueResult as? ApiResult.Success)?.value
        val agreed = snapshot != null && (
            queueResult == null ||
                (queue != null && queue.userId == operation.session.user.id && queue.inQueue == snapshot.home.matchmaking.inQueue)
            )
        val writesSettled = writes.isSettled()
        if (snapshot != null && !writesSettled && writeFollowUpAllowed && !hasOutstandingQueueWrite(operation.session)) {
            // A queue write ended during these reads: they may straddle it, so sample once more.
            reconcileQueueAndHome(
                operation = operation,
                base = base,
                error = error,
                intendedInQueue = intendedInQueue,
                uncertainWrite = uncertainWrite,
                alwaysCheckQueue = alwaysCheckQueue,
                writeFollowUpAllowed = false,
            )
            return
        }
        // Reads that may precede an outstanding write never settle membership: the last
        // confirmed Home stays, reconciliation stays required and the write is not replayed.
        if (!agreed || !writesSettled) {
            val failure = error
                ?: (snapshotResult as? ApiResult.Failure)?.error
                ?: (queueResult as? ApiResult.Failure)?.error
                ?: HomeQueueDisagreement
            operation.publish(
                base.copy(
                    home = base.home.copy(
                        homeLoading = false,
                        homeError = failure,
                        homeReconcile = HomeReconcileNeed.Queue,
                        matchmakingSearchPhase = MatchmakingSearchUiPhase.Failed,
                    ),
                ),
            )
            return
        }

        val reachedIntent = intendedInQueue != null && snapshot!!.home.matchmaking.inQueue == intendedInQueue
        val reconcile = if (uncertainWrite && !reachedIntent) HomeReconcileNeed.Queue else HomeReconcileNeed.None
        // Home and queue agreed for this owner: the confirmed recovery ends the retained requirement.
        if (reconcile == HomeReconcileNeed.None) clearQueueReconcileFor(operation.session)
        publishHomeSuccess(
            operation = operation,
            ready = base,
            snapshot = snapshot!!,
            autoNavigateEngagements = false,
            reconcile = reconcile,
            error = error.takeUnless { reachedIntent },
        )
    }

    fun dismissSecondChatFromHome(connectionId: String) {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        // A retained or unconfirmed Home is display-only.
        if (!current.home.allowsEngagementActions()) return
        val cleanConnectionId = connectionId.trim()
        if (cleanConnectionId.isBlank()) return
        val operation = beginHomeOperation(current.session)

        scope.launch {
            val pending = current.copy(
                home = current.home.copy(
                    homeLoading = true,
                    homeError = null,
                    homeMessage = null,
                ),
            )
            operation.publish(pending)

            val result = dependencies.dismissSecondChat(cleanConnectionId)
            if (!operation.isCurrent()) return@launch
            when (result) {
                is ApiResult.Success -> loadHomeFor(
                    operation = operation,
                    ready = pending.copy(
                        home = pending.home.copy(
                            homeLoading = true,
                            homeMessage = "Eliminamos este segundo chat de tu Home.",
                        ),
                    ),
                    autoNavigateEngagements = false,
                )

                is ApiResult.Failure -> operation.publish(
                    pending.copy(
                        home = pending.home.copy(
                            homeLoading = false,
                            homeError = result.error,
                        ),
                    ),
                )
            }
        }
    }

    /**
     * Loads the home for an arbitrary [RealsRootUiState.Ready] state, optionally
     * publishing a loading indicator and auto-navigating to a pending engagement.
     * The read is a new [HomeOperation]: a newer foreground operation, replaced
     * authentication, owner change or non-Ready navigation discards its success, failure,
     * follow-up read and routing; same-owner Ready navigation keeps the newer destination.
     * A failure keeps the last confirmed Home with reconciliation required.
     */
    suspend fun loadHomeForReady(
        ready: RealsRootUiState.Ready,
        publishLoadingState: Boolean = true,
        autoNavigateEngagements: Boolean = false,
        preloadedHome: HomeSnapshot? = null,
        allowDraftHomeWithoutInteractions: Boolean = false,
        retainErrorWhileLoading: Boolean = false,
        requireLiveAuthentication: Boolean = false,
    ) {
        // A load that consumes the retained queue requirement is bound to the live authentication.
        val liveBound = requireLiveAuthentication || queueReconcileOwner == ready.session.profileOwnerKey()
        // An obsolete authentication is rejected before it supersedes the live owner's operation:
        // it never advances the shared generation, publishes or reads.
        if (liveBound && !isLiveOwner(ready.session)) return
        val operation = beginHomeOperation(session = ready.session, requireLiveAuthentication = liveBound)
        // Nothing, not even the loading state, is published for an obsolete operation.
        if (!operation.isCurrent()) return
        // A fresh or seeded Ready must not forget an uncertain queue write recorded for this
        // owner: Home and the queue are read together, never the write replayed.
        if (ready.home.homeReconcile == HomeReconcileNeed.Queue || isQueueReconcileRequiredFor(ready.session)) {
            recoverQueueAndHomeFor(
                operation = operation,
                loading = ready.copy(
                    home = ready.home.copy(
                        homeLoading = true,
                        homeError = ready.home.homeError.takeIf { retainErrorWhileLoading },
                        homeReconcile = HomeReconcileNeed.Queue,
                    ),
                ),
            )
            return
        }
        loadHomeFor(
            operation = operation,
            ready = ready,
            publishLoadingState = publishLoadingState,
            autoNavigateEngagements = autoNavigateEngagements,
            preloadedHome = preloadedHome,
            allowDraftHomeWithoutInteractions = allowDraftHomeWithoutInteractions,
            retainErrorWhileLoading = retainErrorWhileLoading,
        )
    }

    /** The Home read of [operation]; follow-up reads of a mutation stay in the mutation's operation. */
    private suspend fun loadHomeFor(
        operation: HomeOperation,
        ready: RealsRootUiState.Ready,
        publishLoadingState: Boolean = true,
        autoNavigateEngagements: Boolean = false,
        preloadedHome: HomeSnapshot? = null,
        allowDraftHomeWithoutInteractions: Boolean = false,
        retainErrorWhileLoading: Boolean = false,
    ) {
        val allowDraftHome = allowDraftHomeWithoutInteractions || ready.home.allowDraftHomeWithoutInteractions
        val readyForHome = ready.copy(
            home = ready.home.copy(
                allowDraftHomeWithoutInteractions = allowDraftHome,
            ),
        )
        if (preloadedHome != null && preloadedHome.belongsTo(ready.session)) {
            publishHomeSuccess(
                operation = operation,
                ready = readyForHome,
                snapshot = preloadedHome,
                autoNavigateEngagements = autoNavigateEngagements,
            )
            return
        }

        if (publishLoadingState) {
            operation.publish(
                readyForHome.copy(
                    home = readyForHome.home.copy(
                        homeLoading = true,
                        // A manual retry keeps its error until the read replaces it.
                        homeError = readyForHome.home.homeError.takeIf { retainErrorWhileLoading },
                    ),
                ),
            )
        }

        val homeResult = if (preloadedHome != null) {
            ApiResult.Failure(HomeSnapshotOwnerMismatch)
        } else {
            readSettledHomeSnapshot(ready.session, operation::isCurrent) { dependencies.getHomeSnapshot() }
        }
        if (!operation.isCurrent()) return
        when (homeResult) {
            is ApiResult.Success -> {
                publishHomeSuccess(
                    operation = operation,
                    ready = readyForHome,
                    snapshot = homeResult.value,
                    autoNavigateEngagements = autoNavigateEngagements,
                    reconcile = readyForHome.home.homeReconcile.afterConfirmedHomeRead(),
                )
            }

            is ApiResult.Failure -> operation.publish(readyForHome.withFailedHomeRead(homeResult.error))
        }
    }

    /**
     * Returns from profile management to Home. Search stays disabled (homeLoading) while
     * the return is verified. A retained same-owner Home is reused after one status read
     * when it is provably current (see [canReuseRetainedHomeAfterProfileManagement] and
     * [HomeStatus.confirmsRetainedHome]); otherwise the full snapshot is read. If the user
     * navigated meanwhile (for example, reopened management), the return neither closes
     * management nor starts the fallback read: an unconfirmed Home stays reconcile-required.
     */
    fun closeProfileManagementWithHomeReload(current: RealsRootUiState.Ready) {
        if (current.session.profileSnapshot !is com.reals.app.domain.model.ProfileSnapshot.Found) return
        val operation = beginHomeOperation(current.session)

        scope.launch {
            val safeCurrent = current.withoutStaleHomeForKnownDraftProfile()
            val loading = safeCurrent.copy(
                home = safeCurrent.home.copy(
                    homeLoading = true,
                    homeError = null,
                    homeMessage = null,
                ),
            )
            operation.publish(loading)

            if (loading.canReuseRetainedHomeAfterProfileManagement()) {
                val status = (dependencies.getHomeStatus() as? ApiResult.Success)?.value
                // An obsolete return must not reuse, fall back to a full read or publish.
                if (!operation.isCurrent()) return@launch
                val latest = uiState.value as? RealsRootUiState.Ready
                val confirmed = status != null &&
                    latest != null &&
                    latest.isUnchangedHomeReturnOf(loading) &&
                    status.confirmsRetainedHome(latest.home)
                if (operation.hasNavigatedAway()) {
                    operation.publish(
                        loading.copy(
                            home = loading.home.copy(
                                homeLoading = false,
                                homeReconcile = if (confirmed) {
                                    loading.home.homeReconcile
                                } else {
                                    loading.home.homeReconcile.afterFailedHomeRead()
                                },
                            ),
                        ),
                    )
                    return@launch
                }
                if (confirmed) {
                    routeFromHomeScreenModel(
                        operation = operation,
                        ready = latest!!.copy(
                            editingActiveProfile = false,
                            profileManagementDestination = null,
                            home = latest.home.copy(homeLoading = false),
                        ),
                        autoNavigateEngagements = false,
                    )
                    return@launch
                }
            }

            val homeResult = readSettledHomeSnapshot(current.session, operation::isCurrent) {
                dependencies.getHomeSnapshot()
            }
            if (!operation.isCurrent()) return@launch
            when (homeResult) {
                is ApiResult.Success -> {
                    val refreshed = readyWithHomeSuccess(
                        ready = loading.copy(
                            editingActiveProfile = false,
                            profileManagementDestination = null,
                        ),
                        snapshot = homeResult.value,
                        reconcile = loading.home.homeReconcile.afterConfirmedHomeRead(),
                    )
                    if (homeResult.value.home.canRemainInHomeForProfileStatus()) {
                        routeFromHomeScreenModel(
                            operation = operation,
                            ready = refreshed,
                            autoNavigateEngagements = false,
                        )
                    } else {
                        operation.publish(refreshed)
                    }
                }

                is ApiResult.Failure -> operation.publish(loading.withFailedHomeRead(homeResult.error))
            }
        }
    }

    /**
     * Reloads home after a session is provisioned (e.g. after account reactivation
     * or coming back from a non-home feature). Reuses [lastSearchLocation] when
     * available so the user resumes the matchmaking queue without leaving home.
     */
    suspend fun reenterMatchmakingOrLoadHome(session: ProvisionedSession) {
        val location = lastSearchLocation

        if (location == null) {
            loadHomeForReady(
                ready = RealsRootUiState.Ready(
                    session = session,
                    home = HomeUiState(homeLoading = true),
                ),
                autoNavigateEngagements = false,
            )
            return
        }

        val ready = RealsRootUiState.Ready(
            session = session,
            home = HomeUiState(homeLoading = false),
        )
        val operation = beginHomeOperation(session)

        if (!operation.isCurrent()) return
        val enqueueResult = trackQueueWrite(operation) { dependencies.enqueueMatchmaking(location) }
        if (!operation.isCurrent()) return
        when (enqueueResult) {
            is ApiResult.Success -> loadHomeFor(
                operation = operation,
                ready = ready.copy(
                    home = ready.home.copy(
                        matchmakingBlockedReason = null,
                        homeMessage = "Aprobaste el chat. Te avisaremos si la otra persona tambi\u00e9n aprueba.",
                    ),
                ),
                publishLoadingState = false,
                autoNavigateEngagements = true,
            )

            is ApiResult.Failure -> {
                if (!enqueueResult.error.isDefiniteRejection()) {
                    // The automatic re-entry may have committed; reconcile, never replay it.
                    reconcileQueueAndHome(
                        operation = operation,
                        base = ready.copy(
                            home = ready.home.copy(
                                homeMessage = "Aprobaste el chat. No pudimos volver a iniciar la b\u00fasqueda autom\u00e1ticamente.",
                            ),
                        ),
                        error = enqueueResult.error,
                        intendedInQueue = true,
                        uncertainWrite = true,
                    )
                    return
                }
                val normalAvailability = enqueueResult.error.isNormalMatchmakingAvailabilityError()
                val readyForRefresh = ready.copy(
                    home = ready.home.copy(
                        screenModel = if (normalAvailability) {
                            buildHomeScreenModel(
                                home = ready.home.homeState,
                                localMatchmakingBlockedReason = enqueueResult.error,
                            )
                        } else {
                            ready.home.screenModel
                        },
                        homeLoading = false,
                        homeError = null,
                        homeMessage = if (normalAvailability) {
                            null
                        } else {
                            "Aprobaste el chat. No pudimos volver a iniciar la b\u00fasqueda autom\u00e1ticamente."
                        },
                        matchmakingBlockedReason = enqueueResult.error,
                        matchmakingSearchPhase = if (normalAvailability) {
                            MatchmakingSearchUiPhase.Failed
                        } else {
                            ready.home.matchmakingSearchPhase
                        },
                    ),
                )
                if (normalAvailability) {
                    operation.publish(readyForRefresh)
                }

                loadHomeFor(
                    operation = operation,
                    ready = readyForRefresh,
                    publishLoadingState = false,
                    autoNavigateEngagements = false,
                )
            }
        }
    }

    /**
     * Returns to Home from an engagement screen (chat, scheduling, visual review, partner
     * profile) or reloads it for a notification or an engagement result. A usable retained
     * Home of the same live owner is shown at once, with actions and Search disabled
     * (homeLoading) until the full read confirms it; without one the initial loading state
     * is kept. The retained Home is display-only: only the confirmed read routes, through
     * the shared engagement gate. A retained queue requirement routes the return through
     * queue recovery. [message], [surface] and [autoNavigateEngagements] keep the caller's
     * intent; [keepLocalMatchmakingBlocker] false drops the retained local Search blocker.
     */
    suspend fun returnHome(
        session: ProvisionedSession,
        message: String? = null,
        surface: HomeSurface = HomeSurface.Overview,
        autoNavigateEngagements: Boolean = false,
        keepLocalMatchmakingBlocker: Boolean = true,
    ) {
        // Leaving a same-owner Ready (for example, a notification opened on Home) retains it first.
        (uiState.value as? RealsRootUiState.Ready)
            ?.takeIf { it.session.sameProfileOwner(session) }
            ?.let(::retainHomeFrom)
        loadHomeForReady(
            ready = seededReturnReady(
                session = session,
                home = HomeUiState(
                    surface = surface,
                    homeLoading = true,
                    homeMessage = message,
                ),
                keepLocalMatchmakingBlocker = keepLocalMatchmakingBlocker,
            ),
            publishLoadingState = true,
            autoNavigateEngagements = autoNavigateEngagements,
            allowDraftHomeWithoutInteractions = true,
            requireLiveAuthentication = true,
        )
    }

    /**
     * Records the Home group of [ready] for its owner before an engagement replaces it. A
     * different owner replaces every retained value. A queue requirement is recorded
     * independently of whether a displayable Home exists. An outstanding queue write needs
     * no record here: every Home load of its owner recovers while it is outstanding, and a
     * superseded write records its own uncertainty when it ends ([trackQueueWrite]).
     */
    fun retainHomeFrom(ready: RealsRootUiState.Ready) {
        // An obsolete Ready neither records nor drops anything of the live owner.
        if (!isLiveOwner(ready.session)) return
        val owner = ready.session.profileOwnerKey()
        if (retainedHome?.owner != owner) retainedHome = null
        if (queueReconcileOwner != null && queueReconcileOwner != owner) queueReconcileOwner = null
        if (ready.home.homeReconcile == HomeReconcileNeed.Queue) queueReconcileOwner = owner
        val home = ready.home
        val homeState = home.homeState
        if (homeState == null || home.screenModel == null) return
        val previous = retainedHome
        retainedHome = RetainedHome(
            owner = owner,
            homeState = homeState,
            statusVersion = home.homeStatusVersion,
            refreshBoundary = home.homeRefreshBoundary,
            homeReadRequired = home.homeReconcile != HomeReconcileNeed.None,
            matchmakingBlockedReason = home.matchmakingBlockedReason,
            affinity = when {
                // A questionnaire write may still change the answers: do not retain them.
                ready.affinityQuestionnaire.mutation != null -> null
                ready.affinityHomeSummary.isCompleteFor(owner) -> ready.affinityHomeSummary
                else -> previous?.affinity
            },
        )
    }

    /** Drops every retained Home value (sign-out, account deletion, restriction, session end). */
    fun clearRetainedHome() {
        retainedHome = null
        queueReconcileOwner = null
    }

    /** A Ready for [session] seeded with its usable retained Home, or [home] alone. */
    private fun seededReturnReady(
        session: ProvisionedSession,
        home: HomeUiState,
        keepLocalMatchmakingBlocker: Boolean,
    ): RealsRootUiState.Ready {
        val queueRequired = isQueueReconcileRequiredFor(session)
        val retained = usableRetainedHome(session)
        if (retained == null) {
            return RealsRootUiState.Ready(
                session = session,
                home = if (queueRequired) home.copy(homeReconcile = HomeReconcileNeed.Queue) else home,
            )
        }
        val blocker = retained.matchmakingBlockedReason.takeIf { keepLocalMatchmakingBlocker }
        return RealsRootUiState.Ready(
            session = session,
            home = home.copy(
                homeState = retained.homeState,
                homeStatusVersion = retained.statusVersion,
                homeRefreshBoundary = retained.refreshBoundary,
                homeReconcile = when {
                    queueRequired -> HomeReconcileNeed.Queue
                    retained.homeReadRequired -> HomeReconcileNeed.Home
                    else -> HomeReconcileNeed.None
                },
                // Rebuilt with the interactions hidden locally while away.
                screenModel = buildHomeScreenModel(
                    home = retained.homeState,
                    localMatchmakingBlockedReason = blocker,
                ),
                matchmakingBlockedReason = blocker,
            ),
            affinityHomeSummary = retained.affinity ?: AffinityHomeSummaryUiState(),
        )
    }

    /** The retained Home, only for the same owner whose authentication is still live. */
    private fun usableRetainedHome(session: ProvisionedSession): RetainedHome? {
        val retained = retainedHome ?: return null
        // An obsolete session never reads nor drops the live owner's retained Home.
        if (!isLiveOwner(session)) return null
        if (retained.owner != session.profileOwnerKey()) {
            retainedHome = null
            return null
        }
        return retained
    }

    private fun isQueueReconcileRequiredFor(session: ProvisionedSession): Boolean {
        if (hasOutstandingQueueWrite(session)) return true
        val owner = queueReconcileOwner ?: return false
        if (owner == session.profileOwnerKey()) return true
        // Another authentication or profile owns Home now: the old requirement cannot apply.
        if (isLiveOwner(session)) queueReconcileOwner = null
        return false
    }

    private fun clearQueueReconcileFor(session: ProvisionedSession) {
        if (queueReconcileOwner == session.profileOwnerKey()) queueReconcileOwner = null
    }

    private fun isLiveOwner(session: ProvisionedSession): Boolean =
        isSessionCurrent(session) && liveAuthenticationSessionId() == session.authenticationSessionId

    private fun hasOutstandingQueueWrite(session: ProvisionedSession): Boolean =
        (queueWrites[session.profileOwnerKey()]?.outstanding ?: 0) > 0

    /**
     * Runs one queue write of [operation]'s owner. A write whose operation was superseded
     * meanwhile (navigation, a newer Home operation) is reconciled by nobody, so its owner's
     * membership becomes uncertain unless the write was definitely rejected.
     */
    private suspend fun <T> trackQueueWrite(
        operation: HomeOperation,
        write: suspend () -> ApiResult<T>,
    ): ApiResult<T> {
        val tracker = queueWrites.getOrPut(operation.session.profileOwnerKey()) { QueueWriteTracker() }
        tracker.outstanding += 1
        tracker.lastEvent = ++queueWriteSequence
        val result = try {
            write()
        } finally {
            tracker.outstanding -= 1
            tracker.lastEvent = ++queueWriteSequence
        }
        if (!operation.isCurrent()) onSupersededQueueWrite(operation.session, result)
        return result
    }

    /**
     * Records the uncertainty of a superseded queue write for its owner, only while that
     * owner's authentication is live (a replaced owner is never touched). An idle Home of
     * that owner recovers queue and Home once; nothing is replayed.
     */
    private fun onSupersededQueueWrite(session: ProvisionedSession, result: ApiResult<*>) {
        if (result is ApiResult.Failure && result.error.isDefiniteRejection()) return
        if (!isLiveOwner(session)) return
        queueReconcileOwner = session.profileOwnerKey()
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        if (!current.session.sameProfileOwner(session) || current.home.homeLoading) return
        recoverQueueAndHome(
            current = current.copy(home = current.home.copy(homeReconcile = HomeReconcileNeed.Queue)),
            requireLiveAuthentication = true,
        )
    }

    /** Snapshot of the locally-hidden interactions, used by the mapper and routing. */
    fun localHiddenSnapshot(): LocalHiddenInteractions = LocalHiddenInteractions(
        hiddenFirstChatMatchIds = locallyHiddenPendingChatMatchIds.toSet(),
        hiddenVisualMatchIds = locallyHiddenVisualMatchIds.toSet(),
    )

    /** Records a locally-hidden first chat match so it stops appearing in pending actions. */
    fun hideFirstChatLocally(matchId: String) {
        locallyHiddenPendingChatMatchIds += matchId
    }

    /** Records a locally-hidden visual review match so it stops appearing in pending actions. */
    fun hideVisualReviewLocally(matchId: String) {
        locallyHiddenVisualMatchIds += matchId
    }

    // -- Private helpers -------------------------------------------------------

    private fun buildHomeScreenModel(
        home: HomeState?,
        localMatchmakingBlockedReason: ApiError?,
    ) = homeUiMapper.toScreenModel(
        home = home,
        localHidden = localHiddenSnapshot(),
        localMatchmakingBlockedReason = localMatchmakingBlockedReason?.toHomeMatchmakingBlockedReasonUiState(),
    )

    /**
     * Installs a confirmed snapshot and routes from it. Callers check ownership first;
     * automatic engagement entry is allowed only when no reconciliation remains. [operation]
     * is null only for a silent poll, which installs onto the latest state itself and passes
     * [mayEnterEngagement] false once same-owner navigation changed during the poll.
     */
    private suspend fun publishHomeSuccess(
        operation: HomeOperation?,
        ready: RealsRootUiState.Ready,
        snapshot: HomeSnapshot,
        autoNavigateEngagements: Boolean,
        reconcile: HomeReconcileNeed = HomeReconcileNeed.None,
        error: ApiError? = null,
        mayEnterEngagement: Boolean = true,
    ) {
        routeFromHomeScreenModel(
            operation = operation,
            ready = readyWithHomeSuccess(
                ready = ready,
                snapshot = snapshot,
                reconcile = reconcile,
                error = error,
            ),
            autoNavigateEngagements = autoNavigateEngagements && reconcile == HomeReconcileNeed.None,
            mayEnterEngagement = mayEnterEngagement,
        )
    }

    /**
     * The single Home installation point: the Home, its baseline version, its remembered
     * refresh boundary and its reconciliation requirement are replaced together. Only
     * snapshots that settled and passed [belongsTo] reach it, so the owner profile status
     * it copies into the session comes from the same transaction as the Home.
     */
    private fun readyWithHomeSuccess(
        ready: RealsRootUiState.Ready,
        snapshot: HomeSnapshot,
        reconcile: HomeReconcileNeed = HomeReconcileNeed.None,
        error: ApiError? = null,
    ): RealsRootUiState.Ready {
        val home = snapshot.home
        pruneLocalHiddenInteractions(home)
        val retainedLocalBlocker = ready.home.matchmakingBlockedReason
            .takeIf { home.matchmaking.blockedReason == null && !home.matchmaking.canSearch }
        val screenModel = buildHomeScreenModel(
            home = home,
            localMatchmakingBlockedReason = retainedLocalBlocker,
        )
        val session = ready.session.withProfileStatusFrom(home)

        return ready.copy(
            session = session,
            home = ready.home.copy(
                homeState = home,
                homeStatusVersion = snapshot.statusBefore.version,
                homeRefreshBoundary = snapshot.rememberedRefreshBoundary(),
                homeReconcile = reconcile,
                screenModel = screenModel,
                homeLoading = false,
                homeError = error,
                matchmakingBlockedReason = retainedLocalBlocker,
                matchmakingSearchPhase = if (error != null && !screenModel.matchmaking.inQueue) {
                    MatchmakingSearchUiPhase.Failed
                } else {
                    searchPhaseAfterHomeLoad(
                        ready = ready,
                        screenModel = screenModel,
                    )
                },
            ),
        )
    }

    private fun searchPhaseAfterHomeLoad(
        ready: RealsRootUiState.Ready,
        screenModel: com.reals.app.ui.matchmaking.HomeScreenModel,
    ): MatchmakingSearchUiPhase {
        if (screenModel.matchmaking.inQueue) return MatchmakingSearchUiPhase.Searching
        return when (ready.home.matchmakingSearchPhase) {
            MatchmakingSearchUiPhase.ResolvingLocation,
            MatchmakingSearchUiPhase.JoiningQueue,
            MatchmakingSearchUiPhase.Searching,
            MatchmakingSearchUiPhase.Failed -> MatchmakingSearchUiPhase.Idle
            MatchmakingSearchUiPhase.Idle -> MatchmakingSearchUiPhase.Idle
        }
    }

    /**
     * Publishes [ready] (merged onto the latest Ready state by [operation]) or leaves Home
     * for an engagement. The engagement gate is independent of [autoNavigateEngagements]
     * (a pending first chat otherwise opens regardless of it): no engagement is entered
     * while [ready] still requires Home or Queue reconciliation, once the user navigated
     * elsewhere or a cancellation is pending for [operation], or when the caller passes
     * [mayEnterEngagement] false (a silent poll superseded by navigation). The engagement
     * then stays visible on Home. Profile-status routing is not gated.
     */
    private suspend fun routeFromHomeScreenModel(
        operation: HomeOperation?,
        ready: RealsRootUiState.Ready,
        autoNavigateEngagements: Boolean,
        mayEnterEngagement: Boolean = true,
    ) {
        val engagementAllowed = mayEnterEngagement &&
            ready.home.homeReconcile == HomeReconcileNeed.None &&
            operation?.canEnterEngagementAutomatically() != false
        fun stayHome() {
            if (operation != null) operation.publish(ready) else uiState.value = ready
            (uiState.value as? RealsRootUiState.Ready)?.let { installed ->
                // Every confirmed install refreshes the retained Home, so a return from a
                // screen not entered from Home never shows an older confirmed Home.
                retainHomeFrom(installed)
                syncPendingVisualReviewPhotoPrefetch(installed)
            }
        }
        val home = ready.homeState ?: run {
            stayHome()
            return
        }

        if (!home.canRemainInHomeForProfileStatus() && !ready.home.allowDraftHomeWithoutInteractions) {
            cancelPendingVisualReviewPhotoPrefetch()
            onReloadActiveSession(ready.session.user)
            return
        }

        if (!engagementAllowed) {
            stayHome()
            return
        }

        when (
            val route = homeRouter.resolve(
                screenModel = ready.home.screenModel ?: buildHomeScreenModel(
                    home = home,
                    localMatchmakingBlockedReason = ready.home.matchmakingBlockedReason,
                ),
                autoNavigate = autoNavigateEngagements,
            )
        ) {
            HomeRoute.StayHome -> stayHome()
            is HomeRoute.OpenFirstChat -> {
                cancelPendingVisualReviewPhotoPrefetch()
                retainBeforeLeaving(ready)
                onOpenFirstChat(
                    ready.session,
                    route.matchId,
                    route.chatId,
                )
            }
            is HomeRoute.OpenSecondChat -> {
                cancelPendingVisualReviewPhotoPrefetch()
                retainBeforeLeaving(ready)
                onOpenSecondChat(
                    ready.session,
                    route.connectionId,
                    route.matchId,
                    route.partnerName,
                )
            }
        }
    }

    /**
     * A confirmed read leaves Home for an engagement without publishing [ready]: retain it,
     * with the questionnaire-owned affinity state of the latest same-owner Ready.
     */
    private fun retainBeforeLeaving(ready: RealsRootUiState.Ready) {
        val latest = (uiState.value as? RealsRootUiState.Ready)?.takeIf { it.session.sameProfileOwner(ready.session) }
        retainHomeFrom(
            if (latest == null) {
                ready
            } else {
                ready.copy(
                    affinityHomeSummary = latest.affinityHomeSummary,
                    affinityQuestionnaire = latest.affinityQuestionnaire,
                )
            },
        )
    }

    private fun syncPendingVisualReviewPhotoPrefetch(ready: RealsRootUiState.Ready) {
        val getProfile = getVisualProfile
        val home = ready.home.homeState
        if (ready.home.surface != HomeSurface.Pending || home == null || getProfile == null) {
            cancelPendingVisualReviewPhotoPrefetch()
            return
        }
        val visiblePendingActions = home.pendingActions.filterNot { action ->
            action is HomePendingAction.VisualReview &&
                action.matchId in locallyHiddenVisualMatchIds
        }

        pendingVisualReviewPhotoPrefetcher.prefetchPendingVisualReviews(
            scope = scope,
            sessionScopeKey = ready.session.pendingVisualReviewPrefetchSessionScopeKey(),
            pendingActions = visiblePendingActions,
            getVisualProfile = getProfile,
        )
    }

    private fun pruneLocalHiddenInteractions(home: HomeState) {
        val actionableChatActiveIds = home.pendingActions
            .filterIsInstance<HomePendingAction.FirstChat>()
            .map { it.matchId }
            .toSet()

        val stillVisualPhaseIds = home.pendingActions
            .filterIsInstance<HomePendingAction.VisualReview>()
            .map { it.matchId }
            .toSet()

        locallyHiddenPendingChatMatchIds.retainAll(actionableChatActiveIds)
        locallyHiddenVisualMatchIds.retainAll(stillVisualPhaseIds)
    }

    private fun ApiError.isActiveInteractionLimitError(): Boolean {
        if (this !is ApiError.Backend) return false
        return when (backendErrorCode) {
            BackendErrorCode.ActiveMatchLimitReached,
            BackendErrorCode.ActiveConnectionLimitReached -> true
            else -> false
        }
    }

    private fun ApiError.isVisualAdvancementLimitError(): Boolean {
        if (this !is ApiError.Backend) return false
        return backendErrorCode == BackendErrorCode.VisualAdvancementLimitReached
    }

    private fun ApiError.isNormalMatchmakingAvailabilityError(): Boolean =
        isVisualAdvancementLimitError() || isActiveInteractionLimitError()
}

/**
 * The Home group retained for one owner across engagement screens: Home data with its
 * version and boundary (one atomic value), whether a full read was still required, the
 * local Search blocker and a complete affinity summary. Messages, errors, search phase,
 * loading flags and management, account or notification sub-states are not retained.
 */
private data class RetainedHome(
    val owner: ProfileOwnerKey,
    val homeState: HomeState,
    val statusVersion: Long?,
    val refreshBoundary: String?,
    val homeReadRequired: Boolean,
    val matchmakingBlockedReason: ApiError?,
    val affinity: AffinityHomeSummaryUiState?,
)

private fun AffinityHomeSummaryUiState.isCompleteFor(owner: ProfileOwnerKey): Boolean =
    owner.profileId != null && profileId == owner.profileId && catalog != null && !loading

/** Queue and Home samples disagreed on membership (for example, concurrent matching). */
internal val HomeQueueDisagreement = ApiError.Unexpected("Queue and Home disagree on membership.")

/**
 * The backend answered and rejected the request, so the write did not commit. Transport
 * failures, timeouts, server errors and unreadable responses leave the outcome unknown.
 * Authentication and App Check failures are rejected before the write is processed.
 */
internal fun ApiError.isDefiniteRejection(): Boolean = when (this) {
    is ApiError.Backend -> statusCode in 400..499 && statusCode != 408
    is ApiError.Auth, is ApiError.AppCheck -> true
    else -> false
}

/** A confirmed Home read resolves a failed read but never an uncertain queue write. */
private fun HomeReconcileNeed.afterConfirmedHomeRead(): HomeReconcileNeed =
    if (this == HomeReconcileNeed.Queue) HomeReconcileNeed.Queue else HomeReconcileNeed.None

/** An unconfirmed Home requires a full read; an uncertain queue write still requires the queue. */
private fun HomeReconcileNeed.afterFailedHomeRead(): HomeReconcileNeed =
    if (this == HomeReconcileNeed.Queue) HomeReconcileNeed.Queue else HomeReconcileNeed.Home

/** Where the user is among Ready destinations; Home reads never own it. */
private data class HomeNavigation(
    val surface: HomeSurface,
    val editingActiveProfile: Boolean,
    val profileManagementDestination: ProfileManagementDestination?,
    val notificationPreferencesOpen: Boolean,
    val affinityQuestionnaireOpen: Boolean,
    val profileQuestionsOpen: Boolean,
)

private fun RealsRootUiState.Ready.homeNavigation() = HomeNavigation(
    surface = home.surface,
    editingActiveProfile = editingActiveProfile,
    profileManagementDestination = profileManagementDestination,
    notificationPreferencesOpen = notificationPreferences.open,
    affinityQuestionnaireOpen = affinityQuestionnaire.open,
    profileQuestionsOpen = profileQuestions.open,
)

/**
 * Three-way merge of a Home operation result ([this]) onto the latest same-owner Ready
 * state ([theirs]), relative to the state the operation started from ([base]). Home data
 * is the operation's. Every other part keeps a change made by someone else after [base];
 * otherwise the operation's value applies (it may intentionally reset, for example, when
 * returning Home). Navigation is the user's once they navigated away. The session keeps a
 * newer profile and takes only the profile status of a newly installed snapshot.
 */
private fun RealsRootUiState.Ready.mergedOnto(
    base: RealsRootUiState.Ready,
    theirs: RealsRootUiState.Ready,
    keepTheirNavigation: Boolean,
): RealsRootUiState.Ready {
    fun <T> pick(ours: T, base: T, theirs: T): T = if (theirs == base) ours else theirs
    val navigation = if (keepTheirNavigation) theirs else this
    val installedHome = home.homeState?.takeIf { it !== theirs.home.homeState }
    val mergedSession = when {
        theirs.session == base.session -> session
        installedHome != null -> theirs.session.withProfileStatusFrom(installedHome)
        else -> theirs.session
    }
    return copy(
        session = mergedSession,
        profileOp = pick(profileOp, base.profileOp, theirs.profileOp),
        photos = pick(photos, base.photos, theirs.photos),
        home = home.copy(surface = navigation.home.surface),
        account = pick(account, base.account, theirs.account),
        notificationPreferences = pick(notificationPreferences, base.notificationPreferences, theirs.notificationPreferences),
        editingActiveProfile = navigation.editingActiveProfile,
        profileManagementDestination = navigation.profileManagementDestination,
        affinityHomeSummary = pick(affinityHomeSummary, base.affinityHomeSummary, theirs.affinityHomeSummary),
        affinityQuestionnaire = pick(affinityQuestionnaire, base.affinityQuestionnaire, theirs.affinityQuestionnaire),
        profileQuestions = pick(profileQuestions, base.profileQuestions, theirs.profileQuestions),
        ownerPreview = pick(ownerPreview, base.ownerPreview, theirs.ownerPreview),
    )
}

/** Keeps the last confirmed Home (if any) visible but unconfirmed. */
private fun RealsRootUiState.Ready.withFailedHomeRead(error: ApiError): RealsRootUiState.Ready = copy(
    home = home.copy(
        homeLoading = false,
        homeError = error,
        homeMessage = null,
        homeReconcile = if (home.homeReconcile == HomeReconcileNeed.Queue) {
            HomeReconcileNeed.Queue
        } else {
            HomeReconcileNeed.Home
        },
        matchmakingSearchPhase = MatchmakingSearchUiPhase.Failed,
    ),
)

private fun ProvisionedSession.withProfileStatusFrom(home: HomeState): ProvisionedSession {
    val status = home.profileStatus ?: return this
    val snapshot = profileSnapshot as? ProfileSnapshot.Found ?: return this
    if (snapshot.profile.status == status) return this
    return copy(
        profileSnapshot = ProfileSnapshot.Found(
            snapshot.profile.copy(status = status),
        ),
    )
}

private fun RealsRootUiState.Ready.withoutStaleHomeForKnownDraftProfile(): RealsRootUiState.Ready {
    val snapshot = session.profileSnapshot as? ProfileSnapshot.Found ?: return this
    if (snapshot.profile.status != ProfileStatus.Draft) return this
    if (home.homeState?.profileStatus != ProfileStatus.Active && home.screenModel?.matchmaking?.canSearch != true) {
        return this
    }

    return copy(
        home = home.copy(
            homeState = null,
            screenModel = null,
            matchmakingBlockedReason = null,
            matchmakingSearchPhase = MatchmakingSearchUiPhase.Idle,
        ),
    )
}

/**
 * Mirrors the Web return-from-management rule: only an ACTIVE, clean, settled Home with
 * no pending actions or next steps (their partner names are unversioned), whose profile
 * status agrees with the session, and with no profile or photo write in flight or failed
 * (a failure may be an uncertain write) can skip the full read. Profile and match-filter
 * updates do not bump the Home version; activation and photo demotion do.
 */
private fun RealsRootUiState.Ready.canReuseRetainedHomeAfterProfileManagement(): Boolean {
    val home = home.homeState ?: return false
    val sessionStatus = (session.profileSnapshot as? ProfileSnapshot.Found)?.profile?.status
    return this.home.homeStatusVersion != null &&
        this.home.screenModel != null &&
        this.home.homeError == null &&
        this.home.homeReconcile == HomeReconcileNeed.None &&
        home.profileStatus == ProfileStatus.Active &&
        sessionStatus == ProfileStatus.Active &&
        !home.matchmaking.inQueue &&
        home.pendingActions.isEmpty() &&
        home.nextSteps.isEmpty() &&
        !profileOp.updatingProfile &&
        !profileOp.updatingMatchFilters &&
        !profileOp.activatingProfile &&
        profileOp.profileUpdateError == null &&
        profileOp.matchFiltersError == null &&
        profileOp.profileActivationError == null &&
        !photos.addingPhoto &&
        !photos.reorderingPhotos &&
        photos.photoActionError == null &&
        photos.photoReorderError == null
}

/** No other Home installation, owner change or navigation happened during the return read. */
private fun RealsRootUiState.Ready.isUnchangedHomeReturnOf(started: RealsRootUiState.Ready): Boolean =
    session.user.id == started.session.user.id &&
        editingActiveProfile &&
        home.homeLoading &&
        home.homeState === started.home.homeState &&
        home.homeStatusVersion == started.home.homeStatusVersion &&
        home.homeRefreshBoundary == started.home.homeRefreshBoundary

/** The retained Home is still current: same version, clean, and before every known boundary. */
private fun HomeStatus.confirmsRetainedHome(home: HomeUiState): Boolean =
    version == home.homeStatusVersion &&
        !dirty &&
        !isHomeWakeUpDue() &&
        !reachesBoundary(home.homeRefreshBoundary)

/** A foreground Home load or queue mutation owns Home state; silent polling must not race it. */
private fun HomeUiState.hasForegroundHomeWork(): Boolean =
    homeLoading ||
        matchmakingSearchPhase == MatchmakingSearchUiPhase.ResolvingLocation ||
        matchmakingSearchPhase == MatchmakingSearchUiPhase.JoiningQueue

/**
 * A silent result may replace Home only for the same owner, while no foreground work
 * started, and when no other Home was installed after the poll sampled [sampled].
 */
private fun RealsRootUiState.Ready.canInstallSilentHomeFrom(sampled: RealsRootUiState.Ready): Boolean =
    session.sameProfileOwner(sampled.session) &&
        !home.hasForegroundHomeWork() &&
        home.homeState === sampled.home.homeState &&
        home.homeStatusVersion == sampled.home.homeStatusVersion

internal fun HomeStatus.isHomeWakeUpDue(): Boolean {
    val nextRefreshAtInstant = backendInstantOrNull(nextRefreshAt) ?: return false
    val serverTimeInstant = backendInstantOrNull(serverTime) ?: return false
    return !serverTimeInstant.isBefore(nextRefreshAtInstant)
}

private fun ProvisionedSession.pendingVisualReviewPrefetchSessionScopeKey(): String {
    val profileId = (profileSnapshot as? ProfileSnapshot.Found)?.profile?.id.orEmpty()
    return "${user.id}:$profileId"
}
