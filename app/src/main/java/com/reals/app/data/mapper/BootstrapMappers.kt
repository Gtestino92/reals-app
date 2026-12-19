package com.reals.app.data.mapper

import com.reals.app.data.dto.BootstrapResponseDto
import com.reals.app.domain.model.BootstrapProfile
import com.reals.app.domain.model.LegalBootstrap
import com.reals.app.domain.model.ProfileStatus
import com.reals.app.domain.model.SessionBootstrap

/**
 * Legal data is installed only when both halves are present; a partial legal
 * payload falls back to the dedicated legal reads instead of guessing.
 */
fun BootstrapResponseDto.toDomain(): SessionBootstrap {
    val status = legalStatus
    val documents = currentDocuments
    return SessionBootstrap(
        account = account.toDomain(),
        profile = profile?.let {
            BootstrapProfile(
                id = it.id,
                userId = it.userId,
                status = ProfileStatus.fromBackend(it.status),
            )
        },
        legal = if (status != null && documents != null) {
            LegalBootstrap(
                status = status.toDomain(),
                currentDocuments = documents.documents.map { it.toDomain() },
            )
        } else {
            null
        },
    )
}
