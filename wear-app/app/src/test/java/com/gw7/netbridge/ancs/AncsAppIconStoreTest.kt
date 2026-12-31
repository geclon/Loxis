package com.gw7.netbridge.ancs

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class AncsAppIconStoreTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test fun builtinsAreAvailableSynchronouslyAndNeverScheduleDownloads() {
        val store = AncsAppIconStore(context, { _, _ -> error("Unexpected download") },
            Executor { error("Unexpected background task") })
        val ids = listOf("Preferences", "MobileSMS", "mobilephone", "facetime", "mobiletimer",
            "mobilemail", "mobilecal", "reminders", "Health", "Passbook", "Home", "weather",
            "mobileslideshow", "findmy", "AppStore", "mobilenotes", "shortcuts")
        for (suffix in ids) {
            val appId = "com.apple.$suffix"
            var delivered: Bitmap? = null
            store.fetchIconAsync(appId) { delivered = it }
            val icon = checkNotNull(store.getCachedIcon(appId))
            assertEquals(96, icon.width)
            assertEquals(96, icon.height)
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(icon, delivered)
            assertSame(icon, store.getCachedIcon(appId))
        }
        assertNotNull(AncsAppIconStore(context).getCachedIcon("COM.APPLE.PREFERENCES"))
        assertNull(createBuiltinIosAppIcon("com.apple.unknown"))
    }

    @Test fun lookupTriesDefaultThenDistinctRegionalStorefronts() {
        val base = "https://itunes.apple.com/lookup?bundleId=com.example"
        assertEquals(listOf(base, "$base&country=de"),
            lookupUrls("com.example", "DE").map { it.toString() })
        for (country in listOf("US", "")) {
            assertTrue(lookupCountries(country).isEmpty())
        }
    }

    @Test fun safariNeverSchedulesAppStoreLookups() {
        val store = AncsAppIconStore(context, { _, _ -> error("Unexpected download") },
            Executor { error("Unexpected background task") })
        store.fetchIconAsync("com.apple.mobilesafari") { error("Unexpected icon") }
        store.fetchIconAsync("COM.APPLE.MOBILESAFARI") { error("Unexpected icon") }
        store.warmDiskCacheAsync(listOf("", "com.apple.mobilesafari", "com.apple.mobilemail"))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun warmsDiskIconsForSynchronousMainThreadAccess() {
        val appId = "com.example.diskcached"
        val image = ByteArrayOutputStream().use { output ->
            Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply {
                eraseColor(android.graphics.Color.BLUE)
            }.compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }
        val writer = AncsAppIconStore(context, { url, _ ->
            if (url.host == "itunes.apple.com") {
                """{"results":[{"artworkUrl100":"https://example.com/icon.png"}]}""".encodeToByteArray()
            } else image
        }, Executor { it.run() })
        writer.fetchIconAsync(appId) {}
        assertNotNull(writer.getCachedIcon(appId))

        val tasks = ArrayDeque<Runnable>()
        val reader = AncsAppIconStore(context, { _, _ -> error("Unexpected download") },
            Executor { tasks.addLast(it) })
        assertNull(reader.getCachedIcon(appId))
        reader.warmDiskCacheAsync(listOf(appId, appId))
        val warm = FutureTask(tasks.removeFirst(), Unit)
        Thread(warm).apply { isDaemon = true }.start()
        warm.get(5, TimeUnit.SECONDS)

        val cached = checkNotNull(reader.getCachedIcon(appId))
        assertEquals(96, cached.width)
        assertSame(cached, reader.getCachedIcon(appId))
        reader.warmDiskCacheAsync(listOf(appId))
        assertTrue(tasks.isEmpty())
    }

    @Test fun mediaRetryBypassesOnlyTransientBackoff() {
        var requests = 0
        var offline = true
        val store = AncsAppIconStore(context, { _, _ ->
            requests++
            if (offline) throw IOException("Offline")
            """{"results":[]}""".encodeToByteArray()
        }, Executor { it.run() })
        val appId = "unknown.media.app"
        store.fetchIconAsync(appId) { error("Unexpected icon") }
        assertEquals(1, requests)
        offline = false
        store.fetchIconAsync(appId, retryTransientFailure = true) { _, _ -> }
        val requestsAfterRetry = 1 + lookupUrls(appId).size
        assertEquals(requestsAfterRetry, requests)
        store.fetchIconAsync(appId, retryTransientFailure = true) { _, _ -> }
        assertEquals(requestsAfterRetry, requests)
    }

    @Test fun transientErrorsRetryAfterFiveMinutesAndConfirmedMissesAfterSixHours() {
        val requests = mutableListOf<String>()
        var offline = true
        val store = AncsAppIconStore(context, { url, _ ->
            requests.add(url.toString())
            if (offline) throw IOException("Offline")
            """{"results":[]}""".encodeToByteArray()
        }, Executor { it.run() })
        val appId = "unknown.app"
        fun fetch() = store.fetchIconAsync(appId) { error("Unexpected icon") }
        fetch()
        assertEquals(1, requests.size)
        offline = false
        ShadowSystemClock.advanceBy(Duration.ofMillis(299_999))
        fetch()
        assertEquals(1, requests.size)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        fetch()
        val urls = lookupUrls(appId).map { it.toString() }
        assertEquals(urls, requests.drop(1))
        requests.clear()
        ShadowSystemClock.advanceBy(Duration.ofMillis(21_599_999))
        fetch()
        assertTrue(requests.isEmpty())
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        fetch()
        assertEquals(urls, requests)
    }
}
