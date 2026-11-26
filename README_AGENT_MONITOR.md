 # Agent Squad Monitor — Android Studio / IntelliJ Platform Plugin

**Agent Squad Monitor** is an **Android Studio** and **IntelliJ Platform** plugin that provides a live visual dashboard and orchestration panel for multi-agent Android development powered by **Google Antigravity CLI (`agy`)**.

---

## 1. Key Features

1. **Local HTTP Event Server (`127.0.0.1:18923`)**:
   - Automatically starts per project window when the IDE opens (built on the standard JDK `com.sun.net.httpserver.HttpServer`).
   - Automatically falls back to a free port when multiple Android Studio project windows are open simultaneously and writes the active port to `<project>/.agents/plugin-port`.
   - Configurable HTTP port, `agy` executable path, and extra CLI flags (e.g. `--dangerously-skip-permissions`) under **Settings / Preferences → Tools → Agent Squad Monitor**.
2. **Automatic `.agents/` Workspace Initialization (`WorkspaceAgentInitializer`)**:
   - Clicking **Setup `.agents/`** or **Start `agy`** automatically extracts bundled templates (`agents/manager.md`, `agents/dev-ui.md`, `agents/dev-function.md`, `agents/test-agent.md`, `hooks.json`, `notify_plugin.py`) into `<project>/.agents/`.
   - **Non-destructive**: Never overwrites `.md` or `hooks.json` files already customized in the project; always syncs `.agents/plugin-port` and adds `.agents/plugin-port` to `.gitignore`.
3. **Flexible Launch Modes (Full Feature vs. Targeted Screen / Activity)**:
   - **PRD File**: Browse and attach a PRD specification (`.md`, `.pdf`, `.txt`).
   - **Target Screen / Class / Activity**: Browse or type a specific Activity, Fragment, Composable Screen, or Kotlin/XML file when you want to modify or fix a single screen instead of running a full-project flow.
   - **Figma URL & Figma Node ID**: Separate inputs for the Figma design file URL and a specific **Figma Node ID** (e.g. `124:582` or `124-582`) for targeted UI work.
   - **Custom Prompt (Optional)**: Add custom instructions to steer the squad; if left empty, `Manager` proceeds automatically from the PRD, Target Screen, and Figma inputs.
4. **Live Squad Dashboard & Editor Navigation**:
   - Real-time color-coded status cards: **Blue (`RUNNING`)**, **Amber (`WAITING_APPROVAL`)**, **Green (`DONE`)**, **Red (`ERROR`)**, **Gray (`IDLE`)**.
   - Click any agent card to inspect its **Timeline Log** and **Modified Files** list (click any file path to open it directly in the IDE Editor).

---

## 2. Running & Building the Plugin

### Run in a Sandbox IDE
```bash
# macOS / Linux / Git Bash:
./gradlew runIde

# Windows PowerShell / CMD:
.\gradlew.bat runIde
```

### Build Distributable `.zip` for Android Studio
```bash
./gradlew buildPlugin
```
Install `build/distributions/*.zip` via **Android Studio → Settings → Plugins → ⚙️ → Install Plugin from Disk...**.

> **Tip for Headless Permissions (`agy`):** When running `agy` non-interactively from the plugin, open **Settings → Tools → Agent Squad Monitor** and set **Additional agy Flags** to `--dangerously-skip-permissions` (or configure `permissions.allow` in `~/.gemini/antigravity-cli/settings.json`) so Figma MCP, file edits, and Gradle test runs are not auto-denied in headless mode.

---

## 3. Quick `curl` Smoke Test

With the IDE open and listening on default port `18923`:

### Health Check
```bash
curl http://127.0.0.1:18923/health
```

### Simulate Live Agent Events

**Bash / macOS / Linux / Git Bash:**
```bash
# 1. Manager locking contracts (BLUE - RUNNING)
curl -X POST http://127.0.0.1:18923/events \
  -H "Content-Type: application/json" \
  -d '{
    "agentId": "manager",
    "agentName": "Manager",
    "role": "manager",
    "status": "RUNNING",
    "currentTask": "Reading PRD and locking AlarmUiState contract",
    "toolName": "write_file",
    "filePath": "src/main/resources/META-INF/plugin.xml",
    "message": "Created shared MVVM UiState contract"
  }'

# 2. Dev-UI awaiting design confirmation (AMBER - WAITING_APPROVAL)
curl -X POST http://127.0.0.1:18923/events \
  -H "Content-Type: application/json" \
  -d '{
    "agentId": "dev-ui",
    "agentName": "Dev UI",
    "role": "dev-ui",
    "status": "WAITING_APPROVAL",
    "currentTask": "Matching Figma node 124:582 tokens on AlarmRingActivity",
    "toolName": "ask_question",
    "filePath": "README_AGENT_MONITOR.md",
    "message": "Waiting for Dark Mode color confirmation"
  }'

# 3. Test-Agent completing Gradle unit tests (GREEN - DONE)
curl -X POST http://127.0.0.1:18923/events \
  -H "Content-Type: application/json" \
  -d '{
    "agentId": "test-agent",
    "agentName": "Test Agent",
    "role": "test",
    "status": "DONE",
    "currentTask": "Ran ./gradlew testDebugUnitTest (18/18 passed)",
    "toolName": "run_command",
    "filePath": "build.gradle.kts",
    "message": "All unit tests passed!"
  }'
```

**Windows PowerShell:**
```powershell
Invoke-RestMethod -Uri "http://127.0.0.1:18923/events" -Method Post -ContentType "application/json; charset=utf-8" -Body '{
  "agentId": "dev-ui",
  "agentName": "Dev UI",
  "role": "dev-ui",
  "status": "RUNNING",
  "currentTask": "Updating AlarmRingActivity UI from Figma node 124:582",
  "toolName": "edit_file",
  "filePath": "build.gradle.kts",
  "message": "Applied Compose layout updates"
}'
```

---

## 4. Copying `agy-templates/.agents/` to an Android Project

- **Automatic (Recommended):** Open your Android project in Android Studio, open **Agent Squad Monitor**, and click **Setup `.agents/`** (or **Start `agy`**).
- **Manual Copy:**
  ```powershell
  Copy-Item -Recurse -Force .\agy-templates\.agents C:\path\to\MyAndroidApp\.agents
  ```
