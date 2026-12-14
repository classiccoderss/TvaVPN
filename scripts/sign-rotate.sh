#!/usr/bin/env bash
# Sign a finished release APK so that an install made with the OLD tvaVPN key
# updates in place to the new "classic coders" key.
#
# Why this is needed
# ------------------
# Android refuses an update signed with a different certificate than the
# installed app (INSTALL_FAILED_UPDATE_INCOMPATIBLE). The one exception is APK
# Signature Scheme v3 key rotation: the new APK also carries the old
# certificate plus a "lineage" file in which the old key signs over the new one.
# Android 9 (API 28) and newer then accept the update as a normal update, and
# the app keeps its data. Android 7 and 8 still refuse it, because rotation
# arrived in Android 9: on those two versions the user must uninstall once.
#
# This needs BOTH private keys: the old one to sign the rotation proof, the new
# one as the current signer.
#
# Usage
# -----
#   OLD_STORE_PASS=... NEW_STORE_PASS=... scripts/sign-rotate.sh app.apk [out.apk]
#
# Environment
# -----------
#   OLD_KEYSTORE / OLD_ALIAS / OLD_STORE_PASS   the retired key (default alias tvavpn)
#   NEW_KEYSTORE / NEW_ALIAS / NEW_STORE_PASS   the current key (default alias classiccoders)
#   APKSIGNER                                   optional full path to apksigner
#
# It re-signs in place by default, so the APK that gets uploaded is the rotated
# one. The signature made here replaces the one Gradle wrote.
set -euo pipefail

APK_IN=${1:?usage: sign-rotate.sh <apk> [apk-out]}
APK_OUT=${2:-$APK_IN}

OLD_KEYSTORE=${OLD_KEYSTORE:-legacy.keystore}
OLD_ALIAS=${OLD_ALIAS:-tvavpn}
NEW_KEYSTORE=${NEW_KEYSTORE:-release.keystore}
NEW_ALIAS=${NEW_ALIAS:-classiccoders}
: "${OLD_STORE_PASS:?OLD_STORE_PASS is not set}"
: "${NEW_STORE_PASS:?NEW_STORE_PASS is not set}"

OLD_CERT="3f13f60c0b892b1e81be5812e499a07f16d4f4ea99886cf1e58e9f6e95965337"
NEW_CERT="93c6bd720f8dbd283a912d479b47b8037b103a3ac57429442dc3608538940063"

[ -f "$APK_IN" ] || { echo "::error file=$APK_IN::$APK_IN does not exist"; exit 1; }
[ -f "$OLD_KEYSTORE" ] || { echo "::error file=$OLD_KEYSTORE::$OLD_KEYSTORE does not exist"; exit 1; }
[ -f "$NEW_KEYSTORE" ] || { echo "::error file=$NEW_KEYSTORE::$NEW_KEYSTORE does not exist"; exit 1; }

AS=${APKSIGNER:-}
if [ -z "$AS" ]; then
  AS=$(command -v apksigner || true)
fi
if [ -z "$AS" ]; then
  SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}
  AS=$(ls "$SDK"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)
fi
[ -x "$AS" ] || { echo "::error::apksigner not found"; exit 1; }
echo "apksigner: $AS"

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

# 1. The proof that the old key handed over to the new one. It is signed by both
#    keys and contains only public certificates, no secret material.
"$AS" rotate --out "$WORK/lineage.bin" \
  --old-signer \
    --ks "$OLD_KEYSTORE" --ks-key-alias "$OLD_ALIAS" \
    --ks-pass "pass:$OLD_STORE_PASS" --key-pass "pass:$OLD_STORE_PASS" \
  --new-signer \
    --ks "$NEW_KEYSTORE" --ks-key-alias "$NEW_ALIAS" \
    --ks-pass "pass:$NEW_STORE_PASS" --key-pass "pass:$NEW_STORE_PASS"

# 2. Sign the APK with the new key as the current signer, carrying the lineage.
#    The old keystore is passed as the next signer: apksigner needs the oldest
#    signer of the lineage to write the v2 block that Android 7-8 read.
#    v1 (JAR) signing stays off, as in the Gradle config: minSdk is 26.
"$AS" sign \
  --ks "$NEW_KEYSTORE" --ks-key-alias "$NEW_ALIAS" \
  --ks-pass "pass:$NEW_STORE_PASS" --key-pass "pass:$NEW_STORE_PASS" \
  --next-signer \
  --ks "$OLD_KEYSTORE" --ks-key-alias "$OLD_ALIAS" \
  --ks-pass "pass:$OLD_STORE_PASS" --key-pass "pass:$OLD_STORE_PASS" \
  --lineage "$WORK/lineage.bin" \
  --v1-signing-enabled false \
  --in "$APK_IN" --out "$WORK/signed.apk"

# 3. Check the result before it replaces the input: both certificates must be in
#    the APK, otherwise one of the two key paths silently did nothing.
"$AS" verify "$WORK/signed.apk"
DIGESTS=$("$AS" verify --print-certs "$WORK/signed.apk" | sed -n 's/.*SHA-256 digest: //p' | tr -d ' ')
echo "$DIGESTS"
grep -qx "$NEW_CERT" <<< "$DIGESTS" || { echo "::error::APK does not carry the classic coders certificate"; exit 1; }
grep -qx "$OLD_CERT" <<< "$DIGESTS" || { echo "::error::APK does not carry the old tvaVPN certificate, so old installs cannot update"; exit 1; }

mv "$WORK/signed.apk" "$APK_OUT"
echo "rotated and re-signed: $APK_OUT"
