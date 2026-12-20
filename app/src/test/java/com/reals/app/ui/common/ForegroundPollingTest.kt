package com.reals.app.ui.common

import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives [runForegroundPolling] the way a `LaunchedEffect` keyed on the foreground flag does:
 * every lifecycle change cancels the running start and launches a new one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundPollingTest {
    @Test
    fun `only STARTED and RESUMED allow periodic polling`() {
        assertFalse(Lifecycle.State.DESTROYED.allowsForegroundPolling())
        assertFalse(Lifecycle.State.INITIALIZED.allowsForegroundPolling())
        assertFalse(Lifecycle.State.CREATED.allowsForegroundPolling())
        assertTrue(Lifecycle.State.STARTED.allowsForegroundPolling())
        assertTrue(Lifecycle.State.RESUMED.allowsForegroundPolling())
    }

    @Test
    fun `first foreground start polls on the interval without an immediate read`() = runTest {
        val host = PollingHost(backgroundScope)

        host.start(foreground = true)
        runCurrent()
        assertEquals(0, host.polls)
        advanceTimeBy(INTERVAL + 1)
        assertEquals(1, host.polls)
    }

    @Test
    fun `background suppresses periodic dispatch and the return reads once then resumes the interval`() = runTest {
        val host = PollingHost(backgroundScope)
        host.start(foreground = true)
        advanceTimeBy(2 * INTERVAL + 1)
        assertEquals(2, host.polls)

        host.start(foreground = false) // ON_STOP
        advanceTimeBy(60_000)
        assertEquals(2, host.polls)

        host.start(foreground = true) // ON_START
        runCurrent()
        assertEquals(3, host.polls)
        advanceTimeBy(INTERVAL - 1)
        assertEquals(3, host.polls)
        advanceTimeBy(2)
        assertEquals(4, host.polls)
    }

    @Test
    fun `rapid committed stop and start cancels the pending interval and reads once per return`() = runTest {
        val host = PollingHost(backgroundScope)
        host.start(foreground = true)
        advanceTimeBy(INTERVAL - 1_000)

        host.start(foreground = false)
        runCurrent()
        host.start(foreground = true)
        runCurrent()
        // One return read; the interval that was 1 s from firing was cancelled and restarted.
        assertEquals(1, host.polls)
        advanceTimeBy(1_001)
        assertEquals(1, host.polls)

        repeat(2) {
            host.start(foreground = false)
            runCurrent()
            host.start(foreground = true)
            runCurrent()
        }
        assertEquals(3, host.polls)
        advanceTimeBy(INTERVAL + 1)
        assertEquals(4, host.polls)
    }

    @Test
    fun `a stop and start that never ran in between causes no return read`() = runTest {
        // Both changes land before the stopped start runs (as within one frame in Compose).
        val host = PollingHost(backgroundScope)
        host.start(foreground = true)
        runCurrent()

        host.start(foreground = false)
        host.start(foreground = true)
        runCurrent()
        assertEquals(0, host.polls)
        advanceTimeBy(INTERVAL + 1)
        assertEquals(1, host.polls)
    }

    @Test
    fun `an effect restart for new data while in the background keeps the return read`() = runTest {
        val host = PollingHost(backgroundScope)
        host.start(foreground = true)
        runCurrent()
        host.start(foreground = false)
        runCurrent()
        // A notification-triggered read installs new Home data: the effect restarts, still stopped.
        host.start(foreground = false)
        runCurrent()
        advanceTimeBy(30_000)
        assertEquals(0, host.polls)

        host.start(foreground = true)
        runCurrent()
        assertEquals(1, host.polls)
    }

    @Test
    fun `a read already dispatched is not cancelled by going to the background`() = runTest {
        // The poll dispatches a read owned elsewhere (the view model scope), as onPollHome does.
        var completedReads = 0
        val readScope = backgroundScope
        val host = PollingHost(backgroundScope) {
            readScope.launch {
                delay(3_000)
                completedReads += 1
            }
        }
        host.start(foreground = true)
        advanceTimeBy(INTERVAL + 1)
        assertEquals(1, host.polls)

        host.start(foreground = false)
        advanceTimeBy(10_000)
        assertEquals(1, completedReads)
        assertEquals(1, host.polls)
    }

    private class PollingHost(
        private val scope: CoroutineScope,
        private val read: () -> Unit = {},
    ) {
        private val gate = ForegroundPollingGate()
        private var job: Job? = null
        var polls = 0
            private set

        private fun poll() {
            polls += 1
            read()
        }

        fun start(foreground: Boolean) {
            job?.cancel()
            job = scope.launch {
                runForegroundPolling(foreground, gate, onReturn = ::poll) {
                    while (true) {
                        delay(INTERVAL)
                        poll()
                    }
                }
            }
        }
    }

    private companion object {
        const val INTERVAL = 5_000L
    }
}
