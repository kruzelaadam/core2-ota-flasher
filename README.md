# Core 2 OTA Flasher

Independent open-source tool for aftermarket firmware and over-the-air updates of the **Suunto Core 2** (Explorer). The Android app serves a package over BLE the same way an official update does: the watch asks for each block, and the phone only answers. It can serve an official package downloaded from Suunto's catalog, or a ZIP you built locally.

## The Core 2 projects

This flasher is one of four related projects. Together they cover the whole path from source code to the watch:

| Project | What it is for |
|---|---|
| **[core2-hardware](https://github.com/kruzelaadam/core2-hardware)** | **the watch itself**: everything known about the hardware: processor, display, sensors and their ranges, battery, memory, the Bluetooth chip and how the chips talk to each other, both bootloaders |
| **[core2-corium](https://github.com/kruzelaadam/core2-corium)** | **Corium**, an alternative firmware for the Core 2. Patch sources and build scripts that turn **your own copy** of the official Application 1.14.2 into a modified, sealed Application `.bin`. |
| **[core2-emulator](https://github.com/kruzelaadam/core2-emulator)** | A Renode model of the watch's Epson chip with a browser console that draws the display and the buttons. Try a built image there before it touches a real watch. |
| **core2-ota-flasher** (this repository) | The Android apps that send a finished `.bin` (or the official firmware) to the watch over Bluetooth, after checking it offline. |

None of the four ships Suunto firmware. Each one works on files you obtain yourself.

## Quick guide: from source to watch

1. **Get the official firmware yourself.** You need the official package `Explorer-fw_1.14.2-A-5174928.zip`, and the watch has to run official 1.14.2 (or an earlier Corium). Flasher II can download the package from Suunto's catalog (*Choose firmware → Download*); keep it for your own use.
2. **Build the modified Application** with [core2-corium](https://github.com/kruzelaadam/core2-corium): take `Application_v1.14.2.bin` out of the official ZIP and run its build script. The result is a sealed image such as `Application_v1.14.2-corium203.bin`. The exact commands are in the Corium README.
3. **Try it in the emulator** (recommended): load the new Application together with your own bootloader images into [core2-emulator](https://github.com/kruzelaadam/core2-emulator) and go through the screens.
4. **Flash it with Flasher II** ([`android-ota-flasher-2/`](android-ota-flasher-2/)):
   - turn off the *Nearby devices* permission of the Suunto app (force stop is not enough);
   - in the app pick the watch and official **1.14.2** under *Choose firmware*;
   - under *Modified Application* tap *Choose .bin…* and pick your image (Corium images are already sealed, so the default *Sealed* is right);
   - tap *Build and verify*, then *Flash*, confirm on the watch if it asks, and keep the app open until the result is shown.
5. **Going back:** turn on *Flash original firmware* in Flasher II, or use *Original Suunto* in Core2OTA Lite. The official firmware is then installed under a higher version, so the watch accepts it.

**A built image contains Suunto's firmware.** Keep your official package and anything you build from it for your own use. Do not publish them or upload them to a public place. This repository and the two projects above contain only original code, addresses and documentation.

## Disclaimer

This project is an independent open-source tool meant only for research and for developing aftermarket firmware. It is not affiliated with Suunto, and it does not claim any of Suunto's copyrights. All trademarks belong to their owners.

**Use it entirely at your own risk.** The software is provided "as is", without any warranty. The authors accept no responsibility or liability for bricked, damaged or destroyed watches, phones or any other hardware, for lost data or warranty, or for any other consequence of using it. Flashing firmware, official or modified, can make the watch unusable. If you are not prepared to lose the watch, do not use this tool.

This repository does **not** ship Suunto firmware, memory dumps, or proprietary libraries. The app downloads an official package on your phone from Suunto's catalog only if you put your own catalog key in `local.properties`. A modified ZIP stays on your machine.

## Suunto Core 2 Flasher II

<p align="center"><img src="android-ota-flasher-2/docs/screenshot.png" alt="Suunto Core 2 Flasher II" width="320"></p>

The current app, in [`android-ota-flasher-2/`](android-ota-flasher-2/):

- picks official firmware from Suunto's catalog and verifies every download;
- flashes a modified Application `.bin`, the official firmware under a higher version, or your own complete ZIP;
- builds and seals the package and checks it offline before anything is sent;
- blocks flashing while the Suunto app could interfere on the Bluetooth link;
- shows every stage, the watch's own progress and the confirmed result.

The full feature list and a step-by-step guide to preparing a `.bin` or ZIP are in its [README](android-ota-flasher-2/README.md).

## Core2OTA Lite

A simplified end-user app, in [`android-ota-flasher-lite/`](android-ota-flasher-lite/), built on the same verified engine as Flasher II:

- installs a modified firmware release from a public Google Drive folder and shows its release notes;
- installs Suunto's latest original firmware to go back to stock;
- refuses any modified Application built on a different Suunto version than the official package it would be packed with;
- shows only the progress and the result: no debug or expert options.

How to set up the Drive folder is in its [README](android-ota-flasher-lite/README.md).

## What is in this repository

| Path | What it is |
|---|---|
| [`android-ota-flasher-2/`](android-ota-flasher-2/) | **Suunto Core 2 Flasher II**, the current app. Fail-closed: it builds the package from an official version and your modified Application (or takes your complete ZIP, or the official firmware under a higher version), verifies it offline and only then sends it. See its README. |
| [`android-ota-flasher-lite/`](android-ota-flasher-lite/) | **Core2OTA Lite**, the simple user app: modified firmware from a Drive folder with release notes, or the original firmware, with strict version checks. See its README. |
| [`android-ota-flasher/`](android-ota-flasher/) | The Android app. Original mode downloads an official ZIP. Modified mode reads a ZIP from a Google Drive folder you configure, or flashes a file the app already has. |
| [`android-ota-flasher/scripts/`](android-ota-flasher/scripts/) | Check and repack a ZIP you edited yourself. These scripts do not download anything. |
| [`android-ota-flasher/docs/`](android-ota-flasher/docs/) | The pull protocol and the rules for a package you build. |
| [`suunto_fw_inject/`](suunto_fw_inject/) | Optional helper. It serves **your** ZIP on your computer and points **your** copy of the Suunto app at that server. The Suunto APK is not in git. |
| [`scripts/fetch_mds_aar.sh`](scripts/fetch_mds_aar.sh) | Downloads the Movesense MDS library the app needs in order to compile. It is not committed. |
| [`scripts/fetch_vendor.sh`](scripts/fetch_vendor.sh) | Downloads APKEditor for `suunto_fw_inject`. |

## Build the app

You need the Android SDK (compileSdk 35), JDK 17, and a phone running Android 12 or newer.

```bash
bash scripts/fetch_mds_aar.sh
cp android-ota-flasher/local.properties.example android-ota-flasher/local.properties
# set sdk.dir and SUUNTO_APPKEY
cd android-ota-flasher
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`SUUNTO_APPKEY` is the key the official app uses to read the catalog. Without it you can only flash a ZIP that is already on the phone. Leave `MODIFIED_MIRROR_FOLDER_ID` empty until you have your own folder of `Corium_*` packages.

Before flashing, keep the official Suunto app installed (the flasher borrows its MDS engine) and force-stop it. The watch must be bonded in system Bluetooth, awake, and charged to about 25% or more.

## Your own ZIP

```bash
python3 android-ota-flasher/scripts/validate_package.py your-package.zip --base official.zip
python3 android-ota-flasher/scripts/rebuild_application_zip.py \
  --base official.zip --app Application_modified.bin \
  --out result.zip --offer-version 1.14.3 --after-trailer 16
```

Details are in [`android-ota-flasher/docs/FW_AGENT_PACKAGING_RULES.md`](android-ota-flasher/docs/FW_AGENT_PACKAGING_RULES.md).

## Inject server

```bash
bash scripts/fetch_vendor.sh
python -m suunto_fw_inject server --zip your-package.zip --port 8765 --public-host <computer-ip>
python -m suunto_fw_inject patch --apk Suunto.apk --host <computer-ip> --port 8765
```

You supply `Suunto.apk` yourself. `patch` only changes the catalog address inside your copy.

## License

[MIT](LICENSE). Suunto and Movesense remain trademarks of their owners. This license does not cover their software.
