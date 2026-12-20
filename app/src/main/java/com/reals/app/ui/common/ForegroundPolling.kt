package com.reals.app.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState

/**
 * True while the host is at least STARTED. Polling loops key on it, so a composition kept
 * alive in the background (where `delay` keeps running) stops sending reads; Web gates its
 * loops on page visibility the same way. Each loop decides whether to read once on return.
 */
@Composable
fun rememberForegroundPollingAllowed(): Boolean {
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    return state.isAtLeast(Lifecycle.State.STARTED)
}
