# L Drive for iOS Files and Share

The standard `Loxis.ipa` and `project.yml` remain compatible with the existing SideStore installation steps. A separate, opt-in XcodeGen specification, `project-drive.yml`, adds the two iOS system extensions. This option requires iOS 16 or later and a provisioning profile that authorizes the shared App Group for the app and both extensions. The existing battery widget retains its iOS 16.2 minimum.

## Install the SideStore test IPA

Codemagic also packages `Loxis-Drive-SideStore.ipa` with the widget, File Provider, and Share extension. The IPA carries the same explicit App Group in the host and both Drive extensions. SideStore replaces the ad-hoc signatures with its own device-specific profiles. Use a current version of SideStore and keep the DriveFiles and DriveShare extensions during installation. If prompted to reuse the main app's signing profile, choose separate profiles for extensions. The free account's App ID limit also applies to extensions.

After installation, connect L Drive over Wi-Fi inside Loxis. Leave that screen open while switching to Files. The File Provider uses the installed document-group identifier, including any changes SideStore made to it while signing. Enable L Drive in Files → Browse → Locations if it is not already visible. In the system Share sheet, enable Send to L Drive via More if needed.

The SideStore variant is intended for on-device signing and testing. Successful package verification on Codemagic does not validate Apple's actual provisioning profiles or iOS registration on a physical phone.

## Generate and sign

On macOS, install Xcode 15 or later and XcodeGen. In `ios-app/project-drive.yml`, set `DRIVE_APP_ID` to an application identifier registered to your Apple Developer team. In the developer portal register these bundle identifiers and the App Group:

- Application: `<DRIVE_APP_ID>` (with HealthKit and App Groups).
- Files extension: `<DRIVE_APP_ID>.DriveFiles` (with App Groups).
- Share extension: `<DRIVE_APP_ID>.DriveShare` (with App Groups).
- Widget: `<DRIVE_APP_ID>.WatchBatteryWidgets`.
- App Group: `group.<DRIVE_APP_ID>.drive`.

Assign the same App Group to the three targets. Use a team with access to these capabilities and generate the opt-in project from the `ios-app` directory:

```sh
xcodegen generate --spec project-drive.yml
open Loxis.xcodeproj
```

Select the Loxis scheme, select the signing team on all application and extension targets, and run on a connected iPhone. Use Xcode's normal archive and distribution workflow if exporting a signed IPA. Generating with `xcodegen generate --spec project.yml` restores the standard build.

The App Group is used for the File Provider's document group and shared Keychain session. A SideStore installation can re-sign with a different application identifier or strip group entitlements. Use the standard IPA for routine SideStore installation. The native system extensions require the signed identifiers and group entitlement to agree across the host and extensions.

## Use the extensions

1. Switch to Wi-Fi in Loxis, connect to the watch, pair if prompted, and keep the watch file server available. The iPhone must stay on the same network. The host shares the authenticated session for up to one hour, and a new Wi-Fi connection renews it. Bluetooth connections cannot be used by the extensions.
2. Open Files, select Browse, then enable **L Drive** in Locations if necessary. Browse `LoxisDrop` or `Watch storage` (when the watch has all-files permission). Download or open files using the native Files UI. The provider supports directory enumeration and verified file downloads. Files-side creation, editing, moving and deletion are currently disabled.
3. In Files or another app, use Share and select **Send to L Drive**. Choose a folder, then tap **Send here**. The extension accepts up to ten files, photos or videos and verifies each upload; failed transfers can be retried while the sheet remains open. The watch server applies its usual filename collision handling.
4. If a connection expires or the watch server stops, reconnect in Loxis before using the extensions again. An explicit disconnect removes the shared session and the Files location. Files keeps a system-managed cache while the provider is active.

## Validation

A properly provisioned physical iPhone is needed to validate Files registration and the share sheet end to end. Confirm that LoxisDrop appears, open a known file in Files and compare it with the watch copy, send a file and a photo into a nested watch folder, and verify retry after an interrupted transfer. Disconnect and verify the old watch location is no longer advertised. Repeat with a different watch if available to verify that the domains stay separate.

Apple's documentation: [Replicated File Provider extension](https://developer.apple.com/documentation/fileprovider/replicated-file-provider-extension) and [Sharing access to keychain items](https://developer.apple.com/documentation/security/sharing-access-to-keychain-items-among-a-collection-of-apps).
