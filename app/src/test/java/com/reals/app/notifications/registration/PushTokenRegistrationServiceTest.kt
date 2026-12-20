package com.reals.app.notifications.registration

import com.reals.app.data.repository.MeRepository
import com.reals.app.domain.usecase.RegisterPushTokenUseCase
import com.reals.app.testutil.FakeAuthTokenProvider
import com.reals.app.testutil.FakeRealsApi
import com.reals.app.testutil.testApiExecutor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The asynchronous token read must not register the token for a replaced session. */
@OptIn(ExperimentalCoroutinesApi::class)
class PushTokenRegistrationServiceTest {
    private val api = FakeRealsApi()
    private val tokenRead = CompletableDeferred<Unit>()

    private val service = PushTokenRegistrationService(
        registerPushToken = RegisterPushTokenUseCase(MeRepository(api, FakeAuthTokenProvider(), testApiExecutor())),
        canRegisterToken = { true },
        readToken = {
            tokenRead.await()
            "device-token"
        },
    )

    @Test
    fun `authentication replaced during the token read registers nothing`() = runTest {
        var current = true
        launch { service.registerCurrentTokenIfPossible(isCurrent = { current }) }
        runCurrent()

        current = false
        tokenRead.complete(Unit)
        advanceUntilIdle()

        assertEquals(emptyList<String>(), api.calls)
    }

    @Test
    fun `token read for the live session is registered once`() = runTest {
        launch { service.registerCurrentTokenIfPossible(isCurrent = { true }) }
        runCurrent()

        tokenRead.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("registerPushToken"), api.calls)
    }
}
