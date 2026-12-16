#!/usr/bin/env bash
# Build the SPM executable and wrap it in a proper wispr.app bundle (Info.plist for TCC + icon).
set -euo pipefail
cd "$(dirname "$0")/.."

# Keep the optional unlock password out of the Swift build environment.
signing_password="${WISPR_SIGNING_KEYCHAIN_PASSWORD:-}"
unset WISPR_SIGNING_KEYCHAIN_PASSWORD

CONFIG="${1:-release}"
TALK="${WISPR_BUILD_TALK:-0}"
ORIGIN="${WISPR_PUBLIC_ORIGIN:-}"
unset WISPR_PUBLIC_ORIGIN
if [[ "$TALK" == 1 && -n "$ORIGIN" ]]; then
  ORIGIN="${ORIGIN%/}"
  label='[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?'
  pattern="^https://$label([.]$label)*(:443|:8443)?$"
  host="${ORIGIN#https://}"
  host="${host%%:*}"
  if [[ ! "$ORIGIN" =~ $pattern || ${#host} -gt 253 ]]; then
    echo "WISPR_PUBLIC_ORIGIN must be an HTTPS origin on port 443 or 8443." >&2
    exit 2
  fi
fi
if [[ "$TALK" == 1 ]]; then
  # Keep Talk's SwiftPM graph and binary artifacts separate from dictation-only builds.
  swift build -c "$CONFIG" --scratch-path .build/talk \
    -Xlinker -rpath -Xlinker '@executable_path/../Frameworks'
  PRODUCTS="$(swift build -c "$CONFIG" --scratch-path .build/talk --show-bin-path)"
else
  swift build -c "$CONFIG"
  PRODUCTS=".build/$CONFIG"
fi
BIN="$PRODUCTS/wispr"
APP="wispr.app"

rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$BIN" "$APP/Contents/MacOS/wispr"
if [[ "$TALK" != 1 && -f assets/AppIcon.icns ]]; then
  cp assets/AppIcon.icns "$APP/Contents/Resources/AppIcon.icns"
fi

cat > "$APP/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key><string>wispr</string>
  <key>CFBundleDisplayName</key><string>wispr</string>
  <key>CFBundleIdentifier</key><string>xyz.p12w.wispr</string>
  <key>CFBundleVersion</key><string>0.1</string>
  <key>CFBundleShortVersionString</key><string>0.1</string>
  <key>CFBundleExecutable</key><string>wispr</string>
  <key>CFBundleIconFile</key><string>AppIcon</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>LSMinimumSystemVersion</key><string>13.0</string>
  <key>NSMicrophoneUsageDescription</key>
  <string>wispr records your voice so it can be transcribed by your dictation server.</string>
  <key>NSLocalNetworkUsageDescription</key>
  <string>wispr connects to your local dictation server on your private network.</string>
</dict>
</plist>
PLIST

if [[ "$TALK" == 1 ]]; then
  if [[ -n "$ORIGIN" ]]; then
    plutil -insert WISPR_PUBLIC_ORIGIN -string "$ORIGIN" "$APP/Contents/Info.plist"
  fi
  swift assets/make-icon.swift .build/talk/AppIcon.iconset
  iconutil -c icns .build/talk/AppIcon.iconset -o "$APP/Contents/Resources/AppIcon.icns"
  plutil -replace NSMicrophoneUsageDescription -string \
    'wispr uses your microphone for dictation and live voice conversations.' "$APP/Contents/Info.plist"
  # SwiftPM selects the macOS slice. Only embed linked dynamic frameworks, never static archives.
  mkdir -p "$APP/Contents/Frameworks"
  linked="$(xcrun otool -L "$BIN" | awk -F/ '$1 ~ /@rpath$/ && $2 ~ /\.framework$/ {print $2}' | sort -u)"
  while IFS= read -r name; do
    [[ -n "$name" ]] || continue
    ditto "$PRODUCTS/$name" "$APP/Contents/Frameworks/$name"
  done <<< "$linked"
  for bundle in "$PRODUCTS"/*.bundle; do
    [[ -d "$bundle" ]] || continue
    ditto "$bundle" "$APP/Contents/Resources/${bundle##*/}"
  done
fi

sign_wispr() {
  local framework
  if [[ "$TALK" == 1 ]]; then
    for framework in "$APP"/Contents/Frameworks/*.framework; do
      [[ -d "$framework" ]] || continue
      codesign --force "$@" "$framework" || return 1
    done
  fi
  codesign --force "$@" "$APP"
}

# Stable local code-signing identity so Accessibility/Mic grants survive rebuilds. The signing
# keychain is intentionally still named "wispr-signing" (internal, invisible) — renaming it
# would force re-creating the cert and an extra re-grant for no user benefit.
SIGN_CN="wispr Local Signing"
SIGN_KC="$HOME/Library/Keychains/wispr-signing.keychain-db"
WISPR_SIGNING_KEYCHAIN_PASSWORD="$signing_password" ./scripts/setup-signing.sh >/dev/null || \
  echo "warn: local signing setup unavailable" >&2
unset signing_password
if security find-certificate -c "$SIGN_CN" "$SIGN_KC" >/dev/null 2>&1; then
  if sign_wispr --sign "$SIGN_CN" --keychain "$SIGN_KC" >/dev/null 2>&1; then
    echo "signed with stable identity '$SIGN_CN' — TCC grants persist across rebuilds"
  else
    sign_wispr --sign - >/dev/null 2>&1; echo "warn: stable sign failed → ad-hoc (TCC resets)"
  fi
else
  sign_wispr --sign - >/dev/null 2>&1 || echo "warn: codesign skipped"
fi
if [[ "$TALK" == 1 ]]; then
  codesign --verify --deep --strict "$APP"
fi

echo "Built $APP"
echo "Run:   open ./$APP   (configure Dictation settings, or seed once via"
echo "       WISPR_SERVER_URL / WISPR_TOKEN env on first launch - token goes to private app support)"
echo "Logs:  ~/Library/Logs/wispr/wispr.log  (or menu → Show log in Finder)"
echo "Grant Microphone + Accessibility when prompted (Accessibility = global hotkey + paste)."
