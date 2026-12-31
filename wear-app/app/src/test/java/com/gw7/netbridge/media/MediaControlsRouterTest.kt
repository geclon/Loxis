package com.gw7.netbridge.media

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class MediaControlsRouterTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test
    fun keepsExistingRoutesOnSamsungWatches() {
        fun builtIn(version: Int?, controllerAvailable: Boolean) =
            MediaControlsRouter.shouldUseBuiltInPlayer(" SAMSUNG ", version, controllerAvailable)

        assertFalse(builtIn(80000, true))
        assertFalse(builtIn(null, true))
        assertTrue(builtIn(90000, true))
        assertTrue(builtIn(90100, true))
        assertTrue(builtIn(80000, false))
        assertTrue(builtIn(90000, false))
        assertTrue(builtIn(null, false))
    }

    @Test
    fun otherAndUnidentifiedWatchesAlwaysUseBuiltInPlayer() {
        for (manufacturer in listOf("Google", "Mobvoi", "Samsung-like", null, "", "unknown")) {
            for (version in listOf(80000, 90000, null)) {
                for (controllerAvailable in listOf(true, false)) {
                    assertTrue(MediaControlsRouter.shouldUseBuiltInPlayer(manufacturer, version, controllerAvailable))
                }
            }
        }
    }

    @Test
    fun buildsExpectedIntentForSamsungAndBuiltInPlayer() {
        val watch7 = MediaControlsRouter.buildLaunchIntent(app, "samsung", oneUiVersion = 80000, hasSamsungMediaController = true)
        assertEquals(MediaControlsRouter.ACTION_MEDIA_CONTROLS, watch7.action)
        assertEquals(MediaControlsRouter.SAMSUNG_MEDIA_CONTROLLER_PACKAGE, watch7.`package`)
        assertNull(watch7.component)

        val unknownOneUiWithSamsung =
            MediaControlsRouter.buildLaunchIntent(app, "samsung", oneUiVersion = null, hasSamsungMediaController = true)
        assertEquals(MediaControlsRouter.ACTION_MEDIA_CONTROLS, unknownOneUiWithSamsung.action)
        assertEquals(MediaControlsRouter.SAMSUNG_MEDIA_CONTROLLER_PACKAGE, unknownOneUiWithSamsung.`package`)

        val ultra2 = MediaControlsRouter.buildLaunchIntent(app, "samsung", oneUiVersion = 90000, hasSamsungMediaController = true)
        assertEquals(LoxisMediaPlayerActivity::class.java.name, ultra2.component?.className)
        assertTrue(ultra2.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(ultra2.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)

        val pixelWatch = MediaControlsRouter.buildLaunchIntent(app, "Google", oneUiVersion = 80000, hasSamsungMediaController = true)
        assertEquals(LoxisMediaPlayerActivity::class.java.name, pixelWatch.component?.className)
    }

    @Test
    fun detectsSamsungMediaControllerInPackageManager() {
        assertFalse(MediaControlsRouter.isSamsungMediaControllerAvailable(app))

        val component = ComponentName(
            MediaControlsRouter.SAMSUNG_MEDIA_CONTROLLER_PACKAGE,
            "${MediaControlsRouter.SAMSUNG_MEDIA_CONTROLLER_PACKAGE}.view.launcher.LauncherActivity"
        )
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(component)
        pm.addIntentFilterForActivity(component, IntentFilter(MediaControlsRouter.ACTION_MEDIA_CONTROLS))
        assertFalse(MediaControlsRouter.isSamsungMediaControllerAvailable(app))

        pm.clearIntentFilterForActivity(component)
        val filter = IntentFilter(MediaControlsRouter.ACTION_MEDIA_CONTROLS).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        pm.addIntentFilterForActivity(component, filter)

        assertTrue(MediaControlsRouter.isSamsungMediaControllerAvailable(app))
        val launch = MediaControlsRouter.buildLaunchIntent(app, manufacturer = "Samsung", oneUiVersion = 80000)
        assertEquals(MediaControlsRouter.ACTION_MEDIA_CONTROLS, launch.action)
        assertEquals(MediaControlsRouter.SAMSUNG_MEDIA_CONTROLLER_PACKAGE, launch.`package`)
        assertNull(launch.component)
    }
}
