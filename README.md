# Loxis — Galaxy Watch to iPhone Bridge

Loxis is a free, open-source Wear OS companion for iPhone. I built it so I could keep using my Samsung Galaxy Watch7 with my iPhone.

With Wi-Fi and LTE off on the watch, I can still load a web page through my iPhone over Bluetooth. When an iMessage notification has a **Reply** button, I can answer from my wrist.

**[Website](https://geclon.github.io/Loxis/)** · **[Download v1.0.0-beta.3](https://github.com/geclon/Loxis/releases/tag/v1.0.0-beta.3)** · **[Installation guide](INSTALL.md)** · [Tried Loxis? Tell me how it went](https://github.com/geclon/Loxis/discussions/2)

![Loxis on iPhone showing the Bluetooth bridge, L Drop and watch controls](docs/screens/iphone.webp)

## What you need

- A Wear OS watch with initial setup complete, paired with your iPhone in **Settings → Bluetooth**.
- An iPhone running iOS 16 or later with **SideStore**. Standard [`Loxis.ipa`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis.ipa) (1 extension, 2 App IDs) is recommended for free Apple IDs. [`Loxis-Drive-SideStore.ipa`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis-Drive-SideStore.ipa) (3 extensions, 4 App IDs) is optional for L Drive in Files and the iOS Share Sheet.
- Windows, macOS or Linux for first setup with [`Loxis-Watch.zip`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis-Watch.zip) (`setup-watch.bat` on Windows, or `bash setup-watch.sh` with PowerShell 7.4+ on macOS and Linux).

## What's new in Beta 3

- **Battery on both devices.** Check either battery from the other device and set charge alerts. A Live Activity shows the watch battery on the iPhone Lock Screen and in Dynamic Island on supported models.
- **Quieter notifications.** Filter by app or category. Updates to existing iPhone notifications (ANCS) arrive silently. Optional 48-hour history on the watch keeps app names and times.
- **Transfers and apps.** L Drop can hand off from Bluetooth to Wi-Fi. Use L Drive in either IPA to manage watch files, apps and APKs. The optional Drive IPA adds access from Files and the Share Sheet.
- **Music and connection recovery.** The round Wear OS player puts playback and volume controls on your wrist. Local controls and BLE internet reconnect independently, with faster service recovery.
- **Setup and updates.** The cross-platform installer checks and repairs the Wear OS companion before the first install. Add the [SideStore Source](https://geclon.github.io/Loxis/sidestore.json) for standard iPhone updates. [See update instructions](INSTALL.md#update-loxis).

## Before you start

Make sure your watch can already open apps (Loxis can’t perform initial watch activation) and is paired with your iPhone under **Settings → Bluetooth**. Then get started in three steps:

1. **Install Loxis in SideStore** by tapping **Copy SideStore Source** on [the Loxis website](https://geclon.github.io/Loxis/#setup) (or copying `https://geclon.github.io/Loxis/sidestore.json`) and pasting it into **SideStore → Sources → +**, or by downloading [`Loxis.ipa`](https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis.ipa) and picking **My Apps → + → Choose from Files** (2 App IDs). *(On SideStore 0.7.0, avoid **Install from URL** and in-app **Update in SideStore** — they fail with a bundle ID mismatch, `"com.loxis.app"` vs `"Loxis"`. Only use LiveContainer if all 3 active app slots on your free Apple ID are already full; `Loxis-Drive-SideStore.ipa` is optional.)*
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
- [@Thebeastoftechnology](https://github.com/Thebeastoftechnology) tested on Google Pixel Watch 2 and shared diagnostic logs to help debug Wear OS companion pairing.

## License

Loxis source code is available under the [GNU General Public License v3.0](LICENSE). See [the licensing notice](NOTICE.md) and [third-party notices](THIRD_PARTY_NOTICES.md).

The [Beta 1 source code](https://github.com/geclon/Loxis/tree/v1.0.0-beta.1) is also licensed under [GPL-3.0-only](https://github.com/geclon/Loxis/blob/v1.0.0-beta.1/NOTICE.md).
