package com.reals.app.ui.account

import com.reals.app.core.network.ApiError
import org.junit.Assert.assertEquals
import org.junit.Test

class AccountDeletionRecoveryScreenTest {
    @Test
    fun `recovery actions are busy while reactivating or finalizing`() {
        assertEquals(false, accountDeletionRecoveryActionsBusy(reactivating = false, finalizingDeletion = false))
        assertEquals(true, accountDeletionRecoveryActionsBusy(reactivating = true, finalizingDeletion = false))
        assertEquals(true, accountDeletionRecoveryActionsBusy(reactivating = false, finalizingDeletion = true))
    }

    @Test
    fun `recovery writes stay blocked after a finalized deletion response`() {
        val finalized = ApiError.Backend(410, "ACCOUNT_DELETION_FINALIZED", "ACCOUNT_DELETION_FINALIZED", "")
        val transient = ApiError.Network("offline")

        assertEquals(true, accountDeletionRecoveryWritesBlocked(false, false, finalized))
        assertEquals(false, accountDeletionRecoveryWritesBlocked(false, false, transient))
        assertEquals(false, accountDeletionRecoveryWritesBlocked(false, false, null))
        assertEquals(true, accountDeletionRecoveryWritesBlocked(true, false, null))
    }

    @Test
    fun `permanent deletion button text reflects finalization progress`() {
        assertEquals("Eliminar definitivamente ahora", permanentDeletionButtonText(false))
        assertEquals("Eliminando definitivamente...", permanentDeletionButtonText(true))
    }
}
