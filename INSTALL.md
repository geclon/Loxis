# Get Loxis on your iPhone and watch

Keep this page open on your computer so you can follow along on your phone and watch.

[Before you start](#before-you-start) · [Download](#downloads) · [Install on iPhone](#iphone) · [Install on watch](#watch) · [Connect](#connect) · [Try it](#try-it) · [Get help](#get-help)

## Before you start

**Can you open apps on your watch?** If it’s new or you’ve reset it, complete the watch’s initial setup first. Loxis can’t activate the watch for you.

Next, pair your watch with your **iPhone**. If your watch is already listed under **My Devices** in **Settings → Bluetooth**, [skip to downloads](#downloads).

1. Keep the watch near your iPhone and turn on Bluetooth on both devices.
2. On your iPhone, open **Settings → Bluetooth**. Tap your watch’s name under **Other Devices**.
3. If both screens show a code, check that the numbers match. Confirm pairing on both devices.
4. Once the watch appears under **My Devices**, continue to **Downloads** below.

Later, pair your watch with your computer over Wi-Fi so it can install the app using ADB. This uses a separate code from **Wireless debugging** on the watch.

## Downloads

Choose **one** iPhone app and the watch installer from [v1.0.0-beta.3](https://github.com/geclon/Loxis/releases/tag/v1.0.0-beta.3). Use iOS 16 or later. Save the IPA to Files on your iPhone and the ZIP to Downloads on your computer.

| Download | When to use it |
| --- | --- |
| [`Loxis.ipa`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis.ipa) | Recommended for a free Apple ID. Includes the battery widget, L Drop and in-app L Drive. One extension, 2 App IDs. |
| [`Loxis-Drive-SideStore.ipa`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis-Drive-SideStore.ipa) | Adds L Drive in iOS Files and the Share Sheet. Three extensions, 4 App IDs. Keep all extensions when signing. |
| [`Loxis-Watch.zip`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis-Watch.zip) | First install, update or repair on Windows, macOS or Linux. |
| [`Loxis-WearOS.apk`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis-WearOS.apk) | Standalone update for a watch that already has L Drive. The same signed APK is inside the ZIP. |

Use [`SHA256SUMS.txt`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/SHA256SUMS.txt) to check downloads with `Get-FileHash` on Windows, `shasum -a 256` on macOS or `sha256sum` on Linux. If only source archives are available, wait for the release assets.

## iPhone

Use **SideStore inside LiveContainer**. SideStore installs Loxis as an app you can open from your iPhone’s Home Screen.

**First time using SideStore?** Follow the [LiveContainer + SideStore setup guide](https://livecontainer.github.io/docs/installation/lc_sidestore), including **Setup after Installing**. Come back when you can open SideStore and refresh your apps.

### Install Loxis

1. Connect your iPhone to Wi-Fi. Open **LocalDevVPN** and tap **Connect**.
2. Open **LiveContainer → Apps**. Tap **SideStore** in the top-left corner.
3. In **SideStore**, open **My Apps**. **This is where you tap +.** If you still see the LiveContainer app list, go back to step 2.
4. Select the IPA you saved. Keep the extensions when prompted. If you can’t see it, tap **Browse → Downloads** or check **Recents**.
5. Wait until **Loxis** appears in **My Apps**. Return to your iPhone’s Home Screen and open **Loxis**. You can also search for it in the App Library.
6. Allow Bluetooth access when asked. Leave Loxis on the **Bridge** tab while you set up the watch.

**You’re ready for the watch** when you see **Start bridge** or **Searching for watch**. If the bridge is already running, leave it on.

**Keep Loxis working.** Check the time left next to Loxis in **SideStore → My Apps**. Before it expires, connect to Wi-Fi and LocalDevVPN, then tap **Refresh All**. [SideStore help](https://docs.sidestore.io/docs/troubleshooting)

## Update Loxis

### Add the SideStore Source

For **standard** updates, open **SideStore → Sources → +**, paste the following address, review the source and add it. Choose Loxis in SideStore and install or update it with the same Apple account.

```text
https://geclon.github.io/Loxis/sidestore.json
```

The Source and **Bridge → Update in SideStore** both use `Loxis.ipa`. Starting in Beta 3, Loxis checks public releases when it opens. Use **Bridge → Settings** to check manually or turn off automatic checks. Refresh signatures separately before they expire.

**Using Drive?** Both variants share an app identifier. To keep Files and Share Sheet support, download `Loxis-Drive-SideStore.ipa` from the new release and choose it in **SideStore → My Apps → +** each time. Installing the standard update replaces the Drive version.

### Update the watch from a computer

Extract the matching `Loxis-Watch.zip` into a fresh folder. Follow [watch setup](#watch) to connect over Wireless debugging. Run `setup-watch.bat` on Windows or `bash setup-watch.sh` on macOS or Linux and choose **U**. Keep the installed app and its settings. If Android reports a signing mismatch, stop and check that you downloaded the official update.

### Update the watch from your iPhone

1. Download the signed [`Loxis-WearOS.apk`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis-WearOS.apk) to Files on your iPhone. If the release only lists **Loxis-Watch.zip**, tap the ZIP in Files to extract the APK.
2. Open **L Drive** in Loxis on iPhone, connect to the watch, and upload the APK to **LoxisDrop**.
3. Open the APK’s menu in L Drive and tap **Update Loxis**. Tap the update notification on the watch and confirm in Android’s installer. If prompted, allow Loxis to install updates in the watch’s settings.

This requires L Drive on both devices, a complete APK signed with the same key as the installed watch app, and notifications enabled for Loxis on the watch. The Android installer applies the update over the existing app. For the first installation, a watch without L Drive, or permission repair, run the [watch installer](#watch). Choose **B** for a first install, **U** to update or **R** to repair.

### L Drive and L Drop

In either IPA, open **L Drive** to preview, move, rename, share or archive watch files. The wrench menu includes installed apps and storage. Review APK installation or removal on the watch. Automatic transfers use Bluetooth for small files and can switch to Wi-Fi for larger files when available. Find downloads under **Files → On My iPhone → Loxis → LoxisDrop**.

With the **Drive IPA**, open Loxis and connect to your watch first. In **Files → Browse**, enable **L Drive** under Locations using **… → Edit** if needed. To send a file from another app, open its Share Sheet and choose **Send to L Drop**. Keep the bridge running while queued Bluetooth transfers finish.

## Watch

**Upgrading from a development APK?** Android may reject the update because the beta uses a different signing key. Back up important data before uninstalling the old watch app. Removing it clears its local settings and private data.

### 1. Unpack the files on your computer

Extract **`Loxis-Watch.zip`** in **Downloads**. On Windows, right-click the ZIP and choose **Extract All → Extract**. Keep all four files together, including the BAT file on macOS and Linux.

```text
Loxis-WearOS.apk      The watch app
setup-watch.bat       Windows launcher and shared setup code
setup-watch.sh        macOS and Linux launcher
setup-watch-unix.ps1  PowerShell helper for macOS and Linux
```

### 2. Get your watch ready

1. Connect your watch and computer to the **same trusted Wi-Fi**. Keep the watch awake.
2. On a Galaxy Watch, open **Settings → About watch → Software information**. Tap **Software version** until the watch says developer mode is on. Skip this step if you already see **Developer options**.
3. Go back to **Settings → Developer options**. Turn on **ADB debugging** and **Wireless debugging**. These let the computer install the app.
4. Stay on **Wireless debugging**. If you see your computer under **Paired devices**, you can skip pairing.

[Samsung’s pictures](https://developer.samsung.com/health/sensor/guide/connect-watch.html) can help you find these screens. You can skip the Android Studio steps.

### 3. Run the installer on your computer

**Check the permissions first.** When you choose **Basic** or **Full**, the installer tries to let Loxis do the following on your watch.

- Change system settings and use Bluetooth.
- Access files and media, and read or change contacts and call history.
- Read and post notifications, use Accessibility and control Do Not Disturb.
- Keep running when the watch saves battery.

**Windows** · Double-click **`setup-watch.bat`** in the extracted folder. If file extensions are hidden, choose the Windows batch file.

**macOS and Linux** · Install Bash and [PowerShell 7.4 or later](https://learn.microsoft.com/powershell/scripting/install/installing-powershell) (`pwsh`) if needed. Setup looks for ADB in the Android SDK (`ANDROID_HOME` or `ANDROID_SDK_ROOT`) and on `PATH`. On ARM64 Linux, install ADB before starting.

Open Terminal in the extracted folder and run

```bash
bash setup-watch.sh
```

For the commands below, replace `setup-watch.bat` with `bash setup-watch.sh`. For example, after pairing, `bash setup-watch.sh 192.0.2.20:41001 --check` tests a connection. Use the **IP address & port** from the main Wireless debugging screen.

Setup can download Google’s Platform Tools on Windows, macOS and x86_64 Linux. When online, setup checks GitHub Releases for a newer package and verifies the download against its **SHA-256** checksum. To use the local APK without checking for updates, pass `--skip-update-check`.

### 4. Pair and connect your computer and watch

The installer looks for Wireless debugging endpoints with ADB.

1. On the first run, choose **Pair**, open **Pair new device** on the watch and enter the pairing address and six-digit code. Close that screen when ADB confirms pairing.
2. Pick your watch or enter the **IP address & port** from the main Wireless debugging screen, such as `192.0.2.20:40891`. The pairing port and connection port can differ. Approve the connection on the watch if asked.
3. Review [what Loxis can access](PRIVACY.md) and choose a mode.

| Choice | What happens |
| --- | --- |
| **B — Basic** | Recommended first install. Configures SysProxy, Bluetooth, notification posting and background use. Existing grants stay in place. |
| **F — Full** | Also requests file and media access, contacts, call history, the notification listener, Accessibility and Do Not Disturb access. |
| **U — Update** | Available for an existing installation. Replaces the APK in place and keeps settings and grants. Refreshes notification delegation if Full setup is active. |
| **R — Repair** | Verifies the companion and SysProxy settings without reinstalling the APK. |
| **C — Cancel** | Leaves setup. |

### 5. Let setup check the companion

On a first Basic or Full install, setup checks the Bluetooth pairings and Wear OS companion **before installing the APK**. It sets Runtime to 3 and Force BLE to 1. A valid iPhone pairing can stay in place.

- If setup identifies a disconnected old Android companion, check its name and address. Type **FORGET** only if you recognize that device and want to remove its pairing. Press Enter to keep it and pause setup. If detection is uncertain, disconnect the old device, pair your iPhone and retry.
- After removal, setup restarts Bluetooth, checks the other pairings and reboots the watch. If the old pairing is already gone but its registration remains, choose **R** when offered a restart. No factory reset is required.
- Keep Wi-Fi on. Unlock the same watch after reboot. If the port changed, reconnect using its new address and rerun setup. The installer checks the watch identity, settings and remaining iPhone and accessory pairings before proceeding.
- On **Android 16**, setup checks for the SysProxy GATT service. On **Android 17**, the service can be absent. Open Loxis on the watch so it can receive the proxy port over BLE. If the iPhone does not reconnect, toggle Bluetooth in iPhone Settings.

To repeat the check without installing an APK, run `setup-watch.bat --repair` or `bash setup-watch.sh --repair`. Use `--check` for connection testing only. Wait for setup to finish, then turn off Wireless debugging and ADB debugging.

## Connect

1. Keep your watch near your iPhone. Turn on Bluetooth on both. Keep the iPhone online.
2. Open **Loxis** on your watch. Allow Bluetooth or **Nearby devices** if asked.
3. On the iPhone, open **Loxis → Bridge**. Tap **Start bridge**. If you see **Stop bridge**, it’s already running.
4. If another Bluetooth pairing request appears, check that it’s for your watch and iPhone, then confirm it.
5. Check the line under **Bridge active**. **SysProxy open · Controls ready** means both connections are available. Local controls can work while Bluetooth internet reconnects, and the internet can return first.

## Try it

### Make your iPhone ring

On the watch, open **Loxis → Find iPhone → Sound and vibration**. The alert lasts five seconds. On your iPhone, try **Loxis → Watch → Find watch** to go the other way.

### Get your first message

On your watch, turn on **iPhone notifications** in Loxis. Allow notifications if asked. On your iPhone, open **Settings → Bluetooth**, tap **ⓘ** next to your watch and turn on **Share System Notifications** if available.

Lock your iPhone and ask a friend to send an iMessage. When the alert arrives on your watch, open it and look for **Reply**. Some alerts only let you read the message.

### Filter notifications and keep a short history

On iPhone, open **Loxis → Watch → Notification filters** and choose apps or categories. Apps appear after their first notification. ANCS updates to an existing alert are quiet. On the watch, enable **Notification history** to keep app names and times for up to 48 hours. Turn it off to clear saved history.

### Battery alerts and Live Activity

On iPhone, open **Watch → Battery** for watch alerts. On the watch, open **Integrations → iPhone battery** for phone alerts. Allow notifications on both. On supported iPhones, allow Live Activities in Settings and enable **Battery in Dynamic Island** in Loxis.

### Play a song

Turn on **iPhone media** in Loxis on your watch. Start a song on your iPhone. Open the music controls on your watch, then tap pause and play.

### Send clipboard text over BLE

Clipboard sharing is manual in Beta 3. You can send text in either direction.

1. On your iPhone, copy a few words.
2. In Loxis, tap **Watch → Clipboard → Send from clipboard**.
3. On the watch, open **Loxis → Loxis tools → Clipboard**. Tap **Copy received text** to put it on the watch clipboard.

### Check the internet connection

Turn off Wi-Fi and mobile data on the **watch only**. Leave Bluetooth on. Look up a new city in a weather app or open a new web page on your watch. If you get fresh results, the watch is using your iPhone’s internet. Turn the watch’s Wi-Fi and mobile data back on when you’re done.

## Use the watch with a paired iPhone

The Wear OS app can connect to the iPhone’s built-in Bluetooth services for notifications, media controls, calls, and phonebook and call history access when iOS exposes those services and the relevant permissions are enabled. For notifications, enable **Share System Notifications** in the watch’s Bluetooth settings on iPhone if iOS offers it. Bluetooth internet through SysProxy, L Drive from the phone, supported Apple Reminders sync and iPhone-side automations use the Loxis iPhone app.

## Work and Sleep

This part is optional. On your iPhone, open **Shortcuts → Automation → +**. Create a separate automation for each row you want. Select **Run Immediately**, then add the Loxis action shown.

| When this happens | Loxis action | Setting |
| --- | --- | --- |
| Work Focus turns on | Set Watch Work Vibration | Enabled on |
| Work Focus turns off | Set Watch Work Vibration | Enabled off |
| Sleep → Bedtime Begins | Enable Watch Sleep Power Saving | No switch |
| Sleep → Waking Up | Disable Watch Sleep Power Saving | No switch |

For waking up, choose the action that starts with **Disable**. The [Waking Up trigger](https://support.apple.com/guide/shortcuts/apd932ff833f/ios) follows your scheduled wake-up alarm. Turning off Sleep Focus by hand may skip it.

## Get help

| What happened? | Try this |
| --- | --- |
| I can’t find SideStore | Open **LiveContainer → Apps** and check the top left. If there’s no SideStore button, check that you installed [LiveContainer + SideStore](https://livecontainer.github.io/docs/installation/lc_sidestore). |
| Loxis appears only inside LiveContainer | Open **SideStore → My Apps → +** and choose the IPA there. Look for Loxis on the iPhone Home Screen. |
| The computer can’t connect | Wake the watch. Check the Wi-Fi on both devices. Read **IP address & port** again. The last number can change. |
| **Loxis setup did not complete** | Check that the ZIP is fully extracted and that the APK and all three scripts are together. If setup asks for an address again, retry in the same window. |
| The installer can’t find the app | Extract the ZIP first. Keep `Loxis-WearOS.apk` beside `setup-watch.bat`. |
| The installer says **Warning** | The feature named in the warning may still need permission. Check **Diagnostics** in Loxis on your watch. |
| Bluetooth works but the channel is closed | On the watch, open **Loxis → Diagnostics**. Tap **Apply SysProxy** if shown. On the iPhone, tap **Retry SysProxy search** if available. |
| Missing call alerts or notifications | On the iPhone, open **Settings → Bluetooth → ⓘ** beside the Wear OS watch and enable **Share System Notifications** if offered. Check **iPhone notifications** on the watch. For call audio, enable **Bluetooth calls** separately. |
| The handle is invalid or music controls stop responding | Turn Bluetooth off in iPhone **Settings** for five seconds, then turn it back on. If the watch previously used an Android phone, run **R — Repair** in the watch installer. Confirm removal only if you recognise the old phone. |
| Connecting Apple Watch affects the bridge | Update the iPhone app as well as the watch app. Keep both watches connected and restart the bridge to test the new selection logic. |
| Find or Shortcuts is slow to reconnect | Wait about a minute after Bluetooth reconnects. Then try **Find iPhone** again. |
| An iMessage reply fails | Turn Bluetooth off and back on in iPhone Settings. Wait for the watch to reconnect and check the conversation before resending. |
| It stops when I lock my iPhone | In **Loxis → Bridge**, turn on **Background Keep-Alive**. Keep the Loxis app open in the background. This setting plays silent audio and may use more battery. |

## Remove Loxis

1. Turn off any Work or Sleep automations you added in Shortcuts. Check sound, power saving, wake gestures and bezel settings on the watch before removing the app.
2. On your iPhone, stop the bridge in Loxis. Delete Loxis from the Home Screen. Remove any Loxis shortcuts you no longer use.
3. On the watch, open **Settings → Apps** and uninstall Loxis. If you keep it installed, review its permissions, Accessibility, notification access and Do Not Disturb access in Settings.
4. Turn off Wireless debugging and ADB debugging. Forget the paired computer if you no longer use it. Check your saved files, contacts and call history separately.

[Back to the Loxis overview](README.md)
