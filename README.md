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
| ![Web, the built-in browser](docs/screenshots/12-browser.png) | ![Liquid Glass shader](docs/screenshots/liquid-glass-shader.png) |

These pictures are rendered by `ShellRenderTest`: the app's real shell code is drawn over a real frame of the Linux session, using app data captured from the real guest agent. They were not taken on a phone. In the Web picture the page area is blank, because the test renderer has no real WebView. The shader picture is the app's real AGSL shader, compiled and drawn by Skia (skia-python) over the wallpaper and test shapes.

## What you get (Android)

The menu bar, Dock, Spotlight, Control Center and the rest are drawn by the Android app itself. They are Liquid Glass surfaces: a blurred, lens-bent copy of the desktop behind them, a tint, a sheen and a light rim, all animated with springs. Linux draws only the windows.

**Real Liquid Glass (Android 13+).** On Android 13 and later, the glass is a GPU shader (AGSL, `ui/LiquidShader.kt`). It treats each surface as a lens:

- Near the rim, the blurred backdrop bends inward.
- Colours split slightly at the edge (dispersion).
- A specular highlight follows the edge's curve, lit from the top left.

Older Android versions, or a GPU driver that refuses the shader, use the previous 2D glass automatically.

**Web, the built-in browser.** The compass icon in the Dock opens **Web**, a glass browser window drawn by Android. It uses the phone's own WebView, so it uses the phone's Wi-Fi or mobile data directly and doesn't depend on Linux.

- **Window:** tabs, an address field that searches or opens sites, back, forward, reload, Share and New Tab. The window has traffic lights (close, minimize, zoom), can be dragged and resized, and minimizes into the Dock with an animation.
- **Menu bar:** while Web is in front, the menu bar shows its menus: File, Edit, View, History (with recent pages and Reopen Closed Window), Bookmarks and Window.
- **Pages:** downloads go to the phone's Download folder, which is **Phone ▸ Download** in Linux Files. File uploads, full-screen video, links to other apps and a desktop/mobile site switch work too.
- **Crashes:** if Android kills a page's process to free memory, only that tab shows "This page stopped working", with a reload. The app keeps running.
- **Links from Linux:** a link clicked in a Linux app (mail, documents, terminal) opens in Web. Firefox stays available in Apps.

- **Menu bar:** the active app's name and its real menus (File, Edit, View…), read from the app over D-Bus. On the right are the keyboard, Wi-Fi, battery, Spotlight and Control Center buttons, and the date and time.
- **Dock:** magnifies under the finger or mouse, bounces while an app launches, and shows dots for running apps. Long-press an icon for its windows, New Window, Keep in Dock, Hide and Quit. Auto-hide is optional.
- **Spotlight** (tap 🔍 or press ⌘/Ctrl+Space) searches apps, files, actions and the open app's menu items. It also works as a calculator (`2^10`, `15%*80`, `sqrt(2)`) and searches the web.
- **Apps view:** search, categories, paged grid.
- **Mission Control:** swipe up with three fingers, or press Ctrl+↑. Windows fly into a grid; tap one to bring it forward, or flick it up to close it.
- **Control Center:** Wi-Fi, keyboard, Dark Mode, touch/trackpad, brightness, a **Liquid Glass Clear ↔ Tinted** slider (as in macOS 27), screenshot, Fit Screen, "Open Windows Full Size", auto-hide Dock, Restart, Leave, Shut Down.
- **Notifications:** Linux apps' notifications appear as glass banners with action buttons. Tapping the clock opens Notification Center, with the calendar and history.
- **Built-in glass keyboard** with a row of esc, tab, ctrl, alt, ⌘, arrows and paste. Modifier keys are sticky, letters show previews, and sliding on the space bar moves the cursor.
- **Apps:** Web (built in) and Firefox (from Mozilla's APT repository).
  - Files and tools: Thunar, xfce4-terminal, Mousepad, Ristretto, Engrampa, Galculator, Task Manager, Catfish (file search), Notes, Dictionary and Character Map.
  - Documents and media: Atril (PDF), AbiWord, Gnumeric and Parole (video and music).
  - Games: Mines, Sudoku, Solitaire (Aisleriot), Chess, 2048 and Quadrapassel.
  - `sudo apt install …` adds more. The internet works over Wi-Fi or mobile data; Android's DNS servers are passed to Linux.
- **Accounts:** you are user `user` (password `ubuntu`), with password-less sudo. Phone storage is at `/sdcard` and appears as **Phone** in Files.
- The wallpapers and icons are original or open source. No Apple logos or wallpapers are included.

## Install (Android)

1. Copy `dist/UbuntuDesk-2.2.0-debug.apk` to the phone and open it. Allow "install unknown apps".
   - Play Protect may warn that the app targets an old Android version. This is deliberate: see below.
2. Open **Ubuntu Desk** and tap **Install**.
   - It downloads Ubuntu Base (~30 MB) and the desktop (~500 MB), and needs about 2.5 GB free. Use Wi-Fi.
   - Setup takes 10–30 minutes.
   - Updating from an older version runs a short upgrade step the first time you start the desktop. Version 2.2 uses it to install the new apps.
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

## PC version

A login-screen session for a Linux PC or laptop you already have. It doesn't replace your desktop and doesn't need a separate partition: you choose **Ubuntu Desk** or your usual desktop each time you log in.

![PC desktop with picom blur](docs/screenshots/pc-01-desktop.png)

| | |
|---|---|
| ![Spotlight on PC](docs/screenshots/pc-02-spotlight.png) | ![Apps on PC](docs/screenshots/pc-03-apps.png) |

![Dark Mode and Control Center on PC](docs/screenshots/pc-04-dark-control-center.png)

These were taken from the real session running in a test VM (Ubuntu 24.04, TigerVNC). They are not from a laptop.

**Install.** Download `dist/UbuntuDesk-PC-installer.sh`, then in a terminal run:

```sh
bash UbuntuDesk-PC-installer.sh            # asks for your password
```

Then log out, choose **Ubuntu Desk** in the login screen's session menu, and log in:

- **Ubuntu (GDM):** click your name, then use the gear at the bottom right.
- **Bodhi, Mint and other LightDM systems:** use the session icon or menu next to the user name or password field. To remove it, run `bash UbuntuDesk-PC-installer.sh --uninstall`.

**What the installer does.**

- Installs xfwm4 (window manager), picom (blur), Python GTK, Wnck and Keybinder, the app-menu module, nm-applet and a polkit agent.
- Installs the WhiteSur theme (pinned commits), and a browser if none is found.
  - The browser is Firefox from Mozilla's APT repository, after the signing key's fingerprint is checked. Ubuntu 22.04-based systems (Bodhi 7, Mint 21) would otherwise get a snap.
  - If Mozilla's repository can't be used, it installs GNOME Web instead.
- Tested on Ubuntu 24.04 and on Ubuntu 22.04 (the base of Bodhi 7), in a test VM.
- Copies the session to `/usr/share/ubuntudesk-pc`, `/usr/local/bin/ubuntudesk-session` and `/usr/share/xsessions/ubuntudesk.desktop`.
- Supports apt (Ubuntu, Mint, Pop!_OS, Debian, Zorin), dnf (Fedora), pacman (Arch, Manjaro) and zypper (openSUSE). Only apt was tested.

**Your other desktop is untouched.** Window-manager and theme settings live in `~/.config/ubuntudesk/` (its own xfconf store). Apps keep their normal settings, so Firefox keeps your profile.

**What you get.**

- Menu bar with the active app's real menus (global menu).
- Dock with magnification, bounce and right-click menus.
- Spotlight: apps, files, actions, menu items, maths and web.
- Apps grid, Mission Control, Control Center (Wi-Fi via NetworkManager, Bluetooth, volume, brightness, Dark Mode, Liquid Glass slider), notification banners and Notification Center.
- Full keyboard support: press **Super + /** for the shortcut list. Super is the Windows key.

**Glass.**

- With a real GPU, picom blurs whatever is behind the menu bar, Dock and panels.
- With software OpenGL (virtual machines, missing drivers), picom's GL windows can stop updating. In that case the session uses xfwm4's compositor and draws the glass from a blurred wallpaper.
- To force a mode, set `UD_COMPOSITOR=picom-glx|picom-xrender|xfwm4|none` in `~/.config/ubuntudesk/session.conf`. For HiDPI screens, add `UD_SCALE=2` there.

**Needs X11.**

- The session is an X11 session. Login screens that only start Wayland sessions won't list it.
- The installer checks GDM. If GDM can't start X11, it offers to switch to LightDM (`--lightdm` does it without asking).
- From a text console you can always run `startx /usr/local/bin/ubuntudesk-session`.

**If something looks wrong**, the log is `~/.config/ubuntudesk/session.log`. If the shell crashes, the session restarts it, so you aren't thrown back to the login screen.

**Rebuild the installer** after changing `pc/` or the agent: `pc/build-installer.sh`.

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
