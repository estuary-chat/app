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
emulator_pid=
# adb waits for a device that isn't there (logcat does, forever): every call to it has a time limit,
# and the logs are read only from an emulator that's up.
fail() {
  echo "::error::$*"
  if [ "$(timeout 10 "$adb" get-state 2> /dev/null)" = device ]; then
    timeout 60 "$adb" logcat -b crash -d > "$out/crash.txt" 2>&1
    timeout 60 "$adb" logcat -d > "$out/logcat.txt" 2>&1
  fi
  if [ -s "$out/emulator.log" ]; then
    echo "::group::The end of the emulator's log (emulator.log)"
    tail -n 40 "$out/emulator.log"
    echo "::endgroup::"
  fi
  timeout 30 "$adb" emu kill > /dev/null 2>&1
  [ -n "$emulator_pid" ] && kill "$emulator_pid" 2> /dev/null
  exit 1
}

sdkmanager="$sdk/cmdline-tools/latest/bin/sdkmanager"
yes 2> /dev/null | "$sdkmanager" --licenses > /dev/null 2>&1
"$sdkmanager" --install emulator platform-tools "$image" > "$out/sdkmanager.log" 2>&1 \
  || { echo "::error::sdkmanager failed (sdkmanager.log)"; exit 1; }
# One folder for the AVD that avdmanager and the emulator both use: left to their defaults, the
# runner's avdmanager made it where the emulator didn't look ("Unknown AVD name"). Not in the
# output folder: its disk images (gigabytes) would go into the uploaded logs.
export ANDROID_AVD_HOME="${RUNNER_TEMP:-/tmp}/avd"
mkdir -p "$ANDROID_AVD_HOME"
echo no | "$sdk/cmdline-tools/latest/bin/avdmanager" create avd --force --name try --package "$image" --device pixel_6 \
  > "$out/avdmanager.log" 2>&1 || { echo "::error::avdmanager failed (avdmanager.log)"; tail -n 30 "$out/avdmanager.log"; exit 1; }
[ -f "$ANDROID_AVD_HOME/try.ini" ] \
  || { echo "::error::avdmanager made no AVD in $ANDROID_AVD_HOME (avdmanager.log)"; tail -n 30 "$out/avdmanager.log"; exit 1; }

emulator="$sdk/emulator/emulator"
# Without KVM the emulator stops at once (or crawls): say so plainly.
timeout 60 "$emulator" -accel-check > "$out/accel.txt" 2>&1 \
  || { cat "$out/accel.txt"; fail "The emulator has no hardware acceleration (accel.txt)"; }
"$emulator" -avd try -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect \
  -memory 4096 > "$out/emulator.log" 2>&1 &
emulator_pid=$!
# A cold boot on the runner takes a few minutes; up to 15, and no longer than the emulator lives.
start=$SECONDS
until [ "$(timeout 10 "$adb" shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = 1 ]; do
  kill -0 "$emulator_pid" 2> /dev/null || { wait "$emulator_pid"; fail "The emulator stopped while starting (status $?; emulator.log)"; }
  [ $((SECONDS - start)) -lt 900 ] || fail "The emulator didn't finish booting in 15 minutes (emulator.log)"
  sleep 5
done
echo "Emulator booted after $((SECONDS - start)) s"
abis="$(timeout 30 "$adb" shell getprop ro.product.cpu.abilist | tr -d '\r')"
echo "Emulator up; it runs $abis"
case ",$abis," in *,arm64-v8a,*) ;; *) fail "The emulator can't run arm64 apps ($abis)";; esac

timeout 600 "$adb" install -r "$apk" > "$out/install.txt" 2>&1 || fail "adb install failed (install.txt)"
timeout 30 "$adb" logcat -c
activity="$(timeout 30 "$adb" shell cmd package resolve-activity --brief chat.estuary | tail -n 1 | tr -d '\r')"
timeout 300 "$adb" shell am start -W -n "$activity" > "$out/start.txt" 2>&1 || fail "Estuary didn't start (start.txt)"
grep -q 'Status: ok' "$out/start.txt" || fail "Estuary didn't start (start.txt)"
sleep 60
pid="$(timeout 30 "$adb" shell pidof chat.estuary | tr -d '\r')"
timeout 60 "$adb" logcat -b crash -d > "$out/crash.txt" 2>&1
timeout 60 "$adb" logcat -d > "$out/logcat.txt" 2>&1
grep -q 'chat\.estuary' "$out/crash.txt" && fail "Estuary crashed (crash.txt)"
[ -n "$pid" ] || fail "Estuary isn't running a minute after it started (logcat.txt)"
echo "Estuary is running after a minute (pid $pid), with no crash"
timeout 30 "$adb" emu kill > /dev/null 2>&1
exit 0
