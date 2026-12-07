#!/bin/bash
# Ubuntu Desk: starts the X session inside proot. Called by the Android app with
#   UD_WIDTH, UD_HEIGHT, UD_DPI, UD_APPEARANCE (Light|Dark),
#   UD_MARGIN_TOP, UD_MARGIN_BOTTOM (X pixels kept free for the Android menu bar and dock)
# in the environment. VNC and the agent listen on Unix sockets in $UD_SOCK_DIR (inside the app's
# private storage, so no other app can reach them). UD_PORT additionally opens a localhost TCP
# port (only used by the host test harness).
set -u
W=${UD_WIDTH:-1600}; H=${UD_HEIGHT:-900}; DPI=${UD_DPI:-96}
SOCK_DIR=${UD_SOCK_DIR:-/tmp/.ud}
MTOP=${UD_MARGIN_TOP:-24}; MBOTTOM=${UD_MARGIN_BOTTOM:-0}
DISP=:1

if [ "$(id -u)" = 0 ]; then export HOME=/root USER=root LOGNAME=root
else export HOME=/home/user USER=user LOGNAME=user; fi
export SHELL=/bin/bash
cd "$HOME"
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
if locale -a 2>/dev/null | grep -qi '^en_US.utf8$'; then export LANG=en_US.UTF-8; else export LANG=C.UTF-8; fi
export DISPLAY=$DISP
export XDG_RUNTIME_DIR=/tmp/runtime-$USER XDG_SESSION_TYPE=x11 XDG_CURRENT_DESKTOP=XFCE XDG_SESSION_DESKTOP=xfce
export NO_AT_BRIDGE=1 GTK_A11Y=none
# apps export their menus to the menu bar drawn by the Android app (via ud-agent)
export GTK_MODULES=appmenu-gtk-module UBUNTU_MENUPROXY=1
# browser sandboxes need kernel features proot cannot provide; no GPU either
export MOZ_FAKE_NO_SANDBOX=1 MOZ_DISABLE_CONTENT_SANDBOX=1 MOZ_DISABLE_GMP_SANDBOX=1 \
       MOZ_DISABLE_RDD_SANDBOX=1 MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1 MOZ_DISABLE_UTILITY_SANDBOX=1 \
       MOZ_USE_XINPUT2=1 MOZ_CRASHREPORTER_DISABLE=1 MOZ_FORCE_DISABLE_FISSION=1
export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1 WEBKIT_DISABLE_COMPOSITING_MODE=1 WEBKIT_DISABLE_DMABUF_RENDERER=1
export LIBGL_ALWAYS_SOFTWARE=1
export UD_APPEARANCE=${UD_APPEARANCE:-Light}

mkdir -p "$XDG_RUNTIME_DIR" /tmp/.X11-unix /tmp/.ICE-unix "$SOCK_DIR"
chmod 700 "$XDG_RUNTIME_DIR" "$SOCK_DIR"; chmod 1777 /tmp/.X11-unix /tmp/.ICE-unix
rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 "$SOCK_DIR/vnc.sock" "$SOCK_DIR/agent.sock"

TCP=(-rfbport -1)
[ -n "${UD_PORT:-}" ] && TCP=(-rfbport "$UD_PORT" -localhost)
echo "[desktop] starting Xvnc ${W}x${H} dpi=$DPI"
Xvnc $DISP -geometry "${W}x${H}" -depth 24 -dpi "$DPI" "${TCP[@]}" \
     -rfbunixpath "$SOCK_DIR/vnc.sock" -rfbunixmode 0600 \
     -SecurityTypes None -AlwaysShared -ac -nolisten tcp -pn -desktop "Ubuntu Desk" &
XVNC=$!

for _ in $(seq 1 100); do
  [ -S /tmp/.X11-unix/X1 ] && break
  kill -0 $XVNC 2>/dev/null || { echo "[desktop] Xvnc exited early"; exit 20; }
  sleep 0.2
done
[ -S /tmp/.X11-unix/X1 ] || { echo "[desktop] Xvnc did not create its socket"; kill $XVNC; exit 21; }
echo "[desktop] X server ready"
xsetroot -solid '#8e8a93' 2>/dev/null

# Session D-Bus services that are useless inside proot are masked so they never start and do not
# count against Android's child-process limit (disk monitors, file metadata, accessibility bus).
SVC=$HOME/.local/share/dbus-1/services
mkdir -p "$SVC"
for n in org.gtk.vfs.UDisks2VolumeMonitor org.gtk.vfs.GoaVolumeMonitor org.gtk.vfs.AfcVolumeMonitor \
         org.gtk.vfs.MTPVolumeMonitor org.gtk.vfs.GPhoto2VolumeMonitor org.gtk.vfs.Metadata org.a11y.Bus; do
  printf '[D-BUS Service]\nName=%s\nExec=/bin/false\n' "$n" > "$SVC/$n.service"
done

# session bus for xfconf, gvfs, menus and notifications
eval "$(dbus-launch --sh-syntax)"
export DBUS_SESSION_BUS_ADDRESS
DBUS_PID=${DBUS_SESSION_BUS_PID:-}

# window manager margins: the Android menu bar and dock sit on top of the X screen
xset_margin() { # name value
  xfconf-query -c xfwm4 -p "/general/$1" -s "$2" 2>/dev/null \
    || xfconf-query -c xfwm4 -p "/general/$1" -n -t int -s "$2" 2>/dev/null
}
xset_margin margin_top "$MTOP"
xset_margin margin_bottom "$MBOTTOM"

LOG=/tmp/ubuntudesk-session.log
: > "$LOG"
# Android 12+ kills an app's child processes beyond a small total, so the session stays lean:
# one supervisor (this shell) restarts components that exit, no helper shell per component.
declare -A CMD PID FAILS STARTED
start_part() { # name
  local name=$1
  eval "${CMD[$name]}" >>"$LOG" 2>&1 &
  PID[$name]=$!
  STARTED[$name]=$(date +%s)
}
part() { CMD[$1]=$2; FAILS[$1]=0; start_part "$1"; }

echo "[desktop] starting the agent"
part agent "exec python3 /usr/share/ubuntudesk/ud-agent.py"
for _ in $(seq 1 75); do [ -S "$SOCK_DIR/agent.sock" ] && break; sleep 0.2; done
[ -S "$SOCK_DIR/agent.sock" ] || echo "[desktop] agent did not start (see $LOG)"

echo "[desktop] starting the window manager"
part settings "exec xfsettingsd --no-daemon --replace"
part wm "exec xfwm4 --compositor=on --replace"
part desktop "exec xfdesktop"

# (no desktop widgets: the calendar is in Notification Center, and every process counts
#  towards Android's limit on an app's child processes)

cleanup() {
  trap - TERM INT HUP
  for n in "${!PID[@]}"; do kill "${PID[$n]}" 2>/dev/null; done
  kill $XVNC 2>/dev/null
  [ -n "$DBUS_PID" ] && kill "$DBUS_PID" 2>/dev/null
  sleep 0.5
  kill -9 $XVNC 2>/dev/null
}
trap 'cleanup; exit 0' TERM INT HUP
echo "[desktop] ready"
while kill -0 $XVNC 2>/dev/null; do
  sleep 2 & wait $!
  for n in "${!PID[@]}"; do
    [ "${PID[$n]}" = 0 ] && continue
    kill -0 "${PID[$n]}" 2>/dev/null && continue
    wait "${PID[$n]}" 2>/dev/null; code=$?
    [ $(( $(date +%s) - STARTED[$n] )) -gt 30 ] && FAILS[$n]=0
    FAILS[$n]=$(( FAILS[$n] + 1 ))
    if [ "${FAILS[$n]}" -ge 5 ]; then
      echo "[desktop] $n keeps exiting ($code); giving up" >>"$LOG"; PID[$n]=0; continue
    fi
    echo "[desktop] $n exited ($code), restarting" >>"$LOG"
    start_part "$n"
  done
done
echo "[desktop] X server ended"
cleanup
exit 0
