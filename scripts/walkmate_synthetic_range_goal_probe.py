#!/usr/bin/env python3
"""Run the instrumented range replay, then score its displayed values with the PR evaluator."""
import csv
import json
from pathlib import Path
import re
import subprocess
import sys

from run_walkmate_emulator_review import apk_application_id

root = Path("emulator-evidence")
root.mkdir(exist_ok=True)

def run(*args):
    outcome = subprocess.run(args, check=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             text=True, timeout=180)
    return outcome.stdout

app_apk, = Path("emulator-apks/debug").glob("*.apk")
test_apk, = Path("emulator-apks/androidTest/debug").glob("*.apk")
for apk in (app_apk, test_apk):
    print(run("adb", "install", "-r", "-t", str(apk)), flush=True)
target = "kr.co.hanium.dreamup.walksafe.depth.DistanceWarningReplayAndroidTest#exportDisplayedRangesForKnownSyntheticPlanes"
runner_lines = run("adb", "shell", "pm", "list", "instrumentation").splitlines()
print("RUNNERS", runner_lines, flush=True)
component = apk_application_id(test_apk) + "/androidx.test.runner.AndroidJUnitRunner"
expected = f"instrumentation:{component} (target={apk_application_id(app_apk)})"
if expected not in runner_lines:
    raise RuntimeError(f"Instrumentation for installed APKs missing: {expected}")
run("adb", "logcat", "-c")
instrument = run("adb", "shell", "am", "instrument", "-w", "-r", "-e", "class", target, component)
print(instrument, flush=True)
if not re.search(r"OK \(1 test\)", instrument):
    raise RuntimeError("Replay did not complete")
logs = run("adb", "logcat", "-d", "-s", "WalkMateRange:I")
print(logs, flush=True)
pattern = re.compile(r"WM_RANGE (\d+) (\w+) (\S+) (\w+)")
observations = pattern.findall(logs)
scenes = ("clean", "noise", "far_outliers", "bias_4", "bias_8", "missing")
expected = {(mm, scene) for mm in (1000, 2000, 4000) for scene in scenes}
assert len(observations) == len(expected) and {(int(mm), scene) for mm, scene, _, _ in observations} == expected
# Reference values are declared independently of the logged estimates.
labels = [{"frame_id": f"{mm}-{scene}", "3d_list": [{"class": "person", "bbox": [2, 2, 18, 18],
           "distance": mm / 1000}]} for mm, scene in sorted(expected)]
gt = root / "synthetic-reference.json"
gt.write_text(json.dumps(labels), encoding="utf-8")
pred = root / "displayed.csv"
with pred.open("w", newline="", encoding="utf-8") as stream:
    writer = csv.writer(stream)
    writer.writerow(["frame_id","class","x1","y1","x2","y2","distance_m","depth_source"])
    for mm, scene, distance, source in observations:
        writer.writerow([f"{mm}-{scene}","person",2,2,18,18,"" if distance == "NA" else distance,source])
print(run(sys.executable,"scripts/evaluate_aihub_depth_vs_android.py","--dataset-root",str(gt),
          "--predictions-csv",str(pred),"--bbox-pixel","--out-dir",str(root)), flush=True)
summary = json.loads((root / "match_summary.json").read_text())
print("WM_SCORED " + json.dumps(summary["distance_goal"]["overall"], sort_keys=True), flush=True)
assert summary["distance_goal"]["overall"]["eligible_gt"] == 18 and summary["pairing"]["matched_count"] == 18
with (root / "match_detail.csv").open(newline="", encoding="utf-8") as stream:
    for row in csv.DictReader(stream):
        print("WM_DETAIL",row["frame_id"],row["pred_distance_m"],row["abs_relative_error_pct"],row["within_5pct"])
