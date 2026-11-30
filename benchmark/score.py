"""Summarize one physical device run against the fixed local command benchmark."""
import csv
import json
import sys
from collections import defaultdict
from pathlib import Path


def report(path):
    with Path(__file__).with_name("cases.txt").open(encoding="utf-8-sig") as f:
        cases = {row["id"]: row for row in csv.DictReader(f, delimiter="|")}
    seen = {}
    for line in Path(path).read_text(encoding="utf-8-sig").splitlines():
        if not line.strip():
            continue
        row = json.loads(line)
        key = row["case"], row["mode"]
        if (key in seen or key[0] not in cases or key[1] not in ("voice", "text") or
                row["result"] not in ("pass", "fail") or not row.get("evidence", "").strip()):
            raise ValueError(f"Invalid, repeated or undocumented observation: {key}")
        seen[key] = row["result"]
    counts = defaultdict(lambda: [0, 0, 0])
    for case, spec in cases.items():
        for mode in ("text", "voice"):
            cell = counts[mode, spec["kind"], spec["category"]]
            result = seen.get((case, mode))
            cell[0 if result == "pass" else 1 if result == "fail" else 2] += 1
    print("input / outcome / category       passed  failed  untested")
    for key, (passed, failed, missing) in sorted(counts.items()):
        print(f"{' / '.join(key):34} {passed:3} {failed:7} {missing:9}")


if __name__ == "__main__":
    report(sys.argv[1])
