# Loxis

I use a Galaxy Watch7 with my iPhone. I built Loxis to get the two working together.

Loxis brings iPhone notifications, calls and music controls to your Wear OS watch. You install it on both devices, then use the watch as usual.

[Download and installation guide](INSTALL.md)

## What works

- **Messages.** You can reply to iMessages from the watch when the notification has a **Reply** button. Other apps can show alerts without supporting replies.
- **Calls.** Sync your contacts and recent calls. To talk through the watch, pair it in your iPhone’s Bluetooth settings and turn on **Bluetooth calls** in Loxis.
- **Music.** Start a song on your iPhone. You can pause it, skip tracks and change the volume in the watch’s usual music player.
- **Reminders.** See your synced Apple Reminders in Loxis on the watch.
- **Files and text.** L Drop transfers photos, videos and files over Wi-Fi or Bluetooth. The clipboard works both ways, so you can copy a long link on your phone and paste it on the watch.
- **Find my phone or watch.** Make either device ring or vibrate from the other while they’re connected.
- **Internet.** Your watch can use your iPhone’s connection over Bluetooth, even away from Wi-Fi.

You can also use [Apple Shortcuts](INSTALL.md#work-and-sleep) to put the watch on vibrate during work or turn on power saving overnight.

## Before you install

I’ve tested this beta on a **Galaxy Watch7 running Wear OS 6 and One UI Watch 8**. I haven’t confirmed other models yet. You’ll need to finish the watch’s initial setup before installing Loxis.

The [guide](INSTALL.md) uses an iPhone running iOS 16 or later, SideStore inside LiveContainer, and a Windows PC. You only need the PC for setup.

After Bluetooth reconnects, the watch may get online before you can ring your phone. In testing, Find and Shortcuts sometimes took about a minute to come back.

## Privacy

The [watch installer](INSTALL.md#watch) requests access to contacts, call history, notifications and other data. You can review the full list before running it.

Loxis may send a song title and artist to iTunes, Deezer or YouTube to find cover art. It may also send an app’s identifier to iTunes to find its icon.

[What Loxis can access and how to remove your data](PRIVACY.md)

## Testing and building

[Report a device that works](COMPATIBILITY.md) · [Report a bug](https://github.com/geclon/Loxis/issues/new?template=bug.md) · [Security](SECURITY.md) · [Build from source](BUILD.md)

## License

Loxis source code is available under the [Mozilla Public License 2.0](LICENSE). See [the licensing notice](NOTICE.md) and [third-party notices](THIRD_PARTY_NOTICES.md).
