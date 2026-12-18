#!/usr/bin/env bash
# Builds an APK with the SDK tools only, debug-signed unless a release keystore is named. No Gradle
# and no extra downloads.
#   ANDROID_SDK_ROOT  SDK with platforms;android-35 and build-tools;35.0.1
#   JAVA_HOME         JDK 17 or newer
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
sdk=${ANDROID_SDK_ROOT:?set ANDROID_SDK_ROOT}
java=${JAVA_HOME:?set JAVA_HOME}
tools="$sdk/build-tools/35.0.1"
jar="$sdk/platforms/android-35/android.jar"
out=${1:-"$here/../work/android/build"}
case "$out" in /*|?:*) ;; *) out="$PWD/$out" ;; esac
rm -rf "$out" && mkdir -p "$out/gen" "$out/classes" "$out/dex"

"$tools/aapt2" compile --dir "$here/res" -o "$out/res.zip"
"$tools/aapt2" link -o "$out/unsigned.apk" -I "$jar" --manifest "$here/AndroidManifest.xml" \
    --java "$out/gen" "$out/res.zip"
"$java/bin/javac" --release 17 -Xlint:-options -cp "$jar" -d "$out/classes" \
    $(find "$here/src" "$out/gen" -name '*.java')
"$java/bin/java" -cp "$tools/lib/d8.jar" com.android.tools.r8.D8 --min-api 29 --lib "$jar" \
    --output "$out/dex" $(find "$out/classes" -name '*.class')
(cd "$out/dex" && "$java/bin/jar" --update --file ../unsigned.apk classes.dex)
"$tools/zipalign" -f 4 "$out/unsigned.apk" "$out/aligned.apk"

# Release: SHOWER_RELEASE_KEYSTORE names a PKCS12 keystore with the alias "release", and
# SHOWER_RELEASE_PASS_FILE a file holding its password. Both come from 1Password for the length of
# a build and are never in the repository. The APK is signed with schemes 2 and 3.
if [ -n "${SHOWER_RELEASE_KEYSTORE:-}" ]; then
    version=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$here/AndroidManifest.xml")
    apk="$out/u-by-moen-local-setup-$version.apk"
    "$java/bin/java" -jar "$tools/lib/apksigner.jar" sign --ks "$SHOWER_RELEASE_KEYSTORE" --ks-type PKCS12 \
        --ks-key-alias release --ks-pass "file:${SHOWER_RELEASE_PASS_FILE:?set SHOWER_RELEASE_PASS_FILE}" \
        --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
        --out "$apk" "$out/aligned.apk"
    "$java/bin/java" -jar "$tools/lib/apksigner.jar" verify --print-certs "$apk" | grep -E "SHA-256|Verified" || true
    echo "$apk"
    exit 0
fi

# Otherwise a throwaway debug key, created once outside the repository. Not a release identity.
key=${SHOWER_DEBUG_KEYSTORE:-"$out/../debug.keystore"}
[ -f "$key" ] || "$java/bin/keytool" -genkeypair -keystore "$key" -storepass android -keypass android \
    -alias debug -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Shower setup debug" >/dev/null 2>&1
"$java/bin/java" -jar "$tools/lib/apksigner.jar" sign --ks "$key" --ks-pass pass:android --key-pass pass:android \
    --out "$out/shower-setup-debug.apk" "$out/aligned.apk"
echo "$out/shower-setup-debug.apk"
