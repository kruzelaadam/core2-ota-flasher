# Suunto Core 2 Flasher II

Android OTA flasher for the Suunto Core 2 (Explorer A) only, built to the HowToFlash spec:
a **fail-closed, byte-exact courier**. It checks everything offline before it touches
the radio and sends every part exactly as the pre-flight saw it. Do not use it with any
other watch.

> Part of a three-project set: [core2-corium](https://github.com/kruzelaadam/core2-corium) builds a modified Application `.bin` from your own official image,
> [core2-emulator](https://github.com/kruzelaadam/core2-emulator) lets you try it first, and this app flashes it to the watch.
> A step-by-step path is in the [root README](../README.md#quick-guide-from-source-to-watch).

## Status

Fully working: tested end to end on a Suunto Core 2 (Explorer A). The watch downloaded the
package, installed it and the read-back confirmed the offered version (S7 SUCCESS). The package
engine is covered by JVM tests against the official 1.14.2 and 1.13.44 packages.

> **No warranty, no liability.** You use this tool entirely at your own risk. The authors are
> not responsible for bricked, damaged or destroyed watches or any other hardware, lost data or
> lost warranty. Flashing firmware, official or modified, can make the watch unusable.

<p align="center"><img src="docs/screenshot.png" alt="Suunto Core 2 Flasher II" width="320"></p>

## Features

**Firmware source**
- Official firmware list read from Suunto's catalog at every start, cached on the phone, with a
  built-in fallback list when Suunto cannot be reached (or no catalog key is set).
- Version picker with release dates and a *downloaded* marker; one tap download.
- Every download is verified before use: known SHA-256 for 1.14.2 and 1.13.44, otherwise the
  package must parse and contain the Application version the catalog promises. Stored packages
  are re-checked on every use and deleted when corrupt.

**Three ways to flash**
- **Modified Application**: choose your `.bin`; the app builds the package from the official
  version (Bootloaders and Bluetooth untouched).
- **Flash original firmware**: sends Suunto's official firmware under a higher offered
  version, e.g. to go back to stock after a mod.
- **Custom ZIP**: sends your own complete package unchanged, after it passes the pre-flight.

**Package builder**
- Accepts a sealed image (used unchanged) or a body without trailer (the app writes the end
  address at `0x24` and the CRC-32 trailer, once).
- Optional 4-byte `0xFF` padding when the image would have the same length as the official one.
- Offered version defaults to one patch above the official version; editable in *Expert mode*.
- Reproducible STORED ZIP in the official entry order; **Save ZIP** exports exactly what will
  be sent.

**Offline pre-flight (nothing is sent unless it passes)**
- ZIP structure: root-only entries, no duplicates, no data descriptors, local headers equal to
  the central directory, JSON last, order equal to `firmwares[]`.
- JSON: allowed keys only, types 0–3 exactly once, `size` and `crc32` equal to the bytes.
- Bootloaders and Bluetooth byte-identical to the official package; Bluetooth checked as an
  MCUboot image.
- Application: magic, load address, end address, CRC trailer and residue, nothing after the
  trailer, version word unchanged, length different from the official image, offered version
  higher than the official one.

**Safe transport**
- Lists bonded Core 2 watches; asks for Bluetooth permission and to turn Bluetooth on.
- *Link guard*: detects the Suunto app (or another known client) holding the *Nearby devices*
  permission, blocks flashing and opens its settings; before connecting and after every drop
  it checks that no other app keeps the Bluetooth link up.
- Byte-exact courier: every read the watch makes is answered with an exact slice of the
  verified package; reads that would resume from bytes this run never sent are refused.
- Reconnects the way the stock app does; radio (Bluetooth) DFU over mcumgr when the watch asks
  for it.
- Runs as a foreground service with a notification while flashing.

**Progress and results**
- Stages S0–S7 with live status, per-part read progress, progress reported by the watch and
  radio DFU state.
- Success only when the watch reports the offered version afterwards; otherwise NOT CONFIRMED
  or ERROR with the reason.
- Full communication log on the phone; **Copy comm log** appears (in red) when something fails.

**Clean interface**
- Advanced inputs under *Expert mode*; package contents, pre-flight report and engine details
  in collapsible sections.
- Confirmation screen with a summary of the watch, firmware and offered version before
  anything is sent.

## Using the app

1. **Watch**: pick the bonded Core 2 (shown by serial number). Flashing stays blocked while
   another app (the Suunto app) holds the *Nearby devices* permission, see below.
2. **Choose firmware**: pick an official version from Suunto's catalog (refreshed at start)
   and download it. Its SHA-256 is checked, or for unknown versions its contents. Then either
   - leave both options off and pick a modified Application `.bin` in step 3,
   - turn on **Flash original firmware** to send the official firmware under a higher
     version (the Application gets 4 bytes of 0xFF padding and a new CRC, because the watch
     ignores an Application with the same length as the installed one), or
   - pick a **Custom ZIP**: a complete package that is sent unchanged.
3. **Modified Application**: choose the `.bin`. *Expert mode* holds the input form
   (sealed image or body without trailer), the padding option and the offered version
   (default: one patch above the official version).
4. **Build and Verify (S0)**: builds the package and runs the pre-flight against the
   official firmware. Nothing is sent unless it passes.
5. **Flash (S1–S7)**.

## Preparing a modified Application (.bin)

The Core 2 firmware package has four parts: Bootloader 1 (type 0), Bootloader 2 (type 1),
Application (type 2) and the Bluetooth radio image (type 3), plus `firmwareDescription.json`.
A mod changes **only the Application**. The flasher takes the other three parts byte for byte
from the official package you pick in step 2.

1. **Start from the official Application of the version you pick in step 2.** Take
   `Application_vX.Y.Z.bin` out of the official ZIP of that version (the app shows its file
   name, e.g. `Explorer-fw_1.14.2-A-5174928.zip`). Your mod must be built on exactly this file: the pre-flight compares everything else
   against it.
2. **Patch the code, nothing else in the header.** The Application is an Epson S1C31 image
   with a 64-byte header:

   | Offset | Value | Rule |
   |---|---|---|
   | `0x1C`, `0x28` | magic `0xDA11C10C` | must stay |
   | `0x20` | load address `0x00012000` | must stay |
   | `0x24` | end address = `0x12000 + length − 4` | written by the flasher in *Body* mode |
   | `0x34` | version word | **must stay as in the official image** |
   | last 4 B | CRC-32 trailer (little endian) of everything before it | written by the flasher in *Body* mode |

   Do not raise the version inside the binary (`0x34`, and in 1.14.2 also the copies at
   `0xC330` and `0x3003A`). The watch reports the version from the binary; if you raise it,
   later official updates are no longer offered. The higher version the watch needs to accept
   the update is only *offered* in the package JSON, which the flasher does for you.
3. **The length must differ from the official Application.** Every sealed Epson image has the
   same CRC-32 residue (`0x2144DF1C`), so an image with the same length as the installed one
   looks identical to the watch and it reads nothing. If your patch keeps the length, use
   *Body* mode with the 4-byte padding option (Expert mode), or make the image longer yourself.
   Nothing may follow the CRC trailer.
4. **Pick the form in Expert mode:**
   - **Sealed image** (default): the `.bin` is complete and ends with a valid CRC trailer, and
     `0x24` already points at that trailer. It is sent unchanged. Use this when your tool
     seals its output.
   - **Body without trailer**: the `.bin` is your patched image *without* the last 4 bytes.
     The flasher writes `0x24`, appends the CRC trailer and, if you allow it, first appends
     4 bytes of `0xFF` when the length would match the official image. This is the easiest
     path for a hex-edited file: take the official `.bin`, drop its last 4 bytes, patch, choose
     *Body*.
5. **Offered version** (Expert mode): defaults to one patch above the official version, for
   example 1.14.3 on a 1.14.2 base. The watch only takes an update whose offered version is
   higher than what it runs. If the watch has already downloaded part of a different image
   under that version, offer the next one (1.14.4): the flasher stops when the watch asks to
   resume from bytes this run did not send.

Then press **Build and verify**. The flasher builds a STORED ZIP in the official entry order
(the four parts, then the JSON), sets the type 2 `version`, `size`, `crc32` and
`package_version`, and runs the full pre-flight. **Save ZIP** keeps a copy of exactly what will
be sent.

## Preparing a custom ZIP

Use *Custom ZIP* only for a complete package you built yourself. It is sent unchanged, so it
must already pass every check of the pre-flight against the official version selected in
step 2:

- only files in the ZIP root, no folders, no duplicate names, STORED or DEFLATE, no data
  descriptors, local headers equal to the central directory;
- exactly five entries: the four parts and `firmwareDescription.json`, the JSON **last**, the
  parts in the same order as `firmwares[]`;
- `firmwareDescription.json`: UTF-8, only the keys of the official file, every `type` 0–3
  exactly once, each `size` and `crc32` (unsigned) matching the file bytes;
- Bootloader 1, Bootloader 2 and Bluetooth byte-identical to the official package, with the
  same JSON rows;
- the Application sealed as described above (magic, load address, `0x24`, trailer, residue,
  nothing after the trailer), `0x34` equal to the official image, length different from it;
- type 2 `version` and `meta.package_version` equal, in X.Y.Z form and higher than the
  official version.

The easiest way to get such a ZIP is to let the app build it (steps 3–4) and use **Save ZIP**.

## Flashing

- Pair the watch in Android's Bluetooth settings. Keep the Suunto app installed (the flasher
  uses its `libmds`), but turn off its **Nearby devices** permission: force stop alone does not
  keep it off the Bluetooth link. Uninstall older builds of this flasher.
- Watch charged to about 25 % or more, awake, next to the phone. Confirm the update on the
  watch and keep the app open until S7 shows the result.
- Success means the watch reported the offered version afterwards. *About* on the watch still
  shows the version from the binary (the official one), which is expected.
- On an error, **Copy comm log** puts the full communication log on the clipboard.

## Layout

| Path | What |
|---|---|
| `app/src/main/java/.../pkg/` | **Package engine** (plain Kotlin, no Android): `Epson` (header, seal §3.3), `RawZip` (reads local headers, writes STORED), `OtaPackage`, `PackageBuilder` (§3.4, incl. `buildOriginal`), `Preflight` (§4) → `VerifiedPackage` |
| `app/src/main/java/.../catalog/` | Official firmware list and downloads (`FirmwareCatalog`), verified before use |
| `app/src/main/java/.../transport/` | **Transport engine**: `TransportProfile` (every wire constant, tagged `[REFERENCE]` / `[FLASHER]` / `[ZACHYTIT]`), `SuuntoPullTransport` (stock pull protocol), MDS/BLE layer (`MdsBridge`, `ble/`, see *Connection handling*) and `BluetoothDfu` (mcumgr) |
| `app/src/main/java/.../flash/FlashStateMachine.kt` | S0–S7 (§8) |
| `app/src/test/` | JVM tests against the official 1.14.2 / 1.13.44 packages and a Corium 1.0.0 build. The firmware ZIPs are not in git: put them in `app/src/test/resources/` yourself |

The transport only accepts a `VerifiedPackage`, which only `Preflight` creates.

## Build

Needs JDK 17–21, Android SDK 35 and the Movesense MDS library, which is not committed:

```bash
bash scripts/fetch_mds_aar.sh            # from the repository root
mkdir -p android-ota-flasher-2/app/libs
cp android-ota-flasher/app/libs/mdslib-3.33.7-release.aar android-ota-flasher-2/app/libs/
cp android-ota-flasher-2/local.properties.example android-ota-flasher-2/local.properties
# set sdk.dir, and SUUNTO_APPKEY if you want the live catalog
cd android-ota-flasher-2
./gradlew testDebugUnitTest assembleDebug
```

No firmware, key or Suunto library is shipped. At runtime the app loads `libmds.so` from the
Suunto app installed on the phone, so that app has to stay installed.

On Windows with a cp1250 code page the unit-test JVM cannot load classes from a path with
non-ASCII characters; build from an ASCII path (e.g. `subst W: <repo>`).

## Connection handling

Since 2.0.2 the MDS/BLE layer answers libmds the way the stock Suunto app does
(Suunto 6.16.6: `NgBleManager`, `WatchConnector`, `ReconnectState`, `NordicOtaModel`):

- When libmds drops the route (`disconnectCb`, e.g. the watch says HELLO again right after it
  accepted the offer), GATT is closed and libmds gets `bypassDisconnect` +
  `disconnectCompleted(wb, true)`. The Movesense BleManager never confirmed it, so the native
  route stayed DISCONNECTING and the next connect got no HELLO (2.0.0 log: 20× 502).
- The watch counts as connected once libmds registers it itself (`MDS/ConnectedDevices` POST
  201 with `Connection`) and `/Info` answers. The app no longer POSTs ConnectedDevices.
- Device triples are `[handle, serial, BLE name]`, as stock builds them.
- BleManager's hidden 3 s auto-reconnect is off. The transport reconnects 4 s after a loss,
  waits up to 45 s for the registration, then subscribes Nordic/Request and PUTs Version/Info
  again, which stock also does on every connect.
- The comm log is append-only. The logcat mirror reads every tag of the process, so native
  DeviceConnector lines end up in the log too.

## Other apps on the link (2.0.3)

Android shares one LE link between every app connected to the watch, and the watch cannot tell
their Whiteboard clients apart. The 2.0.2 log showed a second client on the link even though the
Suunto app had been force-stopped:

- responses to request ids this libmds never sent;
- a HELLO_ACK about 4.8 s after every handshake, on which libmds dropped its route;
- READ answers from somebody else while the flasher was reconnecting: the watch started at
  offset 6000 and jumped from 8250 to 8700.

Force stop does not hold the Suunto app. Its notification listener (`AncsService`) shares the
`:suuntoconnectivity` process with `SuuntoConnectivityService`, and the app also has a
`CompanionDeviceService`. The system binds both again on its own. So `LinkGuard`:

- blocks the flash while the Suunto app (or an older `cz.core2ota` build) holds
  BLUETOOTH_CONNECT. The user revokes *Nearby devices*. The app stays installed, because the
  flasher loads `libmds.so` from its APK;
- before the first connect and after every drop, requires the LE link to go down once the
  flasher is off it (`getConnectedDevices(GATT)` is system-wide). A link that stays up belongs to
  another app and stops the run.

`ReadGuard` refuses any READ whose offset lies past bytes this run has not sent. That covers
a resume of an earlier download and a jump after a reconnect. All sealed Epson images share the
CRC32 residue, so Version/Info cannot tell two images of the same size and version apart.
Offering a version the watch has not seen yet makes it start again from 0.

## Behaviour the spec leaves open

- **S5/S6** (activate, reboot) are done by the watch in the stock pull flow; the app observes
  `PROGRESS 100`, it has no opcode to command them.
- **I7** without a verify opcode: every READ answer is an exact slice of the verified bytes,
  and after `PROGRESS 100` every part the watch read must have been read whole, Application
  included, or the run fails.
- **S2** reads the installed version from `/Info` (exact field `[ZACHYTIT]`, highest X.Y.Z
  candidate taken). Unknown version, BASE ≠ installed, or offer ≤ installed: stop.
- **S7** succeeds only when the read-back equals the offered version. The Application keeps
  `@0x34` = BASE, so if the watch reports the image's own version the result is shown as
  NOT CONFIRMED even when the write worked.
- **MCUboot** confirm follows stock mcumgr `TEST_AND_CONFIRM` (confirm after the radio
  rebooted into the new image). With an unchanged Bluetooth part the watch normally never
  asks for the radio DFU.
- `failReason` values are shown raw; their mapping (e.g. 002C.03) is `[ZACHYTIT]`.
