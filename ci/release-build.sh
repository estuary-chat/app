#!/usr/bin/env bash
# The release build. .github/workflows/release.yml runs it in the CI image (ci/Dockerfile), from the
# repository's root, for the version tag that was pushed:
#
#   ci/release-build.sh v0.5.0
#
# It builds the signed APK and app bundle, checks them, and leaves in dist/:
# Estuary-<version>.apk and .aab, SHA256SUMS, and notes.md (changelog/<version>.md).
#
# Environment: KEYSTORE_BASE64 (keys/estuary-release.jks, base64-encoded), KEYSTORE_PASSWORD,
# KEY_ALIAS and KEY_PASSWORD (from keystore.properties), and EXPECTED_CERT_SHA256, the release
# key's certificate: a build signed with anything else is refused.
set -euo pipefail

TAG="${1:?usage: ci/release-build.sh <tag, like v0.5.0>}"
VERSION="${TAG#v}"
: "${EXPECTED_CERT_SHA256:?}" "${KEYSTORE_BASE64:?}" "${KEYSTORE_PASSWORD:?}" "${KEY_ALIAS:?}" "${KEY_PASSWORD:?}"

fail() { echo "$*" >&2; exit 1; }

# The tag is the version.
grep -q "versionName = \"$VERSION\"" android/build.gradle.kts \
    || fail "Tag $TAG doesn't match versionName in android/build.gradle.kts"
[ -s "changelog/$VERSION.md" ] || fail "changelog/$VERSION.md is missing: write what's new before tagging"

# The image must have the NDK, Rust and Gradle the repository pins; else build a new one.
. /etc/estuary-image
NDK="$(sed -n 's/^ndk = "\(.*\)"/\1/p' gradle/libs.versions.toml)"
RUST="$(sed -n 's/^channel = "\(.*\)"/\1/p' rust/rust-toolchain.toml)"
GRADLE_VERSION="$(sed -n 's#^distributionUrl=.*/gradle-\(.*\)-bin\.zip#\1#p' gradle/wrapper/gradle-wrapper.properties)"
if [ "$NDK" != "$IMAGE_NDK" ] || [ "$RUST" != "$IMAGE_RUST" ] || [ "$GRADLE_VERSION" != "$IMAGE_GRADLE" ]; then
    fail "The build image has NDK $IMAGE_NDK, Rust $IMAGE_RUST, Gradle $IMAGE_GRADLE; the repository" \
        "wants $NDK, $RUST, $GRADLE_VERSION. Build a new image (the \"Build CI image\" workflow)."
fi

# Signing: the key and keystore.properties exist only for this build (both are git-ignored).
trap 'rm -f keystore.properties keys/estuary-release.jks' EXIT
mkdir -p keys
printf '%s' "$KEYSTORE_BASE64" | base64 -d > keys/estuary-release.jks
cat > keystore.properties <<EOF
storeFile=keys/estuary-release.jks
storePassword=$KEYSTORE_PASSWORD
keyAlias=$KEY_ALIAS
keyPassword=$KEY_PASSWORD
EOF

# The image's Gradle (the wrapper's version), so nothing is downloaded for it. One Rust build: the
# Android core with fat LTO, on its own first (Gradle runs tasks side by side, and the runner's
# 16 GB can run out with the Kotlin compiler beside it). The Kotlin bindings are read from that
# same library (UniFFI reads Android's ELF as well as this computer's), copied out of the build so
# the bindings task doesn't read another task's output; so no core is built for this computer.
# Maven Central and Gradle's plugin portal now and then refuse or drop downloads, sometimes for
# minutes (HTTP 409, 429, 5xx, resets), failing the build before anything compiles; crates.io too.
# Gradle retries each request more and waits longer for it (GRADLE_NET), cargo too
# (CARGO_NET_RETRY), and a build that still failed on a download is run again, up to four times,
# after 1, 3 and 5 minutes. Other failures aren't retried.
export CARGO_NET_RETRY="${CARGO_NET_RETRY:-10}"
GRADLE_NET=(-Dorg.gradle.internal.repository.max.retries=6 -Dorg.gradle.internal.repository.initial.backoff=2000
    -Dorg.gradle.internal.http.connectionTimeout=60000 -Dorg.gradle.internal.http.socketTimeout=120000)
DOWNLOAD_FAILED='could not (resolve|get|head|download)|received status code|failed to (download|get) |spurious network error'
run_gradle() { gradle --no-daemon --console=plain "${GRADLE_NET[@]}" "$@"; }
build() {
    local wait
    for wait in 60 180 300 ""; do
        run_gradle "$@" 2>&1 | tee /tmp/gradle.log && return
        grep -qiE "$DOWNLOAD_FAILED" /tmp/gradle.log || return 1
        [ -n "$wait" ] || { echo "Downloads kept failing (4 tries)" >&2; return 1; }
        echo "A download failed; trying again in $wait s" >&2
        sleep "$wait"
    done
}
build :android:cargoNdkBuildRelease
rm -rf build/bindings-core && mkdir -p build/bindings-core
cp android/build/generated/jniLibs/cargoNdkBuildRelease/arm64-v8a/libestuary_core.so build/bindings-core/
build -Pestuary.bindingsLibrary=build/bindings-core/libestuary_core.so :android:assembleRelease :android:bundleRelease
rm -f keystore.properties keys/estuary-release.jks

# Check the APK is signed with the release key.
APK=android/build/outputs/apk/release/android-release.apk
BUILD_TOOLS="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -n 1)"
CERT="$("$BUILD_TOOLS/apksigner" verify --print-certs "$APK" | sed -n 's/.*certificate SHA-256 digest: //p' | head -n 1)"
[ "$CERT" = "$EXPECTED_CERT_SHA256" ] || fail "The APK isn't signed with the release key (certificate $CERT)"

# Android must be able to load every class: R8 once made one it refuses, and 0.3.0 crashed at
# start (ci/check-apk.py).
rm -rf build/apk-check && mkdir -p build/apk-check
unzip -q "$APK" 'classes*.dex' -d build/apk-check
for dex in build/apk-check/classes*.dex; do "$BUILD_TOOLS/dexdump" "$dex" > "${dex%.dex}.txt"; done
python3 ci/check-apk.py build/apk-check/classes*.txt

# The bundle for Google Play, signed with the same key (its upload key).
AAB=android/build/outputs/bundle/release/android-release.aab
AAB_CERT="$(keytool -printcert -jarfile "$AAB" | sed -n 's/^[[:space:]]*SHA256: //p' | head -n 1 | tr -d ':' | tr 'A-F' 'a-f')"
[ "$AAB_CERT" = "$EXPECTED_CERT_SHA256" ] || fail "The app bundle isn't signed with the release key (certificate $AAB_CERT)"

rm -rf dist && mkdir -p dist
cp "$APK" "dist/Estuary-$VERSION.apk"
cp "$AAB" "dist/Estuary-$VERSION.aab"
cp "changelog/$VERSION.md" dist/notes.md
(cd dist && sha256sum "Estuary-$VERSION.apk" "Estuary-$VERSION.aab" > SHA256SUMS)
ls -l dist
cat dist/SHA256SUMS
