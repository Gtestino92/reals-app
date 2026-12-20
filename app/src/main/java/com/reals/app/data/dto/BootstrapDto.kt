package com.reals.app.data.dto

import kotlinx.serialization.Serializable

/**
 * `GET /api/me/bootstrap`. A pending-deletion account returns its recovery
 * timestamps in [account] and null for every other field.
 */
@Serializable
data class BootstrapResponseDto(
    val account: UserResponseDto,
    val profile: BootstrapProfileDto? = null,
    val legalStatus: LegalStatusResponseDto? = null,
    val currentDocuments: CurrentLegalDocumentsResponseDto? = null,
)

@Serializable
data class BootstrapProfileDto(
    val id: String,
    val userId: String,
    val status: String,
)
