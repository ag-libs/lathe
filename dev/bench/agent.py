"""Run one headless Claude Code agent and read what it did.

Both arms run the same command; the Lathe arm adds only `--mcp-config` with the Lathe server and
`mcp__lathe` in the allowed tools. Nothing else differs: no priming, the same model, prompt, tools,
worktree shape and JDK.
"""

import json
import os
import re
import shutil
import signal
import subprocess
import time
import uuid
from pathlib import Path

import benchlib

BASE_TOOLS = ["Bash", "Edit", "Write", "Read", "Grep", "Glob"]
# Kept out of both arms: a code-intelligence plugin's LSP tool would give the grep arm semantic answers,
# and web or sub-agent tools add noise neither arm needs.
DENIED_TOOLS = ["LSP", "WebFetch", "WebSearch", "Agent", "Task"]
SEARCH_TOOLS = {"Read", "Grep", "Glob", "Bash"}
LATHE_PREFIX = "mcp__lathe__"
LOGS_DIR = Path.home() / ".cache" / "lathe" / "logs"
SESSION_TAG_LENGTH = 8


class Run:
    """One agent process: its command, transcript file, and session id (which also names Lathe's log)."""

    def __init__(self, worktree: Path, out_dir: Path, prompt: str, arm: str, model: str,
                 launcher: Path, env: dict, max_budget_usd: float):
        self.worktree = worktree
        self.out_dir = out_dir
        self.arm = arm
        self.session_id = str(uuid.uuid4())
        self.transcript = out_dir / "transcript.jsonl"
        self.stderr = out_dir / "agent-stderr.txt"
        self.mcp_config = out_dir / "mcp.json"
        self.env = env
        allowed = list(BASE_TOOLS)
        self.cmd = ["claude", "-p", prompt, "--output-format", "stream-json", "--verbose",
                    "--model", model, "--session-id", self.session_id, "--no-session-persistence",
                    "--permission-mode", "acceptEdits", "--strict-mcp-config",
                    "--max-budget-usd", str(max_budget_usd),
                    "--disallowedTools", *DENIED_TOOLS]
        if arm == "lathe":
            self.mcp_config.write_text(json.dumps({"mcpServers": {"lathe": {"command": str(launcher)}}}),
                                       encoding="utf-8")
            self.cmd += ["--mcp-config", str(self.mcp_config)]
            allowed.append("mcp__lathe")
        self.cmd += ["--allowedTools", *allowed]

    def execute(self, timeout_s: int) -> dict:
        """Run to completion; returns {exit, timed_out, wall_s}. The transcript is written as it streams."""
        self.out_dir.mkdir(parents=True, exist_ok=True)
        started = time.monotonic()
        with open(self.transcript, "w", encoding="utf-8") as out, open(self.stderr, "w", encoding="utf-8") as err:
            proc = subprocess.Popen(self.cmd, cwd=str(self.worktree), env=self.env, stdout=out, stderr=err,
                                    stdin=subprocess.DEVNULL, start_new_session=True)
            timed_out = False
            try:
                proc.wait(timeout=timeout_s)
            except subprocess.TimeoutExpired:
                timed_out = True
                os.killpg(proc.pid, signal.SIGTERM)
                try:
                    proc.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGKILL)
                    proc.wait()
        return {"exit": proc.returncode, "timed_out": timed_out, "wall_s": round(time.monotonic() - started, 1)}

    def server_log(self):
        """Lathe's log for this session: its file name carries the session id's first characters."""
        tag = re.sub(r"[^A-Za-z0-9]", "", self.session_id)[:SESSION_TAG_LENGTH]
        for path in sorted(LOGS_DIR.glob("mcp-*-claude-%s*.log" % tag)):
            head = path.read_text(encoding="utf-8", errors="replace")[:4000]
            if "session=%s" % self.session_id in head:
                return path
        return None

    def forget_project_memory(self):
        """Claude Code keys auto-memory by the session's directory; drop this run's so no repeat inherits it."""
        key = re.sub(r"[^A-Za-z0-9]", "-", str(self.worktree))
        project = Path.home() / ".claude" / "projects" / key
        if project.is_dir() and project.name == key:
            shutil.rmtree(project, ignore_errors=True)


def read_events(transcript: Path) -> list:
    events = []
    if not transcript.exists():
        return events
    for line in transcript.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            events.append(json.loads(line))
        except json.JSONDecodeError:
            pass
    return events


def result_text(block: dict) -> str:
    content = block.get("content")
    if isinstance(content, str):
        return content
    return "".join(part.get("text", "") for part in content or [] if isinstance(part, dict))


def summarize(events: list) -> dict:
    """Metrics and the raw material for the checks, from a stream-json transcript."""
    init, result = {}, {}
    calls, chars, errors = {}, {}, {}
    names = {}
    sequence = []  # tool names in call order
    lathe_results = []  # (tool, is_error, text) of every Lathe answer, for the checks
    for ev in events:
        if ev.get("type") == "system" and ev.get("subtype") == "init":
            init = ev
        if ev.get("type") == "result":
            result = ev
        message = ev.get("message") if isinstance(ev.get("message"), dict) else {}
        content = message.get("content") if isinstance(message.get("content"), list) else []
        for block in content:
            if block.get("type") == "tool_use":
                name = block.get("name", "?")
                names[block.get("id")] = name
                calls[name] = calls.get(name, 0) + 1
                sequence.append(name)
            elif block.get("type") == "tool_result":
                name = names.get(block.get("tool_use_id"), "?")
                text = result_text(block)
                chars[name] = chars.get(name, 0) + len(text)
                if block.get("is_error"):
                    errors[name] = errors.get(name, 0) + 1
                if name.startswith(LATHE_PREFIX):
                    lathe_results.append({"tool": name, "is_error": bool(block.get("is_error")), "text": text})
    first_lathe = next((i for i, n in enumerate(sequence) if n.startswith(LATHE_PREFIX)), None)
    usage = result.get("usage") or {}
    return {
        "model": init.get("model"),
        "claude_version": init.get("claude_code_version"),
        "init_tools": init.get("tools") or [],
        "init_mcp_servers": init.get("mcp_servers") or [],
        "init_plugins": init.get("plugins") or [],
        "result_subtype": result.get("subtype"),
        "result_is_error": result.get("is_error"),
        "result_text": (result.get("result") or "")[:2000],
        "has_result": bool(result),
        "cost_usd": result.get("total_cost_usd"),
        "turns": result.get("num_turns"),
        "duration_s": round((result.get("duration_ms") or 0) / 1000, 1),
        "input_tokens": usage.get("input_tokens", 0),
        "output_tokens": usage.get("output_tokens", 0),
        "cache_read_tokens": usage.get("cache_read_input_tokens", 0),
        "cache_write_tokens": usage.get("cache_creation_input_tokens", 0),
        "calls": calls,
        "result_chars": chars,
        "tool_errors": errors,
        "lathe_calls": sum(v for k, v in calls.items() if k.startswith(LATHE_PREFIX)),
        "search_calls": sum(calls.get(k, 0) for k in SEARCH_TOOLS),
        "search_calls_after_lathe": (sum(1 for n in sequence[first_lathe + 1:] if n in SEARCH_TOOLS)
                                     if first_lathe is not None else None),
        "tool_search_calls": calls.get("ToolSearch", 0),
        # isError answers: mostly refusals of a bad request (the agent's), a failure also logs SEVERE.
        "lathe_refusals": sum(1 for r in lathe_results if r["is_error"]),
        # Lathe answers that send the agent elsewhere: each costs it a detour, whatever the cause.
        "lathe_non_answers": non_answers(lathe_results),
        "lathe_results": lathe_results,
    }


NON_ANSWERS = [
    ("deferred", re.compile(r"^Verification deferred")),
    ("outside-build", re.compile(r"is outside the modules the last build compiled")),
    ("no-capture", re.compile(r"^Test run blocked: no captured test launch")),
]


def non_answers(lathe_results: list) -> dict:
    counts = {}
    for r in lathe_results:
        kind = next((k for k, p in NON_ANSWERS if p.search(r["text"])), "error" if r["is_error"] else None)
        if kind:
            counts[kind] = counts.get(kind, 0) + 1
    return counts


TOOL_LINE = re.compile(r"\[tool\] (\S+) .*?(\d+)ms (\S+)\s*$")


def tool_latencies(server_log: Path) -> list:
    """Each Lathe call's time as the server measured it, from its `[tool] name ... Xms outcome` lines."""
    found = []
    for line in server_log.read_text(encoding="utf-8", errors="replace").splitlines():
        m = TOOL_LINE.search(line)
        if m:
            found.append({"tool": m.group(1), "ms": int(m.group(2)), "outcome": m.group(3)})
    return found


def live(transcript: Path) -> dict:
    """What the status view shows for a run in progress: turns so far and the last tool called."""
    tools, last = 0, None
    for ev in read_events(transcript):
        message = ev.get("message") if isinstance(ev.get("message"), dict) else {}
        for block in message.get("content") or [] if isinstance(message.get("content"), list) else []:
            if block.get("type") == "tool_use":
                tools += 1
                last = block.get("name")
    return {"tool_calls": tools, "last_tool": last}
