# L Drive for iOS Files and Share

The iPhone app, File Provider, Share extension and battery widget ship together in `Loxis.ipa`. The app and Drive extensions require iOS 16 or later. The battery widget requires iOS 16.2 or later.

## Install with SideStore

Follow the [iPhone installation guide](../../INSTALL.md#iphone) and keep all three extensions when prompted. SideStore replaces the ad-hoc signatures with device-specific profiles. If prompted, choose separate profiles for the extensions. The host app, DriveFiles and DriveShare need matching App Group entitlements.

## Generate and sign

On macOS, install Xcode and XcodeGen. In `ios-app/project.yml`, set `DRIVE_APP_ID` to an identifier registered to your Apple Developer team. Register the following identifiers in the developer portal.

- Application: `<DRIVE_APP_ID>` (with HealthKit and App Groups).
- Files extension: `<DRIVE_APP_ID>.DriveFiles` (with App Groups).
- Share extension: `<DRIVE_APP_ID>.DriveShare` (with App Groups).
- Widget: `<DRIVE_APP_ID>.WatchBatteryWidgets`.
- App Group: `group.<DRIVE_APP_ID>.drive`.

Assign the same App Group to the three targets. Use a team with access to these capabilities and generate the project from the `ios-app` directory:

```sh
xcodegen generate --spec project.yml
open Loxis.xcodeproj
```

The project defaults to unsigned CI builds. For a development build, enable code signing, choose your development team for the app and all extensions, then run the Loxis scheme on an iPhone. The File Provider document group and shared session must match the App Group after re-signing.

## Use the extensions

1. Connect Loxis to the watch and open L Drive. In **Files → Browse → … → Edit**, enable **L Drive** under Locations. The File Provider can read the Bluetooth file catalog and use an authenticated Wi-Fi session. Use Loxis to manage files and refresh the connection.
2. In the Share Sheet, choose **Send to L Drop**. Enable it through **More** if necessary. Keep the bridge running for queued transfers. A queued file still needs to reach the watch.
3. If the session expires, reconnect in Loxis. If the location never appears, check that both extensions survived installation and that the host and extensions share the same App Group.

## Validation

Run `python3 tools/test-drive-extensions.py --ipa Loxis.ipa` from the repository root. This checks the package and source. A physical iPhone is still needed to verify provisioning, Files registration and sharing end to end. Open a known file and compare it with the watch copy. Send a file and photo, then verify delivery on the watch. Repeat with Bluetooth and Wi-Fi, including an interrupted transfer.

See [Replicated File Provider extension](https://developer.apple.com/documentation/fileprovider/replicated-file-provider-extension) and [Sharing access to keychain items](https://developer.apple.com/documentation/security/sharing-access-to-keychain-items-among-a-collection-of-apps).
