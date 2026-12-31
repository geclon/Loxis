package com.gw7.netbridge.media

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

internal object MediaControlsRouter {
    const val ONE_UI_9_VERSION = 90000
    const val ACTION_MEDIA_CONTROLS = "com.google.android.wearable.action.MEDIA_CONTROLS"
    const val SAMSUNG_MEDIA_CONTROLLER_PACKAGE = "com.samsung.android.mediacontroller"

    fun shouldUseBuiltInPlayer(
        manufacturer: String?,
        oneUiVersion: Int?,
        hasSamsungMediaController: Boolean
    ): Boolean = !manufacturer?.trim().equals("samsung", ignoreCase = true) ||
        !hasSamsungMediaController ||
        (oneUiVersion != null && oneUiVersion >= ONE_UI_9_VERSION)

    @SuppressLint("PrivateApi")
    fun readOneUiVersion(): Int? = runCatching {
        val systemProperties = Class.forName("android.os.SystemProperties")
        val get = systemProperties.getMethod("get", String::class.java, String::class.java)
        val raw = get.invoke(null, "ro.build.version.oneui", "") as? String
        raw?.trim()?.toIntOrNull()?.takeIf { it > 0 }
    }.getOrNull()

    fun isSamsungMediaControllerAvailable(context: Context): Boolean = runCatching {
        val intent = Intent(ACTION_MEDIA_CONTROLS).setPackage(SAMSUNG_MEDIA_CONTROLLER_PACKAGE)
        context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
    }.getOrDefault(false)

    fun buildLaunchIntent(
        context: Context,
        manufacturer: String? = Build.MANUFACTURER,
        oneUiVersion: Int? = readOneUiVersion(),
        hasSamsungMediaController: Boolean = isSamsungMediaControllerAvailable(context)
    ): Intent = if (shouldUseBuiltInPlayer(manufacturer, oneUiVersion, hasSamsungMediaController)) {
        Intent(context, LoxisMediaPlayerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    } else {
        Intent(ACTION_MEDIA_CONTROLS).setPackage(SAMSUNG_MEDIA_CONTROLLER_PACKAGE)
    }
}
