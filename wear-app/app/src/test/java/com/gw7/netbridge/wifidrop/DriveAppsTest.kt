package com.gw7.netbridge.wifidrop

import org.junit.Assert.assertEquals
import org.junit.Test

class DriveAppsTest {
    private fun issue(sdk: Int = 34, minimum: Int = 30, target: Int = 34, vararg abis: String) =
        DriveApps.platformIssue(sdk, minimum, target, abis.toSet(), listOf("armeabi-v7a"))

    @Test fun respectsMinimumAndroidAndTargetRestrictions() {
        assertEquals("requires_newer_android", issue(minimum = 35))
        assertEquals("", issue(minimum = 34))
        assertEquals("", issue(sdk = 33, target = 22))
        assertEquals("target_sdk_too_low", issue(target = 22))
        assertEquals("", issue(target = 23))
        assertEquals("target_sdk_too_low", issue(sdk = 35, target = 23))
        assertEquals("", issue(sdk = 35, target = 24))
    }

    @Test fun acceptsPortableAndMatchingNativeApplications() {
        assertEquals("", issue())
        assertEquals("", issue(34, 30, 34, "arm64-v8a", "armeabi-v7a"))
        assertEquals("unsupported_abi", issue(34, 30, 34, "arm64-v8a", "x86"))
    }
}
