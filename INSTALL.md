# Get Loxis on your iPhone and watch

Keep this page open on your PC so you can follow along on your phone and watch.

[Before you start](#before-you-start) · [Download](#downloads) · [Install on iPhone](#iphone) · [Install on watch](#watch) · [Connect](#connect) · [Try it](#try-it) · [Get help](#get-help)

## Before you start

**Can you open apps on your watch?** If it’s new or you’ve reset it, complete the watch’s initial setup first. Loxis can’t activate the watch for you.

Next, pair your watch with your **iPhone**. If your watch is already listed under **My Devices** in **Settings → Bluetooth**, [skip to downloads](#downloads).

1. Keep the watch near your iPhone and turn on Bluetooth on both devices.
2. On your iPhone, open **Settings → Bluetooth**. Tap your watch’s name under **Other Devices**.
3. If both screens show a code, check that the numbers match. Confirm pairing on both devices.
4. Once the watch appears under **My Devices**, continue to **Downloads** below.

Later, the installer will ask you to pair the watch with your **Windows PC** over Wi-Fi. This gives the PC permission to install the watch app using ADB. The PC uses a separate code from **Wireless debugging** on the watch.

## Downloads

1. Open **[Loxis Releases](https://github.com/geclon/Loxis/releases)** on your iPhone and on your Windows PC.
2. Choose the **same release** on both. Open **Assets** under the release notes.
3. Download one file on each device.

| Device | File to choose | What to do with it |
| --- | --- | --- |
| iPhone | **`Loxis.ipa`** | Save it to **Files**. Keep the file as it is. |
| Windows PC | **`Loxis-Watch.zip`** | Save it to **Downloads**. You’ll unzip it later. |

**Page empty or only showing Source code?** Wait for the two app files above. **Code → Download ZIP** gives you the developer files.

**Page says 404?** Open [Loxis Releases](https://github.com/geclon/Loxis/releases) and choose the file again under **Assets**. You can download both files without a GitHub account.

## iPhone

Use **SideStore inside LiveContainer**. SideStore installs Loxis as an app you can open from your iPhone’s Home Screen.

**First time using SideStore?** Follow the [LiveContainer + SideStore setup guide](https://livecontainer.github.io/docs/installation/lc_sidestore), including **Setup after Installing**. Come back when you can open SideStore and refresh your apps.

### Install Loxis

1. Connect your iPhone to Wi-Fi. Open **LocalDevVPN** and tap **Connect**.
2. Open **LiveContainer → Apps**. Tap **SideStore** in the top-left corner.
3. In **SideStore**, open **My Apps**. **This is where you tap +.** If you still see the LiveContainer app list, go back to step 2.
4. Select **`Loxis.ipa`**. If you can’t see it, tap **Browse → Downloads** or check **Recents**.
5. Wait until **Loxis** appears in **My Apps**. Return to your iPhone’s Home Screen and open **Loxis**. You can also search for it in the App Library.
6. Allow Bluetooth access when asked. Leave Loxis on the **Bridge** tab while you set up the watch.

**You’re ready for the watch** when you see **Start bridge** or **Searching for watch**. If the bridge is already running, leave it on.

**Keep Loxis working.** Check the time left next to Loxis in **SideStore → My Apps**. Before it expires, connect to Wi-Fi and LocalDevVPN, then tap **Refresh All**. [SideStore help](https://docs.sidestore.io/docs/troubleshooting)

## Watch

**Upgrading from a development APK?** Android may reject the update because the beta uses a different signing key. Back up important data before uninstalling the old watch app. Removing it clears its local settings and private data.

### 1. Unpack the files on your PC

Open **Downloads**. Right-click **`Loxis-Watch.zip`** and choose **Extract All → Extract**. Open the new folder and keep these files together.

```text
Loxis-WearOS.apk     The watch app
setup-watch.bat      The file you run
```

### 2. Get your watch ready

1. Connect your watch and PC to the **same trusted Wi-Fi**. Keep the watch awake.
2. On a Galaxy Watch, open **Settings → About watch → Software information**. Tap **Software version** until the watch says developer mode is on. Skip this step if you already see **Developer options**.
3. Go back to **Settings → Developer options**. Turn on **ADB debugging** and **Wireless debugging**. These let the PC install the app.
4. Stay on **Wireless debugging**. If you see your PC under **Paired devices**, you can skip pairing.

[Samsung’s pictures](https://developer.samsung.com/health/sensor/guide/connect-watch.html) can help you find these screens. You can skip the Android Studio steps.

### 3. Run the installer on your PC

**Check the permissions first.** When you choose **Basic** or **Full**, the installer tries to let Loxis do the following on your watch.

- Change system settings and use Bluetooth.
- Access files and media, and read or change contacts and call history.
- Read and post notifications, use Accessibility and control Do Not Disturb.
- Keep running when the watch saves battery.

Double-click **`setup-watch.bat`** in the folder you extracted. If Windows hides file endings, look for **setup-watch**. If your PC needs ADB, the installer downloads it from Google into this folder. When online, `setup-watch.bat` also checks GitHub Releases for a newer watch package and verifies its **SHA-256** checksum before downloading (or lets you keep your local `Loxis-WearOS.apk`).

Once the watch is connected, the script shows what is already installed on the watch and lets you choose a mode:

- **U — Update** *(shown when Loxis is already installed)*: installs the new APK (`adb install -r`) while keeping all existing settings and granted permissions, refreshes shell notification delegation if Full setup is already active, and tells you whether `Loxis.ipa` on iPhone needs an update.
- **B — Basic**: sets up SysProxy, Bluetooth, notification posting and background use. Choosing Basic later does not revoke existing grants.
- **F — Full**: also grants file, media, contact, call log, notification listener, Accessibility and Do Not Disturb permissions.
- **R — Repair** *(also available as `setup-watch.bat --repair`)*: restores SysProxy settings (`Runtime = 3`, `Force BLE = 1`), checks GATT service `3675C0FF`, and offers confirmed removal of a stale old Android companion bond if needed, without reinstalling the APK.
- **C — Cancel**.

Read [what Loxis can access](PRIVACY.md) and continue only if you’re comfortable with this access. You can also run `setup-watch.bat --check` to test the Wireless debugging connection without changing the watch.

### 4. Pair and connect your PC and watch

`setup-watch.bat` scans the local network for **Wireless debugging** endpoints using `adb mdns`.

- **First time?** Choose **[P] Pair this PC for the first time**, open **Pair new device** on the watch, enter the **Pairing IP:port** (for example `192.0.2.20:37123`), then enter the six-digit pairing code when prompted. Close **Pair new device** when ADB confirms pairing.
- **Already paired?** Pick your watch from the numbered list or type the **IP address & port** from the main **Wireless debugging** screen (for example `192.0.2.20:40891`). Entering just the port number won’t work.

Approve the connection on the watch if asked. Wait for **Loxis installation and watch setup finished** (or the update/repair summary). Turn off **Wireless debugging** and **ADB debugging** when you’re done.

## Connect

1. Keep your watch near your iPhone. Turn on Bluetooth on both. Keep the iPhone online.
2. Open **Loxis** on your watch. Allow Bluetooth or **Nearby devices** if asked.
3. On the iPhone, open **Loxis → Bridge**. Tap **Start bridge**. If you see **Stop bridge**, it’s already running.
4. If another Bluetooth pairing request appears, check that it’s for your watch and iPhone, then confirm it.
5. Look for **Channel open** next to **SysProxy** on the iPhone. The watch may take a little longer to show **Connected**.

## Try it

### Make your iPhone ring

On the watch, open **Loxis → Find iPhone → Sound and vibration**. The alert lasts five seconds. On your iPhone, try **Loxis → Watch → Find watch** to go the other way.

### Get your first message

On your watch, turn on **iPhone notifications** in Loxis. Allow notifications if asked. On your iPhone, open **Settings → Bluetooth**, tap **ⓘ** next to your watch and turn on **Share System Notifications** if available.

Lock your iPhone and ask a friend to send an iMessage. When the alert arrives on your watch, open it and look for **Reply**. Some alerts only let you read the message.

### Play a song

Turn on **iPhone media** in Loxis on your watch. Start a song on your iPhone. Open the music controls on your watch, then tap pause and play.

### Send a short note

1. On your iPhone, copy a few words.
2. In Loxis, tap **Watch → Clipboard → Send from clipboard**.
3. On the watch, open **Loxis → Loxis tools → Clipboard**. Tap **Copy received text** to put it on the watch clipboard.

### Check the internet connection

Turn off Wi-Fi and mobile data on the **watch only**. Leave Bluetooth on. Look up a new city in a weather app or open a new web page on your watch. If you get fresh results, the watch is using your iPhone’s internet. Turn the watch’s Wi-Fi and mobile data back on when you’re done.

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
| The PC can’t connect | Wake the watch. Check the Wi-Fi on both devices. Read **IP address & port** again. The last number can change. |
| **Loxis setup did not complete** | Check that the ZIP is fully extracted and that the APK and both scripts are together. If setup asks for an address again, retry in the same window. |
| The installer can’t find the app | Extract the ZIP first. Keep `Loxis-WearOS.apk` beside `setup-watch.bat`. |
| The installer says **Warning** | The feature named in the warning may still need permission. Check **Diagnostics** in Loxis on your watch. |
| Bluetooth works but the channel is closed | On the watch, open **Loxis → Diagnostics**. Tap **Apply SysProxy** if shown. On the iPhone, tap **Retry SysProxy search** if available. |
| Find or Shortcuts is slow to reconnect | Wait about a minute after Bluetooth reconnects. Then try **Find iPhone** again. |
| An iMessage reply fails | Turn Bluetooth off and back on in iPhone Settings. Wait for the watch to reconnect and check the conversation before resending. |
| It stops when I lock my iPhone | In **Loxis → Bridge**, turn on **Background Keep-Alive**. Keep the Loxis app open in the background. This setting plays silent audio and may use more battery. |

## Remove Loxis

1. Turn off any Work or Sleep automations you added in Shortcuts. Check sound, power saving, wake gestures and bezel settings on the watch before removing the app.
2. On your iPhone, stop the bridge in Loxis. Delete Loxis from the Home Screen. Remove any Loxis shortcuts you no longer use.
3. On the watch, open **Settings → Apps** and uninstall Loxis. If you keep it installed, review its permissions, Accessibility, notification access and Do Not Disturb access in Settings.
4. Turn off Wireless debugging and ADB debugging. Forget the paired PC if you no longer use it. Check your saved files, contacts and call history separately.

[Back to the Loxis overview](README.md)
