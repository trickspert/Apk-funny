# Ubuntu Desk — Ubuntu 24.04 with a macOS-style desktop on Android

An Android app that installs Ubuntu 24.04 LTS inside the app (no root), runs a full XFCE desktop styled like macOS, and shows it full screen with keyboard, mouse and touch support.

![Desktop](docs/desktop.png)
![File manager with global menu](docs/desktop-finder.png)

These screenshots come from the same scripts running on a Linux host under the same proot build. They were not taken on a phone.

## What you get

- **Top menu bar:** an app-menu icon, a global menu showing the active app's name and its File/Edit/View/… menus, then search (Spotlight-style app finder), settings, notifications, and the date and time (`Sun Dec 6  8:41 PM`).
- **Dock (Plank)** with zoom: Files, Launchpad (app finder), Firefox, Terminal, Text Editor, Image Viewer, Calculator, Activity monitor, Settings, a Downloads folder and the Trash.
- **Desktop widgets:** calendar, weather (wttr.in) and a clock/memory/storage card.
- **Look:** the WhiteSur GTK, icon and cursor themes (open source, downloaded on the device), the Inter font, close/minimise/maximise buttons on the left, and an original silk wallpaper (light and dark). Apple's own wallpapers and logos are not included.
- **Light/Dark appearance** can be switched in the app.
- **Apps:** Firefox (from Mozilla's APT repository), Thunar, xfce4-terminal, Mousepad, Ristretto, Engrampa, Galculator, Task Manager. `sudo apt install …` works for more.
- **Accounts:** you are user `user` (password `ubuntu`), with password-less sudo. Your phone storage is at `/sdcard` and appears as **Phone** in Files.

## Install

1. Copy `dist/UbuntuDesk-1.0.0-debug.apk` to the phone and open it. Allow "install unknown apps".
   - Play Protect may warn that the app targets an old Android version. This is deliberate: see below.
2. Open **Ubuntu Desk** and tap **Install**.
   - It downloads Ubuntu Base (~30 MB) and the desktop (~500 MB), and needs about 2.5 GB free. Use Wi-Fi.
   - Setup takes 10–30 minutes, depending on the phone and the network.
   - You can leave the app while it runs; a notification shows progress.
3. Tap **Start desktop**.

Supported: Android 8.0+ (API 26), on arm64 phones or tablets and x86_64 emulators or Chromebooks.

## Controls

| Input | Action |
|---|---|
| USB/Bluetooth mouse | Moves the cursor directly. Left, right and middle buttons and the wheel all work. **Capture mouse** in the toolbar gives relative movement. |
| Physical keyboard | Keys go straight to Linux, including Ctrl, Alt, the arrows and F1–F12. |
| Touch, trackpad mode (default) | Drag moves the cursor and tap clicks. Long press or two-finger tap is a right click; three-finger tap is a middle click. Two-finger drag scrolls, and double-tap-and-hold drags. Pinch zooms. |
| Touch, direct mode | Tap clicks where you touch. With the screen zoomed in, two-finger drag pans. |
| Back button / swipe | Shows or hides the toolbar: keyboard, extra keys (Esc, Tab, Ctrl, Alt, Super, arrows, F-keys), mode, Fit, Capture, Hide, Stop. |
| `Ctrl+Space` / `Super+Space` | Spotlight-style app search. |

The clipboard is synced between Android and Linux. **Type clipboard** on the extra-keys bar types the text for apps that ignore the shared clipboard.

## Known limitations

- **Android 12+ phantom process killer.** Android may kill background Linux processes and print "Process completed (signal 9)". If the desktop dies unexpectedly, disable the limit from a PC (once):
  `adb shell "settings put global settings_enable_monitor_phantom_procs false"` (Android 12L/13+), or
  `adb shell device_config put activity_manager max_phantom_processes 2147483647` (Android 12).
- Android keeps some key combinations for itself on some devices, such as Meta/Search and Alt+Tab.
- There is no GPU acceleration: rendering is software through a local VNC framebuffer. Video and 3D are slow.
- There is no sound yet.
- proot is a ptrace-based sandbox. It is slower than native Linux, and it can't run snaps, systemd services, Docker or kernel modules.
- Firefox, the theme and the weather data are downloaded on the device during setup. If a download fails, the desktop still works with a default look; **Repair / update** retries it.

## Why targetSdk 28

Since Android 10, apps that target API 29+ may not execute files from their own data directory, and running Ubuntu's programs is exactly that. Like Termux on F-Droid, this app targets API 28. Play Protect may therefore warn about an "app built for an older version of Android". The app can't be published on Google Play this way.

## How it works

```
MainActivity ── LinuxService (foreground)
                 ├─ RootfsInstaller: download Ubuntu Base 24.04.5 (SHA-256 pinned) → TarExtractor
                 ├─ proot (lib/*/libproot.so, built from termux/proot)  -0  setup-desktop.sh   [first run]
                 └─ proot --change-id=1000:1000  start-desktop.sh → Xvnc :1 (127.0.0.1:5901) + XFCE + Plank
DesktopActivity ── DesktopView ── RfbClient (own RFB 3.8 client: Raw/CopyRect/DesktopSize) ── 127.0.0.1:5901
```

- VNC listens on localhost only and is never exposed to the network.
- The setup script is idempotent, with stage markers in `/var/lib/ubuntudesk/`. Theme repositories are pinned to exact commits.

## Build

Requirements: JDK 17, the Android SDK (platform 34), and NDK r27c (only needed to rebuild proot).

```sh
# optional: rebuild proot (the binaries are already in app/src/main/jniLibs)
git clone https://github.com/termux/proot && git -C proot checkout c0b2d098   # commit used for the shipped binaries
curl -LO https://www.samba.org/ftp/talloc/talloc-2.4.2.tar.gz && tar xf talloc-2.4.2.tar.gz
NDK=/path/to/android-ndk-r27c PROOT_SRC=$PWD/proot TALLOC_SRC=$PWD/talloc-2.4.2 \
  native/build-proot.sh app/src/main/jniLibs     # needs make, gawk

./gradlew :app:assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest      # JVM unit tests
```

For a release build, put `storeFile`, `storePassword`, `keyAlias` and `keyPassword` in `keystore/release.properties`; otherwise the debug key is used.

### Host test harness

`tools/host-test.sh` runs the same guest scripts on an x86_64 Linux host with a static proot (`native/build-proot.sh --host-static`). Use it to check setup and the desktop without a phone:

```sh
tools/host-test.sh ./proot ./loader ubuntu-base-24.04.5-base-amd64.tar.gz /tmp/ud setup
UD_WIDTH=1600 UD_HEIGHT=900 tools/host-test.sh ./proot ./loader x /tmp/ud userstart   # VNC on 127.0.0.1:5901
VNC_PORT=5901 ./gradlew :app:testDebugUnitTest --tests '*RfbLiveTest*'                 # drive it with the app's client
```

## Credits

- [proot](https://github.com/termux/proot) (GPL-2.0) and [talloc](https://talloc.samba.org) (LGPL-3.0).
- Ubuntu Base, XFCE, Plank, TigerVNC.
- [WhiteSur](https://github.com/vinceliuice) GTK, icon and cursor themes (GPL-3.0), downloaded at setup time.
- The wallpapers and the app icon are original, generated by `tools/make_silk.py` and `tools/make_assets.py`.
