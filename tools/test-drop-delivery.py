"""Guard Share outbox progress/receipt wiring. Physical pairing still needs a device test."""
from pathlib import Path
import unittest

IOS = Path(__file__).resolve().parents[1] / "ios-app"
HOST = (IOS / "Sources/Core/BridgeController.swift").read_text()
VIEW = (IOS / "Sources/UI/ContentView.swift").read_text()
DRAIN = HOST.split("private func processBluetoothOutbox()", 1)[1].split("\n    #endif", 1)[0]


class ShareDeliveryTests(unittest.TestCase):
    def test_receipt_only_after_verified_bound_upload_and_staging_cleanup(self):
        ordered = ["client.uploadFileResumable", "self.watchClient === client",
                   "self.driveDeviceId == item.deviceID", "DriveBluetoothOutbox.finish(item)",
                   "result.id == self.outboxTransferID", "result.verified, !result.failed",
                   "self.outboxDeliveryReceipt = result"]
        pos = 0
        for event in ordered:
            pos = DRAIN.index(event, pos) + len(event)

    def test_outbox_bytes_do_not_depend_on_legacy_incoming_count(self):
        self.assertIn("self.outboxTransferID = self.watchTransferProgress?.id", DRAIN)
        start = VIEW.index("let activeOutbox =")
        self.assertIn("progress.id == bridge.outboxTransferID", VIEW[start:])
        meter = VIEW.split("if let progress = activeOutbox {", 1)[1].split("} else if bridge.incomingShareQueueCount", 1)[0]
        for text in ("progress.bytesTransferred", "progress.totalSize", "total > 0", "ProgressView(value: fraction)",
                     "share.banner.confirming"):
            self.assertIn(text, meter)
        self.assertNotIn("incomingShareQueueCount", meter)

    def test_completion_can_be_dismissed_and_reduces_motion(self):
        self.assertIn("dismissedOutboxReceipt != receipt.id", VIEW)
        self.assertIn("if reduceMotion { revealed = true }", VIEW)
        self.assertIn("withAnimation(.easeOut", VIEW)
        self.assertIn("watchfs.transfer.a11y_dismiss", VIEW)

    def test_display_not_internal_rename(self):
        self.assertIn('return "@loxisdrop"', HOST)
        for lang in ("en", "uk", "de", "pl", "es", "fr"):
            strings = (IOS / f"Sources/WearProxy/Resources/{lang}.lproj/Localizable.strings").read_text()
            self.assertEqual(strings.count('"share.banner.confirming"'), 1)
            self.assertIn('"watchfs.nav_title" = "L Drive"', strings)
            self.assertIn('"files.storage.open" = "L Drive"', strings)
            self.assertIn('"files.drop.section" = "L Drop"', strings)


if __name__ == "__main__":
    unittest.main()
