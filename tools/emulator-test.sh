#!/usr/bin/env bash
set -euo pipefail

sdkmanager 'emulator' 'system-images;android-35;google_apis;x86_64'
sudo chmod a+rw /dev/kvm
avdmanager create avd --force --name gpp-ci --package 'system-images;android-35;google_apis;x86_64' <<< no
mkdir -p build
"$ANDROID_HOME/emulator/emulator" @gpp-ci -no-window -no-audio -no-boot-anim -no-snapshot \
  -accel on -gpu swiftshader_indirect > build/emulator.log 2>&1 &
pid=$!
trap 'adb logcat -d > build/logcat.txt || true; adb emu kill || kill "$pid" || true' EXIT
timeout 300 bash -c 'adb wait-for-device; until [[ $(adb shell getprop sys.boot_completed) == 1 ]]; do sleep 2; done'
adb shell input keyevent 82
./gradlew connectedDebugAndroidTest
