package com.reals.app.ui.matchmaking

import com.reals.app.core.time.ServerClockSnapshot
import com.reals.app.data.mapper.toDomain
import com.reals.app.testutil.TestDtos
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

    // -- Entry cutoff (entryClosesAt), backend clock + monotonic elapsed time ------------------

    /** Backend clock of the Home snapshot: 18:10 at monotonic receipt time [RECEIVED_AT]. */
    private val serverClock = ServerClockSnapshot(
        serverTimeEpochMillis = millis("2026-06-20T18:10:00-03:00"),
        receivedAtElapsedRealtimeMillis = RECEIVED_AT,
    )

    /** The monotonic reading at which the backend clock reaches [serverTime]. */
    private fun elapsedAt(serverTime: String): Long = RECEIVED_AT + (millis(serverTime) - serverClock.serverTimeEpochMillis)

    /** Device wall clock after availableAt and well before the absolute expiry. */
    private val deviceNow = millis("2026-06-20T18:12:00-03:00")

    @Test
    fun `unjoined participant can enter just before the entry cutoff`() {
        val item = cutoffSecondChat(attendance = "PENDING")

        val presentation = item.secondChatHomePresentation(deviceNow, elapsedAt("2026-06-20T18:19:59.999-03:00"))

        assertEquals(SecondChatHomeState.Open, presentation?.state)
        assertTrue(presentation?.canOpenChat == true)
        assertEquals("Entrar al segundo chat", presentation?.primaryCtaLabel)
    }

    @Test
    fun `unjoined participant cannot enter exactly at the entry cutoff`() {
        val item = cutoffSecondChat(attendance = "PENDING")
        val atCutoff = elapsedAt("2026-06-20T18:20:00-03:00")

        val presentation = item.secondChatHomePresentation(deviceNow, atCutoff)

        assertEquals(SecondChatHomeState.Expired, presentation?.state)
        assertFalse(presentation?.canOpenChat == true)
        assertFalse(presentation?.canOpenPartnerProfile == true)
        assertEquals("Segundo chat vencido", presentation?.primaryCtaLabel)
        assertFalse(item.canOpenSecondChatNow(deviceNow, atCutoff))
    }

    @Test
    fun `a device clock ahead of the backend never closes the entry early`() {
        val item = cutoffSecondChat(attendance = "PENDING")
        // The device reads 18:40 (after the cutoff) while the backend clock is at 18:15.
        val presentation = item.secondChatHomePresentation(
            millis("2026-06-20T18:40:00-03:00"),
            elapsedAt("2026-06-20T18:15:00-03:00"),
        )

        assertEquals(SecondChatHomeState.Open, presentation?.state)
    }

    @Test
    fun `a device clock behind the backend never keeps the entry open`() {
        val item = cutoffSecondChat(attendance = "PENDING")
        // The device reads 18:05 (before the cutoff) while the backend clock reached 18:25.
        val presentation = item.secondChatHomePresentation(
            millis("2026-06-20T18:05:00-03:00"),
            elapsedAt("2026-06-20T18:25:00-03:00"),
        )

        assertEquals(SecondChatHomeState.Expired, presentation?.state)
        assertFalse(presentation?.canOpenChat == true)
    }

    @Test
    fun `no-show attendance and available items honor the entry cutoff`() {
        val after = elapsedAt("2026-06-20T18:30:00-03:00")

        assertFalse(cutoffSecondChat(attendance = "NO_SHOW").canOpenSecondChatNow(deviceNow, after))
        assertFalse(cutoffSecondChat(attendance = "pending", available = true).canOpenSecondChatNow(deviceNow, after))
    }

    @Test
    fun `joined participants keep the ongoing conversation after the entry cutoff`() {
        val after = elapsedAt("2026-06-20T18:30:00-03:00")

        for (attendance in listOf("ON_TIME", "LATE")) {
            val item = cutoffSecondChat(attendance = attendance, chatId = "chat-second", chatStatus = "ACTIVE")
            val presentation = item.secondChatHomePresentation(deviceNow, after)
            assertEquals(SecondChatHomeState.Open, presentation?.state)
            assertTrue(presentation?.canOpenChat == true)
        }
    }

    @Test
    fun `joined participant still closes at the absolute expiry`() {
        val item = cutoffSecondChat(attendance = "ON_TIME", chatId = "chat-second", chatStatus = "ACTIVE")

        assertFalse(item.canOpenSecondChatNow(millis("2026-06-20T20:00:00-03:00"), elapsedAt("2026-06-20T20:00:00-03:00")))
    }

    /** A backend clock reading [serverTime] at the monotonic reading [RECEIVED_AT]. */
    private fun clockAt(serverTime: String) = ServerClockSnapshot(millis(serverTime), RECEIVED_AT)

    @Test
    fun `a device clock ahead never opens an unjoined entry before availableAt`() {
        // The device reads 18:05 (after availableAt 18:00) while the backend is at 17:55.
        val item = cutoffSecondChat(attendance = "PENDING", clock = clockAt("2026-06-20T17:55:00-03:00"))

        val presentation = item.secondChatHomePresentation(millis("2026-06-20T18:05:00-03:00"), RECEIVED_AT)

        assertEquals(SecondChatHomeState.Waiting, presentation?.state)
        assertFalse(presentation?.canOpenChat == true)
        assertFalse(item.canOpenSecondChatNow(millis("2026-06-20T18:05:00-03:00"), RECEIVED_AT))
    }

    @Test
    fun `a device clock behind never delays an unjoined entry past availableAt`() {
        val elapsedFiveMinutes = RECEIVED_AT + 5 * 60_000L
        for (serverAt in listOf("2026-06-20T18:00:00-03:00", "2026-06-20T18:05:00-03:00")) {
            // The device reads 17:55 while the backend reached availableAt (equality opens).
            val item = cutoffSecondChat(attendance = "NO_SHOW", available = true, clock = clockAt(serverAt))
            assertEquals(
                SecondChatHomeState.Open,
                item.secondChatHomePresentation(millis("2026-06-20T17:55:00-03:00"), RECEIVED_AT)?.state,
            )
        }
        // Waiting until the monotonic clock carries the backend time to availableAt.
        val waiting = cutoffSecondChat(attendance = "PENDING", clock = clockAt("2026-06-20T17:55:00-03:00"))
        val device = millis("2026-06-20T17:40:00-03:00")
        assertEquals(SecondChatHomeState.Waiting, waiting.secondChatHomePresentation(device, elapsedFiveMinutes - 1)?.state)
        assertEquals(SecondChatHomeState.Open, waiting.secondChatHomePresentation(device, elapsedFiveMinutes)?.state)
    }

    @Test
    fun `an unjoined participant's absolute expiry follows the backend clock in both directions`() {
        // A cutoff after the expiry isolates the absolute-expiry gate.
        val lateCutoff = "2026-06-20T20:30:00-03:00"
        val behind = cutoffSecondChat(
            attendance = "PENDING",
            entryClosesAt = lateCutoff,
            clock = clockAt("2026-06-20T20:00:00-03:00"),
        )
        val ahead = cutoffSecondChat(
            attendance = "PENDING",
            entryClosesAt = lateCutoff,
            clock = clockAt("2026-06-20T19:59:59-03:00"),
        )

        // Device behind (19:00) while the backend reached the expiry: closed.
        val expired = behind.secondChatHomePresentation(millis("2026-06-20T19:00:00-03:00"), RECEIVED_AT)
        assertEquals(SecondChatHomeState.Expired, expired?.state)
        assertFalse(expired?.canOpenChat == true)
        // Device ahead (20:30) while the backend is before the expiry: still open.
        assertEquals(
            SecondChatHomeState.Open,
            ahead.secondChatHomePresentation(millis("2026-06-20T20:30:00-03:00"), RECEIVED_AT)?.state,
        )
    }

    @Test
    fun `joined, legacy and clockless items keep the device clock for availableAt and expiry`() {
        val backendBefore = clockAt("2026-06-20T17:55:00-03:00")
        val deviceAfterAvailable = millis("2026-06-20T18:05:00-03:00")
        val joined = cutoffSecondChat(
            attendance = "ON_TIME",
            chatId = "chat-second",
            chatStatus = "ACTIVE",
            clock = backendBefore,
        )
        val legacy = cutoffSecondChat(attendance = null, clock = backendBefore)

        assertEquals(SecondChatHomeState.Open, joined.secondChatHomePresentation(deviceAfterAvailable, RECEIVED_AT)?.state)
        assertEquals(SecondChatHomeState.Open, legacy.secondChatHomePresentation(deviceAfterAvailable, RECEIVED_AT)?.state)
        assertEquals(
            SecondChatHomeState.Expired,
            joined.secondChatHomePresentation(millis("2026-06-20T20:00:00-03:00"), RECEIVED_AT)?.state,
        )
        // An unjoined item without a backend clock never opens, and its waiting state uses the device clock.
        val clockless = cutoffSecondChat(attendance = "PENDING", clock = null)
        assertEquals(SecondChatHomeState.Preparing, clockless.secondChatHomePresentation(deviceAfterAvailable, RECEIVED_AT)?.state)
    }

    @Test
    fun `a missing or malformed cutoff or backend clock never authorizes an unjoined entry`() {
        val before = elapsedAt("2026-06-20T18:12:00-03:00")
        val unknown = listOf(
            cutoffSecondChat(attendance = "PENDING", entryClosesAt = null),
            cutoffSecondChat(attendance = "PENDING", entryClosesAt = "not-a-date"),
            cutoffSecondChat(attendance = "NO_SHOW", clock = null),
            cutoffSecondChat(attendance = "PENDING", available = true, clock = null),
        )

        for (item in unknown) {
            val presentation = item.secondChatHomePresentation(deviceNow, before)
            assertEquals(SecondChatHomeState.Preparing, presentation?.state)
            assertFalse(presentation?.canOpenChat == true)
            // The card stays visible (not reported as expired) and the partner profile stays available.
            assertTrue(presentation?.canOpenPartnerProfile == true)
            assertFalse(presentation?.canDismiss == true)
        }
        // Before availableAt it still shows the agreed time.
        assertEquals(
            SecondChatHomeState.Waiting,
            cutoffSecondChat(attendance = "PENDING", clock = null)
                .secondChatHomePresentation(millis("2026-06-20T17:50:00-03:00"), before)?.state,
        )
    }

    @Test
    fun `a missing or unknown attendance keeps the previous absolute expiry behavior`() {
        val after = elapsedAt("2026-06-20T18:30:00-03:00")

        assertTrue(cutoffSecondChat(attendance = null).canOpenSecondChatNow(deviceNow, after))
        assertTrue(cutoffSecondChat(attendance = "FUTURE_STATUS", clock = null).canOpenSecondChatNow(deviceNow, after))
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

        val presentation = readOnly.secondChatHomePresentation(
            millis("2026-06-20T21:00:00-03:00"),
            elapsedAt("2026-06-20T21:00:00-03:00"),
        )

        assertEquals(SecondChatHomeState.ReadOnly, presentation?.state)
        assertTrue(presentation?.canOpenChat == true)
    }

    @Test
    fun `a closed entry stops the availability clock`() {
        // A clock received "in the future" of any monotonic reading is frozen at its server time.
        val frozenAtCutoff = ServerClockSnapshot(millis("2026-06-20T18:20:00-03:00"), Long.MAX_VALUE / 2)
        val closed = emptyHomeScreenModel().copy(
            nextSteps = listOf(cutoffSecondChat(attendance = "PENDING", clock = frozenAtCutoff)),
        )
        val open = emptyHomeScreenModel().copy(
            nextSteps = listOf(
                cutoffSecondChat(
                    attendance = "PENDING",
                    clock = frozenAtCutoff.copy(serverTimeEpochMillis = millis("2026-06-20T18:19:59-03:00")),
                ),
            ),
        )

        assertFalse(closed.shouldPollSecondChatAvailability(deviceNow))
        assertTrue(open.shouldPollSecondChatAvailability(deviceNow))
    }

    @Test
    fun `the Home mapper carries the snapshot backend clock into second chat items`() {
        val clock = ServerClockSnapshot(serverTimeEpochMillis = 1_000L, receivedAtElapsedRealtimeMillis = 2_000L)
        val home = TestDtos.home().toDomain().copy(serverClock = clock)

        val model = HomeUiMapper().toScreenModel(home, LocalHiddenInteractions(emptySet(), emptySet()), null)

        assertEquals(clock, model.nextSteps.filterIsInstance<HomeNextStepItem.SecondChatAvailable>().single().serverClock)
    }

    private fun cutoffSecondChat(
        attendance: String?,
        chatId: String? = null,
        chatStatus: String? = null,
        entryClosesAt: String? = "2026-06-20T18:20:00-03:00",
        available: Boolean = false,
        clock: ServerClockSnapshot? = serverClock,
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
                serverClock = clock,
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
                serverClock = clock,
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

private const val RECEIVED_AT = 5_000_000L
