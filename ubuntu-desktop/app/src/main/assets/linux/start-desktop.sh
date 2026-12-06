#!/bin/bash
# Ubuntu Desk: starts Xvnc + XFCE inside proot. Called by the Android app with
#   UD_WIDTH, UD_HEIGHT, UD_DPI, UD_PORT, UD_APPEARANCE (Light|Dark) in the environment.
set -u
W=${UD_WIDTH:-1600}; H=${UD_HEIGHT:-900}; DPI=${UD_DPI:-96}; PORT=${UD_PORT:-5901}
DISP=:1

if [ "$(id -u)" = 0 ]; then export HOME=/root USER=root LOGNAME=root
else export HOME=/home/user USER=user LOGNAME=user; fi
export SHELL=/bin/bash
cd "$HOME"
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
if locale -a 2>/dev/null | grep -qi '^en_US.utf8$'; then export LANG=en_US.UTF-8; else export LANG=C.UTF-8; fi
export DISPLAY=$DISP
export XDG_RUNTIME_DIR=/tmp/runtime-$USER XDG_SESSION_TYPE=x11 XDG_CURRENT_DESKTOP=XFCE
export NO_AT_BRIDGE=1 GTK_A11Y=none
# global menu bar: GTK apps export their menus to the top bar
export GTK_MODULES=appmenu-gtk-module UBUNTU_MENUPROXY=1
# Firefox / Chromium sandboxes need kernel features proot cannot provide
export MOZ_FAKE_NO_SANDBOX=1 MOZ_DISABLE_CONTENT_SANDBOX=1 MOZ_DISABLE_GMP_SANDBOX=1 \
       MOZ_DISABLE_RDD_SANDBOX=1 MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1 MOZ_DISABLE_UTILITY_SANDBOX=1
export UD_APPEARANCE=${UD_APPEARANCE:-Light}

# macOS-like menu bar: frosted light (or dark) bar with matching text, written before GTK apps start
mkdir -p "$HOME/.config/gtk-3.0"
CSS="$HOME/.config/gtk-3.0/gtk.css"
touch "$CSS"
sed -i '/ubuntudesk-begin/,/ubuntudesk-end/d' "$CSS"
if [ "$UD_APPEARANCE" = Dark ]; then BAR_BG='rgba(30,30,32,0.62)'; BAR_FG='#f2f2f7'
else BAR_BG='rgba(246,246,248,0.62)'; BAR_FG='#1d1d1f'; fi
cat >> "$CSS" <<EOF
/* ubuntudesk-begin (managed by Ubuntu Desk, rewritten at every start) */
.xfce4-panel.background { background-color: $BAR_BG; background-image: none; border: none; }
.xfce4-panel.background button, .xfce4-panel.background label, .xfce4-panel.background menubar > menuitem,
.xfce4-panel.background menubar > menuitem > label { color: $BAR_FG; text-shadow: none; }
.xfce4-panel.background image { -gtk-icon-style: symbolic; color: $BAR_FG; }
/* ubuntudesk-end */
EOF

mkdir -p "$XDG_RUNTIME_DIR" /tmp/.X11-unix /tmp/.ICE-unix
chmod 700 "$XDG_RUNTIME_DIR"; chmod 1777 /tmp/.X11-unix /tmp/.ICE-unix
rm -f /tmp/.X1-lock /tmp/.X11-unix/X1

echo "[desktop] starting Xvnc ${W}x${H} dpi=$DPI port=$PORT"
Xvnc $DISP -geometry "${W}x${H}" -depth 24 -dpi "$DPI" -rfbport "$PORT" -localhost \
     -SecurityTypes None -AlwaysShared -ac -nolisten tcp -pn -desktop "Ubuntu Desk" &
XVNC=$!

for _ in $(seq 1 100); do
  [ -S /tmp/.X11-unix/X1 ] && break
  kill -0 $XVNC 2>/dev/null || { echo "[desktop] Xvnc exited early"; exit 20; }
  sleep 0.2
done
[ -S /tmp/.X11-unix/X1 ] || { echo "[desktop] Xvnc did not create its socket"; kill $XVNC; exit 21; }
echo "[desktop] X server ready"

xsetroot -solid '#2b3a55' 2>/dev/null
echo "[desktop] starting XFCE"
dbus-launch --exit-with-session startxfce4 >/tmp/xfce-session.log 2>&1 &
SESSION=$!

cleanup() { kill $SESSION $XVNC 2>/dev/null; sleep 0.5; kill -9 $SESSION $XVNC 2>/dev/null; }
trap 'cleanup; exit 0' TERM INT HUP
wait -n $XVNC $SESSION
echo "[desktop] session ended"
cleanup
exit 0
