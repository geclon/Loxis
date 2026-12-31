package com.gw7.netbridge.health.activity

import org.junit.Assert.*
import org.junit.Test

class WorkoutAuthorizationTest {
    @Test fun noOpAndUnrelatedPreferenceChangesKeepAuthorization() {
        val epoch = WorkoutAuthorization()
        epoch.settingsCommitted(false,true)
        val token = epoch.changes.value
        // The fields of unrelated preferences do not enter the master generation.
        repeat(3) { epoch.settingsCommitted(true,true) }
        assertTrue(epoch.valid(token))
        epoch.settingsCommitted(true,false)
        assertFalse(epoch.valid(token))
        epoch.settingsCommitted(false,true)
        assertFalse(epoch.valid(token))
        val newToken = epoch.changes.value
        epoch.retire() // explicit data wipe
        assertFalse(epoch.valid(newToken))
    }

    @Test fun foregroundPermissionFenceNeverRequiresOrAddsBackgroundGrant() {
        val foreground = "body"
        val activity = "activity"
        val granted = mutableSetOf(foreground,activity)
        val fence = WorkoutPermissionFence(setOf(foreground,activity,"location")) { it in granted }
        assertTrue(fence.valid { it in granted })
        assertTrue(fence.allows(foreground) { it in granted })
        granted.add("location")
        assertFalse(fence.allows("location") { it in granted })
        granted.remove(foreground)
        assertFalse(fence.valid { it in granted })
    }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[34])
class WorkoutAuthorizationIntegrationTest {
    @Test fun realHealthConfigureDoesNotRetireWorkoutOnNightPreferencesOrNoOp() = kotlinx.coroutines.runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val background = com.gw7.netbridge.health.background.HealthBackground
        val enabled = com.gw7.netbridge.health.background.HealthSettings(enabled=true,
            heartRateMode=com.gw7.netbridge.health.background.HeartRateMode.MANUAL_ONLY)
        try {
            background.configure(context,enabled)
            val token = background.workoutAuthorization.changes.value
            background.configure(context,enabled)
            assertTrue(background.workoutAuthorization.valid(token))
            background.configure(context,enabled.copy(sleepSpo2=false,sleepSkinTemp=false))
            assertTrue(background.workoutAuthorization.valid(token))
            background.configure(context,com.gw7.netbridge.health.background.HealthSettings())
            assertFalse(background.workoutAuthorization.valid(token))
            background.configure(context,enabled)
            assertFalse(background.workoutAuthorization.valid(token))
        } finally { background.configure(context,com.gw7.netbridge.health.background.HealthSettings()) }
        Unit
    }
}
