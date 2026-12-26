#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
W() { cygpath -w "$1"; }
U() { if command -v cygpath >/dev/null 2>&1; then cygpath -u "$1"; else printf '%s' "$1"; fi; }
if [ -n "${ANDROID_HOME:-}" ]; then
    SDK="$(U "$ANDROID_HOME")"
elif [ -n "${ANDROID_SDK_ROOT:-}" ]; then
    SDK="$(U "$ANDROID_SDK_ROOT")"
elif [ -d "/c/Users/CyFun/AppData/Local/Android/Sdk" ]; then
    SDK="/c/Users/CyFun/AppData/Local/Android/Sdk"
else
    SDK="$HOME/Android/Sdk"
fi
BT="$SDK/build-tools/36.0.0"
if [ ! -f "$BT/aapt2.exe" ]; then
    BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
fi
JAR="$SDK/platforms/android-35/android.jar"
if [ ! -f "$JAR" ]; then
    JAR="$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1 || true)"
fi
OUT="$ROOT/out"
mkdir -p "$OUT/apk/compiled" "$OUT/classes" "$OUT/dex"

echo "[1/6] Compiling resources..."
rm -rf "$OUT/classes" "$OUT/dex" "$OUT/apk/compiled"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/apk/compiled"
"$BT/aapt2.exe" compile --dir "$(W "$ROOT/res")" -o "$(W "$OUT/apk/compiled")/"

echo "[2/6] Linking manifest & resources..."
FLATS=()
while IFS= read -r -d '' f; do FLATS+=("$(W "$f")"); done < <(find "$OUT/apk/compiled" -name '*.flat' -print0)
"$BT/aapt2.exe" link -o "$(W "$OUT/apk/base.apk")" \
    -I "$(W "$JAR")" \
    --manifest "$(W "$ROOT/AndroidManifest.xml")" \
    -R "${FLATS[@]}" \
    --auto-add-overlay \
    --min-sdk-version 26 \
    --target-sdk-version 29 \
    --version-code 6 \
    --version-name "0.8.12"

echo "[3/6] Compiling Java sources..."
find "$ROOT/src" -name '*.java' | while IFS= read -r f; do W "$f"; done > "$OUT/apk/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
    -bootclasspath "$(W "$JAR")" \
    -cp "$(W "$JAR")" \
    -d "$(W "$OUT/classes")" @"$(W "$OUT/apk/sources.txt")"

echo "[4/6] Dexing..."
rm -f "$OUT/classes.jar"
(cd "$OUT/classes" && jar cf "$OUT/classes.jar" .)
"$BT/d8.bat" --min-api 26 --output "$(W "$OUT/dex")" "$(W "$OUT/classes.jar")"

echo "[5/6] Packaging..."
cp "$OUT/apk/base.apk" "$OUT/apk/unsigned.apk"
python -c "
import zipfile, sys
with zipfile.ZipFile(sys.argv[1], 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(sys.argv[2], 'classes.dex')
" "$(W "$OUT/apk/unsigned.apk")" "$(W "$OUT/dex/classes.dex")"
"$BT/zipalign.exe" -f -p 4 "$(W "$OUT/apk/unsigned.apk")" "$(W "$OUT/apk/aligned.apk")"

echo "[6/6] Signing..."
KS="$ROOT/echovault-debug.jks"
BACKUP="$ROOT/keystore/echovault-debug.jks"
if [ ! -f "$KS" ] && [ -f "$BACKUP" ]; then
    echo "  ! 主 keystore 缺失，已从 keystore/ 备份恢复"
    cp "$BACKUP" "$KS"
fi
if [ ! -f "$KS" ]; then
    if [ -f "$ROOT/ChenZhuanYin-0.8.12.apk" ]; then
        echo "  ✗ 主 keystore 缺失，且已存在历史 APK。" >&2
        echo "    换新密钥签名会导致无法覆盖安装（签名冲突）。" >&2
        echo "    请恢复 echovault-debug.jks 或 keystore/echovault-debug.jks 后重试。" >&2
        exit 1
    fi
    echo "  · 首次构建：生成调试 keystore"
    keytool -genkeypair -v -keystore "$(W "$KS")" \
        -alias echovault -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass echovault123 -keypass echovault123 \
        -dname "CN=EchoVault, OU=Personal, O=EchoVault, L=CN, ST=CN, C=CN" >/dev/null 2>&1
fi
mkdir -p "$ROOT/keystore"
if [ ! -f "$BACKUP" ]; then
    cp "$KS" "$BACKUP"
    echo "  · 已备份 keystore 到 keystore/echovault-debug.jks（覆盖安装依赖同一密钥，请勿删除）"
fi
"$BT/apksigner.bat" sign --ks "$(W "$KS")" \
    --ks-key-alias echovault --ks-pass pass:echovault123 \
    --key-pass pass:echovault123 --v1-signing-enabled true --v2-signing-enabled true \
    --out "$(W "$ROOT/ChenZhuanYin-0.8.12.apk")" "$(W "$OUT/apk/aligned.apk")"

"$BT/apksigner.bat" verify --verbose --print-certs "$(W "$ROOT/ChenZhuanYin-0.8.12.apk")" | head -20
echo "BUILD OK: $ROOT/ChenZhuanYin-0.8.12.apk"
