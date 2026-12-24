"""Offline wiring and installer boundary checks. No device access or health records."""
import os
import pathlib
import plistlib
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
ANDROID = "{http://schemas.android.com/apk/res/android}"
HOST = "192.0.2.10:34567"

class HealthIntegration(unittest.TestCase):
    def test_entry_points_and_privacy(self):
        base = ROOT / "wear-app/app/src/main"
        app = ET.parse(base / "AndroidManifest.xml").getroot().find("application")
        for klass in (".health.HealthWorkspaceActivity", ".health.measure.MeasurementActivity"):
            self.assertEqual(app.find(f"activity[@{ANDROID}name='{klass}']").get(ANDROID + "exported"), "false")
        passive = app.find(f"service[@{ANDROID}name='.health.background.HealthPassiveService']")
        self.assertEqual(passive.get(ANDROID + "permission"), "com.google.android.wearable.healthservices.permission.PASSIVE_DATA_BINDING")
        self.assertIn("HealthWorkspaceActivity::class.java", (base / "java/com/gw7/netbridge/MainActivity.kt").read_text())
        ios = ROOT / "ios-app"
        with (ios / "DriveExtensions/App.entitlements").open("rb") as f:
            self.assertTrue(plistlib.load(f)["com.apple.developer.healthkit"])
        with (ios / "DriveExtensions/Extension.entitlements").open("rb") as f:
            self.assertNotIn("com.apple.developer.healthkit", plistlib.load(f))
        with (ios / "Sources/Info.plist").open("rb") as f:
            info = plistlib.load(f)
        for key in ("NSHealthUpdateUsageDescription", "NSHealthShareUsageDescription"):
            self.assertTrue(info[key])
        import re
        navigation = (ios / "Sources/UI/ContentView.swift").read_text(encoding="utf8")
        self.assertEqual(re.findall(r"\.tag\(WorkspaceTab\.(\w+)\)", navigation), ["bridge", "files", "watch", "health"])
        self.assertIn("HealthDashboardView()", navigation)
        self.assertNotIn("HealthDashboardView()", (ios / "Sources/UI/FeatureHubCardView.swift").read_text(encoding="utf8"))
        for locale in ("en", "uk", "de", "es", "fr", "pl"):
            strings = (ios / f"Sources/WearProxy/Resources/{locale}.lproj/Localizable.strings").read_text(encoding="utf8")
            self.assertIn('"tab.health"', strings)

    def test_samsung_query_permissions_and_measurement_actions(self):
        base = ROOT / "wear-app/app/src/main"
        manifest = ET.parse(base / "AndroidManifest.xml").getroot()
        self.assertIsNotNone(manifest.find(f"queries/package[@{ANDROID}name='com.samsung.android.service.health']"))
        permissions = {p.get(ANDROID + "name") for p in manifest.findall("uses-permission")}
        self.assertTrue({"android.permission.health.READ_HEART_RATE", "android.permission.health.READ_OXYGEN_SATURATION",
                         "android.permission.health.READ_SKIN_TEMPERATURE", "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND",
                         "com.samsung.android.hardware.sensormanager.permission.READ_ADDITIONAL_HEALTH_DATA"} <= permissions)
        dashboard = (ROOT / "ios-app/Sources/UI/Health/HealthDashboardView.swift").read_text(encoding="utf8")
        for key in ("heartRate", "hrv", "breathing", "spo2", "skinTemp", "bia", "ecg", "sweatLoss"):
            self.assertIn(f'("{key}",', dashboard)
        self.assertFalse(list((ROOT / "wear-app/app").glob("libs/*.aar")))
        run_service = manifest.find(f"application/service[@{ANDROID}name='.health.measure.SweatLossService']")
        self.assertEqual(run_service.get(ANDROID + "exported"), "false")

    def test_legacy_installer_keeps_health_permissions_and_battery_unchanged(self):
        for file in ("setup-watch.bat", "setup-watch-unix.ps1"):
            text = (ROOT / "tools" / file).read_text(encoding="utf8").lower()
            for pattern in ("permission.body_sensors", "permission.health.", "deviceidle whitelist", "'deviceidle','whitelist'"):
                self.assertNotIn(pattern, text)

    def fake_run(self, use_bash):
        binary = shutil.which("bash" if use_bash else "pwsh")
        if use_bash and os.name == "nt":
            git_bash = pathlib.Path(r"C:\Program Files\Git\bin\bash.exe")
            if git_bash.is_file():
                binary = str(git_bash)
        if not binary and not use_bash:
            binary = shutil.which("powershell")
        if not binary:
            self.skipTest("Requested shell not installed")
        with tempfile.TemporaryDirectory() as tmp:
            cwd = pathlib.Path(tmp)
            (cwd / "Loxis signed.apk").write_bytes(b"fake")
            source = ROOT / "tools" / ("install-loxis-watch.sh" if use_bash else "install-loxis-watch.ps1")
            shutil.copy2(source, cwd / source.name)
            if use_bash:
                fake = cwd / "mock-adb"
                fake.write_text('#!/usr/bin/env bash\nprintf "%s\\n" "$*" >> calls\ncase "$*" in *get-state) echo device;; *"list features") echo "feature:android.hardware.type.$MOCK_TYPE";; esac\n', encoding="ascii")
                fake.chmod(0o700)
                cmd = [binary, "./" + source.name, HOST, "Loxis signed.apk"]
                env = {**os.environ, "ADB": "./mock-adb"}
            elif os.name == "nt":
                fake = cwd / "mock-adb.cmd"
                fake.write_text('@echo off\necho %*>>calls\nif "%3"=="get-state" echo device\nif "%4"=="pm" echo feature:android.hardware.type.%MOCK_TYPE%\nexit /b 0\n', encoding="ascii")
                cmd = [binary, "-NoProfile", "-File", str(cwd / source.name), "-Device", HOST, "-Apk", "Loxis signed.apk", "-Adb", str(fake)]
                env = dict(os.environ)
            else:
                fake = cwd / "mock-adb"
                fake.write_text('#!/bin/sh\necho "$*" >> calls\ncase "$*" in *get-state) echo device;; *"list features") echo "feature:android.hardware.type.$MOCK_TYPE";; esac\n', encoding="ascii")
                fake.chmod(0o700)
                cmd = [binary, "-NoProfile", "-File", str(cwd / source.name), "-Device", HOST, "-Apk", "Loxis signed.apk", "-Adb", str(fake)]
                env = dict(os.environ)
            for device_type, expected in (("phone", False), ("watch", True)):
                (cwd / "calls").write_text("")
                result = subprocess.run(cmd, cwd=cwd, env={**env, "MOCK_TYPE": device_type}, capture_output=True, text=True, timeout=120)
                self.assertEqual(result.returncode == 0, expected, (result.stdout, result.stderr))
                calls = (cwd / "calls").read_text()
                self.assertEqual(" install -r " in calls, expected)
                self.assertNotRegex(calls, r"uninstall|grant|deviceidle|appops|settings put|install -g")
                self.assertIn("-s " + HOST + " get-state", calls)

    def test_bash_installer(self):
        self.fake_run(True)

    def test_powershell_installer(self):
        self.fake_run(False)

if __name__ == "__main__":
    unittest.main()
