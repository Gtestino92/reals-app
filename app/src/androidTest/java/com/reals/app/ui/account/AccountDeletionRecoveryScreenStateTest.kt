package com.reals.app.ui.account

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reals.app.core.network.ApiError
import com.reals.app.domain.model.BackendUser
import com.reals.app.domain.model.BackendUserStatus
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccountDeletionRecoveryScreenStateTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun finalizedDeletionLeavesOnlyKeepDeletionEnabled() {
        setScreen(
            error = ApiError.Backend(410, "ACCOUNT_DELETION_FINALIZED", "ACCOUNT_DELETION_FINALIZED", ""),
        )

        composeRule.onNodeWithText("Reactivar cuenta").assertIsNotEnabled()
        composeRule.onNodeWithText("Eliminar definitivamente ahora").assertIsNotEnabled()
        composeRule.onNodeWithText("Mantener eliminación").assertIsEnabled()
    }

    @Test
    fun transientErrorKeepsRecoveryActionsEnabled() {
        setScreen(error = ApiError.Network("offline"))

        composeRule.onNodeWithText("Reactivar cuenta").assertIsEnabled()
        composeRule.onNodeWithText("Eliminar definitivamente ahora").assertIsEnabled()
        composeRule.onNodeWithText("Mantener eliminación").assertIsEnabled()
    }

    private fun setScreen(error: ApiError?) {
        composeRule.setContent {
            MaterialTheme {
                AccountDeletionRecoveryScreen(
                    user = deletedUser,
                    reactivating = false,
                    finalizingDeletion = false,
                    error = error,
                    onReactivate = {},
                    onKeepDeletion = {},
                    onFinalizeDeletion = {},
                )
            }
        }
    }

    private val deletedUser = BackendUser(
        id = "user-1",
        email = "user@example.com",
        status = BackendUserStatus.Deleted,
        deletedAt = "2026-08-11T21:00:00Z",
        deletionFinalizesAt = "2026-09-10T21:00:00Z",
        passwordManagementAllowed = true,
        createdAt = "2026-01-01T00:00:00Z",
    )
}
