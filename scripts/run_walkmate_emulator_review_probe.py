#!/usr/bin/env python3
"""Install the reviewed APKs and retain actual instrumentation outcomes on a disposable AVD."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET


PACKAGE = "kr.co.hanium.dreamup.walksafe"
RUNNER = PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"
PERMISSIONS = [
    "CAMERA", "RECORD_AUDIO", "ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION",
    "ACTIVITY_RECOGNITION", "POST_NOTIFICATIONS",
]


def instrumentation_results(output):
    """A sendStatus(0, telemetry) packet is not a completed JUnit test."""
    packet = {}
    cases = []
    for line in output.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, separator, value = line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            if separator:
                packet[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = int(line.removeprefix("INSTRUMENTATION_STATUS_CODE: ").strip())
            if packet.get("class") and packet.get("test") and code != 1:
                cases.append({"class": packet["class"], "test": packet["test"], "status": code})
            packet = {}
    return cases


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apks", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    results = []
    report = {
        "sourceCommit": os.environ.get("WALKSAFE_SOURCE_COMMIT"),
        "runnerCommit": os.environ.get("GITHUB_SHA"),
        "environment": "Android google_apis x86_64 emulator; actual API recorded in sdk",
        "physicalDistanceAccuracy": "NOT_TESTED",
        "physicalThermalPerformance": "NOT_TESTED",
        "liveBackendAuthentication": "NOT_TESTED",
        "stages": results,
    }

    def adb(*command, check=True, timeout=60, binary=False):
        return subprocess.run(["adb", *command], check=check, capture_output=True,
                              text=not binary, timeout=timeout)

    def recover_boot_system_ui():
        path = "/data/local/tmp/walkmate-system-ui.xml"
        evidence = {"detected": False, "action": "none"}
        try:
            dumped = adb("shell", "uiautomator", "dump", path, check=False, timeout=25)
            if dumped.returncode != 0:
                evidence["observation"] = "uiautomator_dump_failed"
                return evidence
            raw = adb("shell", "cat", path, check=False).stdout
            (args.output / "boot-windows.xml").write_text(raw)
            nodes = list(ET.fromstring(raw).iter("node"))
            title = next((node for node in nodes if node.get("text") == "System UI isn't responding"), None)
            if title is None:
                return evidence
            evidence["detected"] = True
            close = next((node for node in nodes if node.get("text") == "Close app"
                          and node.get("package") == title.get("package")), None)
            if close is None:
                evidence["observation"] = "close_button_missing"
                return evidence
            bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", close.get("bounds", ""))
            if bounds is None:
                evidence["observation"] = "close_button_bounds_missing"
                return evidence
            x0, y0, x1, y1 = map(int, bounds.groups())
            if not (x1 > x0 and y1 > y0):
                evidence["observation"] = "close_button_bounds_invalid"
                return evidence
            before = adb("exec-out", "screencap", "-p", check=False, binary=True)
            if before.returncode == 0:
                (args.output / "boot-system-ui-anr.png").write_bytes(before.stdout)
            adb("shell", "input", "tap", str((x0 + x1) // 2), str((y0 + y1) // 2))
            evidence["action"] = "selected_close_app_once"
            time.sleep(4)
            after = adb("exec-out", "screencap", "-p", check=False, binary=True)
            if after.returncode == 0:
                (args.output / "boot-system-ui-after.png").write_bytes(after.stdout)
        except (ET.ParseError, subprocess.SubprocessError) as error:
            evidence["observation"] = type(error).__name__
        return evidence

    def instrument(label, klass, expected, **arguments):
        command = ["shell", "am", "instrument", "-w", "-r", "-e", "class", klass]
        for key, value in arguments.items():
            command.extend(["-e", key, str(value).lower() if isinstance(value, bool) else str(value)])
        command.append(RUNNER)
        started = time.monotonic()
        try:
            execution = adb(*command, check=False, timeout=420)
            output = execution.stdout + execution.stderr
            cases = instrumentation_results(output)
            codes = [case["status"] for case in cases]
            passed = codes.count(0)
            skipped = codes.count(-3) + codes.count(-4)
            failed = codes.count(-1) + codes.count(-2)
            complete = bool(re.search(r"^INSTRUMENTATION_CODE: -1\s*$", output, re.M))
            ok = execution.returncode == 0 and complete and len(cases) == expected and passed == expected and failed == skipped == 0
            result = dict(stage=label, expected=expected, passed=passed, failed=failed, skipped=skipped,
                          completed=complete, returncode=execution.returncode, success=ok, cases=cases)
            if label == "arcore-capability-diagnostic":
                match = re.search(r"walksafe_arcore_depth_capability=([^\r\n]+)", output)
                observation = dict(part.strip().split("=", 1) for part in match[1].split(",")) if match else {}
                result["arcore"] = observation
                session_created = observation.get("sessionError") == "none"
                capability_observed = all(observation.get(key) in {"true", "false"} for key in
                                          ("automaticDepthSupported", "rawDepthOnlySupported"))
                result["success"] = ok and session_created and capability_observed
                if not result["success"]:
                    result["diagnosticFailure"] = "ARCore session or depth capability was not actually established"
        except subprocess.TimeoutExpired as error:
            output = str(error)
            result = dict(stage=label, expected=expected, success=False, timeout=True)
        result["elapsedSeconds"] = round(time.monotonic() - started, 3)
        (args.output / f"{label}.txt").write_text(output)
        results.append(result)
        print(json.dumps(result), flush=True)
        print(output[-12000:], flush=True)
        if label in {"native-speech-continuity", "unknown-object-speech", "native-model-pair"}:
            (args.output / f"{label}-lastanr.txt").write_text(adb("shell", "dumpsys", "activity", "lastanr", check=False).stdout)
            image = adb("exec-out", "screencap", "-p", check=False, binary=True)
            if image.returncode == 0 and image.stdout.startswith(b"\x89PNG"):
                (args.output / f"{label}-screen.png").write_bytes(image.stdout)
        (args.output / "summary.json").write_text(json.dumps(report, indent=2))

    try:
        adb("wait-for-device")
        fingerprint = adb("shell", "getprop", "ro.build.fingerprint").stdout.strip()
        report["fingerprint"] = fingerprint
        report["hardware"] = adb("shell", "getprop", "ro.hardware").stdout.strip()
        report["sdk"] = adb("shell", "getprop", "ro.build.version.sdk").stdout.strip()
        if report["hardware"] not in {"ranchu", "goldfish"}:
            raise RuntimeError("This runner is restricted to a disposable Android emulator")
        apks = sorted(args.apks.rglob("*.apk"))
        tests = [path for path in apks if "androidTest" in str(path)]
        apps = [path for path in apks if path not in tests]
        if len(apps) != 1 or len(tests) != 1:
            raise RuntimeError(f"Expected one app APK and one instrumentation APK: {apks}")
        report["apkSha256"] = {str(path.relative_to(args.apks)): hashlib.sha256(path.read_bytes()).hexdigest()
                               for path in apps + tests}
        for path in apps + tests:
            print(adb("install", "-r", "-t", str(path), timeout=180).stdout, flush=True)
        for permission in PERMISSIONS:
            adb("shell", "pm", "grant", PACKAGE, "android.permission." + permission)
        report["bootSystemUi"] = recover_boot_system_ui()
        print("BOOT_SYSTEM_UI " + json.dumps(report["bootSystemUi"]), flush=True)
        adb("logcat", "-c")
        # Absence of a Korean offline voice is a recorded failure after explicit opt-in.
        instrument("native-speech-continuity", PACKAGE + ".voice.SpeechOutputNativeContinuityDeviceTest", 3,
                   allowSpeechOutputNativeContinuityTest=True)
        instrument("unknown-object-speech", PACKAGE + ".feedback.UnknownObjectSpeechDeviceTest", 3,
                   allowUnknownObjectSpeechTest=True)
        instrument("arcore-capability-diagnostic", PACKAGE + ".ArCoreDepthCapabilityDeviceTest", 1)
        instrument("camera-layout", PACKAGE + ".CameraPreviewLayoutDeviceTest", 1)
        instrument("camera-open-close-reopen", PACKAGE + ".runtime.camera.EmulatorCameraFallbackAndroidTest", 1)
        image = adb("exec-out", "run-as", PACKAGE, "cat", "cache/emulator-main-entry.png", check=False, binary=True)
        if image.returncode == 0 and image.stdout.startswith(b"\x89PNG"):
            (args.output / "main-entry.png").write_bytes(image.stdout)
        instrument("native-model-pair", PACKAGE + ".runtime.vision.remote.VisionProductionModelsAndroidTest", 2,
                   visionProductionModelTests=True)
        instrument("native-model-admission", PACKAGE + ".runtime.vision.remote.VisionNativeAdmissionAndroidTest", 3,
                   visionRemoteFaultTests=True)
        instrument("native-point-tracking", PACKAGE + ".inference.tracking.UnknownMaterialPointNativeDeviceTest", 1)
        permission_class = PACKAGE + ".session.PermissionObservationDeviceTest"
        for label, fine, coarse, notifications in [
            ("permission-granted", True, True, True),
            ("permission-coarse-only", False, True, False),
            ("permission-no-location", False, False, False),
        ]:
            for permission, granted in [("ACCESS_FINE_LOCATION", fine), ("ACCESS_COARSE_LOCATION", coarse),
                                        ("POST_NOTIFICATIONS", notifications)]:
                adb("shell", "pm", "grant" if granted else "revoke", PACKAGE, "android.permission." + permission)
            instrument(label, permission_class, 1, allowPermissionObservation=True,
                       expectedFine=fine, expectedCoarse=coarse, expectedNotifications=notifications)

    finally:
        try:
            (args.output / "logcat.txt").write_text(adb("logcat", "-d", "-v", "threadtime", check=False).stdout)
            (args.output / "packages.txt").write_text(adb("shell", "pm", "list", "packages", check=False).stdout)
            image = adb("exec-out", "screencap", "-p", check=False, binary=True)
            if image.returncode == 0:
                (args.output / "final-screen.png").write_bytes(image.stdout)
        finally:
            report["success"] = len(results) == 11 and all(stage["success"] for stage in results)
            (args.output / "summary.json").write_text(json.dumps(report, indent=2))
    if not report["success"]:
        raise SystemExit("Emulator validation has failed or incomplete stages; see summary.json")


if __name__ == "__main__":
    main()
