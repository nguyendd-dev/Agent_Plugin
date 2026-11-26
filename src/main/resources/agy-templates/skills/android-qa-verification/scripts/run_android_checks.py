#!/usr/bin/env python3
"""
Black-box Gradle & ADB Verification Runner for test-agent.
Executes unit tests + assembleDebug + optional live adb crash check and filters
out 95% of noisy Gradle output lines so test-agent never floods its context window.
"""

import argparse
import os
import re
import subprocess
import sys
from pathlib import Path


def detect_tasks(root: Path) -> tuple[str, str]:
    cache_file = root / ".agents" / ".project-fingerprint.json"
    if cache_file.is_file():
        try:
            import json
            cached = json.loads(cache_file.read_text(encoding="utf-8"))
            tasks = cached.get("recommendedGradleTasks") or {}
            u_task = str(tasks.get("unitTest") or "").strip()
            a_task = str(tasks.get("assemble") or "").strip()
            if u_task and a_task:
                return u_task, a_task
        except Exception:
            pass

    app_gradle = ""
    for candidate in (root / "app" / "build.gradle.kts", root / "app" / "build.gradle"):
        if candidate.is_file():
            app_gradle = candidate.read_text(encoding="utf-8", errors="ignore")
            break

    flavors = []
    flavor_block = re.search(r'productFlavors\s*\{(.*?)\n\s*\}', app_gradle, re.DOTALL)
    if flavor_block:
        for name in re.findall(r'\b([a-zA-Z][a-zA-Z0-9_]*)\s*(?:\{|\()', flavor_block.group(1)):
            if name not in {"create", "register", "dimension", "dimensionList", "all"}:
                flavors.append(name)

    cap = flavors[0].capitalize() if flavors else ""
    return (
        f"test{cap}DebugUnitTest" if cap else "testDebugUnitTest",
        f"assemble{cap}Debug" if cap else "assembleDebug",
    )


def filter_gradle_output(raw_output: str, max_error_lines: int = 35) -> list[str]:
    important = []
    for line in raw_output.splitlines():
        s = line.strip()
        if not s:
            continue
        if (
            s.startswith(("e: ", "FAILURE:", "* What went wrong:", "BUILD SUCCESSFUL", "BUILD FAILED"))
            or " FAILED" in s
            or "Exception" in s
            or "Error:" in s
            or re.search(r'\.(kt|java|xml):\d+:', s)
        ):
            important.append(line.rstrip())
    return important[:max_error_lines]


def check_adb_device(activity: str) -> str:
    try:
        proc = subprocess.run(["adb", "devices"], capture_output=True, text=True, timeout=4)
        lines = [
            ln.strip()
            for ln in proc.stdout.splitlines()[1:]
            if ln.strip() and "\tdevice" in ln
        ]
        if not lines:
            return "skipped (no online adb device)"
        if not activity:
            return f"device online ({lines[0].split()[0]}), pass --activity to launch"

        subprocess.run(["adb", "logcat", "-c"], capture_output=True, timeout=3)
        subprocess.run(["adb", "shell", "am", "start", "-W", "-n", activity], capture_output=True, timeout=8)
        crash = subprocess.run(
            ["adb", "logcat", "-d", "-v", "brief", "AndroidRuntime:E", "FATAL:S", "*:S"],
            capture_output=True,
            text=True,
            timeout=4,
        )
        crash_lines = [
            ln.strip()
            for ln in crash.stdout.splitlines()
            if ln.strip() and not ln.startswith("--------- beginning of")
        ]
        if crash_lines:
            return "CRASH DETECTED:\n" + "\n".join(crash_lines[:15])
        return f"OK (launched {activity} with 0 AndroidRuntime errors)"
    except Exception as exc:
        return f"skipped ({exc})"


def main() -> int:
    parser = argparse.ArgumentParser(description="Run filtered Android Gradle & ADB verification.")
    parser.add_argument("--test-filter", default="", help="Optional JUnit test filter (--tests)")
    parser.add_argument("--skip-assemble", action="store_true", help="Skip assembleDebug task")
    parser.add_argument("--activity", default="", help="Optional <pkg>/<Activity> for live adb launch check")
    args = parser.parse_args()

    root = Path.cwd()
    gradlew = str(root / ("gradlew.bat" if os.name == "nt" else "gradlew"))
    if not Path(gradlew).is_file():
        print("VERIFY (FAIL): gradlew not found in workspace root")
        return 1

    test_task, assemble_task = detect_tasks(root)
    cmd = [gradlew, test_task]
    if args.test_filter:
        cmd.extend(["--tests", args.test_filter])
    if not args.skip_assemble:
        cmd.append(assemble_task)
    cmd.append("--console=plain")

    proc = subprocess.run(cmd, cwd=str(root), capture_output=True, text=True)
    combined = (proc.stdout or "") + "\n" + (proc.stderr or "")
    highlights = filter_gradle_output(combined)
    adb_status = check_adb_device(args.activity)

    status = "PASS" if proc.returncode == 0 else "FAIL"
    print(f"VERIFY ({status}):")
    print(f"- command: {' '.join(cmd[1:])} (exit={proc.returncode})")
    print(f"- adb-live: {adb_status}")
    if highlights:
        print("- highlights:")
        for h in highlights:
            print(f"  {h}")
    return proc.returncode


if __name__ == "__main__":
    sys.exit(main())
