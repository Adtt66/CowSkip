#!/usr/bin/env bash
# 给 AGP 产出的 release APK 补上 APK Signature Scheme v3.1 签名轮换。
#
# 为什么需要：Gradle 只会用 sheepskip-v2.jks 签 v2/v3，不含 lineage。
# 历史用户的信任锚是旧证书（5919c40e…，即已公开的 debug key），
# 不带 lineage 直接发新证书包，13+ 设备会报 INSTALL_FAILED_UPDATE_INCOMPATIBLE。
#
# 补签后按 SDK 分级：Android 7.0–12 的验证块用旧证书（可直接覆盖），
# 13+ 用新证书 + lineage 证明（同样可覆盖），stored 数据不受影响。
#
# 用法：update/sign-lineage.sh [输入 apk] [输出 apk]
set -euo pipefail

PROJ="$(cd "$(dirname "$0")/.." && pwd)"
APKSIGNER="${APKSIGNER:-$HOME/AndroidTools/sdk/build-tools/35.0.0/apksigner.bat}"

NEW_KS="$PROJ/keystore/sheepskip-v2.jks"
OLD_KS="$PROJ/keystore/sheepskip-release-legacy-debug.jks"
LINEAGE="$PROJ/keystore/lineage.bin"

NEW_PASS="$(grep '^SHEEPSKIP_STORE_PASSWORD=' "$HOME/.gradle/gradle.properties" | cut -d= -f2-)"
OLD_PASS="$(grep '^SHEEPSKIP_STORE_PASSWORD=' "$HOME/.gradle/sheepskip-legacy-passwords.txt" | cut -d= -f2-)"

IN="${1:-$PROJ/app/build/outputs/apk/release/app-release.apk}"
OUT="${2:-$PROJ/dist/sheepskip-signed.apk}"

mkdir -p "$(dirname "$OUT")"

"$APKSIGNER" sign \
  --ks "$NEW_KS" --ks-key-alias sheepskip \
  --ks-pass "pass:$NEW_PASS" --key-pass "pass:$NEW_PASS" \
  --next-signer \
  --ks "$OLD_KS" --ks-key-alias sheepskip \
  --ks-pass "pass:$OLD_PASS" --key-pass "pass:$OLD_PASS" \
  --lineage "$LINEAGE" \
  --out "$OUT" "$IN"

"$APKSIGNER" verify --print-certs "$OUT" | grep -E "Verified using v[23]|Signer .* certificate SHA-256"
echo "已输出：$OUT"
