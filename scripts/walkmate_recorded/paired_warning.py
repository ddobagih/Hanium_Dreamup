import os
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET

repo = Path(os.environ["GITHUB_WORKSPACE"])
src = repo / "apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/delivery/RiskFeedbackDeliveryController.kt"
base = subprocess.check_output(["git", "show", "dc17ed5a27f749a1250dce1e7076fe3f9115e88c:apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/delivery/RiskFeedbackDeliveryController.kt"], cwd=repo)
fixed = src.read_bytes()
assert fixed != base
case = "kr.co.hanium.dreamup.walksafe.feedback.delivery.RiskFeedbackDeliveryBehaviorTest"
red = "sameSpokenRangeSurvivesAFreshFrameBeforeNativeStart"
negative = "materiallyDifferentOrUnsupportedRangeRetiresThePreparedSentence"
app = repo / "apps/android"
report = app / ("app/build/test-results/testDebugUnitTest/TEST-" + case + ".xml")
gradle = ["./gradlew", ":app:testDebugUnitTest", "--init-script", str(repo / "scripts/walkmate-ci-central-endpoint.gradle"),
          "--dependency-verification=strict", "--no-daemon", "--max-workers=1", "--console=plain",
          "-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8",
          "-Pkotlin.daemon.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=512m"]

def execute(label, content, filters):
    src.write_bytes(content)
    report.unlink(missing_ok=True)
    args = [flag for item in filters for flag in ("--tests",item)]
    status = subprocess.run(gradle+args, cwd=app).returncode
    suite = ET.parse(report).getroot()
    outcomes = {t.get("name"): ("FAIL" if t.find("failure") is not None or t.find("error") is not None else
                "SKIP" if t.find("skipped") is not None else "PASS") for t in suite.findall("testcase")}
    print("WM21_PAIRED",label,status,outcomes,flush=True)
    if label == "before":
        assert status != 0 and outcomes == {red:"FAIL",negative:"PASS"}, outcomes
    else:
        assert status == 0 and outcomes.get(red)=="PASS" and outcomes.get(negative)=="PASS" and set(outcomes.values())=={"PASS"},outcomes

try:
    execute("before", base, [case+"."+red, case+"."+negative])
    execute("after", fixed, [case])
finally:
    src.write_bytes(fixed)
