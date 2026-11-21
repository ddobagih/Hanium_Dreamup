"""Run the fixed replay and emit lossless per-frame measurements plus actual speech event times."""
import base64
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from urllib.request import urlopen

APP = "kr.co.hanium.dreamup.walksafe"
RUNNER = APP + ".test/androidx.test.runner.AndroidJUnitRunner"


def command(*parts):
    return subprocess.check_output(list(parts), text=True, stderr=subprocess.STDOUT, timeout=900)


def instrument(name, *extra):
    output = command("adb", "shell", "am", "instrument", "-w", "-r", "-e", "class", APP + "." + name, *extra, RUNNER)
    print(output, flush=True)
    if not re.search(r"OK \(1 test\)", output) or "INSTRUMENTATION_STATUS_CODE: -3" in output:
        raise RuntimeError("Instrumentation did not execute exactly one passing test")
    return output


def main():
    for p in sorted(Path("emulator-apks").glob("**/*.apk"), key=lambda p: "androidTest" in str(p)):
        print(command("adb", "install", "-r", "-t", str(p)), flush=True)
    command("adb", "shell", "run-as", APP, "rm", "-f", "files/recorded_results.jsonl")
    instrument("depth.RecordedRangeReplayAndroidTest#replayPhysicalCaptures")
    data = subprocess.check_output(["adb", "exec-out", "run-as", APP, "cat", "files/recorded_results.jsonl"])
    rows = [json.loads(line) for line in data.splitlines()]
    assert len(rows) == len({r["id"] for r in rows}) == 64
    (Path(os.environ["RUNNER_TEMP"]) / "recorded_results.jsonl").write_bytes(data)
    packed = base64.b64encode(gzip.compress(data, mtime=0)).decode()
    for n in range(0, len(packed), 1600):
        print("WM21_PACK", n // 1600, packed[n:n+1600], flush=True)
    print("WM21_RESULTS", len(rows), hashlib.sha256(data).hexdigest(), flush=True)

    url = "https://github.com/espeak-ng/espeak-ng/releases/download/1.52.0/espeak-1.52.0-signed.apk"
    with urlopen(url, timeout=90) as response:
        apk = response.read()
    assert hashlib.sha256(apk).hexdigest() == "741b46abf84d843f9b0cce80136f60ffee9b9fe591601b9701aa2a9ff99c9ddf"
    with tempfile.NamedTemporaryFile(suffix=".apk") as f:
        f.write(apk)
        f.flush()
        print(command("adb", "install", "-r", "-t", f.name))
    command("adb", "shell", "settings", "put", "secure", "tts_default_synth", "com.reecedunn.espeak")
    print(command("adb", "shell", "am", "start", "-W", "-n", "com.reecedunn.espeak/.DownloadVoiceData"))
    # The engine installs its bundled voices in app-private storage on first launch.
    import time
    time.sleep(5)
    command("adb", "shell", "input", "keyevent", "KEYCODE_HOME")
    command("adb", "shell", "input", "keyevent", "KEYCODE_WAKEUP")
    command("adb", "shell", "wm", "dismiss-keyguard")
    for n in range(3):
        output = instrument("voice.SpeechOutputNativeContinuityDeviceTest#actualStopRiskCancelsTheCommandAndItsWaitingStatusResumesAutomaticallyAfterRiskDone",
                            "-e", "allowSpeechOutputNativeContinuityTest", "true")
        events = re.findall(r"RISK\.(REQUESTED|STARTED|DONE)@(\d+)", output)
        times = {event: int(at) for event, at in events}
        if set(times) != {"REQUESTED", "STARTED", "DONE"}:
            raise RuntimeError("Missing clocked RISK events")
        print("WM21_SPEECH", n, json.dumps(times, sort_keys=True), flush=True)


if __name__ == "__main__":
    main()
