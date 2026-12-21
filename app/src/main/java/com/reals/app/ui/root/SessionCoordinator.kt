package com.reals.app.ui.root

import com.reals.app.core.network.ApiError
import com.reals.app.core.network.ApiResult
import com.reals.app.core.network.BackendErrorCode
import com.reals.app.core.network.backendErrorCode
import com.reals.app.core.network.isAccountBanned
import com.reals.app.core.network.isAccountDeleted
import com.reals.app.core.network.isAccountDeletionFinalized
import com.reals.app.core.network.isTerminalAuthFailure
import com.reals.app.data.repository.AuthOperationResult
import com.reals.app.data.repository.ChangePasswordResult
import com.reals.app.data.repository.FirebaseAuthRepository
import com.reals.app.data.repository.PasswordResetResult
import com.reals.app.data.repository.isLocallyValidEmail
import com.reals.app.di.AccountFeatureDependencies
import com.reals.app.di.SessionFeatureDependencies
import com.reals.app.domain.model.BackendUser
import com.reals.app.domain.model.BackendUserStatus
import com.reals.app.domain.model.LegalBootstrap
import com.reals.app.domain.model.PermanentBanAppealState
import com.reals.app.domain.model.PermanentBanAppealStatus
import com.reals.app.domain.model.ProfileSnapshot
import com.reals.app.domain.model.ProvisionedSession
import com.reals.app.domain.model.SessionBootstrap
import com.reals.app.domain.model.sameProfileOwner
import com.reals.app.domain.usecase.AuthenticationSessionChanged
import com.reals.app.domain.usecase.ProfileOwnerMismatch
import com.reals.app.ui.auth.GoogleCredentialResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Owns the root session and account bootstrap flow.
 *
 * The coordinator writes session/account loading states directly into the shared
 * root UI state, then delegates active provisioned sessions back to the root
 * ViewModel so existing Home/Profile routing remains unchanged.
 */
internal class SessionCoordinator(
    private val uiState: MutableStateFlow<RealsRootUiState>,
    private val dependencies: SessionFeatureDependencies,
    private val accountDependencies: AccountFeatureDependencies,
    private val scope: CoroutineScope,
    private val onActiveSessionLoaded: suspend (ProvisionedSession, LegalBootstrap?) -> Unit,
    private val onReactivatedSessionLoaded: suspend (ProvisionedSession) -> Unit,
) {
    private val authRepository = dependencies.authRepository
    private val provisionAndLoadProfile = dependencies.provisionAndLoadProfile
    private val getMeUseCase = dependencies.getMe
    private val getBootstrapUseCase = dependencies.getBootstrap
    private val getPermanentBanAppealUseCase = dependencies.getPermanentBanAppeal
    private val submitPermanentBanAppealUseCase = dependencies.submitPermanentBanAppeal
    private val pushTokenRegistrationService = dependencies.pushTokenRegistrationService
    private val localFirebaseEmailVerificationCoordinator =
        dependencies.localFirebaseEmailVerificationCoordinator
    private val requestPasswordResetUseCase = dependencies.requestPasswordReset
    private val clearLocalSessionUseCase = dependencies.clearLocalSession
    private val reactivateAccountUseCase = accountDependencies.reactivateAccount
    private val deleteAccountUseCase = accountDependencies.deleteAccount
    private val finalizeAccountDeletionUseCase = accountDependencies.finalizeAccountDeletion
    private var refreshSessionJob: Job? = null
    private var appealJob: Job? = null
    private var appealRequestSequence = 0L
    private var googleAttemptSequence = 0L
    private var passwordResetAttemptSequence = 0L

    fun refreshSession() {
        if (!authRepository.isConfigured()) {
            uiState.value =
                RealsRootUiState.MissingFirebase(FirebaseAuthRepository.firebaseMissingMessage)
            return
        }
        if (!authRepository.hasSignedInUser()) {
            uiState.value = RealsRootUiState.Login()
            return
        }
        if (refreshSessionJob?.isActive == true) return
        refreshSessionJob = loadBackendSession()
    }

    fun signIn(
        email: String,
        password: String,
        rememberCredentials: Boolean = false,
        onAuthenticationSucceeded: suspend (rememberCredentials: Boolean) -> Unit = {},
    ) {
        authenticate(
            email = email,
            password = password,
            rememberCredentials = rememberCredentials,
            onAuthenticationSucceeded = onAuthenticationSucceeded,
        ) { cleanEmail, cleanPassword ->
            authRepository.signIn(cleanEmail, cleanPassword)
        }
    }

    fun signUp(
        email: String,
        password: String,
        rememberCredentials: Boolean = false,
        onAuthenticationSucceeded: suspend (rememberCredentials: Boolean) -> Unit = {},
    ) {
        val cleanEmail = email.trim()
        val loginState = uiState.value as? RealsRootUiState.Login ?: return
        if (loginState.authBusy()) return
        if (cleanEmail.isBlank() || password.isBlank()) {
            uiState.value = loginState.copy(
                loading = false,
                googleLoading = false,
                googleAttemptId = null,
                error = "Email y password son requeridos.",
                errorOwner = LoginErrorOwner.SignUp,
                passwordResetMessage = null,
            )
            return
        }
        scope.launch {
            uiState.value = loginState.copy(
                loading = true,
                googleLoading = false,
                googleAttemptId = null,
                error = null,
                errorOwner = null,
                passwordResetMessage = null,
            )
            when (val result = authRepository.signUp(cleanEmail, password)) {
                AuthOperationResult.Success -> {
                    if (!dependencies.localFirebaseEmailAutoVerificationEnabled) {
                        authRepository.sendEmailVerificationEmail()
                    }
                    notifyAuthenticationSucceededBestEffort(
                        rememberCredentials = rememberCredentials,
                        onAuthenticationSucceeded = onAuthenticationSucceeded,
                    )
                    loadBackendSession().join()
                }

                is AuthOperationResult.Failure -> uiState.value =
                    loginState.copy(
                        loading = false,
                        googleLoading = false,
                        googleAttemptId = null,
                        error = result.message,
                        errorOwner = LoginErrorOwner.SignUp,
                        passwordResetMessage = null,
                    )
            }
        }
    }

    fun requestPasswordReset(email: String) {
        val current = uiState.value as? RealsRootUiState.Login ?: return
        if (current.authBusy()) return
        val nowMillis = System.currentTimeMillis()
        if (current.passwordResetAvailableAtMillis.isInFuture(nowMillis)) return

        val cleanEmail = email.trim()
        if (!isLocallyValidEmail(cleanEmail)) {
            uiState.value = current.copy(
                error = invalidPasswordResetEmailMessage,
                errorOwner = LoginErrorOwner.SignIn,
                passwordResetLoading = false,
                passwordResetMessage = null,
            )
            return
        }

        val attemptId = ++passwordResetAttemptSequence
        uiState.value = current.copy(
            error = null,
            errorOwner = null,
            passwordResetLoading = true,
            passwordResetAttemptId = attemptId,
            passwordResetMessage = null,
            passwordResetAvailableAtMillis = nowMillis + PASSWORD_RESET_COOLDOWN_MILLIS,
        )
        scope.launch {
            when (requestPasswordResetUseCase(cleanEmail)) {
                PasswordResetResult.SentOrHandledGenerically ->
                    uiState.value.passwordResetStateFor(attemptId)?.let { latest ->
                        uiState.value = latest.copy(
                            passwordResetLoading = false,
                            passwordResetAttemptId = null,
                            passwordResetMessage = genericPasswordResetMessage,
                        )
                    }

                PasswordResetResult.RateLimited ->
                    uiState.value.passwordResetStateFor(attemptId)?.let { latest ->
                        uiState.value = latest.copy(
                            passwordResetLoading = false,
                            passwordResetAttemptId = null,
                            passwordResetMessage = "Todavía no podemos procesar otra solicitud de recuperación. Intentá nuevamente más tarde.",
                        )
                    }

                PasswordResetResult.InvalidEmailFormat ->
                    uiState.value.passwordResetStateFor(attemptId)?.let { latest ->
                        uiState.value = latest.copy(
                            error = invalidPasswordResetEmailMessage,
                            errorOwner = LoginErrorOwner.SignIn,
                            passwordResetLoading = false,
                            passwordResetAttemptId = null,
                            passwordResetMessage = null,
                        )
                    }

                PasswordResetResult.SilentFailure -> uiState.value.passwordResetStateFor(attemptId)?.let { latest ->
                    uiState.value = latest.copy(
                        passwordResetLoading = false,
                        passwordResetAttemptId = null,
                        passwordResetMessage = null,
                    )
                }
            }
        }
    }

    fun signOut() {
        scope.launch {
            clearLocalSessionAndShowLogin()
        }
    }

    fun invalidateTerminalSession() {
        scope.launch {
            clearLocalSessionAndShowLogin(
                error = "Tu sesión terminó. Volvé a iniciar sesión.",
            )
        }
    }

    fun invalidateAccountBannedSession(error: ApiError) {
        scope.launch {
            handleAccountBannedError(error)
        }
    }

    fun retryAccountSuspension() {
        val current = uiState.value as? RealsRootUiState.AccountSuspended ?: return
        if (current.retrying || current.suspension !is AccountSuspension.Temporary) return
        if (refreshSessionJob?.isActive == true) return
        refreshSessionJob = scope.launch {
            uiState.value = current.copy(retrying = true, retryError = null)
            loadBackendSessionFromCurrentAuth(
                showLoadingState = false,
                onFailure = { error ->
                    uiState.value = error.accountSuspendedState()
                        ?: current.copy(retrying = false, retryError = error)
                },
                clearAssociationConflict = false,
            )
        }
    }

    fun refreshPermanentBanAppeal() {
        val current = uiState.value as? RealsRootUiState.PermanentBanAppeal ?: return
        if (current.loading || current.submitting) return
        if (appealJob?.isActive == true) return
        appealJob = scope.launch {
            loadPermanentBanAppealFromBackend(current.copy(loading = true, error = null, normalBootstrapError = null))
        }
    }

    fun retryApprovedAppealBootstrap() {
        val current = uiState.value as? RealsRootUiState.PermanentBanAppeal ?: return
        if (current.loading || current.submitting) return
        if (current.appeal?.isApprovedInactive() != true) return
        if (refreshSessionJob?.isActive == true) return
        refreshSessionJob = scope.launch {
            uiState.value = current.copy(loading = true, error = null, normalBootstrapError = null)
            bootstrapAfterApprovedAppeal(current.appeal)
        }
    }

    fun submitPermanentBanAppeal(statement: String) {
        val current = uiState.value as? RealsRootUiState.PermanentBanAppeal ?: return
        val appeal = current.appeal ?: return
        if (current.loading || current.submitting || appealJob?.isActive == true) return
        if (appeal.status != PermanentBanAppealStatus.Available || !appeal.banActive) return
        val trimmedStatement = statement.trim()
        if (trimmedStatement.isBlank() || trimmedStatement.length > PERMANENT_BAN_APPEAL_MAX_LENGTH) return

        val requestId = ++appealRequestSequence
        appealJob = scope.launch {
            val pending = current.copy(
                submitting = true,
                error = null,
                normalBootstrapError = null,
                requestId = requestId,
            )
            uiState.value = pending
            when (val result = submitPermanentBanAppealUseCase(trimmedStatement)) {
                is ApiResult.Success -> reconcilePermanentBanAppealAfterSubmit(requestId)
                is ApiResult.Failure -> {
                    val backend = result.error as? ApiError.Backend
                    when {
                        result.error.isAccountTemporarilyBanned() -> handleAccountBannedError(result.error)
                        backend?.backendErrorCode == BackendErrorCode.PenaltyAppealAlreadySubmitted -> {
                            reconcilePermanentBanAppealAfterSubmit(requestId)
                        }
                        else -> {
                            uiState.value.permanentBanAppealStateFor(requestId)?.let { latest ->
                                uiState.value = latest.copy(submitting = false, error = result.error)
                            }
                        }
                    }
                }
            }
        }
    }

    fun beginGoogleSignIn(): Long? {
        val current = uiState.value as? RealsRootUiState.Login ?: return null
        if (current.authBusy()) return null
        val attemptId = ++googleAttemptSequence
        uiState.value = current.copy(
            googleLoading = true,
            googleAttemptId = attemptId,
            error = null,
            errorOwner = null,
            passwordResetMessage = null,
        )
        return attemptId
    }

    fun completeGoogleSignIn(attemptId: Long, result: GoogleCredentialResult) {
        val current = uiState.value.googleLoginStateFor(attemptId) ?: return
        when (result) {
            GoogleCredentialResult.Cancelled -> uiState.value = current.copy(
                googleLoading = false,
                googleAttemptId = null,
            )

            GoogleCredentialResult.NotConfigured -> uiState.value = current.copy(
                googleLoading = false,
                googleAttemptId = null,
                error = "Google Sign-In no está configurado para este entorno.",
                errorOwner = LoginErrorOwner.Shared,
            )

            GoogleCredentialResult.Failure -> uiState.value = current.copy(
                googleLoading = false,
                googleAttemptId = null,
                error = "No pudimos iniciar sesión con Google. Intentá nuevamente.",
                errorOwner = LoginErrorOwner.Shared,
            )

            is GoogleCredentialResult.Success -> signInWithGoogleIdToken(attemptId, result.idToken)
        }
    }

    fun deleteAccount() {
        when (val current = uiState.value) {
            is RealsRootUiState.Ready -> deleteAccountFromReady(current)
            is RealsRootUiState.LegalRequirements -> deleteAccountFromLegal(current)
            else -> return
        }
    }

    private fun deleteAccountFromReady(current: RealsRootUiState.Ready) {
        if (current.changingPassword) return

        scope.launch {
            uiState.value = current.copy(
                account = current.account.copy(
                    deletingAccount = true,
                    accountDeleteError = null,
                    changePasswordError = null,
                    changePasswordMessage = null,
                ),
            )

            when (val result = deleteAccountUseCase()) {
                is ApiResult.Success -> {
                    clearLocalSessionUseCase()
                    uiState.value = RealsRootUiState.AccountDeletionScheduled(
                        deletionFinalizesAt = result.value.deletionFinalizesAt,
                    )
                }

                is ApiResult.Failure -> updateLatestAccount(current) { account ->
                    account.copy(
                        deletingAccount = false,
                        accountDeleteError = result.error,
                    )
                }
            }
        }
    }

    private fun deleteAccountFromLegal(current: RealsRootUiState.LegalRequirements) {
        if (current.loading || current.deletingAccount || current.submittingDocumentType != null) return

        scope.launch {
            uiState.value = current.copy(
                deletingAccount = true,
                accountDeleteError = null,
            )

            when (val result = deleteAccountUseCase()) {
                is ApiResult.Success -> {
                    clearLocalSessionUseCase()
                    uiState.value = RealsRootUiState.AccountDeletionScheduled(
                        deletionFinalizesAt = result.value.deletionFinalizesAt,
                    )
                }

                is ApiResult.Failure -> {
                    uiState.value = current.copy(
                        deletingAccount = false,
                        accountDeleteError = result.error,
                    )
                }
            }
        }
    }

    /**
     * Opening the password dialog starts a new attempt: the previous attempt's error and its
     * success notice are retired (Web clears them the same way). Ignored while a change runs.
     */
    fun clearChangePasswordFeedback() {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        if (current.changingPassword) return
        if (current.account.changePasswordError == null && current.account.changePasswordMessage == null) return
        uiState.value = current.copy(
            account = current.account.copy(changePasswordError = null, changePasswordMessage = null),
        )
    }

    fun changePassword(
        currentPassword: String,
        newPassword: String,
    ) {
        val current = uiState.value as? RealsRootUiState.Ready ?: return
        if (current.changingPassword || current.deletingAccount) return
        if (!current.session.user.passwordManagementAllowed) {
            uiState.value = current.copy(
                account = current.account.copy(
                    changePasswordError = "El cambio de contraseña no está disponible para este método de inicio de sesión.",
                    changePasswordMessage = null,
                ),
            )
            return
        }

        scope.launch {
            val pending = current.copy(
                account = current.account.copy(
                    changingPassword = true,
                    changePasswordError = null,
                    changePasswordMessage = null,
                    accountDeleteError = null,
                ),
            )
            uiState.value = pending

            val result = authRepository.changePassword(
                currentPassword = currentPassword,
                newPassword = newPassword,
            )
            if (result == ChangePasswordResult.NotSignedIn) {
                clearLocalSessionAndShowLogin(
                    error = "Tu sesión terminó. Volvé a iniciar sesión.",
                )
                return@launch
            }
            updateLatestAccount(pending) { account ->
                account.copy(
                    changingPassword = false,
                    changePasswordMessage = if (result == ChangePasswordResult.Success) {
                        "Contraseña actualizada."
                    } else {
                        null
                    },
                    changePasswordError = result.toChangePasswordMessageOrNull(),
                )
            }
        }
    }

    fun reactivateAccount() {
        val current = uiState.value as? RealsRootUiState.AccountDeletionPending ?: return
        if (current.reactivating || current.finalizingDeletion || current.isDeletionFinalized()) return

        scope.launch {
            val generation = authRepository.authenticationSessionId()
            uiState.value = current.copy(reactivating = true, error = null)
            val result = reactivateAccountUseCase()
            if (!isCurrentAuthentication(generation)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    val session = loadProvisionedSessionForActiveUser(
                        user = result.value,
                        generation = generation,
                    ) ?: return@launch
                    finalizeActiveSession(
                        session = session,
                        onLoaded = onReactivatedSessionLoaded,
                        generation = generation,
                    )
                }

                is ApiResult.Failure -> uiState.value = current.copy(
                    reactivating = false,
                    error = result.error,
                )
            }
        }
    }

    fun finalizeAccountDeletion() {
        val current = uiState.value as? RealsRootUiState.AccountDeletionPending ?: return
        if (current.reactivating || current.finalizingDeletion || current.isDeletionFinalized()) return

        scope.launch {
            // Like reactivation, the result belongs to the authentication session that sent it:
            // it never signs out or restores recovery over a session that replaced it.
            val generation = authRepository.authenticationSessionId()
            uiState.value = current.copy(finalizingDeletion = true, error = null)
            val result = finalizeAccountDeletionUseCase()
            if (!isCurrentAuthentication(generation)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    clearLocalSessionAndShowLogin()
                }

                is ApiResult.Failure -> uiState.value = current.copy(
                    finalizingDeletion = false,
                    error = result.error,
                )
            }
        }
    }

    fun loadBackendSession(): Job {
        return scope.launch {
            loadBackendSessionFromCurrentAuth(
                showLoadingState = true,
                onFailure = ::handleSessionLoadFailure,
                clearAssociationConflict = true,
            )
        }
    }

    private suspend fun loadBackendSessionFromCurrentAuth(
        showLoadingState: Boolean,
        onFailure: suspend (ApiError) -> Unit,
        clearAssociationConflict: Boolean,
    ) {
        // The whole load belongs to the authentication session current now. Every result,
        // route and side effect below is dropped once another session replaced it, without
        // modifying or signing out the newer one.
        val generation = authRepository.authenticationSessionId()
        val currentFailure: suspend (ApiError) -> Unit = { error ->
            if (isCurrentAuthentication(generation)) onFailure(error)
        }
        val retained = uiState.value as? RealsRootUiState.Ready
        val renewingProfile = retained?.hasOpenProfileSurface() == true &&
            retained.session.authenticationSessionId == generation
        if (showLoadingState && !renewingProfile) {
            uiState.value = RealsRootUiState.LoadingSession(authRepository.currentUserEmail())
        }
        val bootstrapResult = getBootstrapUseCase()
        if (!isCurrentAuthentication(generation)) return
        when (bootstrapResult) {
            is ApiResult.Success -> {
                val bootstrap = bootstrapResult.value
                when (bootstrap.account.status) {
                    BackendUserStatus.Active -> loadBackendSessionForActiveUser(
                        user = bootstrap.account,
                        onFailure = currentFailure,
                        bootstrap = bootstrap,
                        generation = generation,
                    )

                    BackendUserStatus.Deleted -> uiState.value =
                        RealsRootUiState.AccountDeletionPending(
                            user = bootstrap.account,
                        )

                    is BackendUserStatus.Unknown -> currentFailure(
                        ApiError.Unexpected("No pudimos leer el estado de tu cuenta.")
                    )
                }
            }

            is ApiResult.Failure -> {
                val backend = bootstrapResult.error as? ApiError.Backend
                if (backend.shouldProvisionAfterGetMeFailure()) {
                    provisionAndLoadBackendSession(currentFailure, clearAssociationConflict, generation)
                } else {
                    currentFailure(bootstrapResult.error)
                }
            }
        }
    }

    /**
     * Applies an account-operation result to the latest Ready of the same owner, so Home or
     * profile updates installed while the operation was suspended are kept and a replaced or
     * signed-out session is never resurrected.
     */
    private fun updateLatestAccount(
        started: RealsRootUiState.Ready,
        update: (AccountUiState) -> AccountUiState,
    ) {
        val latest = uiState.value as? RealsRootUiState.Ready ?: return
        if (!latest.session.sameProfileOwner(started.session)) return
        uiState.value = latest.copy(account = update(latest.account))
    }

    private fun isCurrentAuthentication(generation: String): Boolean =
        authRepository.authenticationSessionId() == generation

    /** The live authentication session id; a new login or sign-out replaces it. */
    fun liveAuthenticationSessionId(): String = authRepository.authenticationSessionId()

    /**
     * Authentication generation of each session handed to a load callback. The callback
     * may suspend (legal gate) before installing; [isLoadedSessionCurrent] lets it drop
     * the install if another authentication session replaced the one that loaded it.
     */
    private val loadedSessionGenerations = java.util.WeakHashMap<ProvisionedSession, String>()

    fun isLoadedSessionCurrent(session: ProvisionedSession): Boolean {
        val generation = synchronized(loadedSessionGenerations) { loadedSessionGenerations[session] }
            ?: return true
        return isCurrentAuthentication(generation)
    }

    /**
     * [bootstrap] is the same-owner `GET /api/me/bootstrap` response that produced
     * [user]. It lets the load skip the owner profile read when no profile exists
     * and hands its legal sample to the first legal gate evaluation only.
     */
    suspend fun loadBackendSessionForActiveUser(
        user: BackendUser,
        onFailure: suspend (ApiError) -> Unit = ::handleSessionLoadFailure,
        bootstrap: SessionBootstrap? = null,
        generation: String = authRepository.authenticationSessionId(),
    ) {
        val bootstrapProfile = bootstrap?.profile
        if (bootstrapProfile != null && bootstrapProfile.userId != user.id) {
            onFailure(ProfileOwnerMismatch)
            return
        }
        val session = loadProvisionedSessionForActiveUser(
            user = user,
            onFailure = onFailure,
            knownMissingProfile = bootstrap != null && bootstrapProfile == null,
            generation = generation,
        ) ?: return
        // The full owner read is fresher than the bootstrap summary: a status change or a
        // deletion in between is a legitimate transition, a different profile is not.
        val fullProfile = (session.profileSnapshot as? ProfileSnapshot.Found)?.profile
        if (bootstrapProfile != null && fullProfile != null && fullProfile.id != bootstrapProfile.id) {
            onFailure(ProfileOwnerMismatch)
            return
        }
        finalizeActiveSession(
            session = session,
            onLoaded = { loaded -> onActiveSessionLoaded(loaded, bootstrap?.legal) },
            onFailure = onFailure,
            generation = generation,
        )
    }

    suspend fun showAccountDeletionPendingFromBackend() {
        val generation = authRepository.authenticationSessionId()
        val userResult = getMeUseCase()
        if (!isCurrentAuthentication(generation)) return
        when (userResult) {
            is ApiResult.Success -> when (userResult.value.status) {
                BackendUserStatus.Deleted -> uiState.value =
                    RealsRootUiState.AccountDeletionPending(userResult.value)

                BackendUserStatus.Active -> loadBackendSessionForActiveUser(
                    user = userResult.value,
                    generation = generation,
                )
                is BackendUserStatus.Unknown -> uiState.value = RealsRootUiState.Failure(
                    ApiError.Unexpected("No pudimos leer el estado de tu cuenta.")
                )
            }

            is ApiResult.Failure -> {
                if (userResult.error.isAccountBanned()) {
                    handleAccountBannedError(userResult.error)
                } else if (userResult.error.isTerminalAuthFailure()) {
                    invalidateTerminalSession()
                } else {
                    uiState.value = RealsRootUiState.Failure(userResult.error)
                }
            }
        }
    }

    private fun authenticate(
        email: String,
        password: String,
        rememberCredentials: Boolean,
        onAuthenticationSucceeded: suspend (rememberCredentials: Boolean) -> Unit,
        action: suspend (email: String, password: String) -> AuthOperationResult,
    ) {
        val cleanEmail = email.trim()
        val loginState = uiState.value as? RealsRootUiState.Login ?: return
        if (loginState.authBusy()) return
        if (cleanEmail.isBlank() || password.isBlank()) {
            uiState.value = loginState.copy(
                loading = false,
                googleLoading = false,
                googleAttemptId = null,
                error = "Email y password son requeridos.",
                errorOwner = LoginErrorOwner.SignIn,
                passwordResetMessage = null,
            )
            return
        }
        scope.launch {
            uiState.value = loginState.copy(
                loading = true,
                googleLoading = false,
                googleAttemptId = null,
                error = null,
                errorOwner = null,
                passwordResetMessage = null,
            )
            when (val result = action(cleanEmail, password)) {
                AuthOperationResult.Success -> {
                    notifyAuthenticationSucceededBestEffort(
                        rememberCredentials = rememberCredentials,
                        onAuthenticationSucceeded = onAuthenticationSucceeded,
                    )
                    loadBackendSession().join()
                }
                is AuthOperationResult.Failure -> uiState.value =
                    loginState.copy(
                        loading = false,
                        googleLoading = false,
                        googleAttemptId = null,
                        error = result.message,
                        errorOwner = LoginErrorOwner.SignIn,
                        passwordResetMessage = null,
                    )
            }
        }
    }

    private suspend fun notifyAuthenticationSucceededBestEffort(
        rememberCredentials: Boolean,
        onAuthenticationSucceeded: suspend (rememberCredentials: Boolean) -> Unit,
    ) {
        try {
            onAuthenticationSucceeded(rememberCredentials)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
        }
    }

    private fun signInWithGoogleIdToken(attemptId: Long, idToken: String) {
        val current = uiState.value.googleLoginStateFor(attemptId) ?: return
        scope.launch {
            uiState.value = current.copy(
                loading = true,
                googleLoading = true,
                error = null,
                errorOwner = null,
                passwordResetMessage = null,
            )
            when (val result = authRepository.signInWithGoogleIdToken(idToken)) {
                AuthOperationResult.Success -> {
                    if (uiState.value.googleLoginStateFor(attemptId) != null) {
                        loadBackendSession().join()
                    }
                }

                is AuthOperationResult.Failure -> {
                    if (uiState.value.googleLoginStateFor(attemptId) != null) {
                        uiState.value = current.copy(
                            loading = false,
                            googleLoading = false,
                            googleAttemptId = null,
                            error = result.message,
                            errorOwner = LoginErrorOwner.Shared,
                            passwordResetMessage = null,
                        )
                    }
                }
            }
        }
    }

    private suspend fun provisionAndLoadBackendSession(
        onFailure: suspend (ApiError) -> Unit = ::handleSessionLoadFailure,
        clearAssociationConflict: Boolean = true,
        generation: String = authRepository.authenticationSessionId(),
    ) {
        // Never provision for an identity that is no longer the signed-in one.
        if (!isCurrentAuthentication(generation)) return
        val result = provisionAndLoadProfile()
        if (!isCurrentAuthentication(generation) || (result as? ApiResult.Failure)?.error === AuthenticationSessionChanged) {
            return
        }
        when (result) {
            is ApiResult.Success -> {
                finalizeActiveSession(
                    session = result.value,
                    onLoaded = { loaded -> onActiveSessionLoaded(loaded, null) },
                    onFailure = onFailure,
                    generation = generation,
                )
            }

            is ApiResult.Failure -> {
                if (clearAssociationConflict && result.error.isProvisioningAccountAssociationConflict()) {
                    clearLocalSessionAndShowLogin(
                        error = "Ya existe una cuenta asociada a ese email. Iniciá sesión con el método original.",
                    )
                } else {
                    onFailure(result.error)
                }
            }
        }
    }

    private suspend fun loadProvisionedSessionForActiveUser(
        user: BackendUser,
        onFailure: suspend (ApiError) -> Unit = ::handleSessionLoadFailure,
        knownMissingProfile: Boolean = false,
        generation: String,
    ): ProvisionedSession? {
        if (!isCurrentAuthentication(generation)) return null
        val result = provisionAndLoadProfile.loadProfileFor(user, knownMissingProfile)
        if (!isCurrentAuthentication(generation)) return null
        return when (result) {
            is ApiResult.Success -> result.value
            is ApiResult.Failure -> {
                if (result.error !== AuthenticationSessionChanged) onFailure(result.error)
                null
            }
        }
    }

    private suspend fun finalizeActiveSession(
        session: ProvisionedSession,
        onLoaded: suspend (ProvisionedSession) -> Unit,
        onFailure: suspend (ApiError) -> Unit = { error -> uiState.value = RealsRootUiState.Failure(error) },
        generation: String,
    ) {
        if (!isCurrentAuthentication(generation)) return
        val verification = localFirebaseEmailVerificationCoordinator.ensureVerifiedForLocalBootstrap()
        if (!isCurrentAuthentication(generation)) return
        when (verification) {
            LocalFirebaseEmailVerificationResult.Verified -> {
                registerPushTokenBestEffort(generation)
                synchronized(loadedSessionGenerations) { loadedSessionGenerations[session] = generation }
                onLoaded(session)
            }

            LocalFirebaseEmailVerificationResult.NotSignedIn -> clearLocalSessionAndShowLogin(
                error = "Tu sesión terminó. Volvé a iniciar sesión.",
            )
            is LocalFirebaseEmailVerificationResult.Failure -> {
                onFailure(verification.error)
            }
        }
    }

    private suspend fun handleSessionLoadFailure(error: ApiError) {
        if (error.isAccountBanned()) {
            handleAccountBannedError(error)
            return
        }

        if (error.isAuthenticationMethodNotAllowed()) {
            clearLocalSessionAndShowLogin(
                error = "Ese método de inicio de sesión no está habilitado para esta cuenta.",
            )
            return
        }

        if (error.isTerminalAuthFailure()) {
            clearLocalSessionAndShowLogin(
                error = "Tu sesión terminó. Volvé a iniciar sesión.",
            )
            return
        }

        if (error.isAccountDeleted()) {
            showAccountDeletionPendingFromBackend()
            return
        }

        uiState.value = RealsRootUiState.Failure(error)
    }

    private fun ApiError.Backend?.shouldProvisionAfterGetMeFailure(): Boolean {
        if (this == null) return false
        return statusCode == 404 ||
            (statusCode == 403 && backendErrorCode == BackendErrorCode.AccessDenied)
    }

    /** A finalized deletion is terminal: recovery writes are refused, only leaving remains. */
    private fun RealsRootUiState.AccountDeletionPending.isDeletionFinalized(): Boolean =
        error?.isAccountDeletionFinalized() == true

    private suspend fun clearLocalSessionAndShowLogin(error: String? = null) {
        clearLocalSessionUseCase()
        uiState.value = RealsRootUiState.Login(error = error)
    }

    private suspend fun handleAccountBannedError(error: ApiError) {
        val backend = error as? ApiError.Backend
        when (backend?.backendErrorCode) {
            BackendErrorCode.AccountTemporarilyBanned -> {
                uiState.value = RealsRootUiState.AccountSuspended(
                    suspension = AccountSuspension.Temporary(backend.expiresAt),
                )
            }

            BackendErrorCode.AccountPermanentlyBanned -> {
                if (appealJob?.isActive == true) return
                appealJob = scope.launch {
                    loadPermanentBanAppealFromBackend(
                        RealsRootUiState.PermanentBanAppeal(loading = true),
                    )
                }
                appealJob?.join()
            }

            else -> uiState.value = RealsRootUiState.Failure(error)
        }
    }

    private suspend fun loadPermanentBanAppealFromBackend(
        loadingState: RealsRootUiState.PermanentBanAppeal,
    ) {
        val requestId = ++appealRequestSequence
        uiState.value = loadingState.copy(loading = true, submitting = false, requestId = requestId)
        when (val result = getPermanentBanAppealUseCase()) {
            is ApiResult.Success -> installPermanentBanAppealResult(requestId, result.value)
            is ApiResult.Failure -> {
                if (result.error.isAccountTemporarilyBanned()) {
                    handleAccountBannedError(result.error)
                } else if (result.error.isTerminalAuthFailure()) {
                    clearLocalSessionAndShowLogin(
                        error = "Tu sesión terminó. Volvé a iniciar sesión.",
                    )
                } else {
                    uiState.value.permanentBanAppealStateFor(requestId)?.let { latest ->
                        uiState.value = latest.copy(loading = false, submitting = false, error = result.error)
                    }
                }
            }
        }
    }

    private suspend fun reconcilePermanentBanAppealAfterSubmit(requestId: Long) {
        when (val result = getPermanentBanAppealUseCase()) {
            is ApiResult.Success -> installPermanentBanAppealResult(requestId, result.value)
            is ApiResult.Failure -> {
                if (result.error.isAccountTemporarilyBanned()) {
                    handleAccountBannedError(result.error)
                } else if (result.error.isTerminalAuthFailure()) {
                    clearLocalSessionAndShowLogin(
                        error = "Tu sesión terminó. Volvé a iniciar sesión.",
                    )
                } else {
                    uiState.value.permanentBanAppealStateFor(requestId)?.let { latest ->
                        uiState.value = latest.copy(submitting = false, error = result.error)
                    }
                }
            }
        }
    }

    private suspend fun installPermanentBanAppealResult(
        requestId: Long,
        appeal: PermanentBanAppealState,
    ) {
        val latest = uiState.value.permanentBanAppealStateFor(requestId) ?: return
        if (!appeal.hasExpectedBanActivity()) {
            uiState.value = latest.copy(
                appeal = null,
                loading = false,
                submitting = false,
                error = ApiError.Unexpected("No pudimos confirmar el estado de tu suspensión."),
            )
            return
        }
        if (appeal.isApprovedInactive()) {
            uiState.value = latest.copy(
                appeal = appeal,
                loading = true,
                submitting = false,
                error = null,
                normalBootstrapError = null,
            )
            bootstrapAfterApprovedAppeal(appeal)
            return
        }
        uiState.value = latest.copy(
            appeal = appeal,
            loading = false,
            submitting = false,
            error = null,
            normalBootstrapError = null,
        )
    }

    private suspend fun bootstrapAfterApprovedAppeal(appeal: PermanentBanAppealState) {
        loadBackendSessionFromCurrentAuth(
            showLoadingState = false,
            onFailure = { error ->
                if (error.isTerminalAuthFailure()) {
                    clearLocalSessionAndShowLogin(
                        error = "Tu sesión terminó. Volvé a iniciar sesión.",
                    )
                } else if (error.isAccountBanned()) {
                    handleAccountBannedError(error)
                } else {
                    uiState.value = RealsRootUiState.PermanentBanAppeal(
                        appeal = appeal,
                        loading = false,
                        normalBootstrapError = error,
                    )
                }
            },
            clearAssociationConflict = false,
        )
    }

    /** The token read is asynchronous: a replaced authentication registers nothing for this session. */
    private fun registerPushTokenBestEffort(generation: String) {
        scope.launch {
            pushTokenRegistrationService.registerCurrentTokenIfPossible(
                isCurrent = { isCurrentAuthentication(generation) },
            )
        }
    }

    private companion object {
        const val PASSWORD_RESET_COOLDOWN_MILLIS = 60_000L
        const val PERMANENT_BAN_APPEAL_MAX_LENGTH = 1000
        const val invalidPasswordResetEmailMessage = "Ingresá un email válido."
        const val genericPasswordResetMessage =
            "Si el email está registrado, te enviamos instrucciones para recuperar el acceso."
    }
}

private fun Long?.isInFuture(nowMillis: Long): Boolean = this != null && nowMillis < this

private fun RealsRootUiState.googleLoginStateFor(attemptId: Long): RealsRootUiState.Login? {
    val login = this as? RealsRootUiState.Login ?: return null
    return login.takeIf { it.googleLoading && it.googleAttemptId == attemptId }
}

private fun RealsRootUiState.passwordResetStateFor(attemptId: Long): RealsRootUiState.Login? {
    val login = this as? RealsRootUiState.Login ?: return null
    return login.takeIf { it.passwordResetLoading && it.passwordResetAttemptId == attemptId }
}

private fun RealsRootUiState.Login.authBusy(): Boolean =
    loading || googleLoading || passwordResetLoading

private fun RealsRootUiState.permanentBanAppealStateFor(requestId: Long): RealsRootUiState.PermanentBanAppeal? {
    val appeal = this as? RealsRootUiState.PermanentBanAppeal ?: return null
    return appeal.takeIf { it.requestId == requestId }
}

private fun PermanentBanAppealState.hasExpectedBanActivity(): Boolean = when (status) {
    PermanentBanAppealStatus.Available,
    PermanentBanAppealStatus.Pending,
    PermanentBanAppealStatus.Rejected -> banActive

    PermanentBanAppealStatus.Approved -> !banActive
    is PermanentBanAppealStatus.Unknown -> false
}

private fun PermanentBanAppealState.isApprovedInactive(): Boolean =
    status == PermanentBanAppealStatus.Approved && !banActive

private fun ApiError.isAuthenticationMethodNotAllowed(): Boolean {
    return this is ApiError.Backend && backendErrorCode == BackendErrorCode.AuthMethodNotAllowed
}

private fun ApiError.isAccountTemporarilyBanned(): Boolean {
    return this is ApiError.Backend && backendErrorCode == BackendErrorCode.AccountTemporarilyBanned
}

private fun ApiError.isProvisioningAccountAssociationConflict(): Boolean {
    val backend = this as? ApiError.Backend ?: return false
    return backend.backendErrorCode == BackendErrorCode.EmailAlreadyLinkedToDifferentFirebaseUser
}

private fun ChangePasswordResult.toChangePasswordMessageOrNull(): String? = when (this) {
    ChangePasswordResult.Success -> null
    ChangePasswordResult.PasswordProviderUnavailable ->
        "El cambio de contraseña no está disponible para este método de inicio de sesión."
    ChangePasswordResult.WrongCurrentPassword -> "La contraseña actual no es correcta."
    ChangePasswordResult.WeakNewPassword -> "La nueva contraseña es demasiado débil."
    ChangePasswordResult.InvalidNewPassword -> "La nueva contraseña no tiene un formato válido."
    ChangePasswordResult.NotSignedIn -> "Tu sesión necesita renovarse. Volvé a iniciar sesión."
    ChangePasswordResult.MissingEmail -> "No pudimos confirmar tu email de sesión. Volvé a iniciar sesión."
    ChangePasswordResult.Failure -> "No pudimos cambiar la contraseña. Intentá nuevamente."
}
