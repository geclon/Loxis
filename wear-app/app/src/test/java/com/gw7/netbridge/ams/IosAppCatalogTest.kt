package com.gw7.netbridge.ams

import com.gw7.netbridge.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class IosAppCatalogTest {
    @Test
    fun resolvesKnownNamesAndAliasesToCanonicalBranding() {
        val cases = mapOf(
            " Music " to IosAppBranding("com.apple.android.music", "Apple Music", R.drawable.ic_media_music, iosBundleId = "com.apple.Music"),
            "SPOTIFY" to IosAppBranding("com.spotify.music", "Spotify", R.drawable.ic_media_music, iosBundleId = "com.spotify.client"),
            "YouTube" to IosAppBranding("com.google.android.youtube", "YouTube", R.drawable.ic_media_video, iosBundleId = "com.google.ios.youtube"),
            "YouTube  Music" to IosAppBranding("com.google.android.apps.youtube.music", "YouTube Music", R.drawable.ic_media_music, iosBundleId = "com.google.ios.youtubemusic"),
            "Podcasts" to IosAppBranding("com.apple.podcasts", "Podcasts", R.drawable.ic_media_podcast, iosBundleId = "com.apple.podcasts"),
            "Telegram" to IosAppBranding("org.telegram.messenger", "Telegram", R.drawable.ic_media_chat, iosBundleId = "ph.telegra.Telegraph"),
            "TikTok" to IosAppBranding("com.zhiliaoapp.musically", "TikTok", R.drawable.ic_media_video, iosBundleId = "com.zhiliaoapp.musically"),
            "Safari" to IosAppBranding("com.apple.mobilesafari", "Safari", R.drawable.ic_media_web, iosBundleId = "com.apple.mobilesafari")
        )
        cases.forEach { (name, expected) -> assertEquals(expected, IosAppCatalog.resolve(name)) }
        assertEquals(cases[" Music "], IosAppCatalog.resolve("Apple Music"))
        assertEquals(cases[" Music "], IosAppCatalog.resolve("Музика"))
        assertEquals(cases[" Music "], IosAppCatalog.resolve("Музыка"))
        assertEquals(cases["YouTube  Music"], IosAppCatalog.resolve("YT Music"))
        assertEquals(cases["Podcasts"], IosAppCatalog.resolve("Подкасти"))
    }

    @Test
    fun usesFallbackIdentityAndPreservesUnknownLabel() {
        val fallback = IosAppBranding("com.apple.media", "iPhone Media", R.drawable.ic_media_default)
        assertEquals(fallback, IosAppCatalog.resolve(" "))
        assertEquals(fallback.copy(displayLabel = "Overcast"), IosAppCatalog.resolve(" Overcast "))
        val app = RuntimeEnvironment.getApplication()
        val uri = IosAppCatalog.resourceUri(app, fallback.iconResId)
        assertEquals("android.resource", uri.scheme)
        assertEquals(app.packageName, uri.authority)
        assertEquals(fallback.iconResId.toString(), uri.lastPathSegment)
    }
}

