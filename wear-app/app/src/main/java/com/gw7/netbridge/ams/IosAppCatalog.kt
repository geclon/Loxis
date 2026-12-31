package com.gw7.netbridge.ams

import android.content.Context
import android.net.Uri
import androidx.annotation.DrawableRes
import com.gw7.netbridge.R
import java.util.Locale

data class IosAppBranding(val packageName: String, val displayLabel: String, val iconResId: Int, val iosBundleId: String = "")

object IosAppCatalog {
    private val fallback = IosAppBranding("com.apple.media", "iPhone Media", R.drawable.ic_media_default)
    private val brands = listOf(
        IosAppBranding("com.apple.android.music", "Apple Music", R.drawable.ic_media_music, iosBundleId = "com.apple.Music"),
        IosAppBranding("com.spotify.music", "Spotify", R.drawable.ic_media_music, iosBundleId = "com.spotify.client"),
        IosAppBranding("com.google.android.youtube", "YouTube", R.drawable.ic_media_video, iosBundleId = "com.google.ios.youtube"),
        IosAppBranding("com.google.android.apps.youtube.music", "YouTube Music", R.drawable.ic_media_music, iosBundleId = "com.google.ios.youtubemusic"),
        IosAppBranding("com.apple.podcasts", "Podcasts", R.drawable.ic_media_podcast, iosBundleId = "com.apple.podcasts"),
        IosAppBranding("org.telegram.messenger", "Telegram", R.drawable.ic_media_chat, iosBundleId = "ph.telegra.Telegraph"),
        IosAppBranding("com.zhiliaoapp.musically", "TikTok", R.drawable.ic_media_video, iosBundleId = "com.zhiliaoapp.musically"),
        IosAppBranding("com.apple.mobilesafari", "Safari", R.drawable.ic_media_web, iosBundleId = "com.apple.mobilesafari")
    )
    val knownMediaBundleIds: List<String> by lazy { brands.map { it.iosBundleId }.filter { it.isNotBlank() } }

    private val names = brands.associateBy { it.displayLabel.lowercase(Locale.ROOT) } + mapOf(
        "music" to brands[0],
        "музика" to brands[0],
        "музыка" to brands[0],
        "yt music" to brands[3],
        "apple podcasts" to brands[4],
        "подкасти" to brands[4],
        "подкасты" to brands[4],
        "телеграм" to brands[5],
        "tik tok" to brands[6]
    )

    fun resolve(playerName: String): IosAppBranding {
        val label = playerName.trim().replace(Regex("[\\p{Cntrl}\\uFFFD]"), "").trim().take(80)
        val normalized = label.replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
        return names[normalized] ?: fallback.copy(displayLabel = label.ifBlank { fallback.displayLabel })
    }

    fun resourceUri(context: Context, @DrawableRes resId: Int): Uri =
        Uri.parse("android.resource://${context.packageName}/$resId")
}
