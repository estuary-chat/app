#!/usr/bin/env bash
# Installs the release APK on an emulator and opens it as a user would, before it may go into a
# release: it must still be running a minute later, with nothing of it in the crash log. (0.3.0 and
# 0.8.0 crashed at every start, which no build step noticed.) .github/workflows/release.yml runs it
# on a Linux runner, with its Android SDK and KVM, from the repository's root:
#
#   ci/try-android.sh <the .apk> <output folder>
#
# The APK is arm64 only; the x86_64 system image runs it through the ARM translation Google's images
# carry, which is slow but runs the real thing, R8's output and the Rust core included. The logs
# (install, start, crash buffer, logcat) are left in the output folder. Exits 1 if anything fails.
set -uo pipefail

apk="${1:?usage: ci/try-android.sh <the .apk> <output folder>}"
out="${2:?}"
mkdir -p "$out"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?no Android SDK}}"
image='system-images;android-34;google_apis;x86_64'
adb="$sdk/platform-tools/adb"
fail() {
  echo "::error::$*"
  "$adb" logcat -b crash -d > "$out/crash.txt" 2> /dev/null
  "$adb" logcat -d > "$out/logcat.txt" 2> /dev/null
  "$adb" emu kill > /dev/null 2>&1
  exit 1
}

sdkmanager="$sdk/cmdline-tools/latest/bin/sdkmanager"
yes | "$sdkmanager" --licenses > /dev/null 2>&1
"$sdkmanager" --install emulator platform-tools "$image" > "$out/sdkmanager.log" 2>&1 \
  || { echo "::error::sdkmanager failed (sdkmanager.log)"; exit 1; }
echo no | "$sdk/cmdline-tools/latest/bin/avdmanager" create avd --force --name try --package "$image" --device pixel_6 \
  > "$out/avdmanager.log" 2>&1 || { echo "::error::avdmanager failed (avdmanager.log)"; exit 1; }

"$sdk/emulator/emulator" -avd try -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect \
  -memory 4096 > "$out/emulator.log" 2>&1 &
timeout 120 "$adb" wait-for-device || fail "The emulator didn't come up (emulator.log)"
booted=
for _ in $(seq 1 120); do
  [ "$("$adb" shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = 1 ] && { booted=1; break; }
  sleep 5
done
[ -n "$booted" ] || fail "The emulator didn't finish booting in 10 minutes"
abis="$("$adb" shell getprop ro.product.cpu.abilist | tr -d '\r')"
echo "Emulator up; it runs $abis"
case ",$abis," in *,arm64-v8a,*) ;; *) fail "The emulator can't run arm64 apps ($abis)";; esac

"$adb" install -r "$apk" > "$out/install.txt" 2>&1 || fail "adb install failed (install.txt)"
"$adb" logcat -c
activity="$("$adb" shell cmd package resolve-activity --brief chat.estuary | tail -n 1 | tr -d '\r')"
"$adb" shell am start -W -n "$activity" > "$out/start.txt" 2>&1 || fail "Estuary didn't start (start.txt)"
grep -q 'Status: ok' "$out/start.txt" || fail "Estuary didn't start (start.txt)"
sleep 60
pid="$("$adb" shell pidof chat.estuary | tr -d '\r')"
"$adb" logcat -b crash -d > "$out/crash.txt" 2>&1
"$adb" logcat -d > "$out/logcat.txt" 2>&1
grep -q 'chat\.estuary' "$out/crash.txt" && fail "Estuary crashed (crash.txt)"
[ -n "$pid" ] || fail "Estuary isn't running a minute after it started (logcat.txt)"
echo "Estuary is running after a minute (pid $pid), with no crash"
"$adb" emu kill > /dev/null 2>&1
exit 0
