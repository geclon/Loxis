package com.gw7.netbridge.health.background

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SharedHealthReadTest {
    @Test fun hundredCallersAndSequentialRepeatShareOneSensorReadingUntilMonotonicTtl() = runBlocking {
        var now = 100_000L
        var calls = 0
        val shared = SharedHealthRead<String, Int>(this, { now }, ttlMs = 7_500L)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        suspend fun read() = shared.read("scope") {
            calls++
            entered.complete(Unit)
            release.await()
            SharedHealthRead.Reading(42,now)
        }
        val waiters = List(100) { async(start=CoroutineStart.UNDISPATCHED) { read() } }
        entered.await()
        assertEquals(1,calls)
        release.complete(Unit)
        assertTrue(waiters.awaitAll().all { it == 42 })
        now += 1_000L
        assertEquals(42,read())
        now += 6_499L
        assertEquals(42,read())
        assertEquals(1,calls)
        now++
        assertEquals(42,read())
        assertEquals(2,calls)
    }

    @Test fun timeoutIsNotFreshAndIdentityChangeNeverReusesOldCache() = runBlocking {
        var now = 1000L
        var calls = 0
        val shared = SharedHealthRead<String, Int>(this,{now},ttlMs=7_500L,failureBackoffMs=2_000L)
        assertNull(shared.read("old") { calls++; null })
        assertNull(shared.read("old") { fail("failure backoff must not pretend success"); null })
        now += 2_000L
        assertEquals(5,shared.read("old") { calls++; SharedHealthRead.Reading(5,now) })
        assertEquals(2,calls)
        assertEquals(6,shared.read("new") { calls++; SharedHealthRead.Reading(6,now) })
        assertEquals(3,calls)
        // A callback delivered late is not fresh merely because processing finished now.
        assertNull(shared.read("stale") { SharedHealthRead.Reading(8,now-7_500L) })
    }

    @Test fun cancelledWaiterDoesNotCancelOtherWaitersOrStartAnotherPhysicalOperation() = runBlocking {
        val shared = SharedHealthRead<String,Int>(this,{1000L},ttlMs=7_500L)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        suspend fun read() = shared.read("same") {
            calls++
            entered.complete(Unit)
            release.await()
            SharedHealthRead.Reading(7,1000L)
        }
        val one = async(start=CoroutineStart.UNDISPATCHED) { read() }
        val two = async(start=CoroutineStart.UNDISPATCHED) { read() }
        entered.await()
        one.cancelAndJoin()
        assertFalse(two.isCompleted)
        release.complete(Unit)
        assertEquals(7,two.await())
        assertEquals(1,calls)
    }

    @Test fun lastWaiterCancellationRetiresFlightUntilCleanupEnds() = runBlocking {
        val shared = SharedHealthRead<String,Int>(this,{1000L},ttlMs=7_500L)
        val entered = CompletableDeferred<Unit>()
        val cleanupEntered = CompletableDeferred<Unit>()
        val cleanupRelease = CompletableDeferred<Unit>()
        var calls = 0
        val first = async(start=CoroutineStart.UNDISPATCHED) {
            shared.read("old") {
                calls++
                entered.complete(Unit)
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) {
                        cleanupEntered.complete(Unit)
                        cleanupRelease.await()
                    }
                }
            }
        }
        entered.await()
        first.cancelAndJoin()
        cleanupEntered.await()
        val second = async(start=CoroutineStart.UNDISPATCHED) {
            shared.read("new") { calls++; SharedHealthRead.Reading(8,1000L) }
        }
        assertEquals(1,calls)
        cleanupRelease.complete(Unit)
        assertEquals(8,second.await())
        assertEquals(2,calls)
    }

    @Test fun hsCallbackDuringFlushNeverStartsItsOwnCounterAndSameSecondCallerJoins() = runBlocking {
        var now = 1000L
        var hsCalls = 0
        var sensorCalls = 0
        var callbackRows = 0
        val coord = PassiveFlushRequests<String>(this,{now})
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        suspend fun request() = coord.request("scope", { true }, {
            hsCalls++
            // Simulate a Binder callback delivering the authoritative baseline while the
            // explicit HS Future is still outstanding. The callback never awaits itself.
            assertTrue(coord.inProviderFlush())
            callbackRows++
            if (!coord.inProviderFlush()) sensorCalls++
            entered.complete(Unit)
            release.await()
            true
        }, { assertFalse(coord.inProviderFlush()); sensorCalls++ })
        val first = async(start=CoroutineStart.UNDISPATCHED) { request() }
        val second = async(start=CoroutineStart.UNDISPATCHED) { request() }
        entered.await()
        assertEquals(1,callbackRows)
        assertEquals(0,sensorCalls)
        release.complete(Unit)
        assertTrue(first.await()); assertTrue(second.await())
        now += 1_000
        assertTrue(request())
        assertEquals(1,hsCalls)
        assertEquals(1,sensorCalls)
    }

    @Test fun revokedAccessDuringHsCallbackCannotReturnSuccessOrQuerySensor() = runBlocking {
        var granted = true
        val coord = PassiveFlushRequests<String>(this,{1000L})
        assertFalse(coord.request("scope", { granted }, { granted=false; true },
            { fail("revoked request must not reach the hardware") }))
        assertFalse(coord.inProviderFlush())
    }

    @Test fun retiredPeriodicOwnerDoesNotQuerySensorAfterBlockedHS() = runBlocking {
        var allowed = true
        val coord = PassiveFlushRequests<String>(this,{1000L})
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var sensorCalls = 0
        val periodic=async(start=CoroutineStart.UNDISPATCHED) {
            coord.request("scope",{ true },{ started.complete(Unit);release.await();true },
                { sensorCalls++ },allowed={allowed})
        }
        started.await()
        allowed=false
        release.complete(Unit)
        assertFalse(periodic.await())
        assertEquals(0,sensorCalls)
    }

    @Test fun manualWaiterSurvivesStalePeriodicGenerationAndSharesSameCounterShot() = runBlocking {
        var allowed = true
        val coord = PassiveFlushRequests<String>(this,{1000L})
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var providerCalls = 0
        var sensorCalls = 0
        suspend fun request(guard:()->Boolean) = coord.request("scope",{ true },
            { providerCalls++; started.complete(Unit);release.await();true },
            { eligible -> assertTrue(eligible()); sensorCalls++ },allowed=guard)
        val periodic=async(start=CoroutineStart.UNDISPATCHED) { request { allowed } }
        started.await()
        val manual=async(start=CoroutineStart.UNDISPATCHED) { request { true } }
        allowed=false
        release.complete(Unit)
        assertFalse(periodic.await())
        assertTrue(manual.await())
        assertEquals(1,providerCalls)
        assertEquals(1,sensorCalls)
    }
}
