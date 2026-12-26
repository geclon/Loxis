package com.gw7.netbridge.hfp

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.gw7.netbridge.ClassicCoexistenceLimiter
import com.gw7.netbridge.CompanionAddressState
import com.gw7.netbridge.TimeProvider
import com.gw7.netbridge.TimerScheduler
import com.gw7.netbridge.diagnostics.HfpDiagnosticReason
import com.gw7.netbridge.hfp.HfpAutoConnectState.API_UNAVAILABLE
import com.gw7.netbridge.hfp.HfpAutoConnectState.CONNECTED
import com.gw7.netbridge.hfp.HfpAutoConnectState.CONNECTING
import com.gw7.netbridge.hfp.HfpAutoConnectState.DISABLED
import com.gw7.netbridge.hfp.HfpAutoConnectState.DISCONNECTED
import com.gw7.netbridge.hfp.HfpAutoConnectState.DISCONNECTING
import com.gw7.netbridge.hfp.HfpAutoConnectState.IDLE
import com.gw7.netbridge.hfp.HfpAutoConnectState.NO_CLASSIC_BOND
import com.gw7.netbridge.hfp.HfpAutoConnectState.PERMISSION_DENIED
import com.gw7.netbridge.hfp.HfpAutoConnectState.POLICY_FORBIDDEN
import com.gw7.netbridge.hfp.HfpAutoConnectState.PROXY_CONNECTING
import com.gw7.netbridge.hfp.HfpAutoConnectState.TURBO_IDLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBuild
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HfpAutoConnectStateMachineTest {
    @Test
    fun reportsExistingBatteryOncePerConnectedLinkAndOnlyWhenTheStepChanges() = with(Link()) {
        machine.onWatchBattery(81)
        connected = true
        start()
        advance(7_999L)
        assertTrue(reports.isEmpty())
        advance(1L)
        machine.onHfpProfileStateChanged(PHONE_MAC, BluetoothProfile.STATE_CONNECTED)
        machine.onWatchBattery(79)
        machine.onWatchBattery(74)
        machine.onWatchBattery(-1)
        machine.onWatchBattery(101)
        assertEquals(listOf(7 to true, 6 to false), reports)
        machine.onBleDisconnected()
        machine.onWatchBattery(0)
        assertEquals(2, reports.size)
        machine.onBleConnected()
        advance(8_000L)
        machine.onWatchBattery(100)
        assertEquals(listOf(0 to true, 9 to false), reports.takeLast(2))
    }

    @Test
    fun optionalBatteryErrorsAndStaleWorkNeverChangeCallState() = with(Link()) {
        start()
        connected = true
        advance(8_000L)
        rejectBattery = true
        machine.onWatchBattery(50)
        machine.onWatchBattery(49)
        assertEquals(listOf(4 to true, 4 to true), reports)
        batteryFailure = SecurityException()
        machine.onWatchBattery(40)
        machine.onWatchBattery(25)
        assertEquals(3, reports.size)
        assertEquals(CONNECTED, state)
        machine.onBleDisconnected()
        machine.onBleConnected()
        batteryFailure = null
        advance(8_000L)
        deferWorker = true
        machine.onWatchBattery(60)
        machine.stop()
        workerTasks.removeFirst().run()
        assertEquals(4, reports.size)
    }

    @Test
    fun userAndSystemCanEachDisableAllTriggers() {
        for ((enabled, systemAllowed) in listOf(false to true, true to false)) {
            with(Link()) {
                start(enabled = enabled, systemAllowed = systemAllowed)
                machine.onScreenOn(isDeepIdle = false)
                machine.onIncomingCall(1L)
                machine.onManualReconnect()
                advance(1_000_000L)

                assertEquals(DISABLED, state)
                assertEquals(if (enabled) "SysProxy HFP OFF" else null, machine.snapshot.detail)
                assertEquals(0, bindRequests)
                assertTrue(connectTimes.isEmpty())
                assertTrue(tasks.isEmpty())
            }
        }
    }

    @Test
    fun permissionMustBeGrantedBeforeAccessingTheProfile() = with(Link()) {
        start(hasPermission = false)
        machine.onManualReconnect()
        machine.onIncomingCall(1L)
        advance(8_000L)
        assertEquals(PERMISSION_DENIED, state)
        assertEquals(0, bindRequests)
        assertTrue(tasks.isEmpty())

        connected = true
        machine.updateSettings(enabled = true, hfpAllowedBySystem = true, hasBluetoothConnect = true)
        advance(0L)
        assertEquals(CONNECTED, state)
    }

    @Test
    fun waitsEightSecondsAfterBleBeforeProbingAnAlreadyConnectedProfile() = with(Link()) {
        connected = true
        start()
        advance(7_999L)
        assertEquals(0, bindRequests)
        assertTrue(probeTimes.isEmpty())

        advance(1L)
        assertEquals(CONNECTED, state)
        assertEquals(1, bindRequests)
        assertEquals(listOf(8_000L), probeTimes)
        assertTrue(connectTimes.isEmpty())
        assertTrue(coexistenceChanges.isEmpty())
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun losingBleCancelsPendingSettleAndRequiresACompleteSettleOnTheNewLink() = with(Link()) {
        start()
        advance(7_999L)
        machine.onBleDisconnected()
        advance(1L)
        assertEquals(IDLE, state)
        assertEquals(0, bindRequests)
        assertTrue(tasks.isEmpty())

        connected = true
        machine.onBleConnected()
        advance(7_999L)
        assertEquals(0, bindRequests)
        advance(1L)
        assertEquals(listOf(16_000L), probeTimes)
    }

    @Test
    fun successfulHandshakeVerifiesOnceAfterFourSecondsAndReleasesItsOwnHolder() = with(Link()) {
        val obex = Any()
        coexistence.acquire(obex)
        start()
        advance(8_000L)
        assertEquals(CONNECTING, state)
        assertEquals(listOf(true), coexistenceAtConnect)
        advance(3_999L)
        assertEquals(CONNECTING, state)
        assertEquals(listOf(8_000L), probeTimes)

        connected = true
        advance(1L)
        assertEquals(CONNECTED, state)
        assertEquals(listOf(8_000L, 12_000L), probeTimes)
        assertEquals(listOf(8_000L), connectTimes)
        assertTrue(coexistence.isActive)
        coexistence.release(obex)
        assertFalse(coexistence.isActive)
        assertEquals(listOf(true, false), coexistenceChanges)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun aLateVerificationReleasesCoexistenceWithoutSendingAnotherProbe() = with(Link()) {
        start()
        advance(8_000L)
        now += HfpAutoConnectStateMachine.COEXISTENCE_HOLD_MS
        advance(0L)

        assertEquals(DISCONNECTED, state)
        assertEquals(listOf(8_000L), probeTimes)
        assertFalse(coexistence.isActive)
    }

    @Test
    fun failedVerificationUsesBoundedBackoffAndExhaustionLeavesNoTimer() = with(Link()) {
        start()
        advance(12_000L)
        assertEquals(DISCONNECTED, state)
        assertFalse(coexistence.isActive)
        assertEquals(27_000L, nextDeadline())
        advance(19_000L)
        assertEquals(91_000L, nextDeadline())
        advance(64_000L)

        assertEquals(listOf(8_000L, 27_000L, 91_000L), connectTimes)
        assertEquals("Retry limit reached", machine.snapshot.detail)
        assertFalse(coexistence.isActive)
        assertTrue(tasks.isEmpty())
        advance(300_000L)
        assertEquals(3, connectTimes.size)
    }

    @Test
    fun sleepingBleLinkDoesNotScheduleSettleAndAnAwakeTriggerCanCheckIt() = with(Link()) {
        start(interactive = false, deepIdle = true)
        assertTrue(tasks.isEmpty())
        advance(8_000L)
        assertEquals(0, bindRequests)

        connected = true
        machine.onScreenOn(isDeepIdle = false)
        advance(0L)
        assertEquals(CONNECTED, state)
    }

    @Test
    fun screenOffCancelsSettleAndDeepIdleCancelsPendingRetry() = with(Link()) {
        start()
        advance(4_000L)
        machine.onPowerState(isInteractive = false, isDeepIdle = false)
        assertTrue(tasks.isEmpty())
        advance(4_000L)
        assertEquals(0, bindRequests)

        machine.onScreenOn(isDeepIdle = false)
        advance(4_000L)
        assertEquals(27_000L, nextDeadline())
        machine.onPowerState(isInteractive = true, isDeepIdle = true)
        assertTrue(tasks.isEmpty())
        advance(300_000L)
        assertEquals(1, connectTimes.size)
    }

    @Test
    fun sleepAndBleLossBothCancelAnAutomaticHandshakeAndReturnItsHolder() {
        for (cancel in listOf<(HfpAutoConnectStateMachine) -> Unit>(
            { it.onPowerState(isInteractive = false, isDeepIdle = false) },
            { it.onPowerState(isInteractive = true, isDeepIdle = true) },
            { it.onBleDisconnected() },
            { it.updateSettings(enabled = false, hfpAllowedBySystem = true, hasBluetoothConnect = true) },
            { it.updateSettings(enabled = true, hfpAllowedBySystem = false, hasBluetoothConnect = true) }
        )) {
            with(Link()) {
                start()
                advance(8_000L)
                assertTrue(coexistence.isActive)
                cancel(machine)
                assertFalse(coexistence.isActive)
                assertTrue(tasks.isEmpty())
                advance(300_000L)
                assertEquals(1, probeTimes.size)
            }
        }
    }

    @Test
    fun wristRaisesNeverResetAnExhaustedBudgetOnTheSameBleLink() = with(Link()) {
        start()
        advance(95_000L)
        assertEquals(3, connectTimes.size)
        assertTrue(tasks.isEmpty())
        connected = true
        for (asleepMs in listOf(1_000L, 10_000L, 300_000L)) {
            machine.onPowerState(isInteractive = false, isDeepIdle = false)
            advance(asleepMs)
            machine.onScreenOn(isDeepIdle = false)
            advance(10_000L)
            assertTrue(tasks.isEmpty())
        }
        assertEquals(DISCONNECTED, state)
        assertEquals(6, probeTimes.size)
        assertEquals(3, connectTimes.size)

        machine.onBleDisconnected()
        machine.onBleConnected()
        advance(8_000L)
        assertEquals(CONNECTED, state)
    }

    @Test
    fun shortWristRaiseReschedulesSuppressedRetryForTheLaterDeadline() = with(Link()) {
        start()
        advance(12_000L)
        machine.onPowerState(isInteractive = false, isDeepIdle = false)
        advance(1_000L)
        machine.onScreenOn(isDeepIdle = false)
        assertEquals(27_000L, nextDeadline())
        advance(14_000L)
        assertEquals(listOf(8_000L, 27_000L), connectTimes)
    }

    @Test
    fun pausedProbeResumesAtTheEndOfTheWakeDebounceWithoutAnotherScreenEvent() = with(Link()) {
        deferWorker = true
        start()
        advance(8_000L)
        runUntilInitialProbeQueued()
        machine.onPowerState(isInteractive = false, isDeepIdle = true)
        workerTasks.removeFirst().run()
        deferWorker = false
        connected = true
        advance(1_000L)
        machine.onScreenOn(isDeepIdle = false)
        assertEquals(18_000L, nextDeadline())
        advance(9_000L)
        assertEquals(listOf(18_000L), probeTimes)
        assertEquals(CONNECTED, state)
    }

    @Test
    fun aQuickWristRaiseResumesAnInterruptedConnectedRecheckAfterDebounce() = with(Link()) {
        connected = true
        start()
        advance(18_000L)
        assertEquals(CONNECTED, state)
        deferWorker = true
        machine.onScreenOn(isDeepIdle = false)
        advance(0L)
        runWorkerAndDeliver() // Resolve the target and queue a probe while the snapshot is CONNECTED.
        machine.onPowerState(isInteractive = false, isDeepIdle = false)
        workerTasks.removeFirst().run()
        deferWorker = false

        advance(2_000L)
        machine.onScreenOn(isDeepIdle = false)
        assertEquals(28_000L, nextDeadline())
        advance(7_999L)
        assertEquals(listOf(8_000L), probeTimes)
        advance(1L)
        assertEquals(listOf(8_000L, 28_000L), probeTimes)
        assertEquals(CONNECTED, state)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun incomingCallBypassesDozeAndExhaustionAndDebouncesDuplicateUpdates() = with(Link()) {
        start()
        advance(95_000L)
        machine.onPowerState(isInteractive = false, isDeepIdle = true)
        machine.onIncomingCall(1L)
        assertEquals(CONNECTING, state)
        assertEquals(4, connectTimes.size)
        machine.onIncomingCall(1L)

        advance(4_000L)
        assertEquals(DISCONNECTED, state)
        assertFalse(coexistence.isActive)
        assertTrue(tasks.isEmpty())
        advance(500L)
        machine.onIncomingCall(1L)
        assertEquals(4, connectTimes.size)
        machine.onIncomingCall(2L)
        assertEquals(5, connectTimes.size)
        advance(10_000L)
        machine.onIncomingCall(1L)
        machine.onIncomingCall(2L)
        assertEquals(5, connectTimes.size)
        machine.onIncomingCallRemoved(1L)
        assertEquals(5, connectTimes.size)
        machine.onIncomingCall(1L)
        assertEquals(6, connectTimes.size)
        advance(4_000L)
        machine.onAncsSessionEnded()
        machine.onIncomingCall(2L)
        assertEquals(7, connectTimes.size)
    }

    @Test
    fun callCanStartBeforeSettleAndCanReuseAnInFlightBindThroughSleep() = with(Link()) {
        autoBind = false
        start()
        machine.onIncomingCall(1L)
        assertEquals(PROXY_CONNECTING, state)
        assertEquals(1, bindRequests)
        machine.onIncomingCall(1L)
        machine.onPowerState(isInteractive = false, isDeepIdle = true)
        completeBinding()
        assertEquals(CONNECTING, state)
        connected = true
        advance(4_000L)
        assertEquals(CONNECTED, state)
        assertEquals(listOf(0L), connectTimes)
        assertFalse(coexistence.isActive)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun ancsSessionEndCancelsQueuedLookupInDoze() = with(Link()) {
        deferWorker = true
        start(interactive = false, deepIdle = true)
        machine.onIncomingCall(1L)
        machine.onAncsSessionEnded()
        workerTasks.removeFirst().run()

        assertTrue(ownerTasks.isEmpty())
        assertEquals(0, bindRequests)
        assertTrue(connectTimes.isEmpty())
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun callPromotesAnAutomaticHandshakeWithoutASecondConnect() = with(Link()) {
        start()
        advance(8_000L)
        machine.onIncomingCall(1L)
        machine.onPowerState(isInteractive = false, isDeepIdle = true)
        assertTrue(coexistence.isActive)
        connected = true
        advance(4_000L)
        assertEquals(CONNECTED, state)
        assertEquals(listOf(8_000L), connectTimes)
        assertFalse(coexistence.isActive)
    }

    @Test
    fun aNewCallRechecksAnApparentlyConnectedProfileInDoze() = with(Link()) {
        connected = true
        start()
        advance(8_000L)
        assertEquals(CONNECTED, state)
        connected = false
        liveAwake = false
        machine.onPowerState(isInteractive = false, isDeepIdle = true)
        machine.onIncomingCall(1L)
        assertEquals(CONNECTING, state)
        assertEquals(listOf(8_000L), connectTimes)
    }

    @Test
    fun missingMethodsAndPermissionErrorsLatchUntilManualReset() {
        for ((error, expected) in listOf(
            NoSuchMethodException("connect") to API_UNAVAILABLE,
            SecurityException("BLUETOOTH_PRIVILEGED") to PERMISSION_DENIED
        )) {
            with(Link()) {
                connectError = error
                start()
                advance(8_000L)
                assertEquals(expected, state)
                assertFalse(coexistence.isActive)
                assertFalse(isBound)
                advance(100_000L)
                machine.onScreenOn(isDeepIdle = false)
                machine.onIncomingCall(1L)
                machine.onBleDisconnected()
                machine.onBleConnected()
                assertTrue(tasks.isEmpty())
                assertEquals(expected, state)
                assertEquals(1, connectTimes.size)

                connectError = null
                connected = true
                machine.onManualReconnect()
                advance(0L)
                assertEquals(CONNECTED, state)
                assertEquals(2, bindRequests)
                assertEquals(1, connectTimes.size)
            }
        }
    }

    @Test
    fun bindTimeoutRetriesWithoutAUserTrigger() = with(Link()) {
        autoBind = false
        start()
        advance(8_000L)
        assertEquals(PROXY_CONNECTING, state)
        advance(6_000L)
        assertEquals(DISCONNECTED, state)
        assertEquals("HFP profile bind timed out", machine.snapshot.detail)
        assertEquals(1, bindRequests)
        assertTrue(probeTimes.isEmpty())

        autoBind = true
        assertEquals(29_000L, nextDeadline())
        advance(15_000L)
        assertEquals(CONNECTING, state)
        assertEquals(listOf(29_000L), connectTimes)
        connected = true
        advance(4_000L)
        assertEquals(CONNECTED, state)
        assertEquals(2, bindRequests)
        assertEquals(listOf(29_000L, 33_000L), probeTimes)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun bindTimeoutIsArmedBeforeRegistrationRunsOnTheWorker() = with(Link()) {
        deferWorker = true
        start()
        advance(8_000L)
        runWorkerAndDeliver() // Resolve the target. Registration is queued separately.
        assertEquals(PROXY_CONNECTING, state)
        assertEquals(0, bindRequests)
        assertEquals(14_000L, nextDeadline())

        advance(6_000L)
        assertEquals("HFP profile bind timed out", machine.snapshot.detail)
        workerTasks.removeFirst().run()
        assertEquals(0, bindRequests)
        assertTrue(ownerTasks.isEmpty())

        deferWorker = false
        connected = true
        advance(15_000L)
        assertEquals(1, bindRequests)
        assertEquals(CONNECTED, state)
    }

    @Test
    fun enforcerReenableRecoversImmediatelyAfterBindTimeout() = with(Link()) {
        autoBind = false
        start()
        advance(14_000L)
        assertEquals(DISCONNECTED, state)
        machine.updateSettings(enabled = true, hfpAllowedBySystem = false, hasBluetoothConnect = true)
        assertEquals(DISABLED, state)
        assertTrue(tasks.isEmpty())

        autoBind = true
        connected = true
        machine.updateSettings(enabled = true, hfpAllowedBySystem = true, hasBluetoothConnect = true)
        advance(0L)
        assertEquals(CONNECTED, state)
        assertEquals(2, bindRequests)
    }

    @Test
    fun bindRegistrationRejectionIsTransient() = with(Link()) {
        bindAccepted = false
        start()
        advance(8_000L)
        assertEquals(DISCONNECTED, state)
        assertTrue(probeTimes.isEmpty())
        bindAccepted = true
        connected = true
        advance(15_000L)
        assertEquals(CONNECTED, state)
    }

    @Test
    fun linkageErrorDuringConnectReleasesTheCoexistenceHolder() = with(Link()) {
        connectError = NoSuchMethodError("connect")
        start()
        advance(8_000L)
        assertEquals(API_UNAVAILABLE, state)
        assertEquals(listOf(true, false), coexistenceChanges)
        assertFalse(coexistence.isActive)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun permissionGrantClearsAPreviousBluetoothAccessError() = with(Link()) {
        connectError = SecurityException("Bluetooth access denied")
        start()
        advance(8_000L)
        assertEquals(PERMISSION_DENIED, state)
        connectError = null
        connected = true
        machine.updateSettings(
            enabled = true,
            hfpAllowedBySystem = true,
            hasBluetoothConnect = true,
            bluetoothConnectJustGranted = true
        )
        advance(0L)
        assertEquals(CONNECTED, state)
        assertEquals(2, bindRequests)
    }

    @Test
    fun aDueTimerCannotUseBluetoothBeforeTheScreenOffBroadcastArrives() = with(Link()) {
        start()
        liveAwake = false
        advance(8_000L)
        assertEquals(0, bindRequests)
        assertTrue(probeTimes.isEmpty())
        assertTrue(connectTimes.isEmpty())
        machine.onPowerState(isInteractive = false, isDeepIdle = false)
        liveAwake = true
        connected = true
        machine.onScreenOn(isDeepIdle = false)
        advance(0L)
        assertEquals(CONNECTED, state)
    }

    @Test
    fun queuedProbeHonorsLivePowerEvenIfTheOwnerHasNotReceivedScreenOff() = with(Link()) {
        deferWorker = true
        start()
        advance(8_000L)
        runUntilInitialProbeQueued()
        assertEquals(PROXY_CONNECTING, state)

        liveAwake = false
        runWorkerAndDeliver()
        machine.onPowerState(isInteractive = false, isDeepIdle = false)
        assertTrue(probeTimes.isEmpty())
        assertTrue(connectTimes.isEmpty())
        assertFalse(coexistence.isActive)
    }

    @Test
    fun coexistenceCeilingExpiresWhileConnectIsOutstandingAndDiscardsLateCompletion() = with(Link()) {
        deferWorker = true
        start()
        advance(8_000L)
        runUntilInitialProbeQueued()
        runWorkerAndDeliver()
        assertTrue(coexistence.isActive)

        workerTasks.removeFirst().run()
        assertEquals(listOf(true), coexistenceAtConnect)
        advance(6_000L)
        assertEquals(DISCONNECTED, state)
        assertFalse(coexistence.isActive)
        val published = publications.toList()
        ownerTasks.removeFirst().run()
        assertEquals(published, publications)
        assertEquals(listOf(8_000L), probeTimes)
    }

    @Test
    fun idleCallCoexistenceExpiresOnActivityUsingElapsedTime() = with(Link()) {
        start(interactive = false, deepIdle = true)
        liveAwake = false
        machine.onIncomingCall(1L)
        advance(0L)
        assertTrue(coexistence.isActive)
        now += 6_000L
        machine.onActivity()
        assertFalse(coexistence.isActive)
        assertEquals(DISCONNECTED, state)
        assertEquals(listOf(6_000L, 0L), callWakeLockHolds)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun repeatedScreenOffBeforeDispatchPreservesAllThreeConnectAttempts() = with(Link()) {
        deferWorker = true
        start()
        advance(8_000L)
        runUntilInitialProbeQueued()
        repeat(4) { interruption ->
            if (interruption > 0) runWorkerAndDeliver() // Reuse the bound proxy after target lookup.
            runWorkerAndDeliver() // Probe returns false, so connect is queued.
            assertTrue(coexistence.isActive)

            machine.onPowerState(isInteractive = false, isDeepIdle = false)
            workerTasks.removeFirst().run()
            assertFalse(coexistence.isActive)
            assertTrue(connectTimes.isEmpty())
            assertTrue(ownerTasks.isEmpty())

            machine.onScreenOn(isDeepIdle = false)
            if (interruption < 3) advance(10_000L)
        }

        deferWorker = false
        val firstAttemptAt = now + 10_000L
        advance(105_000L)
        assertEquals(listOf(firstAttemptAt, firstAttemptAt + 19_000L, firstAttemptAt + 83_000L), connectTimes)
        assertEquals("Retry limit reached", machine.snapshot.detail)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun workerResultAfterBleLossOrStopDoesNotPublishOrConnect() {
        for (cancel in listOf<(HfpAutoConnectStateMachine) -> Unit>({ it.onBleDisconnected() }, { it.stop() })) {
            with(Link()) {
                deferWorker = true
                start()
                advance(8_000L)
                runUntilInitialProbeQueued()
                workerTasks.removeFirst().run()
                cancel(machine)
                val published = publications.toList()
                ownerTasks.removeFirst().run()
                assertEquals(published, publications)
                assertTrue(connectTimes.isEmpty())
                assertFalse(coexistence.isActive)
            }
        }
    }

    @Test
    fun screenOffCancelsAnAutomaticBindBeforeItCanProbe() = with(Link()) {
        autoBind = false
        start()
        advance(8_000L)
        assertEquals(PROXY_CONNECTING, state)

        machine.onPowerState(isInteractive = false, isDeepIdle = false)
        completeBinding()
        advance(100_000L)
        assertEquals(DISCONNECTED, state)
        assertFalse(isBound)
        assertEquals(1, bindRequests)
        assertTrue(probeTimes.isEmpty())
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun proxyLossCancelsVerificationAndClearsTheHfpHolder() = with(Link()) {
        start()
        advance(8_000L)
        assertEquals(CONNECTING, state)
        proxyLost?.invoke(true)

        assertEquals(DISCONNECTED, state)
        assertFalse(isBound)
        assertFalse(coexistence.isActive)
        connected = true
        advance(15_000L)
        assertEquals(CONNECTED, state)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun bluetoothTurningOffDuringVerificationLeavesTheNextBleEpisodeEligible() = with(Link()) {
        start()
        advance(8_000L)
        proxyLost?.invoke(false)
        assertEquals(IDLE, state)
        assertFalse(coexistence.isActive)
        assertFalse(isBound)
        assertTrue(tasks.isEmpty())

        connected = true
        machine.onBleConnected()
        advance(8_000L)
        assertEquals(CONNECTED, state)
        assertEquals(2, bindRequests)
    }

    @Test
    fun policyRejectionReleasesImmediatelyAndManualReconnectResetsTheLimit() = with(Link()) {
        connectAccepted = false
        start()
        advance(83_000L)
        assertEquals(POLICY_FORBIDDEN, state)
        assertEquals(listOf(8_000L, 23_000L, 83_000L), connectTimes)
        assertFalse(coexistence.isActive)
        assertTrue(tasks.isEmpty())
        advance(300_000L)
        assertEquals(3, connectTimes.size)

        connectAccepted = true
        machine.onManualReconnect()
        assertEquals(CONNECTING, state)
        assertEquals(4, connectTimes.size)
    }

    @Test
    fun classicAclDropRetriesOnlyForTheResolvedPhoneWhileAwakeAndBleConnected() = with(Link()) {
        connected = true
        start()
        advance(8_000L)
        machine.onClassicAclDisconnected("02:00:00:00:00:02")
        assertEquals(CONNECTED, state)
        assertTrue(tasks.isEmpty())

        connected = false
        machine.onClassicAclDisconnected(PHONE_MAC.lowercase())
        assertEquals(DISCONNECTED, state)
        assertEquals(23_000L, nextDeadline())
        advance(15_000L)
        assertEquals(listOf(23_000L), connectTimes)
        machine.onBleDisconnected()
        machine.onClassicAclDisconnected(PHONE_MAC)
        assertEquals(IDLE, state)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun sleepingAclDropStaysQuietUntilScreenOnOrARealCall() = with(Link()) {
        connected = true
        start()
        advance(8_000L)
        machine.onPowerState(isInteractive = false, isDeepIdle = true)
        connected = false
        machine.onClassicAclDisconnected(PHONE_MAC)
        machine.onClassicAclConnected(PHONE_MAC)
        assertEquals(DISCONNECTED, state)
        assertTrue(tasks.isEmpty())
        advance(300_000L)
        assertTrue(connectTimes.isEmpty())

        machine.onIncomingCall(1L)
        assertEquals(CONNECTING, state)
        assertEquals(1, connectTimes.size)
    }

    @Test
    fun classicAclRecoveryChecksOnceWithoutWaitingForTheDropTimer() = with(Link()) {
        connected = true
        start()
        advance(8_000L)
        machine.onClassicAclDisconnected(PHONE_MAC)
        machine.onClassicAclConnected(PHONE_MAC)
        machine.onClassicAclConnected(PHONE_MAC)
        advance(0L)
        assertEquals(CONNECTED, state)
        assertEquals(listOf(8_000L, 8_000L), probeTimes)
        assertTrue(connectTimes.isEmpty())
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun aNewClassicBondCanTriggerDiscoveryWithoutPollingForIt() = with(Link()) {
        bonded = false
        start()
        advance(8_000L)
        assertEquals(NO_CLASSIC_BOND, state)
        assertEquals(0, bindRequests)
        assertTrue(tasks.isEmpty())

        bonded = true
        connected = true
        machine.onBondChanged(PHONE_MAC, bonded = true)
        advance(0L)
        assertEquals(CONNECTED, state)
        assertEquals(1, bindRequests)
        bonded = false
        machine.onBondChanged(PHONE_MAC, bonded = false)
        advance(0L)
        assertEquals(NO_CLASSIC_BOND, state)
        assertFalse(isBound)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun ambiguousAclDropVerifiesWithoutImmediatelyConnecting() = with(Link()) {
        connected = true
        start()
        advance(8_000L)
        machine.onClassicAclDisconnected(PHONE_MAC, verifyBeforeDisconnect = true)
        advance(0L)
        assertEquals(CONNECTED, state)
        assertEquals(2, probeTimes.size)
        assertTrue(tasks.isEmpty())

        machine.onPowerState(isInteractive = false, isDeepIdle = true)
        machine.onClassicAclDisconnected(PHONE_MAC, verifyBeforeDisconnect = true)
        connected = false
        advance(100_000L)
        assertEquals(CONNECTED, state)
        assertEquals(2, probeTimes.size)
        machine.onScreenOn(isDeepIdle = false)
        advance(0L)
        assertEquals(DISCONNECTED, state)
        assertEquals(3, probeTimes.size)
        assertTrue(connectTimes.isEmpty())
        assertEquals(123_000L, nextDeadline())
    }

    @Test
    fun positiveProbeSampledBeforeAnAmbiguousAclDropCannotConfirmTheLink() = with(Link()) {
        connected = true
        start()
        advance(18_000L)
        deferWorker = true
        machine.onScreenOn(isDeepIdle = false)
        advance(0L)
        runWorkerAndDeliver() // Lookup hands off to the probe.
        workerTasks.removeFirst().run() // The worker samples true and queues the result.
        machine.onClassicAclDisconnected(PHONE_MAC, verifyBeforeDisconnect = true)
        connected = false

        ownerTasks.removeFirst().run()
        assertEquals(CONNECTED, state)
        assertEquals(18_000L, nextDeadline())
        advance(0L)
        runWorkerAndDeliver() // Fresh ACL confirmation, without a connect.
        assertEquals(listOf(8_000L, 18_000L, 18_000L), probeTimes)
        assertEquals(DISCONNECTED, state)
        assertTrue(connectTimes.isEmpty())
        assertEquals(33_000L, nextDeadline())
    }

    @Test
    fun ambiguousAclDropInvalidatesAPositiveConnectVerificationInFlight() = with(Link()) {
        start()
        advance(8_000L)
        assertEquals(CONNECTING, state)
        connected = true
        deferWorker = true
        advance(4_000L)
        workerTasks.removeFirst().run() // Sample true before the ACL disconnect.
        machine.onClassicAclDisconnected(PHONE_MAC, verifyBeforeDisconnect = true)
        connected = false

        ownerTasks.removeFirst().run()
        assertTrue(publications.none { it.state == CONNECTED })
        assertFalse(coexistence.isActive)
        assertEquals(12_000L, nextDeadline())

        advance(0L)
        runWorkerAndDeliver() // Lookup.
        runWorkerAndDeliver() // Fresh negative probe.
        assertEquals(listOf(8_000L, 12_000L, 12_000L), probeTimes)
        assertTrue(publications.none { it.state == CONNECTED })
        runWorkerAndDeliver() // Connect after the negative probe.
        assertEquals(listOf(8_000L, 12_000L), connectTimes)
    }

    @Test
    fun confirmedAclDropInvalidatesTheInitialPositiveProbeWithOrWithoutAnExistingProxy() {
        for (initiallyBound in listOf(false, true)) {
            with(Link(initiallyBound)) {
                connected = true
                deferWorker = true
                start()
                advance(8_000L)
                if (initiallyBound) runWorkerAndDeliver() else runUntilInitialProbeQueued()
                assertEquals(if (initiallyBound) DISCONNECTED else PROXY_CONNECTING, state)
                workerTasks.removeFirst().run()
                machine.onClassicAclDisconnected(PHONE_MAC)
                connected = false

                ownerTasks.removeFirst().run()
                assertTrue(publications.none { it.state == CONNECTED })
                assertFalse(coexistence.isActive)
                assertEquals(8_000L, nextDeadline())
                advance(0L)
                runWorkerAndDeliver() // Replacement lookup.
                runWorkerAndDeliver() // Fresh negative probe.
                assertTrue(publications.none { it.state == CONNECTED })
                runWorkerAndDeliver() // Connect after the fresh probe.
                assertEquals(listOf(8_000L, 8_000L), probeTimes)
                assertEquals(listOf(8_000L), connectTimes)
                assertEquals(CONNECTING, state)
            }
        }
    }

    @Test
    fun ambiguousAclDropRestartsAnActiveCallProbeInDoze() = with(Link()) {
        connected = true
        start()
        advance(8_000L)
        assertEquals(CONNECTED, state)
        liveAwake = false
        machine.onPowerState(isInteractive = false, isDeepIdle = true)
        deferWorker = true
        machine.onIncomingCall(1L)
        runWorkerAndDeliver() // Lookup.
        workerTasks.removeFirst().run() // Sample true before the ACL disconnect.
        machine.onClassicAclDisconnected(PHONE_MAC, verifyBeforeDisconnect = true)
        connected = false

        ownerTasks.removeFirst().run()
        machine.onIncomingCall(1L) // The repeated ANCS update is deduplicated.
        runWorkerAndDeliver() // Replacement lookup.
        runWorkerAndDeliver() // Fresh probe.
        runWorkerAndDeliver() // Connect while still in Doze.
        assertEquals(listOf(8_000L, 8_000L, 8_000L), probeTimes)
        assertEquals(listOf(8_000L), connectTimes)
        assertEquals(CONNECTING, state)
        assertEquals(listOf(6_000L), callWakeLockHolds)
    }

    @Test
    fun confirmedAclDropRestartsAnActiveCallProbeInDoze() = with(Link()) {
        connected = true
        deferWorker = true
        liveAwake = false
        start(interactive = false, deepIdle = true)
        machine.onIncomingCall(1L)
        runUntilInitialProbeQueued()
        assertEquals(PROXY_CONNECTING, state)
        workerTasks.removeFirst().run()
        machine.onClassicAclDisconnected(PHONE_MAC)
        connected = false

        ownerTasks.removeFirst().run()
        assertTrue(publications.none { it.state == CONNECTED })
        runWorkerAndDeliver() // Replacement lookup.
        runWorkerAndDeliver() // Fresh probe.
        runWorkerAndDeliver() // Connect while still in Doze.
        assertEquals(listOf(0L, 0L), probeTimes)
        assertEquals(listOf(0L), connectTimes)
        assertEquals(CONNECTING, state)
        assertEquals(listOf(6_000L), callWakeLockHolds)
    }

    @Test
    fun confirmedAclDropRetriesAfterFailedCallVerificationInDozeUntilBudgetIsExhausted() =
        with(Link(initiallyBound = true)) {
            liveAwake = false
            start(interactive = false, deepIdle = true)
            machine.onIncomingCall(1L)

            for (failedAttempts in 1..3) {
                advance(4_000L)
                assertEquals(DISCONNECTED, state)
                assertFalse(coexistence.isActive)
                assertTrue(tasks.isEmpty())
                machine.onIncomingCall(1L)
                assertEquals(failedAttempts, connectTimes.size)

                if (failedAttempts < 3) {
                    machine.onClassicAclDisconnected(PHONE_MAC)
                    assertEquals(CONNECTING, state)
                    assertEquals(now, connectTimes.last())
                    assertTrue(coexistence.isActive)
                }
            }

            repeat(3) {
                machine.onClassicAclConnected(PHONE_MAC)
                machine.onClassicAclDisconnected(PHONE_MAC)
            }
            assertEquals(listOf(0L, 4_000L, 8_000L), connectTimes)
            assertEquals(
                HfpAutoConnectSnapshot(DISCONNECTED, "Retry limit reached", HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE),
                machine.snapshot
            )
            assertTrue(tasks.isEmpty())
        }

    @Test
    fun confirmedAclDropRestartsAConnectingCallInDoze() = with(Link(initiallyBound = true)) {
        liveAwake = false
        start(interactive = false, deepIdle = true)
        machine.onIncomingCall(1L)
        assertEquals(CONNECTING, state)
        advance(1_000L)

        machine.onClassicAclDisconnected(PHONE_MAC)
        assertEquals(CONNECTING, state)
        assertEquals(listOf(0L, 1_000L), probeTimes)
        assertEquals(listOf(0L, 1_000L), connectTimes)
        assertEquals(listOf(6_000L, 0L, 6_000L), callWakeLockHolds)
        assertTrue(coexistence.isActive)

        advance(1_000L)
        machine.onClassicAclDisconnected(PHONE_MAC)
        assertEquals(CONNECTING, state)
        advance(1_000L)
        machine.onClassicAclDisconnected(PHONE_MAC)
        assertEquals(
            HfpAutoConnectSnapshot(DISCONNECTED, "Retry limit reached", HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE),
            machine.snapshot
        )
        assertEquals(listOf(0L, 1_000L, 2_000L), connectTimes)
        assertFalse(coexistence.isActive)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun confirmedAclDropReconnectsAnActiveCallAfterHfpWasVerifiedInDoze() = with(Link(initiallyBound = true)) {
        connected = true
        liveAwake = false
        start(interactive = false, deepIdle = true)
        machine.onIncomingCall(1L)
        assertEquals(CONNECTED, state)
        advance(1_000L)

        connected = false
        machine.onClassicAclDisconnected(PHONE_MAC)
        assertEquals(CONNECTING, state)
        machine.onIncomingCall(1L)
        assertEquals(listOf(0L, 1_000L), probeTimes)
        assertEquals(listOf(1_000L), connectTimes)
        assertEquals(listOf(6_000L), callWakeLockHolds)
    }

    @Test
    fun confirmedAclDropRestartsAConnectingManualAttemptBeforeBleSettle() = with(Link(initiallyBound = true)) {
        start()
        machine.onManualReconnect()
        assertEquals(CONNECTING, state)
        advance(1_000L)

        machine.onClassicAclDisconnected(PHONE_MAC)
        assertEquals(CONNECTING, state)
        assertEquals(listOf(0L, 1_000L), probeTimes)
        assertEquals(listOf(0L, 1_000L), connectTimes)
    }

    @Test
    fun confirmedAclDropsExhaustManualRetriesUntilAnotherManualReconnect() = with(Link(initiallyBound = true)) {
        start()
        machine.onManualReconnect()

        for (attempt in 1..3) {
            assertEquals(CONNECTING, state)
            assertEquals(attempt, connectTimes.size)
            advance(1_000L)
            machine.onClassicAclDisconnected(PHONE_MAC)
        }

        assertEquals(listOf(0L, 1_000L, 2_000L), connectTimes)
        assertEquals(
            HfpAutoConnectSnapshot(DISCONNECTED, "Retry limit reached", HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE),
            machine.snapshot
        )
        assertFalse(coexistence.isActive)
        advance(300_000L)
        assertEquals(3, connectTimes.size)

        machine.onManualReconnect()
        assertEquals(CONNECTING, state)
        assertEquals(4, connectTimes.size)

        machine.onClassicAclDisconnected(PHONE_MAC)
        assertEquals(CONNECTING, state)
        assertEquals(5, connectTimes.size)
    }

    @Test
    fun confirmedAclDropRestartsAManualCheckOfAConnectedProfileBeforeBleSettle() = with(Link(initiallyBound = true)) {
        connected = true
        start()
        machine.onManualReconnect()
        assertEquals(CONNECTED, state)
        advance(1_000L)
        deferWorker = true
        machine.onManualReconnect()
        runWorkerAndDeliver() // Manual lookup.
        workerTasks.removeFirst().run() // Sample a positive probe before the drop.

        connected = false
        machine.onClassicAclDisconnected(PHONE_MAC)
        ownerTasks.removeFirst().run()
        assertEquals(DISCONNECTED, state)
        runWorkerAndDeliver() // Replacement lookup.
        runWorkerAndDeliver() // Fresh negative probe.
        runWorkerAndDeliver() // Immediate reconnect before BLE settle.
        assertEquals(CONNECTING, state)
        assertEquals(listOf(0L, 1_000L, 1_000L), probeTimes)
        assertEquals(listOf(1_000L), connectTimes)
    }

    @Test
    fun classicAclDropRestartsAManualProbeBeforeBleSettle() {
        for (verifyBeforeDisconnect in listOf(false, true)) {
            with(Link()) {
                connected = true
                deferWorker = true
                start()
                machine.onManualReconnect()
                runUntilInitialProbeQueued()
                assertEquals(PROXY_CONNECTING, state)
                workerTasks.removeFirst().run()
                machine.onClassicAclDisconnected(PHONE_MAC, verifyBeforeDisconnect)
                connected = false

                ownerTasks.removeFirst().run()
                assertTrue(publications.none { it.state == CONNECTED })
                runWorkerAndDeliver() // Replacement lookup.
                runWorkerAndDeliver() // Fresh probe.
                runWorkerAndDeliver() // Connect before the automatic BLE settle timer.
                assertEquals(listOf(0L, 0L), probeTimes)
                assertEquals(listOf(0L), connectTimes)
            }
        }
    }

    @Test
    fun manualReconnectIsConsumedOnceOnBleConnection() = with(Link()) {
        machine.updateSettings(enabled = true, hfpAllowedBySystem = true, hasBluetoothConnect = true)
        machine.onPowerState(isInteractive = true, isDeepIdle = false)
        machine.onManualReconnect()
        machine.onManualReconnect()
        assertEquals(IDLE, state)
        assertTrue(tasks.isEmpty())

        machine.onBleConnected()
        advance(0L)
        assertEquals(listOf(0L), connectTimes)
        assertEquals(CONNECTING, state)
        machine.onBleDisconnected()
        machine.onBleConnected()
        advance(7_999L)
        assertEquals(1, connectTimes.size)
    }

    @Test
    fun disablingClearsPendingManualReconnect() = with(Link()) {
        machine.updateSettings(enabled = true, hfpAllowedBySystem = true, hasBluetoothConnect = true)
        machine.onPowerState(isInteractive = true, isDeepIdle = false)
        machine.onManualReconnect()
        machine.updateSettings(enabled = false, hfpAllowedBySystem = true, hasBluetoothConnect = true)
        machine.updateSettings(enabled = true, hfpAllowedBySystem = true, hasBluetoothConnect = true)
        machine.onBleConnected()
        advance(7_999L)
        assertEquals(0, bindRequests)
    }

    @Test
    fun turboChecksTheInitialProfileWithoutConnecting() {
        for (alreadyConnected in listOf(false, true)) with(Link()) {
            connected = alreadyConnected
            start(autoTurbo = true, interactive = false)
            advance(8_000)
            assertTrue(connectTimes.isEmpty())
            if (alreadyConnected) {
                assertEquals(DISCONNECTING, state)
                assertEquals(listOf(8_000L), disconnectTimes)
                assertFalse(setupSkipped.last())
                connected = false
                advance(3_000) // The profile broadcast can be missed even when the disconnect succeeds.
            }
            assertEquals(TURBO_IDLE, state)
            assertTrue(setupSkipped.last())
        }
    }

    @Test
    fun turboIncomingCallRestoresSetupBeforeSettleOrFromStandby() {
        for (fromStandby in listOf(false, true)) with(Link(initiallyBound = true)) {
            start(autoTurbo = true, interactive = false)
            if (fromStandby) {
                advance(8_000)
                assertEquals(TURBO_IDLE, state)
            }
            machine.onIncomingCall(10)
            assertFalse(setupSkipped.last())
            assertEquals(listOf(now), connectTimes)
            profileChanged(BluetoothProfile.STATE_CONNECTED)
            machine.onIncomingCall(11)
            machine.onIncomingCallRemoved(10)
            advance(12_000)
            assertTrue(disconnectTimes.isEmpty())
            machine.onAncsSessionEnded()
            advance(11_999)
            assertTrue(disconnectTimes.isEmpty())
            advance(1)
            assertEquals(DISCONNECTING, state)
            profileChanged(BluetoothProfile.STATE_DISCONNECTED)
            assertEquals(TURBO_IDLE, state)
            assertTrue(setupSkipped.last())
        }
    }

    @Test
    fun phoneCallWakesTurboHfpInDozeAndStartsCooldownOnlyAfterCallEnds() = with(Link(initiallyBound = true)) {
        start(autoTurbo = true, interactive = false, deepIdle = true)
        advance(8_000)
        assertEquals(TURBO_IDLE, state)

        machine.onPhoneCallStateChanged(true)
        assertEquals(listOf(now), connectTimes)
        assertFalse(setupSkipped.last())
        profileChanged(BluetoothProfile.STATE_CONNECTED)
        advance(30_000)
        assertEquals(CONNECTED, state)
        assertTrue(disconnectTimes.isEmpty())

        machine.onPhoneCallStateChanged(false)
        advance(11_999)
        assertTrue(disconnectTimes.isEmpty())
        advance(1)
        assertEquals(listOf(now), disconnectTimes)
        assertEquals(DISCONNECTING, state)
    }

    @Test
    fun turboDialerRefreshesTheHoldAndChecksProfileCallsAndAudioBeforeDisconnecting() = with(Link()) {
        start(autoTurbo = true, interactive = false)
        advance(8_000)
        machine.onOutgoingCallUiActivity()
        assertFalse(setupSkipped.last())
        assertEquals(listOf(8_000L), connectTimes)
        profileChanged(BluetoothProfile.STATE_CONNECTED)
        advance(20_000)
        machine.onOutgoingCallUiActivity()
        advance(HfpAutoConnectStateMachine.OUTGOING_CALL_UI_HOLD_MS - 1)
        assertTrue(disconnectTimes.isEmpty())
        profileCallActive = true
        advance(1)
        assertEquals(CONNECTED, state)
        assertTrue(disconnectTimes.isEmpty())
        profileCallActive = false
        audioInCall = true
        advance(10_000)
        assertTrue(disconnectTimes.isEmpty())
        machine.onHfpCallOrAudioStateChanged(true)
        audioInCall = false
        machine.onHfpCallOrAudioStateChanged(false)
        advance(11_999)
        assertTrue(disconnectTimes.isEmpty())
        advance(1)
        assertEquals(DISCONNECTING, state)
        profileChanged(BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(TURBO_IDLE, state)
        assertTrue(setupSkipped.last())
    }

    @Test
    fun outgoingCallWithoutTurboRestartsHfpDuringBackoffAndAfterExhaustion() {
        for (exhaustRetries in listOf(false, true)) with(Link()) {
            bindAccepted = false
            start()
            advance(HfpAutoConnectStateMachine.POST_BLE_SETTLE_DELAY_MS)
            if (exhaustRetries) advance(15_000L + 60_000L)
            assertEquals(DISCONNECTED, state)
            assertEquals(
                if (exhaustRetries) HfpDiagnosticReason.RETRY_LIMIT_REACHED else HfpDiagnosticReason.PROXY_BIND_FAILED,
                machine.snapshot.reason
            )
            machine.onPowerState(isInteractive = false, isDeepIdle = false)

            machine.onOutgoingCallUiActivity()
            assertEquals(DISCONNECTED, state)
            assertEquals(HfpDiagnosticReason.PROXY_BIND_FAILED, machine.snapshot.reason)

            bindAccepted = true
            setupSkipped.clear()
            machine.onOutgoingCallUiActivity()
            advance(0)

            assertEquals(listOf(false), setupSkipped)
            assertEquals(listOf(now), connectTimes)
            assertEquals(CONNECTING, state)
            profileChanged(BluetoothProfile.STATE_CONNECTED)
            assertEquals(listOf(false, false), setupSkipped)
            assertEquals(CONNECTED, state)
            assertEquals(HfpDiagnosticReason.NONE, machine.snapshot.reason)
        }
    }

    @Test
    fun turboOutgoingCallReconnectsWhenConnectedStateIsStale() {
        for (unverifiedDisconnect in listOf(false, true)) with(Link(initiallyBound = true)) {
            connected = unverifiedDisconnect
            start(autoTurbo = true)
            advance(HfpAutoConnectStateMachine.POST_BLE_SETTLE_DELAY_MS)
            if (unverifiedDisconnect) {
                assertEquals(DISCONNECTING, state)
                advance(3_000L)
                assertEquals(HfpDiagnosticReason.TURBO_DISCONNECT_UNVERIFIED, machine.snapshot.reason)
            } else {
                machine.onOutgoingCallUiActivity()
                profileChanged(BluetoothProfile.STATE_CONNECTED)
                machine.onClassicAclDisconnected(PHONE_MAC, verifyBeforeDisconnect = true)
                assertEquals(HfpDiagnosticReason.NONE, machine.snapshot.reason)
            }
            assertEquals(CONNECTED, state)
            connected = false
            val previousAttempts = connectTimes.size

            machine.onOutgoingCallUiActivity()

            assertEquals(previousAttempts + 1, connectTimes.size)
            assertEquals(now, connectTimes.last())
            assertEquals(CONNECTING, state)
        }
    }

    @Test
    fun turboOutgoingCallFailureReturnsToIdleAtEndOfHoldWithScreenOff() = with(Link(initiallyBound = true)) {
        start(autoTurbo = true)
        advance(HfpAutoConnectStateMachine.POST_BLE_SETTLE_DELAY_MS)
        machine.onOutgoingCallUiActivity()
        val verifyDelay = HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS
        advance(verifyDelay)
        assertEquals(DISCONNECTED, state)
        machine.onPowerState(isInteractive = false, isDeepIdle = false)

        advance(HfpAutoConnectStateMachine.OUTGOING_CALL_UI_HOLD_MS - verifyDelay - 1)
        assertEquals(DISCONNECTED, state)
        assertFalse(setupSkipped.last())
        advance(1)

        assertEquals(TURBO_IDLE, state)
        assertTrue(setupSkipped.last())
    }

    @Test
    fun turboRetryExhaustionCancelsPendingIdleCheckAndPreservesDiagnostic() = with(Link(initiallyBound = true)) {
        start(autoTurbo = true)
        advance(HfpAutoConnectStateMachine.POST_BLE_SETTLE_DELAY_MS)
        connectAccepted = false
        audioInCall = true
        machine.onOutgoingCallUiActivity()
        advance(15_000L + 60_000L)
        assertEquals(3, connectTimes.size)
        assertEquals(HfpDiagnosticReason.RETRY_LIMIT_REACHED, machine.snapshot.reason)
        audioInCall = false
        machine.onPowerState(isInteractive = false, isDeepIdle = false)

        assertTrue(tasks.isEmpty())
        advance(HfpAutoConnectStateMachine.OUTGOING_CALL_UI_HOLD_MS)
        assertEquals(HfpDiagnosticReason.RETRY_LIMIT_REACHED, machine.snapshot.reason)
        assertFalse(setupSkipped.last())
    }

    @Test
    fun turboCallDuringDisconnectReconnectsOnBroadcastOrUrgentFallback() {
        for (broadcast in listOf(false, true)) with(Link(initiallyBound = true)) {
            connected = true
            start(autoTurbo = true)
            advance(8_000)
            assertEquals(DISCONNECTING, state)
            if (broadcast) machine.onIncomingCall(12) else machine.onOutgoingCallUiActivity()
            assertFalse(setupSkipped.last())
            assertTrue(connectTimes.isEmpty())
            if (broadcast) {
                profileChanged(BluetoothProfile.STATE_DISCONNECTED)
            } else {
                connected = false
                advance(599)
                assertTrue(connectTimes.isEmpty())
                advance(1)
                profileChanged(BluetoothProfile.STATE_DISCONNECTED) // Late delivery cannot launch a second connect.
            }
            assertEquals(CONNECTING, state)
            assertEquals(listOf(now), connectTimes)
            assertFalse(setupSkipped.last())
        }
    }

    @Test
    fun turboCallArrivingBeforeDisconnectDispatchCancelsTheDisconnect() = with(Link(initiallyBound = true)) {
        connected = true
        deferWorker = true
        start(autoTurbo = true)
        advance(8_000)
        runWorkerAndDeliver() // Lookup.
        runWorkerAndDeliver() // Idle verification queues the disconnect.
        assertEquals(DISCONNECTING, state)
        machine.onIncomingCall(20)
        runWorkerAndDeliver() // The worker sees that the call has claimed priority.
        runWorkerAndDeliver() // Urgent lookup.
        runWorkerAndDeliver() // The existing connection is verified.
        assertEquals(CONNECTED, state)
        assertTrue(disconnectTimes.isEmpty())
        assertTrue(connectTimes.isEmpty())
        assertFalse(setupSkipped.last())
    }

    @Test
    fun turboOffRestoresSetupAndResumesNormalConnect() = with(Link()) {
        start(autoTurbo = true)
        advance(8_000)
        assertEquals(TURBO_IDLE, state)
        machine.updateSettings(true, true, true, autoTurboEnabled = false)
        assertFalse(setupSkipped.last())
        advance(0)
        assertEquals(CONNECTING, state)
        assertEquals(listOf(8_000L), connectTimes)
    }

    @Test
    fun enablingTurboChecksTheExistingLinkAndManualReconnectHoldsForOneMinute() = with(Link()) {
        connected = true
        start()
        advance(8_000)
        assertEquals(CONNECTED, state)
        machine.updateSettings(true, true, true, autoTurboEnabled = true)
        advance(0)
        assertEquals(DISCONNECTING, state)
        profileChanged(BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(TURBO_IDLE, state)
        machine.onManualReconnect()
        assertFalse(setupSkipped.last())
        assertEquals(listOf(8_000L), connectTimes)
        profileChanged(BluetoothProfile.STATE_CONNECTED)
        advance(59_999)
        assertEquals(1, disconnectTimes.size)
        advance(1)
        assertEquals(DISCONNECTING, state)
        assertEquals(listOf(8_000L, 68_000L), disconnectTimes)
    }

    @Test
    fun turboRejectionKeepsSetupRestoredAndNormalConnectAvailable() = with(Link(initiallyBound = true)) {
        connected = true
        disconnectError = HfpApiUnavailableException("disconnect unavailable")
        start(autoTurbo = true)
        advance(8_000)
        assertEquals(CONNECTED, state)
        assertFalse(setupSkipped.last())
        assertTrue(true !in setupSkipped)
        profileChanged(BluetoothProfile.STATE_DISCONNECTED)
        machine.onIncomingCall(42)
        assertEquals(listOf(8_000L), connectTimes)
        assertFalse(setupSkipped.last())
    }

    @Test
    fun turboClearsSetupOnBleLossStopAndHfpDisable() {
        for (clear in listOf<(HfpAutoConnectStateMachine) -> Unit>(
            { it.onBleDisconnected() }, { it.stop() }, { it.updateSettings(false, true, true, autoTurboEnabled = true) }
        )) with(Link()) {
            start(autoTurbo = true)
            advance(8_000)
            assertTrue(setupSkipped.last())
            clear(machine)
            advance(60_000)
            assertFalse(setupSkipped.last())
        }
    }

    @Test
    fun repeatedOutgoingCallAcceptedConnectThenProbeFalseDetectsClassicRejectionAcrossResetBackoff() =
        with(Link(initiallyBound = true)) {
            start(autoTurbo = true)
            advance(8_000L)
            assertEquals(TURBO_IDLE, state)

            // First outgoing call UI trigger: connect() accepted, post-connect probe returns false.
            machine.onOutgoingCallUiActivity()
            assertEquals(CONNECTING, state)
            assertEquals(1, connectTimes.size)
            advance(HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS)
            assertEquals(DISCONNECTED, state)
            assertEquals(HfpDiagnosticReason.NONE, machine.snapshot.reason)

            // Second outgoing call UI trigger calls requestUrgentCallConnect() -> resetBackoff().
            // consecutiveAcceptedConnectDrops MUST survive resetBackoff() and report HCI 0x0d symptom.
            machine.onOutgoingCallUiActivity()
            assertEquals(CONNECTING, state)
            assertEquals(2, connectTimes.size)
            advance(HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS)
            assertEquals(DISCONNECTED, state)
            assertEquals(HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE, machine.snapshot.reason)

            machine.onPowerState(isInteractive = false, isDeepIdle = false)
            assertTrue(tasks.isEmpty())
            advance(HfpAutoConnectStateMachine.OUTGOING_CALL_UI_HOLD_MS)
            assertEquals(DISCONNECTED, state)
            assertEquals(HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE, machine.snapshot.reason)
            assertFalse(setupSkipped.last())
        }

    @Test
    fun classicRejectionSurvivesRetryExhaustionAndResetsOnVerifyBleLossOrDisable() {
        with(Link(initiallyBound = true)) {
            start()
            advance(8_000L) // initial attempt: connect=true, probe=false (drop #1)
            advance(HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS)
            assertEquals(HfpDiagnosticReason.NONE, machine.snapshot.reason)

            // Retry #1 (15s) -> drop #2 -> CLASSIC_REJECTED_BY_PHONE
            advance(15_000L + HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS)
            assertEquals(HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE, machine.snapshot.reason)

            // Exhaust retries (60s, 300s) -> reason MUST remain CLASSIC_REJECTED_BY_PHONE, not RETRY_LIMIT_REACHED
            advance(60_000L + HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS)
            advance(300_000L + HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS)
            assertEquals(DISCONNECTED, state)
            assertEquals("Retry limit reached", machine.snapshot.detail)
            assertEquals(HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE, machine.snapshot.reason)

            // Manual verify success resets consecutiveAcceptedConnectDrops to 0.
            connected = true
            machine.onManualReconnect()
            assertEquals(CONNECTED, state)
            assertEquals(HfpDiagnosticReason.NONE, machine.snapshot.reason)

            connected = false
            profileChanged(BluetoothProfile.STATE_DISCONNECTED)
            advance(HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS)
            assertEquals(DISCONNECTED, state)
            assertEquals(HfpDiagnosticReason.NONE, machine.snapshot.reason)
        }

        // BLE disconnect and HFP disable also reset consecutiveAcceptedConnectDrops.
        for (resetAction in listOf<(Link) -> Unit>(
            { link ->
                link.machine.onBleDisconnected()
                link.machine.onBleConnected()
                link.advance(8_000L)
            },
            { link ->
                link.machine.updateSettings(enabled = false, hfpAllowedBySystem = true, hasBluetoothConnect = true)
                link.machine.updateSettings(enabled = true, hfpAllowedBySystem = true, hasBluetoothConnect = true)
            }
        )) {
            with(Link(initiallyBound = true)) {
                start()
                advance(8_000L + HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS)
                assertEquals(HfpDiagnosticReason.NONE, machine.snapshot.reason)

                resetAction(this)
                advance(8_000L + HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS)
                assertEquals(HfpDiagnosticReason.NONE, machine.snapshot.reason)

                advance(15_000L + HfpAutoConnectStateMachine.CONNECT_VERIFY_DELAY_MS)
                assertEquals(HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE, machine.snapshot.reason)
            }
        }
    }

    @Test
    fun immediateDisconnectWhileConnectingCountsTowardsClassicRejection() = with(Link(initiallyBound = true)) {
        start()
        advance(8_000L)
        assertEquals(CONNECTING, state)
        profileChanged(BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(DISCONNECTED, state)
        assertEquals(HfpDiagnosticReason.NONE, machine.snapshot.reason)

        advance(15_000L)
        assertEquals(CONNECTING, state)
        profileChanged(BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(DISCONNECTED, state)
        assertEquals(HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE, machine.snapshot.reason)
    }

    @Test
    fun mapsBondPermissionSysProxyPolicyApiAndGenericRetryLimitReasons() {
        with(Link()) {
            start(enabled = true, systemAllowed = false, hasPermission = true)
            assertEquals(DISABLED, state)
            assertEquals(HfpDiagnosticReason.SYSPROXY_HFP_OFF, machine.snapshot.reason)

            machine.updateSettings(enabled = true, hfpAllowedBySystem = true, hasBluetoothConnect = false)
            assertEquals(PERMISSION_DENIED, state)
            assertEquals(HfpDiagnosticReason.MISSING_BLUETOOTH_CONNECT, machine.snapshot.reason)
        }

        with(Link()) {
            bonded = false
            start()
            advance(8_000L)
            assertEquals(NO_CLASSIC_BOND, state)
            assertEquals(HfpDiagnosticReason.NO_CLASSIC_BOND, machine.snapshot.reason)
        }

        with(Link(initiallyBound = true)) {
            connectAccepted = false
            start()
            advance(8_000L)
            assertEquals(POLICY_FORBIDDEN, state)
            assertEquals(HfpDiagnosticReason.POLICY_FORBIDDEN, machine.snapshot.reason)
        }

        with(Link(initiallyBound = true)) {
            connectError = HfpApiUnavailableException("no connect api")
            start()
            advance(8_000L)
            assertEquals(API_UNAVAILABLE, state)
            assertEquals(HfpDiagnosticReason.API_UNAVAILABLE, machine.snapshot.reason)
        }

        with(Link()) {
            bindAccepted = false
            start()
            advance(8_000L)
            assertEquals(HfpDiagnosticReason.PROXY_BIND_FAILED, machine.snapshot.reason)
            advance(15_000L)
            advance(60_000L)
            assertEquals(HfpDiagnosticReason.RETRY_LIMIT_REACHED, machine.snapshot.reason)
        }
    }

    private class Link(initiallyBound: Boolean = false) : HfpProfile, HfpProfileSession, TimerScheduler {
        var now = 0L
        var bonded = true
        var connected = false
        var profileCallActive = false
        var audioInCall = false
        var disconnectError: Throwable? = null
        var connectAccepted = true
        var connectError: Throwable? = null
        var autoBind = true
        var bindAccepted = true
        var bindRequests = 0
        private val proxyCallback = Any()
        private var proxyReady: (() -> Unit)? = null
        var proxyLost: ((Boolean) -> Unit)? = null
            private set
        var isBound = initiallyBound
            private set
        override val session: HfpProfileSession? get() = this.takeIf { isBound }
        val reports = mutableListOf<Pair<Int, Boolean>>()
        var rejectBattery = false
        var batteryFailure: Exception? = null
        override fun reportBattery(address: String, level: Int, initialize: Boolean): Boolean {
            assertEquals(PHONE_MAC, address)
            reports += level to initialize
            batteryFailure?.let { throw it }
            return !rejectBattery
        }
        var liveAwake = true
        var deferWorker = false
        val workerTasks = ArrayDeque<Runnable>()
        val ownerTasks = ArrayDeque<Runnable>()
        val publications = mutableListOf<HfpAutoConnectSnapshot>()
        val tasks = mutableMapOf<Any, Pair<Long, Runnable>>()
        val probeTimes = mutableListOf<Long>()
        val connectTimes = mutableListOf<Long>()
        val disconnectTimes = mutableListOf<Long>()
        val setupSkipped = mutableListOf<Boolean>()
        val coexistenceChanges = mutableListOf<Boolean>()
        val callWakeLockHolds = mutableListOf<Long>()
        val coexistenceAtConnect = mutableListOf<Boolean>()
        val coexistence = ClassicCoexistenceLimiter { coexistenceChanges += it }
        private val worker = Executor { if (deferWorker) workerTasks.addLast(it) else it.run() }
        val machine = HfpAutoConnectStateMachine(
            this, TimeProvider { now }, this, coexistence,
            worker = worker,
            bindWorker = HfpProfileBindWorker(worker),
            postToOwner = { if (deferWorker) ownerTasks.addLast(it) else it.run() },
            isAwakeNow = { liveAwake },
            holdCallWakeLock = { callWakeLockHolds += it },
            publish = { publications += it },
            onSetupSkippedDesired = { setupSkipped += it },
            isAudioInCallNow = { audioInCall }
        )
        val state: HfpAutoConnectState get() = machine.snapshot.state

        fun start(
            enabled: Boolean = true,
            systemAllowed: Boolean = true,
            hasPermission: Boolean = true,
            interactive: Boolean = true,
            deepIdle: Boolean = false,
            autoTurbo: Boolean = false
        ) {
            machine.updateSettings(enabled, systemAllowed, hasPermission, autoTurboEnabled = autoTurbo)
            machine.onPowerState(interactive, deepIdle)
            machine.onBleConnected()
        }

        override fun targetLookup(): () -> String? = { PHONE_MAC.takeIf { bonded } }

        override fun prepareBind(onReady: () -> Unit, onLost: (Boolean) -> Unit): () -> Boolean = register@ {
            bindRequests++
            if (!bindAccepted) return@register false
            proxyReady = onReady
            proxyLost = onLost
            if (autoBind) schedule(0L, proxyCallback, Runnable { completeBinding() })
            true
        }

        fun runWorkerAndDeliver() {
            workerTasks.removeFirst().run()
            ownerTasks.removeFirst().run()
        }

        fun runUntilInitialProbeQueued() {
            runWorkerAndDeliver() // Target lookup.
            runWorkerAndDeliver() // Profile registration.
            advance(0L) // Proxy delivery.
        }

        fun completeBinding() {
            val notify = proxyReady ?: return
            proxyReady = null
            isBound = true
            notify()
        }

        override fun probe(address: String): Boolean {
            assertEquals(PHONE_MAC, address)
            probeTimes += now
            return connected
        }

        override fun connect(address: String): Boolean {
            assertEquals(PHONE_MAC, address)
            coexistenceAtConnect += coexistence.isActive
            connectTimes += now
            connectError?.let { throw it }
            return connectAccepted
        }

        override fun disconnect(address: String): Boolean {
            assertEquals(PHONE_MAC, address)
            disconnectTimes += now
            disconnectError?.let { throw it }
            return true
        }

        override fun connectionState(address: String): Int {
            assertEquals(PHONE_MAC, address)
            return if (connected) BluetoothProfile.STATE_CONNECTED else BluetoothProfile.STATE_DISCONNECTED
        }

        override fun hasActiveCalls(address: String): Boolean {
            assertEquals(PHONE_MAC, address)
            return profileCallActive
        }

        fun profileChanged(profileState: Int) {
            connected = profileState == BluetoothProfile.STATE_CONNECTED
            machine.onHfpProfileStateChanged(PHONE_MAC, profileState)
        }

        override fun close(onApiUnavailable: (() -> Unit)?) {
            cancel(proxyCallback)
            isBound = false
            proxyReady = null
            proxyLost = null
        }

        override fun schedule(delayMs: Long, token: Any, action: Runnable) {
            tasks[token] = now + delayMs to action
        }

        override fun cancel(token: Any) {
            tasks.remove(token)
        }

        fun nextDeadline(): Long = tasks.values.minOf { it.first }

        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = tasks.minByOrNull { it.value.first } ?: break
                val (deadline, action) = next.value
                if (deadline > end) break
                tasks.remove(next.key)
                now = maxOf(now, deadline)
                action.run()
            }
            now = end
        }
    }

    private companion object {
        const val PHONE_MAC = "02:00:00:00:00:AF"
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class HfpProxyLifecycleTest {
    private val originalManufacturer = Build.MANUFACTURER

    @Before
    fun useSamsungHfpProxy() {
        ShadowBuild.setManufacturer("Samsung")
    }

    @After
    fun restoreManufacturer() {
        ShadowBuild.setManufacturer(originalManufacturer)
    }

    @Test
    fun appleBatteryCommandsUseTheVerifiedProfileAndNegotiateOnce() = with(Fixture()) {
        machine.onWatchBattery(90)
        startBind()
        val proxy = CompleteProxy(clccResult = true)
        deliver(requests.single(), proxy)
        machine.onWatchBattery(80)
        assertEquals(3, proxy.appleCommands.size)
        assertTrue(proxy.appleCommands[0].matches(Regex("[+]XAPL=[0-9a-fA-F]{4}-0000-[0-9a-fA-F]{4},2")))
        assertEquals(listOf("+IPHONEACCEV=1,1,8", "+IPHONEACCEV=1,1,7"), proxy.appleCommands.drop(1))
        assertEquals(CONNECTED, machine.snapshot.state)
        machine.stop()
    }

    @Test
    fun latePlatformProxyIsClosedWithoutPublishingAfterBleLossDisableBluetoothOffOrStop() {
        val cancellations = listOf<(Fixture) -> Unit>(
            { it.machine.onBleDisconnected() },
            { it.machine.updateSettings(enabled = false, hfpAllowedBySystem = true, hasBluetoothConnect = true) },
            {
                shadowOf(it.adapter).setState(BluetoothAdapter.STATE_OFF)
                it.requests.single().onServiceDisconnected(HEADSET_CLIENT_PROFILE)
                it.looper.idle()
            },
            { it.machine.stop() }
        )
        for (cancel in cancellations) {
            val fixture = Fixture()
            fixture.startBind()
            val listener = fixture.requests.single()
            cancel(fixture)
            val snapshot = fixture.machine.snapshot
            val publications = fixture.publications.toList()
            val proxy = CompleteProxy()
            fixture.deliver(listener, proxy)

            assertNull(fixture.profile.session)
            assertEquals(0, proxy.clccCalls)
            assertEquals(snapshot, fixture.machine.snapshot)
            assertEquals(publications, fixture.publications)
            assertTrue(shadowOf(fixture.adapter).hasActiveProfileProxy(HEADSET_CLIENT_PROFILE))
            fixture.cleanup.removeFirst().run()
            assertFalse(shadowOf(fixture.adapter).hasActiveProfileProxy(HEADSET_CLIENT_PROFILE))
            assertTrue(fixture.cleanup.isEmpty())
        }
    }

    @Test
    fun hungRegistrationIsReplacedOnRetryOrManualReconnectAndLateProxyIsClosed() {
        for (manual in listOf(false, true)) {
            with(Fixture()) {
                startBind()
                val hung = requests.single()
                looper.idleFor(Duration.ofMillis(6_000L))
                assertEquals(DISCONNECTED, machine.snapshot.state)
                if (manual) {
                    machine.onManualReconnect()
                    looper.idle()
                } else {
                    looper.idleFor(Duration.ofMillis(15_000L))
                }
                assertEquals(PROXY_CONNECTING, machine.snapshot.state)
                assertEquals(2, requests.size)

                val liveProxy = CompleteProxy(clccResult = true)
                deliver(requests[1], liveProxy)
                assertEquals(CONNECTED, machine.snapshot.state)
                val liveSession = profile.session
                val lateProxy = CompleteProxy()
                hung.onServiceConnected(HEADSET_CLIENT_PROFILE, lateProxy)
                hung.onServiceDisconnected(HEADSET_CLIENT_PROFILE)
                looper.idle()
                assertTrue(closedProxies.isEmpty())
                cleanup.removeFirst().run()
                assertEquals(listOf<BluetoothProfile>(lateProxy), closedProxies)
                assertEquals(0, lateProxy.clccCalls)
                assertEquals(1, liveProxy.clccCalls)
                assertEquals(liveSession, profile.session)
                assertEquals(CONNECTED, machine.snapshot.state)
                assertTrue(shadowOf(adapter).hasActiveProfileProxy(HEADSET_CLIENT_PROFILE))

                machine.stop()
                cleanup.removeFirst().run()
            }
        }
    }

    @Test
    fun blockedPlatformBindDoesNotPreventReplacementLookupAndBindAfterTimeout() {
        val releaseFirst = CountDownLatch(1)
        val firstEntered = CountDownLatch(1)
        val firstReturned = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val firstCall = AtomicBoolean(true)
        val worker = Executors.newSingleThreadExecutor()
        val binds = TrackedBinds()
        val fixture = Fixture(worker, binds.worker) {
            if (firstCall.getAndSet(false)) {
                firstEntered.countDown()
                releaseFirst.await()
                firstReturned.countDown()
            } else {
                secondEntered.countDown()
            }
            true
        }
        try {
            with(fixture) {
                startBind()
                assertTrue("First getProfileProxy did not start", firstEntered.await(10, TimeUnit.SECONDS))
                looper.idleFor(Duration.ofMillis(6_000L))
                assertEquals(
                    HfpAutoConnectSnapshot(DISCONNECTED, "HFP profile bind timed out", HfpDiagnosticReason.PROXY_BIND_FAILED),
                    machine.snapshot
                )

                machine.onManualReconnect()
                drainWorker()
                assertEquals(PROXY_CONNECTING, machine.snapshot.state)
                assertTrue("Second getProfileProxy did not start", secondEntered.await(10, TimeUnit.SECONDS))
                val liveProxy = CompleteProxy(clccResult = true)
                deliver(requests[1], liveProxy)
                drainWorker()
                assertEquals(CONNECTED, machine.snapshot.state)
                assertEquals(1, liveProxy.clccCalls)
                assertEquals("First getProfileProxy must still be blocked", 1L, firstReturned.count)
            }
        } finally {
            releaseFirst.countDown()
            try {
                fixture.machine.stop()
            } finally {
                try {
                    binds.finishAndShutdown()
                } finally {
                    worker.shutdownNow()
                    assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS))
                }
            }
        }
    }

    @Test
    fun stoppingWhileThePlatformBindIsBlockedDetachesItsCompletion() {
        val releaseBind = CountDownLatch(1)
        val bindEntered = CountDownLatch(1)
        val binds = TrackedBinds()
        val fixture = Fixture(bindWorker = binds.worker) {
            bindEntered.countDown()
            releaseBind.await()
            false
        }
        with(fixture) {
            val snapshot: HfpAutoConnectSnapshot
            val published: List<HfpAutoConnectSnapshot>
            val postsAfterStop: Int
            try {
                startBind()
                assertTrue("getProfileProxy did not start", bindEntered.await(10, TimeUnit.SECONDS))
                machine.stop()
                snapshot = machine.snapshot
                published = publications.toList()
                postsAfterStop = ownerPosts.get()
            } finally {
                try {
                    machine.stop()
                } finally {
                    releaseBind.countDown()
                    binds.finishAndShutdown()
                }
            }

            assertEquals(postsAfterStop, ownerPosts.get())
            looper.idleFor(Duration.ofMillis(30_000L))
            assertEquals(snapshot, machine.snapshot)
            assertEquals(published, publications)
            assertFalse(coexistence.isActive)
        }
    }

    @Test
    fun twoBlockedBindsRejectAThirdAndAcceptAnotherAsSoonAsAPermitIsReleased() {
        val releaseBinds = CountDownLatch(1)
        val firstEntered = CountDownLatch(1)
        val bothEntered = CountDownLatch(2)
        val bothFinishing = CountDownLatch(2)
        val releaseWorkers = CountDownLatch(1)
        val binds = TrackedBinds {
            bothFinishing.countDown()
            releaseWorkers.await()
        }
        with(Fixture(bindWorker = binds.worker) {
            firstEntered.countDown()
            bothEntered.countDown()
            releaseBinds.await()
            true
        }) {
            try {
                startBind()
                assertTrue("First getProfileProxy did not start", firstEntered.await(10, TimeUnit.SECONDS))
                looper.idleFor(Duration.ofMillis(6_000L))
                machine.onManualReconnect()
                looper.idle()
                assertTrue("Second getProfileProxy did not start", bothEntered.await(10, TimeUnit.SECONDS))
                looper.idleFor(Duration.ofMillis(6_000L))

                machine.onManualReconnect()
                looper.idle()
                assertEquals(
                    HfpAutoConnectSnapshot(API_UNAVAILABLE, "HFP profile bind workers busy", HfpDiagnosticReason.API_UNAVAILABLE),
                    machine.snapshot
                )
                assertEquals(2, binds.submissions)
                assertEquals(2, requests.size)
                assertFalse(coexistence.isActive)

                releaseBinds.countDown()
                assertTrue("Both binds did not finish", bothFinishing.await(10, TimeUnit.SECONDS))
                // Both workers have finished binding and are held before taking another task.
                machine.onManualReconnect()
                looper.idle()
                assertEquals(PROXY_CONNECTING, machine.snapshot.state)
                assertEquals(3, binds.submissions)
                assertEquals(2, requests.size)
                releaseWorkers.countDown()
                binds.awaitCompletion()
                deliver(requests[2], CompleteProxy(clccResult = true))
                assertEquals(CONNECTED, machine.snapshot.state)
            } finally {
                try {
                    machine.stop()
                } finally {
                    releaseBinds.countDown()
                    releaseWorkers.countDown()
                    binds.finishAndShutdown()
                }
            }
        }
    }

    @Test
    fun manualReconnectReplacesAPendingRegistrationBeforeTheTimeout() = with(Fixture()) {
        startBind()
        machine.onManualReconnect()
        looper.idle()
        assertEquals(2, requests.size)
        deliver(requests[1], CompleteProxy(clccResult = true))
        looper.idleFor(Duration.ofMillis(6_000L))
        assertEquals(CONNECTED, machine.snapshot.state)
        machine.stop()
        cleanup.removeFirst().run()
    }

    @Test
    fun incomingCallRemovalDuringBindingClosesTheLateProxyWithoutConnectingInDoze() = with(Fixture()) {
        startBind(incomingCallUid = 1L)
        machine.onIncomingCallRemoved(1L)
        assertEquals(DISCONNECTED, machine.snapshot.state)

        val proxy = CompleteProxy()
        deliver(requests.single(), proxy)
        assertEquals(0, proxy.clccCalls)
        assertEquals(0, proxy.connectCalls)
        assertNull(profile.session)
        assertFalse(coexistence.isActive)
        cleanup.removeFirst().run()
        assertEquals(listOf<BluetoothProfile>(proxy), closedProxies)
        assertEquals(DISCONNECTED, machine.snapshot.state)
    }

    @Test
    fun linkageFailureDuringRuntimeProxyCleanupEntersApiUnavailable() = with(Fixture()) {
        startBind()
        deliver(requests.single(), CompleteProxy(clccResult = true))
        assertEquals(CONNECTED, machine.snapshot.state)
        closeError = NoSuchMethodError("closeProfileProxy")
        requests.single().onServiceDisconnected(HEADSET_CLIENT_PROFILE)
        looper.idle()
        assertEquals(DISCONNECTED, machine.snapshot.state)

        cleanup.removeFirst().run()
        looper.idle()
        assertEquals(API_UNAVAILABLE, machine.snapshot.state)
        assertNull(profile.session)
        assertFalse(coexistence.isActive)
        looper.idleFor(Duration.ofMillis(15_000L))
        assertEquals(1, requests.size)
    }

    @Test
    fun definitiveNegativeClccDoesNotSendVendorCommand() = with(Fixture()) {
        startBind()
        val proxy = CompleteProxy()
        deliver(requests.single(), proxy)
        assertEquals(POLICY_FORBIDDEN, machine.snapshot.state)
        assertEquals(1, proxy.clccCalls)
        assertEquals(0, proxy.vendorCalls)
        machine.stop()
        cleanup.removeFirst().run()
    }

    @Test
    fun directClccLinkageFailureFallsBackAndCachesTheUnavailableMethod() = with(Fixture()) {
        startBind()
        val proxy = CompleteProxy(clccUnavailable = true)
        deliver(requests.single(), proxy)
        assertEquals(CONNECTED, machine.snapshot.state)
        machine.onManualReconnect()
        looper.idle()
        assertEquals(CONNECTED, machine.snapshot.state)
        assertEquals(1, proxy.clccCalls)
        assertEquals(2, proxy.vendorCalls)
        machine.stop()
        cleanup.removeFirst().run()
    }

    @Test
    fun directClccNoSuchMethodExceptionFallsBackLazilyToVendorCommand() = with(Fixture()) {
        startBind()
        val proxy = CompleteProxy(clccNoSuchMethodException = true)
        deliver(requests.single(), proxy)
        assertEquals(CONNECTED, machine.snapshot.state)
        machine.onManualReconnect()
        looper.idle()
        assertEquals(CONNECTED, machine.snapshot.state)
        assertEquals(1, proxy.clccCalls)
        assertEquals(2, proxy.vendorCalls)
        machine.stop()
        cleanup.removeFirst().run()
    }

    @Test
    fun deniedCurrentCallsIsSkippedAfterFirstFailureAndClccStillFindsConnection() = with(Fixture()) {
        startBind()
        val proxy = DeniedCallListProxy()
        deliver(requests.single(), proxy)
        assertEquals(CONNECTED, machine.snapshot.state)
        val session = checkNotNull(profile.session)
        repeat(2) { assertFalse(session.hasActiveCalls(PHONE_MAC)) }
        assertEquals(1, proxy.callListRequests)
        assertEquals(BluetoothProfile.STATE_CONNECTED, session.connectionState(PHONE_MAC))
        machine.stop()
        cleanup.removeFirst().run()
    }

    @Test
    fun clccOnlyProxySucceedsWithoutTouchingVendorLookupAndVendorOnlyFallsBack() {
        with(Fixture()) {
            startBind()
            val clccOnly = ClccOnlyProxy(clccResult = true)
            deliver(requests.single(), clccOnly)
            assertEquals(CONNECTED, machine.snapshot.state)
            assertEquals(1, clccOnly.clccCalls)
            val boundProxy = checkNotNull(profile.session)
            val vendorDelegate = ReflectionHelpers.getField<Lazy<*>>(boundProxy, "vendorCommand\$delegate")
            assertFalse(vendorDelegate.isInitialized())
            machine.onWatchBattery(50)
            assertTrue(vendorDelegate.isInitialized())
            assertEquals(CONNECTED, machine.snapshot.state)
            machine.stop()
            cleanup.removeFirst().run()
        }
        with(Fixture()) {
            startBind()
            val vendorOnly = VendorOnlyProxy()
            deliver(requests.single(), vendorOnly)
            assertEquals(CONNECTED, machine.snapshot.state)
            assertEquals(1, vendorOnly.vendorCalls)
            machine.stop()
            cleanup.removeFirst().run()
        }
    }

    @Test
    fun connectionStateFollowsClccWhenProfileStateRequiresPrivilegedPermission() {
        val cases = listOf(
            true to BluetoothProfile.STATE_CONNECTED,
            false to BluetoothProfile.STATE_DISCONNECTED
        )
        for ((clccResult, expectedState) in cases) {
            with(Fixture()) {
                startBind()
                deliver(requests.single(), ClccOnlyProxy(clccResult))
                val session = checkNotNull(profile.session)
                assertEquals(expectedState, session.connectionState(PHONE_MAC))
                machine.stop()
                cleanup.removeFirst().run()
            }
        }
    }

    @Test
    fun missingConnectOrBothClccMethodsFailBeforeBluetoothOperations() {
        val noConnect = ProbeWithoutConnect()
        for (proxy in listOf(noConnect, ConnectOnlyProxy())) {
            with(Fixture()) {
                startBind()
                deliver(requests.single(), proxy)
                assertEquals(API_UNAVAILABLE, machine.snapshot.state)
                assertFalse(coexistence.isActive)
                assertNull(profile.session)
                cleanup.removeFirst().run()
            }
        }
        assertEquals(0, noConnect.clccCalls)
    }

    @Test
    fun aLinkageFailureWrappedByReflectionReleasesCoexistence() = with(Fixture()) {
        startBind()
        deliver(requests.single(), CompleteProxy(connectUnavailable = true))
        assertEquals(API_UNAVAILABLE, machine.snapshot.state)
        assertFalse(coexistence.isActive)
        cleanup.removeFirst().run()
    }

    private class TrackedBinds(afterTask: () -> Unit = {}) {
        private val executor = HfpProfileBindWorker.newExecutor()
        private val tasks = mutableListOf<FutureTask<Unit>>()
        val submissions: Int get() = tasks.size

        val worker = HfpProfileBindWorker(Executor { command ->
            val task = FutureTask(command, Unit)
            executor.execute {
                task.run()
                afterTask()
            }
            tasks += task
        })

        fun awaitCompletion() {
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        }

        fun finishAndShutdown() {
            try {
                awaitCompletion()
            } finally {
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
            }
        }
    }

    private class Fixture(
        private val worker: ExecutorService? = null,
        bindWorker: HfpProfileBindWorker = HfpProfileBindWorker(Executor { it.run() }),
        registerProfileProxy: () -> Boolean = { true }
    ) {
        private val context = RuntimeEnvironment.getApplication()
        private val main = Handler(Looper.getMainLooper())
        val looper = shadowOf(main.looper)
        val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
        val requests = CopyOnWriteArrayList<BluetoothProfile.ServiceListener>()
        val cleanup = ArrayDeque<Runnable>()
        val closedProxies = mutableListOf<BluetoothProfile>()
        var closeError: LinkageError? = null
        val publications = mutableListOf<HfpAutoConnectSnapshot>()
        val ownerPosts = AtomicInteger()
        val coexistence = ClassicCoexistenceLimiter {}
        val profile = HfpProfileReflectionAdapter(
            context,
            preferredDevice = { null },
            companionAddress = { CompanionAddressState.Found(PHONE_MAC) },
            unverifiedGattPeer = { null },
            isBluetoothOn = { adapter.isEnabled },
            cleanupWorker = Executor { cleanup.addLast(it) },
            requestProfileProxy = { _, listener ->
                requests += listener
                registerProfileProxy()
            },
            closeProfileProxy = { bluetoothAdapter, proxy ->
                closedProxies += proxy
                closeError?.let { throw it }
                bluetoothAdapter.closeProfileProxy(HEADSET_CLIENT_PROFILE, proxy)
            }
        )
        val machine = HfpAutoConnectStateMachine(
            profile, TimeProvider(SystemClock::elapsedRealtime),
            object : TimerScheduler {
                override fun schedule(delayMs: Long, token: Any, action: Runnable) {
                    cancel(token)
                    main.postDelayed(action, token, delayMs)
                }

                override fun cancel(token: Any) = main.removeCallbacksAndMessages(token)
            },
            coexistence,
            worker = worker ?: Executor { it.run() },
            bindWorker = bindWorker,
            postToOwner = {
                ownerPosts.incrementAndGet()
                main.post(it)
            },
            isAwakeNow = { true },
            publish = { publications += it }
        )

        fun startBind(incomingCallUid: Long? = null) {
            val phone = adapter.getRemoteDevice(PHONE_MAC)
            shadowOf(phone).setType(BluetoothDevice.DEVICE_TYPE_DUAL)
            shadowOf(phone).setBondState(BluetoothDevice.BOND_BONDED)
            shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
            shadowOf(adapter).setBondedDevices(setOf(phone))
            machine.updateSettings(enabled = true, hfpAllowedBySystem = true, hasBluetoothConnect = true)
            machine.onPowerState(isInteractive = incomingCallUid == null, isDeepIdle = incomingCallUid != null)
            machine.onBleConnected()
            if (incomingCallUid == null) machine.onManualReconnect() else machine.onIncomingCall(incomingCallUid)
            drainWorker()
            assertEquals(PROXY_CONNECTING, machine.snapshot.state)
        }

        fun drainWorker() {
            worker?.submit {}?.get(10, TimeUnit.SECONDS)
            looper.idle()
        }

        fun deliver(listener: BluetoothProfile.ServiceListener, proxy: BluetoothProfile) {
            shadowOf(adapter).setProfileProxy(HEADSET_CLIENT_PROFILE, proxy)
            listener.onServiceConnected(HEADSET_CLIENT_PROFILE, proxy)
            looper.idle()
        }
    }

    open class ConnectOnlyProxy : EmptyProxy() {
        @Suppress("UNUSED_PARAMETER")
        open fun connect(device: BluetoothDevice): Boolean = false
    }

    class DeniedCallListProxy : ConnectOnlyProxy() {
        var callListRequests = 0
            private set

        @Suppress("UNUSED_PARAMETER")
        fun sendAtClccCommand(device: BluetoothDevice): Boolean = true

        @Suppress("UNUSED_PARAMETER")
        fun getCurrentCalls(device: BluetoothDevice): List<Any> {
            callListRequests++
            throw SecurityException("getCurrentCalls denied")
        }
    }

    class CompleteProxy(
        private val clccResult: Boolean = false,
        private val clccUnavailable: Boolean = false,
        private val clccNoSuchMethodException: Boolean = false,
        private val connectUnavailable: Boolean = false
    ) : ConnectOnlyProxy() {
        var clccCalls = 0
            private set
        var vendorCalls = 0
            private set
        var connectCalls = 0
            private set

        override fun connect(device: BluetoothDevice): Boolean {
            connectCalls++
            if (connectUnavailable) throw NoSuchMethodError("connect")
            return false
        }

        fun sendAtClccCommand(device: BluetoothDevice): Boolean {
            assertEquals(PHONE_MAC, device.address)
            clccCalls++
            if (clccUnavailable) throw NoSuchMethodError("sendAtClccCommand")
            if (clccNoSuchMethodException) throw NoSuchMethodException("sendAtClccCommand")
            return clccResult
        }

        val appleCommands = mutableListOf<String>()
        fun sendVendorAtCommand(device: BluetoothDevice, vendorId: Int, command: String): Boolean {
            assertEquals(PHONE_MAC, device.address)
            if (vendorId == 0x004C) {
                appleCommands += command
                return true
            }
            assertEquals(0, vendorId)
            assertEquals("+CLCC", command)
            vendorCalls++
            return true
        }
    }

    class ClccOnlyProxy(private val clccResult: Boolean = false) : ConnectOnlyProxy() {
        var clccCalls = 0
            private set

        override fun getConnectionState(device: BluetoothDevice): Int =
            throw SecurityException("Requires BLUETOOTH_PRIVILEGED")

        fun sendAtClccCommand(device: BluetoothDevice): Boolean {
            assertEquals(PHONE_MAC, device.address)
            clccCalls++
            return clccResult
        }
    }

    class VendorOnlyProxy : ConnectOnlyProxy() {
        var vendorCalls = 0
            private set

        fun sendVendorAtCommand(device: BluetoothDevice, vendorId: Int, command: String): Boolean {
            assertEquals(PHONE_MAC, device.address)
            assertEquals(0, vendorId)
            assertEquals("+CLCC", command)
            vendorCalls++
            return true
        }
    }

    class ProbeWithoutConnect : EmptyProxy() {
        var clccCalls = 0
            private set

        fun sendAtClccCommand(device: BluetoothDevice): Boolean {
            assertEquals(PHONE_MAC, device.address)
            clccCalls++
            return true
        }
    }

    open class EmptyProxy : BluetoothProfile {
        override fun getConnectedDevices(): MutableList<BluetoothDevice> = mutableListOf()
        override fun getDevicesMatchingConnectionStates(states: IntArray): MutableList<BluetoothDevice> = mutableListOf()
        override fun getConnectionState(device: BluetoothDevice): Int = BluetoothProfile.STATE_DISCONNECTED
    }

    private companion object {
        const val HEADSET_CLIENT_PROFILE = 16
        const val PHONE_MAC = "02:00:00:00:00:AF"
    }
}
