<div align="center">
  <img width="140" src="docs/logo.svg" alt="BeamOver logo">
  <h1>BeamOver</h1>
  <p><b>AirDrop-like sharing between Android, iPhone, iPad and Mac.</b><br>
  Texts over Bluetooth, files over Wi‑Fi. End-to-end encrypted. No pairing, no account, no internet.</p>
</div>

BeamOver sends texts and files between Android devices, iPhones, iPads and Macs, much like AirDrop or Quick Share: open the app, tap a device, done. Texts arrive in a fraction of a second, formatting included. For files, BeamOver picks the fastest route on its own, whether that is your Wi‑Fi, a direct Wi‑Fi link between two devices or Bluetooth, and it learns which route works best with each device. BeamOver also speaks the [LocalSend](https://localsend.org) protocol, so you can exchange files with LocalSend on Windows, macOS, Linux and other devices on the same Wi‑Fi.

<p align="center">
  <a href="https://github.com/HansHolz09/BeamOver/releases"><img src="docs/badges/GitHub_Releases_Badge.svg" height="48" alt="GitHub Releases"></a>
</p>

- [Why BeamOver](#why-beamover)
- [Features](#features)
- [Platforms and requirements](#platforms-and-requirements)
- [Using BeamOver](#using-beamover)
- [How it works](#how-it-works)
- [LocalSend compatibility](#localsend-compatibility)
- [Privacy and security](#privacy-and-security)
- [Building/Running the App](#buildingrunning-the-app)
- [Libraries and assets used](#libraries-and-assets-used)
- [Contributing and translations](#contributing-and-translations)
- [License](#license)

## Why BeamOver

- **It works where there is no Wi‑Fi.** On a train, in a park, in a hotel: BeamOver sets up a direct link by itself, also between an iPad and an Android tablet. Nobody has to open a hotspot and type in a password.
- **It doesn't depend on the model.** Quick Share can exchange files with AirDrop, but only on selected Android devices: [Google's list](https://www.android.com/intl/en_us/quick-share/with-iphone/) names seven tablets (as of December 2026: Galaxy Tab S10 FE and S10 FE+, S10+ and S10 Ultra, S11 and S11 Ultra, Lenovo Legion Tab Gen5). Google's own Pixel Tablet isn't among them. And the Apple device has to be open to *Everyone*. BeamOver runs on Android 10 and later, on phones and tablets of any maker.
- **It asks once.** Devices you trust send without a question, in every direction between Android, iPhone, iPad and Mac.
- **It finds the way itself.** Same network, direct link or Bluetooth: you tap a device, BeamOver picks the route and changes it if one fails.
- **It gets along with LocalSend.** Windows and Linux computers with [LocalSend](https://localsend.org) show up in the same list.
- **It feels at home.** A native app on each platform, not one interface for all.

## Features

- **Files over the fastest route, chosen automatically**: the same Wi‑Fi, Wi‑Fi Aware, a hotspot, a Wi‑Fi Direct group or Bluetooth. BeamOver plans the routes before it sends, falls back to the next one on its own, and learns per device which route is fast and which one fails.
- **Picks itself up**: if the connection between two Android devices breaks in the middle of a transfer, BeamOver builds a new one, over another route if need be, and goes on where it stopped.
- **No shared network needed**: Android devices connect directly over Wi‑Fi Direct or Wi‑Fi Aware (or a hotspot), at up to about 80 MB/s between a Pixel Tablet and a Pixel 9 Pro, and iPhones and iPads join the Android device's network. Texts and small files still go over Bluetooth, even with no Wi‑Fi at all.
- **Instant texts with formatting**: bold, italic, underline, strikethrough and lists. Texts go directly over Bluetooth LE, compressed, and arrive in a fraction of a second. Copy them with or without formatting, or edit them and send them on.
- **End-to-end encrypted**: texts, file names and files, on every route between BeamOver devices, Bluetooth included. A six-digit code on both screens shows at the first contact that nobody is in between. See [Privacy and security](#privacy-and-security).
- **You decide who can send**: by default, files from devices you trust arrive right away and BeamOver asks about all others, "Accept" or "Decline", like AirDrop. Accept automatically from *No one*, *Trusted devices* or *Everyone*, open up to everyone for 10 minutes, decline unknown devices, ask before large files, and give single devices their own rule, *Block* included.
- **Share from any app**: on Android, "BeamOver" in the share menu opens the app with the content. On iOS and macOS, BeamOver sends right inside the share sheet, with preview and progress, and the system suggests the devices you've sent to in the top row of the share menu.
- **LocalSend compatible**: send to and receive from LocalSend apps on the same Wi‑Fi, on every platform, including from the iOS and macOS share sheets.
- **Always at hand**: a Quick Settings tile on Android, a Control Center control on iOS and macOS.
- **A real Mac app**: native SwiftUI with an optional menu bar mode, drag and drop onto devices, notifications with Accept and Decline, *Services › Send with BeamOver*, and opening at login.
- **Helps you get ready**: if a permission, Bluetooth or Wi‑Fi is missing, a card explains what's wrong and takes you to the right switch.
- **Suggests AirDrop when it's better**: between two Apple devices without a shared Wi‑Fi, files that are too large for Bluetooth go with AirDrop in one tap if the direct Wi‑Fi link doesn't work.
- **Native design**: Material 3 Expressive on Android, with optional dynamic color (Material You), Liquid Glass on iOS and iPadOS, and a native SwiftUI app on macOS. On an iPhone Duo, the layout follows the fold: folded, open, or half open like a book or a laptop.
- **15 languages**: English, German, French, Spanish, Italian, Dutch, Portuguese (Brazil), Polish, Turkish, Russian, Ukrainian, Japanese, Korean, and Chinese (Simplified and Traditional).
- **Everything stays local**: no account, no server, no internet connection, no tracking.

## Platforms and requirements

| Platform        | Minimum version                                               |
|-----------------|---------------------------------------------------------------|
| Android         | Android 10 (API 29)                                           |
| iPhone and iPad | iOS/iPadOS 26 (the rich-text editor and Liquid Glass need 26) |
| Mac             | macOS 26 (a separate, native app)                             |

Both devices need Bluetooth LE; on the same network, they also find each other without it. For files over Wi‑Fi, BeamOver needs the usual permissions (Android: *Nearby devices*, or location up to Android 12; iOS: *Local Network*) and asks for them at launch. On Android 13 and later it also asks once whether it may show notifications: they tell you about offers and texts that arrive while BeamOver is closed, and BeamOver works without them.

## Using BeamOver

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
  - macOS works like iOS, except that a file that needs an Android device's Wi‑Fi goes to the BeamOver app in the background by itself: the share sheet keeps showing the progress and can cancel. See [macOS](docs/TECHNICAL.md#macos) for the details.
- **Quick access**: the Android "BeamOver" tile (add it to Quick Settings) and the Control Center control open BeamOver, so the device is ready to receive right away.
- **Settings** (the "Visible as …" chip with the gear): device name, receiving (the rules above, the devices, copying received items, on Android receiving in the background), LocalSend, the first tab (Files, or Text if you mostly send texts), appearance and feedback (dust animation; on Android "Dynamic color (Material You)", off by default; on Android and iPhone "Haptic feedback", on by default and only shown on devices with good haptics), quick access and about. On the Mac, *BeamOver › Settings…* has the tabs **General**, **Receiving**, **Connections** (LocalSend, Wi‑Fi of other devices) and **About**.
- **Readiness**: at launch and every time you come back, BeamOver checks permissions, Bluetooth and Wi‑Fi. If something is missing, a card explains what, with a button to turn it on or to open the right setting.
- **AirDrop hint**: if an iPhone or iPad wants to send files to another Apple device without being on the same Wi‑Fi, they use a direct Wi‑Fi link, or Bluetooth if that fails. If the files are too large for Bluetooth, or its channel can't be set up either, BeamOver suggests AirDrop and opens it with the files if you like.
- **Device name on iOS**: iOS only reports "iPhone" or "iPad" to apps without a special entitlement, so you can change the name in the app (tap "Visible as …"). See [Build and signing](docs/TECHNICAL.md#real-device-name-optional).

## How it works

Devices find each other over Bluetooth LE and on the same network, and agree there on how to move the bytes. Texts go the same way. For files, the sender plans a ladder of routes before it starts, tries the best one first and moves straight on to the next if a route fails. If nothing is left, BeamOver tells you why.

| Route                         | Between                   | Notes                                                                                         |
|-------------------------------|---------------------------|-----------------------------------------------------------------------------------------------|
| Same Wi‑Fi (TCP)              | all devices               | No setup, no dialog, tried first unless a direct link is clearly faster                       |
| Bluetooth (L2CAP)             | all devices               | For small files when it's at least as fast as setting up Wi‑Fi; also from the iOS share sheet |
| Wi‑Fi Aware                   | Android ↔ Android         | No hotspot, no dialog, your Wi‑Fi stays connected                                             |
| Hotspot or Wi‑Fi Direct group | Android ↔ Android         | The better-suited device hosts, the other one joins                                           |
| Wi‑Fi Direct group            | Android ↔ iPhone/iPad/Mac | The Android device hosts (`DIRECT-xx-BeamOver`), the Apple device joins                            |
| Direct Apple Wi‑Fi link       | Apple ↔ Apple             | The link AirDrop uses (AWDL): no common Wi‑Fi, no dialog                                      |
| Bluetooth as fallback         | all devices               | Up to about 36 MB (at most 50 MB), slow                                                       |

A few things worth knowing:

- **Bluetooth vs. Wi‑Fi**: Bluetooth is roughly a hundred times slower than a hotspot, but it's already connected. BeamOver estimates how long each route would take, setup included, and picks Bluetooth for small files (by default up to about 1 MB compared with a hotspot).
- **It learns**: BeamOver remembers per device how long each route took to set up, how fast it was and whether it failed. Routes that keep failing move to the back for a while.
- **Large files between two Apple devices** in the same network look for the faster way while they already flow: BeamOver tries the direct link (or the network) for a second and stays where it is faster.
- **Two Apple devices** without a shared network send files over a direct Wi‑Fi link (the one AirDrop uses). If that doesn't work, only Bluetooth is left, because iOS can't open a hotspot, and for larger files BeamOver suggests AirDrop.
- **Macs** use the same network (Wi‑Fi or Ethernet), the direct Apple Wi‑Fi link and Bluetooth. With Location access they also join an Android device's Wi‑Fi for a transfer and go back to their previous network afterwards. They never open a network themselves.
- **System dialogs**: joining a hotspot shows a system confirmation dialog that apps can't avoid. Wi‑Fi Aware and the direct join to a Wi‑Fi Direct group need no dialog.

The full details, including the cost model, timeouts and what is learned, are in [docs/TECHNICAL.md](docs/TECHNICAL.md#file-routes).

## LocalSend compatibility

BeamOver understands the [LocalSend](https://localsend.org) protocol v2.0–v2.2 (LocalSend 1.9 to 1.19 and newer) in its own implementation.

- **Send and receive**: LocalSend devices on the same Wi‑Fi appear under **Nearby** next to BeamOver devices, marked with the LocalSend logo. Send them text (without formatting) or files, with progress and cancel. If a device requires a PIN, BeamOver asks for it. Incoming texts and files follow the same receiving rules as BeamOver's own. A LocalSend device is only accepted automatically as a trusted device if it proved its identity with its certificate: always on Android, on Apple devices only in builds with `BEAMOVER_LOCALSEND_CLIENT_CERTS` (see [Build and signing](docs/TECHNICAL.md#localsend-client-certificates-optional)); otherwise you're asked (or it is accepted with *Everyone*).
- **Share sheets**: on iOS and macOS, LocalSend devices are listed in BeamOver's share sheet too.
- **Settings**: a "Compatible with LocalSend" switch (on by default) and an optional PIN for receiving.
- **Next to the official app on Mac**: if the official LocalSend app is running, it receives for the Mac, and BeamOver stays quiet (no server, no announcements) so your Mac doesn't appear twice in other lists. BeamOver still sends to LocalSend devices. When LocalSend quits, BeamOver takes over receiving; when it starts again, BeamOver steps back immediately and only finishes a file it is just receiving.
- **Next to the official app on Android**: if the LocalSend app is installed, it keeps LocalSend's usual port and BeamOver uses another one, so both can receive. Devices that only look on the usual port find the LocalSend app, not BeamOver.
- **Limits**: only on the same network, IPv4 only, and not on guest networks with client isolation. "Share via link" (download in the browser) isn't offered. On iOS, LocalSend runs only while BeamOver is in the foreground and on a regular Wi‑Fi or Ethernet network. More in [docs/TECHNICAL.md](docs/TECHNICAL.md#localsend).

LocalSend is a project by Tien Nam Do. BeamOver is not affiliated with LocalSend. The LocalSend logo is © Tien Nam Do and used under the Apache License 2.0.

## Privacy and security

- **No account, no server, no tracking.** BeamOver has no backend and doesn't need the internet. Everything goes directly from device to device.
- **Encrypted from device to device.** Everything between two BeamOver devices is end-to-end encrypted and authenticated: texts, names of files and the files themselves, over Bluetooth, your Wi‑Fi and every direct link. Each connection uses fresh keys, so a recording stays useless even if a device is stolen later. There is no unencrypted fallback.
- **Who is who**: every device has its own key, and its id is derived from it. A device that only copies a name or an id is never taken for the real one. Your rules (*Accept automatically*, *Ask every time*, *Block*) belong to that key.
- **The six-digit code**: when a new device offers you files, both screens show the same code. If the codes match, nobody is in between. Compare them before you accept if it matters. BeamOver also warns you when a new device carries the name of a known one.
- **LocalSend** transfers use LocalSend's own encryption (HTTPS). LocalSend devices prove themselves with their certificate (on Apple devices only in builds with `BEAMOVER_LOCALSEND_CLIENT_CERTS`).
- **What others can still see**: a visible device announces its name, kind and a permanent id, by which it can be recognized again, to everyone nearby, and an observer can tell that something is being transferred. The code protects the first contact only if you compare it, and texts to a new device are sent without that check.

The design, with everything needed to check it or to write a compatible app, is in [docs/SECURITY.md](docs/SECURITY.md). Found a weakness? Please report it privately through [GitHub's security advisories](https://github.com/HansHolz09/BeamOver/security/advisories/new).

## Building/Running the App

1. Clone the repository: `git clone https://github.com/HansHolz09/BeamOver.git`
2. **Android**: open the project in [Android Studio](https://developer.android.com/studio) (JDK 17 or newer, Android SDK) and run *androidApp*, or use Gradle:
   ```bash
   ./gradlew :androidApp:installDebug      # onto a connected device
   ./gradlew :androidApp:assembleRelease   # minified, signed with the debug key
   ```
3. **iOS/iPadOS**: open `iosApp/BeamOver.xcodeproj` in Xcode (macOS only), choose the scheme *BeamOver* and run it on a real device. The simulator (Apple silicon only) is good for working on the interface; it has neither Bluetooth nor hotspots, so it finds devices only over the Mac's network (Wi-Fi or Ethernet). Xcode builds the shared Kotlin framework itself.
4. **macOS**: choose the scheme *BeamOverMac* and run it on *My Mac*.
5. To sign with your own Apple Developer account, set your team ID and bundle ID prefix in `iosApp/Config/Signing.xcconfig`, or put them in a `Signing.local.xcconfig` next to it.

Tests:

```bash
./gradlew :shared:jvmTest                 # protocol, route planning, LocalSend core
./gradlew :androidApp:testDebugUnitTest   # LocalSend server and sender over loopback (JVM)
```

Signing, capabilities, the optional multicast entitlement (`BEAMOVER_MULTICAST`), verified LocalSend senders on Apple devices (`BEAMOVER_LOCALSEND_CLIENT_CERTS`), the project structure and diagnostics are documented in [docs/TECHNICAL.md](docs/TECHNICAL.md).

## Libraries and assets used

- [Kotlin](https://github.com/JetBrains/kotlin) - Apache 2.0 - Language and standard library of the shared core and the Android app
- [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) - Apache 2.0 - Concurrency in the Android app
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) - Apache 2.0 - JSON for the BeamOver and LocalSend protocols
- [Jetpack Compose, Material 3 and AndroidX](https://developer.android.com/jetpack/androidx) - Apache 2.0 - Android UI
- [Compose Rich Editor](https://github.com/MohamedRejeb/compose-rich-editor), with [Ksoup](https://github.com/MohamedRejeb/Ksoup) and [JetBrains Markdown](https://github.com/JetBrains/markdown) - Apache 2.0 - Rich-text editor on Android
- [Material Symbols](https://github.com/google/material-design-icons) - Apache 2.0 - Icons in the Android app
- [Google Sans Flex](https://github.com/googlefonts/googlesans-flex) and [Google Sans](https://github.com/googlefonts/googlesans) - SIL OFL 1.1 - Headings, titles and labels in the Android app
- [LocalSend](https://github.com/localsend/localsend) logo - Apache 2.0 - Badge on LocalSend devices
- [DustDissolve](https://github.com/ismnoiet/repgem-catalog) - MIT - The dust effect is derived from it
- [Gradle Wrapper](https://gradle.org) - Apache 2.0 - Build

The iOS and macOS apps use system frameworks (SwiftUI, Core Bluetooth, Network, Security …), SF Symbols and BeamOver's shared Kotlin core, which brings Kotlin's standard library and kotlinx.serialization along, and no other third-party packages. Versions are in [gradle/libs.versions.toml](gradle/libs.versions.toml). [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) says which app contains what, with the full license texts; the apps show it under *Open-source licenses*.

## Contributing and translations

[Issues](https://github.com/HansHolz09/BeamOver/issues) and [pull requests](https://github.com/HansHolz09/BeamOver/pulls) are welcome. Translations live in:

- **Android**: `androidApp/src/main/res/values/strings.xml` (English) and `values-<language>/strings.xml`
- **iOS and macOS**: the String Catalogs `iosApp/Shared/Localizable.xcstrings`, `iosApp/BeamOverControls/Localizable.xcstrings`, the per-target `InfoPlist.xcstrings` and `iosApp/BeamOverMac/ServicesMenu.xcstrings`

How to add a new language is described in [docs/TECHNICAL.md](docs/TECHNICAL.md#translations).

## License

BeamOver is licensed under the [Apache License 2.0](LICENSE). Third-party works that BeamOver contains or uses are listed with their license texts in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
