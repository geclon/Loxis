package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.SensorValue
import org.junit.Assert.*
import org.junit.Test

class HealthModesTest {
    @Test fun modesRespectMasterAndNeverPlanTwoDaytimeStreams() {
        val defaults = HealthSettings()
        assertFalse(defaults.background)
        assertFalse(defaults.rawPpg || defaults.highAlert || defaults.lowAlert)
        assertTrue(defaults.sleepSpo2 && defaults.sleepSkinTemp)
        assertEquals(HeartRateMode.EVERY_10_MIN_STILL, defaults.heartRateMode)
        assertEquals(StressMode.MANUAL_ONLY, defaults.stressMode)
        assertTrue(defaults.copy(enabled=true).checkStill)
        val manual = defaults.copy(enabled=true,heartRateMode=HeartRateMode.MANUAL_ONLY)
        assertFalse(manual.background)
        val stress = manual.copy(stressMode=StressMode.CONTINUOUS)
        assertTrue(stress.checkStill)
        val shared = stress.copy(heartRateMode=HeartRateMode.CONTINUOUS)
        assertTrue(shared.continuous)
        assertFalse(shared.checkStill)
    }
    @Test fun samsungPresetIsOnlyAppliedAfterExplicitEnable() {
        val off = HealthSettings()
        assertFalse(off.enabled || off.overnight || off.passive)
        val preset = HealthSettings.samsungDefaults()
        assertTrue(preset.enabled && preset.passive && preset.overnight)
        assertNull(preset.scheduleStartHour); assertNull(preset.scheduleEndHour)
        assertTrue(preset.sleepSpo2 && preset.sleepSkinTemp)
        assertFalse(preset.highAlert || preset.lowAlert || preset.rawPpg)
        assertEquals(120, preset.highBpm); assertEquals(40, preset.lowBpm)
        assertEquals(HeartRateMode.EVERY_10_MIN_STILL, preset.heartRateMode)
        assertEquals(StressMode.MANUAL_ONLY, preset.stressMode)
    }

    @Test fun batteryBoundary() {
        assertTrue(powerPaused(true,90))
        assertTrue(powerPaused(false,15))
        assertTrue(powerPaused(false,0))
        assertFalse(powerPaused(false,16))
        assertFalse(powerPaused(false,Int.MIN_VALUE))
    }
    @Test fun restRequiresEvidenceAndTenMinutesBeforeAlert() {
        val motion = WristMotion()
        assertFalse(motion.still())
        repeat(12) { motion.add(listOf(0f,0f,9.81f).map { SensorValue(floatValue=it) }) }
        assertTrue(motion.still())
        motion.add(listOf(9.81f,0f,0f).map { SensorValue(floatValue=it) })
        assertFalse(motion.still())
        val alerts = RestAlert(HealthSettings(enabled=true,heartRateMode=HeartRateMode.CONTINUOUS,highAlert=true))
        for (time in 0L until 600_000L step 2500) alerts.motion(time,true)
        assertFalse(alerts.check(599_999,130))
        alerts.motion(600_000,true)
        assertFalse(alerts.check(600_000,35))
        assertTrue(alerts.check(600_000,130))
        assertFalse(alerts.check(601_000,130))
        alerts.motion(602_500,false)
        assertFalse(alerts.check(603_000,130))
    }
}
