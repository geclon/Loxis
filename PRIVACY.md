# What Loxis can access

Loxis connects an iPhone and a Wear OS watch. Other people with access to either device may see synced data. Use a watch and a PC you trust.

## On your devices

- The watch shares its battery level with the iPhone over Bluetooth calls and makes it readable over encrypted Bluetooth LE connections with paired devices. The watch remembers which paired devices requested battery updates.
- Loxis exchanges battery levels and charging states between your connected devices over Bluetooth. Each device stores its own alert settings and posts battery alerts locally.
- Notifications can include sender names, messages and actions. A reply can pass through your iPhone to the messaging service.
- Contacts, call history and reminders can be copied to the watch. Synced entries may also appear in system apps. Music controls use playback state and track details.
- Optional notification history stores app names and times on the watch for up to 48 hours. Turning it off erases that history.
- Manual clipboard transfers and L Drop send text or files between devices. Copies you save in shared storage or paste into other apps can remain after uninstalling Loxis.
- The watch installer offers Basic and Full setup through Android Debug Bridge. Basic requests secure settings, Bluetooth access, notification posting and background use. Full also requests all files, media, contacts, call history, notification access, Accessibility and Do Not Disturb. Read [the permission list](INSTALL.md#watch) before running it. Turn off debugging after setup.

## What leaves your devices

The iPhone app checks the public Loxis release list on GitHub when active. GitHub receives normal connection information, including the requesting IP address. Loxis compares versions locally and does not send your Apple account, watch identifiers or logs. Turn automatic checks off in **Bridge → Settings**. Tapping the update button passes the public IPA link to SideStore.

When your watch uses your iPhone for internet access, the phone relays connections to the destinations requested by watch apps. Those services may see your phone’s public IP address.

The watch may send an app identifier and region to Apple’s iTunes lookup service to find an icon. It may send a track title and artist to iTunes, Deezer or YouTube to find artwork. Image hosts can receive requests for the resulting images. Loxis caches icons on the watch. Each service applies its own privacy policy.

Local Wi-Fi transfers and the temporary diagnostic server use HTTP. Access tokens control requests but do not encrypt the connection. Use a trusted network. Avoid sending sensitive files over Wi-Fi. The log server is designed to stop after 15 minutes. Treat its download command like a password.

## Deleting data and asking for help

Clear the watch app’s cache to discard cached artwork. Clearing app storage or deleting the app removes its private data and settings. Check shared files, contacts, call history, clipboard history, exported logs and backups separately. Delete copies you no longer need. Follow the [removal steps](INSTALL.md#remove-loxis).

For a bug report, include device models, OS and app versions, the action you took and what happened. Leave out private messages, phone numbers, device addresses, file names, pairing codes, tokens and full logs. See [Security](SECURITY.md) for sensitive issues.
