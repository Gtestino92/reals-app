package com.reals.app.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState

/**
 * True while the host is at least STARTED. Periodic polling loops key on it, so a composition
 * kept alive in the background (where `delay` keeps running) stops sending periodic reads; Web
 * gates its loops on page visibility the same way. Only periodic polling is gated: reads already
 * in flight, mutations, domain expiry handling and notification-triggered reads are not.
 */
@Composable
fun rememberForegroundPollingAllowed(): Boolean {
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    return state.allowsForegroundPolling()
}

/** STARTED and RESUMED poll (a dialog or permission prompt only pauses); CREATED and below do not. */
fun Lifecycle.State.allowsForegroundPolling(): Boolean = isAtLeast(Lifecycle.State.STARTED)

/**
 * Remembered by a polling screen across restarts of its polling effect: records that periodic
 * polling was suspended in the background, so the first foreground start reads once at once.
 */
class ForegroundPollingGate {
    private var suspendedInBackground = false

    /** Called when the polling effect (re)starts; true when a single return read is due. */
    fun onPollingStart(foreground: Boolean): Boolean {
        if (!foreground) {
            suspendedInBackground = true
            return false
        }
        val returnReadDue = suspendedInBackground
        suspendedInBackground = false
        return returnReadDue
    }
}

/**
 * Runs one start of a periodic polling effect. In the background it does nothing (the effect is
 * restarted when the host returns, cancelling any pending delay). In the foreground it reads once
 * via [onReturn] when the previous start was in the background, then runs [loop].
 */
suspend fun runForegroundPolling(
    foreground: Boolean,
    gate: ForegroundPollingGate,
    onReturn: () -> Unit,
    loop: suspend () -> Unit,
) {
    if (gate.onPollingStart(foreground)) onReturn()
    if (!foreground) return
    loop()
}
