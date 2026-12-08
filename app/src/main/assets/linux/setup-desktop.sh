#!/bin/bash
# Ubuntu Desk: one-time desktop setup, run inside proot as (fake) root.
# Installs XFCE's window manager and apps, TigerVNC, a web browser and the macOS-style look.
# The menu bar, dock, Control Center, Spotlight and keyboard are drawn by the Android app;
# ud-agent.py connects them to the X session.
# Safe to re-run: every stage is skipped once its marker exists.
set -uo pipefail
export DEBIAN_FRONTEND=noninteractive
export LANG=C.UTF-8 LC_ALL=C.UTF-8
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

ASSETS=/usr/share/ubuntudesk
STATE=/var/lib/ubuntudesk
PROFILE_VERSION=3
mkdir -p "$STATE" "$ASSETS"

# Pinned theme sources (vinceliuice, GPL-3.0). Change the commit to update.
WS_GTK_REPO=vinceliuice/WhiteSur-gtk-theme
WS_GTK_REV=d5782652d412137e26fb8ff55b55a5572e4c6995
WS_ICON_REPO=vinceliuice/WhiteSur-icon-theme
WS_ICON_REV=73d8040da51a9ed74e47c7366e7e9ff437601a5c
WS_CURSOR_REPO=vinceliuice/WhiteSur-cursors
WS_CURSOR_REV=e190baf618ed95ee217d2fd45589bd309b37672b

log()  { echo "[setup] $*"; }
step() { echo "==> $*"; }
done_mark() { touch "$STATE/$1.done"; }
is_done()   { [ -f "$STATE/$1.done" ]; }

retry() { # retry N cmd...
  local n=$1; shift; local i
  for i in $(seq 1 "$n"); do "$@" && return 0; log "attempt $i/$n failed: $*"; sleep 3; done
  return 1
}

# Download a GitHub repo snapshot at a commit into $3. Tarball first, git as fallback.
fetch_repo() { # repo rev dest
  local repo=$1 rev=$2 dest=$3
  rm -rf "$dest"; mkdir -p "$dest"
  if curl -fsSL --retry 3 "https://codeload.github.com/$repo/tar.gz/$rev" | tar -xz -C "$dest" --strip-components=1; then
    return 0
  fi
  log "tarball download failed for $repo, trying git"
  rm -rf "$dest"; mkdir -p "$dest"
  ( cd "$dest" && git init -q && git remote add origin "https://github.com/$repo" \
      && git fetch -q --depth 1 origin "$rev" && git checkout -q FETCH_HEAD )
}

# ---------------------------------------------------------------- stage 1: base system
if ! is_done base; then
  step "Configuring base system"
  mkdir -p /etc/apt/apt.conf.d /etc/dpkg/dpkg.cfg.d
  # apt's privilege drop to _apt does not work under proot
  echo 'APT::Sandbox::User "root";' > /etc/apt/apt.conf.d/99ubuntudesk-proot
  cat > /etc/apt/apt.conf.d/99ubuntudesk-misc <<'EOF'
APT::Install-Recommends "false";
APT::Install-Suggests "false";
Dpkg::Use-Pty "0";
Acquire::Retries "3";
EOF
  # keep the rootfs small: no docs/man pages
  cat > /etc/dpkg/dpkg.cfg.d/01-ubuntudesk-nodoc <<'EOF'
path-exclude /usr/share/doc/*
path-include /usr/share/doc/*/copyright
path-exclude /usr/share/man/*
path-exclude /usr/share/info/*
EOF
  # services cannot be started inside proot
  printf '#!/bin/sh\nexit 101\n' > /usr/sbin/policy-rc.d; chmod 755 /usr/sbin/policy-rc.d
  rm -f /etc/update-motd.d/60-unminimize 2>/dev/null
  done_mark base
fi

# ---------------------------------------------------------------- stage 2: packages
PKGS=(
  # window manager, desktop background, settings, apps
  xfwm4 xfdesktop4 xfce4-settings xfconf xfce4-taskmanager xfce4-screenshooter
  thunar thunar-archive-plugin xfce4-terminal mousepad ristretto engrampa
  galculator gvfs
  # Ubuntu Desk agent (talks to the Android shell): Python + GTK + window list
  python3 python3-gi gir1.2-gtk-3.0 gir1.2-wnck-3.0
  # apps export their menus to the Android menu bar
  appmenu-gtk3-module appmenu-gtk2-module
  # X server reachable over VNC
  tigervnc-standalone-server tigervnc-tools x11-xserver-utils x11-utils xfonts-base xauth
  dbus dbus-x11 dconf-cli dconf-service dconf-gsettings-backend at-spi2-core
  # look
  gtk2-engines-murrine gtk2-engines-pixbuf adwaita-icon-theme hicolor-icon-theme
  librsvg2-common gnome-themes-extra
  fonts-inter fonts-inter-variable fonts-dejavu-core fonts-noto-color-emoji fonts-noto-core
  # tools
  sudo locales tzdata ca-certificates curl wget git xz-utils unzip zip nano less
  procps psmisc file htop xdg-utils desktop-file-utils gpg
)
if ! is_done packages-v4; then
  step "Updating package lists"
  retry 3 apt-get update || { log "apt-get update failed: check the internet connection"; exit 10; }
  step "Upgrading base packages"
  retry 2 apt-get -y -o Dpkg::Options::=--force-confold dist-upgrade || log "upgrade failed, continuing"
  step "Installing the desktop (${#PKGS[@]} packages + dependencies, roughly 350-500 MB download)"
  if ! retry 3 apt-get install -y -o Dpkg::Options::=--force-confold "${PKGS[@]}"; then
    log "apt-get install failed; trying to repair and continue"
    apt-get -y -f install
    retry 2 apt-get install -y "${PKGS[@]}" || { log "package installation failed"; exit 11; }
  fi
  # the Android app draws the menu bar, dock and notifications: drop what an older version installed
  apt-get -y purge plank xfce4-panel xfce4-whiskermenu-plugin xfce4-appmenu-plugin xfce4-notifyd \
      appmenu-registrar xfce4-appfinder >/dev/null 2>&1 || true
  sed -i 's/^# *en_US.UTF-8/en_US.UTF-8/' /etc/locale.gen 2>/dev/null
  locale-gen en_US.UTF-8 >/dev/null 2>&1 || true
  update-locale LANG=en_US.UTF-8 >/dev/null 2>&1 || true
  apt-get clean
  done_mark packages-v4
fi

# ---------------------------------------------------------------- stage 3: web browser (required)
# Ubuntu's own firefox package is a snap shim that cannot work in proot. Firefox comes from
# Mozilla's APT repository; if that fails, GNOME Web (Epiphany, a normal Ubuntu package) is used.
browser_ok() { [ -x /usr/bin/firefox ] || [ -x /usr/bin/epiphany-browser ] || [ -x /usr/bin/epiphany ]; }
if ! is_done browser; then
  step "Installing the web browser (Firefox)"
  install -d -m 0755 /etc/apt/keyrings
  if [ ! -x /usr/bin/firefox ] && curl -fsSL --retry 3 https://packages.mozilla.org/apt/repo-signing-key.gpg \
        -o /etc/apt/keyrings/packages.mozilla.org.asc; then
    echo "deb [signed-by=/etc/apt/keyrings/packages.mozilla.org.asc] https://packages.mozilla.org/apt mozilla main" \
      > /etc/apt/sources.list.d/mozilla.list
    cat > /etc/apt/preferences.d/mozilla <<'EOF'
Package: *
Pin: origin packages.mozilla.org
Pin-Priority: 1000

Package: firefox*
Pin: release o=Ubuntu
Pin-Priority: -1
EOF
    retry 2 apt-get update && retry 2 apt-get install -y firefox || log "Firefox could not be installed"
    # a broken repo entry must not block later apt runs
    [ -x /usr/bin/firefox ] || rm -f /etc/apt/sources.list.d/mozilla.list
  fi
  if [ ! -x /usr/bin/firefox ]; then
    step "Installing the web browser (GNOME Web)"
    retry 3 apt-get install -y epiphany-browser || log "GNOME Web could not be installed"
  fi
  apt-get clean
  if browser_ok; then
    done_mark browser
  else
    log "no web browser could be installed: check the internet connection and tap Repair"
    exit 12
  fi
fi

# ---------------------------------------------------------------- stage 3b: more apps
# Documents, media, office, games. Each is optional: a missing package never stops setup.
EXTRA_APPS=(
  atril parole abiword gnumeric xfce4-notes xfce4-dict catfish
  gnome-mines gnome-sudoku aisleriot gnome-chess gnome-2048 quadrapassel gucharmap
)
if ! is_done apps-v1; then
  step "Installing more apps (documents, media, office, games)"
  if ! retry 2 apt-get install -y -o Dpkg::Options::=--force-confold "${EXTRA_APPS[@]}"; then
    for p in "${EXTRA_APPS[@]}"; do
      apt-get install -y -o Dpkg::Options::=--force-confold "$p" >/dev/null 2>&1 || log "skipped $p"
    done
  fi
  apt-get clean
  done_mark apps-v1
fi

# ---------------------------------------------------------------- stage 4: WhiteSur theme
if ! is_done theme; then
  step "Installing the WhiteSur (macOS-style) theme"
  TMPD=$(mktemp -d)
  ok=1
  # GTK / xfwm4 theme: prebuilt release tarballs
  for v in Light Dark; do
    if curl -fsSL --retry 3 "https://raw.githubusercontent.com/$WS_GTK_REPO/$WS_GTK_REV/release/WhiteSur-$v.tar.xz" -o "$TMPD/gtk-$v.tar.xz"; then
      tar -xJf "$TMPD/gtk-$v.tar.xz" -C /usr/share/themes/ || ok=0
    else ok=0; fi
  done
  # icons
  if fetch_repo "$WS_ICON_REPO" "$WS_ICON_REV" "$TMPD/icons"; then
    ( cd "$TMPD/icons" && bash ./install.sh -d /usr/share/icons -t default ) >/dev/null 2>&1 || ok=0
  else ok=0; fi
  # cursors
  if fetch_repo "$WS_CURSOR_REPO" "$WS_CURSOR_REV" "$TMPD/cursors"; then
    rm -rf /usr/share/icons/WhiteSur-cursors
    cp -r "$TMPD/cursors/dist" /usr/share/icons/WhiteSur-cursors || ok=0
  else ok=0; fi
  rm -rf "$TMPD"
  for d in /usr/share/icons/WhiteSur /usr/share/icons/WhiteSur-dark /usr/share/icons/WhiteSur-light; do
    [ -d "$d" ] && gtk-update-icon-cache -q -f "$d" 2>/dev/null
  done
  if [ $ok = 1 ] && [ -d /usr/share/themes/WhiteSur-Light ]; then
    done_mark theme
  else
    log "theme download was incomplete; the desktop falls back to the default look (re-run setup to retry)"
  fi
fi

# ---------------------------------------------------------------- stage 5: desktop configuration
step "Writing the desktop configuration"
install -m 0755 "$ASSETS/start-desktop.sh" /usr/local/bin/ubuntudesk-start 2>/dev/null
rm -f /usr/local/bin/ubuntudesk-session-init
mkdir -p /usr/share/backgrounds/ubuntudesk
cp -f "$ASSETS/wallpaper.jpg" /usr/share/backgrounds/ubuntudesk/dusk.jpg 2>/dev/null
cp -f "$ASSETS/wallpaper-silk.jpg" /usr/share/backgrounds/ubuntudesk/silk.jpg 2>/dev/null
cp -f "$ASSETS/wallpaper-silk-dark.jpg" /usr/share/backgrounds/ubuntudesk/silk-dark.jpg 2>/dev/null
ln -sf silk.jpg /usr/share/backgrounds/ubuntudesk/default.jpg

# Web browser: default for links, and the "Safari" spot in the dock
BROWSER_DESKTOP=""
for d in firefox.desktop org.gnome.Epiphany.desktop epiphany.desktop; do
  [ -f "/usr/share/applications/$d" ] && { BROWSER_DESKTOP=$d; break; }
done
echo "$BROWSER_DESKTOP" > "$ASSETS/browser"
for b in /usr/bin/firefox /usr/bin/epiphany-browser; do
  [ -x "$b" ] && { update-alternatives --set x-www-browser "$b" >/dev/null 2>&1; break; }
done

# Links opened inside Linux (mail, documents, terminal) go to the phone's own browser, which uses
# Android's network directly. Firefox / GNOME Web stay in Apps for sites that need them.
cat > /usr/share/applications/ubuntudesk-web.desktop <<'EOF'
[Desktop Entry]
Type=Application
Name=Web (phone browser)
Comment=Opens links in Ubuntu Desk's built-in browser
Exec=python3 /usr/share/ubuntudesk/ud-agent.py --open-url %U
Icon=web-browser
NoDisplay=true
MimeType=x-scheme-handler/http;x-scheme-handler/https;
EOF
update-desktop-database -q /usr/share/applications 2>/dev/null
set_link_handler() { # mimeapps.list
  local f=$1
  mkdir -p "$(dirname "$f")"
  grep -q '^\[Default Applications\]' "$f" 2>/dev/null || printf '[Default Applications]\n' >> "$f"
  sed -i -e '/^x-scheme-handler\/http=/d' -e '/^x-scheme-handler\/https=/d' "$f"
  sed -i -e 's|^\[Default Applications\]$|[Default Applications]\nx-scheme-handler/http=ubuntudesk-web.desktop\nx-scheme-handler/https=ubuntudesk-web.desktop|' "$f"
}

# Default profile in /etc/skel, then copied to the homes unless already customised.
SKEL=/etc/skel
XFC=$SKEL/.config/xfce4/xfconf/xfce-perchannel-xml
rm -rf "$SKEL/.config/xfce4/panel" "$SKEL/.config/plank" "$SKEL/.config/autostart"
rm -f "$XFC/xfce4-panel.xml"
mkdir -p "$XFC" "$SKEL/.config/gtk-3.0" "$SKEL/Desktop" "$SKEL/Documents" "$SKEL/Downloads" "$SKEL/Pictures" \
         "$SKEL/Music" "$SKEL/Videos"

cat > "$XFC/xsettings.xml" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xsettings" version="1.0">
  <property name="Net" type="empty">
    <property name="ThemeName" type="string" value="WhiteSur-Light"/>
    <property name="IconThemeName" type="string" value="WhiteSur"/>
    <property name="EnableEventSounds" type="bool" value="false"/>
  </property>
  <property name="Xft" type="empty">
    <property name="DPI" type="int" value="96"/>
    <property name="Antialias" type="int" value="1"/>
    <property name="Hinting" type="int" value="1"/>
    <property name="HintStyle" type="string" value="hintslight"/>
    <property name="RGBA" type="string" value="none"/>
  </property>
  <property name="Gtk" type="empty">
    <property name="CursorThemeName" type="string" value="WhiteSur-cursors"/>
    <property name="CursorThemeSize" type="int" value="24"/>
    <property name="FontName" type="string" value="Inter 10"/>
    <property name="MonospaceFontName" type="string" value="DejaVu Sans Mono 10"/>
    <property name="ButtonImages" type="bool" value="false"/>
    <property name="MenuImages" type="bool" value="true"/>
    <property name="DialogsUseHeader" type="bool" value="true"/>
    <property name="DecorationLayout" type="string" value="close,minimize,maximize:"/>
    <property name="Modules" type="string" value="appmenu-gtk-module"/>
    <property name="ShellShowsMenubar" type="bool" value="true"/>
    <property name="ShellShowsAppmenu" type="bool" value="true"/>
    <property name="OverlayScrolling" type="bool" value="true"/>
  </property>
</channel>
EOF

cat > "$XFC/xfwm4.xml" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfwm4" version="1.0">
  <property name="general" type="empty">
    <property name="theme" type="string" value="WhiteSur-Light"/>
    <property name="button_layout" type="string" value="CHM|"/>
    <property name="title_alignment" type="string" value="center"/>
    <property name="title_font" type="string" value="Inter Semi-Bold 10"/>
    <property name="use_compositing" type="bool" value="true"/>
    <property name="show_dock_shadow" type="bool" value="false"/>
    <property name="show_frame_shadow" type="bool" value="true"/>
    <property name="show_popup_shadow" type="bool" value="true"/>
    <property name="frame_opacity" type="int" value="100"/>
    <property name="workspace_count" type="int" value="1"/>
    <property name="placement_ratio" type="int" value="100"/>
    <property name="placement_mode" type="string" value="center"/>
    <property name="snap_to_border" type="bool" value="true"/>
    <property name="tile_on_move" type="bool" value="true"/>
    <property name="easy_click" type="string" value="Super"/>
    <property name="vblank_mode" type="string" value="off"/>
    <property name="margin_top" type="int" value="24"/>
    <property name="margin_bottom" type="int" value="0"/>
    <property name="margin_left" type="int" value="0"/>
    <property name="margin_right" type="int" value="0"/>
  </property>
</channel>
EOF

cat > "$XFC/xfce4-desktop.xml" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfce4-desktop" version="1.0">
  <property name="backdrop" type="empty">
    <property name="screen0" type="empty">
      <property name="monitorVNC-0" type="empty">
        <property name="workspace0" type="empty">
          <property name="last-image" type="string" value="/usr/share/backgrounds/ubuntudesk/silk.jpg"/>
          <property name="image-style" type="int" value="5"/>
          <property name="color-style" type="int" value="0"/>
        </property>
      </property>
      <property name="monitorscreen" type="empty">
        <property name="workspace0" type="empty">
          <property name="last-image" type="string" value="/usr/share/backgrounds/ubuntudesk/silk.jpg"/>
          <property name="image-style" type="int" value="5"/>
        </property>
      </property>
    </property>
    <property name="single-workspace-mode" type="bool" value="true"/>
    <property name="single-workspace-number" type="int" value="0"/>
  </property>
  <property name="desktop-icons" type="empty">
    <property name="style" type="int" value="0"/>
  </property>
  <property name="desktop-menu" type="empty">
    <property name="show" type="bool" value="true"/>
  </property>
</channel>
EOF

cat > "$SKEL/.config/gtk-3.0/settings.ini" <<'EOF'
[Settings]
gtk-theme-name=WhiteSur-Light
gtk-icon-theme-name=WhiteSur
gtk-cursor-theme-name=WhiteSur-cursors
gtk-font-name=Inter 10
gtk-decoration-layout=close,minimize,maximize:
gtk-overlay-scrolling=true
EOF
printf 'gtk-theme-name="WhiteSur-Light"\ngtk-icon-theme-name="WhiteSur"\ngtk-font-name="Inter 10"\n' > "$SKEL/.gtkrc-2.0"
mkdir -p "$SKEL/.icons/default"
printf '[Icon Theme]\nInherits=WhiteSur-cursors\n' > "$SKEL/.icons/default/index.theme"

# links open in the browser
if [ -n "$BROWSER_DESKTOP" ]; then
  cat > "$SKEL/.config/mimeapps.list" <<EOF
[Default Applications]
x-scheme-handler/http=ubuntudesk-web.desktop
x-scheme-handler/https=ubuntudesk-web.desktop
text/html=$BROWSER_DESKTOP
application/xhtml+xml=$BROWSER_DESKTOP
EOF
fi
# Firefox for a phone. Android 12+ kills an app's child processes beyond a small limit (the
# "phantom process killer"), and the low-memory killer picks the biggest process: both show up as
# "Gah. Your tab just crashed." Keep Firefox to few, small processes.
# Settings go in an enterprise policy: Firefox ignores prefs files in its install folder (checked
# with Firefox 162). Fission (one process per site) can only be turned off from the environment,
# which the launcher below does.
for d in /usr/lib/firefox /usr/lib/firefox-esr; do rm -f "$d/defaults/pref/ubuntudesk.js"; done
mkdir -p /etc/firefox/policies /etc/firefox-esr/policies
cat > /etc/firefox/policies/policies.json <<'EOF'
{
  "policies": {
    "NewTabPage": false,
    "Homepage": {
      "URL": "file:///usr/share/ubuntudesk/start.html",
      "StartPage": "homepage"
    },
    "DisableTelemetry": true,
    "DisableFirefoxStudies": true,
    "DontCheckDefaultBrowser": true,
    "OverrideFirstRunPage": "",
    "OverridePostUpdatePage": "",
    "UserMessaging": {
      "ExtensionRecommendations": false,
      "FeatureRecommendations": false,
      "SkipOnboarding": true,
      "MoreFromMozilla": false
    },
    "Preferences": {
      "dom.ipc.processCount": {
        "Value": 1,
        "Status": "default"
      },
      "dom.ipc.processCount.webIsolated": {
        "Value": 1,
        "Status": "default"
      },
      "dom.ipc.processCount.extension": {
        "Value": 1,
        "Status": "default"
      },
      "dom.ipc.processCount.privilegedabout": {
        "Value": 0,
        "Status": "default"
      },
      "dom.ipc.processCount.file": {
        "Value": 1,
        "Status": "default"
      },
      "dom.ipc.keepProcessesAlive.web": {
        "Value": 0,
        "Status": "default"
      },
      "dom.ipc.keepProcessesAlive.privilegedabout": {
        "Value": 0,
        "Status": "default"
      },
      "dom.ipc.keepProcessesAlive.extension": {
        "Value": 0,
        "Status": "default"
      },
      "dom.ipc.processPrelaunch.enabled": {
        "Value": false,
        "Status": "default"
      },
      "dom.ipc.processPrelaunch.fission.number": {
        "Value": 0,
        "Status": "default"
      },
      "dom.ipc.forkserver.enable": {
        "Value": false,
        "Status": "default"
      },
      "browser.tabs.remote.separatePrivilegedContentProcess": {
        "Value": false,
        "Status": "default"
      },
      "browser.tabs.remote.separatePrivilegedMozillaWebContentProcess": {
        "Value": false,
        "Status": "default"
      },
      "browser.tabs.remote.separateFileUriProcess": {
        "Value": false,
        "Status": "default"
      },
      "browser.newtabpage.preload": {
        "Value": false,
        "Status": "default"
      },
      "extensions.webextensions.remote": {
        "Value": false,
        "Status": "default"
      },
      "network.process.enabled": {
        "Value": false,
        "Status": "default"
      },
      "media.rdd-process.enabled": {
        "Value": false,
        "Status": "default"
      },
      "media.utility-process.enabled": {
        "Value": false,
        "Status": "default"
      },
      "layers.gpu-process.enabled": {
        "Value": false,
        "Status": "default"
      },
      "gfx.webrender.software": {
        "Value": true,
        "Status": "default"
      },
      "layers.acceleration.disabled": {
        "Value": true,
        "Status": "default"
      },
      "browser.ml.enable": {
        "Value": false,
        "Status": "default"
      },
      "browser.ml.chat.enabled": {
        "Value": false,
        "Status": "default"
      },
      "accessibility.force_disabled": {
        "Value": 1,
        "Status": "default"
      },
      "browser.cache.memory.capacity": {
        "Value": 65536,
        "Status": "default"
      },
      "browser.cache.disk.capacity": {
        "Value": 262144,
        "Status": "default"
      },
      "browser.sessionhistory.max_total_viewers": {
        "Value": 0,
        "Status": "default"
      },
      "browser.sessionhistory.max_entries": {
        "Value": 15,
        "Status": "default"
      },
      "browser.tabs.unloadOnLowMemory": {
        "Value": true,
        "Status": "default"
      },
      "browser.sessionstore.resume_from_crash": {
        "Value": true,
        "Status": "default"
      },
      "browser.tabs.crashReporting.sendReport": {
        "Value": false,
        "Status": "default"
      },
      "browser.crashReports.unsubmittedCheck.enabled": {
        "Value": false,
        "Status": "default"
      },
      "browser.aboutwelcome.enabled": {
        "Value": false,
        "Status": "default"
      },
      "browser.startup.homepage_override.mstone": {
        "Value": "ignore",
        "Status": "default"
      },
      "browser.toolbars.bookmarks.visibility": {
        "Value": "never",
        "Status": "default"
      },
      "general.smoothScroll": {
        "Value": true,
        "Status": "default"
      },
      "widget.gtk.global-menu.enabled": {
        "Value": true,
        "Status": "default"
      }
    }
  }
}
EOF
cp -f /etc/firefox/policies/policies.json /etc/firefox-esr/policies/policies.json

# Firefox launcher: the same environment wherever Firefox is started from, and a log of each run
if [ -x /usr/lib/firefox/firefox ]; then
  cat > /usr/local/bin/firefox <<'EOF'
#!/bin/sh
# Ubuntu Desk: runs Firefox with proot-safe settings and keeps its messages for diagnostics.
export MOZ_FAKE_NO_SANDBOX=1 MOZ_DISABLE_CONTENT_SANDBOX=1 MOZ_DISABLE_GMP_SANDBOX=1 \
       MOZ_DISABLE_RDD_SANDBOX=1 MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1 MOZ_DISABLE_UTILITY_SANDBOX=1 \
       MOZ_CRASHREPORTER_DISABLE=1 MOZ_USE_XINPUT2=1 NO_AT_BRIDGE=1 GTK_A11Y=none LIBGL_ALWAYS_SOFTWARE=1 \
       MOZ_FORCE_DISABLE_FISSION=1
LOG=/tmp/firefox.log
[ -f "$LOG" ] && [ "$(wc -c < "$LOG")" -gt 2000000 ] && mv -f "$LOG" "$LOG.old"
echo "=== $(date '+%F %T') firefox $*" >> "$LOG"
exec /usr/lib/firefox/firefox "$@" >> "$LOG" 2>&1
EOF
  chmod 0755 /usr/local/bin/firefox
  # the menu entry should go through the launcher too
  sed -i 's#^Exec=/usr/lib/firefox/firefox#Exec=firefox#' /usr/share/applications/firefox.desktop 2>/dev/null
else
  rm -f /usr/local/bin/firefox
fi

cat > "$SKEL/Documents/Welcome.txt" <<'EOF'
Welcome to Ubuntu Desk.

Touch only (no keyboard or mouse needed):
  tap = click, double tap = double click, long press = right click,
  drag a window's title bar to move it, drag anywhere else to scroll,
  tap-then-drag to select text or drag files, pinch to zoom.
  The keyboard key in the menu bar opens the built-in keyboard.
  Tap the switches icon at the top right for Control Center, the clock for
  notifications and the calendar, the grid icon in the dock for all apps,
  and the magnifier for Spotlight. Swipe up with three fingers for Mission Control.

Mouse and keyboard also work: plug in (USB-OTG) or pair over Bluetooth.

If a Firefox tab crashes: see "Firefox tab crashes" on the app's start screen.
Firefox's own messages are kept in /tmp/firefox.log.
Install more software in the Terminal:  sudo apt install <package>
Your phone storage is at /sdcard ("Phone" in the file manager).
The password of "user" is: ubuntu  (sudo does not ask for it).
EOF

# Desktop user: the session runs as "user" (uid 1000) with password-less sudo
if ! id user >/dev/null 2>&1; then
  groupadd -f -g 1000 user 2>/dev/null
  useradd -m -u 1000 -g 1000 -s /bin/bash -G sudo,audio,video,plugdev -c "Ubuntu Desk" user 2>/dev/null \
    || useradd -m -u 1000 -g 1000 -s /bin/bash -G sudo user
  echo 'user:ubuntu' | chpasswd 2>/dev/null
fi
echo 'user ALL=(ALL:ALL) NOPASSWD: ALL' > /etc/sudoers.d/ubuntudesk
chmod 0440 /etc/sudoers.d/ubuntudesk
# sudo must stay setuid (some unpackers drop the bit)
chmod 4755 /usr/bin/sudo 2>/dev/null
# hide two harmless warnings sudo prints under proot (no audit socket, host name of the phone)
cat > /usr/local/bin/sudo <<'EOF2'
#!/bin/bash
exec /usr/bin/sudo "$@" 2> >(grep -v --line-buffered -e 'unable to send audit message' -e 'unable to resolve host' >&2)
EOF2
chmod 755 /usr/local/bin/sudo

# Apply the default profile to the homes without clobbering later changes
for h in /home/user /root; do
  if [ "$(cat "$h/.config/ubuntudesk-profile" 2>/dev/null)" != "$PROFILE_VERSION" ]; then
    mkdir -p "$h"
    rm -rf "$h/.config/xfce4/panel" "$h/.config/plank" "$h/.config/autostart/ubuntudesk-"*.desktop
    rm -f "$h/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-panel.xml"
    cp -a "$SKEL/." "$h/"
    rm -f "$h/Desktop/README.txt" "$h/.config/ubuntudesk-dconf-v1" "$h/.config/ubuntudesk-appearance"
    echo "$PROFILE_VERSION" > "$h/.config/ubuntudesk-profile"
  fi
  mkdir -p "$h/.config/xfce4/terminal"
  [ -f "$h/.config/xfce4/terminal/terminalrc" ] || cat > "$h/.config/xfce4/terminal/terminalrc" <<'EOF2'
[Configuration]
FontName=DejaVu Sans Mono 11
MiscDefaultGeometry=100x30
ColorBackground=#1e1e1e
ColorForeground=#e6e6e6
MiscMenubarDefault=FALSE
ScrollingBar=TERMINAL_SCROLLBAR_NONE
EOF2
done
for h in /home/user /root; do set_link_handler "$h/.config/mimeapps.list"; done
chown -R 1000:1000 /home/user 2>/dev/null
# phone storage shortcut in the file manager
{ [ -e /home/user/Phone ] || [ -L /home/user/Phone ]; } || ln -s /sdcard /home/user/Phone
grep -q 'file:///sdcard' /home/user/.config/gtk-3.0/bookmarks 2>/dev/null \
  || echo 'file:///sdcard Phone' >> /home/user/.config/gtk-3.0/bookmarks

echo "ubuntudesk-setup 8" > "$STATE/setup-complete"
step "Setup complete"
exit 0
