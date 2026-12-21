# Building Loxis

Use the same source revision for the iPhone and watch. The app version alone does not identify the build.

For each build, set `LOXIS_RELEASE_TAG` in `ios-app/project.yml` to the watch version name prefixed with `v`. Increase the build number in both XcodeGen specs and the watch version code. Match the workflow and SideStore metadata to that version. Supported release tags are `vX.Y.Z`, `vX.Y.Z-beta.N` and `vX.Y.Z-beta.N-test.M`. The iPhone compares these tags locally. A public release must include an uploaded asset named `Loxis.ipa` in `geclon/Loxis` to appear in the updater.

## Watch

Install JDK 17, Gradle 8.9 and the Android SDK with platform 35. Set `ANDROID_HOME` to the SDK directory and put Gradle on your PATH. The repository uses a system Gradle installation.

From the repository root, run the following commands.

```sh
cd wear-app
gradle :app:testDebugUnitTest :app:assembleDebug --no-daemon
```

The APK is in `wear-app/app/build/outputs/apk/debug/app-debug.apk`. This build uses a local debug key. An update needs a matching signing key. Back up important data before removing an older build.

### Check the iPhone Batteries widget

With the watch connected, add the Batteries widget to the iPhone Home Screen. Reconnect Bluetooth after updating the watch app so iOS can discover the Battery Service. Check with Bluetooth calls connected and Auto-Turbo HFP off, then with the call profile idle. Compare the widget with the watch after charging through a 10% step and after a reconnect.

Use `adb logcat -s WatchBattery HfpProfileAdapter` to distinguish a BLE read or subscription from an HFP report queued by the watch. BLE publishes whole percentages. The Apple HFP extension uses ten steps. Neither log confirms that iOS displayed the accessory.

### Check battery alerts on both devices

Install both updated apps to test the Loxis battery channel. On the watch, open **Integrations → iPhone battery**. On iPhone, open **Watch → Battery** and turn on the desired alerts. Allow notifications on each device. Each screen configures alerts for the other device.

Set a threshold one point away from the current reading and cross it. Check the displayed level, charging indicator and notification with the watch screen off. The first reading after a connection is silent. Verify that reconnecting, changing settings, or bouncing by one point does not duplicate the alert. Test the lower threshold while discharging and the upper threshold while charging. The default limits are 20% and 100%.

## iPhone

Use macOS with Xcode, an iOS simulator and XcodeGen. See [Codemagic](codemagic.yaml) for the Xcode version, simulator selection, tests and IPA packaging.

```sh
cd ios-app
swift test
xcodegen generate
xcodebuild -project Loxis.xcodeproj -scheme Loxis -configuration Release -destination 'generic/platform=iOS' CODE_SIGNING_ALLOWED=NO build
```

The Swift package tests cover the core. Run the `KeepAliveTests` scheme on an installed iPhone simulator for the other test target. Codemagic and GitHub Actions create `Loxis.ipa` (standard) and `Loxis-Drive-SideStore.ipa` (Files and Share Sheet) for re-signing. See [iPhone setup](INSTALL.md#iphone).

## Staging v1.0.0-beta.3

GitHub Actions uploads both IPAs and the unsigned Wear OS release APK. It never publishes a release. **Do not distribute the unsigned preview.** Keep the Android release key offline. Use Python 3.10 or later with the Android SDK build-tools on your PATH.

1. Check out the exact commit used by CI. Download `Loxis-iOS-standard`, `Loxis-iOS-drive` and `Loxis-WearOS-unsigned` from one successful run into `dist/` with no extra folders.
2. Sign `dist/app-release-unsigned.apk` with the existing release key. Keep the original APK. Supply the previous trusted official APK for certificate comparison.

```sh
apksigner sign --ks "$LOXIS_KEYSTORE" --out dist/signed.apk dist/app-release-unsigned.apk
python3 tools/package-release.py dist --signed-apk dist/signed.apk --previous-apk "$PREVIOUS_LOXIS_APK"
```

3. Verify the four digests in `dist/SHA256SUMS.txt`. Publish only the two IPAs, `Loxis-WearOS.apk`, `Loxis-Watch.zip` and `SHA256SUMS.txt`. Include `Wear OS 1.0.0-beta.3 (59)` in the release notes so the installer can identify the update.
4. **TODO before updating Pages** — replace the placeholder size of 0 and date in `docs/sidestore.json` with the generated `dist/sidestore.json` for the exact standard IPA being published. Verify the download before deploying the feed. Its version follows iOS marketing version `1.0.0`, its buildVersion is `46472` and the URL carries the full beta tag.

## Preparing a distribution

- Run both test suites from a clean checkout. Compare the translations for English, Ukrainian, German, Spanish, French and Polish.
- Verify the release signing identity outside the source tree. For public watch updates, keep a stable private release key and increase the Android version code. Keep signing files, provisioning profiles, local build products and credentials out of Git.
- Check the Wear runtime dependencies for the configuration you distribute. Run `gradle :app:dependencies --configuration releaseRuntimeClasspath` from `wear-app` for release builds. Refresh [third-party notices](THIRD_PARTY_NOTICES.md) and include the applicable license texts.
- Package one `Loxis-Watch.zip` for Windows, macOS and Linux. Put `Loxis-WearOS.apk`, `tools/setup-watch.bat`, `tools/setup-watch.sh` and `tools/setup-watch-unix.ps1` at the archive root alongside the notices and license texts. Keep the Bash script in LF format. All platforms use the PowerShell logic embedded in the BAT file.
- Extract the archive and test `setup-watch.bat --check` on Windows and `bash setup-watch.sh --check` on macOS and Linux with PowerShell 7.4+ (`pwsh`).
- Attach the same signed `Loxis-WearOS.apk` as a separate release asset and include its checksum in `SHA256SUMS.txt`. iPhone users can then import it into L Drive directly from Files.
- Supply the matching `Loxis.ipa`, `Loxis-Drive-SideStore.ipa`, SHA-256 checksums and a link to the exact source tag with the release. Make the GPLv3-covered source available to recipients. Check [NOTICE.md](NOTICE.md) before redistributing.
