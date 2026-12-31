package com.gw7.netbridge

import android.Manifest
import android.app.AlarmManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.CONNECT_TIMEOUT_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.DISCOVERY_TIMEOUT_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.RESET_RECONNECT_DELAY_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.SCAN_TIMEOUT_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.SCREEN_OFF_SCAN_TIMEOUT_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.UPGRADE_SCAN_BACKOFF_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.UPGRADE_SCAN_DURATION_MS
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.ams.AmsClient
import com.gw7.netbridge.ams.AmsProtocol
import com.gw7.netbridge.ams.AmsState
import com.gw7.netbridge.diagnostics.BleDiagnosticReason
import com.gw7.netbridge.hfp.HfpAutoConnectStateStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothGatt

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class KeepAliveBleConnectorTest {
    private val context = RuntimeEnvironment.getApplication()
    private val priorBleState = BleCentralKeepAliveState.snapshot.value
    private val priorHfpState = HfpAutoConnectStateStore.snapshot.value
    private lateinit var controller: ServiceController<BleCentralKeepAliveService>
    private lateinit var service: BleCentralKeepAliveService
    private lateinit var connector: KeepAliveBleConnector
    private lateinit var manager: BluetoothManager
    private lateinit var adapter: BluetoothAdapter
    private lateinit var phone: BluetoothDevice
    private val power get() = shadowOf(checkNotNull(service.getSystemService(PowerManager::class.java)))
    private val alarms get() = shadowOf(checkNotNull(service.getSystemService(AlarmManager::class.java)))
    private val scanner get() = shadowOf(checkNotNull(adapter.bluetoothLeScanner))

    @Before
    fun createService() {
        shadowOf(context).grantPermissions(
            Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.ACCESS_FINE_LOCATION
        )
        BleCentralKeepAliveService.setHfpAutoConnectEnabled(context, false)
        controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        service = controller.get()
        connector = service.bleConnector
        manager = checkNotNull(service.getSystemService(BluetoothManager::class.java))
        adapter = checkNotNull(manager.adapter)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        phone = adapter.getRemoteDevice("02:00:00:00:00:01")
        power.setIsInteractive(true)
        power.setIsDeviceIdleMode(false)
    }

    @After
    fun destroyService() {
        try {
            if (::controller.isInitialized) controller.destroy()
        } finally {
            BleCentralKeepAliveState.update(priorBleState)
            HfpAutoConnectStateStore.update(priorHfpState)
            WearSysProxySettingsEnforcer.resetRuntimeTypeKickGuardForTest()
        }
    }

    @Test
    @Config(sdk = [30], shadows = [Api30GattServerBluetoothManager::class])
    fun screenOffWithoutForcedPriorityPrefersGattServerBeforeScanning() {
        power.setIsInteractive(false)
        shadowOf(phone).setType(BluetoothDevice.DEVICE_TYPE_LE)
        Shadow.extract<Api30GattServerBluetoothManager>(manager)
            .addDevice(BluetoothProfile.GATT_SERVER, BluetoothProfile.STATE_CONNECTED, phone)
        assertTrue(BleCentralKeepAliveService.hasBluetoothScanPermission(service))

        connector.connectToCompanion(forceReconnect = false)

        assertEquals(BleCentralRoleState.CONNECTING, service.stateMachine.state)
        assertEquals(CompanionMacSource.GATT_SERVER_FALLBACK, connector.activeTargetSource)
        assertEquals(phone.address, connector.activeTargetMac)
        assertSame(shadowOf(phone).bluetoothGatts.single(), connector.activeGatt)
        assertTrue(scanner.scanCallbacks.isEmpty())
        assertNull(connector.activeScanCallback)
        assertTrue(alarms.scheduledAlarms.none { it.tag == SCAN_TIMEOUT_TAG })
    }

    @Test
    fun dozeScanArmsWakeupTimeoutAndStopCancelsBothTimeoutPaths() {
        power.setIsInteractive(false)
        power.setIsDeviceIdleMode(true)
        assertScanTimeoutScheduled(SCREEN_OFF_SCAN_TIMEOUT_MS)
        val timeout = checkNotNull(connector.scanTimeoutRunnable)
        val listener = checkNotNull(connector.scanTimeoutAlarmListener)

        connector.stopBleScan()

        assertScanStopped(timeout)
        listener.onAlarm()
        advance(SCREEN_OFF_SCAN_TIMEOUT_MS)
        assertNull(connector.pendingRetryRunnable)
    }

    @Test
    fun userPresentChecksForAnAbsentLinkWithoutWaitingForARetry() {
        assertNull(connector.pendingRetryRunnable)
        assertNull(connector.activeScanCallback)

        service.screenPowerReceiver.onReceive(service, Intent(Intent.ACTION_USER_PRESENT))
        val scan = checkNotNull(connector.activeScanCallback)
        service.screenPowerReceiver.onReceive(service, Intent(Intent.ACTION_SCREEN_ON))

        assertSame(scan, connector.activeScanCallback)
        assertEquals(1, scanner.scanCallbacks.size)
    }

    @Test
    fun screenOffStopsScanCancelsWakeupAlarmAndSchedulesFallbackRetry() {
        assertScanTimeoutScheduled(SCAN_TIMEOUT_MS)
        val timeout = checkNotNull(connector.scanTimeoutRunnable)
        val listener = checkNotNull(connector.scanTimeoutAlarmListener)
        power.setIsInteractive(false)

        connector.handleScreenOffDuringScan()

        assertScanStopped(timeout)
        val retry = checkNotNull(connector.pendingRetryRunnable)
        listener.onAlarm()
        assertSame(retry, connector.pendingRetryRunnable)
    }

    @Test
    fun automaticRetryScanPreservesTimeoutUntilForcedReconnect() {
        assertScanTimeoutScheduled(SCAN_TIMEOUT_MS)
        advance(SCAN_TIMEOUT_MS)
        val timeout = BleCentralKeepAliveState.snapshot.value
        assertEquals(BleDiagnosticReason.SCAN_TIMEOUT, timeout.reason)
        assertNotNull(timeout.errorNote)
        assertNotNull(connector.pendingRetryRunnable)

        advance(KeepAliveStateMachine.BASE_BACKOFF_MS)

        val retry = BleCentralKeepAliveState.snapshot.value
        assertEquals(BleCentralRoleState.SCANNING, retry.state)
        assertEquals(BleDiagnosticReason.SCAN_TIMEOUT, retry.reason)
        assertEquals(timeout.errorNote, retry.errorNote)
        assertNull(connector.pendingRetryRunnable)

        connector.connectToCompanion(forceReconnect = true)

        val forced = BleCentralKeepAliveState.snapshot.value
        assertEquals(BleCentralRoleState.SCANNING, forced.state)
        assertEquals(BleDiagnosticReason.NONE, forced.reason)
        assertNull(forced.errorNote)
    }

    @Test
    fun nonForcedReconnectWithPendingRetryPreservesTimeout() {
        assertScanTimeoutScheduled(SCAN_TIMEOUT_MS)
        advance(SCAN_TIMEOUT_MS)
        val retry = checkNotNull(connector.pendingRetryRunnable)
        val timeout = BleCentralKeepAliveState.snapshot.value
        assertEquals(BleDiagnosticReason.SCAN_TIMEOUT, timeout.reason)

        connector.connectToCompanion(forceReconnect = false)

        val current = BleCentralKeepAliveState.snapshot.value
        assertEquals(BleDiagnosticReason.SCAN_TIMEOUT, current.reason)
        assertEquals(timeout.errorNote, current.errorNote)
        assertSame(retry, connector.pendingRetryRunnable)
        assertNull(connector.activeScanCallback)
    }

    @Test
    fun classicCoexistenceCancelsUpgradeTimerAndActiveScanAndReleaseReschedules() {
        val fallbackGatt = ShadowBluetoothGatt.newInstance(phone)
        connector.activeGatt = fallbackGatt
        service.stateMachine.onConnectionStateChange(
            phone.address, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED, isFallback = true
        )
        val firstDelay = UPGRADE_SCAN_BACKOFF_MS.first()
        val token = Any()
        connector.handleScreenOn()

        service.classicCoexistence.acquire(token)
        advance(firstDelay)
        assertTrue(scanner.scanCallbacks.isEmpty())

        service.classicCoexistence.release(token)
        advance(firstDelay - 1L)
        assertTrue(scanner.scanCallbacks.isEmpty())
        advance(1L)
        assertEquals(1, scanner.scanCallbacks.size)
        assertSame(fallbackGatt, connector.activeGatt)

        service.classicCoexistence.acquire(token)
        assertTrue(scanner.scanCallbacks.isEmpty())
        advance(UPGRADE_SCAN_DURATION_MS)
        service.classicCoexistence.release(token)
        advance(firstDelay)
        assertEquals(1, scanner.scanCallbacks.size)
        assertSame(fallbackGatt, connector.activeGatt)
    }

    @Test
    fun verifiedFallbackStaysOpenWhenTheScreenWakes() {
        val gatt = ShadowBluetoothGatt.newInstance(phone)
        connector.activeGatt = gatt
        service.stateMachine.onConnectionStateChange(
            phone.address, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED, isFallback = true
        )
        connector.handleScreenOn()
        service.gattSession.keepAliveSubscribedViaCccdForGatt = true
        connector.onKeepAliveSubscribed(gatt)
        connector.handleScreenOn()
        advance(UPGRADE_SCAN_BACKOFF_MS.first())
        assertTrue(scanner.scanCallbacks.isEmpty())
        assertSame(gatt, connector.activeGatt)
    }

    @Test
    @Config(sdk = [30], shadows = [Api30GattServerBluetoothManager::class])
    fun recoveryUsesPreviouslySubscribedBondedPeerOnlyOnce() {
        val previous = ShadowBluetoothGatt.newInstance(phone)
        shadowOf(phone).setBondState(BluetoothDevice.BOND_BONDED)
        Shadow.extract<Api30GattServerBluetoothManager>(manager)
            .addDevice(BluetoothProfile.GATT_SERVER, BluetoothProfile.STATE_CONNECTED, phone)
        connector.activeGatt = previous
        connector.onKeepAliveSubscribed(previous)
        connector.connectToCompanion(forceReconnect = true)
        assertNotNull(connector.activeScanCallback)
        connector.reconnectKnownPeer()
        assertNull(connector.activeScanCallback)
        assertEquals(phone, connector.activeGatt?.device)
        connector.connectToCompanion(forceReconnect = true)
        connector.reconnectKnownPeer()
        assertNotNull(connector.activeScanCallback)
        assertNull(connector.activeGatt)
    }

    private fun rememberPhone() {
        val previous = ShadowBluetoothGatt.newInstance(phone)
        shadowOf(phone).setBondState(BluetoothDevice.BOND_BONDED)
        connector.activeGatt = previous
        connector.onKeepAliveSubscribed(previous)
    }

    private fun aclConnected(device: BluetoothDevice, transport: Int = BluetoothDevice.TRANSPORT_LE) {
        service.btStateReceiver.onReceive(service, Intent(BluetoothDevice.ACTION_ACL_CONNECTED).apply {
            putExtra(BluetoothDevice.EXTRA_TRANSPORT, transport)
            putExtra(BluetoothDevice.EXTRA_DEVICE, device)
        })
    }

    @Test
    fun returningLeLinkAttachesBeforeAdvertisementOrValidatedNetwork() {
        rememberPhone()
        connector.connectToCompanion(forceReconnect = true)
        val timeout = checkNotNull(connector.scanTimeoutRunnable)
        val oldScan = checkNotNull(connector.activeScanCallback)

        aclConnected(phone)

        assertScanStopped(timeout)
        val attached = checkNotNull(connector.activeGatt)
        assertEquals(phone, attached.device)
        assertEquals(BleCentralRoleState.CONNECTING, service.stateMachine.state)
        aclConnected(phone)
        oldScan.onScanFailed(1)
        timeout.run()
        advance(1)
        assertSame(attached, connector.activeGatt)
        assertNull(connector.pendingRetryRunnable)

        connector.connectToCompanion(forceReconnect = true)
        aclConnected(phone)
        assertNotNull(connector.activeScanCallback)
        assertNull(connector.activeGatt)
    }

    @Test
    fun returningLeLinkCancelsPendingRetryWhileAsleep() {
        rememberPhone()
        power.setIsInteractive(false)
        service.stateMachine.onConnectionStateChange(
            phone.address, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED
        )
        connector.onConnectionStateChange(checkNotNull(connector.activeGatt), 19, BluetoothProfile.STATE_DISCONNECTED)
        advance(1)
        assertNotNull(connector.pendingRetryRunnable)

        aclConnected(phone)

        val attached = checkNotNull(connector.activeGatt)
        assertNull(connector.pendingRetryRunnable)
        assertFalse(connector.preferHighPriorityScanOnce)
        advance(KeepAliveStateMachine.FAST_LINK_DROP_RETRY_MS)
        assertSame(attached, connector.activeGatt)
        assertNull(connector.activeScanCallback)
    }

    @Test
    fun unrelatedClassicAndUnbondedLinksLeaveRecoveryScanAlone() {
        rememberPhone()
        connector.connectToCompanion(forceReconnect = true)
        val scan = checkNotNull(connector.activeScanCallback)
        val other = adapter.getRemoteDevice("02:00:00:00:00:02")
        shadowOf(other).setBondState(BluetoothDevice.BOND_BONDED)
        aclConnected(other)
        aclConnected(phone, BluetoothDevice.TRANSPORT_BREDR)
        aclConnected(phone, BluetoothDevice.TRANSPORT_AUTO)
        shadowOf(phone).setBondState(BluetoothDevice.BOND_NONE)
        aclConnected(phone)
        assertSame(scan, connector.activeScanCallback)
        assertNull(connector.activeGatt)
    }

    private fun connectWithOnlyAppleServices(): Pair<BluetoothGatt, RecordingFeatureGatt> {
        shadowOf(phone).setBondState(BluetoothDevice.BOND_BONDED)
        com.gw7.netbridge.ancs.AncsClient.preferences(context).edit()
            .putBoolean(com.gw7.netbridge.ancs.AncsClient.ENABLED_KEY, false).commit()
        AmsClient.preferences(context).edit().putBoolean(AmsClient.ENABLED_KEY, false).commit()
        connector.connectToDiscoveredDevice(phone, isFallback = false)
        val gatt = checkNotNull(connector.activeGatt)
        val recording = Shadow.extract<RecordingFeatureGatt>(gatt)
        recording.addDiscoverableService(BluetoothGattService(
            AmsProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY
        ))
        // Enter at initial service discovery: Robolectric cannot negotiate a real radio PHY.
        service.stateMachine.onConnectionStateChange(phone.address, BluetoothGatt.GATT_SUCCESS,
            BluetoothProfile.STATE_CONNECTED, isFallback = false)
        service.gattSession.beginInitialServiceDiscoveryIfNeeded(gatt)
        advance(0)
        assertTrue(service.gattSession.systemServicesOnly)
        assertFalse(service.gattSession.keepAliveSubscribedViaCccdForGatt)
        return gatt to recording
    }

    private fun publishControls(recording: RecordingFeatureGatt) {
        val characteristic = keepAliveCharacteristic()
        val keepAlive = checkNotNull(characteristic.service)
        keepAlive.characteristic(BleCentralKeepAliveService.KEEPALIVE_INTERVAL_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE)
        recording.addDiscoverableService(keepAlive)
        recording.allowCharacteristicNotification(characteristic)
    }

    @Test
    @Config(shadows = [RecordingFeatureGatt::class])
    fun normalGattFindsLateKeepAliveWithoutServiceChangedOrInternet() {
        val (gatt, recording) = connectWithOnlyAppleServices()
        publishControls(recording)
        advance(2_000)
        assertTrue(service.gattSession.keepAliveSubscribedViaCccdForGatt)
        assertSame(gatt, connector.activeGatt)
        assertFalse(service.gattSession.systemServicesOnly)
        assertEquals(0, recording.refreshCount)
    }

    @Test
    @Config(shadows = [RecordingFeatureGatt::class])
    fun absentAppParksSameGattThenWakeFindsControlsWithoutAnotherScan() {
        val (gatt, recording) = connectWithOnlyAppleServices()
        advance(60_000)
        assertEquals(BleCentralKeepAliveService.MAX_DISCOVER_RETRIES, service.gattSession.discoverRetryCount)
        assertNull(connector.pendingRetryRunnable)
        assertSame(gatt, connector.activeGatt)
        assertFalse(shadowOf(gatt).isClosed)
        // Cancel the 60 s slow systemOnly poll that keeps retrying absent controls, then verify wake rediscovery.
        service.gattSession.cancelDiscoverRetryOnly()
        publishControls(recording)
        connector.handleScreenOn()
        advance(0)
        assertTrue(service.gattSession.keepAliveSubscribedViaCccdForGatt)
        assertSame(gatt, connector.activeGatt)
        assertNull(connector.activeScanCallback)
    }

    @Test
    @Config(shadows = [RecordingFeatureGatt::class])
    fun missingServiceRetryDoesNotSubscribeAfterBondLoss() {
        val (gatt, recording) = connectWithOnlyAppleServices()
        shadowOf(phone).setBondState(BluetoothDevice.BOND_NONE)
        publishControls(recording)
        advance(60_000)
        connector.handleScreenOn()
        advance(0)
        assertSame(gatt, connector.activeGatt)
        assertFalse(service.gattSession.keepAliveSubscribedViaCccdForGatt)
    }

    private fun keepAliveCharacteristic() = BluetoothGattService(
        BleCentralKeepAliveService.KEEPALIVE_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY
    ).characteristic(
        BleCentralKeepAliveService.KEEPALIVE_CHAR_UUID, BluetoothGattCharacteristic.PROPERTY_NOTIFY,
        BleCentralKeepAliveService.CCCD_UUID
    )

    @Test
    fun exhaustedCccdTransportErrorsReplaceGattInsteadOfStartingReads() {
        val gatt = ShadowBluetoothGatt.newInstance(phone)
        connector.activeGatt = gatt
        val session = service.gattSession
        session.cccdRetryCount = BleCentralKeepAliveService.MAX_CCCD_RETRIES
        session.scheduleCccdWriteRetry(gatt, keepAliveCharacteristic(), 129)
        assertTrue(shadowOf(gatt).isClosed)
        assertFalse(session.keepAliveSubscribedForGatt)
        assertNotNull(connector.pendingRetryRunnable)
        assertEquals(BleDiagnosticReason.GATT_SETUP_FAILED, BleCentralKeepAliveState.snapshot.value.reason)
    }

    @Test
    fun missingCccdCallbackCannotBlockSetupForever() {
        val gatt = ShadowBluetoothGatt.newInstance(phone)
        connector.activeGatt = gatt
        val descriptor = checkNotNull(keepAliveCharacteristic().getDescriptor(BleCentralKeepAliveService.CCCD_UUID))
        service.gattSession.awaitCccdWrite(gatt, descriptor)
        advance(DISCOVERY_TIMEOUT_MS - 1)
        assertSame(gatt, connector.activeGatt)
        advance(1)
        assertTrue(shadowOf(gatt).isClosed)
        assertNotNull(connector.pendingRetryRunnable)
        service.gattSession.onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS)
        advance(0)
        assertFalse(service.gattSession.keepAliveSubscribedForGatt)
    }

    @Test
    fun connectTimeoutClosesGattAndReconnectsAfterStateMachineBackoff() {
        // Begin with one failed scan so the next failure must double the initial backoff.
        service.stateMachine.onScanTimeoutOrFailed()
        connector.connectToDiscoveredDevice(phone, isFallback = false)
        val gatt = checkNotNull(connector.activeGatt)
        advance(CONNECT_TIMEOUT_MS - 1L)
        assertSame(gatt, connector.activeGatt)
        assertNull(connector.pendingRetryRunnable)

        advance(1L)

        assertTrue(shadowOf(gatt).isClosed)
        assertNull(connector.activeGatt)
        assertEquals(BleCentralRoleState.DISCONNECTED, service.stateMachine.state)
        assertEquals(2, service.stateMachine.consecutiveErrors)
        val retry = checkNotNull(connector.pendingRetryRunnable)
        advance(2L * KeepAliveStateMachine.BASE_BACKOFF_MS - 1L)
        assertSame(retry, connector.pendingRetryRunnable)
        assertTrue(scanner.scanCallbacks.isEmpty())
        advance(1L)
        assertNull(connector.pendingRetryRunnable)
        assertEquals(BleCentralRoleState.SCANNING, service.stateMachine.state)
        assertEquals(1, scanner.scanCallbacks.size)
    }

    @Test
    @Config(shadows = [RecordingFeatureGatt::class])
    fun discoveryTimeoutKeepsSubscribedAmsAndTrackThroughRetryScan() {
        val amsService = BluetoothGattService(AmsProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val notifyWrite = BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_WRITE
        amsService.characteristic(AmsProtocol.REMOTE_COMMAND_UUID, notifyWrite, AmsProtocol.CCCD_UUID)
        amsService.characteristic(AmsProtocol.ENTITY_UPDATE_UUID, notifyWrite, AmsProtocol.CCCD_UUID)
        amsService.characteristic(
            AmsProtocol.ENTITY_ATTRIBUTE_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE
        )
        val amsPhone = FeatureGattTestDevice(amsService)
        val keepAliveGatt = ShadowBluetoothGatt.newInstance(amsPhone.device)
        val ams = AmsClient.get(context)
        AmsClient.preferences(context).edit().putBoolean(AmsClient.ENABLED_KEY, true).commit()

        connector.activeGatt = keepAliveGatt
        service.stateMachine.onConnectionStateChange(
            amsPhone.device.address, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED, isFallback = false
        )
        service.gattSession.discoveryInFlightForGatt = true
        service.gattSession.scheduleDiscoveryTimeout(keepAliveGatt)
        service.featureClients.startIfNeeded(keepAliveGatt)
        amsPhone.recording.attributeReadValue = "Existing track".encodeToByteArray()
        amsPhone.finishConnecting()
        advance(400)
        val amsGatt = amsPhone.gatt
        assertEquals(AmsState.SUBSCRIBED, ams.state.value)
        assertEquals("Existing track", ams.trackState.value.title)

        advance(DISCOVERY_TIMEOUT_MS - 400)
        assertTrue(shadowOf(keepAliveGatt).isClosed)
        assertNull(connector.activeGatt)
        assertEquals(BleDiagnosticReason.GATT_SETUP_FAILED, BleCentralKeepAliveState.snapshot.value.reason)
        assertEquals(AmsState.SUBSCRIBED, ams.state.value)

        advance(KeepAliveStateMachine.BASE_BACKOFF_MS)
        assertNotNull(connector.activeScanCallback)
        assertFalse(shadowOf(amsGatt).isClosed)
        assertEquals(AmsState.SUBSCRIBED, ams.state.value)
        assertEquals("Existing track", ams.trackState.value.title)

        connector.handleBluetoothOff()
        assertTrue(shadowOf(amsGatt).isClosed)
        assertEquals(AmsState.IDLE, ams.state.value)
        assertTrue(ams.trackState.value.title.isEmpty())
    }

    @Test
    fun resetClosesGattAndReconnectsWithOneHighPriorityScan() {
        power.setIsInteractive(false)
        connector.connectToDiscoveredDevice(phone, isFallback = true)
        val gatt = checkNotNull(connector.activeGatt)
        service.stateMachine.onConnectionStateChange(
            phone.address, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED, isFallback = true
        )

        connector.onResetNotification(gatt)

        assertTrue(shadowOf(gatt).isClosed)
        assertNull(connector.activeGatt)
        assertEquals(BleCentralRoleState.DISCONNECTED, service.stateMachine.state)
        assertTrue(connector.preferHighPriorityScanOnce)
        val retry = checkNotNull(connector.pendingRetryRunnable)
        advance(RESET_RECONNECT_DELAY_MS - 1L)
        assertSame(retry, connector.pendingRetryRunnable)
        assertTrue(scanner.scanCallbacks.isEmpty())
        advance(1L)

        assertNull(connector.pendingRetryRunnable)
        assertFalse(connector.preferHighPriorityScanOnce)
        assertEquals(BleCentralRoleState.SCANNING, service.stateMachine.state)
        val settings = checkNotNull(scanner.activeScans.single().scanSettings())
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, settings.scanMode)
    }

    private fun assertScanTimeoutScheduled(timeoutMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        connector.connectToCompanion(forceReconnect = false)

        assertEquals(BleCentralRoleState.SCANNING, service.stateMachine.state)
        assertTrue(checkNotNull(connector.activeScanCallback) in scanner.scanCallbacks)
        assertTrue(service.mainHandler.hasCallbacks(checkNotNull(connector.scanTimeoutRunnable)))
        val alarm = alarms.scheduledAlarms.single { it.tag == SCAN_TIMEOUT_TAG }
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.type)
        assertEquals(deadline, alarm.triggerAtMs)
        assertNotNull(connector.scanTimeoutAlarmListener)
        assertSame(connector.scanTimeoutAlarmListener, alarm.onAlarmListener)
    }

    private fun assertScanStopped(timeout: Runnable) {
        assertTrue(scanner.scanCallbacks.isEmpty())
        assertNull(connector.activeScanCallback)
        assertNull(connector.scanTimeoutRunnable)
        assertNull(connector.scanTimeoutAlarmListener)
        assertFalse(service.mainHandler.hasCallbacks(timeout))
        assertTrue(alarms.scheduledAlarms.none { it.tag == SCAN_TIMEOUT_TAG })
    }

    private companion object {
        const val SCAN_TIMEOUT_TAG = "NetBridge:ScanTimeout"
    }
}
