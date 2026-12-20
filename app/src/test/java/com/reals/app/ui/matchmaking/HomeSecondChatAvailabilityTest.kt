package com.reals.app.ui.matchmaking

import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeSecondChatAvailabilityTest {
    @Test
    fun `scheduled second chat opens when usable chat reference is exposed`() {
        val item = scheduledSecondChat(chatId = "chat-second", chatStatus = "AVAILABLE")

        assertTrue(item.canOpenSecondChatNow(millis("2026-06-20T18:00:00-03:00")))
    }

    @Test
    fun `scheduled second chat stays blocked before available time`() {
        val item = scheduledSecondChat()

        assertFalse(item.canOpenSecondChatNow(millis("2026-06-20T17:59:59-03:00")))
    }

    @Test
    fun `scheduled second chat closes after expiration`() {
        val item = scheduledSecondChat()

        assertFalse(item.canOpenSecondChatNow(millis("2026-06-20T20:00:00-03:00")))
    }

    @Test
    fun `available second chat can open without materialized chat inside active window`() {
        val item = HomeNextStepItem.SecondChatAvailable(
            connectionId = "connection-second",
            matchId = "match-second",
            partnerDisplayName = "Partner",
            chatId = null,
            chatStatus = null,
            availableAt = "2026-06-20T18:00:00-03:00",
            expiresAt = "2026-06-20T20:00:00-03:00",
            durationMinutes = 120,
        )

        val presentation = item.secondChatHomePresentation(millis("2026-06-20T18:30:00-03:00"))

        assertTrue(item.canOpenSecondChatNow(millis("2026-06-20T18:30:00-03:00")))
        assertEquals(SecondChatHomeState.Open, presentation?.state)
        assertEquals("Entrar al segundo chat", presentation?.primaryCtaLabel)
        assertTrue(presentation?.canOpenPartnerProfile == true)
    }

    @Test
    fun `scheduled second chat keeps profile visible before available without chat reference`() {
        val presentation = scheduledSecondChat()
            .secondChatHomePresentation(millis("2026-06-20T17:59:59-03:00"))

        assertEquals(SecondChatHomeState.Waiting, presentation?.state)
        assertTrue(presentation?.canOpenPartnerProfile == true)
    }

    @Test
    fun `scheduled second chat keeps profile visible exactly at available without chat reference`() {
        val presentation = scheduledSecondChat()
            .secondChatHomePresentation(millis("2026-06-20T18:00:00-03:00"))

        assertEquals(SecondChatHomeState.Open, presentation?.state)
        assertTrue(presentation?.canOpenPartnerProfile == true)
    }

    @Test
    fun `scheduled second chat keeps profile visible after available without chat reference`() {
        val presentation = scheduledSecondChat()
            .secondChatHomePresentation(millis("2026-06-20T18:30:00-03:00"))

        assertEquals(SecondChatHomeState.Open, presentation?.state)
        assertTrue(presentation?.canOpenPartnerProfile == true)
    }

    @Test
    fun `scheduled second chat keeps profile visible after active chat reference appears`() {
        val presentation = scheduledSecondChat(chatId = "chat-second", chatStatus = "ACTIVE")
            .secondChatHomePresentation(millis("2026-06-20T18:30:00-03:00"))

        assertEquals(SecondChatHomeState.Open, presentation?.state)
        assertTrue(presentation?.canOpenPartnerProfile == true)
    }

    @Test
    fun `scheduled second chat hides profile at expiration`() {
        val presentation = scheduledSecondChat()
            .secondChatHomePresentation(millis("2026-06-20T20:00:00-03:00"))

        assertEquals(SecondChatHomeState.Expired, presentation?.state)
        assertFalse(presentation?.canOpenPartnerProfile == true)
    }

    @Test
    fun `explicit expired second chat cannot open profile or chat and has no cta`() {
        val item = HomeNextStepItem.SecondChatExpired(
            connectionId = "connection-second",
            matchId = "match-second",
            partnerDisplayName = "Partner",
            chatId = null,
            chatStatus = null,
            availableAt = "2026-06-20T18:00:00-03:00",
            entryClosesAt = "2026-06-20T18:20:00-03:00",
            expiresAt = "2026-06-20T20:00:00-03:00",
            durationMinutes = 120,
            myAttendanceStatus = "NO_SHOW",
        )

        val presentation = item.secondChatHomePresentation(millis("2026-06-20T18:21:00-03:00"))

        assertEquals(SecondChatHomeState.Expired, presentation?.state)
        assertFalse(presentation?.canOpenChat == true)
        assertFalse(presentation?.canOpenPartnerProfile == true)
        assertTrue(presentation?.canDismiss == true)
        assertNull(presentation?.primaryCtaLabel)
    }

    @Test
    fun `read only second chat closes after read only window`() {
        val item = HomeNextStepItem.SecondChatReadOnly(
            connectionId = "connection-second",
            matchId = "match-second",
            partnerDisplayName = "Partner",
            chatId = "chat-second",
            chatStatus = "EXPIRED",
            availableAt = "2026-06-20T18:00:00-03:00",
            expiresAt = "2026-06-20T20:00:00-03:00",
            readOnlyUntil = "2026-06-21T20:00:00-03:00",
            durationMinutes = 120,
        )

        assertTrue(item.canOpenSecondChatNow(millis("2026-06-21T19:59:59-03:00")))
        assertFalse(item.canOpenSecondChatNow(millis("2026-06-21T20:00:00-03:00")))
    }

    @Test
    fun `read only second chat omits primary cta after read only window`() {
        val item = HomeNextStepItem.SecondChatReadOnly(
            connectionId = "connection-second",
            matchId = "match-second",
            partnerDisplayName = "Partner",
            chatId = "chat-second",
            chatStatus = "EXPIRED",
            availableAt = "2026-06-20T18:00:00-03:00",
            expiresAt = "2026-06-20T20:00:00-03:00",
            readOnlyUntil = "2026-06-21T20:00:00-03:00",
            durationMinutes = 120,
        )

        val presentation = item.secondChatHomePresentation(millis("2026-06-21T20:00:00-03:00"))

        assertEquals(SecondChatHomeState.ReadOnlyEnded, presentation?.state)
        assertFalse(presentation?.canOpenChat == true)
        assertTrue(presentation?.canDismiss == true)
        assertNull(presentation?.primaryCtaLabel)
    }

    // -- Entry cutoff (entryClosesAt) -------------------------------------------------------

    @Test
    fun `unjoined participant can enter just before the entry cutoff`() {
        val item = cutoffSecondChat(attendance = "PENDING")

        val presentation = item.secondChatHomePresentation(millis("2026-06-20T18:19:59.999-03:00"))

        assertEquals(SecondChatHomeState.Open, presentation?.state)
        assertTrue(presentation?.canOpenChat == true)
        assertEquals("Entrar al segundo chat", presentation?.primaryCtaLabel)
    }

    @Test
    fun `unjoined participant cannot enter exactly at the entry cutoff`() {
        val item = cutoffSecondChat(attendance = "PENDING")

        val presentation = item.secondChatHomePresentation(millis("2026-06-20T18:20:00-03:00"))

        assertEquals(SecondChatHomeState.Expired, presentation?.state)
        assertFalse(presentation?.canOpenChat == true)
        assertFalse(presentation?.canOpenPartnerProfile == true)
        assertEquals("Segundo chat vencido", presentation?.primaryCtaLabel)
        assertEquals("La ventana para entrar terminó.", item.homeNextStepBody(millis("2026-06-20T18:20:00-03:00")))
    }

    @Test
    fun `no-show attendance and available items honor the entry cutoff`() {
        val now = millis("2026-06-20T18:30:00-03:00")

        assertFalse(cutoffSecondChat(attendance = "NO_SHOW").canOpenSecondChatNow(now))
        assertFalse(cutoffSecondChat(attendance = "pending", available = true).canOpenSecondChatNow(now))
    }

    @Test
    fun `joined participants keep the ongoing conversation after the entry cutoff`() {
        val now = millis("2026-06-20T18:30:00-03:00")

        for (attendance in listOf("ON_TIME", "LATE")) {
            val item = cutoffSecondChat(attendance = attendance, chatId = "chat-second", chatStatus = "ACTIVE")
            val presentation = item.secondChatHomePresentation(now)
            assertEquals(SecondChatHomeState.Open, presentation?.state)
            assertTrue(presentation?.canOpenChat == true)
        }
    }

    @Test
    fun `joined participant still closes at the absolute expiry`() {
        val item = cutoffSecondChat(attendance = "ON_TIME", chatId = "chat-second", chatStatus = "ACTIVE")

        assertFalse(item.canOpenSecondChatNow(millis("2026-06-20T20:00:00-03:00")))
    }

    @Test
    fun `missing unknown or malformed cutoff data keeps the absolute expiry behavior`() {
        val now = millis("2026-06-20T18:30:00-03:00")

        assertTrue(cutoffSecondChat(attendance = null).canOpenSecondChatNow(now))
        assertTrue(cutoffSecondChat(attendance = "FUTURE_STATUS").canOpenSecondChatNow(now))
        assertTrue(cutoffSecondChat(attendance = "PENDING", entryClosesAt = null).canOpenSecondChatNow(now))
        assertTrue(cutoffSecondChat(attendance = "PENDING", entryClosesAt = "not-a-date").canOpenSecondChatNow(now))
    }

    @Test
    fun `entry cutoff never affects explicit expired or read only history`() {
        val readOnly = HomeNextStepItem.SecondChatReadOnly(
            connectionId = "connection-second",
            matchId = "match-second",
            partnerDisplayName = "Partner",
            chatId = "chat-second",
            chatStatus = "EXPIRED",
            availableAt = "2026-06-20T18:00:00-03:00",
            expiresAt = "2026-06-20T20:00:00-03:00",
            readOnlyUntil = "2026-06-21T20:00:00-03:00",
            durationMinutes = 120,
            entryClosesAt = "2026-06-20T18:20:00-03:00",
            myAttendanceStatus = "PENDING",
        )

        val presentation = readOnly.secondChatHomePresentation(millis("2026-06-20T21:00:00-03:00"))

        assertEquals(SecondChatHomeState.ReadOnly, presentation?.state)
        assertTrue(presentation?.canOpenChat == true)
    }

    @Test
    fun `a closed entry stops the availability clock`() {
        val model = emptyHomeScreenModel().copy(nextSteps = listOf(cutoffSecondChat(attendance = "PENDING")))

        assertFalse(model.shouldPollSecondChatAvailability(millis("2026-06-20T18:20:00-03:00")))
    }

    private fun cutoffSecondChat(
        attendance: String?,
        chatId: String? = null,
        chatStatus: String? = null,
        entryClosesAt: String? = "2026-06-20T18:20:00-03:00",
        available: Boolean = false,
    ): HomeNextStepItem =
        if (available) {
            HomeNextStepItem.SecondChatAvailable(
                connectionId = "connection-second",
                matchId = "match-second",
                partnerDisplayName = "Partner",
                chatId = chatId,
                chatStatus = chatStatus,
                availableAt = "2026-06-20T18:00:00-03:00",
                expiresAt = "2026-06-20T20:00:00-03:00",
                durationMinutes = 120,
                entryClosesAt = entryClosesAt,
                myAttendanceStatus = attendance,
            )
        } else {
            HomeNextStepItem.SecondChatScheduled(
                connectionId = "connection-second",
                matchId = "match-second",
                partnerDisplayName = "Partner",
                chatId = chatId,
                chatStatus = chatStatus,
                availableAt = "2026-06-20T18:00:00-03:00",
                expiresAt = "2026-06-20T20:00:00-03:00",
                durationMinutes = 120,
                entryClosesAt = entryClosesAt,
                myAttendanceStatus = attendance,
            )
        }

    private fun scheduledSecondChat(
        chatId: String? = null,
        chatStatus: String? = null,
    ): HomeNextStepItem.SecondChatScheduled =
        HomeNextStepItem.SecondChatScheduled(
            connectionId = "connection-second",
            matchId = "match-second",
            partnerDisplayName = "Partner",
            chatId = chatId,
            chatStatus = chatStatus,
            availableAt = "2026-06-20T18:00:00-03:00",
            expiresAt = "2026-06-20T20:00:00-03:00",
            durationMinutes = 120,
        )

    private fun millis(value: String): Long =
        OffsetDateTime.parse(value).toInstant().toEpochMilli()
}
