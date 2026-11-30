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
    args = parser.parse_args()

    def adb(*words):
        return subprocess.check_output([args.adb, "-s", args.serial, *words], timeout=35).decode("utf8")

    def screen():
        adb("shell", "uiautomator", "dump", "/data/local/tmp/isha-bench-window.xml")
        return list(ET.fromstring(adb("exec-out", "cat", "/data/local/tmp/isha-bench-window.xml")).iter("node"))

    def press(node):
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
        adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))

    def matches(nodes, key, value):
        return [n for n in nodes if n.get("package") == "com.isha.assistant" and n.get(key) == value]

    nodes = screen()
    editors = matches(nodes, "class", "android.widget.EditText")
    if len(editors) != 1 or editors[0].get("text", "").strip() not in ("", "Message ISHA", "Message ISHA..."):
        raise SystemExit("Open an empty ISHA composer. The benchmark preserves existing drafts.")
    new_chat = matches(nodes, "content-desc", "New Chat")
    if len(new_chat) == 1:
        press(new_chat[0])
        nodes = screen()
    before = Counter(n.get("text", "") for n in nodes)
    prompt = "battery kitni hai"
    press(matches(nodes, "class", "android.widget.EditText")[0])
    adb("shell", "input", "text", prompt.replace(" ", "%s"))
    nodes = screen()
    buttons = matches(nodes, "content-desc", "Send")
    if len(buttons) != 1:
        raise SystemExit("Send button unavailable.")
    press(buttons[0])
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
