package com.gw7.netbridge

import com.gw7.netbridge.LinkPowerFrame as Frame
import com.gw7.netbridge.LinkPowerGear.ACTIVE_BURST
import com.gw7.netbridge.LinkPowerGear.DOZE_SLEEP
import com.gw7.netbridge.LinkPowerGear.INTERACTIVE_BALANCED
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPowerGovernorTest {
    @Test
    fun exactWireVectorsAndMalformedFrames() {
        val epoch = 0xfedcba98L
        val seq = 0x1234
        val cases = listOf(
            Frame(ACTIVE_BURST, epoch, seq, LinkPowerBody.Hello(0x0f)) to "d7 01 01 00 98 ba dc fe 34 12 0f",
            Frame(INTERACTIVE_BALANCED, epoch, seq, LinkPowerBody.Caps(0x1f)) to "d7 01 02 01 98 ba dc fe 34 12 1f",
            Frame(DOZE_SLEEP, epoch, seq, LinkPowerBody.Intent(LinkPowerReason.DOZE_IDLE)) to
                "d7 01 03 02 98 ba dc fe 34 12 03",
            Frame(DOZE_SLEEP, epoch, seq, LinkPowerBody.Ack(LinkPowerType.INTENT, LinkPowerAckResult.ACCEPTED)) to
                "d7 01 04 02 98 ba dc fe 34 12 03 00",
            Frame(DOZE_SLEEP, epoch, seq, LinkPowerBody.Obs(1, 0x85, 0x0123, 0xffff, 0x0234)) to
                "d7 01 05 02 98 ba dc fe 34 12 01 85 23 01 ff ff 34 02",
            Frame(ACTIVE_BURST, epoch, seq, LinkPowerBody.Wake(LinkPowerReason.CALL)) to
                "d7 01 06 00 98 ba dc fe 34 12 08"
        )
        for ((frame, hex) in cases) {
            val expected = hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()
            val encoded = LinkPowerProtocol.encode(frame)
            assertArrayEquals(expected, encoded)
            assertEquals(frame, LinkPowerProtocol.decode(expected))
            assertNull(LinkPowerProtocol.decode(expected.copyOf(expected.size - 1)))
            assertNull(LinkPowerProtocol.decode(expected + 0.toByte()))
            assertNull(LinkPowerProtocol.decode(expected.copyOf().apply { this[0] = 0 }))
            assertNull(LinkPowerProtocol.decode(expected.copyOf().apply { this[1] = 2 }))
        }
    }

    @Test
    fun helloStartsLegacyUntilMatchingCapsAndReconnectChangesEpoch() = with(Link()) {
        start()
        assertEquals(Frame(ACTIVE_BURST, 100, 1, LinkPowerBody.Hello(0x1f)), frames.single())
        assertFalse(governor.isAdaptiveActive)
        governor.onFrame(Frame(ACTIVE_BURST, 99, 1, LinkPowerBody.Caps(0x0f)))
        advance(LinkPowerGovernor.CAPS_TIMEOUT_MS - 1)
        assertEquals(1, frames.size)
        assertFalse(governor.isAdaptiveActive)
        activate()
        assertTrue(governor.isAdaptiveActive)
        governor.onDisconnected()
        assertFalse(governor.isAdaptiveActive)
        assertTrue(tasks.isEmpty())
        start()
        assertEquals(Frame(ACTIVE_BURST, 101, 1, LinkPowerBody.Hello(0x1f)), frames.last())
    }

    @Test
    fun firstCapsReportsLatestSuccessfulIntervalOnlyOncePerEpoch() = with(Link()) {
        start()
        governor.onConnectionUpdated(24, 0, 400, 0)
        governor.onConnectionUpdated(12, 0, 500, 0)
        governor.onConnectionUpdated(0, 0xffff, 0, 26)
        assertEquals(1, frames.size)
        activate()
        val observation = LinkPowerBody.Obs(1, 0, 12, 0, 500)
        assertEquals(Frame(ACTIVE_BURST, 100, 2, observation), frames.last())
        activate()
        assertEquals(1, frames.count { it.type == LinkPowerType.OBS })
        governor.onGattServicesChanged()
        activate()
        assertEquals(Frame(ACTIVE_BURST, 101, 2, observation), frames.last())
        governor.onDisconnected()
        start()
        activate()
        assertEquals(2, frames.count { it.type == LinkPowerType.OBS })
    }

    @Test
    fun capsDoesNotReplayInvalidOrUnnegotiatedObservations() = with(Link()) {
        start()
        governor.onConnectionUpdated(0, 0, 0, 0)
        activate()
        governor.onGattServicesChanged()
        governor.onConnectionUpdated(12, 0, 500, 0)
        activate(LinkPowerProtocol.FLAG_ADAPTIVE_CONTROL_V1)
        assertTrue(frames.none { it.type == LinkPowerType.OBS })
    }

    @Test
    fun initialHighRequestRetriesWithoutCapsOrControllerCallback() = with(Link()) {
        start()
        assertEquals(listOf(ACTIVE_BURST.androidPriority), priorities)

        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertFalse(governor.isAdaptiveActive)
        assertEquals(List(2) { ACTIVE_BURST.androidPriority }, priorities)
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(LinkPowerGovernor.CAPS_TIMEOUT_MS)
        assertEquals(List(2) { ACTIVE_BURST.androidPriority }, priorities)
    }

    @Test
    fun rollbackWakeExitsAdaptiveModeAndRequestsHighFromSleep() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleep = lastIntent(DOZE_SLEEP)
        ack(sleep)
        val sent = frames.size

        governor.onFrame(sleep.copy(gear = ACTIVE_BURST, body = LinkPowerBody.Wake(LinkPowerReason.ROLLBACK)))

        assertFalse(governor.isAdaptiveActive)
        assertFalse(states.last())
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
        assertTrue(governor.shouldSuppressLegacyInterval(36))
        assertFalse(governor.shouldSuppressLegacyInterval(12))
        assertFalse(governor.shouldSuppressLegacyInterval(36))

        val countAfterRestore = priorities.size
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(countAfterRestore + 1, priorities.size)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
        governor.onConnectionUpdated(12, 0, 500, 0)
        assertTrue(tasks.isEmpty())
        advance(60_000)
        assertEquals(countAfterRestore + 1, priorities.size)
        assertEquals(sent, frames.size)
    }

    @Test
    fun enteringSleepClearsPeripheralBackoffBeforeRollbackWithoutConfirmation() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES * LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        repeat(2) { governor.onConnectionUpdated(0, 0, 0, 26) }
        advance(LinkPowerGovernor.HOLD_BURST_MS - now)
        val sleep = lastIntent(DOZE_SLEEP)
        ack(sleep)
        assertEquals(DOZE_SLEEP.androidPriority, priorities.last())

        val count = priorities.size
        governor.onFrame(sleep.copy(body = LinkPowerBody.Wake(LinkPowerReason.ROLLBACK)))
        assertFalse(governor.isAdaptiveActive)
        assertEquals(count + 1, priorities.size)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(count + 2, priorities.size)
    }

    @Test
    fun confirmedSleepClearsPeripheralBackoffEvenWithoutALocalSleepRequest() = with(Link()) {
        start()
        activate()
        advance(LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES * LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        repeat(2) { governor.onConnectionUpdated(0, 0, 0, 26) }
        governor.onConnectionUpdated(96, 2, 500, 0)

        val count = priorities.size
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(count + 1, priorities.size)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
    }

    @Test
    fun rejectedCapsCancelsPendingDownshiftAndReturnsToLegacy() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleep = lastIntent(DOZE_SLEEP)
        val sent = frames.size
        val priorityCount = priorities.size

        activate(flags = 0x0e)
        governor.onConnectionUpdated(12, 0, 500, 0)
        assertTrue(governor.shouldSuppressLegacyInterval(36))
        advance(4_999)
        assertTrue(governor.shouldSuppressLegacyInterval(36))
        advance(1)
        assertFalse(governor.shouldSuppressLegacyInterval(36))
        ack(sleep)
        activate()
        advance(60_000)

        assertFalse(governor.isAdaptiveActive)
        assertFalse(states.last())
        assertFalse(governor.isFrameCurrent(sleep))
        assertEquals(priorityCount + 1, priorities.size)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
        assertTrue(tasks.isEmpty())
        assertEquals(sent, frames.size)
    }

    @Test
    fun rejectedEpochRetriesUpToMaxRetriesBeforeFallingBack() = with(Link()) {
        start(deepIdle = true)
        governor.onConnectionUpdated(12, 0, 500, 0)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val first = lastIntent(DOZE_SLEEP)
        ack(first, LinkPowerAckResult.REJECTED_EPOCH)
        val retry1 = frames.last()
        assertEquals(LinkPowerType.HELLO, retry1.type)
        assertTrue(first.epoch != retry1.epoch)
        assertFalse(governor.isAdaptiveActive)
        assertFalse(governor.isFrameCurrent(first))
        assertEquals(listOf(now + LinkPowerGovernor.CAPS_TIMEOUT_MS), tasks.values.map { it.first })

        governor.onFrame(retry1.copy(body = LinkPowerBody.Ack(LinkPowerType.HELLO, LinkPowerAckResult.REJECTED_EPOCH)))
        val retry2 = frames.last()
        assertEquals(LinkPowerType.HELLO, retry2.type)
        assertTrue(retry1.epoch != retry2.epoch)

        governor.onFrame(retry2.copy(body = LinkPowerBody.Ack(LinkPowerType.HELLO, LinkPowerAckResult.REJECTED_EPOCH)))
        val retry3 = frames.last()
        assertEquals(LinkPowerType.HELLO, retry3.type)
        assertTrue(retry2.epoch != retry3.epoch)

        governor.onFrame(retry3.copy(body = LinkPowerBody.Ack(LinkPowerType.HELLO, LinkPowerAckResult.REJECTED_EPOCH)))
        assertFalse(governor.isAdaptiveActive)
        assertFalse(states.last())
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
        assertTrue(tasks.isEmpty())
        assertEquals(4, frames.count { it.type == LinkPowerType.HELLO })
        assertTrue(governor.shouldSuppressLegacyInterval(36))

        start(deepIdle = true)
        assertFalse(governor.shouldSuppressLegacyInterval(36))
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP), LinkPowerAckResult.REJECTED_EPOCH)
        assertEquals(6, frames.count { it.type == LinkPowerType.HELLO })
    }

    @Test
    fun obsRejectedEpochRestartsEpochAndSuccessfulCapsResetsRetryBudget() = with(Link()) {
        start(deepIdle = true)
        activate(flags = 0x1f)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))

        governor.onConnectionUpdated(96, 2, 500, 0)
        val obs = frames.last { it.type == LinkPowerType.OBS }
        governor.onFrame(obs.copy(body = LinkPowerBody.Ack(LinkPowerType.OBS, LinkPowerAckResult.REJECTED_EPOCH)))
        val renegotiated = frames.last()
        assertEquals(LinkPowerType.HELLO, renegotiated.type)
        assertTrue(obs.epoch != renegotiated.epoch)
        assertFalse(governor.isAdaptiveActive)

        // Successful Caps resets epochNegotiationRetries back to 0.
        activate(flags = 0x1f)
        advance(LinkPowerGovernor.FLAP_INTERVAL_MS)
        val freshIntent = lastIntent(DOZE_SLEEP)
        assertEquals(renegotiated.epoch, freshIntent.epoch)
        ack(freshIntent, LinkPowerAckResult.REJECTED_EPOCH)
        assertEquals(LinkPowerType.HELLO, frames.last().type)
        assertTrue(frames.last().epoch != freshIntent.epoch)

        repeat(LinkPowerGovernor.MAX_EPOCH_NEGOTIATION_RETRIES - 1) {
            val currentHello = frames.last { it.type == LinkPowerType.HELLO }
            governor.onFrame(
                currentHello.copy(body = LinkPowerBody.Ack(LinkPowerType.HELLO, LinkPowerAckResult.REJECTED_EPOCH))
            )
            assertEquals(LinkPowerType.HELLO, frames.last().type)
            assertTrue(frames.last().epoch != currentHello.epoch)
        }
        val finalHello = frames.last()
        governor.onFrame(finalHello.copy(body = LinkPowerBody.Ack(LinkPowerType.HELLO, LinkPowerAckResult.REJECTED_EPOCH)))
        assertEquals(finalHello, frames.last())
        assertFalse(governor.isAdaptiveActive)
    }

    @Test
    fun screenOnImmediatelyRequestsHighAndCancelsAnInFlightSleep() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleep = lastIntent(DOZE_SLEEP)
        val before = priorities.size
        governor.notifyActivity(LinkPowerReason.SCREEN_ON)
        assertEquals(before + 1, priorities.size)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.SCREEN_ON), lastIntent(ACTIVE_BURST).body)
        ack(sleep)
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(7_999)
        assertEquals(before + 1, priorities.size)
        assertEquals(ACTIVE_BURST, governor.gear)
    }

    @Test
    fun interactiveWatchKeepsHighPriorityUntilScreenOff() = with(Link()) {
        start()
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(60_000)

        assertTrue(frames.none { it.type == LinkPowerType.INTENT })
        assertEquals(listOf(ACTIVE_BURST.androidPriority), priorities)

        governor.onPowerState(isInteractive = false, isDeepIdle = false)
        advance(LinkPowerGovernor.IDLE_TO_SLEEP_DELAY_MS)
        ack(lastIntent(DOZE_SLEEP))
        assertEquals(DOZE_SLEEP, governor.gear)
    }

    @Test
    fun deepDozeSuppressesLocalAndPeerTrafficWakes() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleep = lastIntent(DOZE_SLEEP)
        ack(sleep)
        governor.onConnectionUpdated(96, 2, 500, 0)
        val frameCount = frames.size
        val priorityCount = priorities.size
        governor.onFrame(sleep.copy(body = LinkPowerBody.Wake(LinkPowerReason.V1_TRAFFIC)))
        governor.notifyActivity(LinkPowerReason.V1_TRAFFIC)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        assertEquals(DOZE_SLEEP, governor.gear)
        assertEquals(frameCount, frames.size)
        assertEquals(priorityCount, priorities.size)
    }

    @Test
    fun repeatedTrafficWakeKeepsScreenOffTransferInBurstWithoutRepeatingIntent() = with(Link()) {
        start(interactive = false)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleep = lastIntent(DOZE_SLEEP)
        ack(sleep)
        governor.onConnectionUpdated(96, 2, 500, 0)
        val wake = sleep.copy(
            gear = ACTIVE_BURST,
            body = LinkPowerBody.Wake(LinkPowerReason.V1_TRAFFIC)
        )
        governor.onFrame(wake)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.V1_TRAFFIC), lastIntent(ACTIVE_BURST).body)
        governor.onConnectionUpdated(12, 0, 500, 0)
        val frameCount = frames.size
        val priorityCount = priorities.size

        repeat(20) {
            advance(2_000)
            governor.onFrame(wake)
        }
        advance(LinkPowerGovernor.HOLD_BURST_MS - 1)
        assertEquals(frameCount, frames.size)
        assertEquals(priorityCount, priorities.size)
        assertEquals(ACTIVE_BURST, governor.gear)

        advance(1)
        assertEquals(frameCount + 1, frames.size)
        ack(lastIntent(DOZE_SLEEP))
        assertEquals(DOZE_SLEEP, governor.gear)
    }

    @Test
    fun fastConfirmationStopsRetriesWithoutReplenishingTheBudgetDuringContinuousDemand() = with(Link()) {
        start()
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        assertEquals(ACTIVE_BURST, governor.gear)

        governor.onConnectionUpdated(24, 0, 500, 0)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(30f, governor.observedIntervalMs)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS - 1)
        assertEquals(listOf(ACTIVE_BURST.androidPriority), priorities)

        advance(1)
        governor.onConnectionUpdated(0, 0, 0, 26)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(List(3) { ACTIVE_BURST.androidPriority }, priorities)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(List(4) { ACTIVE_BURST.androidPriority }, priorities)
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(60_000)
        assertEquals(List(4) { ACTIVE_BURST.androidPriority }, priorities)

        governor.onConnectionUpdated(24, 0, 500, 0)
        advance(LinkPowerGovernor.SLOW_BURST_PRIORITY_RETRY_MS - 1)
        assertEquals(List(4) { ACTIVE_BURST.androidPriority }, priorities)
        advance(1)
        assertEquals(List(5) { ACTIVE_BURST.androidPriority }, priorities)
    }

    @Test
    fun missingBurstConfirmationKeepsSlowRetriesDuringContinuousTraffic() = with(Link()) {
        start(interactive = false)
        activate()
        val wake = frames.last().copy(body = LinkPowerBody.Wake(LinkPowerReason.V1_TRAFFIC))
        repeat(4) {
            advance(2_000)
            governor.onFrame(wake)
        }
        val fastCount = 1 + LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES
        assertEquals(List(fastCount) { ACTIVE_BURST.androidPriority }, priorities)

        val firstSlowRetryAt = LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES * LinkPowerGovernor.BURST_PRIORITY_RETRY_MS +
            LinkPowerGovernor.SLOW_BURST_PRIORITY_RETRY_MS
        advance(firstSlowRetryAt - now - 1)
        assertEquals(fastCount, priorities.size)
        advance(1)
        assertEquals(fastCount + 1, priorities.size)

        for (wakeAt in 10_000L..18_000L step 2_000L) {
            advance(wakeAt - now)
            governor.onFrame(wake)
        }
        assertEquals(List(fastCount + 2) { ACTIVE_BURST.androidPriority }, priorities)
        advance(firstSlowRetryAt + 2 * LinkPowerGovernor.SLOW_BURST_PRIORITY_RETRY_MS - now - 1)
        assertEquals(fastCount + 2, priorities.size)
        advance(1)
        assertEquals(fastCount + 3, priorities.size)

        governor.onConnectionUpdated(12, 0, 500, 0)
        for (wakeAt in 20_000L..38_000L step 2_000L) {
            advance(wakeAt - now)
            governor.onFrame(wake)
        }
        assertEquals(List(fastCount + 3) { ACTIVE_BURST.androidPriority }, priorities)
        assertEquals(15f, governor.observedIntervalMs)
        assertEquals(0, governor.observedLatency)
        assertTrue(frames.none { it.type == LinkPowerType.INTENT })
    }

    @Test
    fun classicActivityPreservesTheExhaustedFastRetryBudget() = with(Link()) {
        start()
        activate()
        advance(LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES * LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(1 + LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES, priorities.size)

        governor.setClassicRfcommActive(true)
        val countDuringClassic = priorities.size
        advance(LinkPowerGovernor.SLOW_BURST_PRIORITY_RETRY_MS)
        assertEquals(countDuringClassic + 1, priorities.size)

        governor.setClassicRfcommActive(false)
        advance(LinkPowerGovernor.SLOW_BURST_PRIORITY_RETRY_MS - 1)
        assertEquals(countDuringClassic + 1, priorities.size)
        advance(1)
        assertEquals(countDuringClassic + 2, priorities.size)
        assertTrue(priorities.all { it == ACTIVE_BURST.androidPriority })
    }

    @Test
    fun twoPeripheralRejectionsBackOffEvenWhenTheRawObservationLooksFast() = with(Link()) {
        start()
        activate(flags = 0x07)
        governor.onConnectionUpdated(24, 0, 500, 0)
        governor.onConnectionUpdated(0, 0, 0, 26)
        assertEquals(LinkPowerBody.Obs(1, 26, 0, 0, 0), frames.last().body)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(2, priorities.size)

        governor.onConnectionUpdated(12, 0, 420, 26)
        assertEquals(LinkPowerBody.Obs(1, 26, 12, 0, 420), frames.last().body)
        assertEquals(30f, governor.observedIntervalMs)
        assertEquals(0, governor.observedLatency)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        governor.onFrame(frames.last().copy(body = LinkPowerBody.Wake(LinkPowerReason.AMS_MEDIA)))
        advance(LinkPowerGovernor.PERIPHERAL_REJECTED_RETRY_MS - LinkPowerGovernor.BURST_PRIORITY_RETRY_MS - 1)
        assertEquals(2, priorities.size)
        advance(1)
        assertEquals(3, priorities.size)

        governor.onConnectionUpdated(12, 1, 500, 0)
        advance(LinkPowerGovernor.PERIPHERAL_REJECTED_RETRY_MS - 1)
        assertEquals(3, priorities.size)
        advance(1)
        assertEquals(4, priorities.size)

        governor.onConnectionUpdated(12, 0, 500, 0)
        assertTrue(tasks.isEmpty())
        advance(LinkPowerGovernor.PERIPHERAL_REJECTED_RETRY_MS)
        assertEquals(4, priorities.size)
        governor.onConnectionUpdated(24, 0, 500, 0)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(5, priorities.size)
    }

    @Test
    fun screenOffMigratesTheLastFastRetryAtItsOriginalDeadline() = with(Link()) {
        start()
        activate()
        val fast = LinkPowerGovernor.BURST_PRIORITY_RETRY_MS
        advance((LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES - 1) * fast)
        val originalDeadline = now + fast
        advance(fast - 250)
        val requests = priorities.size

        governor.onPowerState(isInteractive = false, isDeepIdle = false)
        assertEquals(listOf(originalDeadline), wakeupDeadlines)
        advance(249)
        assertEquals(requests, priorities.size)
        advance(1)
        assertEquals(requests + 1, priorities.size)
        val slowDeadline = originalDeadline + LinkPowerGovernor.SLOW_BURST_PRIORITY_RETRY_MS
        assertEquals(listOf(originalDeadline, slowDeadline), wakeupDeadlines)
    }

    @Test
    fun screenOnClearsPeripheralRejectionBackoffAndRestartsFastRetries() = with(Link()) {
        start(interactive = false)
        activate()
        repeat(2) { governor.onConnectionUpdated(0, 0, 0, 26) }
        val oldDeadline = wakeupDeadlines.last()
        assertEquals(now + LinkPowerGovernor.PERIPHERAL_REJECTED_RETRY_MS, oldDeadline)

        val count = priorities.size
        governor.onPowerState(isInteractive = true, isDeepIdle = false)
        assertEquals(count + 1, priorities.size)
        val fast = LinkPowerGovernor.BURST_PRIORITY_RETRY_MS
        assertEquals(now + fast, handlerDeadlines.last())
        assertTrue(tasks.values.none { it.first == oldDeadline })

        governor.onConnectionUpdated(0, 0, 0, 26)
        advance(fast)
        assertEquals(count + 2, priorities.size)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
    }

    @Test
    fun successfulClassicUpdateBreaksPartialPeripheralRejectionStreak() = with(Link()) {
        start()
        activate()
        governor.onConnectionUpdated(0, 0, 0, 26)

        governor.setClassicRfcommActive(true)
        governor.onConnectionUpdated(24, 0, 500, 0)
        governor.setClassicRfcommActive(false)
        governor.onConnectionUpdated(0, 0, 0, 26)

        val requests = priorities.size
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS - 1)
        assertEquals(requests, priorities.size)
        advance(1)
        assertEquals(requests + 1, priorities.size)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
    }

    @Test
    fun otherBurstFailuresBreakTheRejectionStreakAndReconnectClearsBackoff() = with(Link()) {
        start()
        activate(flags = 0x0d)
        governor.onConnectionUpdated(0, 0, 0, 26)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        governor.onConnectionUpdated(0, 0, 0, 1)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        governor.onConnectionUpdated(0, 0, 0, 26)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(4, priorities.size)
        governor.onConnectionUpdated(0, 0, 0, 26)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(4, priorities.size)
        assertTrue(frames.none { it.type == LinkPowerType.OBS })

        governor.onGattServicesChanged()
        activate()
        assertEquals(4, priorities.size)
        start()
        activate()
        assertEquals(5, priorities.size)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(6, priorities.size)
    }

    @Test
    fun rollbackPreservesTheTenSecondRejectionDeadlineOnTheSameGatt() = with(Link()) {
        start()
        activate()
        governor.onConnectionUpdated(0, 0, 0, 26)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        governor.onConnectionUpdated(0, 0, 0, 26)
        val count = priorities.size
        val elapsed = 2_000L
        advance(elapsed)
        governor.onFrame(frames.last().copy(body = LinkPowerBody.Wake(LinkPowerReason.ROLLBACK)))
        assertFalse(governor.isAdaptiveActive)
        advance(LinkPowerGovernor.PERIPHERAL_REJECTED_RETRY_MS - elapsed - 1)
        assertEquals(count, priorities.size)
        advance(1)
        assertEquals(count + 1, priorities.size)
        advance(LinkPowerGovernor.PERIPHERAL_REJECTED_RETRY_MS - 1)
        assertEquals(count + 1, priorities.size)
        advance(1)
        assertEquals(count + 2, priorities.size)
    }

    @Test
    fun sameGattEpochRestartsPreserveTheFiveSecondRetryDeadlineAndBudget() = with(Link()) {
        start()
        activate()
        val fastRetryWindow = LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES *
            LinkPowerGovernor.BURST_PRIORITY_RETRY_MS
        advance(fastRetryWindow)
        val requests = priorities.size
        assertEquals(1 + LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES, requests)

        advance(1_000)
        governor.onFrame(frames.last().copy(body = LinkPowerBody.Wake(LinkPowerReason.ROLLBACK)))
        assertFalse(governor.isAdaptiveActive)
        assertTrue(governor.onPeerProbe())
        activate()
        advance(1_000)
        governor.onGattServicesChanged()
        activate()

        advance(LinkPowerGovernor.SLOW_BURST_PRIORITY_RETRY_MS - 2_001)
        assertEquals(requests, priorities.size)
        advance(1)
        assertEquals(requests + 1, priorities.size)
        advance(LinkPowerGovernor.SLOW_BURST_PRIORITY_RETRY_MS - 1)
        assertEquals(requests + 1, priorities.size)
        advance(1)
        assertEquals(requests + 2, priorities.size)
    }

    @Test
    fun forcedWakesKeepThreeFastRetriesThenFiveAndTenSecondCadence() = with(Link()) {
        start()
        activate()
        val wake = frames.last().copy(body = LinkPowerBody.Wake(LinkPowerReason.AMS_MEDIA))
        val fast = LinkPowerGovernor.BURST_PRIORITY_RETRY_MS
        val slow = LinkPowerGovernor.SLOW_BURST_PRIORITY_RETRY_MS
        val backedOff = LinkPowerGovernor.PERIPHERAL_REJECTED_RETRY_MS
        val delays = List(LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES) { fast } + listOf(slow, slow, backedOff)
        for ((index, delay) in delays.withIndex()) {
            repeat(3) { governor.onFrame(wake) }
            advance(delay - 1)
            governor.onFrame(wake)
            assertEquals(index + 1, priorities.size)
            advance(1)
            assertEquals(index + 2, priorities.size)
            if (index == 3 || index == 4) governor.onConnectionUpdated(0, 0, 0, 26)
        }
        assertTrue(priorities.all { it == ACTIVE_BURST.androidPriority })
    }

    @Test
    fun repeatedForcedWakesWaitForRetryWhenHighRequestFailsLocally() = with(Link()) {
        start(interactive = false)
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))
        governor.onConnectionUpdated(96, 2, 500, 0)
        rejectedPriority = ACTIVE_BURST.androidPriority
        val wake = frames.last().copy(body = LinkPowerBody.Wake(LinkPowerReason.V1_TRAFFIC))
        val count = priorities.size
        governor.onFrame(wake)
        assertEquals(count + 1, priorities.size)
        assertEquals(DOZE_SLEEP, governor.gear)

        repeat(3) { governor.onFrame(wake) }
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS - 1)
        assertEquals(count + 1, priorities.size)
        advance(1)
        assertEquals(count + 2, priorities.size)
    }

    @Test
    fun wakeAfterHoldDeadlineKeepsSlowRetryWhileScreenIsInteractive() = with(Link()) {
        start(interactive = true)
        activate()
        val wake = frames.last().copy(body = LinkPowerBody.Wake(LinkPowerReason.V1_TRAFFIC))
        advance(LinkPowerGovernor.HOLD_BURST_MS + 1)
        val count = priorities.size
        val nextRetryAt = tasks.values.single().first

        governor.onFrame(wake)
        assertEquals(nextRetryAt, tasks.values.single().first)
        advance(nextRetryAt - now - 1)
        assertEquals(count, priorities.size)
        advance(1)
        assertEquals(count + 1, priorities.size)
        assertEquals(now + LinkPowerGovernor.SLOW_BURST_PRIORITY_RETRY_MS, tasks.values.single().first)
    }

    @Test
    fun burstExpiryReassertsBalancedDespiteCachedObservationAndLateHighUpdate() = with(Link()) {
        start(interactive = false)
        activate(flags = 0x07)
        governor.onConnectionUpdated(24, 0, 500, 0)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val count = priorities.size
        assertTrue(count > 1)
        assertTrue(priorities.all { it == ACTIVE_BURST.androidPriority })

        assertEquals(30f, governor.observedIntervalMs)
        ack(lastIntent(INTERACTIVE_BALANCED))
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(count + 1, priorities.size)
        assertEquals(INTERACTIVE_BALANCED.androidPriority, priorities.last())

        governor.onConnectionUpdated(12, 0, 500, 0)
        assertEquals(15f, governor.observedIntervalMs)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(count + 1, priorities.size)
        governor.onConnectionUpdated(24, 0, 500, 0)
        assertEquals(30f, governor.observedIntervalMs)
    }

    @Test
    fun expiredBurstIntentIsDiscardedEvenWithoutADownshiftIntent() = with(Link(waitForWriteAttempt = true)) {
        start(interactive = false)
        activate(flags = LinkPowerProtocol.FLAG_ADAPTIVE_CONTROL_V1)
        governor.onFrame(frames.last().copy(body = LinkPowerBody.Wake(LinkPowerReason.CALL)))
        val burst = lastIntent(ACTIVE_BURST)
        assertTrue(governor.isFrameCurrent(burst))
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        assertEquals(burst, frames.last())
        assertFalse(governor.isFrameCurrent(burst))
        ack(burst, LinkPowerAckResult.REJECTED_EPOCH)
        assertEquals(burst, frames.last())
        assertTrue(governor.isAdaptiveActive)
    }

    @Test
    fun lateBurstRejectionDoesNotRollBackSleep() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))
        assertEquals(DOZE_SLEEP.androidPriority, priorities.last())
        val priorityCount = priorities.size

        governor.onConnectionUpdated(0, 0, 0, 26)
        assertEquals(DOZE_SLEEP, governor.gear)
        assertEquals(priorityCount, priorities.size)
        assertTrue(frames.none { it.type == LinkPowerType.INTENT && it.gear == INTERACTIVE_BALANCED })
        governor.onConnectionUpdated(96, 2, 500, 0)
        advance(LinkPowerGovernor.SLEEP_CONFIRMATION_TIMEOUT_MS)
        assertEquals(DOZE_SLEEP, governor.gear)
        assertEquals(120f, governor.observedIntervalMs)
    }

    @Test
    fun lateFastAndBalancedUpdatesDoNotConfirmSleep() = with(Link()) {
        start(deepIdle = true)
        activate(flags = 0x1f)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))
        assertEquals(DOZE_SLEEP.androidPriority, priorities.last())

        governor.onConnectionUpdated(12, 0, 500, 0)
        governor.onConnectionUpdated(24, 0, 500, 0)
        assertEquals(30f, governor.observedIntervalMs)
        advance(LinkPowerGovernor.SLEEP_CONFIRMATION_TIMEOUT_MS - 1)
        assertEquals(DOZE_SLEEP, governor.gear)
        advance(1)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.RECOVERY_FALLBACK), lastIntent(INTERACTIVE_BALANCED).body)
    }

    @Test
    fun sleepRejectionAfterExpiredHighFallsBackAtConfirmationDeadline() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))
        assertEquals(DOZE_SLEEP.androidPriority, priorities.last())

        governor.onConnectionUpdated(0, 0, 0, 26)
        advance(LinkPowerGovernor.SLEEP_CONFIRMATION_TIMEOUT_MS - 1)
        assertEquals(DOZE_SLEEP, governor.gear)
        advance(1)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(INTERACTIVE_BALANCED.androidPriority, priorities.last())
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.RECOVERY_FALLBACK), lastIntent(INTERACTIVE_BALANCED).body)
    }

    @Test
    fun attributableSleepRejectionStillRollsBackToBalanced() = with(Link()) {
        start(deepIdle = true)
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))
        assertEquals(DOZE_SLEEP.androidPriority, priorities.last())

        governor.onConnectionUpdated(0, 0, 0, 26)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(INTERACTIVE_BALANCED.androidPriority, priorities.last())
    }

    @Test
    fun fastObservationBeforeUnconfirmedDownshiftCannotConfirmNextBurst() = with(Link()) {
        start(interactive = false)
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleep = lastIntent(DOZE_SLEEP)
        ack(sleep)
        governor.onFrame(sleep.copy(body = LinkPowerBody.Wake(LinkPowerReason.V1_TRAFFIC)))
        val count = priorities.size
        governor.onConnectionUpdated(0, 0, 0, 26)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(count + 1, priorities.size)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
    }

    @Test
    fun rejectedPriorityRequestsKeepRetryingUntilDemandExpiresOrLinkDisconnects() = with(Link()) {
        rejectedPriority = ACTIVE_BURST.androidPriority
        start(interactive = false)
        activate()
        advance(60_000)
        assertEquals(List(1 + LinkPowerGovernor.MAX_BURST_PRIORITY_RETRIES) { ACTIVE_BURST.androidPriority }, priorities)

        governor.onDisconnected()
        start()
        governor.onDisconnected()
        val priorityCount = priorities.size
        advance(60_000)
        assertEquals(priorityCount, priorities.size)
    }

    @Test
    fun recoverySynchronizesPeerWhenInitialHighPriorityRequestWasRejected() = with(Link()) {
        rejectedPriority = ACTIVE_BURST.androidPriority
        start()
        activate()
        assertEquals(INTERACTIVE_BALANCED, governor.gear)

        rejectedPriority = null
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.INIT), lastIntent(ACTIVE_BURST).body)
    }

    @Test
    fun sleepWaitsForAckAndRetriesOnceWithSameSequence() = with(Link()) {
        start(deepIdle = true)
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleep = lastIntent(DOZE_SLEEP)
        assertEquals(listOf(ACTIVE_BURST.androidPriority), priorities)
        advance(2_000)
        assertEquals(listOf(sleep, sleep), frames.filter { it.type == LinkPowerType.INTENT })
        ack(sleep.copy(gear = INTERACTIVE_BALANCED))
        ack(sleep.copy(seq = sleep.seq + 1))
        assertEquals(ACTIVE_BURST, governor.gear)
        ack(sleep)
        assertEquals(DOZE_SLEEP, governor.gear)
        assertEquals(DOZE_SLEEP.androidPriority, priorities.last())
    }

    @Test
    fun queuedDownshiftStartsAckTimerAtWriteAttempt() = with(Link(waitForWriteAttempt = true)) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleep = lastIntent(DOZE_SLEEP)
        ack(sleep)
        advance(10_000)
        assertEquals(listOf(sleep), frames.filter { it.type == LinkPowerType.INTENT })
        assertEquals(ACTIVE_BURST, governor.gear)

        governor.onFrameWriteAttempted(sleep)
        advance(1_999)
        assertEquals(2, frames.size)
        advance(1)
        assertEquals(listOf(sleep, sleep), frames.filter { it.type == LinkPowerType.INTENT })
        ack(sleep)
        assertEquals(DOZE_SLEEP, governor.gear)
        assertFalse(governor.isFrameCurrent(sleep))
    }

    @Test
    fun threeFailedDownshiftsHoldStableGearForFiveMinutes() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val first = lastIntent(DOZE_SLEEP)
        advance(4_000)
        ack(first)
        assertEquals(ACTIVE_BURST, governor.gear)
        val rollback = lastIntent(ACTIVE_BURST)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.ROLLBACK), rollback.body)
        advance(10_999)
        assertEquals(rollback, frames.last())
        advance(1)
        assertEquals(DOZE_SLEEP, frames.last().gear)
        advance(4_000)
        advance(11_000)
        assertEquals(DOZE_SLEEP, frames.last().gear)
        advance(4_000)
        val before = frames.size
        advance(299_999)
        assertEquals(before, frames.size)
        assertEquals(ACTIVE_BURST, governor.gear)
        advance(1)
        assertEquals(before + 1, frames.size)
        assertEquals(DOZE_SLEEP, frames.last().gear)
    }

    @Test
    fun busyAckRetriesAfterFiveSecondsWithoutCountingFailureOrFifteenSecondFlap() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        repeat(4) { attempt ->
            val sleepIntent = lastIntent(DOZE_SLEEP)
            val sentCount = frames.size
            ack(sleepIntent, LinkPowerAckResult.BUSY)
            advance(LinkPowerGovernor.BUSY_RETRY_DELAY_MS - 1)
            assertEquals("Busy retry #${attempt + 1} fired early", sentCount, frames.size)
            advance(1)
            assertEquals("Busy retry #${attempt + 1} did not fire after 5s", sentCount + 1, frames.size)
            assertEquals(DOZE_SLEEP, frames.last().gear)
        }
        ack(lastIntent(DOZE_SLEEP))
        assertEquals(DOZE_SLEEP, governor.gear)
    }

    @Test
    fun rejectedUnsupportedClearsCapabilityBitWithoutCountingFailure() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP), LinkPowerAckResult.REJECTED_UNSUPPORTED)

        // Sleep is disabled for this epoch; governor falls back to balanced after flap interval and never retries sleep.
        advance(LinkPowerGovernor.FLAP_INTERVAL_MS)
        val balanced = lastIntent(INTERACTIVE_BALANCED)
        ack(balanced)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        val countAfterBalanced = frames.size
        advance(60_000)
        assertEquals(countAfterBalanced, frames.size)

        // Balanced unsupported clears FLAG_ADAPTIVE_BALANCED too without tripping unstable cooldown.
        governor.notifyActivity(LinkPowerReason.SCREEN_ON)
        governor.onPowerState(isInteractive = false, isDeepIdle = false)
        advance(LinkPowerGovernor.SCREEN_OFF_BURST_CAP_MS)
        ack(lastIntent(INTERACTIVE_BALANCED), LinkPowerAckResult.REJECTED_UNSUPPORTED)
        val countAfterBothUnsupported = frames.size
        advance(60_000)
        assertEquals(countAfterBothUnsupported, frames.size)
        assertEquals(ACTIVE_BURST, governor.gear)

        // Both gears become available again after a minute of screen-off idle.
        activate(flags = 0x0f)
        assertEquals(countAfterBothUnsupported + 1, frames.size)
        assertEquals(DOZE_SLEEP, frames.last().gear)
        ack(lastIntent(DOZE_SLEEP))
        assertEquals(DOZE_SLEEP, governor.gear)
    }

    @Test
    fun highLatencySleepRollsBackToBalanced() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))
        governor.onConnectionUpdated(96, 2, 500, 0)
        assertEquals(DOZE_SLEEP, governor.gear)
        governor.onConnectionUpdated(40, 9, 500, 0)
        assertEquals(DOZE_SLEEP, governor.gear)
        governor.onConnectionUpdated(96, 4, 500, 0)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(INTERACTIVE_BALANCED.androidPriority, priorities.last())
        assertEquals(LinkPowerBody.Obs(1, 0, 96, 4, 500), frames[frames.lastIndex - 1].body)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.RECOVERY_FALLBACK), frames.last().body)
    }

    @Test
    fun negotiatedHighLatencyAllowsSleepAbove500MsUpToTwoSeconds() = with(Link()) {
        start(deepIdle = true)
        activate(flags = 0x1f)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))
        governor.onConnectionUpdated(160, 9, 500, 0)
        assertEquals(DOZE_SLEEP, governor.gear)
        assertEquals(LinkPowerBody.Obs(1, 0, 160, 9, 500), frames.last().body)
        advance(LinkPowerGovernor.SLEEP_CONFIRMATION_TIMEOUT_MS + 1)
        assertEquals(DOZE_SLEEP, governor.gear)
        assertEquals(DOZE_SLEEP.androidPriority, priorities.last())

        governor.onConnectionUpdated(160, 10, 500, 0)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.RECOVERY_FALLBACK), frames.last().body)
    }

    @Test
    fun unsafeSupervisionTimeoutInSleepRollsBackToBalanced() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))

        // effectiveMs = 3 * 120 = 360ms; timeout=73 (730ms) > 720ms is safe, timeout=72 (720ms) <= 720ms is unsafe.
        governor.onConnectionUpdated(96, 2, 73, 0)
        assertEquals(DOZE_SLEEP, governor.gear)
        governor.onConnectionUpdated(96, 2, 0, 0)
        assertEquals(DOZE_SLEEP, governor.gear)
        governor.onConnectionUpdated(96, 2, 72, 0)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.RECOVERY_FALLBACK), frames.last().body)
    }

    @Test
    fun liveCapsUpdatesActiveEpochCapabilitiesAndSleepCeiling() = with(Link()) {
        start(deepIdle = true)
        activate(flags = 0x0f)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))

        // Live CAPS enables high-latency sleep on the active epoch without sending a new HELLO.
        activate(flags = 0x1f)
        assertTrue(governor.isAdaptiveActive)
        assertEquals(1, frames.count { it.type == LinkPowerType.HELLO })
        governor.onConnectionUpdated(96, 4, 500, 0)
        assertEquals(DOZE_SLEEP, governor.gear)

        // Live CAPS disabling FLAG_ADAPTIVE_SLEEP immediately steps down from sleep to balanced.
        activate(flags = 0x07)
        assertTrue(governor.isAdaptiveActive)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.RECOVERY_FALLBACK), frames.last().body)
    }

    @Test
    fun peerProbeRenegotiatesAfterDisableOrRollbackAndResetsOnDisconnect() = with(Link()) {
        start(deepIdle = true)
        assertFalse(governor.onPeerProbe()) // Still awaiting initial Caps; peer has not proved adaptive yet.

        // Legacy peer never sent Caps or Rollback, even after disconnect/reconnect.
        governor.onDisconnected()
        governor.onLinkEstablished(isInteractive = false, isDeepIdle = true)
        activate(flags = 0x0e)
        assertFalse(governor.isAdaptiveActive)
        assertTrue(governor.onPeerProbe())
        assertFalse(governor.onPeerProbe()) // Already awaiting Caps for the new epoch.
        val helloAfterDisable = frames.last()
        assertEquals(LinkPowerType.HELLO, helloAfterDisable.type)
        assertTrue(helloAfterDisable.epoch != 101L)

        activate(flags = 0x1f)
        assertTrue(governor.isAdaptiveActive)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleep = lastIntent(DOZE_SLEEP)
        ack(sleep)
        governor.onFrame(sleep.copy(gear = ACTIVE_BURST, body = LinkPowerBody.Wake(LinkPowerReason.ROLLBACK)))
        assertFalse(governor.isAdaptiveActive)
        assertTrue(governor.onPeerProbe())
        activate(flags = 0x1f)
        assertTrue(governor.isAdaptiveActive)

        // Disconnecting clears peerSupportedAdaptiveOnLink until the new link sees adaptive frames.
        governor.onDisconnected()
        assertFalse(governor.onPeerProbe())
        governor.onLinkEstablished(isInteractive = true, isDeepIdle = false)
        assertFalse(governor.onPeerProbe())
    }

    @Test
    fun capsTimeoutAndHelloWriteFailureClearAwaitingCapsAndAllowPeerProbe() = with(Link()) {
        start(deepIdle = true)
        governor.onConnectionUpdated(12, 0, 500, 0)
        activate(flags = 0x0e)
        assertFalse(governor.isAdaptiveActive)

        // Path 1: CAPS never arrives within CAPS_TIMEOUT_MS -> clears awaitingCaps so PROBE recovers.
        assertTrue(governor.onPeerProbe())
        val timedOutHello = frames.last()
        assertEquals(LinkPowerType.HELLO, timedOutHello.type)
        assertTrue(governor.isFrameCurrent(timedOutHello))
        advance(LinkPowerGovernor.CAPS_TIMEOUT_MS - 1)
        assertTrue(governor.isFrameCurrent(timedOutHello))
        assertFalse(governor.onPeerProbe())

        val statesBeforeTimeout = states.size
        advance(1)
        assertEquals(statesBeforeTimeout + 1, states.size)
        assertFalse(governor.isFrameCurrent(timedOutHello))
        assertFalse(governor.isAdaptiveActive)
        assertTrue(tasks.isEmpty())
        governor.onFrame(timedOutHello.copy(body = LinkPowerBody.Caps(0x1f)))
        assertFalse(governor.isAdaptiveActive)

        // Path 2: HELLO write failure with retriesExhausted=true cancels capsTimer and clears awaitingCaps.
        assertTrue(governor.onPeerProbe())
        val failedHello = frames.last()
        governor.onFrameWriteFailed(failedHello, retriesExhausted = false)
        assertTrue(governor.isFrameCurrent(failedHello))
        assertFalse(governor.onPeerProbe())

        val statesBeforeWriteFail = states.size
        governor.onFrameWriteFailed(failedHello, retriesExhausted = true)
        assertEquals(statesBeforeWriteFail + 1, states.size)
        assertFalse(governor.isFrameCurrent(failedHello))
        assertTrue(tasks.isEmpty())

        assertTrue(governor.onPeerProbe())
        activate(flags = 0x1f)
        assertTrue(governor.isAdaptiveActive)
    }

    @Test
    fun liveCapsDisablingHighLatencyImmediatelyEnforcesStandardSleepCeiling() = with(Link()) {
        start(deepIdle = true)
        activate(flags = 0x1f)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))

        governor.onConnectionUpdated(96, 4, 500, 0)
        assertEquals(DOZE_SLEEP, governor.gear)

        // Disabling FLAG_SLEEP_HIGH_LATENCY while keeping FLAG_ADAPTIVE_SLEEP immediately falls back
        // because observed 120ms * (4 + 1) = 600ms > 500ms, without counting a failure.
        activate(flags = 0x0f)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.RECOVERY_FALLBACK), frames.last().body)

        // Verify live-Caps policy fallback did not burn the 3-failure unstable budget.
        advance(LinkPowerGovernor.FLAP_INTERVAL_MS)
        assertEquals(DOZE_SLEEP, frames.last().gear)
        advance(4_000) // Failure 1
        advance(11_000)
        assertEquals(DOZE_SLEEP, frames.last().gear)
        advance(4_000) // Failure 2
        advance(11_000)
        assertEquals(DOZE_SLEEP, frames.last().gear) // Would have been suppressed by 5m cooldown if Caps counted as a failure.
    }

    @Test
    fun capsTimeoutWaitsForHelloWriteAttemptWhenWaitForWriteAttemptEnabled() = with(Link(waitForWriteAttempt = true)) {
        start(deepIdle = true)
        governor.onConnectionUpdated(12, 0, 500, 0)
        val initialHello = frames.single()
        assertTrue(tasks.isEmpty())

        // Pre-write GATT setup exceeding 10s must NOT expire capsTimer before HELLO is written.
        advance(15_000)
        assertTrue(governor.isFrameCurrent(initialHello))
        assertTrue(tasks.isEmpty())

        // Once GATT writes HELLO, capsTimer arms for CAPS_TIMEOUT_MS and clears awaitingCaps if Caps never arrives.
        governor.onFrameWriteAttempted(initialHello)
        advance(LinkPowerGovernor.CAPS_TIMEOUT_MS - 1)
        assertTrue(governor.isFrameCurrent(initialHello))
        advance(1)
        assertFalse(governor.isFrameCurrent(initialHello))
        assertTrue(tasks.isEmpty())

        // Late Caps after timeout is ignored.
        governor.onFrame(initialHello.copy(body = LinkPowerBody.Caps(0x1f)))
        assertFalse(governor.isAdaptiveActive)
    }

    @Test
    fun unsafeObservationBeforeSleepAckFallsBackImmediatelyWithFailure() = with(Link()) {
        start(deepIdle = true)
        activate(flags = 0x0f)
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleepIntent = lastIntent(DOZE_SLEEP)

        // Unsafe connection update arrives while DOZE_SLEEP is still awaiting ACK.
        governor.onConnectionUpdated(96, 4, 500, 0) // 120ms * 5 = 600ms > 500ms ceiling
        assertEquals(ACTIVE_BURST, governor.gear)

        ack(sleepIntent)
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertFalse(DOZE_SLEEP.androidPriority in priorities)
        assertEquals(listOf(ACTIVE_BURST.androidPriority, INTERACTIVE_BALANCED.androidPriority), priorities)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.RECOVERY_FALLBACK), frames.last().body)

        // Verify ACK(ACCEPTED) fallback recorded 1 failure (so 2 more failures trigger the 5-minute cooldown).
        advance(LinkPowerGovernor.FLAP_INTERVAL_MS)
        assertEquals(DOZE_SLEEP, frames.last().gear)
        advance(4_000) // Failure 2
        advance(11_000)
        assertEquals(DOZE_SLEEP, frames.last().gear)
        advance(4_000) // Failure 3 -> enters 300s unstable cooldown
        val beforeCooldown = frames.size
        advance(299_999)
        assertEquals(beforeCooldown, frames.size)
        advance(1)
        assertEquals(beforeCooldown + 1, frames.size)
        assertEquals(DOZE_SLEEP, frames.last().gear)
    }

    @Test
    fun liveCapsClearingSleepBeforeAckPreventsLowPowerPriorityWithoutFailure() = with(Link()) {
        start(deepIdle = true)
        activate(flags = 0x0f)
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleepIntent = lastIntent(DOZE_SLEEP)

        // Live Caps revokes FLAG_ADAPTIVE_SLEEP while DOZE_SLEEP ACK is in flight.
        activate(flags = 0x07)
        ack(sleepIntent)

        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertFalse(DOZE_SLEEP.androidPriority in priorities)
        assertEquals(listOf(ACTIVE_BURST.androidPriority, INTERACTIVE_BALANCED.androidPriority), priorities)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.RECOVERY_FALLBACK), frames.last().body)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun initialClassicActivityKeepsBurstThroughCapsAndIdle() = with(Link()) {
        governor.onLinkEstablished(isInteractive = false, isDeepIdle = false, isClassicActive = true)
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(60_000)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(listOf(ACTIVE_BURST.androidPriority), priorities)
        assertTrue(frames.none { it.type == LinkPowerType.INTENT })

        governor.setClassicRfcommActive(false)
        ack(lastIntent(DOZE_SLEEP))
        assertEquals(DOZE_SLEEP, governor.gear)
    }

    @Test
    fun lowPowerRequestRejectedByFirmwareFallsBackToBalanced() = with(Link()) {
        rejectedPriority = DOZE_SLEEP.androidPriority
        start(deepIdle = true)
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))
        assertEquals(
            listOf(ACTIVE_BURST.androidPriority, DOZE_SLEEP.androidPriority, INTERACTIVE_BALANCED.androidPriority),
            priorities
        )
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
    }

    @Test
    fun balancedFallbackIntentRetriesWhenPeerIsBusyOrWriteFails() = with(Link()) {
        rejectedPriority = DOZE_SLEEP.androidPriority
        start(deepIdle = true)
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))
        val fallback = lastIntent(INTERACTIVE_BALANCED)

        ack(fallback, LinkPowerAckResult.BUSY)
        advance(LinkPowerGovernor.BUSY_RETRY_DELAY_MS)
        val retry = lastIntent(INTERACTIVE_BALANCED)
        assertTrue(fallback.seq != retry.seq)
        assertEquals(fallback.body, retry.body)
        governor.onFrameWriteFailed(retry, retriesExhausted = true)
        advance(LinkPowerGovernor.BUSY_RETRY_DELAY_MS)
        val finalAttempt = lastIntent(INTERACTIVE_BALANCED)
        assertTrue(retry.seq != finalAttempt.seq)
        assertEquals(fallback.body, finalAttempt.body)
        ack(finalAttempt)
        assertFalse(governor.isFrameCurrent(finalAttempt))
    }

    @Test
    fun classicCancelsPendingSleepAndWakesFromConfirmedSleep() = with(Link()) {
        start(deepIdle = true)
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val pendingSleep = lastIntent(DOZE_SLEEP)
        governor.setClassicRfcommActive(true)
        assertFalse(governor.isFrameCurrent(pendingSleep))
        ack(pendingSleep)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(listOf(ACTIVE_BURST.androidPriority), priorities)

        governor.setClassicRfcommActive(false)
        advance(LinkPowerGovernor.FLAP_INTERVAL_MS)
        ack(lastIntent(DOZE_SLEEP))
        governor.onConnectionUpdated(96, 2, 500, 0)
        governor.setClassicRfcommActive(true)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.CLASSIC_RFCOMM), lastIntent(ACTIVE_BURST).body)
        assertEquals(
            listOf(ACTIVE_BURST.androidPriority, DOZE_SLEEP.androidPriority, ACTIVE_BURST.androidPriority),
            priorities
        )
    }

    @Test
    fun awakeScreenOffLinkDownshiftsDirectlyFrom15msTo120ms() = with(Link()) {
        start()
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        governor.onPowerState(false, false)
        advance(LinkPowerGovernor.SCREEN_OFF_BURST_CAP_MS)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(15f, governor.observedIntervalMs)
        advance(LinkPowerGovernor.IDLE_TO_SLEEP_DELAY_MS - LinkPowerGovernor.SCREEN_OFF_BURST_CAP_MS - 1)
        assertTrue(frames.none { it.type == LinkPowerType.INTENT })
        advance(1)
        val sleep = lastIntent(DOZE_SLEEP)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.IDLE_TIMEOUT), sleep.body)
        ack(sleep)
        governor.onConnectionUpdated(96, 2, 500, 0)
        assertEquals(120f, governor.observedIntervalMs)
        assertEquals(DOZE_SLEEP, governor.gear)
        assertEquals(listOf(ACTIVE_BURST.androidPriority, DOZE_SLEEP.androidPriority), priorities)
    }

    @Test
    fun acceptedBurstAckImmediatelyRequestsHighBeforeScheduledRetry() = with(Link()) {
        start(deepIdle = true)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        ack(lastIntent(DOZE_SLEEP))
        governor.onConnectionUpdated(96, 2, 500, 0)
        governor.notifyActivity(LinkPowerReason.SCREEN_ON)
        val burst = lastIntent(ACTIVE_BURST)
        val count = priorities.size

        ack(burst)
        assertEquals(count + 1, priorities.size)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
        ack(burst)
        assertEquals(count + 1, priorities.size)
    }

    @Test
    fun twoRejectionsAt30msBounceThroughConfirmedSleepOncePerCooldown() = with(Link()) {
        start(interactive = false)
        activate()
        governor.onConnectionUpdated(24, 0, 500, 0)
        governor.onConnectionUpdated(0, 0, 0, 26)
        advance(LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        governor.onConnectionUpdated(0, 0, 0, 26)
        val bounce = lastIntent(DOZE_SLEEP)
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.RECOVERY_FALLBACK), bounce.body)
        assertEquals(DOZE_SLEEP.androidPriority, priorities.last())

        governor.onConnectionUpdated(96, 2, 500, 0)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.INIT), lastIntent(ACTIVE_BURST).body)
        assertFalse(governor.isFrameCurrent(bounce))

        governor.onConnectionUpdated(24, 0, 500, 0)
        repeat(2) { governor.onConnectionUpdated(0, 0, 0, 26) }
        advance(LinkPowerGovernor.SLEEP_BOUNCE_TIMEOUT_MS)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(1, priorities.count { it == DOZE_SLEEP.androidPriority })
    }

    @Test
    fun sleepBounceTimesOutAndUrgentCallCanInterruptNextBounce() = with(Link()) {
        start()
        activate()
        governor.onConnectionUpdated(24, 0, 500, 0)
        repeat(2) { governor.onConnectionUpdated(0, 0, 0, 26) }
        val count = priorities.size
        advance(LinkPowerGovernor.SLEEP_BOUNCE_TIMEOUT_MS - 1)
        assertEquals(count, priorities.size)
        advance(1)
        assertEquals(count + 1, priorities.size)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())

        advance(LinkPowerGovernor.SLEEP_BOUNCE_COOLDOWN_MS - now)
        repeat(2) { governor.onConnectionUpdated(0, 0, 0, 26) }
        assertEquals(2, priorities.count { it == DOZE_SLEEP.androidPriority })
        governor.notifyActivity(LinkPowerReason.CALL)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())
        assertEquals(LinkPowerBody.Intent(LinkPowerReason.CALL), lastIntent(ACTIVE_BURST).body)
        governor.onConnectionUpdated(12, 0, 500, 0)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun unsupportedBounceRestoresBurstAndDisablesSleepForTheEpoch() = with(Link()) {
        start()
        activate()
        governor.onConnectionUpdated(24, 0, 500, 0)
        repeat(2) { governor.onConnectionUpdated(0, 0, 0, 26) }
        ack(lastIntent(DOZE_SLEEP), LinkPowerAckResult.REJECTED_UNSUPPORTED)
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(ACTIVE_BURST.androidPriority, priorities.last())

        advance(LinkPowerGovernor.SLEEP_BOUNCE_COOLDOWN_MS)
        repeat(2) { governor.onConnectionUpdated(0, 0, 0, 26) }
        assertEquals(1, priorities.count { it == DOZE_SLEEP.androidPriority })
    }

    @Test
    fun passiveLocalAndPeerActivityDoesNotExtendScreenOffHoldOrWakeSleep() = with(Link()) {
        start(deepIdle = true)
        activate()
        governor.onConnectionUpdated(12, 0, 500, 0)
        val template = frames.last()
        fun notifyPassiveActivity() {
            for (reason in listOf(LinkPowerReason.ANCS, LinkPowerReason.AMS_MEDIA)) {
                governor.notifyActivity(reason)
                governor.onFrame(template.copy(body = LinkPowerBody.Wake(reason)))
            }
        }

        advance(LinkPowerGovernor.HOLD_BURST_MS - 1)
        notifyPassiveActivity()
        advance(1)
        ack(lastIntent(DOZE_SLEEP))
        governor.onConnectionUpdated(96, 2, 500, 0)
        val frameCount = frames.size
        val requestCount = priorities.size
        notifyPassiveActivity()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        assertEquals(DOZE_SLEEP, governor.gear)
        assertEquals(frameCount, frames.size)
        assertEquals(requestCount, priorities.size)
    }

    @Test
    fun skipsRedundantBalancedPriorityAfterFailedBurstWhenAlreadyObservedAt30ms() = with(Link()) {
        start(interactive = false)
        activate(flags = 0x07)
        governor.onConnectionUpdated(24, 0, 500, 0)
        advance(2 * LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        repeat(2) { governor.onConnectionUpdated(0, 0, 0, 26) }
        advance(LinkPowerGovernor.HOLD_BURST_MS - now)
        val count = priorities.size
        ack(lastIntent(INTERACTIVE_BALANCED))
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(count, priorities.size)
    }

    @Test
    fun skipsRedundantBalancedPriorityAfterInitialBurstRejectedWithoutObservation() = with(Link()) {
        start(interactive = false)
        activate(flags = 0x07)
        advance(2 * LinkPowerGovernor.BURST_PRIORITY_RETRY_MS)
        repeat(2) { governor.onConnectionUpdated(0, 0, 0, 26) }
        advance(LinkPowerGovernor.HOLD_BURST_MS - now)
        val count = priorities.size
        ack(lastIntent(INTERACTIVE_BALANCED))
        assertEquals(INTERACTIVE_BALANCED, governor.gear)
        assertEquals(count, priorities.size)
    }

    @Test
    fun confirmedBurstScreenOffSchedulesSingleWakeupAtSleepDeadlineWhileUnconfirmedKeepsBurstExpiry() {
        val confirmed = Link()
        confirmed.start()
        confirmed.activate()
        confirmed.governor.onConnectionUpdated(12, 0, 500, 0)
        confirmed.handlerDeadlines.clear()

        confirmed.governor.onPowerState(isInteractive = false, isDeepIdle = false)
        assertEquals(listOf(confirmed.now + LinkPowerGovernor.IDLE_TO_SLEEP_DELAY_MS), confirmed.handlerDeadlines)
        confirmed.advance(LinkPowerGovernor.IDLE_TO_SLEEP_DELAY_MS)
        assertEquals(1, confirmed.frames.count { it.type == LinkPowerType.INTENT && it.gear == DOZE_SLEEP })
        assertFalse(confirmed.handlerDeadlines.contains(LinkPowerGovernor.SCREEN_OFF_BURST_CAP_MS))

        val unconfirmed = Link()
        unconfirmed.start()
        unconfirmed.activate()
        unconfirmed.governor.onConnectionUpdated(24, 0, 500, 0)
        unconfirmed.handlerDeadlines.clear()
        unconfirmed.governor.onPowerState(isInteractive = false, isDeepIdle = false)
        assertTrue(unconfirmed.handlerDeadlines.contains(unconfirmed.now + LinkPowerGovernor.SCREEN_OFF_BURST_CAP_MS))
    }

    @Test
    fun healthSyncActivityWakesFromDozeSleepEvenWhenDeepIdleAndNotInteractive() = with(Link()) {
        start(deepIdle = true, interactive = false)
        activate()
        advance(LinkPowerGovernor.HOLD_BURST_MS)
        val sleep = lastIntent(DOZE_SLEEP)
        ack(sleep)
        assertEquals(DOZE_SLEEP, governor.gear)
        priorities.clear()

        // Regular V1 traffic is suppressed while deepIdle && !interactive.
        governor.notifyActivity(LinkPowerReason.V1_TRAFFIC)
        assertEquals(DOZE_SLEEP, governor.gear)
        assertTrue(priorities.isEmpty())

        // Explicit Health mailbox activity must force ACTIVE_BURST even in deepIdle.
        governor.notifyHealthSyncActivity()
        assertEquals(ACTIVE_BURST, governor.gear)
        assertEquals(listOf(ACTIVE_BURST.androidPriority), priorities)
    }

    private class Link(waitForWriteAttempt: Boolean = false) : PowerTimerScheduler {
        var now = 0L
        private var epoch = 100L
        val tasks = mutableMapOf<Any, Pair<Long, Runnable>>()
        val wakeupDeadlines = mutableListOf<Long>()
        val handlerDeadlines = mutableListOf<Long>()
        val frames = mutableListOf<Frame>()
        val priorities = mutableListOf<Int>()
        val states = mutableListOf<Boolean>()
        var rejectedPriority: Int? = null
        val governor = LinkPowerGovernor(
            GattPriorityRequester { priorities += it; it != rejectedPriority },
            LinkPowerFrameSender { frames += it },
            TimeProvider { now }, this, epochSource = { epoch++ }, waitForWriteAttempt = waitForWriteAttempt,
            onStateChanged = ::recordState
        )

        private fun recordState() {
            states += governor.isAdaptiveActive
        }

        fun start(deepIdle: Boolean = false, interactive: Boolean = !deepIdle) =
            governor.onLinkEstablished(interactive, deepIdle)

        fun activate(flags: Int = 0x0f) {
            val hello = frames.last { it.type == LinkPowerType.HELLO }
            governor.onFrame(hello.copy(body = LinkPowerBody.Caps(flags)))
        }

        fun lastIntent(gear: LinkPowerGear) = frames.last { it.type == LinkPowerType.INTENT && it.gear == gear }

        fun ack(intent: Frame, result: LinkPowerAckResult = LinkPowerAckResult.ACCEPTED) {
            governor.onFrame(intent.copy(body = LinkPowerBody.Ack(LinkPowerType.INTENT, result)))
        }

        override fun schedule(delayMs: Long, token: Any, action: Runnable) {
            val deadline = now + delayMs
            handlerDeadlines += deadline
            tasks[token] = deadline to action
        }

        override fun scheduleWakeupAt(deadlineMs: Long, token: Any, action: Runnable) {
            wakeupDeadlines += deadlineMs
            tasks[token] = maxOf(deadlineMs, now) to action
        }

        override fun cancel(token: Any) {
            tasks.remove(token)
        }

        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = tasks.minByOrNull { it.value.first } ?: break
                val (deadline, action) = next.value
                if (deadline > end) break
                tasks.remove(next.key)
                now = deadline
                action.run()
            }
            now = end
        }
    }
}
