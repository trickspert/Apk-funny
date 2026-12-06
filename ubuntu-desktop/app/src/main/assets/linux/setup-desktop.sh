#!/bin/bash
# Ubuntu Desk: one-time desktop setup, run inside proot as (fake) root.
# Installs XFCE + TigerVNC + Plank and a macOS-style look (WhiteSur theme, top bar, bottom dock).
# Safe to re-run: every stage is skipped once its marker exists.
set -uo pipefail
export DEBIAN_FRONTEND=noninteractive
export LANG=C.UTF-8 LC_ALL=C.UTF-8
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

ASSETS=/usr/share/ubuntudesk
STATE=/var/lib/ubuntudesk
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
  # Ubuntu Base ships "unminimize" hints; silence the interactive notice
  rm -f /etc/update-motd.d/60-unminimize 2>/dev/null
  done_mark base
fi

# ---------------------------------------------------------------- stage 2: packages
PKGS=(
  # desktop
  xfce4-session xfwm4 xfce4-panel xfdesktop4 xfce4-settings xfconf xfce4-appfinder
  xfce4-whiskermenu-plugin xfce4-notifyd xfce4-taskmanager xfce4-screenshooter
  thunar thunar-archive-plugin xfce4-terminal mousepad ristretto engrampa
  plank galculator conky-all python3 gvfs
  # macOS-style global menu bar
  xfce4-appmenu-plugin appmenu-gtk3-module appmenu-gtk2-module appmenu-registrar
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
if ! is_done packages-v3; then
  step "Updating package lists"
  retry 3 apt-get update || { log "apt-get update failed: check the internet connection"; exit 10; }
  step "Upgrading base packages"
  retry 2 apt-get -y -o Dpkg::Options::=--force-confold dist-upgrade || log "upgrade failed, continuing"
  step "Installing the desktop (${#PKGS[@]} packages + dependencies, roughly 400-600 MB download)"
  if ! retry 3 apt-get install -y -o Dpkg::Options::=--force-confold "${PKGS[@]}"; then
    log "apt-get install failed; trying to repair and continue"
    apt-get -y -f install
    retry 2 apt-get install -y "${PKGS[@]}" || { log "package installation failed"; exit 11; }
  fi
  sed -i 's/^# *en_US.UTF-8/en_US.UTF-8/' /etc/locale.gen 2>/dev/null
  locale-gen en_US.UTF-8 >/dev/null 2>&1 || true
  update-locale LANG=en_US.UTF-8 >/dev/null 2>&1 || true
  apt-get clean
  done_mark packages-v3
fi

# ---------------------------------------------------------------- stage 3: Firefox (optional)
# Ubuntu's own firefox package is a snap shim that cannot work in proot; use Mozilla's APT repo.
if ! is_done firefox; then
  step "Installing Firefox from Mozilla's APT repository"
  install -d -m 0755 /etc/apt/keyrings
  if curl -fsSL https://packages.mozilla.org/apt/repo-signing-key.gpg -o /etc/apt/keyrings/packages.mozilla.org.asc; then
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
    if retry 2 apt-get update && retry 2 apt-get install -y firefox; then
      apt-get clean
      done_mark firefox
    else
      log "Firefox could not be installed (skipped; re-run setup later to retry)"
    fi
  else
    log "Mozilla repository key download failed (Firefox skipped)"
  fi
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
    mkdir -p "/usr/share/plank/themes/WhiteSur-$v"
    curl -fsSL --retry 3 "https://raw.githubusercontent.com/$WS_GTK_REPO/$WS_GTK_REV/other/plank/theme-$v/dock.theme" \
      -o "/usr/share/plank/themes/WhiteSur-$v/dock.theme" || ok=0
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
step "Writing the macOS-style desktop layout"
install -m 0755 "$ASSETS/start-desktop.sh" /usr/local/bin/ubuntudesk-start 2>/dev/null
install -m 0755 "$ASSETS/session-init.sh" /usr/local/bin/ubuntudesk-session-init 2>/dev/null
mkdir -p /usr/share/backgrounds/ubuntudesk
cp -f "$ASSETS/wallpaper.jpg" /usr/share/backgrounds/ubuntudesk/dusk.jpg 2>/dev/null
cp -f "$ASSETS/wallpaper-silk.jpg" /usr/share/backgrounds/ubuntudesk/silk.jpg 2>/dev/null
cp -f "$ASSETS/wallpaper-silk-dark.jpg" /usr/share/backgrounds/ubuntudesk/silk-dark.jpg 2>/dev/null
ln -sf silk.jpg /usr/share/backgrounds/ubuntudesk/default.jpg

# Default profile in /etc/skel, then copied to the homes unless already customised.
SKEL=/etc/skel
XFC=$SKEL/.config/xfce4/xfconf/xfce-perchannel-xml
mkdir -p "$XFC" "$SKEL/.config/xfce4/panel" "$SKEL/.config/autostart" "$SKEL/.config/plank/dock1/launchers" \
         "$SKEL/.config/gtk-3.0" "$SKEL/Desktop" "$SKEL/Documents" "$SKEL/Downloads" "$SKEL/Pictures"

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
    <property name="workspace_count" type="int" value="2"/>
    <property name="placement_ratio" type="int" value="100"/>
    <property name="placement_mode" type="string" value="center"/>
    <property name="snap_to_border" type="bool" value="true"/>
    <property name="tile_on_move" type="bool" value="true"/>
    <property name="easy_click" type="string" value="Super"/>
    <property name="vblank_mode" type="string" value="off"/>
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
        <property name="workspace1" type="empty">
          <property name="last-image" type="string" value="/usr/share/backgrounds/ubuntudesk/silk.jpg"/>
          <property name="image-style" type="int" value="5"/>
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
    <property name="icon-size" type="uint" value="56"/>
    <property name="file-icons" type="empty">
      <property name="show-home" type="bool" value="true"/>
      <property name="show-filesystem" type="bool" value="false"/>
      <property name="show-removable" type="bool" value="true"/>
      <property name="show-trash" type="bool" value="true"/>
    </property>
  </property>
</channel>
EOF

# Top bar: menu button | global app menu (bold app name + its menus) | ... | tray | search | control centre | notifications | clock
cat > "$XFC/xfce4-panel.xml" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfce4-panel" version="1.0">
  <property name="configver" type="int" value="2"/>
  <property name="panels" type="array">
    <value type="int" value="1"/>
    <property name="dark-mode" type="bool" value="false"/>
    <property name="panel-1" type="empty">
      <property name="position" type="string" value="p=6;x=0;y=0"/>
      <property name="length" type="double" value="100"/>
      <property name="position-locked" type="bool" value="true"/>
      <property name="size" type="uint" value="26"/>
      <property name="icon-size" type="uint" value="16"/>
      <property name="enter-opacity" type="uint" value="100"/>
      <property name="leave-opacity" type="uint" value="100"/>
      <property name="background-style" type="uint" value="0"/>
      <property name="plugin-ids" type="array">
        <value type="int" value="1"/>
        <value type="int" value="2"/>
        <value type="int" value="3"/>
        <value type="int" value="4"/>
        <value type="int" value="5"/>
        <value type="int" value="6"/>
        <value type="int" value="7"/>
        <value type="int" value="8"/>
      </property>
    </property>
  </property>
  <property name="plugins" type="empty">
    <property name="plugin-1" type="string" value="whiskermenu"/>
    <property name="plugin-2" type="string" value="appmenu">
      <property name="bold-application-name" type="bool" value="true"/>
      <property name="compact-mode" type="bool" value="false"/>
      <property name="expand" type="bool" value="false"/>
    </property>
    <property name="plugin-3" type="string" value="separator">
      <property name="expand" type="bool" value="true"/>
      <property name="style" type="uint" value="0"/>
    </property>
    <property name="plugin-4" type="string" value="systray">
      <property name="square-icons" type="bool" value="true"/>
    </property>
    <property name="plugin-5" type="string" value="launcher">
      <property name="items" type="array">
        <value type="string" value="spotlight.desktop"/>
      </property>
    </property>
    <property name="plugin-6" type="string" value="launcher">
      <property name="items" type="array">
        <value type="string" value="control-center.desktop"/>
      </property>
    </property>
    <property name="plugin-7" type="string" value="notification-plugin"/>
    <property name="plugin-8" type="string" value="clock">
      <property name="mode" type="uint" value="2"/>
      <property name="digital-layout" type="uint" value="3"/>
      <property name="digital-time-format" type="string" value="%a %b %-d  %-I:%M %p"/>
      <property name="digital-time-font" type="string" value="Inter Medium 10"/>
      <property name="tooltip-format" type="string" value="%A %d %B %Y"/>
    </property>
  </property>
</channel>
EOF
mkdir -p "$SKEL/.config/xfce4/panel/launcher-5" "$SKEL/.config/xfce4/panel/launcher-6"
cat > "$SKEL/.config/xfce4/panel/launcher-5/spotlight.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=Search
Comment=Search apps and files (Super+Space)
Exec=xfce4-appfinder --collapsed
Icon=system-search
EOF
cat > "$SKEL/.config/xfce4/panel/launcher-6/control-center.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=Control Center
Comment=All settings
Exec=xfce4-settings-manager
Icon=preferences-system
EOF

cat > "$SKEL/.config/xfce4/panel/whiskermenu-1.rc" <<'EOF'
button-icon=/usr/share/ubuntudesk/menu-icon.svg
button-single-row=false
show-button-title=false
show-button-icon=true
launcher-show-name=true
launcher-show-description=false
favorites=xfce4-terminal.desktop,thunar.desktop,firefox.desktop,org.xfce.mousepad.desktop,xfce-settings-manager.desktop
recent-items-max=8
menu-width=420
menu-height=500
position-search-alternate=true
position-commands-alternate=false
position-categories-alternate=true
view-mode=1
EOF

cat > "$SKEL/.config/gtk-3.0/settings.ini" <<'EOF'
[Settings]
gtk-theme-name=WhiteSur-Light
gtk-icon-theme-name=WhiteSur
gtk-cursor-theme-name=WhiteSur-cursors
gtk-font-name=Inter 10
gtk-decoration-layout=close,minimize,maximize:
EOF
printf 'gtk-theme-name="WhiteSur-Light"\ngtk-icon-theme-name="WhiteSur"\ngtk-font-name="Inter 10"\n' > "$SKEL/.gtkrc-2.0"
mkdir -p "$SKEL/.icons/default"
printf '[Icon Theme]\nInherits=WhiteSur-cursors\n' > "$SKEL/.icons/default/index.theme"

# Dock launchers (only for apps that exist)
add_dock_item() { # name desktop-file
  [ -f "/usr/share/applications/$2" ] || return 0
  printf '[PlankDockItemPreferences]\nLauncher=file:///usr/share/applications/%s\n' "$2" \
    > "$SKEL/.config/plank/dock1/launchers/$1.dockitem"
  DOCK_ITEMS="${DOCK_ITEMS:+$DOCK_ITEMS, }'$1.dockitem'"
}
rm -f "$SKEL/.config/plank/dock1/launchers/"*.dockitem
DOCK_ITEMS=""
add_dock_item thunar thunar.desktop
add_dock_item launchpad xfce4-appfinder.desktop
add_dock_item firefox firefox.desktop
add_dock_item terminal xfce4-terminal.desktop
add_dock_item mousepad org.xfce.mousepad.desktop
add_dock_item ristretto org.xfce.ristretto.desktop
add_dock_item calculator galculator.desktop
add_dock_item taskmanager xfce4-taskmanager.desktop
add_dock_item settings xfce-settings-manager.desktop
# folder + trash at the end, as on a Mac
# a plain launcher: plank's folder "stack" item renders as a black tile on some setups
cat > "$ASSETS/downloads.desktop" <<'DLEOF'
[Desktop Entry]
Type=Application
Name=Downloads
Exec=thunar /home/user/Downloads
Icon=folder-download
Terminal=false
NoDisplay=true
DLEOF
printf '[PlankDockItemPreferences]\nLauncher=file://%s/downloads.desktop\n' "$ASSETS" > "$SKEL/.config/plank/dock1/launchers/downloads.dockitem"
printf '[PlankDockItemPreferences]\nLauncher=docklet://trash\n' > "$SKEL/.config/plank/dock1/launchers/trash.dockitem"
DOCK_ITEMS="$DOCK_ITEMS, 'downloads.dockitem', 'trash.dockitem'"
cat > "$ASSETS/plank.dconf" <<EOF
[dock1]
dock-items=[$DOCK_ITEMS]
theme='WhiteSur-Light'
position='bottom'
alignment='center'
icon-size=46
zoom-enabled=true
zoom-percent=150
hide-mode='none'
pressure-reveal=false
show-dock-item=false
lock-items=false
EOF

# Session helper runs first in every XFCE session (dconf defaults, dock)
cat > "$SKEL/.config/autostart/ubuntudesk-session.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=Ubuntu Desk session helper
Exec=/usr/local/bin/ubuntudesk-session-init
OnlyShowIn=XFCE;
X-XFCE-Autostart-Override=true
NoDisplay=true
EOF
cat > "$SKEL/.config/autostart/ubuntudesk-widgets.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=Desktop widgets
Comment=Calendar, weather and system cards on the desktop
Exec=sh -c "sleep 4; python3 /usr/share/ubuntudesk/weather.py; exec conky -c /usr/share/ubuntudesk/widgets.conf"
OnlyShowIn=XFCE;
EOF
# Things that cannot work in proot
for f in xfce4-power-manager light-locker xscreensaver blueman nm-applet polkit-gnome-authentication-agent-1 \
         xfce-polkit print-applet update-notifier gnome-keyring-pkcs11 gnome-keyring-secrets gnome-keyring-ssh at-spi-dbus-bus; do
  printf '[Desktop Entry]\nHidden=true\n' > "$SKEL/.config/autostart/$f.desktop"
done

rm -f "$SKEL/Desktop/README.txt"
cat > "$SKEL/Documents/Welcome.txt" <<'EOF'
Welcome to Ubuntu Desk.

Mouse and keyboard: plug in (USB-OTG) or pair over Bluetooth; they work directly.
Touch: by default the screen acts as a trackpad. Tap = click, two-finger tap = right click,
two-finger drag = scroll, double-tap-and-hold = drag, pinch = zoom.
Tap the floating button (or press Back) for the toolbar: keyboard, input mode, zoom, stop.

Search apps: Super+Space or the magnifier in the top bar. All settings: the switch icon next to it.
Desktop widgets: remove "Desktop widgets" in Settings > Session and Startup. Weather location:
  echo CITY=Berlin > ~/.config/ubuntudesk/weather.conf   (add UNITS=F for Fahrenheit)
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
  if [ "$(cat "$h/.config/ubuntudesk-profile" 2>/dev/null)" != 2 ]; then
    mkdir -p "$h"; cp -a "$SKEL/." "$h/"
    rm -f "$h/Desktop/README.txt" "$h/.config/ubuntudesk-dconf-v1" "$h/.config/ubuntudesk-appearance"
    echo 2 > "$h/.config/ubuntudesk-profile"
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
chown -R 1000:1000 /home/user 2>/dev/null
# phone storage shortcut in the file manager
{ [ -e /home/user/Phone ] || [ -L /home/user/Phone ]; } || ln -s /sdcard /home/user/Phone
grep -q 'file:///sdcard' /home/user/.config/gtk-3.0/bookmarks 2>/dev/null \
  || echo 'file:///sdcard Phone' >> /home/user/.config/gtk-3.0/bookmarks

echo "ubuntudesk-setup 5" > "$STATE/setup-complete"
step "Setup complete"
exit 0
