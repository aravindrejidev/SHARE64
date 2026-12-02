# SHARE64 architecture

This page explains how SHARE64 is put together: the modules, how devices find each other, the wire
protocol the two apps speak, the "Share with anyone" web mode, and the file picker the TV app brings
along. It is written for people who want to read, build or extend the code.

- [Big picture](#big-picture)
- [Modules](#modules)
- [Discovery and connecting](#discovery-and-connecting)
- [Identity and trust](#identity-and-trust)
- [Wire protocol v2](#wire-protocol-v2)
- [Network awareness](#network-awareness)
- [Share with anyone (web mode)](#share-with-anyone-web-mode)
- [The TV file picker](#the-tv-file-picker)
- [Text and links](#text-and-links)
- [Debug report](#debug-report)
- [Updates and release notes](#updates-and-release-notes)
- [Tests and CI](#tests-and-ci)
- [Security notes](#security-notes)

## Big picture

Two devices on the same network. One **sends**, one **receives**. Nothing goes through a server.

```mermaid
flowchart LR
    subgraph Sender
      SUI[UI] --> SN[Share64Node] --> SE[C++ engine]
    end
    subgraph Receiver
      RE[C++ engine] --> RN[Share64Node] --> RUI[UI]
    end
    SE == "raw TCP, SHARE64 wire protocol v1" ==> RE
    SN -. "DNS-SD (NSD) discovery, QR, manual address" .- RN
```

Every device runs both roles: it listens on a TCP port (default `52364`) so others can send to it, and
it can open a connection to send. Discovery only tells a device *where* the others are.

## Modules

```
app-mobile ─┐
            ├─► core-app ─► core-network ─► core-cpp (C++ engine + JNI)
app-tv ─────┘
```

| Module | What lives there |
|---|---|
| `core-cpp` | The C++17 transfer engine (`src/main/cpp`) and its Kotlin wrapper (`TransferEngine`, `TransferEvent`, `NativeCrypto`). Sockets, the encrypted handshake and record layer (`secure.cpp`, on Monocypher), framing, chunking, SHA-256 (ARMv8 crypto instructions on `arm64-v8a`), resume store, worker threads. Builds as a shared library for Android and as a plain static library for host tests. |
| `core-network` | Everything about *finding and reaching* other devices, in Kotlin: `Share64Node` (owns the engine, the peer list and the transfer list), `DeviceIdentity`, `PairedDevices`, `DiscoveryManager` (DNS-SD), `SubnetScanner`, `HandshakeProbe`, `NetworkWatcher`, `NetworkProfile`, `QrPayload`/`QrCode`, and the `web/` package (HTTP server for "Share with anyone"). |
| `core-app` | Code shared by both apps that needs Android: `ShareService` (foreground service), `ShareRuntime`, `AppSettings`, notifications, the in-app updater, `WebShareHost`, `WebDownloader`, received-file export, and the TV picker's helpers (`FileBrowser`, `StorageAccess`). |
| `app-mobile` | Phone UI: Jetpack Compose, Material 3 Expressive, touch. |
| `app-tv` | TV UI: Compose, D-pad focus, 10-foot layout, built-in file picker. |

The two apps share one application id (`com.share64.app`); a device installs the phone or the TV
build, never both.

### Phone screens

The phone app has two tabs behind a floating bar: **Send** (the files you picked, then the nearby
devices) and **Receive** (this device's name with the sharing switch, the **Scan QR code** button and
the devices waiting for an answer). The Settings button stays at the top of both. The QR code opens as a
bottom sheet from Send with a switch for its two uses: *Via SHARE64* (this device's pairing code) and
*Share with anyone* (the web-mode link). Scanning happens on its own screen, reached from Receive; it
understands both kinds of codes.

### Process model

`ShareService` is a foreground service that owns the one `Share64Node`. The UIs never create a node;
they observe `ShareRuntime.node` (a `StateFlow`) and render its flows (`peers`, `transfers`,
`discoveryStatus`, `localAddresses`, `listeningPort`). That is why the UI can disappear and transfers
keep running, and why a UI keeps working while the node restarts after a setting changes.

The engine reports progress from its own throttled reporter thread; the JNI bridge turns those events
into Kotlin flows, so the streaming loop never waits for the UI.

## Discovery and connecting

There are three ways to learn about another device. All of them end in the same place: an address and
a port, plus the **device id** of whoever should be there. The id is a hash of the device's public key, so
the connection itself checks that the right device answered (see [Identity and trust](#identity-and-trust)).

### 1. DNS-SD (automatic)

Each device registers an NSD service of type `_share64._tcp` and browses for the same type. The TXT
record carries four keys:

| Key | Meaning |
|---|---|
| `id` | The device id: 32 hex characters, a hash of the device's public key |
| `n` | Display name, sanitised, at most 48 characters / 96 bytes of UTF-8 |
| `t` | Device type: `p` phone, `t` TV, `o` other |
| `v` | Protocol version (currently `2`) |

Records that are not well-formed are ignored. Anyone can broadcast any name, so the name is only a
label; the id is what the handshake verifies.

### 2. Subnet sweep and liveness probes

DNS-SD is often blocked or flaky on phone hotspots and USB tethering, so on those networks
(`NetworkKind.isHotspotLike`) SHARE64 also sweeps the subnet and probes known peers regularly. A probe is
the first half of the real handshake, done by the native engine (`probe_peer`): it learns the other
device's id and name, then disconnects. It reveals nothing about this device. Anything that does not
complete it is not treated as a SHARE64 device.

### 3. QR code or typed address

A device can show a QR code (Send, then Use QR code); another device scans it (Receive, then Scan QR code).
The text inside is:

```
share64://c?v=2&i=<device id>&n=<name>&t=<p|t|o>&p=<port>&a=<ip>,<ip>&s=<pairing secret>
```

- `i` is the device id (32 hex characters); the scanner refuses any device whose key does not hash to it.
- `s` is a random 16-byte **pairing secret** (URL-safe base64) that exists only while the code is on screen.
  A scanner that proves it knows the secret becomes a paired device (see below).
- At most 4 addresses, **private IPv4 only** (10/8, 172.16/12, 192.168/16). The scanner tries all of
  them and keeps the one that answers, so a code can never point the app at a host on the internet.
- Unknown fields are ignored, so later versions can add to it. A code with a higher `v` than the app
  understands is reported as "newer version", and a version 1 code (from a plain-TCP device) as "old".
- The TV has no camera, so it only *shows* its code.

A typed address (`ip` or `ip:port`) is checked with the same handshake before it is added; with no id to
compare against, it can only learn who answered, not prove it.

## Identity and trust

Every device has one **identity key**: 32 random bytes, generated on first start and kept in the app's
private storage (excluded from backups). Its **device id** is the first 128 bits of a keyed BLAKE2b hash
of the matching X25519 public key. Because the id commits to the key, nobody can claim someone else's id
without their private key.

Two levels of trust follow from that:

- **Verified identity, every time.** When a device is reached through DNS-SD or a QR code, we know the id
  it must have, and the handshake fails (`Auth`, never retried) if the key that answers hashes to
  anything else. This stops a device on the network from pretending to be one you already know.
- **Paired devices.** A device becomes *paired* when it scans this device's QR code and proves it knows
  the code's secret (or when we scan theirs). Both sides then remember each other's id. A paired device is
  reported as trusted, and files from it can be accepted without asking (a setting, off by default).
  Unpaired devices are still encrypted and identity-checked, but every offer is shown as "Not paired".

The pairing secret lives only while the QR code is on screen. It lapses after ten minutes, when the
code is closed, and is replaced after each successful pairing, so a photographed code stops working.

## Wire protocol v2

Raw TCP, **little-endian**. The sender connects to the receiver's listening port.

### Handshake

A three-message authenticated key exchange, a **Noise XX-style** pattern built from Monocypher's
primitives (X25519, XChaCha20-Poly1305, BLAKE2b). It is Noise-*style*, not wire-compatible with standard
Noise (which uses a different AEAD nonce layout).

```
-> e
<- e, ee, s, es        (+ encrypted payload: caps, device name)
-> s, se               (+ encrypted payload: caps, device name, optional pairing proof)
```

- Both sides prove possession of their static key; each learns the other's public key and id. Fresh
  ephemeral keys give forward secrecy.
- The payloads (device names, the pairing proof) are encrypted. A passive observer sees only public
  ephemeral keys.
- The **pairing proof** is a BLAKE2b MAC, keyed with the pairing secret from the QR code, over the
  handshake hash. It is sent only inside the encrypted third message and is bound to this exact handshake,
  so it cannot be replayed.
- A public key that makes the Diffie-Hellman result all zero (a low-order point) is refused.
- The handshake messages are the only frames sent in the clear. They use the ordinary 16-byte header
  below with types `Hs1`, `Hs2`, `Hs3` and protocol version 2.
- A version 1 device that sends its old plain `Hello` gets a readable *"Update SHARE64 on this device"*
  rejection in version 1 framing, and a version 2 device talking to a version 1 one simply sees the
  connection close. There is no fallback to plain TCP, on purpose: it would allow a downgrade attack.

After the third message both sides derive two traffic keys (one per direction) and switch to records.

### Records

Everything after the handshake, in both directions, is a stream of encrypted records:

```
length u32 (ciphertext + tag)  |  XChaCha20-Poly1305 ciphertext (up to 64 KiB)  |  tag (16 bytes)
```

The length is authenticated as additional data. Records use Monocypher's streaming AEAD, which
ratchets the key after every record, so a record cannot be replayed, reordered, dropped or altered
without the next tag failing. Any such failure ends the connection as an integrity error (`HashMismatch`),
which the sender treats like any damaged transfer: reconnect and resume.

### Frame header (16 bytes)

What the records carry (and, for `Hs1`..`Hs3`, what goes on the wire directly):

| Offset | Size | Field | Notes |
|---|---|---|---|
| 0 | 4 | `magic` | `0x34365348` (bytes `48 53 36 34` on the wire) |
| 4 | 1 | `version` | `2` |
| 5 | 1 | `type` | see below |
| 6 | 2 | `flags` | reserved, `0` |
| 8 | 4 | `length` | payload bytes that follow |
| 12 | 4 | `aux` | chunk index for `Chunk` and `Ack`, otherwise `0` |

Control frames (everything except `Chunk`) are limited to 2048 bytes. A `str` is a `u16` byte length
followed by UTF-8 bytes.

### Message types

| Type | Name | Direction | Payload |
|---|---|---|---|
| 0x20 | `Hs1` | sender to receiver | ephemeral public key (32 bytes) |
| 0x21 | `Hs2` | receiver to sender | ephemeral key, encrypted static key and payload |
| 0x22 | `Hs3` | sender to receiver | encrypted static key and payload |
| 3 | `Offer` | sender to receiver | `id u64`, `size u64`, `chunk u32`, `mtime_ms i64`, `name str` |
| 4 | `Accept` | receiver to sender | `id u64`, `resume_chunk u64` |
| 5 | `Reject` | receiver to sender | `code u32`, `message str` |
| 6 | `Chunk` | sender to receiver | `aux` = chunk index; payload = data bytes followed by `SHA-256(data)` |
| 7 | `Ack` | receiver to sender | `aux` = chunk index (verified and on disk, in order) |
| 8 | `Done` | receiver to sender | 32-byte root hash |
| 9 | `Error` | either | `code u32`, `message str` |

(Types 1 and 2, `Hello` and `HelloAck`, belonged to version 1 and are only recognised so an old device
can be told to update.)

### One transfer

```mermaid
sequenceDiagram
    participant S as Sender
    participant R as Receiver
    S->>R: Hs1
    R->>S: Hs2
    S->>R: Hs3
    Note over S,R: encrypted from here on
    S->>R: Offer (id, size, chunk, mtime, name)
    Note over R: person taps Accept (or auto-accept)
    R->>S: Accept (id, resume_chunk)
    loop every chunk from resume_chunk, up to 4 in flight
        S->>R: Chunk (data + SHA-256)
        R->>S: Ack (index)
    end
    R->>S: Done (root hash)
```

- **Chunks.** The sender decides the chunk size (default 2 MB, maximum 16 MB); the receiver follows
  the offer. At most `2^22` chunks per file. Up to 4 chunks are in flight at once (the window).
- **Verification.** The encrypted channel already guarantees nothing was altered in transit. Every chunk
  still carries its SHA-256, which the receiver checks before writing and acknowledging, because the hashes
  are what the resume store and the final check are built on. The root hash in `Done` is the SHA-256 over all
  chunk hashes, so both sides can confirm the whole file without a second pass over the data.
- **Transfer id.** Deterministic: the first 8 bytes of `SHA-256(name 0x00 size 0x00 mtime_ms 0x00 peer)`,
  read as a little-endian `u64` (never 0), where *peer* is the other device's id when known. Sending the
  same file to the same device again therefore resumes, even after an app restart.
- **Resume.** The receiver keeps `.share64/<id>.part` and `.share64/<id>.meta` next to the target
  folder. The `.meta` file is a 64-byte header (magic, version, id, size, chunk size, committed chunks)
  followed by one 32-byte hash per chunk. `Accept.resume_chunk` is the number of chunks already
  committed; the sender continues from exactly there. If a `Done` frame is lost, a re-offer inside a
  10-minute window is answered from the metadata.
- **Dropped connections.** TCP keep-alive is tuned tight (idle 3 s, probe every 1 s, 3 probes), so a
  vanished Wi-Fi link is noticed in a few seconds (these are the engine's defaults). The sender then
  retries and waits for the network to come back (up to 30 minutes by default) and resumes.
- **Rejecting.** `Reject` carries a numeric code and a short message, for example when the person taps
  Decline.

### Versioning

`version` in the header and `v` in the TXT record are both `2`. A peer that sends another version is
refused at the first frame. The `caps` fields in the handshake payloads are there for optional features,
so they can be added without changing the layout of existing messages.

## Network awareness

`NetworkProfile` classifies each private IPv4 address of the device: Wi-Fi, Ethernet, a phone hotspot
it has joined, its own hotspot, USB tethering, or "other local network". Known hotspot gateway
addresses (`192.168.43.1`, `172.20.10.1`, `192.168.49.1`, `192.168.137.1`) are recognised.
`NetworkWatcher` reports the current network and every change to `DiscoveryManager`, which uses it to
keep the registered service and the peer list in step with the network. On hotspot-like networks
discovery adds the subnet sweep described above.

## Share with anyone (web mode)

For people who do not have SHARE64. The host picks files and shows a QR code; any phone camera opens
a page in the browser, and a SHARE64 user who scans it in the app downloads through the app instead.
Only the sending side exists (no upload from the browser).

The host runs a small HTTP server (`WebShareServer`, plain sockets, no third-party library) for the
lifetime of the session. The address is:

```
http://<private ip>:<port>/s/<token>/
```

`token` is 12 random alphanumeric characters. The default port is `8080`; if it is taken the next
free ones are tried. SHARE64 apps also accept `share64://w?u=<url-encoded address>`, which the web page's
"Open in SHARE64" button uses.

| Request | What it does |
|---|---|
| `GET /s/<token>/` | The download page (one self-contained HTML document). |
| `POST /s/<token>/access` | A device asks to get in. Form field `label` names it. Answers JSON with `state` (`pending`, `approved`, `denied`, `full`, `none`) and sets a cookie that identifies the device. |
| `GET /s/<token>/manifest.json` | The file list (`id`, `name`, `size`, `mime`). Approved devices only. |
| `GET /s/<token>/f/<id>` | One file. Supports `Range` and `HEAD`, so downloads resume. Approved devices only. |
| `GET /s/<token>/zip` | All files as one streamed ZIP (compression switched off, since media is already compressed). Approved devices only. |

Access rules:

- The host **approves each new device** (Allow / Decline), unless "Let new devices in automatically"
  is on. Approval is tied to the cookie.
- Only loopback and private-network addresses are served at all.
- Limits: 8 devices per session, 3 per IP address, 32 simultaneous connections. A device that keeps
  guessing tokens is throttled (HTTP 429).
- The session ends after 30 minutes without a request or running download, or when the host taps Stop.
- The page is **not encrypted** (plain HTTP on the LAN). The token and the approval step are what keep
  strangers out, so approve only people you know.

Both the phone and the TV can host a session: the UI starts it through `WebShareHost`, which keeps it
alive through the foreground service. In the app, `WebDownloader` is the receiving side for scanned
links; it downloads with resume and saves through the same exporter as normal transfers.

## The TV file picker

Many TVs and Fire TV boxes ship without a system file picker, so `ACTION_OPEN_DOCUMENT` has nothing to
answer it. The TV app therefore browses storage itself.

- **`FileBrowser`** (`core-app`, pure JVM, unit-tested): lists a folder (folders first, then files, A to
  Z ignoring case, dot-files hidden), works out the parent folder without ever climbing out of a
  storage, and builds breadcrumb labels.
- **`StorageAccess`** (`core-app`): the permission check, the way to ask for it, and the list of
  places to start from (internal storage, USB drives and SD cards, plus shortcuts such as Downloads).
- **`TvFilePicker`** (`app-tv`): the D-pad UI. OK opens a folder or ticks a file, Back goes up one
  folder, Right moves to the panel with the Send / Share button.

Permissions by Android version:

| Android | What the TV app needs |
|---|---|
| 11 and newer | "All files access" (`MANAGE_EXTERNAL_STORAGE`), switched on in Settings |
| 7 to 10 | `READ_EXTERNAL_STORAGE`, asked at runtime (plus `requestLegacyExternalStorage` on 10) |

When access cannot be granted, the TV offers the system picker if the TV has one. The picker only ever
reads the files that were ticked; they are sent through the same engine (or web share) as files from the
phone, using `file://` URIs that stay inside the app.

## Text and links

A short text or link travels as a tiny file with a reserved name, `SHARE64-text-<8 hex>.s64txt`, so it uses
the same encrypted, verified path as any file and needs no protocol change. `TextNotes` makes and recognises
the names and decodes the bytes as strict UTF-8 (at most 64 KB). When a completed receive matches, the service
reads the text, **deletes the file** and publishes a `ReceivedNote` in `ShareRuntime.notes` instead of saving it
to Downloads; the Receive screen shows it as plain text with Copy and Open link. Notes are also kept on disk
(`NoteStore`, one small file each in the app's private storage) until dismissed, so a text is not lost if the system
stops the app, and at most 20 are kept. Only `http` and `https` links
are offered, and nothing is ever opened without a tap. A file with a note name but a size over the limit is
treated as an ordinary file. On the sending side the text is written to a file in the app's cache (`OutgoingFiles.fromText`)
and joins the selection like any file.

## Debug report

`DebugReport` builds the text behind Settings, *Share debug log*: versions, settings, what the app sees on the
network, how each transfer ended (state, error code, attempts, bytes) and the last 400 lines of the app's own
log. It leaves out file names, device names and keys, shortens IPv4 addresses to their network part
(`192.168.x.x`), and hides MAC addresses, full device ids and file paths in the log. It is shared through the
system share sheet as plain text.

## Updates and release notes

`UpdateManager` (in `core-app`) asks the GitHub Releases API for the latest release, picks the APK that
matches the device's CPU, checks its size and SHA-256 against `SHA256SUMS.txt`, and hands it to the
system installer. Android itself refuses an APK that is not signed with the same key.

The "What's new" text comes from **`Release_notice.md`** in the repository root, read at the release tag
first and then from `main`. The old misspelt name `Relece_notice.md` is still read as a fallback.

## Tests and CI

| What | Where | How to run |
|---|---|---|
| C++ engine: loopback transfers, fault injection, resume | `core-cpp/src/main/cpp` | `cmake -S core-cpp/src/main/cpp -B build && cmake --build build -j && ./build/share64_host_test` |
| Same under AddressSanitizer + UBSan | `.github/workflows/engine-tests.yml` | runs on every push |
| JVM unit tests: protocol helpers, QR, web share server, updater, file browser | `core-network/src/test`, `core-app/src/test` | `./gradlew :core-network:testDebugUnitTest :core-app:testDebugUnitTest` |
| Release build (all ABIs, signing check, GitHub Release) | `.github/workflows/release.yml` | Actions, Release, Run workflow |

The release workflow runs the engine tests and the JVM unit tests before it builds anything.

## Security notes

What is protected, and what is not:

- **Protected:** file names, file contents and device names are encrypted and authenticated on the native
  transfer path. A device on the same Wi-Fi can neither read nor change a transfer, and cannot pretend to be
  a device whose id you already have (from DNS-SD or a QR code).
- **Not hidden:** that a transfer is happening (traffic volume and timing), and what a device advertises on
  DNS-SD (its name, type and id). The id is a hash, not a secret.
- **First contact is only as safe as the QR code.** Without pairing, a device is identity-checked against
  the id it advertised, but an attacker who also controls what is advertised could present their own id.
  That is why unpaired devices are labelled "Not paired" and are not accepted automatically. Pairing by QR
  closes the gap: the code is read from the other screen, not from the network.
- **"Share with anyone" is different:** the browser page is plain HTTP, so it is *not* encrypted. The
  random link token and the Allow / Decline step are what keep strangers out. Use it only on networks you
  trust.
- **Keys:** the identity key never leaves the device and is stored in the app's private, backup-excluded
  storage. Hardware-backed storage (Android Keystore) would be a further step.
- The crypto is [Monocypher](https://monocypher.org) 4.0.2 (`core-cpp/src/main/cpp/third_party/monocypher`,
  unmodified), a small, audited library. SHARE64 adds only the handshake composition and the record layer.
  The composition is checked against an independent implementation (known-answer tests computed with
  Python and libsodium).
- Everything stays on the local network. The internet is used only to check GitHub for updates and to
  show the contributor list on the About screen.
- QR codes and manual addresses accept private IPv4 addresses only.
- Received file names are sanitised, and a file never overwrites an existing one (a number is added).
- "Accept files automatically" (from anyone) is off by default; "Accept from paired devices" is a separate,
  safer setting, also off by default.
