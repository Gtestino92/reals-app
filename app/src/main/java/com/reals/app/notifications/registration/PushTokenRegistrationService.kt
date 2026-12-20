package com.reals.app.notifications.registration

import android.content.Context
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.auth
import com.google.firebase.messaging.messaging
import com.reals.app.core.network.ApiResult
import com.reals.app.domain.usecase.RegisterPushTokenUseCase
import kotlinx.coroutines.tasks.await

class PushTokenRegistrationService internal constructor(
    private val registerPushToken: RegisterPushTokenUseCase,
    private val canRegisterToken: () -> Boolean,
    private val readToken: suspend () -> String?,
) {
    constructor(
        context: Context,
        registerPushToken: RegisterPushTokenUseCase,
    ) : this(
        registerPushToken = registerPushToken,
        canRegisterToken = { firebaseCanRegisterToken(context) },
        readToken = ::readFirebaseToken,
    )

    /**
     * Registers the device token for the signed-in session. [isCurrent] binds the
     * registration to the session that requested it: the token read is asynchronous, and a
     * sign-out or new login meanwhile must not register it for the replaced session.
     */
    suspend fun registerCurrentTokenIfPossible(isCurrent: () -> Boolean = { true }) {
        if (!canRegisterToken() || !isCurrent()) return

        val token = readToken() ?: return
        if (!isCurrent()) return

        registerToken(token)
    }

    suspend fun registerToken(token: String) {
        val cleanToken = token.trim()
        if (cleanToken.isBlank() || !canRegisterToken()) return

        when (val result = registerPushToken(cleanToken)) {
            is ApiResult.Success -> {
                if (!result.value) {
                    Log.w(TAG, "Backend did not confirm FCM token registration.")
                }
            }

            is ApiResult.Failure -> Log.w(TAG, "FCM token registration failed.")
        }
    }

    private companion object {
        const val TAG = "PushTokenRegistration"

        suspend fun readFirebaseToken(): String? =
            runCatching { Firebase.messaging.token.await() }
                .onFailure { Log.w(TAG, "Could not read FCM token.", it) }
                .getOrNull()

        fun firebaseCanRegisterToken(context: Context): Boolean {
            if (FirebaseApp.getApps(context).isEmpty()) return false
            return Firebase.auth.currentUser != null
        }
    }
}
