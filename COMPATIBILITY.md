# Devices tested with Loxis

[Loxis v1.0.0-beta.3](https://github.com/geclon/Loxis/releases/tag/v1.0.0-beta.3) requires iOS 16 or later. Complete initial watch setup before installing Loxis.

## Tested devices

| Watch | OS | Result | Tested by |
| --- | --- | --- | --- |
| Galaxy Watch7 (`SM-L300`) | Wear OS 6 / One UI Watch 8 | Tested by the maintainer and confirmed by the community | Maintainer and [@roizoulou](https://github.com/roizoulou) |
| Galaxy Watch Ultra 2 (`SM-L715F`) | Android 17 | Community-confirmed in Beta 3 for Bluetooth internet, notifications, contacts, L Drop and two-way Find | [@Sdaro7575](https://github.com/Sdaro7575) |
| Google Pixel Watch 2 | Wear OS 7 | Community-confirmed in Beta 3 for Bluetooth internet (Wi-Fi off), calls, contacts and Find iPhone. Notifications, media, L Drop and the warm-restart fix (builds 46473/60) still need confirmation. | [@Thebeastoftechnology](https://github.com/Thebeastoftechnology) |

Beta 3 includes Android 17 Bluetooth and SysProxy fixes and a fix for using a Wear OS watch alongside Apple Watch.

On Pixel Watch 2, removing the hidden Android companion pairing worked, and Bluetooth internet (SysProxy V1.5 with Wi-Fi off), calls, contacts and Find iPhone were confirmed on Beta 3. Restarting the bridge with Bluetooth still connected could leave the iPhone waiting for controls while internet traffic continued; the [Beta 3 hotfix](INSTALL.md#update-loxis) addresses this in iPhone build 46473 and watch build 60 (on-device confirmation pending).

## Bluetooth internet in Beta 3

Loxis keeps `paired_device_os_type = 1` for native Gemini support. The iPhone detects the wire protocol on every L2CAP connection. A version 5 greeting selects SysProxy V1.5. Legacy native frames select V1. The method used to deliver the port is independent of that choice.

On Android 16 and earlier, the watch normally exposes GATT service `3675C0FF`. On Android 17, the service may be stopped while the proxy works. In this case Loxis can receive the port over KeepAlive and write `cw_proxy_l2cap_psm` with the watch’s secure settings permission.

## Check your setup

1. Note your iPhone model, iOS version, watch model, Wear OS version and the release you installed on both devices.
2. Pause a song, skip a track, try Find in both directions and send a short test message to yourself.
3. Turn off Wi-Fi and mobile data on the watch. Keep your phone online. Turn Bluetooth off in iPhone Settings for five seconds, then back on.
4. Time three things separately from Bluetooth ON. Load a fresh web page on the watch, ring the iPhone from the watch and ring the watch from the iPhone. Record how long you waited if a feature did not recover. Internet access may return first.
5. Restore your network settings. Repeat with the iPhone locked if possible. Note whether you needed to reopen Loxis or restart anything.
6. If you also use an Apple Watch, leave it connected. Reboot the Wear OS watch, unlock it and try a call, notification, Find and L Drop again. Play music for ten minutes, pause and resume it, then close the player and check the watch face. Include both app build numbers in your report.

[Send a compatibility report](https://github.com/geclon/Loxis/issues/new?template=compatibility.md). Reports of successful setups are useful too. Leave out personal information, screenshots of conversations and raw logs.
