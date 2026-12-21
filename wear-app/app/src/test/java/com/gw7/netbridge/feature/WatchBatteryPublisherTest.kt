package com.gw7.netbridge.feature

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchBatteryPublisherTest {
    private val initial = FeatureBattery(85, 1, true)
    private val changed = FeatureBattery(86, 1, true)
    private val unplugged = FeatureBattery(86, 0, false)

    @Test fun observesOnlyReadySessionsThatAgreedBattery() {
        val fixture = Fixture()
        fixture.connect(connected = false)
        fixture.connect(agreed = FeatureMask.QUIET_MODE)
        assertEquals(0, fixture.callbacks.size)
        assertTrue(fixture.offers.isEmpty())
        fixture.connect(agreed = FeatureMask.BATTERY or FeatureMask.QUIET_MODE)
        fixture.connect()
        assertEquals(1, fixture.observers)
        assertEquals(1, fixture.callbacks.size)
        fixture.emit(initial)
        fixture.complete(FeatureStatus.OK)
        fixture.emit(initial)
        fixture.time.advance(100_000)
        assertEquals(listOf(initial), fixture.offers)
        fixture.connect(connected = false)
        assertEquals(0, fixture.observers)
        fixture.connect(id = 2)
        fixture.emit(initial)
        assertEquals(listOf(initial, initial), fixture.offers)
        fixture.publisher.disconnect()
        assertEquals(0, fixture.observers)
    }

    @Test fun coalescesChangesAndOffersLatestAtThirtySeconds() {
        val fixture = Fixture()
        fixture.connect()
        fixture.emit(initial)
        fixture.emit(changed)
        fixture.complete(FeatureStatus.OK)
        fixture.time.advance(29_999)
        fixture.emit(unplugged)
        assertEquals(listOf(initial), fixture.offers)
        assertEquals(1, fixture.time.pending)
        fixture.time.advance(1)
        assertEquals(listOf(initial, unplugged), fixture.offers)
        fixture.complete(FeatureStatus.OK)
        fixture.time.advance(1)
        fixture.emit(unplugged)
        assertEquals(0, fixture.time.pending)
        assertEquals(2, fixture.offers.size)
    }

    @Test fun cancelsDeferredOfferIfSampleReturnsToLastAcceptedValue() {
        val fixture = Fixture()
        fixture.connect()
        fixture.emit(initial)
        fixture.complete(FeatureStatus.OK)
        fixture.emit(changed)
        assertEquals(1, fixture.time.pending)
        fixture.emit(initial)
        assertEquals(0, fixture.time.pending)
        fixture.time.advance(60_000)
        assertEquals(listOf(initial), fixture.offers)
    }

    @Test fun fastSessionSendsChargingChangesWithoutWaitingForPercentageChange() {
        val fixture = Fixture()
        fixture.connect(agreed = FeatureMask.BATTERY or FeatureMask.FAST_WATCH_BATTERY)
        val onCharger = unplugged.copy(charging = 1, externalPower = true)
        fixture.emit(unplugged)
        fixture.complete(FeatureStatus.OK)
        fixture.emit(onCharger)
        fixture.time.advance(2_999)
        assertEquals(listOf(unplugged), fixture.offers)
        fixture.time.advance(1)
        assertEquals(listOf(unplugged, onCharger), fixture.offers)
        fixture.complete(FeatureStatus.OK)
    }

    @Test fun busyRetriesTheLatestValueEvenWithoutAnotherBatteryEvent() {
        val fixture = Fixture()
        fixture.connect()
        fixture.emit(initial)
        fixture.complete(FeatureStatus.BUSY)
        fixture.emit(changed)
        fixture.emit(unplugged)
        fixture.time.advance(999)
        assertEquals(listOf(initial), fixture.offers)
        fixture.time.advance(1)
        assertEquals(listOf(initial, unplugged), fixture.offers)
        fixture.complete(FeatureStatus.BUSY)
        assertEquals(1, fixture.time.pending)
        fixture.time.advance(1_999)
        assertEquals(listOf(initial, unplugged), fixture.offers)
        fixture.time.advance(1)
        assertEquals(listOf(initial, unplugged, unplugged), fixture.offers)
        fixture.complete(FeatureStatus.OK)
        assertEquals(0, fixture.time.pending)
    }

    @Test fun unavailableEndsObservationUntilNewSession() {
        val fixture = Fixture()
        fixture.connect()
        fixture.emit(initial)
        fixture.complete(FeatureStatus.UNAVAILABLE)
        assertEquals(0, fixture.observers)
        fixture.connect()
        fixture.emit(changed)
        assertEquals(listOf(initial), fixture.offers)
        fixture.connect(id = 2)
        fixture.emit(changed)
        assertEquals(listOf(initial, changed), fixture.offers)
    }

    @Test fun linkReplacementInvalidatesCallbacksAndDisconnectCancelsRetry() {
        val fixture = Fixture()
        fixture.connect()
        fixture.emit(initial)
        fixture.connect(owner = Any())
        fixture.callbacks.first()(changed)
        fixture.complete(FeatureStatus.BUSY)
        assertEquals(1, fixture.observers)
        assertEquals(0, fixture.time.pending)
        fixture.emit(initial)
        fixture.complete(FeatureStatus.BUSY)
        assertEquals(1, fixture.time.pending)
        fixture.publisher.disconnect()
        assertEquals(0, fixture.observers)
        assertEquals(0, fixture.time.pending)
        fixture.time.advance(90_000)
        assertEquals(listOf(initial, initial), fixture.offers)
    }

    @Test fun rejectsLateCallbacksBeforeConnectionObserverProcessesDisconnect() {
        val fixture = Fixture()
        fixture.connect()
        fixture.emit(initial)
        fixture.isCurrent = false
        fixture.emit(changed)
        fixture.complete(FeatureStatus.BUSY)
        assertEquals(listOf(initial), fixture.offers)
        assertEquals(0, fixture.time.pending)
        fixture.connect(connected = false)
        assertEquals(0, fixture.observers)
    }

    private class Fixture {
        val time = TestTime()
        val callbacks = mutableListOf<(FeatureBattery) -> Unit>()
        val offers = mutableListOf<FeatureBattery>()
        private val completions = ArrayDeque<(FeatureStatus) -> Unit>()
        private val link = Any()
        var observers = 0
            private set
        var isCurrent = true
        private val source = WatchBatterySource { observe ->
            callbacks += observe
            val stop: () -> Unit = { observers-- }
            observers++
            stop
        }
        val publisher = WatchBatteryPublisher(source, time, { time.now })

        fun connect(owner: Any = link, id: Long = 1, connected: Boolean = true, agreed: Long = FeatureMask.BATTERY) {
            val state = FeatureChannel.Connection(connected, agreed)
            publisher.updateConnection(owner, id, state, isCurrent = { isCurrent }) { value, complete ->
                offers += value
                completions += complete
            }
        }

        fun emit(value: FeatureBattery) = callbacks.last().invoke(value)

        fun complete(status: FeatureStatus) = completions.removeFirst().invoke(status)
    }

    private class TestTime : FeatureScheduler {
        private data class Task(val at: Long, val action: () -> Unit)
        private val tasks = mutableListOf<Task>()
        var now = 0L
            private set
        val pending: Int get() = tasks.size

        override fun after(delayMs: Long, action: () -> Unit): () -> Unit {
            val task = Task(now + delayMs, action)
            tasks += task
            return { tasks.remove(task) }
        }

        fun advance(by: Long) {
            val end = now + by
            while (true) {
                val task = tasks.minByOrNull { it.at }?.takeIf { it.at <= end } ?: break
                now = task.at
                tasks.remove(task)
                task.action()
            }
            now = end
        }
    }
}
