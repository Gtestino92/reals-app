package com.reals.app.domain.usecase

import com.reals.app.core.network.ApiError
import com.reals.app.core.network.ApiResult
import com.reals.app.data.repository.MeRepository
import com.reals.app.data.repository.ProfileRepository
import com.reals.app.domain.model.BackendUser
import com.reals.app.domain.model.ProvisionedSession

class ProvisionAndLoadProfileUseCase(
    private val meRepository: MeRepository,
    private val profileRepository: ProfileRepository,
    private val authenticationSessionId: () -> String = run {
        val identity = java.util.UUID.randomUUID().toString();
        { identity }
    },
) {
    suspend operator fun invoke(): ApiResult<ProvisionedSession> {
        val identity = authenticationSessionId()
        val userResult = meRepository.provisionMe()
        if (identity != authenticationSessionId()) return ApiResult.Failure(AuthenticationSessionChanged)
        if (userResult is ApiResult.Failure) return userResult

        return loadProfileFor((userResult as ApiResult.Success).value, identity = identity)
    }

    /**
     * [knownMissing] is set only when the same-owner bootstrap response reported no
     * profile; the owner profile read is then skipped. A reported profile is still
     * read in full because the session carries the complete owner profile.
     *
     * [identity] is the authentication session the caller started from. A change of
     * authentication session returns [AuthenticationSessionChanged], which callers drop
     * without touching the newer session; a profile of another user returns
     * [ProfileOwnerMismatch], a retryable failure that does not sign anyone out.
     */
    suspend fun loadProfileFor(
        user: BackendUser,
        knownMissing: Boolean = false,
        identity: String = authenticationSessionId(),
    ): ApiResult<ProvisionedSession> {
        if (identity != authenticationSessionId()) return ApiResult.Failure(AuthenticationSessionChanged)
        if (knownMissing) {
            return ApiResult.Success(
                ProvisionedSession(
                    user = user,
                    profileSnapshot = com.reals.app.domain.model.ProfileSnapshot.Missing,
                    authenticationSessionId = identity,
                ),
            )
        }
        val profileResult = profileRepository.getMyProfileSnapshot()
        if (profileResult is ApiResult.Failure) return profileResult
        val found = (profileResult as ApiResult.Success).value as? com.reals.app.domain.model.ProfileSnapshot.Found
        if (identity != authenticationSessionId()) return ApiResult.Failure(AuthenticationSessionChanged)
        if (found != null && found.profile.userId != user.id) return ApiResult.Failure(ProfileOwnerMismatch)

        return ApiResult.Success(
            ProvisionedSession(
                user = user,
                profileSnapshot = (profileResult as ApiResult.Success).value,
                authenticationSessionId = identity,
            ),
        )
    }
}

/** The authentication session changed while the load was running: the result is obsolete. */
val AuthenticationSessionChanged: ApiError = ApiError.Unexpected("La sesi\u00f3n cambi\u00f3.")

/** The backend returned a profile that does not belong to the loaded account. */
val ProfileOwnerMismatch: ApiError = ApiError.Unexpected("No pudimos validar tu perfil. Intent\u00e1 nuevamente.")
