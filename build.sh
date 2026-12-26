#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
case "${1:-release}" in
    release) diagnostics=false; apk=FacebookBackgroundPlayback.apk ;;
    debug) diagnostics=true; apk=FacebookBackgroundPlayback-debug.apk ;;
    *) echo 'Usage: bash build.sh [release|debug]' >&2; exit 2 ;;
esac
: "${KEYSTORE_PATH:?Set KEYSTORE_PATH to the signing JKS}"
: "${KEYSTORE_ALIAS:?}" "${KEYSTORE_PASSWORD:?}" "${KEYSTORE_ENTRY_PASSWORD:?}"

tools="${BUILD_TOOLS_DIR:-${ANDROID_HOME}/build-tools/35.0.0}"
platform="${ANDROID_JAR:-${ANDROID_HOME}/platforms/android-35/android.jar}"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/dex" build
api="$work/api.aar"
api_path=io/github/libxposed/api/102.0.0/api-102.0.0.aar
if ! curl -fsSL --retry 2 --max-time 45 -o "$api" "https://repo.maven.apache.org/maven2/$api_path"; then
    curl -fsSL --retry 2 --max-time 45 -o "$api" "https://maven-central.storage-download.googleapis.com/maven2/$api_path"
fi
printf '%s  %s\n' 423484a6e1807e7a423c4b88fcd8176d104318259d91791877fed88fe91479d0 "$api" | sha256sum -c -
unzip -p "$api" classes.jar > "$work/api.jar"
version=$(python3 -c 'from xml.etree import ElementTree as ET; print(ET.parse("AndroidManifest.xml").getroot().get("{http://schemas.android.com/apk/res/android}versionName"))')
cat > "$work/BuildConfig.java" <<EOF
package cv.nguoiquanli.fbbg;

final class BuildConfig {
    static final boolean DIAGNOSTICS = $diagnostics;
    static final String VERSION_NAME = "$version";
}
EOF
mapfile -t sources < <(find java -name '*.java' | sort)
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -encoding UTF-8 \
    -classpath "$platform:$work/api.jar" -d "$work/classes" "${sources[@]}" "$work/BuildConfig.java"
(cd "$work/classes" && zip -q -r "$work/classes.jar" .)
if [[ "$diagnostics" == true ]]; then
    java -cp "$tools/lib/d8.jar" com.android.tools.r8.D8 --debug --min-api 30 \
        --lib "$platform" --classpath "$work/api.jar" --output "$work/dex" "$work/classes.jar"
else
    java -cp "$tools/lib/d8.jar" com.android.tools.r8.R8 --release --min-api 30 --no-minification \
        --lib "$platform" --lib "$work/api.jar" --pg-conf release.pro \
        --output "$work/dex" "$work/classes.jar"
fi
if grep -aFq 'Lcv/nguoiquanli/fbbg/RunLog;' "$work/dex/classes.dex"; then
    test "$diagnostics" == true
else
    test "$diagnostics" == false
fi
"$tools/aapt2" compile --dir res -o "$work/resources.zip"
"$tools/aapt2" link -o "$work/unsigned.apk" --manifest AndroidManifest.xml -I "$platform" -A assets "$work/resources.zip"
(cd "$work/dex" && zip -q "$work/unsigned.apk" classes*.dex)
zip -q -r "$work/unsigned.apk" META-INF/xposed
"$tools/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
"$tools/apksigner" sign --ks "$KEYSTORE_PATH" --ks-type JKS --ks-key-alias "$KEYSTORE_ALIAS" \
    --ks-pass env:KEYSTORE_PASSWORD --key-pass env:KEYSTORE_ENTRY_PASSWORD \
    --v4-signing-enabled false --out "$work/signed.apk" "$work/aligned.apk"
"$tools/apksigner" verify --verbose --print-certs "$work/signed.apk"
"$tools/zipalign" -c 4 "$work/signed.apk"
unzip -tq "$work/signed.apk"
"$tools/aapt2" dump badging "$work/signed.apk" > "$work/badging"
grep -F "application-icon-" "$work/badging"
grep -F "package: name='cv.nguoiquanli.fbbg' versionCode='2147483647'" "$work/badging"
for entry in classes.dex assets/facebook589.properties assets/default-cover.png res/drawable/app_icon.png res/drawable/seek_{backward,forward}{,_5,_10}.png META-INF/xposed/{java_init.list,scope.list,module.prop}; do
    unzip -p "$work/signed.apk" "$entry" > "$work/check"
    test -s "$work/check"
done
mv "$work/signed.apk" "build/$apk"
sha256sum "build/$apk"
