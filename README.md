<div align="center">
  <img width="112" src="docs/logo.svg" alt="">
  <h1>BeamOver</h1>
  <h3>Android to iPhone. Mac to Android. With or without Wi‑Fi around.</h3>
  <p>Tap a device nearby, and your files and texts are on their way.<br>
  No account, no cloud, end-to-end encrypted.</p>
  <img src="docs/images/hero.png" alt="A Pixel phone sends three files to an iPhone. Behind them, BeamOver on a Mac and an iPad. Text: No shared Wi-Fi needed.">
  <br><br>
  <!-- Enable once BeamOver is in the stores (add the App Store ID):
  <a href="https://play.google.com/store/apps/details?id=dev.hansholz.beamover"><img src="docs/badges/Google_Play_Badge_EN.svg" height="48" alt="Google Play"></a>&nbsp;&nbsp;&nbsp;
  <a href="https://apps.apple.com/app/beamover/idXXXXXXXXXX"><img src="docs/badges/App_Store_Badge_EN.svg" height="48" alt="App Store"></a>&nbsp;&nbsp;&nbsp;
  -->
  <a href="https://github.com/HansHolz09/BeamOver/releases"><img src="docs/badges/GitHub_Releases_Badge.svg" height="48" alt="GitHub Releases"></a>
</div>

<h2 align="center">It finds its own way</h2>

Most apps that share between Android and Apple need both devices on the same network, or send your files through the internet. BeamOver needs neither. It knows three ways to the other device and takes the fastest one:

<p align="center"><img src="docs/images/routes.png" alt="Same Wi-Fi: at home or at work, with nothing to set up. Direct link: on a train, in a park, the devices connect to each other. Bluetooth: texts and small files, there in moments."></p>

You don't choose any of this. If a way fails, BeamOver takes the next one, and it remembers what worked best with each device. At most, an iPhone or iPad asks whether it may join the Android device's Wi‑Fi.

**What that means in practice:** a phone and a tablet in no network at all moved 100 MB in 4 to 8 seconds. Between two Macs, 1 GB took 14 seconds instead of 28, because BeamOver noticed on the way that the direct link was faster than the home Wi‑Fi.

<h2 align="center">Made for the devices you have</h2>

<p align="center"><img src="docs/images/details.png" alt="You decide: the same code on both screens, then you accept or decline. Formatting survives: bold stays bold, and lists stay lists. Everyone in one list: Windows and Linux computers with LocalSend show up too."></p>

- **Native everywhere**: Material 3 Expressive on Android, Liquid Glass on iPhone and iPad, a real Mac app with a menu bar window. Not one interface for all.
- **From any app**: in the share menu on every platform, with drag and drop, and one tap away in Quick Settings or Control Center.
- **Ready to paste**: if you like, BeamOver copies whatever arrives to the clipboard, on Android and the Mac also while it runs in the background. Stay in the app you are in and paste.
- **Asks once**: devices you trust send without a question. Everyone else needs your OK, or gets blocked.
- **Keeps going**: if the connection between two Android devices breaks, the transfer continues where it stopped.
- **Speaks 15 languages**, and stays on your devices: no server, no tracking, no internet needed.

Everything in detail: **[Using BeamOver](docs/GUIDE.md)**

<h2 align="center">How it compares</h2>

| | BeamOver | LocalSend | Quick Share | AirDrop |
|---|---|---|---|---|
| **Android ↔ iPhone, iPad, Mac** | Yes | Yes | [Selected Android models](https://www.android.com/intl/en_us/quick-share/with-iphone/) | Through Quick Share |
| **Without a shared network** | Yes | [No](https://localsend.org) | Yes | Yes |
| **Windows and Linux** | With LocalSend on the computer | Yes | Windows | No |
| **Open source** | Yes | Yes | No | No |

As of December 2026. If all your devices share a network anyway, [LocalSend](https://localsend.org) is a great choice and runs on more and older systems. BeamOver gets along with it: both can be in use side by side.

## Platforms and requirements

| Platform        | Minimum version                                               |
|-----------------|---------------------------------------------------------------|
| Android         | Android 10 (API 29)                                           |
| iPhone and iPad | iOS/iPadOS 26 (the rich-text editor and Liquid Glass need 26) |
| Mac             | macOS 26 (a separate, native app)                             |

Both devices need Bluetooth LE; on the same network, they also find each other without it. For files over Wi‑Fi, BeamOver needs the usual permissions (Android: *Nearby devices*, or location up to Android 12; iOS: *Local Network*) and asks for them at launch. On Android 13 and later it also asks once whether it may show notifications: they tell you about offers and texts that arrive while BeamOver is closed, and BeamOver works without them.

## How it works

Devices find each other over Bluetooth LE and on the same network, and agree there on how to move the bytes. Texts go the same way. For files, the sender plans its routes before it starts, tries the best one first and moves on if it fails. If nothing is left, BeamOver tells you why.

| Route                         | Between                   | Notes                                                                                         |
|-------------------------------|---------------------------|-----------------------------------------------------------------------------------------------|
| Same Wi‑Fi (TCP)              | all devices               | No setup, no dialog, tried first unless a direct link is clearly faster                       |
| Bluetooth (L2CAP)             | all devices               | For small files when it's at least as fast as setting up Wi‑Fi; also from the iOS share sheet |
| Wi‑Fi Aware                   | Android ↔ Android         | No hotspot, no dialog, your Wi‑Fi stays connected                                             |
| Hotspot or Wi‑Fi Direct group | Android ↔ Android         | The better-suited device hosts, the other one joins                                           |
| Wi‑Fi Direct group            | Android ↔ iPhone/iPad/Mac | The Android device hosts (`DIRECT-xx-BeamOver`), the Apple device joins                       |
| Direct Apple Wi‑Fi link       | Apple ↔ Apple             | The link AirDrop uses (AWDL): no common Wi‑Fi, no dialog                                      |
| Bluetooth as fallback         | all devices               | Up to about 36 MB (at most 50 MB), slow                                                       |

<details>
<summary><b>A few things worth knowing</b></summary>
<br>

- **Bluetooth vs. Wi‑Fi**: Bluetooth is roughly a hundred times slower than a hotspot, but it's already connected. BeamOver estimates how long each route would take, setup included, and picks Bluetooth for small files (by default up to about 1 MB compared with a hotspot).
- **It learns**: BeamOver remembers per device how long each route took to set up, how fast it was and whether it failed. Routes that keep failing move to the back for a while.
- **Large files between two Apple devices** in the same network look for the faster way while they already flow: BeamOver tries the direct link (or the network) for a second and stays where it is faster.
- **Two Apple devices** without a shared network send files over a direct Wi‑Fi link (the one AirDrop uses). If that doesn't work, only Bluetooth is left, because iOS can't open a hotspot, and for larger files BeamOver suggests AirDrop.
- **Macs** use the same network (Wi‑Fi or Ethernet), the direct Apple Wi‑Fi link and Bluetooth. With Location access they also join an Android device's Wi‑Fi for a transfer and go back to their previous network afterwards. They never open a network themselves.
- **System dialogs**: joining a hotspot shows a system confirmation dialog that apps can't avoid. Wi‑Fi Aware and the direct join to a Wi‑Fi Direct group need no dialog.

</details>

The full details, including the cost model, timeouts and what is learned, are in [docs/TECHNICAL.md](docs/TECHNICAL.md#file-routes).

## LocalSend compatibility

BeamOver understands the [LocalSend](https://localsend.org) protocol v2.0–v2.2 (LocalSend 1.9 to 1.19 and newer) in its own implementation. Devices with LocalSend on the same Wi‑Fi appear under **Nearby**, marked with the LocalSend logo, and you can send to them and receive from them on every platform, share sheets included.

<details>
<summary><b>Details and limits</b></summary>
<br>

- **Send and receive**: LocalSend devices on the same Wi‑Fi appear under **Nearby** next to BeamOver devices, marked with the LocalSend logo. Send them text (without formatting) or files, with progress and cancel. If a device requires a PIN, BeamOver asks for it. Incoming texts and files follow the same receiving rules as BeamOver's own. A LocalSend device is only accepted automatically as a trusted device if it proved its identity with its certificate: always on Android, on Apple devices only in builds with `BEAMOVER_LOCALSEND_CLIENT_CERTS` (see [Build and signing](docs/TECHNICAL.md#localsend-client-certificates-optional)); otherwise you're asked (or it is accepted with *Everyone*).
- **Share sheets**: on iOS and macOS, LocalSend devices are listed in BeamOver's share sheet too.
- **Settings**: a "Compatible with LocalSend" switch (on by default) and an optional PIN for receiving.
- **Next to the official app on Mac**: if the official LocalSend app is running, it receives for the Mac, and BeamOver stays quiet (no server, no announcements) so your Mac doesn't appear twice in other lists. BeamOver still sends to LocalSend devices. When LocalSend quits, BeamOver takes over receiving; when it starts again, BeamOver steps back immediately and only finishes a file it is just receiving.
- **Next to the official app on Android**: if the LocalSend app is installed, it keeps LocalSend's usual port and BeamOver uses another one, so both can receive. Devices that only look on the usual port find the LocalSend app, not BeamOver.
- **Limits**: only on the same network, IPv4 only, and not on guest networks with client isolation. "Share via link" (download in the browser) isn't offered. On iOS, LocalSend runs only while BeamOver is in the foreground and on a regular Wi‑Fi or Ethernet network. More in [docs/TECHNICAL.md](docs/TECHNICAL.md#localsend).

</details>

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

<details>
<summary><b>Show the list</b></summary>
<br>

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

</details>

The iOS and macOS apps use system frameworks (SwiftUI, Core Bluetooth, Network, Security …), SF Symbols and BeamOver's shared Kotlin core, which brings Kotlin's standard library and kotlinx.serialization along, and no other third-party packages. Versions are in [gradle/libs.versions.toml](gradle/libs.versions.toml). [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) says which app contains what, with the full license texts; the apps show it under *Open-source licenses*.

## Contributing and translations

[Issues](https://github.com/HansHolz09/BeamOver/issues) and [pull requests](https://github.com/HansHolz09/BeamOver/pulls) are welcome. Translations live in:

- **Android**: `androidApp/src/main/res/values/strings.xml` (English) and `values-<language>/strings.xml`
- **iOS and macOS**: the String Catalogs `iosApp/Shared/Localizable.xcstrings`, `iosApp/BeamOverControls/Localizable.xcstrings`, the per-target `InfoPlist.xcstrings` and `iosApp/BeamOverMac/ServicesMenu.xcstrings`

How to add a new language is described in [docs/TECHNICAL.md](docs/TECHNICAL.md#translations).

## License

BeamOver is licensed under the [Apache License 2.0](LICENSE). Third-party works that BeamOver contains or uses are listed with their license texts in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
