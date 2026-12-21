package com.reals.app.data.repository

import com.reals.app.core.network.ApiExecutor
import com.reals.app.core.network.ApiResult
import com.reals.app.core.network.map
import com.reals.app.core.time.AndroidElapsedRealtimeClock
import com.reals.app.core.time.ElapsedRealtimeClock
import com.reals.app.core.time.ServerClockSnapshot
import com.reals.app.core.time.backendInstantOrNull
import com.reals.app.data.api.AuthTokenProvider
import com.reals.app.data.api.RealsApi
import com.reals.app.data.dto.RegisterPushTokenRequestDto
import com.reals.app.data.mapper.toDomain
import com.reals.app.data.mapper.toRequestDto
import com.reals.app.domain.model.BackendUser
import com.reals.app.domain.model.HomePendingState
import com.reals.app.domain.model.HomeSnapshot
import com.reals.app.domain.model.HomeState
import com.reals.app.domain.model.HomeStatus
import com.reals.app.domain.model.NotificationPreferences
import com.reals.app.domain.model.SessionBootstrap

class MeRepository(
    private val api: RealsApi,
    tokenProvider: AuthTokenProvider,
    apiExecutor: ApiExecutor,
    private val elapsedRealtimeClock: ElapsedRealtimeClock = AndroidElapsedRealtimeClock,
) : AuthenticatedRepository(tokenProvider, apiExecutor) {
    suspend fun provisionMe(): ApiResult<BackendUser> =
        authorizedCall { authorization -> api.provisionMe(authorization) }
            .map { it.toDomain() }

    suspend fun getMe(): ApiResult<BackendUser> =
        authorizedCall { authorization -> api.getMe(authorization) }
            .map { it.toDomain() }

    suspend fun getBootstrap(): ApiResult<SessionBootstrap> =
        authorizedCall { authorization -> api.getBootstrap(authorization) }
            .map { it.toDomain() }

    suspend fun getHome(): ApiResult<HomeState> =
        authorizedCall { authorization -> api.getHome(authorization) }
            .map { it.toDomain() }

    /** The Home carries the snapshot's backend clock, stamped with the monotonic receipt time. */
    suspend fun getHomeSnapshot(): ApiResult<HomeSnapshot> =
        authorizedCall { authorization -> api.getHomeSnapshot(authorization) }
            .map { dto ->
                val receivedAt = elapsedRealtimeClock.elapsedRealtimeMillis()
                val snapshot = dto.toDomain()
                val serverClock = backendInstantOrNull(snapshot.statusBefore.serverTime)
                    ?.let { ServerClockSnapshot(it.toEpochMilli(), receivedAt) }
                snapshot.copy(home = snapshot.home.copy(serverClock = serverClock))
            }

    suspend fun getHomeStatus(): ApiResult<HomeStatus> =
        authorizedCall { authorization -> api.getHomeStatus(authorization) }
            .map { it.toDomain() }

    suspend fun getHomePending(): ApiResult<HomePendingState> =
        authorizedCall { authorization -> api.getHomePending(authorization) }
            .map { it.toDomain() }

    suspend fun registerPushToken(token: String): ApiResult<Boolean> =
        authorizedCall { authorization ->
            api.registerPushToken(
                authorization = authorization,
                body = RegisterPushTokenRequestDto(token = token, platform = "ANDROID"),
            )
        }.map { it.registered }

    suspend fun getNotificationPreferences(): ApiResult<NotificationPreferences> =
        authorizedCall { authorization -> api.getNotificationPreferences(authorization) }
            .map { it.toDomain() }

    suspend fun updateNotificationPreferences(
        preferences: NotificationPreferences,
    ): ApiResult<NotificationPreferences> =
        authorizedCall { authorization ->
            api.updateNotificationPreferences(
                authorization = authorization,
                body = preferences.toRequestDto(),
            )
        }.map { it.toDomain() }

    suspend fun deleteMe(): ApiResult<Unit> =
        authorizedUnitCall { authorization -> api.deleteMe(authorization) }

    suspend fun reactivateMe(): ApiResult<BackendUser> =
        authorizedCall { authorization -> api.reactivateMe(authorization) }
            .map { it.toDomain() }

    suspend fun finalizeMyDeletion(): ApiResult<Unit> =
        authorizedCall { authorization -> api.finalizeMyDeletion(authorization) }
            .map { Unit }

    suspend fun markCurrentFirebaseEmailVerifiedForLocalDevelopment(): ApiResult<Unit> =
        authorizedUnitCall { authorization ->
            api.markCurrentFirebaseEmailVerifiedForLocalDevelopment(authorization)
        }
}
