package com.gw7.netbridge.feature

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.os.Handler
import android.os.Looper
import com.gw7.netbridge.FeatureGattTestDevice
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.RecordingFeatureGatt
import com.gw7.netbridge.characteristic
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothGatt

class FeatureChannelProtocolTest {
    private val golden = listOf(
        "0101000000000000000006000100ffa70300",
        "0102020000000000000005000125000000",
        "0110000001000000000003005a0201",
        "012000000201000034120200030a",
        "01210200030000003412010000",
        "012200000400000000000000",
        "013000000500000035120d000403020104030203c3a9e29883",
        "01310200060000003512010002",
        "01320000070000003612040004030201",
        "01330200080000003612010005",
        "014000000900000037120600000300e282ac",
        "014102000a0000003712010003",
        "015000000b0000000000040001020001",
        "015102000c000000381202000601",
        "013400000e0000003912070000000000000000",
        "013502000f000000391209000001000000ff7fffff",
        "01600000100000003a12010000",
        "01610200110000003a12010000",
        "011100000d0000000000010056",
        "0162000012000000000037005746443a424c45327c3132397c746f6b656e7c31313131313131312d313131312d313131312d313131312d313131313131313131313131",
    )
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun frame(type: FeatureFrameType, sequence: Long, id: Int, payload: ByteArray) =
        FeatureFrame(FeatureHeader(type, sequence, id, payload.size), payload)

    @Test fun clipboardPartsAreBoundedOrderedAndPreserveSplitUtf8() {
        val input = "x".repeat(118) + "🧭" + "ї".repeat(4035)
        val parts = FeatureClipboard.parts(input, 0x12345678)
        assertEquals(8192, input.toByteArray().size)
        assertArrayEquals(hex("017856341200200000"), parts.first().encode().copyOfRange(0, 9))
        val buffer = ClipboardAssembly()
        assertThrows(IllegalArgumentException::class.java) { buffer.append(parts[1], 0) }
        buffer.append(parts[0], 0)
        assertThrows(IllegalArgumentException::class.java) { buffer.append(parts[1], 20_000) }
        parts.forEachIndexed { i, packet ->
            val sent = frame(FeatureFrameType.CLIPBOARD_PUSH, i + 1L, i + 1, packet.encode())
            val wire = byteArrayOf(0) + sent.bytes
            assertThrows(IllegalArgumentException::class.java) { FeatureFragments().append(wire, 0) {} }
            val bytes = FeatureFragments().append(wire, 0, true) {}!!
            val parsed = FeatureFrame.parse(bytes).clipboard()
            assertEquals(if (i == parts.lastIndex) input else null, buffer.append(parsed, 21_000L + i))
        }
        assertThrows(IllegalArgumentException::class.java) { FeatureClipboard.parts(input + "x", 1L) }
        val old = FeatureNegotiation.ready(FeatureNegotiation.hello(FeatureMask.ALL), 255)
        assertEquals(255L, FeatureNegotiation.agreed(old, FeatureMask.ALL))
    }

    @Test fun directFileDropRequiresBothPeersAndPhoneDirection() {
        val legacy = FeatureMask.ALL xor FeatureMask.DIRECT_FILE_DROP
        val type = FeatureFrameType.DIRECT_FILE_DROP
        assertTrue(type.allows(false, FeatureMask.ALL))
        assertFalse(type.allows(true, FeatureMask.ALL))
        for ((watch, phone) in listOf(legacy to FeatureMask.ALL, FeatureMask.ALL to legacy)) {
            val ready = FeatureNegotiation.ready(FeatureNegotiation.hello(watch), phone)
            assertFalse(type.allows(false, FeatureNegotiation.agreed(ready, watch)))
        }
        assertThrows(IllegalArgumentException::class.java) { FeatureHeader(type, 1, 1, 20) }
    }

    @Test fun goldenVectors() {
        assertEquals(FeatureFrameType.entries.toList(), golden.map { FeatureFrame.parse(hex(it)).header.type })
        golden.forEach { assertArrayEquals(hex(it), FeatureFrame.parse(hex(it)).bytes) }
        assertArrayEquals(hex(golden[0]), frame(FeatureFrameType.HELLO, 0, 0, FeatureNegotiation.hello(FeatureMask.ALL)).bytes)
        assertEquals(FeatureBattery(90, 2, true), FeatureFrame.parse(hex(golden[2])).battery())
        assertEquals(FeatureFind(3, 10), FeatureFrame.parse(hex(golden[3])).find())
        assertArrayEquals(hex(golden[6]), frame(FeatureFrameType.NOTIFICATION, 5, 0x1235,
            FeatureNotification(0x01020304, 4, "é", "☃").encode()).bytes)
        assertEquals(FeatureDismiss(0x01020304), FeatureFrame.parse(hex(golden[8])).dismiss())
        assertArrayEquals(hex(golden[10]), frame(FeatureFrameType.CLIPBOARD_PUSH, 9, 0x1237,
            FeatureClipboard("€").encode()).bytes)
        assertEquals(FeatureQuietState(true, 2, 0, applyWatchDnd = true), FeatureFrame.parse(hex(golden[12])).quietState())
        assertEquals(FeatureQuietAck(FeatureStatus.FAILED, true), FeatureFrame.parse(hex(golden[13])).quietAck())
        assertEquals(0x1238, frame(FeatureFrameType.QUIET_STATE, 13, 0x1238, hex("01020102")).header.requestId)
    }

    @Test fun phoneBatteryIsOneByteAndRequiresBothPeers() {
        val type = FeatureFrameType.PHONE_BATTERY
        val legacy = 0x1ffL
        assertEquals(86, FeatureFrame.parse(hex(golden[18])).phoneBattery())
        assertTrue(type.allows(fromWatch = false, FeatureMask.ALL))
        assertFalse(type.allows(fromWatch = true, FeatureMask.ALL))
        for ((watch, phone) in listOf(legacy to FeatureMask.ALL, FeatureMask.ALL to legacy)) {
            val ready = FeatureNegotiation.ready(FeatureNegotiation.hello(watch), phone)
            val agreed = FeatureNegotiation.agreed(ready, watch)
            assertEquals(legacy, agreed)
            assertFalse(type.allows(fromWatch = false, agreed))
        }
        for (percent in listOf(0, 100, 255)) {
            val packet = frame(type, 1, 0, byteArrayOf(percent.toByte()))
            val parsed = FeatureFrame.parseIncoming(packet.bytes)
            assertEquals(percent.takeUnless { it == 255 }, parsed.phoneBattery())
            assertNull(parsed.phoneBatteryCharging())
        }
        val chargingFrame = FeatureFrame.parseIncoming(frame(type, 2, 0, byteArrayOf(72, 1)).bytes)
        assertEquals(72, chargingFrame.phoneBattery())
        assertEquals(true, chargingFrame.phoneBatteryCharging())
        val unpluggedFrame = FeatureFrame.parseIncoming(frame(type, 3, 0, byteArrayOf(72, 0)).bytes)
        assertEquals(72, unpluggedFrame.phoneBattery())
        assertEquals(false, unpluggedFrame.phoneBatteryCharging())
        val unknownStateFrame = FeatureFrame.parseIncoming(frame(type, 4, 0, byteArrayOf(72, 255.toByte())).bytes)
        assertEquals(72, unknownStateFrame.phoneBattery())
        assertNull(unknownStateFrame.phoneBatteryCharging())
        for (bad in listOf("", "65", "fe", "0103", "010000")) {
            assertThrows(IllegalArgumentException::class.java) { frame(type, 1, 0, hex(bad)) }
        }
        assertThrows(IllegalArgumentException::class.java) { frame(type, 1, 1, hex("32")) }
    }

    @Test fun rejectsMalformedFrames() {
        val mutations = listOf(
            Triple(3, 0, 2), Triple(3, 1, 255), Triple(3, 2, 2), Triple(3, 3, 1),
            Triple(0, 4, 1), Triple(0, 8, 1), Triple(0, 12, 2), Triple(1, 12, 2),
            Triple(4, 2, 0), Triple(3, 11, 1),
            Triple(3, 12, 0), Triple(3, 13, 11), Triple(2, 12, 101), Triple(2, 13, 4), Triple(2, 14, 2),
            Triple(6, 16, 5), Triple(6, 17, 4), Triple(6, 17, 2), Triple(6, 18, 25), Triple(6, 19, 97),
            Triple(6, 20, 255), Triple(7, 12, 7), Triple(10, 12, 1), Triple(10, 13, 0), Triple(10, 15, 255),
            Triple(12, 12, 2), Triple(12, 13, 3), Triple(12, 14, 4), Triple(12, 15, 16), Triple(13, 13, 2)
        )
        mutations.forEach { (vector, offset, value) ->
            assertThrows("vector $vector byte $offset", IllegalArgumentException::class.java) {
                FeatureFrame.parse(hex(golden[vector]).apply { this[offset] = value.toByte() })
            }
        }
        val find = hex(golden[3])
        assertThrows(IllegalArgumentException::class.java) { FeatureFrame.parse(find.copyOf(find.size + 1)) }
        assertThrows(IllegalArgumentException::class.java) { FeatureFrame.parse(find.copyOf(find.size - 1)) }
        assertThrows(IllegalArgumentException::class.java) { FeatureFrame.parse(find.apply { fill(0, 8, 10) }) }
        assertThrows(IllegalArgumentException::class.java) { FeatureFrame.parse(hex(golden[2]).apply { fill(0, 4, 8) }) }
        for (vector in listOf(6, 8)) {
            assertThrows(IllegalArgumentException::class.java) { FeatureFrame.parse(hex(golden[vector]).apply { fill(0, 12, 16) }) }
        }
        assertThrows(IllegalArgumentException::class.java) { FeatureClipboard("\uD800").encode() }
    }

    @Test fun negotiatesIntersectionAndEnforcesDirection() {
        val offered = FeatureMask.BATTERY or FeatureMask.FIND_PHONE or FeatureMask.QUIET_MODE
        val hello = FeatureNegotiation.hello(offered, versions = 3)
        assertArrayEquals(hex("030025000000"), hello)
        val ready = FeatureNegotiation.ready(hello, FeatureMask.ALL xor FeatureMask.QUIET_MODE)
        assertArrayEquals(hex("0105000000"), ready)
        assertEquals(5L, FeatureNegotiation.agreed(ready, offered))
        assertThrows(IllegalArgumentException::class.java) { FeatureNegotiation.ready(hello, FeatureMask.CLIPBOARD) }
        assertThrows(IllegalArgumentException::class.java) { FeatureNegotiation.ready(FeatureNegotiation.hello(offered, 2), offered) }
        assertThrows(IllegalArgumentException::class.java) { FeatureNegotiation.agreed(hex("0108000000"), offered) }
        assertTrue(FeatureFrameType.FIND.allows(fromWatch = true, offered))
        assertTrue(FeatureFrameType.FIND_RESULT.allows(fromWatch = false, offered))
        assertFalse(FeatureFrameType.FIND.allows(fromWatch = false, offered))
        assertFalse(FeatureFrameType.NOTIFICATION.allows(fromWatch = false, FeatureMask.ALL))
        assertFalse(FeatureFrameType.DISMISS.allows(fromWatch = true, FeatureMask.ALL))
    }

    @Test fun fragmentsAndAdvancesOnlyAfterTransportCompletion() {
        val bytes = frame(FeatureFrameType.CLIPBOARD_PUSH, 1, 65535, FeatureClipboard("x".repeat(125)).encode()).bytes
        assertEquals(140, bytes.size)
        val receiver = FeatureFragments()
        val cursor = FeatureSendCursor()
        repeat(8) { index ->
            assertEquals(index, cursor.index)
            val value = FeatureFragments.value(bytes, index)
            assertEquals(if (index == 7) 8 else 20, value.size)
            val complete = receiver.append(value, index * 125L) { assertEquals(140, it.size) }
            assertEquals(index, cursor.index)
            assertArrayEquals(byteArrayOf(0xff.toByte(), index.toByte()), FeatureFragments.ack(index))
            assertEquals(index == 7, cursor.advance(bytes.size))
            if (index == 7) assertArrayEquals(bytes, complete) else assertNull(complete)
        }
        assertNull(receiver.deadline)
        receiver.append(FeatureFragments.value(bytes, 0), 0) {}
        assertThrows(IllegalArgumentException::class.java) { receiver.append(FeatureFragments.value(bytes, 2), 1) {} }
        assertThrows(IllegalArgumentException::class.java) { receiver.append(FeatureFragments.value(bytes, 1), 6000) {} }
        assertThrows(IllegalArgumentException::class.java) { FeatureFragments.ack(8) }
    }

    @Test fun sequenceAndRateLimits() {
        val sequence = FeatureReceiveSequence()
        val first = FeatureHeader(FeatureFrameType.FIND_STOP, 1, 0, 0)
        assertTrue(sequence.expects(first))
        assertFalse(sequence.expects(first.copy(sequence = 2)))
        sequence.advance()
        assertFalse(sequence.expects(first))
        assertTrue(sequence.expects(first.copy(sequence = 2)))
        val limits = FeatureLimits()
        repeat(8) { assertTrue(limits.frame(first, 0)) }
        assertFalse(limits.frame(first, 0))
        assertFalse(limits.frame(first, 166))
        assertTrue(limits.frame(first, 167))
        assertTrue(limits.att(20, 0))
        assertFalse(limits.att(2, 124))
        assertTrue(limits.att(20, 125))
        val battery = FeatureHeader(FeatureFrameType.BATTERY, 1, 0, 3)
        assertTrue(limits.frame(battery, 1000))
        assertFalse(limits.frame(battery, 30999))
        assertTrue(limits.frame(battery, 31000))
    }

    @Test fun queueAndRequestLifecycle() {
        val tx = FeatureTxQueue<Int>()
        repeat(8) { assertTrue(tx.offer(it)) }
        assertFalse(tx.offer(8))
        assertEquals(0, tx.first)
        tx.removeFirst()
        assertTrue(tx.offer(8))
        assertEquals(1, tx.first)
        tx.clear()
        assertNull(tx.first)

        val requests = FeatureRequests<String>()
        val first = checkNotNull(requests.reserve(FeatureFrameType.FIND_RESULT, "find"))
        val second = checkNotNull(requests.reserve(FeatureFrameType.QUIET_ACK, "quiet"))
        assertEquals(1, first)
        assertEquals(2, second)
        assertNull(requests.match(first, FeatureFrameType.FIND_RESULT))
        requests.sent(first, 100)
        requests.sent(second, 200)
        assertNull(requests.match(second, FeatureFrameType.CLIPBOARD_ACK))
        assertEquals("quiet", requests.match(second, FeatureFrameType.QUIET_ACK))
        assertNull(requests.match(second, FeatureFrameType.QUIET_ACK))
        assertTrue(requests.expire(5099).isEmpty())
        assertEquals(listOf("find"), requests.expire(5100))
        requests.reserve(FeatureFrameType.CLIPBOARD_ACK, "clipboard")
        assertEquals(listOf("clipboard"), requests.clear())
        assertEquals(1, requests.reserve(FeatureFrameType.CLIPBOARD_ACK, "new session"))
    }

    @Test fun queueEvictsOldestMatchingNotificationAndPreservesPriorityOrder() {
        val tx = FeatureTxQueue<Pair<FeatureFrameType, Int>>()
        val notification = FeatureFrameType.NOTIFICATION
        val find = FeatureFrameType.FIND to 1
        val oldest = notification to 2
        val priorityReply = FeatureFrameType.DISMISS_ACK to 3
        val nextReply = FeatureFrameType.DISMISS_ACK to 9
        val evicted = mutableListOf<Pair<FeatureFrameType, Int>>()
        assertTrue(tx.offer(find))
        assertTrue(tx.offer(oldest, priority = true))
        assertTrue(tx.offer(priorityReply, priority = true))
        for (id in 4..7) assertTrue(tx.offer(notification to id))
        assertFalse(tx.hasRoom(inFlight = true))

        assertTrue(tx.offer(notification to 8, inFlight = true,
            evictMatch = { it.first == notification }, onEvict = { evicted.add(it) }))
        assertEquals(listOf(oldest), evicted)
        assertTrue(tx.offer(nextReply, priority = true))
        val expected = listOf(priorityReply, nextReply, find) + (4..8).map { notification to it }
        for (item in expected) {
            assertEquals(item, tx.first)
            tx.removeFirst()
        }
        assertNull(tx.first)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [RecordingFeatureGatt::class])
class FeatureChannelStateTest {
    private val service = BluetoothGattService(FeatureChannel.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
    private val input = service.characteristic(FeatureChannel.INPUT, BluetoothGattCharacteristic.PROPERTY_WRITE)
    private val output = service.characteristic(FeatureChannel.OUTPUT, BluetoothGattCharacteristic.PROPERTY_INDICATE,
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
    private val gatt = ShadowBluetoothGatt.newInstance(FeatureGattTestDevice(service).device)
    private val recording = Shadow.extract<RecordingFeatureGatt>(gatt)
    private val handler = Handler(Looper.getMainLooper())
    private var canWrite = true
    private val mask = FeatureMask.PHONE_BATTERY or FeatureMask.PHONE_BATTERY_STATE or FeatureMask.FIND_PHONE or FeatureMask.FIND_WATCH or FeatureMask.CLIPBOARD or
        FeatureMask.NOTIFICATIONS or FeatureMask.QUIET_MODE or FeatureMask.SLEEP_POWER_SAVING or FeatureMask.WORK_MODE or
        FeatureMask.BATTERY or FeatureMask.FAST_WATCH_BATTERY
    private var stalledGatt: BluetoothGatt? = null
    private val channel = FeatureChannel(RuntimeEnvironment.getApplication(), handler, { it === gatt },
        { canWrite }, {}, supportedFeatures = mask, onGattStalled = { stalledGatt = it })

    init {
        recording.gattCallback = object : BluetoothGattCallback() {
            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                handler.post { channel.descriptorWritten(gatt, descriptor, status) }
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                handler.post { channel.characteristicWritten(gatt, characteristic, status) }
            }
        }
        recording.addDiscoverableService(service)
        recording.allowCharacteristicNotification(output)
        gatt.discoverServices()
    }

    @After fun close() { channel.closeGatt() }

    private fun received(type: FeatureFrameType, seq: Long, id: Int, payload: ByteArray) =
        FeatureFrame(FeatureHeader(type, seq, id, payload.size), payload).bytes

    private fun activate() {
        channel.afterInitialKeepAlive(gatt)
        advance(300)
        val hello = recording.attempts.single().second
        assertEquals(mask, FeatureFrame.parse(hello.copyOfRange(1, hello.size)).payload.le(2, 4))
        val ready = received(FeatureFrameType.READY, 0, 0, FeatureNegotiation.ready(
            FeatureNegotiation.hello(mask), FeatureMask.ALL))
        channel.changed(output, FeatureFragments.value(ready, 0))
        assertFalse(channel.connection.value.connected)
        advance(300)
        assertArrayEquals(FeatureFragments.ack(0), recording.attempts.last().second)
        assertEquals(FeatureChannel.Connection(true, mask), channel.connection.value)
        recording.attempts.clear()
    }

    @Test fun peerRestartCancelsOldWorkOnceAndDrainsSubmittedWriteBeforeHello() {
        activate()
        val session = channel.sessionId
        val battery = mutableListOf<FeatureStatus>()
        val find = mutableListOf<FeatureStatus>()
        recording.reportWrites = false
        channel.battery(FeatureBattery(98, 1, true)) { battery.add(it) }
        channel.find(FeatureFind(1, 2)) { find.add(it) }
        advance(300)
        assertEquals(FeatureFrameType.BATTERY, FeatureHeader.parse(recording.attempts.single().second, 1).type)
        channel.onPeerSessionLost(gatt)
        assertEquals(listOf(FeatureStatus.UNAVAILABLE), battery)
        assertEquals(listOf(FeatureStatus.FAILED), find)
        assertTrue(channel.blocksKeepAlive)
        recording.attempts.clear()
        canWrite = false
        channel.characteristicWritten(gatt, input, BluetoothGatt.GATT_WRITE_NOT_PERMITTED)
        assertFalse(channel.blocksKeepAlive)
        advance(FeatureLink.DEADLINE_MS + 1)
        assertTrue(recording.attempts.isEmpty())
        canWrite = true
        recording.reportWrites = true
        channel.keepAliveFinished()
        channel.onPeerSessionLost(gatt)
        advance(300)
        assertEquals(FeatureFrameType.HELLO, FeatureHeader.parse(recording.attempts.single().second, 1).type)
        assertEquals(session + 1, channel.sessionId)
        assertEquals(1, battery.size)
        assertEquals(1, find.size)
    }

    @Test fun peerRestartBypassesExistingRecoveryBackoff() {
        activate()
        recording.reportWrites = false
        channel.find(FeatureFind(1, 2)) {}
        advance(300)
        channel.characteristicWritten(gatt, input, BluetoothGatt.GATT_WRITE_NOT_PERMITTED)
        recording.attempts.clear()
        channel.onPeerSessionLost(gatt)
        advance(FeatureLink.RETRY_MS)
        assertEquals(FeatureFrameType.HELLO, FeatureHeader.parse(recording.attempts.single().second, 1).type)
    }

    @Test fun watchBatteryCompletesOnlyAfterGattAcceptsIt() {
        activate()
        recording.reportWrites = false
        val delivery = mutableListOf<FeatureStatus>()
        channel.battery(FeatureBattery(98, 1, true)) { delivery.add(it) }
        advance(300)
        assertEquals(FeatureFrameType.BATTERY, FeatureHeader.parse(recording.attempts.single().second, 1).type)
        assertTrue(delivery.isEmpty())
        channel.characteristicWritten(gatt, input, BluetoothGatt.GATT_SUCCESS)
        assertEquals(listOf(FeatureStatus.OK), delivery)
    }

    @Test fun watchBatteryBlockedByKeepAliveCanBeRetriedAfterItExpires() {
        activate()
        canWrite = false
        val delivery = mutableListOf<FeatureStatus>()
        val battery = FeatureBattery(98, 1, true)
        channel.battery(battery) { delivery.add(it) }
        advance(0)
        assertTrue(delivery.isEmpty())
        advance(FeatureLink.TRANSFER_MS)
        assertEquals(listOf(FeatureStatus.BUSY), delivery)
        assertTrue(recording.attempts.isEmpty())
        canWrite = true
        channel.battery(battery) { delivery.add(it) }
        advance(300)
        assertEquals(listOf(FeatureStatus.BUSY, FeatureStatus.OK), delivery)
    }

    @Test fun phoneBatteryAppearsAfterAckAndClearsOnUnknownAndDisconnect() {
        activate()
        val updates = mutableListOf<Pair<Int?, Boolean?>>()
        channel.onPhoneBattery { level, charging -> updates.add(level to charging) }
        fun deliver(seq: Long, vararg payload: Byte) {
            val packet = received(FeatureFrameType.PHONE_BATTERY, seq, 0, payload)
            channel.changed(output, FeatureFragments.value(packet, 0))
            advance(300)
            assertArrayEquals(FeatureFragments.ack(0), recording.attempts.last().second)
        }
        deliver(1, 86.toByte(), 1.toByte())
        deliver(2, 255.toByte(), 0.toByte())
        deliver(3, 0.toByte())
        assertEquals(listOf(86 to true, null to false, 0 to null), updates)
        assertTrue(channel.connection.value.connected)
        channel.closeGatt()
        assertEquals(null to null, updates.last())
    }

    @Test fun negotiatesOnlyWithResponsiveInstanceAfterBluetoothRecovery() {
        repeat(2) {
            val duplicate = BluetoothGattService(FeatureChannel.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            duplicate.characteristic(FeatureChannel.INPUT, BluetoothGattCharacteristic.PROPERTY_WRITE)
            val notify = duplicate.characteristic(FeatureChannel.OUTPUT, BluetoothGattCharacteristic.PROPERTY_INDICATE,
                UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            recording.allowCharacteristicNotification(notify)
            recording.addDiscoverableService(duplicate)
        }
        gatt.discoverServices()
        val instances = gatt.services.sortedByDescending { it.getCharacteristic(FeatureChannel.INPUT).instanceId }
        assertEquals(3, instances.size)
        val first = instances.first().getCharacteristic(FeatureChannel.INPUT)
        val tried = mutableListOf<BluetoothGattCharacteristic>()
        val callbacks = recording.gattCallback
        recording.gattCallback = object : BluetoothGattCallback() {
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                callbacks.onDescriptorWrite(g, d, status)
            }
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                tried.add(c)
                callbacks.onCharacteristicWrite(g, c, if (c === first) BluetoothGatt.GATT_WRITE_NOT_PERMITTED else status)
            }
        }
        channel.afterInitialKeepAlive(gatt)
        advance(FeatureLink.RETRY_MS + 100)
        assertFalse(channel.connection.value.connected)
        // The second instance accepts HELLO but never responds.
        advance(FeatureLink.DEADLINE_MS + 2_000)
        assertEquals(instances.map { it.getCharacteristic(FeatureChannel.INPUT) }, tried)
        val ready = received(FeatureFrameType.READY, 0, 0, FeatureNegotiation.ready(
            FeatureNegotiation.hello(mask), FeatureMask.ALL))
        channel.changed(instances[1].getCharacteristic(FeatureChannel.OUTPUT), FeatureFragments.value(ready, 0))
        advance(0)
        assertFalse(channel.connection.value.connected)
        val liveOutput = instances.last().getCharacteristic(FeatureChannel.OUTPUT)
        channel.changed(liveOutput, FeatureFragments.value(ready, 0))
        advance(300)
        assertEquals(FeatureChannel.Connection(true, mask), channel.connection.value)
        assertNull(stalledGatt)

        var phoneFound: FeatureStatus? = null
        channel.find(FeatureFind(1, 2)) { phoneFound = it }
        advance(300)
        val request = FeatureHeader.parse(recording.attempts.last().second, 1)
        assertEquals(FeatureFrameType.FIND, request.type)
        fun deliver(type: FeatureFrameType, seq: Long, id: Int, payload: ByteArray) {
            channel.changed(liveOutput, FeatureFragments.value(received(type, seq, id, payload), 0))
            advance(600)
        }
        deliver(FeatureFrameType.FIND_RESULT, 1, request.requestId, FeatureStatus.OK.encode())
        assertEquals(FeatureStatus.OK, phoneFound)
        var watchFound = false
        channel.onFind { watchFound = true; FeatureStatus.OK }
        val shortcuts = mutableListOf<FeatureQuietState>()
        channel.onQuietState { state, isRequest ->
            assertTrue(isRequest)
            shortcuts.add(state)
            FeatureQuietAck(FeatureStatus.OK, state.quietEnabled)
        }
        advance(0)
        deliver(FeatureFrameType.FIND, 2, 7, FeatureFind(1, 2).encode())
        assertTrue(watchFound)
        val sleep = FeatureQuietState(true, 0, 3, shortcutTriggered = true, sleepPowerSaving = true)
        val work = sleep.copy(sleepPowerSaving = false, workMode = true)
        deliver(FeatureFrameType.QUIET_STATE, 3, 8, sleep.encode())
        deliver(FeatureFrameType.QUIET_STATE, 4, 9, work.encode())
        assertEquals(listOf(sleep, work), shortcuts)
        assertEquals(FeatureFrameType.QUIET_ACK, FeatureHeader.parse(recording.attempts.last().second, 1).type)
    }

    @Test fun invalidIndicationRecoversWithHelloOnTheExistingSubscription() {
        activate()
        channel.changed(output, byteArrayOf(0, 0))
        assertFalse(channel.connection.value.connected)
        advance(2_999)
        assertTrue(recording.attempts.isEmpty())
        advance(1)
        val hello = recording.attempts.single().second
        assertEquals(FeatureFrameType.HELLO, FeatureFrame.parse(hello.copyOfRange(1, hello.size)).header.type)
        advance(300)
        val ready = received(FeatureFrameType.READY, 0, 0, FeatureNegotiation.ready(
            FeatureNegotiation.hello(mask), FeatureMask.ALL))
        channel.changed(output, FeatureFragments.value(ready, 0))
        advance(300)
        assertEquals(FeatureChannel.Connection(true, mask), channel.connection.value)
    }

    @Test fun aLostAttCallbackRequestsReplacementOfTheStalledGatt() {
        activate()
        recording.reportWrites = false
        channel.find(FeatureFind(1, 2)) {}
        advance(300)
        assertTrue(recording.attempts.isNotEmpty())
        advance(FeatureLink.TRANSFER_MS + FeatureLink.DEADLINE_MS)
        assertTrue(stalledGatt === gatt)
        assertFalse(channel.connection.value.connected)
    }

    @Test fun handshakeStartsWhenKeepAliveReleasesGattEvenAfterTheOldDeadline() {
        canWrite = false
        channel.afterInitialKeepAlive(gatt)
        advance(FeatureLink.DEADLINE_MS + 500)
        assertTrue(recording.attempts.isEmpty())

        canWrite = true
        channel.keepAliveFinished()
        advance(300)
        val hello = recording.attempts.single().second
        assertEquals(FeatureFrameType.HELLO, FeatureHeader.parse(hello, 1).type)
        val ready = received(FeatureFrameType.READY, 0, 0, FeatureNegotiation.ready(
            FeatureNegotiation.hello(mask), FeatureMask.ALL))
        channel.changed(output, FeatureFragments.value(ready, 0))
        advance(300)
        assertEquals(FeatureChannel.Connection(true, mask), channel.connection.value)
    }

    @Test fun finderPassesNotificationWhoseFirstFragmentThePhoneRejected() {
        activate()
        val notification = mutableListOf<FeatureStatus>()
        recording.reportWrites = false
        channel.notification(FeatureNotification(1, 1, "App", "Message")) { notification.add(it) }
        advance(250)
        val first = FeatureHeader.parse(recording.attempts.single().second, 1)
        assertEquals(FeatureFrameType.NOTIFICATION, first.type)
        channel.characteristicWritten(gatt, input, FeatureLink.ATT_INSUFFICIENT_RESOURCES)

        recording.reportWrites = true
        val find = mutableListOf<FeatureStatus>()
        channel.find(FeatureFind(1, 2)) { find.add(it) }
        advance(250)
        assertEquals(listOf(FeatureStatus.FAILED), notification)
        val request = FeatureHeader.parse(recording.attempts.last().second, 1)
        assertEquals(FeatureFrameType.FIND, request.type)
        assertEquals(first.sequence, request.sequence)
        val answer = received(FeatureFrameType.FIND_RESULT, 1, request.requestId, FeatureStatus.OK.encode())
        channel.changed(output, FeatureFragments.value(answer, 0))
        advance(300)
        assertEquals(listOf(FeatureStatus.OK), find)
        assertEquals(FeatureChannel.Connection(true, mask), channel.connection.value)
    }

    @Test fun fragmentedIndicationsAreAckedAheadOfQueuedAppWrites() {
        activate()
        val value = "x".repeat(125)
        val receivedText = mutableListOf<String>()
        channel.onClipboardPush {
            receivedText.add(it.text)
            FeatureStatus.OK
        }
        canWrite = false
        channel.find(FeatureFind(1, 2)) {}
        advance(0)

        val frame = received(FeatureFrameType.CLIPBOARD_PUSH, 1, 42, FeatureClipboard(value).encode())
        channel.changed(output, FeatureFragments.value(frame, 0))
        assertTrue(recording.attempts.isEmpty())
        canWrite = true
        channel.keepAliveFinished()
        advance(250)
        assertArrayEquals(FeatureFragments.ack(0), recording.attempts.first().second)
        for (index in 1..7) {
            channel.changed(output, FeatureFragments.value(frame, index))
            advance(250)
        }
        assertEquals(listOf(value), receivedText)
        advance(500)
        val acks = recording.attempts.map { it.second }.filter { it.u8(0) == 0xff }
        assertEquals((0..7).toList(), acks.map { it.u8(1) })
        val appFrames = recording.attempts.map { it.second }.filter { it.u8(0) == 0 }
            .map { FeatureFrame.parse(it.copyOfRange(1, it.size)) }
        assertEquals(listOf(FeatureFrameType.FIND, FeatureFrameType.CLIPBOARD_ACK), appFrames.map { it.header.type })
        assertEquals(listOf(1L, 2L), appFrames.map { it.header.sequence })
        assertEquals(42, appFrames.last().header.requestId)
    }

    @Test fun matchesRepliesAndFailsPendingRequestsOnGattClose() {
        activate()
        val find = mutableListOf<FeatureStatus>()
        val clipboard = mutableListOf<FeatureStatus>()
        channel.find(FeatureFind(1, 2)) { find.add(it) }
        channel.clipboardPush(FeatureClipboard("txt")) { clipboard.add(it) }
        advance(600)
        val sent = recording.attempts.map { (_, fragment) -> FeatureFrame.parse(fragment.copyOfRange(1, fragment.size)) }
        val id = sent.first().header.requestId
        val wrong = received(FeatureFrameType.CLIPBOARD_ACK, 1, id, byteArrayOf(0))
        channel.changed(output, FeatureFragments.value(wrong, 0))
        advance(300)
        assertTrue(find.isEmpty())
        assertTrue(clipboard.isEmpty())
        val right = received(FeatureFrameType.FIND_RESULT, 2, id, byteArrayOf(3))
        channel.changed(output, FeatureFragments.value(right, 0))
        advance(300)
        assertEquals(listOf(FeatureStatus.DENIED), find)
        channel.closeGatt()
        assertEquals(listOf(FeatureStatus.FAILED), clipboard)
        assertEquals(FeatureChannel.Connection(), channel.connection.value)
    }

    @Test fun notificationOverflowFailsOldestQueuedNotificationAndKeepsUserCommands() {
        activate()
        val notifications = mutableListOf<Pair<Long, FeatureStatus>>()
        fun notify(id: Long) = channel.notification(FeatureNotification(id, 1, null, null)) {
            notifications.add(id to it)
        }

        recording.reportWrites = false
        notify(1)
        advance(250)
        val firstFragment = recording.attempts.single().second
        assertEquals(FeatureFrameType.NOTIFICATION, FeatureHeader.parse(firstFragment, 1).type)
        val find = mutableListOf<FeatureStatus>()
        val clipboard = mutableListOf<FeatureStatus>()
        channel.find(FeatureFind(1, 2)) { find.add(it) }
        channel.clipboardPush(FeatureClipboard("txt")) { clipboard.add(it) }
        for (id in 2L..6L) notify(id)
        advance(0)
        assertTrue(notifications.isEmpty())
        notify(7)
        advance(0)
        assertEquals(listOf(2L to FeatureStatus.FAILED), notifications)
        assertTrue(find.isEmpty())
        assertTrue(clipboard.isEmpty())

        recording.reportWrites = true
        channel.characteristicWritten(gatt, input, BluetoothGatt.GATT_SUCCESS)
        advance(4_000)
        val fragments = FeatureFragments()
        val sent = recording.attempts.map { it.second }.filter { it.u8(0) != 0xff }
            .mapNotNull { fragment -> fragments.append(fragment, 0) {}?.let(FeatureFrame::parse) }
        assertEquals((1L..8L).toList(), sent.map { it.header.sequence })
        assertEquals(listOf(1L, 3L, 4L, 5L, 6L, 7L),
            sent.filter { it.header.type == FeatureFrameType.NOTIFICATION }.map { it.notification().notificationId })
        assertEquals(FeatureFrameType.FIND, sent[1].header.type)
        assertEquals(FeatureFrameType.CLIPBOARD_PUSH, sent[2].header.type)
        val result = received(FeatureFrameType.FIND_RESULT, 1, sent[1].header.requestId, FeatureStatus.OK.encode())
        channel.changed(output, FeatureFragments.value(result, 0))
        advance(300)
        assertEquals(listOf(FeatureStatus.OK), find)
        assertEquals(listOf(2L to FeatureStatus.FAILED), notifications)
    }

    @Test fun notificationReturnsBusyWhenQueueContainsOnlyUserCommands() {
        activate()
        canWrite = false
        val commands = mutableListOf<FeatureStatus>()
        repeat(8) { channel.find(FeatureFind(1, 2)) { commands.add(it) } }
        val notifications = mutableListOf<FeatureStatus>()
        channel.notification(FeatureNotification(1, 1, null, null)) { notifications.add(it) }
        advance(0)
        assertEquals(listOf(FeatureStatus.BUSY), notifications)
        assertTrue(commands.isEmpty())
        assertTrue(recording.attempts.isEmpty())
        channel.closeGatt()
        assertEquals(List(8) { FeatureStatus.FAILED }, commands)
        assertEquals(listOf(FeatureStatus.BUSY), notifications)
    }

    @Test fun notificationOverflowEvictsUnstartedTransferNotificationFirst() {
        activate()
        canWrite = false
        val notifications = mutableListOf<Pair<Long, FeatureStatus>>()
        fun notify(id: Long) = channel.notification(FeatureNotification(id, 1, null, null)) {
            notifications.add(id to it)
        }
        val commands = mutableListOf<FeatureStatus>()
        notify(1)
        advance(0) // Moves notification 1 into unstarted transfer (canWrite == false).
        repeat(7) { channel.find(FeatureFind(1, 2)) { commands.add(it) } }
        advance(0)
        assertTrue(notifications.isEmpty())
        assertTrue(recording.attempts.isEmpty())

        notify(2)
        advance(0)
        assertEquals(listOf(1L to FeatureStatus.FAILED), notifications)
        assertTrue(commands.isEmpty())

        canWrite = true
        channel.keepAliveFinished()
        advance(4_000)
        val fragments = FeatureFragments()
        val sent = recording.attempts.map { it.second }.filter { it.u8(0) != 0xff }
            .mapNotNull { fragment -> fragments.append(fragment, 0) {}?.let(FeatureFrame::parse) }
        assertEquals((1L..8L).toList(), sent.map { it.header.sequence })
        assertEquals(listOf(2L),
            sent.filter { it.header.type == FeatureFrameType.NOTIFICATION }.map { it.notification().notificationId })
    }

    @Test fun notificationDoesNotStarveDeferredIncomingRequestOnFullQueue() {
        activate()
        recording.reportWrites = false
        val notifications = mutableListOf<Pair<Long, FeatureStatus>>()
        fun notify(id: Long) = channel.notification(FeatureNotification(id, 1, null, null)) {
            notifications.add(id to it)
        }
        notify(1)
        advance(250) // Starts writing notification 1 (transfer != null, started = true).
        for (id in 2L..8L) notify(id)
        advance(0)
        assertTrue(notifications.isEmpty())

        val dismissed = mutableListOf<Long>()
        channel.onDismiss {
            dismissed.add(it.notificationId)
            FeatureStatus.OK
        }
        val incomingDismiss = received(FeatureFrameType.DISMISS, 1, 77, littleEndian(42, 4))
        channel.changed(output, FeatureFragments.value(incomingDismiss, 0))
        advance(250)
        // Complete fragment 0 of notification 1 so pump() advances to ACK for incomingDismiss.
        channel.characteristicWritten(gatt, input, BluetoothGatt.GATT_SUCCESS)
        advance(0)
        // Complete ACK write so Kind.ACK sets deferredRequest = incomingDismiss (queue 8/8 full).
        channel.characteristicWritten(gatt, input, BluetoothGatt.GATT_SUCCESS)
        advance(250) // Allows pump() to start fragment 1 write while reportWrites is false.

        // New notification must not displace or starve deferredRequest; it gets BUSY immediately.
        notify(9)
        advance(0)
        assertEquals(listOf(9L to FeatureStatus.BUSY), notifications)
        assertTrue(dismissed.isEmpty())

        // Finish remaining write of notification 1 -> deferredRequest dispatches DISMISS_ACK ahead of new telemetry.
        recording.reportWrites = true
        channel.characteristicWritten(gatt, input, BluetoothGatt.GATT_SUCCESS)
        advance(4_000)
        assertEquals(listOf(42L), dismissed)
        val fragments = FeatureFragments()
        val sent = recording.attempts.map { it.second }.filter { it.u8(0) != 0xff }
            .mapNotNull { fragment -> fragments.append(fragment, 0) {}?.let(FeatureFrame::parse) }
        val reply = sent.firstOrNull { it.header.type == FeatureFrameType.DISMISS_ACK }
        assertNotNull(reply)
        assertEquals(77, reply!!.header.requestId)
        assertEquals(FeatureStatus.OK, reply.status())
    }
}
