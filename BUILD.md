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

### Local Health research build and installation

Only on the local Health branch: use the same Gradle toolchain and run `:app:testDebugUnitTest :app:testReleaseUnitTest :app:assembleRelease`. For the explicit optimized build run `:app:assembleRelease -PloxisHealthMinified=true` separately; this does not change the normal release policy. An unsigned APK cannot be installed. Use a trusted locally signed APK with the matching existing key; neither installer signs, uninstalls, grants permissions, changes optimization settings or modifies a manufacturer's health platform.

For an already paired wireless ADB watch, get the **connection** port from Wireless debugging (the pairing port is different). From the repo root, install by naming that endpoint and the signed APK:

```powershell
.\\tools\\install-loxis-watch.ps1 -Device 192.0.2.10:34567 -Apk .\\signed-Loxis.apk
```

```sh
bash tools/install-loxis-watch.sh 192.0.2.10:34567 ./signed-Loxis.apk
```

Open **Loxis > Loxis Health** on the watch. Local storage, optional background collection, OS sensor permissions and transfer to the paired iPhone are separate choices. A device or Android build that cannot grant background body-sensor access may still use foreground measurements. No exemption from battery optimization is required by the installer. On iPhone, open the fourth bottom tab, **Health**. Both ends must consent to sharing, and Apple Health export is a separate manual action. The host's signing profile must authorize HealthKit; an ad-hoc IPA check does not establish that the final sideloaded app has access. Run the installer mocks and integration checks without any physical watch: `python tools/test-health-integration.py -v`.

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

GitHub Actions runs the Swift package tests, the bridge restart tests on an iPhone simulator and the `KeepAliveTests` scheme. Both Codemagic and GitHub Actions package `Loxis.ipa` with the battery widget, File Provider and Share extensions for re-signing. See [iPhone setup](INSTALL.md#iphone).

## Staging v1.0.0-beta.3

GitHub Actions uploads `Loxis.ipa` and the unsigned Wear OS release APK. It never publishes a release. **Do not distribute the unsigned preview.** Keep the Android release key offline. Use Python 3.10 or later with the Android SDK build-tools on your PATH.

1. Check out the exact commit used by CI. Download `Loxis-iOS` and `Loxis-WearOS-unsigned` from one successful run into `dist/` with no extra folders.
2. Sign `dist/app-release-unsigned.apk` with the existing release key. Keep the original APK. Supply the previous trusted official APK for certificate comparison.

```sh
apksigner sign --ks "$LOXIS_KEYSTORE" --out dist/signed.apk dist/app-release-unsigned.apk
python3 tools/package-release.py dist --signed-apk dist/signed.apk --previous-apk "$PREVIOUS_LOXIS_APK"
```

3. Verify all three digests in `dist/SHA256SUMS.txt`. Publish `Loxis.ipa`, `Loxis-WearOS.apk`, `Loxis-Watch.zip` and `SHA256SUMS.txt`. Include `Wear OS 1.0.0-beta.3 (60) · iOS 1.0.0 (46473)` in the release notes so the installer can identify the watch update.
4. Verify the public downloads. Copy the generated `dist/sidestore.json` to `docs/sidestore.json` before deploying Pages. Check that the date and byte size match the published IPA, the marketing version is `1.0.0`, the build is `46473` and the URL contains the full beta tag.

## Preparing a distribution

- Run both test suites from a clean checkout. Compare the translations for English, Ukrainian, German, Spanish, French and Polish.
- Verify the release signing identity outside the source tree. For public watch updates, keep a stable private release key and increase the Android version code. Keep signing files, provisioning profiles, local build products and credentials out of Git.
- Check the Wear runtime dependencies for the configuration you distribute. Run `gradle :app:dependencies --configuration releaseRuntimeClasspath` from `wear-app` for release builds. Refresh [third-party notices](THIRD_PARTY_NOTICES.md) and include the applicable license texts.
- Package one `Loxis-Watch.zip` for Windows, macOS and Linux. Put `Loxis-WearOS.apk`, `tools/setup-watch.bat`, `tools/setup-watch.sh` and `tools/setup-watch-unix.ps1` at the archive root alongside the notices and license texts. Keep the Bash script in LF format. All platforms use the PowerShell logic embedded in the BAT file.
- Extract the archive and test `setup-watch.bat --check` on Windows and `bash setup-watch.sh --check` on macOS and Linux with PowerShell 7.4+ (`pwsh`).
- Attach the same signed `Loxis-WearOS.apk` as a separate release asset and include its checksum in `SHA256SUMS.txt`. iPhone users can then import it into L Drive directly from Files.
- Supply the matching `Loxis.ipa`, SHA-256 checksums and a link to the exact source commit with the release. Make the GPLv3-covered source available to recipients. Check [NOTICE.md](NOTICE.md) before redistributing.
