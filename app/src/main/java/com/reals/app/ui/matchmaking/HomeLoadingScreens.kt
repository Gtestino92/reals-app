package com.reals.app.ui.matchmaking

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.reals.app.core.network.ApiError
import com.reals.app.core.network.ErrorContext
import com.reals.app.ui.common.ApiErrorFeedbackCard
import com.reals.app.ui.common.RealsBrandDivider
import com.reals.app.ui.common.RealsBrandSeal
import com.reals.app.ui.common.SearchingDotsIndicator
import com.reals.app.ui.common.rememberForegroundPollingAllowed
import com.reals.app.ui.theme.RealsType
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

private const val SEARCHING_CHAT_TITLE = "Buscando chat"

const val SEARCHING_CHAT_BODY = "Estamos buscando alguien compatible. Cuando encontremos una persona, vas a entrar al chat automaticamente."
/**
 * The skeleton is only for a first load with nothing to show. A retry of a failed first load
 * keeps the error and its disabled retry action visible (the retry retains the error until the
 * read resolves) instead of swapping to the skeleton and back.
 */
internal fun showsInitialHomeLoading(
    screenModel: HomeScreenModel?,
    homeLoading: Boolean,
    homeError: ApiError?,
): Boolean = screenModel == null && homeLoading && homeError == null

@Composable
internal fun LoadingHomeStateScreen() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SearchingDotsIndicator()
        Text(
            text = "Cargando estado actual",
            modifier = Modifier.padding(top = 24.dp),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = "Estamos preparando tu estado actual.",
            modifier = Modifier.padding(top = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun SearchingChatScreen(
    title: String = SEARCHING_CHAT_TITLE,
    body: String = SEARCHING_CHAT_BODY,
    canCancelSearch: Boolean = true,
    homeError: ApiError?,
    accountDeleteLoading: Boolean,
    onPollHome: () -> Unit,
    onLeaveQueue: () -> Unit,
) {
    if (canCancelSearch) {
        val pollingAllowed = rememberForegroundPollingAllowed()
        var pausedInBackground by remember { mutableStateOf(false) }
        LaunchedEffect(pollingAllowed) {
            if (!pollingAllowed) {
                pausedInBackground = true
                return@LaunchedEffect
            }
            if (pausedInBackground) {
                pausedInBackground = false
                onPollHome()
            }
            while (true) {
                delay(HOME_POLL_INTERVAL_MILLIS.milliseconds)
                onPollHome()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        RealsBrandSeal(modifier = Modifier.size(58.dp))
        Spacer(modifier = Modifier.height(28.dp))
        SearchingDotsIndicator()
        Text(
            text = title,
            modifier = Modifier
                .padding(top = 34.dp)
                .fillMaxWidth(),
            style = RealsType.ScreenTitle,
            color = MaterialTheme.colorScheme.primary,
            textAlign = TextAlign.Center,
        )
        RealsBrandDivider(
            modifier = Modifier
                .padding(top = 16.dp)
                .fillMaxWidth(),
        )
        Text(
            text = body,
            modifier = Modifier
                .padding(top = 18.dp)
                .fillMaxWidth(),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        homeError?.let {
            ApiErrorFeedbackCard(
                error = it,
                context = ErrorContext.Home,
                modifier = Modifier.padding(top = 16.dp),
            )
        }
        Spacer(modifier = Modifier.height(28.dp))

        OutlinedButton(
            onClick = onLeaveQueue,
            enabled = canCancelSearch && !accountDeleteLoading,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text("Cancelar búsqueda")
        }
    }
}
