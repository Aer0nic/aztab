#!/usr/bin/env bash
# Builds both APKs without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# The tablet APK is embedded in the phone APK so the phone can push updates over Bluetooth.
set -euo pipefail
cd "$(dirname "$0")"
[ -f local.env ] && . ./local.env          # optional, untracked: SDK=/path/to/Android/Sdk
SDK=${SDK:-${ANDROID_HOME:-$HOME/Android/Sdk}}
BT=$SDK/build-tools/36.0.0
JAR=$SDK/platforms/android-36/android.jar
JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}
OUT=build
VERSION=${VERSION:-$(( $(date +%s) / 60 - 29000000 ))}   # minutes-based, always increasing
mkdir -p $OUT
KS=$OUT/../debug.keystore
[ -f "$KS" ] || "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KS" -storepass android -keypass android \
    -alias aztab -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=AzTab" >/dev/null 2>&1

build() { # name minSdk targetSdk
  local name=$1 min=$2 target=$3 w=$OUT/$1
  rm -rf "$w"; mkdir -p "$w/gen" "$w/classes" "$w/dex"
  local res_args=()
  if [ -d "$name/res" ]; then
    "$BT/aapt2" compile --dir "$name/res" -o "$w/res.zip"
    res_args=("$w/res.zip")
  fi
  local asset_args=()
  [ -d "$name/assets" ] && asset_args=(-A "$name/assets")
  "$BT/aapt2" link -o "$w/base.apk" -I "$JAR" --manifest "$name/AndroidManifest.xml" \
      --min-sdk-version "$min" --target-sdk-version "$target" \
      --version-code "$VERSION" --version-name "1.0.$VERSION" \
      --java "$w/gen" -0 apk "${asset_args[@]}" "${res_args[@]}"
  if [ -d "$name/aidl" ]; then
    "$BT/aidl" -I"$name/aidl" -p"$SDK/platforms/android-36/framework.aidl" -o"$w/gen" $(find "$name/aidl" -name '*.aidl')
  fi
  local libs=() cp="$BT/core-lambda-stubs.jar"
  if [ -d "$name/libs" ]; then
    for j in "$name"/libs/*.jar; do libs+=("$j"); cp="$cp:$j"; done
  fi
  find "$name/src" common/src "$w/gen" -name '*.java' > "$w/sources.txt"
  "$JAVA_HOME/bin/javac" -nowarn -Xlint:-options -source 8 -target 8 -encoding UTF-8 \
      -bootclasspath "$JAR" -classpath "$cp" -d "$w/classes" @"$w/sources.txt"
  "$BT/d8" --release --min-api "$min" --lib "$JAR" --output "$w/dex" $(find "$w/classes" -name '*.class') "${libs[@]}"
  cp "$w/base.apk" "$w/unsigned.apk"
  (cd "$w/dex" && zip -q -j ../unsigned.apk classes.dex)
  "$BT/zipalign" -f -p 4 "$w/unsigned.apk" "$w/aligned.apk"
  "$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
      --out "$OUT/$name.apk" "$w/aligned.apk"
  echo "built $OUT/$name.apk ($(stat -c %s "$OUT/$name.apk") bytes, version $VERSION)"
}

# Shizuku (thedjchi's fork, Apache-2.0) bundled in the phone app for one-tap install. The fork is used
# because it restarts itself after a reboot reliably (waits for Wi-Fi, 15 s mDNS search, retries);
# the official build tries once for 3 s and often misses. Pinned by hash: a changed file fails the build.
SHIZUKU_URL=https://github.com/thedjchi/Shizuku/releases/download/v13.7.0-thedjchi/shizuku-v13.7.0-thedjchi.apk
SHIZUKU_SHA256=6ea6dee65d5ddc626b6b75b2c2f67f8cc547fa47d7b437e6892639c37eaffe43
fetch_shizuku() {
  local f=$OUT/cache/$(basename "$SHIZUKU_URL")
  mkdir -p "$OUT/cache"
  if ! echo "$SHIZUKU_SHA256  $f" | sha256sum -c --quiet 2>/dev/null; then
    curl -fsSL -o "$f.part" "$SHIZUKU_URL"
    echo "$SHIZUKU_SHA256  $f.part" | sha256sum -c --quiet || { echo "Shizuku APK hash mismatch" >&2; rm -f "$f.part"; exit 1; }
    mv "$f.part" "$f"
  fi
  cp "$f" host/assets/shizuku.apk
  cp third_party/shizuku/LICENSE host/assets/shizuku-LICENSE.txt
}

build display 22 28
mkdir -p host/assets
fetch_shizuku
cp $OUT/display.apk host/assets/display.apk
echo "$VERSION" > host/assets/display.ver
build host 31 35
