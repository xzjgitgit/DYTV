#!/bin/sh
# Standalone APK build: aapt2 + javac + d8 + zipalign + apksigner (no Gradle)
set -e
# 2 vCPU / 3.6 GiB 机器：固定小堆 + 串行 GC，限制构建进程内存。
# 虚拟地址空间给 3 GiB：D8 要映射整套 Media3 classpath，2 GiB 会在 dex 阶段 malloc 失败。
if [ "${DYTV_NO_ULIMIT:-0}" != "1" ]; then ulimit -v 3145728 2>/dev/null || true; fi
JOPTS="-Xmx384m -Xms64m -XX:MaxMetaspaceSize=160m -XX:CompressedClassSpaceSize=64m -XX:ReservedCodeCacheSize=96m -XX:+UseSerialGC"
D8OPTS="-Xmx512m -Xms96m -XX:MaxMetaspaceSize=160m -XX:CompressedClassSpaceSize=64m -XX:ReservedCodeCacheSize=96m -XX:MaxDirectMemorySize=128m -XX:+UseSerialGC"
ROOT="$(cd "$(dirname "$0")" && pwd)"
OS="$(uname -s 2>/dev/null || echo Windows)"
case "$OS" in
    MINGW*|MSYS*|CYGWIN*|Windows*)
        SDK="${ANDROID_SDK_ROOT:-C:/Android/sdk}"
        JDK="${JAVA_HOME:-C:/SoftWare/JDK/jdk-17.0.21+9}/bin"
        EXE=".exe"
        SEP=";"
        wpath() { cygpath -w "$1"; }
        ;;
    *)
        SDK="${ANDROID_SDK_ROOT:-/root/toolchains/android/Sdk}"
        if [ -d "/usr/lib/jvm/java-17-openjdk-amd64/bin" ]; then
            JDK="/usr/lib/jvm/java-17-openjdk-amd64/bin"
        else
            JDK="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}/bin"
        fi
        EXE=""
        SEP=":"
        wpath() { printf "%s\n" "$1"; }
        ;;
esac
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
if [ ! -x "$BT/aapt2$EXE" ] || [ ! -f "$PLATFORM" ]; then
    echo "ERROR: Android SDK not found at $SDK (set ANDROID_SDK_ROOT / JAVA_HOME)" >&2
    exit 1
fi
OUT="$ROOT/build"
# 版本号与 SDK 版本以 AndroidManifest.xml 为唯一来源，环境变量可临时覆盖，避免两处维护漏改。
manifest_attr() {
    grep -o "android:$1=\"[^\"]*\"" "$ROOT/AndroidManifest.xml" | head -1 | sed 's/^[^=]*="//; s/"$//'
}
VERSION_CODE="${DYTV_VERSION_CODE:-$(manifest_attr versionCode)}"
VERSION_NAME="${DYTV_VERSION_NAME:-$(manifest_attr versionName)}"
MIN_SDK="${DYTV_MIN_SDK:-$(manifest_attr minSdkVersion)}"
TARGET_SDK="${DYTV_TARGET_SDK:-$(manifest_attr targetSdkVersion)}"
# 更新渠道：stable（默认）或 test 等，注入到清单 meta-data douyin.update.channel（不改源码文件）。
CHANNEL="${DYTV_CHANNEL:-stable}"
case "$CHANNEL" in
    ''|*[!A-Za-z0-9_-]*)
        echo "ERROR: invalid DYTV_CHANNEL: $CHANNEL (use [A-Za-z0-9_-])" >&2
        exit 1
        ;;
esac
for v in "$VERSION_CODE" "$VERSION_NAME" "$MIN_SDK" "$TARGET_SDK"; do
    if [ -z "$v" ]; then
        echo "ERROR: missing version/SDK value in AndroidManifest.xml (check android:versionCode/versionName/minSdkVersion/targetSdkVersion)" >&2
        exit 1
    fi
done

# Signing config lives outside the project (never commit keys to Git).
ENV_ROOT="$(dirname "$SDK")"
RELEASE_KS="${DYTV_KEYSTORE:-$ENV_ROOT/dytv-release.jks}"
SIGN_PROPS="${DYTV_SIGN_PROPS:-$ENV_ROOT/dytv-signing.properties}"
if [ -z "$DYTV_STORE_PASS" ] && [ -f "$SIGN_PROPS" ]; then
    . "$SIGN_PROPS"
fi

# 每次构建清空中间产物，避免删除/改名源文件后旧 .class 或旧 R.java 继续进包。
# 依赖预编译 deps_dex.jar 保留缓存；升级 Media3 等依赖时用 DYTV_REBUILD_DEPS=1 强制重建。
rm -rf "$OUT/gen" "$OUT/classes" "$OUT/dex"
rm -f "$OUT/app_dex.jar" "$OUT/sources.txt" "$OUT/classes.txt" "$OUT/res.zip" \
      "$OUT/unsigned.apk" "$OUT/aligned.apk" "$OUT/AndroidManifest.xml"
if [ "${DYTV_REBUILD_DEPS:-0}" = "1" ]; then
    rm -f "$ROOT/libs/media3/deps_dex.jar"
fi
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

if [ ! -d "$ROOT/libs/media3/jars" ] || [ -z "$(ls -A "$ROOT/libs/media3/jars" 2>/dev/null)" ]; then
    echo "Fetching Media3 1.5.1 dependencies..."
    mkdir -p "$OUT/tools"
    "$JDK/javac$EXE" -encoding UTF-8 -d "$OUT/tools" "$(wpath "$ROOT/tools/FetchMedia3.java")"
    "$JDK/java$EXE" $JOPTS -cp "$(wpath "$OUT/tools")" FetchMedia3 "$(wpath "$ROOT/libs/media3/jars")"
fi

if [ ! -f "$ROOT/libs/media3/deps_dex.jar" ]; then
    echo "Pre-dexing dependencies..."
    wpath "$ROOT/libs/zxing-core-3.5.3.jar" > "$OUT/deps.txt"
    find "$ROOT/libs/media3/jars" -name "*.jar" | while read -r f; do wpath "$f"; done >> "$OUT/deps.txt"
    "$JDK/java$EXE" $D8OPTS -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
        --lib "$PLATFORM" --min-api 21 --output "$(wpath "$ROOT/libs/media3/deps_dex.jar")" @"$(wpath "$OUT/deps.txt")"
fi

# 非 stable 渠道：在 build/ 下生成注入渠道后的清单副本，不修改源码清单。
MANIFEST="$ROOT/AndroidManifest.xml"
if [ "$CHANNEL" != "stable" ]; then
    MANIFEST="$OUT/AndroidManifest.xml"
    awk -v ch="$CHANNEL" '
        prev ~ /android:name="douyin\.update\.channel"/ && /android:value=/ {
            sub(/android:value="[^"]*"/, "android:value=\"" ch "\"")
        }
        { print; prev = $0 }
    ' "$ROOT/AndroidManifest.xml" > "$MANIFEST"
    if ! grep -q "android:value=\"$CHANNEL\"" "$MANIFEST"; then
        echo "ERROR: failed to inject update channel '$CHANNEL' into manifest copy" >&2
        exit 1
    fi
    echo "Update channel: $CHANNEL (manifest copy: $MANIFEST)"
fi

"$BT/aapt2$EXE" compile --dir "$ROOT/res" -o "$OUT/res.zip"
"$BT/aapt2$EXE" link \
    -o "$OUT/unsigned.apk" \
    -I "$PLATFORM" \
    --manifest "$MANIFEST" \
    --min-sdk-version "$MIN_SDK" \
    --target-sdk-version "$TARGET_SDK" \
    --version-code "$VERSION_CODE" \
    --version-name "$VERSION_NAME" \
    --replace-version \
    -R "$OUT/res.zip" \
    --java "$OUT/gen" \
    --auto-add-overlay

CP="$(wpath "$PLATFORM")$SEP$(wpath "$ROOT/libs/zxing-core-3.5.3.jar")"
for jar in "$ROOT/libs/media3/jars/"*.jar; do
    CP="$CP$SEP$(wpath "$jar")"
done

find "$ROOT/src" "$OUT/gen" -name "*.java" | while read -r f; do wpath "$f"; done > "$OUT/sources.txt"
"$JDK/javac$EXE" -J-Xmx384m -J-XX:MaxMetaspaceSize=192m -J-XX:CompressedClassSpaceSize=96m \
    -encoding UTF-8 -source 8 -target 8 \
    -cp "$CP" \
    -d "$OUT/classes" @"$(wpath "$OUT/sources.txt")"

find "$OUT/classes" -name "*.class" | while read -r f; do wpath "$f"; done > "$OUT/classes.txt"
D8_CP="--classpath $(wpath "$ROOT/libs/zxing-core-3.5.3.jar")"
for jar in "$ROOT/libs/media3/jars/"*.jar; do
    D8_CP="$D8_CP --classpath $(wpath "$jar")"
done
"$JDK/java$EXE" $D8OPTS -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
    --lib "$PLATFORM" $D8_CP --min-api 21 --output "$(wpath "$OUT/app_dex.jar")" @"$(wpath "$OUT/classes.txt")"
"$JDK/java$EXE" $D8OPTS -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
    --min-api 21 --output "$(wpath "$OUT/dex")" \
    "$(wpath "$OUT/app_dex.jar")" "$(wpath "$ROOT/libs/media3/deps_dex.jar")"

(cd "$OUT/dex" && "$JDK/jar$EXE" uf "$OUT/unsigned.apk" classes*.dex)
"$BT/zipalign$EXE" -p -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [ ! -f "$RELEASE_KS" ]; then
    echo "ERROR: signing keystore not found: $RELEASE_KS" >&2
    exit 1
fi
if [ -z "$DYTV_STORE_PASS" ]; then
    echo "ERROR: DYTV_STORE_PASS not set and $SIGN_PROPS not found" >&2
    exit 1
fi
case "$DYTV_STORE_PASS" in pass:*) KS_PASS="$DYTV_STORE_PASS" ;; *) KS_PASS="pass:$DYTV_STORE_PASS" ;; esac
case "${DYTV_KEY_PASS:-$DYTV_STORE_PASS}" in pass:*) KEY_PASS="${DYTV_KEY_PASS:-$DYTV_STORE_PASS}" ;; *) KEY_PASS="pass:${DYTV_KEY_PASS:-$DYTV_STORE_PASS}" ;; esac

if [ "$CHANNEL" = "stable" ]; then
    APK_VERSIONED="$OUT/DYTV-$VERSION_NAME.apk"
else
    APK_VERSIONED="$OUT/DYTV-$VERSION_NAME-$CHANNEL.apk"
fi
"$JDK/java$EXE" $JOPTS -jar "$BT/lib/apksigner.jar" sign \
    --ks "$RELEASE_KS" \
    --ks-pass "$KS_PASS" \
    --key-pass "$KEY_PASS" \
    --out "$APK_VERSIONED" "$OUT/aligned.apk"

cp "$APK_VERSIONED" "$OUT/DYTV.apk"
"$BT/zipalign$EXE" -c -p 4 "$APK_VERSIONED"
echo "OK: $APK_VERSIONED (version=$VERSION_NAME/$VERSION_CODE minSdk=$MIN_SDK targetSdk=$TARGET_SDK channel=$CHANNEL)"
ls -l "$APK_VERSIONED"
