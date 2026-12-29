# Using BeamOver

Everything the app can do, in detail. The short version is in the [README](../README.md).

- **Find devices**: open BeamOver on both devices. They appear under **Nearby**. 
- **Send text**: type, format, or use the paste button to take text from the clipboard (formatting is kept), then tap a device. Where the keyboard leaves no room for the format buttons, they sit right on top of it.
- **Send files**: pick photos or files and tap a device. A ring shows the progress. **Cancel** (under the device, or in the receive card) stops any transfer. If the app on the other side is closed, both sides notice within a few seconds.
- **Receive**: texts from devices you haven't blocked appear immediately in a sheet (with *Unknown devices: Decline*, only those from known devices, unless *Everyone* applies). **Copy** keeps the formatting (HTML, plus RTF on iOS), **Without formatting** copies only the plain text, and **Edit** loads the text into the editor. Files are saved to:
  - Android: `Download/BeamOver`
  - iPhone and iPad: Files › On My iPhone (or iPad) › BeamOver
  - Mac: `~/Downloads` (macOS asks once for access to Downloads, at the first receive)

  Files that don't fit, with 100 MB to spare, are turned away when they would be accepted, before the first byte, and both sides say why.
- **Who can send you files** (*Settings › Receiving*; on the Mac its own tab):
  - **Accept automatically**: *No one* (always ask), *Trusted devices* (default) or *Everyone*. **Everyone for 10 minutes** opens up for a while, then your choice applies again; meanwhile an "Everyone can send" sign with the time left sits on the main screen (and in the Mac's menu bar window), with *Stop now*.
  - **Unknown devices**: *Ask* (default) or *Decline*. With *Decline*, devices you haven't decided about are turned away, texts included, unless *Everyone* applies.
  - **Ask before large files**: *Off*, *100 MB*, *1 GB* or *5 GB*; above it, BeamOver asks even where it would accept automatically.
  - **Devices**: every device you accepted files from or blocked, each with its rule: *Accept automatically*, *Ask every time* or *Block* (nothing arrives from it, texts included, even with *Everyone*). *Remove* makes one new again; *Forget all devices* does that for all.
  - On the question card, "Accept" trusts the device (with *Trusted devices*); the menu beside it has *Accept only this time* and *Block*.
- **Share menu**: choose "BeamOver".
  - Android: the app opens with the content, and you just tap the recipient.
  - iOS: BeamOver sends right inside the share sheet, with a preview, nearby devices (BeamOver and LocalSend) and progress. Texts go over Bluetooth, files over the shared Wi‑Fi, a direct Wi‑Fi link to another Apple device or Bluetooth. If a file needs an Android device's hotspot, **Send in BeamOver** hands over to the app, which sends to the chosen device right away.
  - Suggestions on iOS: devices you've sent to (BeamOver and LocalSend) gradually show up in the top row of the share menu, with their initials as the picture. Tapping one opens BeamOver's share sheet, which sends as soon as the device is found ("Searching …"); if it doesn't show up within 15 s, it says "Not found". The system decides which suggestions it shows. *Forget All Devices* removes the BeamOver devices from them; turning off LocalSend removes the LocalSend devices.
  - macOS works like iOS, except that a file that needs an Android device's Wi‑Fi goes to the BeamOver app in the background by itself: the share sheet keeps showing the progress and can cancel. See [macOS](TECHNICAL.md#macos) for the details.
- **Quick access**: the Android "BeamOver" tile (add it to Quick Settings) and the Control Center control open BeamOver, so the device is ready to receive right away.
- **Settings** (the "Visible as …" chip with the gear): device name, receiving (the rules above, the devices, copying received items, on Android receiving in the background), LocalSend, the first tab (Files, or Text if you mostly send texts), appearance and feedback (dust animation; on Android "Dynamic color (Material You)", off by default; on Android and iPhone "Haptic feedback", on by default and only shown on devices with good haptics), quick access and about. On the Mac, *BeamOver › Settings…* has the tabs **General**, **Receiving**, **Connections** (LocalSend, Wi‑Fi of other devices) and **About**.
- **Readiness**: at launch and every time you come back, BeamOver checks permissions, Bluetooth and Wi‑Fi. If something is missing, a card explains what, with a button to turn it on or to open the right setting.
- **AirDrop hint**: if an iPhone or iPad wants to send files to another Apple device without being on the same Wi‑Fi, they use a direct Wi‑Fi link, or Bluetooth if that fails. If the files are too large for Bluetooth, or its channel can't be set up either, BeamOver suggests AirDrop and opens it with the files if you like.
- **Device name on iOS**: iOS only reports "iPhone" or "iPad" to apps without a special entitlement, so you can change the name in the app (tap "Visible as …"). See [Build and signing](TECHNICAL.md#real-device-name-optional).
