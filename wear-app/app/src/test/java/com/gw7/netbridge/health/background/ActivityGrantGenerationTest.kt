package com.gw7.netbridge.health.background

import org.junit.Assert.*
import org.junit.Test

class ActivityGrantGenerationTest {
    @Test fun observedDeniedAndRestoredGrantChangesGenerationWithoutProviderCallback() {
        val g=ActivityGrantGeneration(100)
        val old=g.observe(true,200)!!
        assertEquals(100L,old.sinceElapsed)
        assertNull(g.observe(false,300))
        val restored=g.observe(true,400)!!
        assertNotEquals(old.token,restored.token)
        assertEquals(400L,restored.sinceElapsed)
        assertEquals(restored,g.observe(true,500))
    }

    @Test fun appOpsNotificationRetiresGrantEvenIfRuntimePermissionAlreadyRestored() {
        val g=ActivityGrantGeneration(100)
        val old=g.observe(true,200)!!
        g.changed(300)
        val current=g.observe(true,400)!!
        assertNotEquals(old.token,current.token)
        assertEquals(300L,current.sinceElapsed)
    }

    @Test fun publicMappingFallbackStillRequiresRuntimeGrantAndMappedUnknownModeIsDenied() {
        assertTrue(activityGrantAllowed(true,null,null))
        assertFalse(activityGrantAllowed(false,null,null))
        assertFalse(activityGrantAllowed(true,"mapped",null))
        assertTrue(activityGrantAllowed(true,"mapped",android.app.AppOpsManager.MODE_ALLOWED))
        assertTrue(activityGrantAllowed(true,"mapped",android.app.AppOpsManager.MODE_DEFAULT))
        assertFalse(activityGrantAllowed(true,"mapped",android.app.AppOpsManager.MODE_IGNORED))
        assertFalse(activityGrantAllowed(true,"mapped",android.app.AppOpsManager.MODE_ERRORED))
        assertFalse(activityGrantAllowed(false,"mapped",android.app.AppOpsManager.MODE_ALLOWED))
    }
}
