"""Fail a successful test command if it discovered no tests or skipped a required suite."""

import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def check_reports(directory: Path, required: list[str]) -> None:
    passed = []
    for report in directory.rglob("*.xml"):
        for case in ET.parse(report).iter("testcase"):
            if any(case.find(tag) is not None for tag in ("skipped", "failure", "error")):
                continue
            passed.append(f"{case.get('classname', '')}.{case.get('name', '')}")

    if not passed:
        raise SystemExit(f"No passing tests found in {directory.name}")
    for name in required:
        if not any(name in test for test in passed):
            raise SystemExit(f"No passing test found for {name}")
    print(f"{directory.name}: {len(passed)} passing tests")


if __name__ == "__main__":
    check_reports(Path(sys.argv[1]), sys.argv[2:])
