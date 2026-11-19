#!/usr/bin/env bash
set -euo pipefail
mkdir -p emulator-evidence
echo "ENVIRONMENT_COMPARISON_API=$WALKMATE_COMPARE_API"
adb shell getprop ro.build.fingerprint
adb shell getprop ro.product.cpu.abi
adb shell getprop ro.build.version.sdk
grep -E '^(hw.camera.back|hw.camera.front)=' "$ANDROID_AVD_HOME/test.avd/config.ini" || true
curl --fail --location --retry 2 --max-time 120 --output "$RUNNER_TEMP/arcore-1.57.0-emulator.apk" https://github.com/google-ar/arcore-android-sdk/releases/download/1.57.0/Google_Play_Services_for_AR_1.57.0_x86_for_emulator.apk
python3 -c 'import hashlib,os,pathlib; p=pathlib.Path(os.environ["RUNNER_TEMP"])/"arcore-1.57.0-emulator.apk"; assert hashlib.sha256(p.read_bytes()).hexdigest()=="92741f6f873c232a07173b50adeee6b1c2f5a048bc071c80cf741b0cde0f73c4"'
adb install -r "$RUNNER_TEMP/arcore-1.57.0-emulator.apk"
python3 - <<'PY'
import hashlib, pathlib, subprocess
files = sorted(pathlib.Path('emulator-apks').rglob('*.apk'), key=lambda p: 'androidTest' in str(p))
assert len(files) == 2, files
for f in files:
    print("APK_SHA256", hashlib.sha256(f.read_bytes()).hexdigest(), f)
    subprocess.run(['adb', 'install', '-r', '-t', str(f)], check=True)
PY
app=kr.co.hanium.dreamup.walksafe
adb shell pm grant "$app" android.permission.CAMERA
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
for package in "$app" com.google.ar.core; do
  echo "APK_VERSION $package"
  adb shell dumpsys package "$package" | sed -n '/primaryCpuAbi=/p; /versionName=/p'
done
adb shell dumpsys media.camera > emulator-evidence/camera-before.txt
echo "CAMERA_TOPOLOGY_BEGIN"
sed -n '1,95p' emulator-evidence/camera-before.txt
grep -Ei 'Camera ID|Camera HAL device|Device [0-9]+|Facing:|Camera [0-9]+:|internal/(0|1|10)' emulator-evidence/camera-before.txt | head -n 60 || true
echo "CAMERA_TOPOLOGY_END"
adb logcat -c
adb shell am instrument -w -r -e class "$app.ArCoreDepthCapabilityDeviceTest" "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee emulator-evidence/arcore.txt
adb logcat -d -v threadtime > emulator-evidence/logcat.txt
echo "ARCORE_NATIVE_ERRORS_BEGIN"
grep -iE 'unknown device 0|Failed to create cameras|failed to create.*session|AR_ERROR_FATAL|getCameraCharacteristics|CameraDevice.*[Ee]rror' emulator-evidence/logcat.txt | tail -n 60 || true
echo "ARCORE_NATIVE_ERRORS_END"
python3 - <<'PY'
import json, os, pathlib, re
output = pathlib.Path('emulator-evidence/arcore.txt').read_text()
match = re.search(r'walksafe_arcore_depth_capability=(.+)', output)
assert match and 'OK (1 test)' in output, 'Missing actual native diagnostic'
fields = dict(part.strip().split('=', 1) for part in match[1].split(','))
established = fields['sessionError'] == 'none' and fields['automaticDepthSupported'] in ('true', 'false') and fields['rawDepthOnlySupported'] in ('true', 'false')
print("ARCORE_ENV_RESULT", json.dumps({"api": int(os.environ["WALKMATE_COMPARE_API"]), "sessionEstablished": established, **fields}))
assert established, "Native ARCore session was not established"
PY
