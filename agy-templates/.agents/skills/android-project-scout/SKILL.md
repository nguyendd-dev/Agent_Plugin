---
name: android-project-scout
description: >-
  Fast black-box Android workspace fingerprinting skill. Run scout_android.py on
  Turn #1 to inspect Gradle modules, product flavors, UI toolkit (Compose vs
  DataBinding/ViewBinding), DI framework (Hilt/Koin), Base classes,
  AndroidManifest components, and git status in a single 25-line output instead
  of reading multiple build and manifest files manually.
---

# Android Project Scout (Black-Box Workspace Fingerprint)

To save 10,000+ tokens on Turn #1, run the bundled black-box scout script instead of reading `build.gradle*`, `libs.versions.toml`, and `AndroidManifest.xml` manually:

```bash
python .agents/skills/android-project-scout/scripts/scout_android.py
```

The script outputs a compact JSON/Markdown summary containing:
- `modules`: Gradle modules (`:app`, `:common`, etc.)
- `flavors` & `gradleTasks`: Exact assemble/test task names (e.g. `assembleDevDebug`, `testDevDebugUnitTest` vs `assembleDebug`)
- `stack`: Compose, DataBinding, ViewBinding, Hilt, Koin, Room, Retrofit
- `baseClasses`: Exact relative paths to `BaseActivity`, `BaseFragment`, `BaseViewModel`, `Routes`, `MainActivity`
- `manifestComponents`: Declared Activities, Services, Receivers, and AppWidgetProviders
- `gitStatus`: Modified, untracked, and conflicted (`UU`) files
