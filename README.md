# Loxis — Galaxy Watch to iPhone Bridge

Loxis is a free, open-source Wear OS companion for iPhone. I built it so I could keep using my Samsung Galaxy Watch7 with my iPhone.

With Wi-Fi and LTE off on the watch, I can still load a web page through my iPhone over Bluetooth. When an iMessage notification has a **Reply** button, I can answer from my wrist.

**[Website](https://geclon.github.io/Loxis/)** · **[Download the beta](https://github.com/geclon/Loxis/releases/tag/v1.0.0-beta.2)** · **[Installation guide](INSTALL.md)** · [Tried Loxis? Tell me how it went](https://github.com/geclon/Loxis/discussions/2)

![Loxis on iPhone showing the Bluetooth bridge, L Drop and watch controls](docs/screens/iphone.webp)

## What you need

- A Galaxy Watch running Wear OS with initial setup complete.
- An iPhone running iOS 16 or later. The guide uses SideStore inside LiveContainer to install `Loxis.ipa`.
- A Windows PC to run `setup-watch.bat` from `Loxis-Watch.zip`. The installer downloads ADB if needed.

## Before you start

1. **Finish setting up your watch.** If it’s new or you’ve reset it, follow the setup steps on the watch until you can open its apps. Loxis can’t activate the watch for you.
2. **Pair the watch with your iPhone.** Turn on Bluetooth on both devices. On your iPhone, open **Settings → Bluetooth**, tap your watch’s name and confirm pairing on both screens. If it’s already paired, skip this step.
3. **[Download and install Loxis](INSTALL.md).** During installation, you’ll also pair the watch with your Windows PC over Wi-Fi. This separate step lets the PC install the watch app using ADB.

## What works

- **Messages.** You can reply to iMessages from the watch when the notification has a **Reply** button. Other apps can show alerts without supporting replies.
- **Calls.** Sync your contacts and recent calls. To talk through the watch, turn on **Bluetooth calls** in Loxis.
- **Music.** Start a song on your iPhone. You can pause it, skip tracks and change the volume in the watch’s usual music player.
- **Reminders.** See your synced Apple Reminders in Loxis on the watch.
- **Files and text.** L Drop transfers photos, videos and files over Wi-Fi or Bluetooth. The clipboard works both ways, so you can copy a long link on your phone and paste it on the watch.
- **Find my phone or watch.** Make either device ring or vibrate from the other while they’re connected.
- **Native watch apps over Bluetooth.** Compatible Wear OS apps can use your iPhone’s internet connection with Wi-Fi and LTE off on the watch. Try refreshing Samsung Weather or looking up a new place in Google Maps. Each app’s account, location and phone requirements still apply.

You can also use [Apple Shortcuts](INSTALL.md#work-and-sleep) to put the watch on vibrate during work or turn on power saving overnight.

![Galaxy Watch showing the BLE interval, Find watch and clipboard controls](docs/screens/watch.png)

[See L Drop and watch storage](docs/screens/transfer.webp) · [See both devices connected](docs/screens/bridge.webp)

## Compatibility

I’ve tested this beta on a **Galaxy Watch7 running Wear OS 6 and One UI Watch 8**. I haven’t confirmed other models yet.

Loxis doesn’t sync steps, heart rate or sleep to Apple Health.

After Bluetooth reconnects, the watch may get online before you can ring your phone. In testing, Find and Shortcuts sometimes took about a minute to come back.

## Privacy

The [watch installer](INSTALL.md#watch) requests access to contacts, call history, notifications and other data. You can review the full list before running it.

Loxis may send a song title and artist to iTunes, Deezer or YouTube to find cover art. It may also send an app’s identifier to iTunes to find its icon.

[What Loxis can access and how to remove your data](PRIVACY.md)

## Testing and building

[Report a device that works](COMPATIBILITY.md) · [Report a bug](https://github.com/geclon/Loxis/issues/new?template=bug.md) · [Security](SECURITY.md) · [Build from source](BUILD.md)

## License

Loxis source code is available under the [GNU General Public License v3.0](LICENSE). See [the licensing notice](NOTICE.md) and [third-party notices](THIRD_PARTY_NOTICES.md).

The [Beta 1 source code](https://github.com/geclon/Loxis/tree/v1.0.0-beta.1) is also licensed under [GPL-3.0-only](https://github.com/geclon/Loxis/blob/v1.0.0-beta.1/NOTICE.md).
