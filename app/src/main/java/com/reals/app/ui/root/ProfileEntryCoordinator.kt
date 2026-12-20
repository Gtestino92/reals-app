package com.reals.app.ui.root

import com.reals.app.core.network.ApiResult
import com.reals.app.core.network.isAccountDeleted
import com.reals.app.domain.model.HomeSnapshot
import com.reals.app.domain.model.ProfileSnapshot
import com.reals.app.domain.model.ProfileStatus
import com.reals.app.domain.model.ProvisionedSession
import com.reals.app.domain.usecase.GetHomeSnapshotUseCase
import com.reals.app.domain.usecase.GetProfilePhotosUseCase

internal class ProfileEntryCoordinator(
    private val getProfilePhotos: GetProfilePhotosUseCase,
    private val getHomeSnapshot: GetHomeSnapshotUseCase,
) {
    /**
     * [isCurrent] reports whether [session]'s authentication is still live. It is checked
     * before every request and pending publication after the first suspension, so a
     * replaced authentication stops the entry ([ProfileEntryResult.Obsolete]).
     */
    suspend fun enter(
        session: ProvisionedSession,
        onPending: (ProfileEntryResult.ShowReady) -> Unit,
        isCurrent: () -> Boolean = { true },
    ): ProfileEntryResult {
        val snapshot = session.profileSnapshot
        if (snapshot is ProfileSnapshot.Found) {
            if (snapshot.profile.status == ProfileStatus.Active) {
                return ProfileEntryResult.LoadHome(
                    ready = RealsRootUiState.Ready(
                        session = session,
                        home = HomeUiState(homeLoading = true),
                    ),
                    publishLoadingState = false,
                    autoNavigateEngagements = true,
                )
            }

            if (snapshot.profile.status == ProfileStatus.Draft) {
                val home = readSettledHomeSnapshot(session, isCurrent) { getHomeSnapshot() }
                if (!isCurrent()) return ProfileEntryResult.Obsolete
                when (home) {
                    is ApiResult.Success -> {
                        if (home.value.home.canRemainInHomeForProfileStatus()) {
                            return ProfileEntryResult.LoadHome(
                                ready = RealsRootUiState.Ready(
                                    session = session,
                                    home = HomeUiState(homeLoading = true),
                                ),
                                publishLoadingState = false,
                                autoNavigateEngagements = true,
                                preloadedHome = home.value,
                            )
                        }
                    }

                    is ApiResult.Failure -> {
                        if (home.error.isAccountDeleted()) {
                            return ProfileEntryResult.AccountDeletionPendingFromBackend
                        }
                        return ProfileEntryResult.ShowReady(
                            RealsRootUiState.Ready(
                                session = session,
                                home = HomeUiState(
                                    homeLoading = false,
                                    homeError = home.error,
                                    matchmakingSearchPhase = MatchmakingSearchUiPhase.Failed,
                                ),
                            )
                        )
                    }
                }
            }

            return loadProfileCompletion(session, onPending, isCurrent)
        }

        return ProfileEntryResult.ShowReady(RealsRootUiState.Ready(session))
    }

    private suspend fun loadProfileCompletion(
        session: ProvisionedSession,
        onPending: (ProfileEntryResult.ShowReady) -> Unit,
        isCurrent: () -> Boolean,
    ): ProfileEntryResult {
        if (!isCurrent()) return ProfileEntryResult.Obsolete
        val loadingState = RealsRootUiState.Ready(
            session = session,
            photos = PhotoManagementUiState(loadingPhotos = true),
        )
        onPending(ProfileEntryResult.ShowReady(loadingState))

        val photos = getProfilePhotos()
        if (!isCurrent()) return ProfileEntryResult.Obsolete
        return when (photos) {
            is ApiResult.Success -> ProfileEntryResult.ShowReady(
                loadingState.copy(
                    photos = PhotoManagementUiState(
                        loadingPhotos = false,
                        profilePhotos = photos.value.sortedBy { it.position },
                    ),
                )
            )

            is ApiResult.Failure -> {
                if (photos.error.isAccountDeleted()) {
                    ProfileEntryResult.AccountDeletionPendingFromBackend
                } else {
                    ProfileEntryResult.ShowReady(
                        loadingState.copy(
                            photos = PhotoManagementUiState(
                                loadingPhotos = false,
                                profilePhotosError = photos.error,
                            ),
                        )
                    )
                }
            }
        }
    }
}

internal sealed interface ProfileEntryResult {
    data class LoadHome(
        val ready: RealsRootUiState.Ready,
        val publishLoadingState: Boolean = false,
        val autoNavigateEngagements: Boolean = true,
        val preloadedHome: HomeSnapshot? = null,
    ) : ProfileEntryResult

    data class ShowReady(
        val state: RealsRootUiState.Ready,
    ) : ProfileEntryResult

    data object AccountDeletionPendingFromBackend : ProfileEntryResult

    /** The session's authentication was replaced during the entry; nothing may be installed. */
    data object Obsolete : ProfileEntryResult
}
