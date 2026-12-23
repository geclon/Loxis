# Loxis — Galaxy Watch to iPhone Bridge

Loxis is a free, open-source Wear OS companion for iPhone. I built it so I could keep using my Samsung Galaxy Watch7 with my iPhone.

With Wi-Fi and LTE off on the watch, I can still load a web page through my iPhone over Bluetooth. When an iMessage notification has a **Reply** button, I can answer from my wrist.

**[Website](https://geclon.github.io/Loxis/)** · **[Download Beta 3 hotfix](https://github.com/geclon/Loxis/releases/tag/v1.0.0-beta.3)** · **[Installation guide](INSTALL.md)** · [Tried Loxis? Tell me how it went](https://github.com/geclon/Loxis/discussions/2)

> **Current Beta 3 builds:** iPhone **46473**, Wear OS **61**. If you already have iPhone build 46473, [update only the watch](INSTALL.md#update-loxis).
>
> **Earlier bridge restart hotfix (iPhone 46473 / Wear 60):** Stopping and starting the bridge while Bluetooth stays connected could leave the iPhone on “SysProxy open · Waiting for controls…” even while the watch was online. Controls now reconnect after a restart; Wear 61 retains this fix. If upgrading from before that hotfix, [update both apps](INSTALL.md#update-loxis).

![Loxis on iPhone showing the Bluetooth bridge, L Drop and watch controls](docs/screens/iphone.webp)

## What you need

- A Wear OS watch with initial setup complete, paired with your iPhone in **Settings → Bluetooth**.
- An iPhone running iOS 16 or later with **SideStore**. [`Loxis.ipa`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis.ipa) includes the watch battery Live Activity, L Drive in Files and **Send to L Drop** in the Share Sheet. Keep all three extensions when installing.
- Windows, macOS or Linux for first setup with [`Loxis-Watch.zip`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis-Watch.zip) (`setup-watch.bat` on Windows, or `bash setup-watch.sh` with PowerShell 7.4+ on macOS and Linux). The ZIP already contains the signed watch APK; no separate APK download is required for first setup.

## What's new in Beta 3

- **Battery on both devices.** On supported devices, Apple’s built-in **Batteries** widget on iPhone shows your watch’s charge alongside your iPhone’s. Check either battery from the other device and set charge alerts. A Live Activity shows the watch battery on the iPhone Lock Screen and in Dynamic Island on supported models.
- **Quieter notifications.** Filter by app or category. Updates to existing iPhone notifications (ANCS) arrive silently. In Wear 61, swiping a mirrored alert also clears it on iPhone when iOS offers a recognized safe clear action; otherwise the swipe stays on the watch, including native Telegram and call cards. This new clearing behavior passed automated tests; physical-device confirmation is pending. Optional 48-hour history on the watch keeps app names and times.
- **Transfers and apps.** L Drop can hand off from Bluetooth to Wi-Fi. Use L Drive to manage watch files, apps and APKs. Browse watch files in the Files app or share a file directly from another app.
- **Music and connection recovery.** The round Wear OS player puts playback and volume controls on your wrist. Local controls and BLE internet reconnect independently, with faster service recovery.
- **Setup and updates.** The cross-platform installer checks and repairs the Wear OS companion before the first install. Add the [SideStore Source](https://geclon.github.io/Loxis/sidestore.json) for iPhone updates. [See update instructions](INSTALL.md#update-loxis).

## Before you start

Make sure your watch can already open apps (Loxis can’t perform initial watch activation) and is paired with your iPhone under **Settings → Bluetooth**. Then get started in three steps:

1. **Install Loxis in SideStore.** Tap **Copy SideStore Source** on [the Loxis website](https://geclon.github.io/Loxis/#setup) and paste it into **SideStore → Sources → +**. You can also download [`Loxis.ipa`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis.ipa) and pick **My Apps → + → Choose from Files**. On SideStore 0.7.0, avoid **Install from URL** and **Update in SideStore** due to a bundle ID mismatch.
2. **Run the watch installer** on Windows (`setup-watch.bat`), macOS or Linux (`bash setup-watch.sh`). It downloads ADB automatically, checks and repairs any old Android companion before first install (including Android 16/17), and on Windows auto-discovers your watch over Wi-Fi (mDNS) so you usually only enter the 6-digit pairing code.
3. **Turn on 2 Bluetooth switches on iPhone** under **Settings → Bluetooth → ⓘ** beside your watch — **Share System Notifications** and **Sync Contacts** — then open Loxis on both devices and start the bridge.

See the full [Installation guide](INSTALL.md) for details.

## What works

- **Messages.** You can reply to iMessages from the watch when the notification has a **Reply** button. Other apps can show alerts without supporting replies.
- **Calls.** Sync your contacts and recent calls. To talk through the watch, turn on **Bluetooth calls** in Loxis.
- **Music.** Start a song on your iPhone. You can pause it, skip tracks and change the volume in the round Loxis player.
- **Reminders.** See your synced Apple Reminders in Loxis on the watch.
- **Files and text.** L Drop transfers photos, videos and files over Wi-Fi or Bluetooth. Send clipboard text manually over BLE in either direction.
- **Find my phone or watch.** Make either device ring or vibrate from the other while they’re connected.
- **Native watch apps over Bluetooth.** Compatible Wear OS apps can use your iPhone’s internet connection with Wi-Fi and LTE off on the watch. Try refreshing Samsung Weather or looking up a new place in Google Maps. Each app’s account, location and phone requirements still apply.

You can also use [Apple Shortcuts](INSTALL.md#work-and-sleep) to put the watch on vibrate during work or turn on power saving overnight.

![Galaxy Watch showing the BLE interval, Find watch and clipboard controls](docs/screens/watch.png)

[See L Drop and watch storage](docs/screens/transfer.webp) · [See both devices connected](docs/screens/bridge.webp)

## Compatibility

- **Galaxy Watch7** (`SM-L300`, Wear OS 6 / One UI Watch 8) was tested by the maintainer and confirmed by the community.
- **Galaxy Watch Ultra 2** (`SM-L715F`, Android 17) was community-tested on Beta 3. Bluetooth internet, notifications, contacts, L Drop and two-way Find were confirmed.
- **Google Pixel Watch 2** (Wear OS 7) was community-tested on Beta 3. Bluetooth internet (with Wi-Fi off), calls, contacts and Find iPhone were confirmed; notifications, media, L Drop and the warm-restart hotfix still need verification.

Beta 3 includes Android 17 Bluetooth and SysProxy fixes and improves compatibility when an Apple Watch is also connected. Loxis detects SysProxy V1 or V1.5 automatically. [See tested devices and pending reports](COMPATIBILITY.md#tested-devices).

Beta 3 does not sync steps, heart rate or sleep to Apple Health.

After Bluetooth reconnects, the watch may get online before you can ring your phone. In testing, Find and Shortcuts sometimes took about a minute to come back.

## Privacy

The [watch installer](INSTALL.md#watch) requests access to contacts, call history, notifications and other data. You can review the full list before running it.

Loxis may send a song title and artist to iTunes, Deezer or YouTube to find cover art. It may also send an app’s identifier to iTunes to find its icon.

[What Loxis can access and how to remove your data](PRIVACY.md)

## Testing and building

[Report a device that works](COMPATIBILITY.md) · [Report a bug](https://github.com/geclon/Loxis/issues/new?template=bug.md) · [Security](SECURITY.md) · [Build from source](BUILD.md)

## Thanks

- [@roizoulou](https://github.com/roizoulou) tested on Galaxy Watch7 and shared logs that revealed a hidden lock left by an old Android companion and edge cases in notification delivery.
- [@Sdaro7575](https://github.com/Sdaro7575) tested extensively on Galaxy Watch Ultra 2 (Android 17) and shared system dumps that made Android 17 Bluetooth and SysProxy support and the Apple Watch compatibility fix possible.
- [@Thebeastoftechnology](https://github.com/Thebeastoftechnology) tested on Google Pixel Watch 2 (Wear OS 7), confirmed Bluetooth internet, calls, contacts and Find iPhone, and shared logs that helped debug Wear OS companion pairing and the warm bridge-restart controls bug.

## License

Loxis source code is available under the [GNU General Public License v3.0](LICENSE). See [the licensing notice](NOTICE.md) and [third-party notices](THIRD_PARTY_NOTICES.md).

The [Beta 1 source code](https://github.com/geclon/Loxis/tree/v1.0.0-beta.1) is also licensed under [GPL-3.0-only](https://github.com/geclon/Loxis/blob/v1.0.0-beta.1/NOTICE.md).
