"""Offline regression checks for Drive's Apple extension integration.

Run: python tools/test-drive-extensions.py [--ipa Loxis.ipa] [--build 46473]
Source checks are guardrails, not proof of device signing, transport or UI layout.
The optional IPA check validates the packaged executables and extension declarations.
"""
import argparse
from pathlib import Path
import plistlib
import re
import sys
import unittest
import zipfile

PROJECT = Path(__file__).resolve().parents[1] / "ios-app"
EXT = PROJECT / "DriveExtensions"
IPA = None
BUILD = None


def read(path):
    return path.read_text(encoding="utf-8-sig")


class DriveSourceContracts(unittest.TestCase):
    def test_share_activation_accepts_files_images_and_movies(self):
        declaration = plistlib.loads((EXT / "Share.plist").read_bytes())["NSExtension"]
        self.assertEqual(declaration["NSExtensionPointIdentifier"], "com.apple.share-services")
        rule = declaration["NSExtensionAttributes"]["NSExtensionActivationRule"]
        for kind in ("File", "Image", "Movie"):
            self.assertGreaterEqual(rule[f"NSExtensionActivationSupports{kind}WithMaxCount"], 1)

    def test_share_sheet_strings_and_locale_resources(self):
        expected = {"en", "uk", "de", "es", "fr", "nl", "pl"}
        resources = EXT / "ShareResources"
        self.assertEqual({d.stem for d in resources.glob("*.lproj")}, expected)
        ui = read(EXT / "DriveShareController.swift")
        used = set(re.findall(r'"(ldrop\.(?:file|photo|video|delivered|failed))"', ui))
        self.assertEqual(len(used), 5)
        for lang in expected:
            folder = resources / (lang + ".lproj")
            for name, keys in (("LDrop", used), ("InfoPlist", {"CFBundleDisplayName", "NSLocalNetworkUsageDescription"})):
                entries = re.findall(r'^"([^"]+)" = "([^"]+)";$', read(folder / (name + ".strings")), re.M)
                self.assertEqual(len(entries), len(keys), (lang, name))
                self.assertEqual({key for key, value in entries if value.strip()}, keys, (lang, name))
        self.assertIn("DriveExtensions/ShareResources", read(PROJECT / "project.yml"))
        self.assertIn("rememberHostLanguage()", read(PROJECT / "Sources/UI/LoxisApp.swift"))

    def test_files_recovers_after_preexisting_auth_failure(self):
        # signalEnumerator alone doesn't clear a paused notAuthenticated domain.
        src = read(EXT / "DriveExtensionSession.swift")
        self.assertIn("signalErrorResolved", src)
        self.assertIn(".notAuthenticated", src)
        self.assertIn("signalEnumerator", src)

    def test_token_rotation_retains_keychain_protection(self):
        src = read(EXT / "DriveExtensionSession.swift")
        self.assertIn("SecItemUpdate", src, "Rotate an existing value atomically")
        self.assertRegex(src, r"if\s+status\s*==\s*errSecItemNotFound\s*\{[^}]*?(?:\}[^}]*)?SecItemAdd",
                         "Only insert a missing item during rotation")
        self.assertIn("kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly", src)
        self.assertIn("kSecAttrAccessGroup", src)

    def test_provider_rejects_other_watch_and_revoked_session(self):
        provider = read(EXT / "DriveProvider.swift")
        session = read(EXT / "DriveExtensionSession.swift")
        mirror = read(EXT / "DriveBluetoothFiles.swift")
        self.assertIn("DriveBluetoothFiles.read(domain: domain.identifier.rawValue)", provider)
        self.assertNotIn("WatchFileManagerClient", provider)
        self.assertNotIn("DriveExtensionSession", provider)
        self.assertIn("guard value.domainID == domain", mirror)
        self.assertIn("old?.watch != watch || old?.all != all || old?.drop != drop", mirror)
        self.assertIn("guard latest.isReachable(item.path), latest.blobs[item.path]?.id == blob.id", mirror)
        self.assertIn(".completeFileProtection", mirror)
        self.assertIn("DriveBluetoothFiles.cacheCompletedDownload", read(PROJECT / "Sources" / "Core" / "BridgeController.swift"))
        # Wi-Fi may still be selected explicitly in Share; preserve its existing identity checks.
        self.assertRegex(session, r"info\.driveDeviceId\s*==\s*deviceID")
        self.assertRegex(session, r"(?:current|active\(\))\.token\s*==\s*token")

    def test_share_action_uses_actual_container_height(self):
        ui = read(EXT / "DriveShareController.swift")
        self.assertIn("action.bottomAnchor.constraint(equalTo: g.bottomAnchor", ui)
        self.assertIn("action.topAnchor.constraint(equalTo: table.bottomAnchor", ui)
        self.assertNotIn("tableContentHeight", ui)
        self.assertNotIn("UISegmentedControl", ui)
        self.assertIn("let closeButton = UIButton(type: .close)", ui)
        self.assertIn("closeButton.heightAnchor.constraint(equalToConstant: 44)", ui)
        self.assertIn("closeButton.widthAnchor.constraint(equalToConstant: 44)", ui)
        self.assertIn("title.centerXAnchor.constraint(equalTo: bar.centerXAnchor)", ui)
        self.assertIn("case .transport: return 2", ui)

    def test_share_states_explain_failure_before_offering_another_route(self):
        ui = read(EXT / "DriveShareController.swift")
        # The host may ignore a compact preferredContentSize. The error must
        # precede alternative routes in actual accessibility and scroll order.
        self.assertIn("if phase == .failed { return [.file, .destination, .transport] }", ui)
        self.assertIn("if !validCount || locked { return [.file, .destination] }", ui)
        self.assertIn("guard validCount else { close(); return }", ui)
        self.assertIn("var row = UIListContentConfiguration.subtitleCell()", ui)
        self.assertIn("row.secondaryTextProperties.numberOfLines = 0", ui)
        self.assertIn("cell.accessoryType = selected ? .checkmark : .none", ui)
        self.assertIn("let chrome = view.bounds.height - table.bounds.height", ui)

    def test_bluetooth_is_queued_from_share_and_drained_by_host(self):
        share = read(EXT / "DriveShareController.swift")
        self.assertRegex(share, r"DriveBluetoothOutbox\s*\.\s*enqueue")
        host = read(PROJECT / "Sources" / "Core" / "BridgeController.swift")
        start = host.index("private func processBluetoothOutbox(")
        drain = host[start:host.index("\n    #endif", start)]
        upload = drain.index("client.uploadFileResumable")
        finish = drain.index("DriveBluetoothOutbox.finish")
        self.assertLess(upload, finish, "Do not delete the staged copy before verified upload")
        self.assertIn("bluetoothPowerSaving", drain[:upload], "No Wi-Fi fallback for a Bluetooth share")
        self.assertIn("self.driveDeviceId == item.deviceID", drain[:upload])
        self.assertIn("self.watchClient === client", drain[upload:finish])
        queued = share[share.index("private func queueBluetooth("):]
        self.assertLess(queued.index("DriveBluetoothOutbox.enqueue"), queued.index(", .queued)"))
        outbox = read(EXT / "DriveBluetoothOutbox.swift")
        self.assertIn("manifest.target.binding == target.binding", outbox)
        self.assertIn("manifest.target.deviceID == target.deviceID", outbox)
        self.assertIn("let destination = \"@loxisdrop\"", outbox)
        self.assertNotIn("CBCentralManager(", share, "Do not open a second BLE connection from the extension")

    def test_46463_narrow_header_does_not_recur(self):
        # In 46463 a multiline body label sat in a horizontal row between Back and Cancel.
        ui = read(EXT / "DriveShareController.swift")
        self.assertNotRegex(ui, r"arrangedSubviews:\s*\[\s*back\s*,\s*status\s*,\s*cancel\s*\]")
        self.assertIn("adjustsFontForContentSizeCategory", ui)


class DrivePackagedContracts(unittest.TestCase):
    def test_ipa_contains_the_matched_extensions_and_actual_executables(self):
        if IPA is None:
            self.skipTest("pass --ipa to check packaged output")
        with zipfile.ZipFile(IPA) as z:
            self.assertIsNone(z.testzip(), "IPA ZIP CRC failure")
            names = z.namelist()
            self.assertEqual(len(names), len(set(names)), "Ambiguous duplicate archive entries")
            hosts = [n for n in names if re.fullmatch(r"Payload/[^/]+\.app/Info\.plist", n)]
            self.assertEqual(len(hosts), 1)
            root = hosts[0].rsplit("/", 1)[0]
            host = plistlib.loads(z.read(hosts[0]))
            number = host["CFBundleVersion"]
            if BUILD is not None:
                self.assertEqual(number, BUILD)
            self.assertIn(root + "/" + host["CFBundleExecutable"], names)
            found = {}
            for name in names:
                if not re.fullmatch(re.escape(root) + r"/PlugIns/[^/]+\.appex/Info\.plist", name):
                    continue
                info = plistlib.loads(z.read(name))
                self.assertEqual(info["CFBundleVersion"], number)
                self.assertTrue(info["CFBundleIdentifier"].startswith(host["CFBundleIdentifier"] + "."))
                point = info["NSExtension"]["NSExtensionPointIdentifier"]
                self.assertNotIn(point, found)
                if point == "com.apple.share-services" and int(number) >= 46515:
                    # The app's own catalogs do not localize an .appex.
                    resources = name.rsplit("/", 1)[0]
                    for lang in ("en", "uk", "de", "es", "fr", "nl", "pl"):
                        for table in ("Localizable", "InfoPlist", "LDrop"):
                            entry = f"{resources}/{lang}.lproj/{table}.strings"
                            self.assertIn(entry, names, f"Missing packaged DriveShare resource: {entry}")
                found[point] = info["CFBundleIdentifier"]
                executable = name.rsplit("/", 1)[0] + "/" + info["CFBundleExecutable"]
                self.assertGreater(z.getinfo(executable).file_size, 0)
            self.assertEqual(set(found), {
                "com.apple.fileprovider-nonui", "com.apple.share-services", "com.apple.widgetkit-extension",
            })


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ipa", type=Path)
    parser.add_argument("--build")
    args, unittest_args = parser.parse_known_args()
    IPA, BUILD = args.ipa, args.build
    unittest.main(argv=[sys.argv[0], *unittest_args], verbosity=2)
