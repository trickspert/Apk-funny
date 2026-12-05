#!/usr/bin/env bash
# Static guarantees for a built APK (docs §10.3 / §11). Exit 1 on any violation.
set -euo pipefail
APK="${1:-app/build/outputs/apk/debug/app-debug.apk}"
SDK="${ANDROID_HOME:-/opt/android-sdk}"
AAPT2="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)aapt2"
fail=0
perms="$("$AAPT2" dump permissions "$APK")"
echo "$perms"
allowed='FOREGROUND_SERVICE|FOREGROUND_SERVICE_MEDIA_PROJECTION|FOREGROUND_SERVICE_SPECIAL_USE|SYSTEM_ALERT_WINDOW|POST_NOTIFICATIONS|dev.royaladvisor.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
while read -r line; do
  name="$(sed -n "s/.*name='\([^']*\)'.*/\1/p" <<<"$line")"
  [ -z "$name" ] && continue
  short="${name#android.permission.}"
  if ! grep -qxE "$allowed" <<<"$short"; then echo "FAIL: unexpected permission $name"; fail=1; fi
done < <(grep uses-permission <<<"$perms")
if "$AAPT2" dump xmltree --file AndroidManifest.xml "$APK" | grep -qiE 'accessibilityservice|BIND_ACCESSIBILITY|VpnService|BIND_VPN'; then
  echo "FAIL: accessibility/VPN component present"; fail=1
fi
# No game art: the project's own sources must contain no raster images (library UI PNGs are AndroidX's).
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if find "$ROOT/app/src" "$ROOT/core/src" -type f \( -iname '*.png' -o -iname '*.webp' -o -iname '*.jpg' \) | grep -q .; then
  echo "FAIL: raster image in project sources (no game art may be bundled)"; fail=1
fi
echo "raster files in APK (all from AndroidX/Material): $(unzip -l "$APK" | grep -ciE '\.(png|webp|jpg)$')"
[ $fail -eq 0 ] && echo "OK: permissions, components and assets within scope"
exit $fail
