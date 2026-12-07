#!/usr/bin/env bash
# Runs the same rootfs + proot flow as the Android app on a normal x86_64 Linux host,
# using a static (NDK-built) proot. Lets the setup/start scripts be tested without a phone.
#   tools/host-test.sh <proot-static> <loader> <ubuntu-base-amd64.tar.gz> <workdir> setup|start|shell [cmd]
set -euo pipefail
PROOT=$1; LOADER=$2; TARBALL=$3; WORK=$4; MODE=$5; shift 5
HERE="$(cd "$(dirname "$0")/.." && pwd)"
ROOTFS=$WORK/rootfs
mkdir -p "$WORK/tmp" "$WORK/shm"
if [ ! -d "$ROOTFS/usr" ]; then
  mkdir -p "$ROOTFS"
  python3 -I -c "import tarfile,sys; t=tarfile.open(sys.argv[1]); t.extractall(sys.argv[2], members=[m for m in t.getmembers() if not (m.ischr() or m.isblk() or m.isfifo())], filter=\"tar\")" "$TARBALL" "$ROOTFS"
  # what RootfsInstaller.postExtract does
  rm -f "$ROOTFS/etc/resolv.conf"; printf 'nameserver 8.8.8.8\nnameserver 1.1.1.1\n' > "$ROOTFS/etc/resolv.conf"
  printf '127.0.0.1 localhost ubuntu-desk\n::1 localhost ip6-localhost ip6-loopback\n' > "$ROOTFS/etc/hosts"
  echo ubuntu-desk > "$ROOTFS/etc/hostname"
  chmod 1777 "$ROOTFS/tmp"
fi
mkdir -p "$ROOTFS/usr/share/ubuntudesk"; cp "${ASSET_DIR:-$HERE/app/src/main/assets/linux}"/* "$ROOTFS/usr/share/ubuntudesk/" 2>/dev/null || true
case $MODE in
  setup) CMD=(/bin/bash /usr/share/ubuntudesk/setup-desktop.sh) ;;
  start) CMD=(/bin/bash /usr/share/ubuntudesk/start-desktop.sh) ;;
  userstart) CMD=(/bin/bash /usr/share/ubuntudesk/start-desktop.sh) ;;
  usershell) CMD=(/bin/bash -lc "$*") ;;
  shell) CMD=(/bin/bash -lc "$*") ;;
esac
# Host-only: pass an HTTPS proxy and its CA through to the guest when the test host needs one
EXTRA=()
if [ -n "${HTTPS_PROXY:-${https_proxy:-}}" ]; then
  P=${HTTPS_PROXY:-$https_proxy}
  EXTRA+=(HTTPS_PROXY=$P https_proxy=$P)
  if [ -n "${HOST_CA:-}" ]; then
    cp "$HOST_CA" "$ROOTFS/usr/share/ubuntudesk/host-ca.crt"
    EXTRA+=(CURL_CA_BUNDLE=/usr/share/ubuntudesk/host-ca.crt GIT_SSL_CAINFO=/usr/share/ubuntudesk/host-ca.crt SSL_CERT_FILE=/usr/share/ubuntudesk/host-ca.crt)
  fi
fi
# same identity rules as Proot.kt: setup/maintenance as fake root, the desktop as "user" (1000)
ID=(-0); WD=/root; GHOME=/root
case $MODE in user*) ID=(--change-id=1000:1000); WD=/home/user; GHOME=/home/user ;; esac
exec env -i PROOT_TMP_DIR=$WORK/tmp PROOT_LOADER=$LOADER "$PROOT" --kill-on-exit --link2symlink --sysvipc -L "${ID[@]}" -r "$ROOTFS" \
  -b /dev -b /proc -b /sys -b /dev/urandom:/dev/random -b /proc/self/fd:/dev/fd \
  -b "$WORK/shm:/dev/shm" -w $WD \
  /usr/bin/env -i HOME=$GHOME TERM=xterm-256color LANG=C.UTF-8 \
  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  UD_WIDTH=${UD_WIDTH:-1600} UD_HEIGHT=${UD_HEIGHT:-900} UD_DPI=96 UD_PORT=${UD_PORT:-5901} UD_APPEARANCE=${UD_APPEARANCE:-Light} \
  UD_MARGIN_TOP=${UD_MARGIN_TOP:-24} UD_MARGIN_BOTTOM=${UD_MARGIN_BOTTOM:-0} "${EXTRA[@]}" \
  "${CMD[@]}"
