#!/usr/bin/env bash
# Build io.github.h1ddenadm1n.hideicon module APK using aapt2 + javac + d8 + apksigner (no Gradle needed).
set -e
cd "$(dirname "$0")"

VERSION_CODE=5
VERSION_NAME=1.3.1
APK_NAME="hideicon-${VERSION_NAME}.apk"

if [ -n "$JAVA_HOME" ]; then
    JH="$(cygpath -m "$JAVA_HOME" 2>/dev/null || echo "$JAVA_HOME")"
else
    JH="$(cygpath -m "$HOME/.jdks/jbr-25" 2>/dev/null || echo "$HOME/.jdks/jbr-25")"
fi
SDK="$LOCALAPPDATA/Android/Sdk"
BT="$SDK/build-tools/36.0.0"
AJ="$SDK/platforms/android-36/android.jar"
ANNOT_JAR="$(cygpath -m "$(ls ~/.gradle/caches/modules-2/files-2.1/androidx.annotation/annotation-jvm/1.10.0/*/annotation-jvm-1.10.0.jar | head -1)")"

rm -rf build && mkdir -p build/classes build/dex build/gen

echo "[1/5] aapt2 compile/link"
"$BT/aapt2.exe" compile --dir res -o build/res.zip
"$BT/aapt2.exe" link -I "$AJ" --manifest AndroidManifest.xml build/res.zip \
    --java build/gen --min-sdk-version 29 --target-sdk-version 36 \
    --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" -o build/base.apk

echo "[2/5] javac"
CP="$AJ;libs/libxposed-api.jar;libs/libxposed-service.jar;libs/libxposed-interface.jar;$ANNOT_JAR"
"$JH/bin/javac.exe" -encoding UTF-8 --release 11 -Xlint:-options -cp "$CP" -d build/classes \
    $(find src build/gen -name "*.java")

echo "[3/5] d8"
"$JH/bin/java.exe" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --lib "$AJ" --min-api 29 \
    --output build/dex $(find build/classes -name "*.class") \
    libs/libxposed-service.jar libs/libxposed-interface.jar 2>&1 | grep -vE "^Warning|warning:" | head -10 || true

echo "[4/5] package"
python - <<'EOF'
import zipfile, os
zin = zipfile.ZipFile("build/base.apk")
zout = zipfile.ZipFile("build/unaligned.apk", "w")
for item in zin.infolist():
    zout.writestr(item, zin.read(item.filename))
zout.write("build/dex/classes.dex", "classes.dex", compress_type=zipfile.ZIP_DEFLATED)
for root, _, files in os.walk("resources"):
    for f in files:
        full = os.path.join(root, f)
        arc = os.path.relpath(full, "resources").replace("\\", "/")
        zout.write(full, arc, compress_type=zipfile.ZIP_DEFLATED)
zout.close()
print("entries:", [n for n in zipfile.ZipFile("build/unaligned.apk").namelist() if n.startswith("META-INF/xposed") or n.endswith(".dex")])
EOF

echo "[5/5] zipalign + sign"
"$BT/zipalign.exe" -f 4 build/unaligned.apk build/aligned.apk
# The signing key is kept OUTSIDE this repository and must never be committed.
# Override the key directory with HIDEICON_KEYSTORE_DIR if needed.
KEYSTORE_DIR="${HIDEICON_KEYSTORE_DIR:-$HOME/.hideicon}"
KEYSTORE_DIR_M="$(cygpath -m "$KEYSTORE_DIR" 2>/dev/null || echo "$KEYSTORE_DIR")"
KEYSTORE="$KEYSTORE_DIR_M/release.keystore"
PROPS="$KEYSTORE_DIR_M/keystore.properties"
if [ ! -f "$KEYSTORE" ] || [ ! -f "$PROPS" ]; then
    echo "ERROR: signing key not found at $KEYSTORE_DIR_M (expected release.keystore + keystore.properties)." >&2
    echo "The key is intentionally kept outside the project; never commit it." >&2
    exit 1
fi
prop() { grep -E "^$1=" "$PROPS" | head -1 | cut -d= -f2-; }
KS_PASS="$(prop storePassword)"
KEY_ALIAS="$(prop keyAlias)"
KEY_PASS="$(prop keyPassword)"
if [ -z "$KS_PASS" ] || [ -z "$KEY_ALIAS" ] || [ -z "$KEY_PASS" ]; then
    echo "ERROR: incomplete keystore.properties at $PROPS" >&2
    exit 1
fi
rm -f "$APK_NAME" "$APK_NAME.idsig"
"$JH/bin/java.exe" -jar "$BT/lib/apksigner.jar" sign --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" \
    --out "$APK_NAME" build/aligned.apk 2>/dev/null
rm -f "$APK_NAME.idsig"
ls -la "$APK_NAME"
