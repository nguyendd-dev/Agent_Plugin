#!/usr/bin/env python3
"""
Black-box Android project fingerprinter for Agent Squad Monitor.
Scans Gradle files, AndroidManifest.xml, Base classes, and git status in <0.3s
and prints a compact <30-line summary to save 10,000+ input tokens on Turn #1.
"""

import json
import os
import re
import subprocess
import sys
from pathlib import Path


def read_text_safe(path: Path) -> str:
    try:
        if path.is_file():
            return path.read_text(encoding="utf-8", errors="ignore")
    except OSError:
        pass
    return ""


def main() -> int:
    root = Path.cwd()
    app_gradle = read_text_safe(root / "app" / "build.gradle.kts") or read_text_safe(root / "app" / "build.gradle")
    root_gradle = read_text_safe(root / "build.gradle.kts") or read_text_safe(root / "build.gradle")
    settings_gradle = read_text_safe(root / "settings.gradle.kts") or read_text_safe(root / "settings.gradle")
    toml = read_text_safe(root / "gradle" / "libs.versions.toml")
    manifest = read_text_safe(root / "app" / "src" / "main" / "AndroidManifest.xml")

    combined_build = "\n".join([app_gradle, root_gradle, toml])

    # 1. Modules
    modules = re.findall(r'include\s*\(?["\'](:[^"\']+)["\']', settings_gradle)
    if not modules:
        modules = [":app"] if (root / "app").is_dir() else []

    # 2. Namespace / ApplicationId
    ns_match = re.search(r'(?:namespace|applicationId)\s*=?\s*["\']([^"\']+)["\']', app_gradle)
    namespace = ns_match.group(1) if ns_match else "unknown"

    # 3. Product Flavors & Recommended Gradle Tasks
    flavors = []
    flavor_block = re.search(r'productFlavors\s*\{(.*?)\n\s*\}', app_gradle, re.DOTALL)
    if flavor_block:
        for candidate in re.findall(r'\b([a-zA-Z][a-zA-Z0-9_]*)\s*(?:\{|\()', flavor_block.group(1)):
            if candidate not in {"create", "register", "dimension", "dimensionList", "all"}:
                flavors.append(candidate)
    first_flavor_cap = flavors[0].capitalize() if flavors else ""
    assemble_task = f"assemble{first_flavor_cap}Debug" if first_flavor_cap else "assembleDebug"
    test_task = f"test{first_flavor_cap}DebugUnitTest" if first_flavor_cap else "testDebugUnitTest"

    # 4. Tech Stack Detection
    stack = []
    if "compose" in combined_build.lower() and ("buildfeatures" in combined_build.lower() or "activity-compose" in combined_build.lower()):
        stack.append("Jetpack Compose")
    if re.search(r'dataBinding\s*=?\s*true', app_gradle, re.IGNORECASE):
        stack.append("DataBinding")
    if re.search(r'viewBinding\s*=?\s*true', app_gradle, re.IGNORECASE):
        stack.append("ViewBinding")
    if "hilt" in combined_build.lower():
        stack.append("Hilt DI")
    elif "koin" in combined_build.lower():
        stack.append("Koin DI")
    if "room" in combined_build.lower():
        stack.append("Room")
    if "retrofit" in combined_build.lower():
        stack.append("Retrofit")

    # 5. Locate Base Classes & Key Entry Files
    key_files = {}
    target_names = {
        "BaseActivity.kt",
        "BaseFragment.kt",
        "BaseViewModel.kt",
        "Routes.kt",
        "MainActivity.kt",
        "GlobalApp.kt",
    }
    src_root = root / "app" / "src" / "main"
    if src_root.is_dir():
        for dirpath, _, filenames in os.walk(src_root):
            for fn in filenames:
                if fn in target_names and fn not in key_files:
                    rel = Path(dirpath, fn).relative_to(root).as_posix()
                    key_files[fn] = rel

    # 6. Manifest Components
    activities = re.findall(r'<activity[^>]*android:name=["\']([^"\']+)["\']', manifest)
    receivers = re.findall(r'<receiver[^>]*android:name=["\']([^"\']+)["\']', manifest)
    services = re.findall(r'<service[^>]*android:name=["\']([^"\']+)["\']', manifest)

    # 7. Git Status & Merge Conflicts
    git_lines = []
    conflicts = []
    try:
        proc = subprocess.run(
            ["git", "status", "--short"],
            cwd=str(root),
            capture_output=True,
            text=True,
            timeout=3,
        )
        if proc.returncode == 0:
            for line in proc.stdout.splitlines():
                if line.strip():
                    git_lines.append(line)
                    if line.startswith(("UU ", "AA ", "DD ", "AU ", "UA ")):
                        conflicts.append(line[3:].strip())
    except Exception:
        pass

    summary = {
        "namespace": namespace,
        "modules": modules,
        "flavors": flavors,
        "recommendedGradleTasks": {"assemble": assemble_task, "unitTest": test_task},
        "stack": stack,
        "keyFiles": key_files,
        "manifest": {
            "activities": activities[:15],
            "receivers": receivers[:10],
            "services": services[:10],
        },
        "git": {
            "changedFileCount": len(git_lines),
            "conflictFiles": conflicts[:20],
            "sampleChanges": git_lines[:15],
        },
    }
    output_json = json.dumps(summary, indent=2, ensure_ascii=False)
    try:
        cache_path = root / ".agents" / ".project-fingerprint.json"
        cache_path.parent.mkdir(parents=True, exist_ok=True)
        cache_path.write_text(output_json, encoding="utf-8")
    except OSError:
        pass
    print(output_json)
    return 0


if __name__ == "__main__":
    sys.exit(main())
