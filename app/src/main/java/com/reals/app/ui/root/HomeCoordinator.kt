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
import com.reals.app.domain.model.ProvisionedSession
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
     * Ownership of one foreground Home operation. It may publish only while it is the newest
     * operation, and only to the same authenticated owner (session generation, user and
     * profile). When the root state is not a Ready Home, it may publish only if nothing has
     * replaced the state it last published or observed (navigation, sign-out, legal gate).
     */
    private inner class HomeOperation(
        val generation: Long,
        val session: ProvisionedSession,
        var expectedState: RealsRootUiState,
    ) {
        fun isCurrent(): Boolean {
            if (generation != homeGeneration) return false
            return when (val current = uiState.value) {
                is RealsRootUiState.Ready -> current.session.sameProfileOwner(session)
                else -> current === expectedState
            }
        }

        fun publish(state: RealsRootUiState) {
            uiState.value = state
            expectedState = state
        }
    }

    private inner class QueueAdmission(val operation: HomeOperation) {
        var cancelRequested = false
        var cancelHandled = false
    }

    private fun beginHomeOperation(session: ProvisionedSession): HomeOperation {
        homeGeneration += 1
        return HomeOperation(homeGeneration, session, uiState.value)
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
                    home = current.home.copy(
                        homeLoading = true,
                        homeError = null,
                        homeMessage = null,
                    ),
                ),
                autoNavigateEngagements = current.home.screenModel?.matchmaking?.inQueue == true,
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
     * owner change or other Home installation in flight discards them. Failures are silent
     * and install nothing.
     */
    fun pollHomeStateSilently() {
        val start = uiState.value as? RealsRootUiState.Ready ?: return
        if (silentHomePollJob?.isActive == true) return
        if (start.home.hasForegroundHomeWork()) return
        val generation = homeGeneration

        silentHomePollJob = scope.launch {
            val status = (dependencies.getHomeStatus() as? ApiResult.Success)?.value ?: return@launch
            val latest = uiState.value as? RealsRootUiState.Ready ?: return@launch
            if (generation != homeGeneration) return@launch
            if (!latest.session.sameProfileOwner(start.session)) return@launch
            if (latest.home.hasForegroundHomeWork()) return@launch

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

            val snapshot = (readSettledHomeSnapshot(start.session) { dependencies.getHomeSnapshot() }
                as? ApiResult.Success)?.value ?: return@launch
            val current = uiState.value as? RealsRootUiState.Ready ?: return@launch
            if (generation != homeGeneration) return@launch
            if (!current.canInstallSilentHomeFrom(latest)) return@launch
            // A confirmed read resolves a failed Home read, but never an uncertain queue write.
            val reconcile = if (current.home.homeReconcile == HomeReconcileNeed.Queue) {
                HomeReconcileNeed.Queue
            } else {
                HomeReconcileNeed.None
            }
            publishHomeSuccess(
                ready = current,
                snapshot = snapshot,
                autoNavigateEngagements = current.home.screenModel?.matchmaking?.inQueue == true,
                reconcile = reconcile,
            )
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
            val result = dependencies.enqueueMatchmaking(location)
            if (!operation.isCurrent()) return

            if (attempt.cancelRequested) {
                attempt.cancelHandled = true
                if (result is ApiResult.Failure && result.error.isDefiniteRejection()) {
                    loadHomeForReady(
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
                is ApiResult.Success -> loadHomeForReady(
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
                        loadHomeForReady(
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
     * A cancellation requested while the admission outcome was being reconciled. It leaves
     * the queue only if the reconciled Home still shows membership or an unknown outcome,
     * and never after the reconciliation routed to an engagement or was superseded.
     */
    private fun applyLateCancellation(attempt: QueueAdmission) {
        if (!attempt.cancelRequested || attempt.cancelHandled) return
        attempt.cancelHandled = true
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        if (!current.session.sameProfileOwner(attempt.operation.session)) return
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
        val result = dependencies.leaveQueue()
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
    private fun recoverQueueAndHome(current: RealsRootUiState.Ready) {
        val operation = beginHomeOperation(current.session)
        scope.launch {
            val loading = current.copy(
                home = current.home.copy(homeLoading = true, homeError = null, homeMessage = null),
            )
            operation.publish(loading)
            reconcileQueueAndHome(
                operation = operation,
                base = loading,
                error = null,
                intendedInQueue = null,
                uncertainWrite = false,
            )
        }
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
    ) {
        val snapshotResult = readSettledHomeSnapshot(operation.session) { dependencies.getHomeSnapshot() }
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
        if (!agreed) {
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
        publishHomeSuccess(
            ready = base,
            snapshot = snapshot!!,
            autoNavigateEngagements = false,
            reconcile = if (uncertainWrite && !reachedIntent) HomeReconcileNeed.Queue else HomeReconcileNeed.None,
            error = error.takeUnless { reachedIntent },
        )
    }

    fun dismissSecondChatFromHome(connectionId: String) {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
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
                is ApiResult.Success -> loadHomeForReady(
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
     * The read is a new [HomeOperation]: a newer foreground operation, navigation or owner
     * change discards its success, failure and routing. A failure keeps the last confirmed
     * Home with reconciliation required.
     */
    suspend fun loadHomeForReady(
        ready: RealsRootUiState.Ready,
        publishLoadingState: Boolean = true,
        autoNavigateEngagements: Boolean = false,
        preloadedHome: HomeSnapshot? = null,
        allowDraftHomeWithoutInteractions: Boolean = false,
    ) {
        val allowDraftHome = allowDraftHomeWithoutInteractions || ready.home.allowDraftHomeWithoutInteractions
        val readyForHome = ready.copy(
            home = ready.home.copy(
                allowDraftHomeWithoutInteractions = allowDraftHome,
            ),
        )
        val operation = beginHomeOperation(ready.session)
        if (preloadedHome != null && preloadedHome.belongsTo(ready.session)) {
            publishHomeSuccess(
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
                        homeError = null,
                    ),
                ),
            )
        }

        val homeResult = if (preloadedHome != null) {
            ApiResult.Failure(HomeSnapshotOwnerMismatch)
        } else {
            readSettledHomeSnapshot(ready.session) { dependencies.getHomeSnapshot() }
        }
        if (!operation.isCurrent()) return
        when (homeResult) {
            is ApiResult.Success -> {
                publishHomeSuccess(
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
     * [HomeStatus.confirmsRetainedHome]); otherwise the full snapshot is read.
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
                if (
                    status != null &&
                    latest != null &&
                    latest.isUnchangedHomeReturnOf(loading) &&
                    status.confirmsRetainedHome(latest.home)
                ) {
                    routeFromHomeScreenModel(
                        ready = latest.copy(
                            editingActiveProfile = false,
                            profileManagementDestination = null,
                            home = latest.home.copy(homeLoading = false),
                        ),
                        autoNavigateEngagements = false,
                    )
                    return@launch
                }
            }

            val homeResult = readSettledHomeSnapshot(current.session) { dependencies.getHomeSnapshot() }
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
                            ready = refreshed,
                            autoNavigateEngagements = false,
                        )
                    } else {
                        uiState.value = refreshed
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

        val enqueueResult = dependencies.enqueueMatchmaking(location)
        if (!operation.isCurrent()) return
        when (enqueueResult) {
            is ApiResult.Success -> loadHomeForReady(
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

                loadHomeForReady(
                    ready = readyForRefresh,
                    publishLoadingState = false,
                    autoNavigateEngagements = false,
                )
            }
        }
    }

    /**
     * Convenience for non-home features (chat, scheduling, visual review...) to
     * come back to home after they finish. Loads the home with a status message.
     */
    suspend fun returnHome(
        session: ProvisionedSession,
        message: String? = null,
        surface: HomeSurface = HomeSurface.Overview,
    ) {
        loadHomeForReady(
            ready = RealsRootUiState.Ready(
                session = session,
                home = HomeUiState(
                    surface = surface,
                    homeLoading = true,
                    homeMessage = message,
                ),
            ),
            publishLoadingState = true,
            autoNavigateEngagements = false,
            allowDraftHomeWithoutInteractions = true,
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
     * automatic engagement entry is allowed only when no reconciliation remains.
     */
    private suspend fun publishHomeSuccess(
        ready: RealsRootUiState.Ready,
        snapshot: HomeSnapshot,
        autoNavigateEngagements: Boolean,
        reconcile: HomeReconcileNeed = HomeReconcileNeed.None,
        error: ApiError? = null,
    ) {
        routeFromHomeScreenModel(
            ready = readyWithHomeSuccess(
                ready = ready,
                snapshot = snapshot,
                reconcile = reconcile,
                error = error,
            ),
            autoNavigateEngagements = autoNavigateEngagements && reconcile == HomeReconcileNeed.None,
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

    private suspend fun routeFromHomeScreenModel(
        ready: RealsRootUiState.Ready,
        autoNavigateEngagements: Boolean,
    ) {
        val home = ready.homeState ?: run {
            uiState.value = ready
            syncPendingVisualReviewPhotoPrefetch(ready)
            return
        }

        if (!home.canRemainInHomeForProfileStatus() && !ready.home.allowDraftHomeWithoutInteractions) {
            cancelPendingVisualReviewPhotoPrefetch()
            onReloadActiveSession(ready.session.user)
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
            HomeRoute.StayHome -> {
                uiState.value = ready
                syncPendingVisualReviewPhotoPrefetch(ready)
            }
            is HomeRoute.OpenFirstChat -> {
                cancelPendingVisualReviewPhotoPrefetch()
                onOpenFirstChat(
                    ready.session,
                    route.matchId,
                    route.chatId,
                )
            }
            is HomeRoute.OpenSecondChat -> {
                cancelPendingVisualReviewPhotoPrefetch()
                onOpenSecondChat(
                    ready.session,
                    route.connectionId,
                    route.matchId,
                    route.partnerName,
                )
            }
        }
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
