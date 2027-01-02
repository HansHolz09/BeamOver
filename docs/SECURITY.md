# How BeamOver protects transfers

Everything two BeamOver devices say to each other is end-to-end encrypted and authenticated: texts, offers, answers and file contents, over Bluetooth, the shared Wi‑Fi and every direct link. There is no unencrypted mode to fall back to. LocalSend devices are reached with LocalSend's own protocol, which this page does not describe: HTTPS, or plain HTTP with a device that has encryption switched off.

This page is complete enough to write a compatible implementation. The code is in `shared/src/commonMain/kotlin/dev/hansholz/beamover/crypto`; fixed test vectors are in the shared tests (`CryptoVectors`).

- [What it protects against](#what-it-protects-against)
- [Building blocks](#building-blocks)
- [Identity and trust](#identity-and-trust)
- [Control channel](#control-channel)
- [The six-digit code](#the-six-digit-code)
- [File streams](#file-streams)

## What it protects against

| Someone who … | can |
|---|---|
| listens to Bluetooth or the Wi‑Fi | not read texts, file names or files, not even later with a stolen device key: every connection has fresh keys |
| changes or replays data | only break the connection |
| copies the name or id of a device you trust | not pass as it: the id is derived from a key only that device has |
| sits in between at the very first contact | be exposed by the code on both screens, if you compare it |
| shares or drops something from another app on Android | not get at BeamOver's own files: `file://` paths and addresses of BeamOver's own providers are ignored (`PickedFiles.isShareable`) |

What it does **not** do:

- **First contact without comparing the code**: a man in the middle can then pass as the other device. For the receiver, comparing before *Accept* prevents it. For the sender, the code only reveals it: the attacker accepts at once, so the files may already be on their way. A text to a new device is sent without such a check.
- **Presence**: a device that is visible announces its name, its permanent id, its kind and platform to everyone nearby (the Bluetooth advertisement carries the first 8 digits of the id, the rest can be read without pairing); on the shared network also its address. Whoever connects, over Bluetooth too, learns the networks it is in and its addresses there. By the id it can be recognized again at another place and time. An observer also sees that something is transferred, when, and roughly how much.
- **Being kept busy**: handshakes are limited (see [the code](#the-six-digit-code)), so someone nearby who keeps opening them can delay others, and one who keeps changing their address can lock them out for as long as it lasts. Texts come without a question: those of devices you have neither decided about nor sent anything to call for attention at most 20 times per device and 60 times in all within ten minutes, BeamOver and LocalSend together (`TextAlerts`); further ones only show up in the history and are not copied by *Copy Received Items*.
- **Joining the sender's Wi‑Fi**: a Mac without a shared network joins the Wi‑Fi of a device it exchanges files with, and until the transfer ends all its traffic can pass through that device. Under *Everyone* it therefore asks before it does so for a device without a rule.
- **A device in the wrong hands**: whoever can use an unlocked device can use its trust.

## Building blocks

P‑256 key agreement, AES‑256‑GCM, SHA‑256, HMAC and HKDF‑SHA256. Curve and cipher come from the platform (JCA on Android, CryptoKit on Apple devices), as do all random numbers. P‑256 rather than X25519, because Android only offers the latter from API 31 on.

## Identity and trust

- Each installation creates one P‑256 key pair. Android wraps it with a key from the Android Keystore and keeps it out of backups. Apple devices keep it in the Keychain (this device only, after the first unlock), shared by the app and its share extension.
- The device id is the first 32 hex digits of `SHA-256("beamover-id" || public key)`. A device proves its id in every handshake.
- [Receiving rules](TECHNICAL.md#receiving-rules) belong to that id. On Android, an installation that was removed and set up again is a new device. Apple devices keep the key in the Keychain when the app is deleted, so it is the same device again, with the trust it had. To end that, remove it from the lists of the other devices, or erase it.
- The sender checks **before it reveals anything about itself** that the device that answers is the one that was tapped. If not, nothing is sent ("This isn't the device you chose").

## Control channel

`Noise_XX_P256_AESGCM_SHA256`: the [Noise framework](https://noiseprotocol.org/noise.html) (revision 34) with pattern XX, 65-byte uncompressed public keys and the 32-byte x coordinate as the shared secret. The prologue is `BeamOver/1`.

```
-> e                 payload: SHA-256(nI)
<- e, ee, s, es      payload: nR | PeerInfo
-> s, se             payload: nI | PeerInfo
```

`nI` and `nR` are 32 random bytes, `PeerInfo` is the JSON with id, name, platform and abilities. Any mismatch closes the connection without an explanation. The handshake has 10 s in total and 4096 bytes per message.

Afterwards every message is one frame, a sequence of segments `[u16 length][Noise message]`, whose plaintext starts with a flag (1 = last segment). Over Bluetooth, frames travel as `0xB7 | u32 length | bytes` in chunks. Over the network, each side sends `BOVR` once and then `u32 length | bytes`. All numbers are big endian.

## The six-digit code

```
code = first 8 bytes of HKDF(salt = h, ikm = nI | nR, info = "beamover code") mod 1,000,000
```

`h` is the Noise handshake hash after the second message. The first message already commits to `nI`, so nobody in between can search for keys that give the same code: each attempt succeeds with a chance of one in a million. But whoever connects knows the code after the second message, before it says who it is, and could try again and again until it gets the code it needs. So the receiver counts every handshake it answers, over all transports together, in one of two budgets per ten minutes: 9 for those that come to nothing, 60 for those of known devices and those that show the user something (a text that arrives silently because its limit is reached doesn't count as shown). Once a budget is used up, it answers one every 5 s, which leaves an attacker about 200 attempts in ten minutes, a chance of one in 5,000.

One handshake at a time may wait for its turn, others are turned away. An address with fewer failed handshakes takes the place from one with more, so a single address can't keep it.

Both sides show the code while an offer from a new device waits. If a new device carries the name of a known one, the card says so.

## File streams

Files flow over a connection of their own (TCP or Bluetooth L2CAP). Its key, 32 random bytes per transfer, travels only inside the control channel.

```
id  = first 16 bytes of HKDF(salt = "", ikm = key, info = "beamover stream id")
client -> server   "BOV1" | id | cr
server -> client   0x01 | sr | HMAC(server confirm, "server" | cr | sr)
client -> server   HMAC(client confirm, "client" | cr | sr)
```

`cr` and `sr` are 32 random bytes, new for every connection. The four keys come from `HKDF(salt = cr | sr, ikm = key)` with the infos `server confirm`, `client confirm`, `client data` and `server data`.

Then both directions are records `[u32 length][AES-256-GCM]` with at most 64 KB of plaintext (8 KB over Bluetooth). The nonce is four zero bytes and a 64-bit counter, the length is authenticated too. A receiver never stores a byte whose record was not verified. A side that gives up says why in a last record, marked by the highest bit of its length. The second highest bit marks a control record, with which two Apple devices [move a running transfer to a second connection](TECHNICAL.md#changing-the-route-while-files-flow); both bits are part of the authenticated length, so nobody can turn one kind of record into another. A stream that ends without a confirmation counts as a lost connection, never as a complete file.

**A second connection for the same transfer** uses the same `key`, but never the same record keys: each connection runs the whole handshake, with a new `cr` from one side and a new `sr` from the other, and so gets four keys of its own, one per direction for the data. Each direction counts its records from 0 and never backwards; what is sent again after a break goes out as new records of the surviving connection. So no pair of key and nonce repeats. Where the second connection leads (an address, or a random Bonjour name) travels inside the encrypted records of the first and is checked like an offer. Whoever answers there without knowing `key` fails the handshake. An accepted peer can't abuse it for endless work either: a receiver takes one invitation in 5 s, and a sender as many rewinds as there were second connections; anything beyond ends the transfer.
