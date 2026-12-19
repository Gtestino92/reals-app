package com.reals.app.domain.model

/**
 * Result of `GET /api/me/bootstrap`.
 *
 * [legal] is a one-shot startup sample: it is consumed by the first legal gate
 * evaluation after the session loads and is never stored in UI state, so later
 * retries and post-action reloads always read fresh legal status.
 */
data class SessionBootstrap(
    val account: BackendUser,
    val profile: BootstrapProfile?,
    val legal: LegalBootstrap?,
)

data class BootstrapProfile(
    val id: String,
    val userId: String,
    val status: ProfileStatus,
)

/** Legal status and current documents sampled together by the backend. */
data class LegalBootstrap(
    val status: LegalStatus,
    val currentDocuments: List<CurrentLegalDocument>,
)
