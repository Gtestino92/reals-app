package com.reals.app.ui.root

import android.content.ContextWrapper
import com.reals.app.data.dto.BootstrapProfileDto
import com.reals.app.data.dto.BootstrapResponseDto
import com.reals.app.data.repository.AuthOperationResult
import com.reals.app.data.repository.EmailVerificationCheckResult
import com.reals.app.data.repository.FirebaseAuthRepository
import com.reals.app.data.repository.MeRepository
import com.reals.app.data.repository.ProfileRepository
import com.reals.app.di.AccountFeatureDependencies
import com.reals.app.di.SessionFeatureDependencies
import com.reals.app.domain.model.LegalBootstrap
import com.reals.app.domain.model.ProfileSnapshot
import com.reals.app.domain.model.ProvisionedSession
import com.reals.app.domain.usecase.DeleteAccountUseCase
import com.reals.app.domain.usecase.GetBootstrapUseCase
import com.reals.app.domain.usecase.GetMeUseCase
import com.reals.app.domain.usecase.ProfileOwnerMismatch
import com.reals.app.domain.usecase.ProvisionAndLoadProfileUseCase
import com.reals.app.domain.usecase.ReactivateAccountUseCase
import com.reals.app.domain.usecase.RegisterPushTokenUseCase
import com.reals.app.notifications.registration.PushTokenRegistrationService
import com.reals.app.testutil.FakeAuthTokenProvider
import com.reals.app.testutil.FakeRealsApi
import com.reals.app.testutil.TestDtos
import com.reals.app.testutil.backendErrorResponse
import com.reals.app.testutil.testApiExecutor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

/**
 * Session startup through `GET /api/me/bootstrap` (ANDROID-RUNTIME-PARITY-01 B).
 * Call lists exclude the best-effort push-token registration, which runs on its own job.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionCoordinatorBootstrapTest {
    @Test
    fun `active account with profile reads bootstrap then full owner profile and forwards legal sample`() = runTest {
        val harness = harness()
        harness.api.legalStatusResponse = Response.success(TestDtos.legalStatus(requirementsSatisfied = true))

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertEquals(listOf("getBootstrap", "getMyProfile"), harness.startupCalls())
        val loaded = harness.loaded.single()
        assertTrue(loaded.first.profileSnapshot is ProfileSnapshot.Found)
        assertNotNull(loaded.second)
        val legal = loaded.second!!
        assertTrue(legal.status.requirementsSatisfied)
        assertEquals(1, legal.currentDocuments.size)
    }

    @Test
    fun `active account without profile skips the owner profile read`() = runTest {
        val harness = harness()
        harness.api.profileResponse = backendErrorResponse(404, "PROFILE_NOT_FOUND")

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertEquals(listOf("getBootstrap"), harness.startupCalls())
        assertEquals(ProfileSnapshot.Missing, harness.loaded.single().first.profileSnapshot)
    }

    @Test
    fun `bootstrap without profile is authoritative even if a profile read would succeed`() = runTest {
        val harness = harness()
        harness.api.bootstrapResponse = Response.success(
            BootstrapResponseDto(
                account = TestDtos.user(),
                profile = null,
                legalStatus = TestDtos.legalStatus(),
                currentDocuments = TestDtos.currentLegalDocuments(),
            ),
        )

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertEquals(listOf("getBootstrap"), harness.startupCalls())
        assertEquals(ProfileSnapshot.Missing, harness.loaded.single().first.profileSnapshot)
    }

    @Test
    fun `pending deletion shows recovery without profile or legal reads`() = runTest {
        val harness = harness()
        harness.api.userResponse = Response.success(TestDtos.user(status = "DELETED"))

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertEquals(listOf("getBootstrap"), harness.startupCalls())
        assertTrue(harness.state.value is RealsRootUiState.AccountDeletionPending)
        assertTrue(harness.loaded.isEmpty())
    }

    @Test
    fun `unprovisioned identity provisions explicitly and reads legal state separately`() = runTest {
        val harness = harness()
        harness.api.getMeResponse = backendErrorResponse(403, "ACCESS_DENIED")
        harness.api.provisionMeResponse = Response.success(TestDtos.user())

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertEquals(listOf("getBootstrap", "provisionMe", "getMyProfile"), harness.startupCalls())
        assertNull(harness.loaded.single().second)
    }

    @Test
    fun `temporary ban from bootstrap shows suspension without further reads`() = runTest {
        val harness = harness()
        harness.api.getMeResponse = backendErrorResponse(
            403,
            "ACCOUNT_TEMPORARILY_BANNED",
            expiresAt = "2026-12-31T00:00:00Z",
        )

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertEquals(listOf("getBootstrap"), harness.startupCalls())
        assertTrue(harness.state.value is RealsRootUiState.AccountSuspended)
        assertTrue(harness.loaded.isEmpty())
    }

    @Test
    fun `partial legal payload is not forwarded so the legal gate reads fresh state`() = runTest {
        val harness = harness()
        harness.api.bootstrapResponse = Response.success(
            BootstrapResponseDto(
                account = TestDtos.user(),
                profile = BootstrapProfileDto(id = "profile-1", userId = "user-1", status = "ACTIVE"),
                legalStatus = TestDtos.legalStatus(),
                currentDocuments = null,
            ),
        )

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertNull(harness.loaded.single().second)
    }

    @Test
    fun `profile owned by another user is rejected after bootstrap without signing out`() = runTest {
        val harness = harness()
        harness.api.profileResponse = Response.success(TestDtos.profile().copy(userId = "someone-else"))

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        // A backend inconsistency for the current session is a retryable failure, not an
        // authentication termination.
        assertTrue(harness.loaded.isEmpty())
        assertEquals(ProfileOwnerMismatch, (harness.state.value as RealsRootUiState.Failure).error)
        assertEquals(0, harness.auth.signOuts)
    }

    // -- R6: the whole bootstrap belongs to the authentication session that started it ------

    @Test
    fun `bootstrap answering after sign-in replacement installs nothing and keeps the newer session`() = runTest {
        val harness = harness()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        harness.api.beforeGetBootstrapResponse = { started.complete(Unit); release.await() }

        harness.coordinator.loadBackendSession()
        runCurrent()
        started.await()
        harness.auth.authenticationIdentity = "replacement-auth-session"
        val newer = RealsRootUiState.LoadingSession("other@example.com")
        harness.state.value = newer
        release.complete(Unit)
        advanceUntilIdle()

        assertSame(newer, harness.state.value)
        assertTrue(harness.loaded.isEmpty())
        assertEquals(listOf("getBootstrap"), harness.startupCalls())
        assertEquals(0, harness.auth.signOuts)
    }

    @Test
    fun `obsolete terminal bootstrap failure does not sign out the newer session`() = runTest {
        val harness = harness()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        harness.api.getMeResponse = backendErrorResponse(401, "UNAUTHENTICATED")
        harness.api.beforeGetBootstrapResponse = { started.complete(Unit); release.await() }

        harness.coordinator.loadBackendSession()
        runCurrent()
        started.await()
        harness.auth.authenticationIdentity = "replacement-auth-session"
        val newer = RealsRootUiState.LoadingSession("other@example.com")
        harness.state.value = newer
        release.complete(Unit)
        advanceUntilIdle()

        assertSame(newer, harness.state.value)
        assertEquals(0, harness.auth.signOuts)
    }

    @Test
    fun `same uid fresh login during the owner profile read drops the old load`() = runTest {
        val harness = harness()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        harness.api.beforeGetProfileResponse = { started.complete(Unit); release.await() }

        harness.coordinator.loadBackendSession()
        runCurrent()
        started.await()
        // Same Firebase uid, new authentication session.
        harness.auth.authenticationIdentity = "same-uid-new-login"
        // Distinct from the old load's LoadingSession: StateFlow conflates equal values.
        val newer = RealsRootUiState.LoadingSession(null)
        harness.state.value = newer
        release.complete(Unit)
        advanceUntilIdle()

        assertSame(newer, harness.state.value)
        assertTrue(harness.loaded.isEmpty())
        assertEquals(0, harness.auth.signOuts)
        assertTrue("registerPushToken" !in harness.api.calls)
    }

    @Test
    fun `obsolete pending-deletion bootstrap does not route the newer session to recovery`() = runTest {
        val harness = harness()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        harness.api.userResponse = Response.success(TestDtos.user().copy(status = "DELETED"))
        harness.api.beforeGetBootstrapResponse = { started.complete(Unit); release.await() }

        harness.coordinator.loadBackendSession()
        runCurrent()
        started.await()
        harness.auth.authenticationIdentity = "replacement-auth-session"
        val newer = RealsRootUiState.LoadingSession("other@example.com")
        harness.state.value = newer
        release.complete(Unit)
        advanceUntilIdle()

        assertSame(newer, harness.state.value)
    }

    @Test
    fun `identity replaced before provisioning never provisions the old identity`() = runTest {
        val harness = harness()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        harness.api.getMeResponse = backendErrorResponse(404, "USER_NOT_FOUND")
        harness.api.beforeGetBootstrapResponse = { started.complete(Unit); release.await() }

        harness.coordinator.loadBackendSession()
        runCurrent()
        started.await()
        harness.auth.authenticationIdentity = "replacement-auth-session"
        release.complete(Unit)
        advanceUntilIdle()

        assertTrue("provisionMe" !in harness.api.calls)
        assertTrue(harness.loaded.isEmpty())
    }

    @Test
    fun `identity replaced during provisioning installs nothing`() = runTest {
        val harness = harness()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        harness.api.getMeResponse = backendErrorResponse(404, "USER_NOT_FOUND")
        harness.api.beforeProvisionMeResponse = { started.complete(Unit); release.await() }

        harness.coordinator.loadBackendSession()
        runCurrent()
        started.await()
        harness.auth.authenticationIdentity = "replacement-auth-session"
        val newer = RealsRootUiState.LoadingSession("other@example.com")
        harness.state.value = newer
        release.complete(Unit)
        advanceUntilIdle()

        assertSame(newer, harness.state.value)
        assertTrue(harness.loaded.isEmpty())
        assertEquals(1, harness.api.calls.count { it == "provisionMe" })
    }

    @Test
    fun `bootstrap profile summary of another user fails closed without the full read`() = runTest {
        val harness = harness()
        harness.api.bootstrapResponse = Response.success(
            BootstrapResponseDto(
                account = TestDtos.user(),
                profile = BootstrapProfileDto(id = "profile-1", userId = "someone-else", status = "ACTIVE"),
                legalStatus = null,
            ),
        )

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertEquals(listOf("getBootstrap"), harness.startupCalls())
        assertEquals(ProfileOwnerMismatch, (harness.state.value as RealsRootUiState.Failure).error)
        assertEquals(0, harness.auth.signOuts)
    }

    @Test
    fun `full profile that is not the bootstrap profile fails closed`() = runTest {
        val harness = harness()
        harness.api.bootstrapResponse = Response.success(
            BootstrapResponseDto(
                account = TestDtos.user(),
                profile = BootstrapProfileDto(id = "profile-9", userId = "user-1", status = "ACTIVE"),
                legalStatus = null,
            ),
        )

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertTrue(harness.loaded.isEmpty())
        assertEquals(ProfileOwnerMismatch, (harness.state.value as RealsRootUiState.Failure).error)
    }

    @Test
    fun `profile status changed between bootstrap and full read is a legitimate transition`() = runTest {
        val harness = harness()
        harness.api.bootstrapResponse = Response.success(
            BootstrapResponseDto(
                account = TestDtos.user(),
                profile = BootstrapProfileDto(id = "profile-1", userId = "user-1", status = "INCOMPLETE"),
                legalStatus = null,
            ),
        )

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertEquals(listOf("getBootstrap", "getMyProfile"), harness.startupCalls())
        assertTrue(harness.loaded.single().first.profileSnapshot is ProfileSnapshot.Found)
    }

    @Test
    fun `profile deleted between bootstrap and full read loads as missing`() = runTest {
        val harness = harness()
        harness.api.bootstrapResponse = Response.success(
            BootstrapResponseDto(
                account = TestDtos.user(),
                profile = BootstrapProfileDto(id = "profile-1", userId = "user-1", status = "ACTIVE"),
                legalStatus = null,
            ),
        )
        harness.api.profileResponse = backendErrorResponse(404, "PROFILE_NOT_FOUND")

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()

        assertEquals(ProfileSnapshot.Missing, harness.loaded.single().first.profileSnapshot)
    }

    @Test
    fun `loaded session reports whether its authentication is still current for the legal handoff`() = runTest {
        val harness = harness()

        harness.coordinator.loadBackendSession()
        advanceUntilIdle()
        val loaded = harness.loaded.single().first

        assertTrue(harness.coordinator.isLoadedSessionCurrent(loaded))
        harness.auth.authenticationIdentity = "replacement-auth-session"
        assertEquals(false, harness.coordinator.isLoadedSessionCurrent(loaded))
    }

    private fun TestScope.harness(): Harness {
        val context = ContextWrapper(null)
        val api = FakeRealsApi()
        val tokenProvider = FakeAuthTokenProvider()
        val meRepository = MeRepository(api, tokenProvider, testApiExecutor())
        val profileRepository = ProfileRepository(context, api, tokenProvider, testApiExecutor())
        val auth = SignedInAuth()
        val state = MutableStateFlow<RealsRootUiState>(RealsRootUiState.Checking)
        val loaded = mutableListOf<Pair<ProvisionedSession, LegalBootstrap?>>()
        val coordinator = SessionCoordinator(
            uiState = state,
            dependencies = SessionFeatureDependencies(
                authRepository = auth,
                requestPasswordReset = com.reals.app.domain.usecase.RequestPasswordResetUseCase(),
                clearLocalSession = com.reals.app.domain.usecase.ClearLocalSessionUseCase(
                    authRepository = auth,
                    credentialStateRepository = object : com.reals.app.data.repository.CredentialStateRepository(context) {
                        override suspend fun clearCredentialState() = Unit
                    },
                ),
                provisionAndLoadProfile = ProvisionAndLoadProfileUseCase(meRepository, profileRepository),
                getMe = GetMeUseCase(meRepository),
                getBootstrap = GetBootstrapUseCase(meRepository),
                pushTokenRegistrationService = PushTokenRegistrationService(
                    context,
                    RegisterPushTokenUseCase(meRepository),
                ),
            ),
            accountDependencies = AccountFeatureDependencies(
                reactivateAccount = ReactivateAccountUseCase(meRepository),
                deleteAccount = DeleteAccountUseCase(meRepository),
                finalizeAccountDeletion = com.reals.app.domain.usecase.FinalizeAccountDeletionUseCase(meRepository),
            ),
            scope = this,
            onActiveSessionLoaded = { session, legal -> loaded += session to legal },
            onReactivatedSessionLoaded = {},
        )
        return Harness(api, state, coordinator, loaded, auth)
    }

    private data class Harness(
        val api: FakeRealsApi,
        val state: MutableStateFlow<RealsRootUiState>,
        val coordinator: SessionCoordinator,
        val loaded: MutableList<Pair<ProvisionedSession, LegalBootstrap?>>,
        val auth: SignedInAuth,
    ) {
        fun startupCalls(): List<String> = api.calls.filterNot { it == "registerPushToken" }
    }

    private class SignedInAuth : FirebaseAuthRepository(ContextWrapper(null)) {
        override fun isConfigured(): Boolean = true

        /** Authentication generation; tests replace it to simulate a new sign-in or sign-out. */
        var authenticationIdentity: String = "fake-auth-session"

        override fun authenticationSessionId(): String = authenticationIdentity

        override fun hasSignedInUser(): Boolean = true

        override fun currentUserEmail(): String = "user@example.com"

        var signOuts = 0

        override fun signOut() {
            signOuts += 1
        }

        override suspend fun signIn(email: String, password: String): AuthOperationResult =
            AuthOperationResult.Success

        override suspend fun reloadAndRefreshEmailVerification(): EmailVerificationCheckResult =
            EmailVerificationCheckResult.Verified
    }
}
