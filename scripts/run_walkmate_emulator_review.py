#!/usr/bin/env python3
"""Install the reviewed APKs and retain actual instrumentation outcomes on a disposable AVD."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time


NAMESPACE = "kr.co.hanium.dreamup.walksafe"
PERMISSIONS = [
    "CAMERA", "RECORD_AUDIO", "ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION",
    "ACTIVITY_RECOGNITION", "POST_NOTIFICATIONS",
]


def apk_application_id(apk):
    analyzer = shutil.which("apkanalyzer")
    if not analyzer:
        analyzer = Path(os.environ["ANDROID_HOME"]) / "cmdline-tools/latest/bin/apkanalyzer"
    return subprocess.check_output([analyzer, "manifest", "application-id", apk], text=True).strip()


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

    def instrument(label, klass, expected, **arguments):
        command = ["shell", "am", "instrument", "-w", "-r", "-e", "class", klass]
        for key, value in arguments.items():
            command.extend(["-e", key, str(value).lower() if isinstance(value, bool) else str(value)])
        command.append(runner)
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
            if label == "metric-support-worker-and-reopen":
                match = re.search(r"walksafe_metric_native_support=([^\r\n]+)", output)
                observation = dict(part.strip().split("=", 1) for part in match[1].split(",")) if match else {}
                result["metricSupport"] = observation
                camera = re.search(r"EMULATOR_CAMERA native_entry=true actual_camerax=true opens=2 closes=2 copied_frames=(\d+)", output)
                result["cameraFramesAfterNativeQuery"] = int(camera[1]) if camera else 0
                support = observation.get("support")
                failure = observation.get("failure")
                outcome_observed = ((support in {"SUPPORTED", "UNSUPPORTED"} and failure == "NONE") or
                                    (support == "UNKNOWN" and failure not in {None, "NONE"}))
                result["success"] = (ok and outcome_observed and observation.get("released") == "true" and
                                     observation.get("callbacks") == "1" and result["cameraFramesAfterNativeQuery"] >= 6)
                if not result["success"]:
                    result["diagnosticFailure"] = "Native support, exact release or subsequent CameraX capture evidence missing"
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
        package = apk_application_id(apps[0])
        runner = apk_application_id(tests[0]) + "/androidx.test.runner.AndroidJUnitRunner"
        for path in apps + tests:
            print(adb("install", "-r", "-t", str(path), timeout=180).stdout, flush=True)
        for permission in PERMISSIONS:
            adb("shell", "pm", "grant", package, "android.permission." + permission)
        adb("logcat", "-c")
        instrument("distance-warning-replay", NAMESPACE + ".depth.DistanceWarningReplayAndroidTest", 7)
        # Absence of a Korean offline voice is a recorded failure after explicit opt-in.
        instrument("native-speech-continuity", NAMESPACE + ".voice.SpeechOutputNativeContinuityDeviceTest", 3,
                   allowSpeechOutputNativeContinuityTest=True)
        instrument("unknown-object-speech", NAMESPACE + ".feedback.UnknownObjectSpeechDeviceTest", 3,
                   allowUnknownObjectSpeechTest=True)
        (args.output / "lastanr-after-speech.txt").write_text(
            adb("shell", "dumpsys", "activity", "lastanr", check=False).stdout)
        instrument("camera-layout", NAMESPACE + ".CameraPreviewLayoutDeviceTest", 1)
        instrument("camera-open-close-reopen", NAMESPACE + ".runtime.camera.EmulatorCameraFallbackAndroidTest", 1)
        image = adb("exec-out", "run-as", package, "cat", "cache/emulator-main-entry.png", check=False, binary=True)
        if image.returncode == 0 and image.stdout.startswith(b"\x89PNG"):
            (args.output / "main-entry.png").write_bytes(image.stdout)
        instrument("native-model-pair", NAMESPACE + ".runtime.vision.remote.VisionProductionModelsAndroidTest", 2,
                   visionProductionModelTests=True)
        instrument("native-model-admission", NAMESPACE + ".runtime.vision.remote.VisionNativeAdmissionAndroidTest", 3,
                   visionRemoteFaultTests=True)
        instrument("native-point-tracking", NAMESPACE + ".inference.tracking.UnknownMaterialPointNativeDeviceTest", 1)
        instrument("metric-support-worker-and-reopen", NAMESPACE + ".runtime.metric.MetricSupportIsolationFaultDeviceTest", 6,
                   allowMetricSupportIsolationFaults=True)
        (args.output / "arcore-camera-service.txt").write_text(
            adb("shell", "dumpsys", "media.camera", check=False).stdout)
        instrument("arcore-capability-diagnostic", NAMESPACE + ".ArCoreDepthCapabilityDeviceTest", 1)
        permission_class = NAMESPACE + ".session.PermissionObservationDeviceTest"
        for label, fine, coarse, notifications in [
            ("permission-granted", True, True, True),
            ("permission-coarse-only", False, True, False),
            ("permission-no-location", False, False, False),
        ]:
            for permission, granted in [("ACCESS_FINE_LOCATION", fine), ("ACCESS_COARSE_LOCATION", coarse),
                                        ("POST_NOTIFICATIONS", notifications)]:
                adb("shell", "pm", "grant" if granted else "revoke", package, "android.permission." + permission)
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
            report["success"] = len(results) == 13 and all(stage["success"] for stage in results)
            (args.output / "summary.json").write_text(json.dumps(report, indent=2))
    if not report["success"]:
        raise SystemExit("Emulator validation has failed or incomplete stages; see summary.json")


if __name__ == "__main__":
    main()
