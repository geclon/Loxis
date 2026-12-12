package com.gw7.netbridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.IBinder
import android.os.Process
import kotlin.system.exitProcess

object ShellDelegateInit {
    private const val SHELL_UID = 2000
    private const val SHELL = "com.android.shell"
    private const val APP = BuildConfig.APPLICATION_ID

    @JvmStatic
    fun main(args: Array<String>) {
        val uid = Process.myUid()
        if (uid != 0 && uid != SHELL_UID) {
            System.err.println("Run ShellDelegateInit as adb shell or root.")
            exitProcess(1)
        }
        try {
            // Notification delegation is stored under the calling UID, including for root.
            if (uid == 0) {
                val classpath = checkNotNull(System.getenv("CLASSPATH")) { "Set CLASSPATH to the Loxis APK." }
                val status = ProcessBuilder(
                    listOf(
                        "su", SHELL_UID.toString(), "/system/bin/env", "CLASSPATH=$classpath",
                        "/system/bin/app_process", "/system/bin", javaClass.name
                    ) + args
                ).inheritIO().start().waitFor()
                check(status == 0) { "Could not run as UID 2000. Run from a non-root adb shell." }
                exitProcess(0)
            }
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "notification") as IBinder
            val api = Class.forName("android.app.INotificationManager")
            val manager = Class.forName("android.app.INotificationManager\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            val delegate = if ("--revoke" in args) null else APP
            if (delegate != null) {
                val channels = mapOf(
                    "ios_imessage" to "Messages / iMessage",
                    "ios_messengers" to "Messengers",
                    "ios_general" to "iPhone Notifications"
                ).map { (id, label) ->
                    NotificationChannel(id, label, NotificationManager.IMPORTANCE_HIGH).apply {
                        enableVibration(true)
                        setShowBadge(true)
                    }
                }
                val slice = Class.forName("android.content.pm.ParceledListSlice")
                    .getConstructor(List::class.java).newInstance(channels)
                val create = api.methods.firstOrNull {
                    it.name == "createNotificationChannels" && it.parameterCount == 2 &&
                        it.parameterTypes[0] == String::class.java && it.parameterTypes[1].isInstance(slice)
                } ?: error("This Android build has no compatible createNotificationChannels method")
                create.invoke(manager, SHELL, slice)
                println("Created shell notification channels.")
            }
            api.getMethod("setNotificationDelegate", String::class.java, String::class.java)
                .invoke(manager, SHELL, delegate)
            val actual = api.getMethod("getNotificationDelegate", String::class.java).invoke(manager, SHELL)
            check(actual == delegate) { "Unexpected notification delegate: $actual" }
            println("Verified shell notification delegate: ${actual ?: "none"}")
        } catch (e: Exception) {
            e.printStackTrace(System.err)
            exitProcess(1)
        }
        exitProcess(0)
    }
}
