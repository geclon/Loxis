package com.gw7.netbridge

import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_CHAR_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_INTERVAL_CHAR_UUID

internal fun BleCentralKeepAliveService.createIntervalProber() = KeepAliveIntervalProber(
    mainHandler = mainHandler,
    isDestroyed = { destroyed },
    getActiveGatt = { bleConnector.activeGatt },
    isAdaptiveActive = { powerLink.powerGovernor.isAdaptiveActive },
    getVerifiedInterval = { powerLink.verifiedIntervalForGatt },
    getLinkConnectedAtElapsedMs = { bleConnector.linkConnectedAtElapsedMs },
    canStartProbeRead = gattSession::canStartProbeRead,
    getKeepAliveChar = { gattSession.findValidKeepAliveService(it)?.getCharacteristic(KEEPALIVE_CHAR_UUID) },
    getIntervalChar = { gattSession.findValidKeepAliveService(it)?.getCharacteristic(KEEPALIVE_INTERVAL_CHAR_UUID) },
    awaitKeepAliveRead = gattSession::awaitKeepAliveRead,
    abandonKeepAliveRead = gattSession::abandonLegacyRead,
    onIntervalClassified = powerLink::queueOrWriteKeepAliveInterval,
    onInitialReadRetryExhausted = gattSession::onInitialReadRetryExhausted,
    resumeSetupRead = {
        val pending = gattSession.pendingKeepAliveSetupRead != null
        if (pending) gattSession.resumePendingKeepAliveSetupRead(it)
        pending
    },
    onSetupSucceeded = stateMachine::onGattSetupSucceeded,
    flushIntervalWrite = powerLink::flushPendingKeepAliveIntervalWrite
)

internal fun BleCentralKeepAliveService.createPowerTimers() = LinkPowerTimerScheduler(
    context = this,
    handler = mainHandler,
    isInteractive = ::isInteractive,
    isDestroyed = { destroyed },
    onAlarmStarted = ::acquirePowerTransitionWakeLock,
    onAlarmFinished = ::releasePowerTransitionWakeLockIfIdle
)

internal fun BleCentralKeepAliveService.createMediaRoute() = MediaRouteGattBridge(
    mainHandler = mainHandler,
    isDestroyed = { destroyed },
    getActiveGatt = { bleConnector.activeGatt },
    getNegotiatedMtu = { gattSession.negotiatedMtuForGatt },
    canStartGattOp = gattSession::canStartMediaRouteGattOp,
    onOpFinishedOrCleared = {
        bleConnector.activeGatt?.let {
            gattSession.resumePendingKeepAliveSetupRead(it)
            powerLink.flushPendingKeepAliveIntervalWrite(it)
        }
    },
    resumeDeferredProbe = intervalProber::resumeDeferredProbe
)

internal fun BleCentralKeepAliveService.createFeatureClients() = KeepAliveFeatureClientsBridge(
    context = this,
    mainHandler = mainHandler,
    isDestroyed = { destroyed },
    getActiveGatt = { bleConnector.activeGatt },
    getConnectedDevice = ::getConnectedDevice,
    getLinkConnectedAtElapsedMs = { bleConnector.linkConnectedAtElapsedMs },
    isInteractive = ::isInteractive,
    isDeepIdle = ::isDeepIdle,
    isDiscoveryPending = gattSession::isSetupBusyForFeatureClientsFallback,
    canWriteOnGatt = gattSession::canWriteFeatureChannel,
    operationFinished = gattSession::resumeDeferredDiscoveryOrSetup,
    onGattStalled = { gatt ->
        if (!destroyed && bleConnector.activeGatt === gatt) {
            android.util.Log.w("FeatureChannel", "Feature GATT callback timed out; reconnecting KeepAlive")
            bleConnector.reconnectAfterGattSetupFailure("Feature GATT callback timed out")
        }
    },
    onPhoneBatteryRefresh = {
        mainHandler.post {
            if (!destroyed) gattSession.phoneBattery.requestRefresh()
        }
    }
)

internal fun BleCentralKeepAliveService.createHfpCalls(
    takePendingWatchDial: () -> BleCentralKeepAliveService.Companion.WatchDialClick?
) = HfpCallCoordinator(
    context = this,
    mainHandler = mainHandler,
    powerTimers = powerTimers,
    classicCoexistence = classicCoexistence,
    isDestroyed = { destroyed },
    isInteractive = ::isInteractive,
    isDeepIdle = ::isDeepIdle,
    getActiveGatt = { bleConnector.activeGatt },
    getActiveTargetSource = { bleConnector.activeTargetSource },
    getActiveTargetMac = { bleConnector.activeTargetMac },
    areFeatureClientsStarted = { featureClients.isStartedForGatt },
    launchInContactsScope = featureClients::launchInContactsScope,
    takePendingWatchDial = takePendingWatchDial
)
