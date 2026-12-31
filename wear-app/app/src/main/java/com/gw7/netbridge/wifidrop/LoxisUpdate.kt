package com.gw7.netbridge.wifidrop

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import androidx.core.content.FileProvider
import com.gw7.netbridge.R
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal object LoxisUpdate {
    enum class Result { INVALID, UNAVAILABLE, PENDING }

    private const val CHANNEL = "loxis_update"
    private const val NOTIFICATION_ID = 4218
    const val APK_TYPE = "application/vnd.android.package-archive"
    private const val CONFIRMATION_TIMEOUT_MS = 15 * 60_000L

    internal fun accepts(
        installedName: String, installedVersion: Long, installedKeys: Set<Signature>,
        candidateName: String, candidateVersion: Long, candidateKeys: Set<Signature>
    ) = candidateName == installedName && candidateVersion >= installedVersion &&
        installedKeys.isNotEmpty() && installedKeys == candidateKeys

    // The installer reads a private snapshot, never a mutable download or a URI supplied by the phone.
    @Synchronized
    fun <T> withSnapshot(context: Context, source: InputStream, action: (File, PackageInfo) -> T): T {
        val directory = File(context.cacheDir, "loxis-update")
        if (!directory.isDirectory && !directory.mkdirs()) throw DriveFailure(503, "installer_unavailable")
        val staged = File.createTempFile("candidate-", ".apk", directory)
        try {
            staged.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var size = 0L
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    size += count
                    if (size > MAX_FILE_SIZE || Thread.currentThread().isInterrupted) throw DriveFailure(400, "invalid_apk")
                    output.write(buffer, 0, count)
                }
            }
            val candidate = context.packageManager.getPackageArchiveInfo(staged.path,
                PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_PERMISSIONS)
                ?: throw DriveFailure(400, "invalid_apk")
            return action(staged, candidate)
        } finally {
            staged.delete()
        }
    }

    fun request(context: Context, source: InputStream): Result = try {
        withSnapshot(context, source) { staged, candidate ->
            if (candidate.packageName != context.packageName) Result.INVALID
            else install(context, staged, candidate, selfUpdate = true)
        }
    } catch (failure: DriveFailure) {
        if (failure.message == "invalid_apk") Result.INVALID else Result.UNAVAILABLE
    }

    @Suppress("DEPRECATION")
    fun install(context: Context, staged: File, candidate: PackageInfo,
                selfUpdate: Boolean = false, local: Boolean = false): Result {
        val manager = context.packageManager
        if (candidate.packageName == context.packageName || selfUpdate) {
            val installed = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            if (!accepts(
                    installed.packageName, installed.longVersionCode, installed.signingInfo?.apkContentsSigners?.toSet().orEmpty(),
                    candidate.packageName, candidate.longVersionCode, candidate.signingInfo?.apkContentsSigners?.toSet().orEmpty()
                )
            ) return Result.INVALID
        }
        val directory = checkNotNull(staged.parentFile)
        val snapshot = File(directory, WifiDropCrypto.sha256Hex(staged) + ".apk")
        val uri = FileProvider.getUriForFile(context, context.packageName + ".wifidrop.fileprovider", snapshot)
        val intent = listOf(Intent.ACTION_INSTALL_PACKAGE, Intent.ACTION_VIEW).firstNotNullOfOrNull { action ->
            systemHandler(context, Intent(action).setDataAndType(uri, APK_TYPE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        } ?: return Result.UNAVAILABLE
        Files.move(staged.toPath(), snapshot.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        val expiredBefore = System.currentTimeMillis() - 2 * CONFIRMATION_TIMEOUT_MS
        directory.listFiles()?.filter { it != snapshot && it.extension == "apk" && it.lastModified() < expiredBefore }
            ?.forEach { it.delete() }
        if (local) {
            context.startActivity(intent)
            return Result.PENDING
        }
        val title = (if (selfUpdate) "Loxis" else candidate.packageName) + " " +
            (candidate.versionName ?: candidate.longVersionCode.toString())
        return confirm(context, intent, title, if (selfUpdate) R.string.drive_update_confirm else R.string.drive_install_confirm)
    }

    fun systemHandler(context: Context, intent: Intent): Intent? =
        context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY)
            ?.activityInfo?.let { intent.setClassName(it.packageName, it.name) }

    fun confirm(context: Context, intent: Intent, title: String, message: Int): Result {
        val notifications = context.getSystemService(NotificationManager::class.java) ?: return Result.UNAVAILABLE
        if (!notifications.areNotificationsEnabled()) return Result.UNAVAILABLE
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "L Drive", NotificationManager.IMPORTANCE_HIGH)
        )
        if (notifications.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
            return Result.UNAVAILABLE
        }
        val confirmation = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val notice = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(context.getString(message))
            .setContentIntent(confirmation)
            .setAutoCancel(true)
            .setLocalOnly(true)
            .setTimeoutAfter(CONFIRMATION_TIMEOUT_MS)
            .build()
        notifications.notify(NOTIFICATION_ID, notice)
        return Result.PENDING
    }
}
