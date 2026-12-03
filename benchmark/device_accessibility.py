"""Exercise ISHA's debug-only, local Accessibility fixture on a connected Android phone."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", required=True)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", default="com.isha.assistant.test")
    parser.add_argument("--runs", type=int, default=5)
    parser.add_argument("--screen-off", action="store_true")
    parser.add_argument("--output", default="benchmark/accessibility-device-result.json")
    args = parser.parse_args()
    if not 1 <= args.runs <= 10:
        parser.error("Use 1–10 controlled runs.")
    prefix = [args.adb, "-s", args.serial]

    def adb(*words):
        return subprocess.check_output(prefix + list(words), timeout=30, stderr=subprocess.DEVNULL)

    sequence = 0

    def screen():
        nonlocal sequence
        for _ in range(3):
            sequence += 1
            path = f"/data/local/tmp/isha-a11y-{time.time_ns()}-{sequence}.xml"
            result = adb("shell", "uiautomator", "dump", path)
            if b"dumped to:" in result:
                return list(ET.fromstring(adb("exec-out", "cat", path)).iter("node"))
            time.sleep(.2)
        raise RuntimeError("Android returned no current UI. No tap performed.")

    def press(label):
        nodes = screen()
        targets = [n for n in nodes if n.get("package") == args.package and n.get("text", "").casefold() == label.casefold()]
        if len(targets) != 1:
            raise RuntimeError("Expected fixture control is unavailable; stopped without tapping.")
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", targets[0].get("bounds")))
        adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))

    def read_probe(name):
        return json.loads(adb("exec-out", "run-as", args.package, "cat", "files/" + name))

    report = {"date": adb("shell", "date", "+%Y-%m-%d").decode().strip(), "scope": "Controlled native Android UI fixture; not a voice or third-party app benchmark", "runs": []}
    output = Path(args.output)

    def save():
        output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf8")

    for index in range(args.runs):
        adb("shell", "run-as", args.package, "rm", "-f", "files/accessibility-probe.json")
        press("Run screen checks")
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            time.sleep(.25)
            try:
                result = read_probe("accessibility-probe.json")
            except (subprocess.CalledProcessError, json.JSONDecodeError):
                continue
            if not result["running"]:
                report["runs"].append(result)
                save()
                failures = [c["case"] for c in result["checks"] if not c["passed"]]
                if len(result["checks"]) != 16 or failures:
                    raise RuntimeError(f"Run {index+1} incomplete/failed: {failures}; {len(result['checks'])} cases recorded")
                print(f"Run {index+1}: 16/16 physical fixture checks passed", flush=True)
                break
        else:
            raise RuntimeError("Fixture did not complete; no passing outcome recorded.")

    if args.screen_off:
        adb("shell", "run-as", args.package, "rm", "-f", "files/accessibility-lock-probe.json")
        press("Check screen-off guard")
        adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
        for _ in range(30):
            time.sleep(.25)
            try:
                locked = read_probe("accessibility-lock-probe.json")
            except (subprocess.CalledProcessError, json.JSONDecodeError):
                continue
            report["screen_off_guard"] = locked
            save()
            expected = {"locked_or_screen_off", "service_connected", "tap_rejected", "label_tap_rejected", "typing_rejected", "scroll_rejected", "fixture_unchanged"}
            if set(locked) != expected or not all(locked.values()):
                raise RuntimeError("Screen-off guard could not be verified.")
            print("Screen-off guard: gestures and typing rejected; fixture unchanged", flush=True)
            break
        else:
            raise RuntimeError("No screen-off guard result arrived.")
    report["summary"] = {"physical_fixture_checks": sum(len(r["checks"]) for r in report["runs"]), "failed_checks": 0}
    apk = Path("android/app/build/side-by-side/outputs/apk/debug/app-debug.apk")
    if apk.exists():
        report["apk_sha256"] = hashlib.sha256(apk.read_bytes()).hexdigest()
    save()


if __name__ == "__main__":
    main()
