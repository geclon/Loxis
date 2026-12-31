package com.gw7.netbridge

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TAG
import android.os.Build
import android.os.PowerManager
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_AG_CALL_CHANGED
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_AUDIO_STATE
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_CALL_CHANGED
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_PROFILE_STATE

internal class KeepAliveReceiverRegistration {
    private var receiverRegistered = false
    private var screenReceiverRegistered = false

    fun register(service: BleCentralKeepAliveService) = with(service) {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(ACTION_HFP_PROFILE_STATE)
            addAction(ACTION_HFP_CALL_CHANGED)
            addAction(ACTION_HFP_AG_CALL_CHANGED)
            addAction(ACTION_HFP_AUDIO_STATE)
        }
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(SysProxyBootReceiver.ACTION_QUICKBOOT_POWEROFF)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Bluetooth broadcasts may originate from the privileged Bluetooth process.
            registerReceiver(btStateReceiver, filter, Context.RECEIVER_EXPORTED)
            registerReceiver(screenPowerReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(btStateReceiver, filter)
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenPowerReceiver, screenFilter)
        }
        receiverRegistered = true
        screenReceiverRegistered = true
    }

    fun unregister(service: BleCentralKeepAliveService) = with(service) {
        if (receiverRegistered) {
            receiverRegistered = false
            try {
                unregisterReceiver(btStateReceiver)
            } catch (_: IllegalArgumentException) {
            }
        }
        if (screenReceiverRegistered) {
            screenReceiverRegistered = false
            try {
                unregisterReceiver(screenPowerReceiver)
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}

internal fun BleCentralKeepAliveService.handleScreenPowerBroadcast(context: Context, action: String) {
    when (action) {
        Intent.ACTION_SHUTDOWN, SysProxyBootReceiver.ACTION_QUICKBOOT_POWEROFF -> {
            hfpCalls.stopAndClearSetupSkipped(context)
        }
        Intent.ACTION_SCREEN_OFF -> {
            val deepIdle = isDeepIdle()
            powerLink.powerGovernor.onPowerState(false, deepIdle)
            hfpCalls.onPowerState(isInteractive = false, isDeepIdle = deepIdle)
            gattSession.phoneBattery.onScreenOff()
            bleConnector.handleScreenOffDuringScan()
        }
        PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
            val interactive = isInteractive()
            val deepIdle = isDeepIdle()
            powerLink.powerGovernor.onPowerState(interactive, deepIdle)
            if (interactive && !deepIdle) hfpCalls.onScreenOn(isDeepIdle = false)
            else hfpCalls.onPowerState(interactive, deepIdle)
            hfpCalls.refreshSettings()
            if (interactive && !deepIdle) {
                bleConnector.handleScreenOn()
            } else {
                bleConnector.handleDeviceIdleDuringScan()
            }
        }
        Intent.ACTION_SCREEN_ON -> {
            flushPendingNotification()
            Log.d(
                TAG,
                "ACTION_SCREEN_ON (gear=${powerLink.powerGovernor.gear}, adaptive=${powerLink.powerGovernor.isAdaptiveActive})"
            )
            powerLink.powerGovernor.notifyActivity(LinkPowerReason.SCREEN_ON)
            hfpCalls.onScreenOn(isDeepIdle())
            hfpCalls.refreshSettings()
            hfpCalls.refreshSystemCallHistoryOnWake()
            gattSession.phoneBattery.requestRefresh()
            bleConnector.handleScreenOn()
        }
        Intent.ACTION_USER_PRESENT -> {
            bleConnector.handleScreenOn()
        }
    }
}
