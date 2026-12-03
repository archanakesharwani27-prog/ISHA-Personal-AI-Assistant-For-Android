"""Run the battery benchmark through ISHA's regular text composer on a connected phone."""
import argparse
from collections import Counter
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
    parser.add_argument("--label", required=True)
    parser.add_argument("--package", default="com.isha.assistant")
    parser.add_argument("--volume-down", action="store_true")
    args = parser.parse_args()

    def adb(*words):
        return subprocess.check_output([args.adb, "-s", args.serial, *words], timeout=35).decode("utf8")

    def screen():
        path = "/data/local/tmp/isha-bench-window.xml"
        for attempt in range(2):
            report = adb("shell", "uiautomator", "dump", path)
            if "dumped to" in report.lower():
                return list(ET.fromstring(adb("exec-out", "cat", path)).iter("node"))
            if attempt == 0:
                time.sleep(1)
        raise SystemExit("Android UI capture did not settle. No benchmark outcome was recorded.")

    def press(node):
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
        adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))

    def matches(nodes, key, value):
        return [n for n in nodes if n.get("package") == args.package and n.get(key) == value]

    def media_step():
        output = adb("shell", "dumpsys", "audio")
        block = output.split("- STREAM_MUSIC:", 1)[1].split("Devices:", 1)[0]
        return int(re.search(r"streamVolume:\s*(\d+)", block)[1])

    previous_volume = media_step() if args.volume_down else None
    if previous_volume == 0:
        raise SystemExit("Media volume is already at minimum.")
    nodes = screen()
    editors = matches(nodes, "class", "android.widget.EditText")
    if len(editors) != 1 or editors[0].get("text", "").strip() not in ("", "Message ISHA", "Message ISHA..."):
        raise SystemExit("Open an empty ISHA composer. The benchmark preserves existing drafts.")
    new_chat = matches(nodes, "content-desc", "New Chat")
    if len(new_chat) == 1:
        press(new_chat[0])
        nodes = screen()
    before = Counter(n.get("text", "") for n in nodes)
    prompt = "media volume kam karo" if args.volume_down else "battery kitni hai"
    press(matches(nodes, "class", "android.widget.EditText")[0])
    adb("shell", "input", "text", prompt.replace(" ", "%s"))
    nodes = screen()
    buttons = matches(nodes, "content-desc", "Send")
    if len(buttons) != 1:
        raise SystemExit("Send button unavailable.")
    press(buttons[0])
    if args.volume_down:
        for _ in range(12):
            time.sleep(0.25)
            current = media_step()
            if current != previous_volume:
                break
        passed = current == previous_volume - 1
        if passed:
            adb("shell", "input", "keyevent", "KEYCODE_VOLUME_UP")
        print(json.dumps(dict(case="relative-media-volume", mode="text", build=args.label,
                              before=previous_volume, after=current, restored=media_step(),
                              result="pass" if passed else "fail")))
        raise SystemExit(0 if passed else 1)
    level = int(re.search(r"(?m)^\s*level:\s*(\d+)", adb("shell", "dumpsys", "battery"))[1])
    passed = False
    for _ in range(4):
        delta = Counter(n.get("text", "") for n in screen()) - before
        if any(re.search(rf"(?<!\d){level}\s*%", text) for text in delta):
            passed = True
            break
        time.sleep(0.5)
    print(json.dumps(dict(case="battery", mode="text", category="system", build=args.label,
                          model=adb("shell", "getprop", "ro.product.model").strip(),
                          android=adb("shell", "getprop", "ro.build.version.release").strip(),
                          expected_percent=level, evidence=f"Compared new chat response to dumpsys battery {level}%", result="pass" if passed else "fail")))
    raise SystemExit(0 if passed else 1)


if __name__ == "__main__":
    main()
