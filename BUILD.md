# Building Loxis

Use the same source revision for the iPhone and watch. The app version alone does not identify the build.

## Watch

Install JDK 17, Gradle 8.9 and the Android SDK with platform 35. Set `ANDROID_HOME` to the SDK directory and put Gradle on your PATH. The repository uses a system Gradle installation.

From the repository root, run the following commands.

```sh
cd wear-app
gradle :app:testDebugUnitTest :app:assembleDebug --no-daemon
```

The APK is in `wear-app/app/build/outputs/apk/debug/app-debug.apk`. This build uses a local debug key. An update needs a matching signing key. Back up important data before removing an older build.

## iPhone

Use macOS with Xcode, an iOS simulator and XcodeGen. See [Codemagic](codemagic.yaml) for the Xcode version, simulator selection, tests and IPA packaging.

```sh
cd ios-app
swift test
xcodegen generate
xcodebuild -project Loxis.xcodeproj -scheme Loxis -configuration Release -destination 'generic/platform=iOS' CODE_SIGNING_ALLOWED=NO build
```

The Swift package tests cover the core. Run the `KeepAliveTests` scheme on an installed iPhone simulator for the other test target. The Codemagic workflow creates `Loxis.ipa` for re-signing. See [iPhone setup](INSTALL.md#iphone).

## Preparing a distribution

- Run both test suites from a clean checkout. Compare the translations for English, Ukrainian, German, Spanish, French and Polish.
- Verify the release signing identity outside the source tree. For public watch updates, keep a stable private release key and increase the Android version code. Keep signing files, provisioning profiles, local build products and credentials out of Git.
- Check the Wear runtime dependencies for the configuration you distribute. Run `gradle :app:dependencies --configuration releaseRuntimeClasspath` from `wear-app` for release builds. Refresh [third-party notices](THIRD_PARTY_NOTICES.md) and include the applicable license texts.
- For Windows, put `Loxis-WearOS.apk` and `setup-watch.bat` at the top of `Loxis-Watch.zip` alongside the notices and license texts. Use `tools/setup-watch.bat`. It downloads ADB from Google when needed. Test the archive on a clean PC.
- Supply the matching `Loxis.ipa`, SHA-256 checksums and a link to the exact source tag with the release. Make the GPLv3-covered source available to recipients. Check [NOTICE.md](NOTICE.md) before redistributing.
