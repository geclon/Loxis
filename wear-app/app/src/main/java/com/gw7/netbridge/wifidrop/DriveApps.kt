package com.gw7.netbridge.wifidrop

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.util.Base64
import com.gw7.netbridge.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

@Suppress("DEPRECATION")
internal object DriveApps {
    fun list(context: Context, offset: Int = 0, limit: Int = 16): JSONObject {
        if (offset < 0 || limit !in 1..16) throw DriveFailure(400, "invalid_page")
        val packages = context.packageManager.getInstalledPackages(0).sortedBy { it.packageName }
        val items = JSONArray()
        var bytes = 0
        for (pkg in packages.drop(offset).take(limit)) {
            val full = context.packageManager.getPackageInfo(pkg.packageName, PackageManager.GET_PERMISSIONS)
            val entry = describe(context, full)
            val length = entry.toString().toByteArray().size
            // Leave room for the BLE JSON envelope and base64 transport.
            if (bytes + length > 300_000) {
                if (items.length() == 0) throw DriveFailure(413, "app_info_too_large")
                break
            }
            items.put(entry)
            bytes += length
        }
        return JSONObject().put("apps", items).put("hasMore", offset + items.length() < packages.size)
    }

    private fun isSystem(app: ApplicationInfo) =
        app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0

    private fun removable(context: Context, pkg: PackageInfo) =
        pkg.packageName != context.packageName && pkg.applicationInfo?.let { !isSystem(it) } == true

    private fun describe(context: Context, pkg: PackageInfo, archive: File? = null): JSONObject {
        val app = pkg.applicationInfo ?: throw DriveFailure(400, "invalid_apk")
        if (archive != null) {
            app.sourceDir = archive.path
            app.publicSourceDir = archive.path
        }
        val manager = context.packageManager
        val label = runCatching { app.loadLabel(manager).toString().take(120) }.getOrDefault(pkg.packageName)
        val icon = runCatching {
            val drawable = app.loadIcon(manager).mutate()
            val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, 48, 48)
            drawable.draw(Canvas(bitmap))
            val stream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
        }.getOrDefault("")
        val size = archive?.length() ?: (File(app.sourceDir).length() +
            app.splitSourceDirs.orEmpty().sumOf { File(it).length() })
        return JSONObject().put("packageName", pkg.packageName).put("name", label)
            .put("versionName", pkg.versionName.orEmpty()).put("versionCode", pkg.longVersionCode)
            .put("size", size).put("icon", icon).put("system", isSystem(app))
            .put("permissions", JSONArray(pkg.requestedPermissions.orEmpty().toList()))
            .put("canUninstall", archive == null && removable(context, pkg))
    }

    internal fun platformIssue(
        sdk: Int, minimum: Int, target: Int, nativeAbis: Set<String>, deviceAbis: List<String>
    ): String = when {
        minimum > sdk -> "requires_newer_android"
        sdk >= 35 && target < 24 || sdk >= 34 && target < 23 -> "target_sdk_too_low"
        nativeAbis.isNotEmpty() && deviceAbis.none { it in nativeAbis } -> "unsupported_abi"
        else -> ""
    }

    private fun inspect(context: Context, file: File, pkg: PackageInfo): JSONObject {
        val app = pkg.applicationInfo ?: throw DriveFailure(400, "invalid_apk")
        val current = try {
            context.packageManager.getPackageInfo(pkg.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } catch (_: PackageManager.NameNotFoundException) { null }
        val abis = ZipFile(file).use { zip ->
            zip.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }
                .map { it.substringAfter('/').substringBefore('/') }.toSet()
        }
        val keys = pkg.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        val previous = current?.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        val rotated = pkg.packageName != context.packageName && previous.size == 1 &&
            pkg.signingInfo?.signingCertificateHistory?.contains(previous.single()) == true
        val reason = when {
            keys.isEmpty() -> "unsigned"
            current != null && current.longVersionCode > pkg.longVersionCode -> "downgrade"
            current != null && keys != previous && !rotated -> "signature_mismatch"
            else -> platformIssue(Build.VERSION.SDK_INT, app.minSdkVersion, app.targetSdkVersion,
                abis, Build.SUPPORTED_ABIS.toList())
        }
        return describe(context, pkg, file).put("minSdk", app.minSdkVersion).put("targetSdk", app.targetSdkVersion)
            .put("installedVersionCode", current?.longVersionCode ?: -1L)
            .put("compatible", reason.isEmpty()).put("reason", reason)
    }

    private fun read(context: Context, uri: Uri): InputStream =
        context.contentResolver.openInputStream(uri) ?: throw DriveFailure(404, "not_found")

    private fun read(file: File): InputStream {
        if (!file.isFile || !file.extension.equals("apk", true)) throw DriveFailure(400, "invalid_apk")
        return file.inputStream()
    }

    fun info(context: Context, file: File) = inspectSource(context, read(file))
    fun info(context: Context, uri: Uri) = inspectSource(context, read(context, uri))
    private fun inspectSource(context: Context, input: InputStream) = input.use {
        LoxisUpdate.withSnapshot(context, it) { file, pkg -> inspect(context, file, pkg) }
    }

    fun install(context: Context, file: File, local: Boolean = false) = installSource(context, read(file), local)
    fun install(context: Context, uri: Uri, local: Boolean = false) = installSource(context, read(context, uri), local)
    private fun installSource(context: Context, input: InputStream, local: Boolean) = input.use {
        LoxisUpdate.withSnapshot(context, it) { file, pkg ->
            if (!inspect(context, file, pkg).getBoolean("compatible")) throw DriveFailure(400, "incompatible_apk")
            when (LoxisUpdate.install(context, file, pkg, local = local)) {
                LoxisUpdate.Result.INVALID -> throw DriveFailure(400, "invalid_apk")
                LoxisUpdate.Result.UNAVAILABLE -> throw DriveFailure(503, "installer_unavailable")
                LoxisUpdate.Result.PENDING -> JSONObject().put("requested", true)
            }
        }
    }

    fun uninstall(context: Context, packageName: String): JSONObject {
        val pkg = try {
            context.packageManager.getPackageInfo(packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) { throw DriveFailure(404, "not_found") }
        if (!removable(context, pkg)) throw DriveFailure(403, "uninstall_unavailable")
        val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.fromParts("package", pkg.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val handler = LoxisUpdate.systemHandler(context, intent) ?: throw DriveFailure(503, "uninstall_unavailable")
        val result = LoxisUpdate.confirm(context, handler, pkg.packageName, R.string.drive_uninstall_confirm)
        if (result != LoxisUpdate.Result.PENDING) throw DriveFailure(503, "uninstall_unavailable")
        return JSONObject().put("requested", true)
    }
}
