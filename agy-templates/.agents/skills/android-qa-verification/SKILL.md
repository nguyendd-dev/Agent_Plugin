---
name: android-qa-verification
description: >-
  Black-box Gradle & ADB verification skill for test-agent. Runs unit tests,
  assembleDebug, and filtered live adb emulator/device crash checks while
  stripping 95% of noisy Gradle task logs to save 50,000+ context tokens.
---

# Android QA Verification (Black-Box Gradle & ADB Runner)

Use the bundled black-box runner script to execute Gradle unit tests, APK assembly, and filtered `adb` live device checks with zero log bloat:

```bash
# Run both unit tests, assemble debug APK, and optional live adb check:
python .agents/skills/android-qa-verification/scripts/run_android_checks.py

# Or run a specific unit test class only (Single-Screen Mode):
python .agents/skills/android-qa-verification/scripts/run_android_checks.py --test-filter "*BatteryViewModelsTest*"
```

The script automatically:
1. Detects product flavors (`devDebug` vs `debug`) and runs `./gradlew` with `--console=plain`.
2. Strips noisy `> Task :... UP-TO-DATE` lines and prints only the build result + up to 35 lines of compiler/test errors (`File.kt:line`).
3. Checks `adb devices` and, if an emulator/device is online and `--activity <pkg>/<Activity>` is provided, clears logcat, launches the Activity, and checks `AndroidRuntime:E` crashes.
