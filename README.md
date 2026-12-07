# Ubuntu Desk — Ubuntu 24.04 with a Liquid Glass desktop

Ubuntu 24.04 LTS with a macOS 26/27-style **Liquid Glass** desktop, in two forms:

- **Android app** (no root): installs Ubuntu inside the app and runs it full screen. Built for touch alone; a keyboard and mouse are optional.
- **PC session** (`pc/`): the same look as a session you pick at the login screen of the Linux you already have. See [PC version](#pc-version).

![Desktop](docs/screenshots/01-desktop.png)

| | |
|---|---|
| ![Control Center](docs/screenshots/04-control-center.png) | ![Spotlight](docs/screenshots/03-spotlight.png) |
| ![Apps](docs/screenshots/06-apps.png) | ![Mission Control](docs/screenshots/07-mission-control.png) |
| ![Notification Center](docs/screenshots/10-notification-center.png) | ![Dark, tinted glass](docs/screenshots/05-control-center-dark-tinted.png) |

These pictures are rendered by `ShellRenderTest`: the app's real shell code is drawn over a real frame of the Linux session, using app data captured from the real guest agent. They were not taken on a phone.

## What you get (Android)

The menu bar, Dock, Spotlight, Control Center and the rest are drawn by the Android app itself. They are Liquid Glass surfaces: a blurred, lens-bent copy of the desktop behind them, a tint, a sheen and a light rim, all animated with springs. Linux draws only the windows.

- **Menu bar:** the active app's name and its real menus (File, Edit, View…), read from the app over D-Bus. On the right are the keyboard, Wi-Fi, battery, Spotlight and Control Center buttons, and the date and time.
- **Dock:** magnifies under the finger or mouse, bounces while an app launches, and shows dots for running apps. Long-press an icon for its windows, New Window, Keep in Dock, Hide and Quit. Auto-hide is optional.
- **Spotlight** (tap 🔍 or press ⌘/Ctrl+Space) searches apps, files, actions and the open app's menu items. It also works as a calculator (`2^10`, `15%*80`, `sqrt(2)`) and searches the web.
- **Apps view:** search, categories, paged grid.
- **Mission Control:** swipe up with three fingers, or press Ctrl+↑. Windows fly into a grid; tap one to bring it forward, or flick it up to close it.
- **Control Center:** Wi-Fi, keyboard, Dark Mode, touch/trackpad, brightness, a **Liquid Glass Clear ↔ Tinted** slider (as in macOS 27), screenshot, Fit Screen, "Open Windows Full Size", auto-hide Dock, Restart, Leave, Shut Down.
- **Notifications:** Linux apps' notifications appear as glass banners with action buttons. Tapping the clock opens Notification Center, with the calendar and history.
- **Built-in glass keyboard** with a row of esc, tab, ctrl, alt, ⌘, arrows and paste. Modifier keys are sticky, letters show previews, and sliding on the space bar moves the cursor.
- **Apps:** Firefox (from Mozilla's APT repository), Thunar, xfce4-terminal, Mousepad, Ristretto, Engrampa, Galculator and Task Manager. `sudo apt install …` adds more. The internet works over Wi-Fi or mobile data; Android's DNS servers are passed to Linux.
- **Accounts:** you are user `user` (password `ubuntu`), with password-less sudo. Phone storage is at `/sdcard` and appears as **Phone** in Files.
- The wallpapers and icons are original or open source. No Apple logos or wallpapers are included.

## Install (Android)

1. Copy `dist/UbuntuDesk-2.1.0-debug.apk` to the phone and open it. Allow "install unknown apps".
   - Play Protect may warn that the app targets an old Android version. This is deliberate: see below.
2. Open **Ubuntu Desk** and tap **Install**.
   - It downloads Ubuntu Base (~30 MB) and the desktop (~500 MB), and needs about 2.5 GB free. Use Wi-Fi.
   - Setup takes 10–30 minutes.
   - Updating from 1.0 runs a short upgrade step the first time you start the desktop.
3. Tap **Start desktop**.

Supported: Android 8.0+ (API 26), on arm64 phones or tablets and x86_64 emulators or Chromebooks.

## Controls (touch first)

| Gesture | Action |
|---|---|
| Tap | Click where you tap. |
| Drag on a title bar | Move the window. |
| Drag elsewhere | Scroll, with momentum. |
| Tap, then drag | Select text or drag files. |
| Long press, or two-finger tap | Right-click. |
| Pinch / two-finger drag | Zoom / pan or scroll. |
| Three-finger swipe up | Mission Control. |
| Three-finger tap | Middle click. |
| Back | Hide the keyboard, then close any open panel. Press twice to leave. |

**Trackpad mode** (in Control Center) moves a cursor instead, like a laptop trackpad. A USB/Bluetooth mouse and keyboard work as usual. Keyboard shortcuts: ⌘/Ctrl+Space for Spotlight, Ctrl+↑ for Mission Control, Esc to close panels. The clipboard is shared with Android.

## Firefox "Gah. Your tab just crashed."

Two things kill Firefox's tab process on a phone. On Android 12 and later, Android kills an app's child processes past a small limit (the "phantom process killer"), and every Linux process counts. When memory runs low, Android's low-memory killer also picks the biggest process, which is usually the tab.

**What 2.1 changes.** The 2.0 settings never reached Firefox: it ignores prefs files in its install folder (checked with Firefox 162). From 2.1:

- The settings are an **enterprise policy** (`/etc/firefox/policies/policies.json`), which Firefox reads. They limit processes, cache and history, and drop the preloaded New Tab page.
- Firefox starts through `/usr/local/bin/firefox`. It sets `MOZ_FORCE_DISABLE_FISSION=1`, which turns off one-process-per-site, and keeps Firefox's messages in `/tmp/firefox.log`.
- Firefox opens on a light local start page, with no extra "privileged" New Tab process.
- The session no longer starts the desktop widgets, disk monitors, file-metadata or accessibility services.

Measured on the test host under the same proot: Firefox went from 4 child processes to 2 (one tab process and one utility process), and the session from about 18 processes to 10. The app re-runs the desktop setup on its first start after the update.

For a full fix, also turn the limit off once:

- **Android 14+:** Developer options → **Disable child process restrictions**.
- **Android 12L/13**, from a PC:
  `adb shell "settings put global settings_enable_monitor_phantom_procs false"`
- **Android 12:**
  `adb shell device_config put activity_manager max_phantom_processes 2147483647`

If a tab still crashes, `/tmp/firefox.log` (open it in Mousepad) shows why.

## Samsung DeX and external monitors

- **Sharp picture.** The Linux screen follows the app's window. In DeX it uses the monitor's own pixels (up to 2560 px wide) instead of the phone screen's shape, and it re-fits when you resize or maximise the DeX window. This uses the RFB SetDesktopSize message, which TigerVNC turns into a RandR resize.
- **Free windows.** The app is landscape-only on a phone, but any shape in DeX. It keeps running when moved between the phone and the monitor.
- **Keyboard.** The Windows/⌘ key, Alt+Tab, Esc and ⌘Space are requested from DeX so they reach Linux instead of the DeX start menu. With a real keyboard attached, the on-screen keyboard stays hidden.
- The mouse works as on a PC: hover magnifies the Dock, right-click, and the wheel scrolls.

## Known limitations

- Android keeps some key combinations for itself on some devices, such as Meta/Search and Alt+Tab.
- There is no GPU acceleration: rendering is software through a local VNC framebuffer. Video and 3D are slow.
- There is no sound yet.
- proot is a ptrace-based sandbox. It is slower than native Linux, and it can't run snaps, systemd services, Docker or kernel modules.
- Firefox, the theme and the icons are downloaded on the device during setup. If a download fails, the desktop still works with a default look; **Repair / update** retries it.

## Why targetSdk 28

Since Android 10, apps that target API 29+ may not execute files from their own data directory, and running Ubuntu's programs is exactly that. Like Termux on F-Droid, this app targets API 28. Play Protect may therefore warn about an "app built for an older version of Android". The app can't be published on Google Play this way.

## How it works

```
MainActivity ── LinuxService (foreground)
                 ├─ RootfsInstaller: download Ubuntu Base 24.04.5 (SHA-256 pinned) → TarExtractor
                 ├─ proot (lib/*/libproot.so, built from termux/proot)  -0  setup-desktop.sh   [first run / upgrade]
                 └─ proot --change-id=1000:1000  start-desktop.sh → Xvnc (Unix socket) + xfwm4 + ud-agent.py
DesktopActivity
 ├─ DesktopView  ── RfbClient (own RFB 3.8 client) ── rootfs/tmp/.ud/vnc.sock      (the windows)
 └─ ShellView    ── AgentClient (JSON lines)       ── rootfs/tmp/.ud/agent.sock    (menu bar, Dock, Spotlight…)
```

- The VNC server and the agent listen only on Unix sockets inside the app's data folder. Nothing listens on the network.
- `ud-agent.py` runs in Linux. It reports windows, apps, icons, the active app's menus (through the GTK/DBusMenu exports) and notifications (it is the `org.freedesktop.Notifications` server). It also runs commands: activate, close, launch, menu click and search.
- Liquid Glass: the framebuffer is shrunk and box-blurred on a background thread into two blur levels. `GlassPainter` draws each surface from them, lens-bent at the edges, with tint, sheen and a rim light. Motion uses springs (`ui/Motion.kt`).
- The setup script is idempotent, with stage markers in `/var/lib/ubuntudesk/`. The app re-runs it when its version (`SETUP_VERSION`) changes.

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
./gradlew :app:testDebugUnitTest --tests '*ShellRenderTest*' -Pshots   # re-render docs/screenshots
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
- Ubuntu Base, XFCE (xfwm4, Thunar), TigerVNC.
- [WhiteSur](https://github.com/vinceliuice) GTK, icon and cursor themes (GPL-3.0), downloaded at setup time.
- The wallpapers and the app icon are original, generated by `tools/make_silk.py` and `tools/make_assets.py`.
