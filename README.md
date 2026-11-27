# Pocket Drop

A native Android app and Ubuntu companion for sending files, links, and text over local Wi-Fi. Phones can pair directly with each other or with the desktop companion by scanning a QR code.

## Features

- Encrypted transfers with certificate fingerprints verified during QR pairing.
- Multiple saved devices and separate transfer queues.
- Native Connect, Send, and Inbox screens.
- Compact text previews, full-text copy, and Show more for long messages.
- Transfers of images, video, audio, documents, APKs, and other file types.
- Optional chimes and spoken feedback. Received messages use visual feedback.
- Local settings and transfer storage.

## Ubuntu setup

Requires Python 3.12 or newer, GTK 3 with PyGObject, OpenSSL, and the XDG desktop utilities. On Ubuntu:

    sudo apt install python3 python3-gi gir1.2-gtk-3.0 openssl xdg-user-dirs desktop-file-utils unzip zip
    python3 tools/fetch-dependencies.py
    ./pocket-drop

For a desktop launcher and Applications menu entry:

    ./install-desktop

The launcher points to this checkout. Run the installer again if you move the folder.

## Build the Android APK

The build supports Linux x86-64. Review the [Android SDK terms](https://developer.android.com/studio/terms) before downloading SDK packages.

    python3 tools/fetch-dependencies.py --android
    ./build-apk

The output is dist/pocket-drop.apk. The build uses JDK 17, Android Platform 35, Build Tools 36.0.0, Kotlin 2.1.21, and ZXing 3.5.3. Downloads are pinned by SHA-256 in tools/dependencies.json.

A new local signing key is generated under .local/. Keep it private and retain it for future updates. The public source uses the neutral package identifier org.pocketdrop.app and installs as its own app.

Existing build tools can be selected with JAVA_HOME, ANDROID_SDK_ROOT, POCKET_DROP_TOOLCHAIN, and POCKET_DROP_KOTLIN. The default toolchain directory is .local/toolchain.

## Pair and transfer

On Android, open **My QR** on one phone and **Scan QR** on the other. Use the same Wi-Fi or hotspot. To pair with Ubuntu, scan the companion's QR. Invitations expire after five minutes and are single-use. Pairings persist across restarts until removed.

Choose a recipient under **To**, then send files or text. Open **Inbox** to save files or copy text. Long-press a text card to remove it. On Ubuntu, choose a device and drop files into the file area or paste text into the composer.

Receiving starts when the Android app opens. Its notification has a stop action. After a reboot, reopen the app to resume receiving. Keep Ubuntu running for transfers involving the companion. Direct phone transfers run independently.

## Limits

- Android 8.0 or later is required. Manufacturer background restrictions can affect receiving.
- Files are limited to 512 MiB each.
- Text has no app-imposed character cap. Available storage and memory determine actual capacity.
- If Android's clipboard rejects a very large message, save the complete text as a .txt file.
- Opening a media format depends on installed apps.
- Scan a fresh QR if a device's network address or certificate changes.

## Privacy and repository contents

Pairings and history are stored locally. The desktop uses the XDG data directory, usually ~/.local/share/pocket-drop. Android uses private app storage and the system file picker.

This repository contains source, original visual/audio assets, dependency metadata, and setup scripts. Git ignores generated keys, runtime certificates, pairings, messages, APKs, downloaded dependencies, and local configuration. Review screenshots and logs before adding any to a public repository.

No project license has been selected. Dependency terms are described in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
