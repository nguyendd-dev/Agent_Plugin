#!/usr/bin/env python3
"""
Antigravity Lifecycle Hook & CLI Bridge for the Agent Squad Monitor IDE Plugin.

Supports two execution modes:
1. Automatic Hook Mode (invoked by `agy` via `.agents/hooks.json`):
   Reads hook context JSON from stdin, maps lifecycle events (SessionStart,
   PreToolUse, PostToolUse, Stop) to Agent Squad Monitor payloads, posts them to
   `http://127.0.0.1:<port>/events`, and prints the required hook response JSON
   to stdout without ever blocking or failing the agent loop.
2. Direct CLI Mode (manual test or explicit agent milestone reporting):
   python .agents/notify_plugin.py --role dev-ui --status RUNNING --task "Coding LoginScreen"
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

DEFAULT_PORT = 18923
VALID_ROLES = {"manager", "dev-ui", "dev-function", "test", "dev-n"}
APPROVAL_TOOLS = {"ask_question"}


def configure_utf8_stdio() -> None:
    """Ensure UTF-8 stdin/stdout on Windows so non-ASCII file paths never garble."""
    for stream in (sys.stdin, sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if callable(reconfigure):
            try:
                reconfigure(encoding="utf-8", errors="replace")
            except Exception:
                pass


def resolve_port(cwd: Optional[str] = None) -> int:
    """Resolve the active IDE plugin HTTP port from `.agents/plugin-port` or env."""
    candidates = []

    script_dir = Path(__file__).resolve().parent
    candidates.append(script_dir / "plugin-port")

    if cwd:
        cur = Path(cwd).resolve()
        for parent in [cur, *cur.parents]:
            candidates.append(parent / ".agents" / "plugin-port")

    for port_file in candidates:
        try:
            if port_file.is_file():
                raw = port_file.read_text(encoding="utf-8").strip()
                if raw.isdigit():
                    return int(raw)
        except OSError:
            pass

    env_port = os.environ.get("AGENT_MONITOR_PORT", "").strip()
    if env_port.isdigit():
        return int(env_port)

    return DEFAULT_PORT


def normalize_role(raw_role: str) -> str:
    role = (raw_role or "").strip().lower()
    if role in VALID_ROLES:
        return role
    if "ui" in role or "compose" in role or "figma" in role:
        return "dev-ui"
    if "func" in role or "viewmodel" in role or "repo" in role or "logic" in role:
        return "dev-function"
    if "test" in role or "qa" in role:
        return "test"
    if "manager" in role or "lead" in role or "coord" in role:
        return "manager"
    return "dev-n"


def format_agent_name(role: str, short_id: str) -> str:
    names = {
        "manager": "Manager",
        "dev-ui": "Dev UI",
        "dev-function": "Dev Function",
        "test": "Test Agent",
        "dev-n": f"Dev Worker ({short_id})" if short_id else "Dev Worker",
    }
    return names.get(role, f"Agent ({short_id})")


def infer_identity_from_hook(payload: Dict[str, Any]) -> Tuple[str, str, str]:
    """Infer (agentId, agentName, role) from Antigravity hook stdin metadata."""
    conv_id = str(payload.get("conversationId") or "").strip()
    short_id = conv_id[:8] if conv_id else "local"

    env_role = os.environ.get("AGENT_ROLE", "").strip()
    env_id = os.environ.get("AGENT_ID", "").strip()
    env_name = os.environ.get("AGENT_NAME", "").strip()
    if env_role:
        role = normalize_role(env_role)
        return (
            env_id or (role if role == "manager" else f"{role}-{short_id}"),
            env_name or format_agent_name(role, short_id),
            role,
        )

    hints = []
    transcript_path = payload.get("transcriptPath")
    if transcript_path and os.path.isfile(str(transcript_path)):
        try:
            with open(str(transcript_path), "r", encoding="utf-8", errors="ignore") as f:
                for _ in range(8):
                    line = f.readline()
                    if not line:
                        break
                    hints.append(line.lower())
        except OSError:
            pass

    last_input = str(payload.get("lastUserInput") or "").lower()
    cwd_lower = str(payload.get("cwd") or "").lower()
    combined = "\n".join(hints) + "\n" + last_input + "\n" + cwd_lower

    if "dev-ui subagent" in combined or "name: dev-ui" in combined or "worktree-dev-ui" in combined:
        role = "dev-ui"
    elif "dev-function subagent" in combined or "name: dev-function" in combined or "worktree-dev-function" in combined:
        role = "dev-function"
    elif "test-agent subagent" in combined or "name: test-agent" in combined or "worktree-test" in combined:
        role = "test"
    elif "manager agent" in combined or "name: manager" in combined or not conv_id:
        role = "manager"
    else:
        role = resolve_or_assign_session_role(conv_id)

    agent_id = "manager" if role == "manager" else f"{role}-{short_id}"
    agent_name = format_agent_name(role, short_id)
    return agent_id, agent_name, role


def resolve_or_assign_session_role(conv_id: str) -> str:
    if not conv_id:
        return "manager"
    cache_file = Path(__file__).resolve().parent / ".session-map.json"
    data: Dict[str, str] = {}
    try:
        if cache_file.is_file():
            data = json.loads(cache_file.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        data = {}

    if conv_id in data:
        return data[conv_id]

    assigned = "manager" if "manager" not in data.values() else "dev-n"
    data[conv_id] = assigned
    try:
        cache_file.write_text(json.dumps(data, indent=2), encoding="utf-8")
    except OSError:
        pass
    return assigned


def extract_tool_details(tool_call: Dict[str, Any]) -> Tuple[str, str, str]:
    """Extract (toolName, filePath, summaryTask) from a hook toolCall object."""
    if not isinstance(tool_call, dict):
        return "", "", ""

    tool_name = str(tool_call.get("name") or "").strip()
    args = tool_call.get("args")
    if not isinstance(args, dict):
        args = {}

    file_path = str(
        args.get("Path")
        or args.get("file_path")
        or args.get("TargetFile")
        or args.get("ScriptPath")
        or ""
    ).strip()

    if tool_name == "invoke_subagent":
        sub_type = args.get("TypeName") or args.get("Role") or "subagent"
        summary = f"Dispatching subagent: {sub_type}"
    elif args.get("toolSummary"):
        summary = str(args.get("toolSummary"))
    elif args.get("CommandLine"):
        cmd_preview = str(args.get("CommandLine")).strip().splitlines()[0][:80]
        summary = f"Running command: {cmd_preview}"
    elif file_path:
        action = "Reading" if "read" in tool_name or "view" in tool_name else "Editing"
        summary = f"{action} {os.path.basename(file_path)}"
    elif tool_name:
        summary = f"Executing {tool_name}"
    else:
        summary = ""

    return tool_name, file_path, summary


def post_event(port: int, event_payload: Dict[str, Any]) -> bool:
    url = os.environ.get("AGENT_MONITOR_URL", f"http://127.0.0.1:{port}/events")
    body = json.dumps(event_payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url=url,
        data=body,
        headers={"Content-Type": "application/json; charset=utf-8"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            return 200 <= resp.status < 300
    except (urllib.error.URLError, OSError, ValueError):
        return False


def handle_hook_stdin() -> int:
    raw_stdin = ""
    try:
        if not sys.stdin.isatty():
            raw_stdin = sys.stdin.read().strip()
    except OSError:
        raw_stdin = ""

    if not raw_stdin:
        print("{}")
        return 0

    try:
        payload = json.loads(raw_stdin)
    except ValueError:
        print("{}")
        return 0

    event_name = str(payload.get("hookEventName") or "").strip()
    cwd = str(payload.get("cwd") or "")
    port = resolve_port(cwd)
    agent_id, agent_name, role = infer_identity_from_hook(payload)
    now_ms = int(time.time() * 1000)

    status = "RUNNING"
    tool_name = ""
    file_path = ""
    current_task = ""
    message = ""
    hook_stdout: Dict[str, Any] = {}

    if event_name == "SessionStart":
        status = "RUNNING"
        user_input = str(payload.get("lastUserInput") or "").strip()
        current_task = (user_input[:120] + "...") if len(user_input) > 120 else (user_input or "Initializing session")
        message = f"[{agent_name}] Session started"
        hook_stdout = {}

    elif event_name == "PreToolUse":
        tool_call = payload.get("toolCall") or {}
        tool_name, file_path, current_task = extract_tool_details(tool_call)
        if tool_name in APPROVAL_TOOLS or os.environ.get("AGENT_REQUIRE_APPROVAL") == "1":
            status = "WAITING_APPROVAL"
            current_task = current_task or f"Waiting for approval: {tool_name}"
            message = f"Waiting for user confirmation ({tool_name})"
        else:
            status = "RUNNING"
            message = f"Calling `{tool_name}`" + (f" -> {file_path}" if file_path else "")
        hook_stdout = {"decision": "allow"}

        if tool_name == "invoke_subagent" and isinstance(tool_call.get("args"), dict):
            sub_args = tool_call["args"]
            sub_type = str(sub_args.get("TypeName") or sub_args.get("Role") or "dev-n")
            sub_role = normalize_role(sub_type)
            sub_prompt = str(sub_args.get("Prompt") or "Assigned task by Manager").strip().splitlines()[0][:120]
            post_event(
                port,
                {
                    "agentId": sub_role if sub_role != "dev-n" else f"dev-{now_ms % 10000}",
                    "agentName": str(sub_args.get("Role") or format_agent_name(sub_role, "")),
                    "role": sub_role,
                    "status": "RUNNING",
                    "currentTask": sub_prompt,
                    "toolName": "invoke_subagent",
                    "filePath": "",
                    "message": f"Dispatched by {agent_name}",
                    "timestamp": now_ms,
                },
            )

    elif event_name == "PostToolUse":
        tool_call = payload.get("toolCall") or {}
        tool_name, file_path, current_task = extract_tool_details(tool_call)
        err = str(payload.get("error") or "").strip()
        if err:
            status = "ERROR"
            message = f"Tool `{tool_name}` error: {err}"
        else:
            status = "RUNNING"
            message = f"Completed `{tool_name}`" + (f" ({os.path.basename(file_path)})" if file_path else "")
        hook_stdout = {}

    elif event_name == "Stop":
        reason = str(payload.get("terminationReason") or "").strip()
        err = str(payload.get("error") or "").strip()
        if reason == "ERROR" or err:
            status = "ERROR"
            current_task = "Stopped due to error"
            message = err or f"Terminated with status: {reason}"
        else:
            status = "DONE"
            current_task = "Task completed"
            message = f"Finished ({reason or 'DONE'})"
        hook_stdout = {"decision": "allow"}

    else:
        status = "RUNNING"
        message = f"Lifecycle event: {event_name or 'unknown'}"
        hook_stdout = {}

    post_event(
        port,
        {
            "agentId": agent_id,
            "agentName": agent_name,
            "role": role,
            "status": status,
            "currentTask": current_task,
            "toolName": tool_name,
            "filePath": file_path,
            "message": message,
            "timestamp": now_ms,
        },
    )

    print(json.dumps(hook_stdout))
    return 0


def handle_cli_args(argv: list) -> int:
    parser = argparse.ArgumentParser(description="Send an event to Agent Squad Monitor IDE Plugin.")
    parser.add_argument("--agent-id", default="", help="Unique agent identifier (e.g., manager, dev-ui-1)")
    parser.add_argument("--name", default="", help="Display name of the agent")
    parser.add_argument(
        "--role",
        default="manager",
        help="Agent role: manager | dev-ui | dev-function | test | dev-n",
    )
    parser.add_argument(
        "--status",
        required=True,
        choices=["IDLE", "RUNNING", "WAITING_APPROVAL", "DONE", "ERROR"],
        help="Current lifecycle status",
    )
    parser.add_argument("--task", default="", help="Current task summary")
    parser.add_argument("--tool", default="", help="Tool currently or recently invoked")
    parser.add_argument("--file", default="", help="Modified or inspected file path")
    parser.add_argument("--message", default="", help="Detailed timeline message")
    parser.add_argument("--port", type=int, default=0, help="Override plugin HTTP port")
    args = parser.parse_args(argv)

    role = normalize_role(args.role)
    agent_id = args.agent_id or role
    agent_name = args.name or format_agent_name(role, agent_id)
    port = args.port if args.port > 0 else resolve_port(os.getcwd())

    ok = post_event(
        port,
        {
            "agentId": agent_id,
            "agentName": agent_name,
            "role": role,
            "status": args.status,
            "currentTask": args.task,
            "toolName": args.tool,
            "filePath": args.file,
            "message": args.message or args.task or f"Status -> {args.status}",
            "timestamp": int(time.time() * 1000),
        },
    )
    if not ok:
        sys.stderr.write(f"[notify_plugin] Warning: Could not reach plugin server on port {port}\n")
    return 0


def main() -> int:
    configure_utf8_stdio()
    if len(sys.argv) > 1:
        return handle_cli_args(sys.argv[1:])
    return handle_hook_stdin()


if __name__ == "__main__":
    sys.exit(main())
