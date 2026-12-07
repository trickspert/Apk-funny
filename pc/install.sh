#!/bin/bash
# Installs the Ubuntu Desk session on a Linux PC that already has a desktop.
# After it finishes: log out, pick "Ubuntu Desk" on the login screen, log in.
#
#   sudo ./install.sh              install (or update)
#   sudo ./install.sh --lightdm    also switch the login screen to LightDM (for logins that only offer Wayland)
#   sudo ./install.sh --uninstall  remove it again (installed packages stay)
#
# Supported: Ubuntu, Linux Mint, Pop!_OS, Debian, Zorin, elementary (apt); Fedora (dnf);
# Arch, Manjaro, EndeavourOS (pacman); openSUSE (zypper). An X11 (Xorg) login is needed.
set -u

SHARE=/usr/share/ubuntudesk-pc
BIN=/usr/local/bin/ubuntudesk-session
XSESSION=/usr/share/xsessions/ubuntudesk.desktop
VERSION=2.1.0

# Pinned theme sources (vinceliuice, GPL-3.0)
WS_GTK=vinceliuice/WhiteSur-gtk-theme@d5782652d412137e26fb8ff55b55a5572e4c6995
WS_ICONS=vinceliuice/WhiteSur-icon-theme@73d8040da51a9ed74e47c7366e7e9ff437601a5c
WS_CURSORS=vinceliuice/WhiteSur-cursors@e190baf618ed95ee217d2fd45589bd309b37672b

if [ -t 1 ]; then B=$'\e[1m'; G=$'\e[32m'; Y=$'\e[33m'; R=$'\e[31m'; N=$'\e[0m'; else B= G= Y= R= N=; fi
step() { echo "${B}==>${N} ${B}$*${N}"; }
note() { echo "    $*"; }
warn() { echo "${Y}  ! $*${N}"; }
die()  { echo "${R}  x $*${N}"; exit 1; }

LIGHTDM=0; UNINSTALL=0; ASSUME_YES=0
for a in "$@"; do
  case $a in
    --lightdm) LIGHTDM=1 ;;
    --uninstall|--remove) UNINSTALL=1 ;;
    -y|--yes) ASSUME_YES=1 ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) die "unknown option: $a (try --help)" ;;
  esac
done

if [ "$(id -u)" != 0 ]; then
  echo "Ubuntu Desk needs administrator rights to install packages and the login-screen entry."
  if command -v sudo >/dev/null; then exec sudo -E bash "$0" "$@"; fi
  if command -v pkexec >/dev/null; then exec pkexec bash "$(readlink -f "$0")" "$@"; fi
  die "run this as root"
fi

HERE=$(cd "$(dirname "$0")" && pwd)
# files sit next to this script (installer bundle) or in the repository layout
src() {
  for d in "$HERE" "$HERE/../app/src/main/assets/linux"; do
    [ -e "$d/$1" ] && { echo "$d/$1"; return 0; }
  done
  return 1
}

ask() { # question -> 0 for yes
  [ $ASSUME_YES = 1 ] && return 0
  [ -t 0 ] || return 1
  read -r -p "    $1 [y/N] " r
  case $r in y|Y|yes|Yes) return 0 ;; esac
  return 1
}

# ---------------------------------------------------------------- uninstall
if [ $UNINSTALL = 1 ]; then
  step "Removing Ubuntu Desk"
  rm -rf "$SHARE" "$BIN" "$XSESSION"
  note "Removed. Your personal settings stay in ~/.config/ubuntudesk (delete it if you like)."
  note "The WhiteSur theme stays in /usr/share/themes and /usr/share/icons."
  exit 0
fi

echo
echo "${B}Ubuntu Desk $VERSION for PC${N}: a Liquid Glass desktop session for the Linux you already have."
echo

# ---------------------------------------------------------------- packages
. /etc/os-release 2>/dev/null
step "Installing packages"
PM=
for p in apt-get dnf pacman zypper; do command -v $p >/dev/null && { PM=$p; break; }; done
case $PM in
  apt-get)
    export DEBIAN_FRONTEND=noninteractive
    PK=(xfwm4 xfce4-settings xfconf picom
        python3 python3-gi python3-gi-cairo python3-cairo gir1.2-gtk-3.0 gir1.2-wnck-3.0 gir1.2-keybinder-3.0
        appmenu-gtk3-module appmenu-gtk2-module
        xserver-xorg xinit x11-utils x11-xserver-utils mesa-utils dbus-x11 xdg-utils desktop-file-utils
        network-manager-gnome policykit-1-gnome xfce4-screensaver xfce4-screenshooter xfce4-taskmanager brightnessctl
        fonts-inter gtk2-engines-murrine librsvg2-common gvfs curl ca-certificates gpg xz-utils tar git)
    apt-get update || warn "package list update failed; trying with what is cached"
    # one by one on failure, so a package missing on this release does not stop the rest
    # no "recommended" extras: they pull in whole GNOME pieces on small desktops such as Bodhi
    if ! apt-get install -y --no-install-recommends "${PK[@]}"; then
      for p in "${PK[@]}"; do apt-get install -y --no-install-recommends "$p" >/dev/null 2>&1 || warn "could not install $p"; done
    fi ;;
  dnf)
    PK=(xfwm4 xfce4-settings xfconf picom python3 python3-gobject python3-cairo gtk3 libwnck3 keybinder3
        xorg-x11-server-Xorg xorg-x11-xinit xorg-x11-utils xsetroot xprop glx-utils dbus-x11 xdg-utils desktop-file-utils
        network-manager-applet polkit-gnome xfce4-screensaver xfce4-screenshooter xfce4-taskmanager brightnessctl
        rsms-inter-fonts gtk-murrine-engine librsvg2 curl ca-certificates xz tar)
    dnf install -y --skip-broken "${PK[@]}" || warn "some packages were not installed" ;;
  pacman)
    PK=(xfwm4 xfce4-settings xfconf picom python python-gobject python-cairo gtk3 libwnck3 libkeybinder3
        xorg-server xorg-xinit xorg-xprop xorg-xsetroot xorg-xrandr mesa-utils xdg-utils desktop-file-utils
        network-manager-applet polkit-gnome xfce4-screensaver xfce4-screenshooter xfce4-taskmanager brightnessctl
        inter-font gtk-engine-murrine librsvg curl ca-certificates xz tar)
    pacman -Sy --needed --noconfirm "${PK[@]}" || warn "some packages were not installed" ;;
  zypper)
    PK=(xfwm4 xfce4-settings xfconf picom python3 python3-gobject python3-gobject-Gdk python3-cairo typelib-1_0-Gtk-3_0
        typelib-1_0-Wnck-3_0 typelib-1_0-Keybinder-3_0 xorg-x11-server xinit xprop xsetroot Mesa-demo-x dbus-1-x11 xdg-utils
        NetworkManager-applet polkit-gnome xfce4-screensaver xfce4-screenshooter xfce4-taskmanager brightnessctl
        google-inter-fonts gtk2-engine-murrine librsvg curl ca-certificates xz tar)
    zypper --non-interactive install "${PK[@]}" || warn "some packages were not installed" ;;
  *) warn "no supported package manager found: install xfwm4, xfce4-settings, picom, python3-gi, Wnck 3 and Keybinder 3 yourself" ;;
esac

# the shell and agent cannot run without these: stop with a clear message
python3 - <<'EOF' || die "Python GTK bindings are missing (python3-gi, gir1.2-gtk-3.0, gir1.2-wnck-3.0, python3-gi-cairo)"
import gi
gi.require_version('Gtk', '3.0'); gi.require_version('Wnck', '3.0')
from gi.repository import Gtk, Wnck
import cairo
EOF
command -v xfwm4 >/dev/null || die "xfwm4 (the window manager) is missing"
python3 -c "import gi; gi.require_version('Keybinder', '3.0')" 2>/dev/null ||
  warn "Keybinder 3 is missing: Super-key shortcuts will be off"
command -v picom >/dev/null || warn "picom is missing: glass is drawn without live blur"

# ---------------------------------------------------------------- web browser
has_browser() {
  for b in firefox firefox-esr google-chrome google-chrome-stable chromium chromium-browser brave-browser \
           microsoft-edge vivaldi epiphany epiphany-browser librewolf zen-browser; do command -v $b >/dev/null && return 0; done
  for d in /var/lib/flatpak/exports/share/applications /var/lib/snapd/desktop/applications; do
    ls "$d" 2>/dev/null | grep -qiE 'firefox|chrom|brave|librewolf|zen' && return 0
  done
  return 1
}
if ! has_browser; then
  step "Installing a web browser (Firefox)"
  case $PM in
    apt-get)
      # Ubuntu 22.04+ (and Bodhi, Mint, Zorin built on it) only has a snap stub for Firefox in apt:
      # use Mozilla's own signed apt repository instead
      if apt-cache policy firefox 2>/dev/null | grep -q 'Candidate:.*snap'; then
        install -d -m 0755 /etc/apt/keyrings
        if curl -fsSL --retry 3 https://packages.mozilla.org/apt/repo-signing-key.gpg -o /etc/apt/keyrings/packages.mozilla.org.asc &&
           gpg --show-keys --with-colons /etc/apt/keyrings/packages.mozilla.org.asc 2>/dev/null |
             grep -q '^fpr:::::::::35BAA0B33E9EB396F59CA838C0BA5CE6DC6315A3:'; then
          echo "deb [signed-by=/etc/apt/keyrings/packages.mozilla.org.asc] https://packages.mozilla.org/apt mozilla main" \
            > /etc/apt/sources.list.d/mozilla.list
          printf 'Package: *\nPin: origin packages.mozilla.org\nPin-Priority: 1000\n' > /etc/apt/preferences.d/mozilla
          apt-get update >/dev/null
          apt-get install -y firefox || { warn "Firefox could not be installed"; rm -f /etc/apt/sources.list.d/mozilla.list; }
        else
          warn "Mozilla's signing key could not be fetched or checked; skipping Firefox"
          rm -f /etc/apt/keyrings/packages.mozilla.org.asc
        fi
      else
        apt-get install -y firefox || apt-get install -y firefox-esr || warn "Firefox could not be installed"
      fi
      has_browser || { note "installing GNOME Web instead"; apt-get install -y --no-install-recommends epiphany-browser || warn "no browser could be installed"; } ;;
    dnf) dnf install -y firefox || warn "Firefox could not be installed" ;;
    pacman) pacman -S --needed --noconfirm firefox || warn "Firefox could not be installed" ;;
    zypper) zypper --non-interactive install MozillaFirefox || warn "Firefox could not be installed" ;;
  esac
fi

# ---------------------------------------------------------------- theme
fetch() { # owner/repo@rev dest: tarball first, git as a fallback
  local repo=${1%@*} rev=${1#*@} dest=$2
  rm -rf "$dest"; mkdir -p "$dest"
  curl -fsSL --retry 3 "https://codeload.github.com/$repo/tar.gz/$rev" | tar -xz -C "$dest" --strip-components=1 && return 0
  rm -rf "$dest"; mkdir -p "$dest"
  command -v git >/dev/null &&
    ( cd "$dest" && git init -q && git remote add origin "https://github.com/$repo" &&
      git fetch -q --depth 1 origin "$rev" && git checkout -q FETCH_HEAD )
}
if [ -d /usr/share/themes/WhiteSur-Light ] && [ -d /usr/share/icons/WhiteSur ] && [ -d /usr/share/icons/WhiteSur-cursors ]; then
  step "WhiteSur theme already installed"
else
  step "Installing the WhiteSur theme (window frames, icons, cursors)"
  T=$(mktemp -d)
  ok=1
  repo=${WS_GTK%@*} rev=${WS_GTK#*@}
  for v in Light Dark; do
    if ! curl -fsSL --retry 3 "https://raw.githubusercontent.com/$repo/$rev/release/WhiteSur-$v.tar.xz" -o "$T/$v.tar.xz"; then
      [ -d "$T/gtk/release" ] || fetch "$WS_GTK" "$T/gtk"
      cp "$T/gtk/release/WhiteSur-$v.tar.xz" "$T/$v.tar.xz" 2>/dev/null
    fi
    if [ -s "$T/$v.tar.xz" ]; then
      tar -xJf "$T/$v.tar.xz" -C /usr/share/themes/ || ok=0
    else ok=0; fi
  done
  if fetch "$WS_ICONS" "$T/icons"; then
    ( cd "$T/icons" && bash ./install.sh -d /usr/share/icons -t default ) >/dev/null 2>&1 || ok=0
  else ok=0; fi
  if fetch "$WS_CURSORS" "$T/cursors"; then
    rm -rf /usr/share/icons/WhiteSur-cursors && cp -r "$T/cursors/dist" /usr/share/icons/WhiteSur-cursors || ok=0
  else ok=0; fi
  rm -rf "$T"
  for d in /usr/share/icons/WhiteSur /usr/share/icons/WhiteSur-dark; do
    [ -d "$d" ] && gtk-update-icon-cache -q -f "$d" 2>/dev/null
  done
  [ $ok = 1 ] || warn "part of the theme could not be downloaded (no internet?): run the installer again later"
fi

# ---------------------------------------------------------------- files
step "Installing Ubuntu Desk"
mkdir -p "$SHARE/xfconf" /usr/share/xsessions
for f in ud-shell.py autostart.py picom.conf; do
  install -m 0644 "$(src $f)" "$SHARE/$f" || die "missing file: $f"
done
install -m 0644 "$(src ud-agent.py)" "$SHARE/ud-agent.py" || die "missing file: ud-agent.py"
for f in wallpaper-silk.jpg wallpaper-silk-dark.jpg; do
  install -m 0644 "$(src $f)" "$SHARE/$f" || warn "missing wallpaper $f"
done
for f in "$(dirname "$(src picom.conf)")"/xfconf/*.xml; do install -m 0644 "$f" "$SHARE/xfconf/"; done
install -m 0755 "$(src ubuntudesk-session)" "$BIN" || die "missing file: ubuntudesk-session"
# the browser the dock puts in the Safari spot
for d in firefox.desktop firefox_firefox.desktop org.mozilla.firefox.desktop firefox-esr.desktop google-chrome.desktop \
         chromium.desktop chromium_chromium.desktop chromium-browser.desktop brave-browser.desktop org.gnome.Epiphany.desktop; do
  for dir in /usr/share/applications /var/lib/snapd/desktop/applications /var/lib/flatpak/exports/share/applications; do
    [ -f "$dir/$d" ] && { echo "$d" > "$SHARE/browser"; break 2; }
  done
done
cat > "$XSESSION" <<EOF
[Desktop Entry]
Type=Application
Name=Ubuntu Desk
Comment=Liquid Glass desktop: menu bar, Dock, Spotlight and Control Center
Exec=$BIN
TryExec=$BIN
DesktopNames=XFCE
Keywords=ubuntudesk;liquid;glass;
EOF
python3 "$SHARE/ud-shell.py" --check >/dev/null || die "the shell failed its self-test"
note "files: $SHARE, $BIN, $XSESSION"

# ---------------------------------------------------------------- login screen
DM=$(basename "$(readlink -f /etc/systemd/system/display-manager.service 2>/dev/null)" .service)
x11_login_ok=1
if [ "$DM" = gdm ] || [ "$DM" = gdm3 ]; then
  have_x=0
  for p in /usr/libexec/gdm-x-session /usr/lib/gdm-x-session /usr/lib/gdm3/gdm-x-session /usr/libexec/gdm3/gdm-x-session; do
    [ -x "$p" ] && have_x=1
  done
  [ $have_x = 0 ] && x11_login_ok=0
fi
if [ $LIGHTDM = 1 ] || { [ $x11_login_ok = 0 ] && {
     warn "this login screen ($DM) cannot start X11 sessions, so Ubuntu Desk would not be listed"
     ask "Switch the login screen to LightDM (you can switch back later)?"; }; }; then
  step "Switching the login screen to LightDM"
  case $PM in
    apt-get) echo "lightdm shared/default-x-display-manager select lightdm" | debconf-set-selections
             apt-get install -y lightdm slick-greeter || apt-get install -y lightdm lightdm-gtk-greeter
             dpkg-reconfigure -f noninteractive lightdm 2>/dev/null
             echo /usr/sbin/lightdm > /etc/X11/default-display-manager ;;
    dnf)     dnf install -y lightdm lightdm-gtk ;;
    pacman)  pacman -S --needed --noconfirm lightdm lightdm-gtk-greeter ;;
    zypper)  zypper --non-interactive install lightdm lightdm-gtk-greeter ;;
  esac
  systemctl disable gdm gdm3 sddm 2>/dev/null
  systemctl enable lightdm --force && note "LightDM is the login screen after the next restart."
  note "To go back to GDM later: sudo systemctl enable gdm3 --force (or gdm) and restart."
elif [ $x11_login_ok = 0 ]; then
  warn "skipped: from a text console (Ctrl+Alt+F3) you can still run: startx $BIN"
fi

echo
echo "${G}${B}Done.${N} To use it:"
echo "  1. Log out."
echo "  2. On the login screen, click your name, then the ${B}gear/session button${N} and choose ${B}Ubuntu Desk${N}."
echo "     (Ubuntu: the gear at the bottom right. Bodhi, Mint and other LightDM screens: the small"
echo "      session icon next to your name or at the top of the screen.)"
echo "  3. Log in. Press ${B}Super + /${N} any time for the keyboard shortcuts."
echo "  Your normal desktop is still there: choose it again at the login screen to go back."
echo "  If something looks wrong, the log is ~/.config/ubuntudesk/session.log"
