"""Exercise the installed ISHA Android chat sequentially and retain paired, restartable evidence."""
import argparse
import base64
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET

from context_dialogue import evaluate, next_message


SERVICE_ERROR = re.compile(
    r"^\s*⚠|\b(?:HTTP|status code|API error)\s*[:=]?\s*(?:401|403|429|5\d\d)\b|"
    r"quota exceeded|rate.limit exceeded|resource.exhausted|all (?:AI )?providers failed|"
    r"unable to resolve host|no (?:valid )?api key|invalid api key|"
    r"model.*(?:unavailable|not found).*try again|failed to connect to",
    re.I,
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default=shutil.which("adb") or "D:/android_01/platform-tools/adb.exe")
    parser.add_argument("--serial", default=None)
    parser.add_argument("--package", default="com.isha.assistant.test")
    parser.add_argument("--turns", type=int, default=1000)
    parser.add_argument("--timeout", type=int, default=180)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    if args.turns < 1 or not re.fullmatch(r"[\w.]+", args.package):
        parser.error("Invalid turn count or package name.")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    events = []
    if args.output.exists():
        with args.output.open(encoding="utf8") as stream:
            events = [json.loads(line) for line in stream if line.strip()]

    def record(kind, **fields):
        entry = dict(event=kind, timestamp=time.time(), **fields)
        with args.output.open("a", encoding="utf8") as stream:
            stream.write(json.dumps(entry, ensure_ascii=False) + "\n")
            stream.flush()
            os.fsync(stream.fileno())
        events.append(entry)

    def adb(*words, timeout=30, check=True):
        cmd = [args.adb] + (["-s", args.serial] if args.serial else []) + list(words)
        result = subprocess.run(cmd, capture_output=True, timeout=timeout)
        if check and result.returncode:
            raise RuntimeError(result.stderr.decode("utf8", "replace")[-400:] or "ADB command failed")
        return result.stdout.decode("utf8", "replace")

    def read_file(path):
        try:
            data = adb("exec-out", "run-as", args.package, "cat", path)
            value = json.loads(data)
            return value if isinstance(value, list) else []
        except (json.JSONDecodeError, RuntimeError):
            return []

    def sessions():
        listing = adb("shell", "run-as", args.package, "find", "files/isha_chats", "-type", "f")
        return {p.strip() for p in listing.splitlines() if re.fullmatch(
            r"files/isha_chats/user_[a-z0-9_]+/session_[a-fA-F0-9-]+\.json", p.strip())}

    def new_chat():
        adb("shell", "am", "start", "-W", "-n", f"{args.package}/com.aura.assistant.MainActivity")
        path = f"/data/local/tmp/isha-context-{os.getpid()}.xml"
        try:
            adb("shell", "uiautomator", "dump", path)
            nodes = ET.fromstring(adb("exec-out", "cat", path)).iter("node")
            nodes = [n for n in nodes if n.get("package") == args.package]
            editors = [n for n in nodes if n.get("class") == "android.widget.EditText"]
            if any(n.get("text", "").strip() not in ("", "Message ISHA...", "Message ISHA") for n in editors):
                raise RuntimeError("Current chat contains a draft; preserved it.")
            buttons = [n for n in nodes if n.get("content-desc") == "New Chat"]
            if len(buttons) != 1:
                raise RuntimeError("Could not locate the New Chat control.")
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", buttons[0].get("bounds", "")))
            adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))
            time.sleep(0.6)
        finally:
            adb("shell", "rm", "-f", path, check=False)

    if not events:
        baseline = sorted(sessions())
        new_chat()
        record("start", package=args.package, serial=adb("get-serialno").strip(), baseline=baseline)
    session = next((e["path"] for e in events if e["event"] == "session"), None)
    baseline = set(events[0]["baseline"])
    if events[0]["package"] != args.package or events[0]["serial"] != adb("get-serialno").strip():
        raise RuntimeError("Transcript belongs to another device/package.")

    def find_reply(pending):
        nonlocal session
        candidates = [session] if session else sorted(sessions() - baseline)
        for candidate in candidates:
            rows = read_file(candidate)
            after = pending.get("after")
            if after:
                pos = next((i for i, row in enumerate(rows) if row.get("id") == after), None)
                if pos is None:
                    continue
                rows = rows[pos + 1:]
            user = next((i for i,r in enumerate(rows) if r.get("role") == "USER" and r.get("text") == pending["prompt"]), None)
            if user is None:
                continue
            if session is None:
                session = candidate
                record("session", path=candidate)
            for row in rows[user+1:]:
                if row.get("role") == "USER":
                    raise RuntimeError("Another user turn appeared before the response.")
                if row.get("role") == "ASSISTANT" and not row.get("isStreaming") and row.get("text", "").strip():
                    return rows[user], row
        return None

    completed = [e for e in events if e["event"] == "turn"]
    finished = [e for e in events if e["event"] in ("turn", "service_error")]
    attempts = [e for e in events if e["event"] == "pending"]
    pending = attempts[-1] if len(attempts) > len(finished) else None
    errors = 0
    while len(completed) < args.turns:
        turn = len(completed) + 1
        if pending is None:
            previous = completed[-1]["reply"] if completed else ""
            prompt = next_message(turn, previous)
            if not isinstance(prompt, str) or not prompt.strip() or len(prompt) > 2500:
                raise RuntimeError("Generator returned an invalid test message.")
            after = finished[-1]["reply_id"] if finished else None
            if after and session:
                rows = read_file(session)
                if not rows or rows[-1].get("id") != after:
                    # Tool rows may follow an assistant message in the persisted array.
                    if not rows or next((r.get("id") for r in reversed(rows) if r.get("role") != "TOOL"), None) != after:
                        raise RuntimeError("Conversation changed outside the runner; stopped before sending.")
            record("pending", turn=turn, prompt=prompt, after=after)
            pending = events[-1]
            encoded = base64.b64encode(prompt.encode()).decode("ascii")
            adb("shell", "am", "broadcast", "-n", f"{args.package}/com.aura.assistant.IshaAdbReceiver",
                "-a", "com.aura.assistant.ADB_INJECT", "--es", "b64", encoded)
        started = time.monotonic()
        while True:
            pair = find_reply(pending)
            if pair:
                break
            if time.monotonic() - started >= args.timeout:
                raise RuntimeError(f"No finalized reply for turn {turn}; pending turn retained for resume.")
            time.sleep(0.45)
        user, answer = pair
        reply = answer["text"].strip()
        bad = bool(SERVICE_ERROR.search(reply))
        record("service_error" if bad else "turn", turn=turn, prompt=pending["prompt"], reply=reply,
               user_id=user["id"], reply_id=answer["id"], elapsed_s=round(time.monotonic()-started, 2),
               evaluation={} if bad else evaluate(turn, reply))
        finished.append(events[-1])
        pending = None
        if bad:
            errors += 1
            print(f"service failure {errors}; {len(completed)} valid turns", flush=True)
            if errors >= 3:
                raise RuntimeError("Three consecutive service failures. Check provider availability before resuming.")
            time.sleep(2 ** errors)
        else:
            completed.append(events[-1])
            errors = 0
            if turn <= 3 or turn % 10 == 0:
                print(f"{turn}/{args.turns} valid turns", flush=True)


if __name__ == "__main__":
    main()
