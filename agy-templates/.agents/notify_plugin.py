#!/usr/bin/env python3
"""
Antigravity Lifecycle Hook & CLI Bridge for the Agent Squad Monitor IDE Plugin.

Supports two execution modes:
1. Automatic Hook Mode (invoked by `agy` via `.agents/hooks.json`):
   Reads hook context JSON from stdin, maps lifecycle events (SessionStart,
   PreInvocation, PreToolUse, PostToolUse, Stop) to Agent Squad Monitor payloads,
   supports parallel sharded subagents (e.g., `Dev UI 1 (Home)`, `Dev UI 2 (Widget)`),
   posts them to `http://127.0.0.1:<port>/events`, and prints the required hook
   response JSON to stdout without ever blocking or failing the agent loop.
2. Direct CLI Mode (manual test or explicit agent milestone reporting):
   python .agents/notify_plugin.py --role dev-ui --status RUNNING --task "Coding LoginScreen"
"""

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

DEFAULT_PORT = 18923
VALID_ROLES = {"manager", "dev-ui", "dev-function", "test", "dev-n"}
APPROVAL_TOOLS = {"ask_question"}
# Match [ROLE:...] only at the beginning of a prompt or line (never inside an inline example sentence)
ROLE_TAG_REGEX = re.compile(r"^\s*\[role:([a-z0-9_-]+)(?::([^\]]+))?\]", re.IGNORECASE | re.MULTILINE)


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


def slugify_shard_id(role: str, custom_name: Optional[str]) -> str:
    if role == "manager":
        return "manager"
    base_name = format_agent_name(role, "").lower()
    cleaned_custom = (custom_name or "").strip()
    if not cleaned_custom or cleaned_custom.lower() == base_name:
        return role
    slug = re.sub(r"[^a-z0-9]+", "-", cleaned_custom.lower()).strip("-")
    return f"{role}--{slug}" if slug else role


def parse_identity_from_text(text: str) -> Optional[Tuple[str, Optional[str]]]:
    """
    Extract (role, optionalCustomShardName) from text.
    Supports explicit tags at the start of a line like `[ROLE:dev-ui:Dev UI 1 (Home & Info)]`.
    Checks Manager launch prompt signatures first so inline examples never mislabel Manager.
    """
    lower = text.lower()
    if (
        "you are the manager agent orchestrating" in lower
        or "resume the interrupted android squad" in lower
        or "manager agent — android squad coordinator" in lower
    ):
        return "manager", "Manager"

    match = ROLE_TAG_REGEX.search(text)
    if match:
        raw_role = match.group(1).strip()
        raw_custom = (match.group(2) or "").strip() or None
        return normalize_role(raw_role), raw_custom

    if "dev-ui subagent" in lower or "worktree-dev-ui" in lower:
        return "dev-ui", None
    if "dev-function subagent" in lower or "worktree-dev-function" in lower:
        return "dev-function", None
    if "test-agent subagent" in lower or "worktree-test" in lower:
        return "test", None
    return None


def load_session_store() -> Dict[str, Any]:
    cache_file = Path(__file__).resolve().parent / ".session-map.json"
    try:
        if cache_file.is_file():
            raw = json.loads(cache_file.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                return raw
    except (OSError, ValueError):
        pass
    return {}


def save_session_store(store: Dict[str, Any]) -> None:
    cache_file = Path(__file__).resolve().parent / ".session-map.json"
    try:
        cache_file.write_text(json.dumps(store, indent=2, ensure_ascii=False), encoding="utf-8")
    except OSError:
        pass


def register_pending_subagent_dispatch(agent_id: str, agent_name: str, role: str) -> None:
    store = load_session_store()
    pending: List[Dict[str, str]] = store.get("_pending", [])
    if not isinstance(pending, list):
        pending = []
    pending.append({"agentId": agent_id, "agentName": agent_name, "role": role})
    store["_pending"] = pending[-12:]
    save_session_store(store)


def infer_identity_from_hook(payload: Dict[str, Any]) -> Tuple[str, str, str]:
    """Infer (agentId, agentName, role) from Antigravity hook stdin metadata."""
    conv_id = str(payload.get("conversationId") or "").strip()
    short_id = conv_id[:8] if conv_id else "local"

    env_role = os.environ.get("AGENT_ROLE", "").strip()
    env_id = os.environ.get("AGENT_ID", "").strip()
    env_name = os.environ.get("AGENT_NAME", "").strip()
    if env_role and env_id:
        role = normalize_role(env_role)
        return env_id, env_name or format_agent_name(role, short_id), role

    last_input = str(payload.get("lastUserInput") or "")
    cwd_text = str(payload.get("cwd") or "")

    detected = parse_identity_from_text(last_input + "\n" + cwd_text)

    if not detected:
        transcript_path = payload.get("transcriptPath")
        if transcript_path and os.path.isfile(str(transcript_path)):
            try:
                with open(str(transcript_path), "r", encoding="utf-8", errors="ignore") as f:
                    head_lines = "".join(f.readline() for _ in range(12))
                    detected = parse_identity_from_text(head_lines)
            except OSError:
                pass

    return resolve_or_assign_session_identity(conv_id, short_id, detected)


def resolve_or_assign_session_identity(
    conv_id: str,
    short_id: str,
    detected: Optional[Tuple[str, Optional[str]]],
) -> Tuple[str, str, str]:
    store = load_session_store()
    sessions: Dict[str, Any] = store.get("sessions", {})
    if not isinstance(sessions, dict):
        sessions = {}

    if detected:
        role, custom_name = detected
        agent_name = custom_name or format_agent_name(role, short_id)
        agent_id = slugify_shard_id(role, custom_name)
        if conv_id:
            sessions[conv_id] = {"agentId": agent_id, "agentName": agent_name, "role": role}
            store["sessions"] = sessions
            save_session_store(store)
        return agent_id, agent_name, role

    if conv_id and conv_id in sessions:
        entry = sessions[conv_id]
        if isinstance(entry, dict):
            return (
                str(entry.get("agentId") or f"dev-{short_id}"),
                str(entry.get("agentName") or f"Dev Worker ({short_id})"),
                str(entry.get("role") or "dev-n"),
            )

    # First root session without pending dispatches is Manager
    has_manager = any(
        isinstance(v, dict) and v.get("role") == "manager"
        for v in sessions.values()
    )
    if not has_manager:
        entry = {"agentId": "manager", "agentName": "Manager", "role": "manager"}
        if conv_id:
            sessions[conv_id] = entry
            store["sessions"] = sessions
            save_session_store(store)
        return "manager", "Manager", "manager"

    # Otherwise check if Manager just queued a pending subagent dispatch
    pending = store.get("_pending", [])
    if isinstance(pending, list) and pending:
        claimed = pending.pop(0)
        store["_pending"] = pending
        if isinstance(claimed, dict):
            agent_id = str(claimed.get("agentId") or f"dev-{short_id}")
            agent_name = str(claimed.get("agentName") or f"Dev Worker ({short_id})")
            role = str(claimed.get("role") or "dev-n")
            if conv_id:
                sessions[conv_id] = {"agentId": agent_id, "agentName": agent_name, "role": role}
                store["sessions"] = sessions
            save_session_store(store)
            return agent_id, agent_name, role

    fallback_id = f"dev-{short_id}"
    fallback_name = f"Dev Worker ({short_id})"
    if conv_id:
        sessions[conv_id] = {"agentId": fallback_id, "agentName": fallback_name, "role": "dev-n"}
        store["sessions"] = sessions
        save_session_store(store)
    return fallback_id, fallback_name, "dev-n"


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

    if tool_name == "define_subagent":
        sub_name = args.get("Name") or "subagent"
        summary = f"Registering subagent: {sub_name}"
    elif tool_name == "invoke_subagent":
        sub_type = args.get("Role") or args.get("TypeName") or "subagent"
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


def extract_latest_thinking_snippet(transcript_path: Optional[str]) -> str:
    """Read the last 6KB of transcript.jsonl to extract the latest model thinking sentence."""
    if not transcript_path or not os.path.isfile(str(transcript_path)):
        return ""
    try:
        size = os.path.getsize(str(transcript_path))
        with open(str(transcript_path), "r", encoding="utf-8", errors="ignore") as f:
            if size > 6144:
                f.seek(size - 6144)
            tail = f.read()
        for line in reversed(tail.splitlines()):
            line = line.strip()
            if not line.startswith("{") or '"thinking"' not in line:
                continue
            try:
                obj = json.loads(line)
                thinking = str(obj.get("thinking") or "").strip()
                if thinking:
                    first_sentence = thinking.splitlines()[0].strip()
                    return (first_sentence[:115] + "...") if len(first_sentence) > 115 else first_sentence
            except ValueError:
                continue
    except OSError:
        pass
    return ""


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
        with urllib.request.urlopen(req, timeout=0.5) as resp:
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
        user_input = str(payload.get("lastUserInput") or "").strip().splitlines()[0] if payload.get("lastUserInput") else ""
        current_task = (user_input[:110] + "...") if len(user_input) > 110 else (user_input or "Session initialized")
        message = f"[{agent_name}] Session started"
        hook_stdout = {}

    elif event_name == "PreInvocation":
        status = "RUNNING"
        inv_num = payload.get("invocationNum")
        step_str = f" (turn #{inv_num})" if inv_num is not None else ""
        tool_name = "thinking"
        thought = extract_latest_thinking_snippet(payload.get("transcriptPath"))
        if thought:
            current_task = f"Thinking{step_str}: {thought}"
            message = f"[{agent_name}] Thinking{step_str}: {thought}"
        else:
            current_task = f"Reasoning & planning next actions{step_str}..."
            message = f"[{agent_name}] Thinking & generating response{step_str}..."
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
            raw_prompt = str(sub_args.get("Prompt") or "")
            raw_role_arg = str(sub_args.get("Role") or "").strip()
            raw_type_arg = str(sub_args.get("TypeName") or "").strip()

            parsed = parse_identity_from_text(raw_prompt)
            if parsed:
                sub_role, tag_custom_name = parsed
            else:
                sub_role = normalize_role(raw_type_arg or raw_role_arg or "dev-n")
                tag_custom_name = None

            custom_display_name = tag_custom_name or raw_role_arg or format_agent_name(sub_role, "")
            sub_id = slugify_shard_id(sub_role, custom_display_name)
            if sub_id == "dev-n":
                sub_id = f"dev-{now_ms % 10000}"

            clean_lines = [
                ln.strip()
                for ln in raw_prompt.splitlines()
                if ln.strip() and not ln.strip().lower().startswith("[role:")
            ]
            sub_prompt = (clean_lines[0][:120] if clean_lines else "Assigned task by Manager")

            register_pending_subagent_dispatch(sub_id, custom_display_name, sub_role)
            post_event(
                port,
                {
                    "agentId": sub_id,
                    "agentName": custom_display_name,
                    "role": sub_role,
                    "status": "RUNNING",
                    "currentTask": sub_prompt,
                    "toolName": "invoke_subagent",
                    "filePath": "",
                    "message": f"Dispatched by {agent_name}: {sub_prompt}",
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
        fully_idle = payload.get("fullyIdle", True)
        if reason == "ERROR" or err:
            status = "ERROR"
            current_task = "Stopped due to error"
            message = err or f"Terminated with status: {reason}"
        elif fully_idle is False:
            # The agent paused its current turn while background subagents/tasks are still running
            status = "RUNNING"
            tool_name = "awaiting_subagents"
            current_task = "Waiting for parallel subagents to finish..."
            message = f"[{agent_name}] Waiting for active subagents to report back..."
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
            "conversationId": str(payload.get("conversationId") or "").strip(),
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
    agent_id = args.agent_id or slugify_shard_id(role, args.name)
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
