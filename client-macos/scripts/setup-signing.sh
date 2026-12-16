#!/usr/bin/env bash
# Create a dedicated, local code-signing identity so rebuilds keep a STABLE signature.
# macOS TCC (Accessibility, Microphone) grants are keyed to the code identity; ad-hoc
# signatures change identity on every build, so the grants reset each time. With a fixed
# self-signed cert, you grant once and it sticks across rebuilds.
set -euo pipefail
umask 077
CN="wispr Local Signing"
KC="$HOME/Library/Keychains/wispr-signing.keychain-db"
PASS_FILE="$HOME/Library/Application Support/wispr/signing-keychain.pass"
PW="${WISPR_SIGNING_KEYCHAIN_PASSWORD:-}"
unset WISPR_SIGNING_KEYCHAIN_PASSWORD

if [[ -e "$KC" || -L "$KC" ]]; then
  # An already unlocked identity from an earlier install needs no password.
  if [[ -z "$PW" && -f "$PASS_FILE" && ! -L "$PASS_FILE" ]]; then
    PW="$(<"$PASS_FILE")"
  fi
  if [[ -n "$PW" ]]; then
    security unlock-keychain -p "$PW" "$KC" || echo "warn: could not unlock signing keychain" >&2
  fi
  if ! security find-certificate -c "$CN" "$KC" >/dev/null 2>&1; then
    echo "Existing signing keychain unavailable. Unlock it and check the signing identity." >&2
    exit 1
  fi
  echo "signing identity already present: $CN"
  exit 0
fi

mkdir -p "${PASS_FILE%/*}"
PW="$(openssl rand -hex 32)"
# Refuse to overwrite password material from a previous or concurrent setup.
(set -C; printf '%s\n' "$PW" > "$PASS_FILE")
security create-keychain -p "$PW" "$KC"
security set-keychain-settings "$KC"            # no auto-lock
security unlock-keychain -p "$PW" "$KC"

tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
printf '[req]\ndistinguished_name=dn\nx509_extensions=v3\nprompt=no\n[dn]\nCN=%s\n[v3]\nbasicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=critical,codeSigning\n' "$CN" > "$tmp/o.cnf"
openssl req -x509 -newkey rsa:2048 -keyout "$tmp/k.pem" -out "$tmp/c.pem" -days 3650 -nodes -config "$tmp/o.cnf"
security import "$tmp/k.pem" -k "$KC" -T /usr/bin/codesign
security import "$tmp/c.pem" -k "$KC" -T /usr/bin/codesign
# Let codesign use the key without a GUI prompt (works because WE own this keychain's password).
security set-key-partition-list -S apple-tool:,apple: -s -k "$PW" "$KC" >/dev/null
echo "created stable signing identity: $CN"
