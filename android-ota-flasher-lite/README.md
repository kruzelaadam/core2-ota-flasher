# Core2OTA Lite

A simple end-user app for updating the **Suunto Core 2** (Explorer A) over Bluetooth. It does two things:

- installs a **modified firmware** release from a public Google Drive folder, showing what each release changes;
- installs Suunto's **original firmware** (the latest official version) to go back to stock.

There are no debug or expert options: pick the firmware, tap **Flash**, watch the progress.
Under the hood it uses the same verified package engine and Bluetooth transport as
[Suunto Core 2 Flasher II](../android-ota-flasher-2/), which has been tested end to end on a real watch.

> **No warranty.** Use it entirely at your own risk. The authors accept no responsibility or
> liability for bricked, damaged or destroyed watches, phones or any other hardware, or for any
> other consequence. Flashing firmware, official or modified, can make the watch unusable.

> Part of a three-project set: [core2-corium](https://github.com/kruzelaadam/core2-corium) (the modified firmware),
> [core2-emulator](https://github.com/kruzelaadam/core2-emulator) (try an image before flashing) and this repository (getting it onto the watch).
> See the [root README](../README.md#the-core-2-projects).

## Features

- **Watch:** finds the paired Suunto Core 2 and shows it as `Suunto Core 2 (serial)`. With more than one paired watch you pick one.
- **Bluetooth guard:** while the Suunto app (or an older flasher) has the *Nearby devices* permission, a red notice with a button to its settings is shown and flashing is blocked. Such an app would connect to the watch during the update and break it.
- **Modified firmware:**
  - the release list is read from the configured Drive folder on every start (newest first) and cached for offline use;
  - the release notes of the selected release are shown under the picker, wrapped to the screen, with bullet lists and headings kept readable;
  - the binary is downloaded once, stored with its SHA-256 and checked again on every use.
- **Original firmware:** Suunto's latest official firmware from Suunto's own catalog, downloaded and verified.
- **Version safety:** see below. A modified Application is never combined with an official firmware of another version.
- **Progress:** five steps (connecting, checking the watch, sending with a percentage, installing, confirming the new version), a Cancel button and a clear result. The screen stays on while flashing, and a notification is shown.
- **Offered version:** always the official version + 1 patch (for example 1.14.3 for 1.14.2), so the watch accepts the update.

## Version safety

A modified Application only works together with the exact official firmware it was built on.
The app checks this at every step and refuses the release otherwise:

1. The Suunto version the modified Application is built on is read from its own header (the version word at `0x34`), not from its name.
2. If the file name has a version (`Application_v1.14.2-…`), it must agree with the header.
3. The release is packed only with the official package of exactly that version from Suunto's catalog. If Suunto's list has no such version, the release cannot be installed.
4. The official package's Application must carry the same version word. The package builder and the offline pre-flight check it again, together with the seal (magic, load and end address, CRC trailer) and that every other part is byte-identical to the official package.
5. On the watch, the app first reads the installed version. If the watch does not run that official version, nothing is sent.

## Preparing the Drive folder

The folder must be shared as *Anyone with the link*. Put one subfolder per release in it:

```
<shared folder>/
  Corium_1.2.4/
    Application_v1.14.2-corium124.bin
    Corium_1.2.4_Release_Notes.txt
  Corium_1.2.3/
    ...
```

- **`.bin`**: a finished, sealed Core 2 Application image (last 4 bytes are the CRC32 trailer; see
  [Preparing a modified Application](../android-ota-flasher-2/README.md#preparing-a-modified-application-bin)).
  Keep the version word at `0x34` of the official firmware it is built on. One `.bin` per subfolder.
- **`.txt`** (optional): release notes in UTF-8 or Windows-1252. The first line, for example
  `Corium 1.2.4 Release Notes`, gives the name shown in the app (without "Release Notes");
  without it the subfolder name is used, with `_` shown as spaces. Lines starting with `·`, `•`, `-`
  or `*` are shown as bullets, a short line followed by bullets as a heading, and a line starting with
  `@` as a small note. Long lines are fine: the app wraps them.

A built Application contains Suunto's firmware. Only put files in the folder that you have the
right to share, and keep the folder for your own watches.

The app reads the folder through Google Drive's public embedded folder view, without an API key or sign-in.

## Build

Needs JDK 17–21, Android SDK 35 and the Movesense MDS library, which is not committed:

```bash
bash scripts/fetch_mds_aar.sh            # from the repository root
mkdir -p android-ota-flasher-lite/app/libs
cp android-ota-flasher/app/libs/mdslib-3.33.7-release.aar android-ota-flasher-lite/app/libs/
cp android-ota-flasher-lite/local.properties.example android-ota-flasher-lite/local.properties
# set sdk.dir, SUUNTO_APPKEY and DRIVE_FOLDER_ID
cd android-ota-flasher-lite
./gradlew assembleDebug
```

- `SUUNTO_APPKEY` is the key the official Suunto app uses to read its firmware catalog. Without it the app uses its built-in list of official versions.
- `DRIVE_FOLDER_ID` is the ID of your shared folder (`https://drive.google.com/drive/folders/<ID>`). Without it only the original firmware can be installed.
- The unit tests (`./gradlew testDebugUnitTest`) need official packages in `app/src/test/resources/`, which are not committed.

No firmware, key or Suunto library is shipped. At runtime the app loads `libmds.so` from the
Suunto app installed on the phone, so that app has to stay installed. The application id is
`cz.core2otalite`, so it installs next to Flasher II.

## Before flashing

- The watch is paired with the phone, awake and charged to at least 25 %.
- The Suunto app is installed, but its *Nearby devices* permission is turned off (Settings → Apps → Suunto → Permissions). Force stop is not enough. Turn it back on after the update.
- Keep the phone next to the watch and the app open until the result is shown.
