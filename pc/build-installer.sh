#!/bin/bash
# Builds dist/UbuntuDesk-PC-installer.sh: one file that carries everything and runs install.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
A=app/src/main/assets/linux
OUT=dist/UbuntuDesk-PC-installer.sh
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
mkdir -p "$T/ubuntudesk/xfconf" dist
cp pc/install.sh pc/ubuntudesk-session pc/ud-shell.py pc/autostart.py pc/picom.conf "$T/ubuntudesk/"
cp pc/xfconf/*.xml "$T/ubuntudesk/xfconf/"
cp $A/ud-agent.py $A/wallpaper-silk.jpg $A/wallpaper-silk-dark.jpg "$T/ubuntudesk/"
chmod 755 "$T/ubuntudesk/install.sh" "$T/ubuntudesk/ubuntudesk-session"
tar -C "$T" --owner=0 --group=0 --sort=name -czf "$T/payload.tgz" ubuntudesk
SUM=$(sha256sum "$T/payload.tgz" | cut -d' ' -f1)
cat > "$OUT" <<HDR
#!/bin/bash
# Ubuntu Desk for PC: installer. Run it on the Linux you already have:
#   bash UbuntuDesk-PC-installer.sh            (asks for your password)
#   bash UbuntuDesk-PC-installer.sh --uninstall
# Then log out and choose "Ubuntu Desk" on the login screen.
# Contents (a tar.gz after the marker line): install.sh, the session, the shell, the agent, wallpapers.
set -e
PAYLOAD_SHA256=$SUM
T=\$(mktemp -d)
trap 'rm -rf "\$T"' EXIT
LINE=\$(awk '/^__UBUNTUDESK_PAYLOAD__\$/ { print NR + 1; exit }' "\$0")
tail -n +"\$LINE" "\$0" > "\$T/p.tgz"
if command -v sha256sum >/dev/null && [ "\$(sha256sum "\$T/p.tgz" | cut -d' ' -f1)" != "\$PAYLOAD_SHA256" ]; then
  echo "This installer file is damaged (checksum mismatch). Download it again." >&2; exit 1
fi
tar -xzf "\$T/p.tgz" -C "\$T"
chmod -R a+rX "\$T"
bash "\$T/ubuntudesk/install.sh" "\$@"
exit \$?
__UBUNTUDESK_PAYLOAD__
HDR
cat "$T/payload.tgz" >> "$OUT"
chmod 755 "$OUT"
echo "built $OUT ($(du -h "$OUT" | cut -f1), payload sha256 $SUM)"
