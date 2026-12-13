"""Decide after each run whether the campaign stops for a bug, waits out a limit, or goes on.

Verdicts:
  stop-lathe    a Lathe bug to fix: no server, a failed call, a SEVERE log line or stack trace, an answer
                about the wrong checkout, the wrong server, or a wrong result after the agent used Lathe
  stop-harness  the measurement itself is broken: no transcript, a timeout, a forbidden tool present
  retry         a usage or rate limit: wait and run the same cell again
  ok            a result, whatever it is (a grep run that misses sites is data, not a bug)
"""

import re
from pathlib import Path

RATE_LIMIT = re.compile(r"rate.?limit|usage limit|limit reached|overloaded|\b429\b|\b529\b|quota|try again later",
                        re.IGNORECASE)
# A refusal (a position not on a name, a file outside the workspace) is an isError answer too, logged at
# FINE: the agent's mistake, counted, not a stop. A failure is logged SEVERE, or never reaches the server.
PROTOCOL_FAILURE = re.compile(r"MCP error|connection closed|not connected|server .*(crashed|exited|disconnected)|"
                              r"see the server log|\n\s+at [\w.$]+\([\w$]+\.java:\d+\)", re.IGNORECASE)
# Known Lathe defects, to be fixed after the campaign: noted per run (status, report), not a stop.
# Answers that read as success but are wrong: run_test that found no test in a class the
# agent named (in a fresh worktree the captured launch points at test classes no build has written).
FALSE_SUCCESS = [
    ("run_test ran no test", re.compile(r"^No test ran\b", re.MULTILINE)),
]
LOG_STACK = re.compile(r"^\s+at [\w.$]+\(")


def classify(arm: str, summary: dict, outcome: dict, score: dict, server_log, expected_version: str,
             main_checkout: Path, worktree: Path) -> dict:
    """Returns {verdict, reasons: [str], evidence: [str], server: {version, git}}."""
    reasons, evidence, notes = [], [], []
    server = {}

    if not summary["has_result"]:
        text = "%s %s" % (outcome.get("stderr_tail", ""), summary.get("result_text", ""))
        if RATE_LIMIT.search(text):
            return verdict("retry", ["usage or rate limit"], [text[-500:]])
        if outcome.get("timed_out"):
            return verdict("stop-harness", ["agent timed out after %ss" % outcome.get("wall_s")], [])
        return verdict("stop-harness", ["no result event in the transcript (exit %s)" % outcome.get("exit")],
                       [outcome.get("stderr_tail", "")[-1500:]])

    if summary.get("result_is_error") and RATE_LIMIT.search(summary.get("result_text", "")):
        return verdict("retry", ["usage or rate limit"], [summary["result_text"][:500]])

    if "LSP" in summary["init_tools"]:
        reasons.append("an LSP tool was offered to the agent: a code-intelligence plugin is active")
    extra_servers = [s.get("name") for s in summary["init_mcp_servers"] if s.get("name") != "lathe"]
    if extra_servers:
        reasons.append("MCP servers other than lathe were present: %s" % extra_servers)
    if arm == "baseline" and any(s.get("name") == "lathe" for s in summary["init_mcp_servers"]):
        reasons.append("the baseline arm had the lathe MCP server")
    if arm == "baseline" and summary["lathe_calls"]:
        reasons.append("the baseline arm called Lathe tools")
    if reasons:
        return verdict("stop-harness", reasons, [])

    if arm != "lathe":
        return verdict("ok", [], [])

    if server_log is None:
        return verdict("stop-lathe", ["no Lathe server log for this session: the server did not start"],
                       [str(summary["init_mcp_servers"])])
    log_text = Path(server_log).read_text(encoding="utf-8", errors="replace")
    m = re.search(r"\[startup\] version=(\S+) git=(\S+)", log_text)
    if m:
        server = {"version": m.group(1), "git": m.group(2)}
    if not m or (expected_version and m.group(1) != expected_version):
        reasons.append("server version %s, expected %s" % (m.group(1) if m else "unknown", expected_version))
    severe = [line for line in log_text.splitlines() if " SEVERE " in line]
    stack = [line for line in log_text.splitlines() if LOG_STACK.match(line)]
    if severe or stack:
        reasons.append("server log: %d SEVERE line(s), %d stack frame(s)" % (len(severe), len(stack)))
        evidence += (severe or stack)[:5]

    main = str(main_checkout).rstrip("/") + "/"
    for r in summary["lathe_results"]:
        if r["is_error"] and PROTOCOL_FAILURE.search(r["text"][:3000]):
            reasons.append("%s failed" % r["tool"])
            evidence.append("%s: %s" % (r["tool"], r["text"][:800]))
        for label, pattern in FALSE_SUCCESS:
            if pattern.search(r["text"]):
                notes.append("%s: %s" % (r["tool"], label))
        # Every answer ends with its checkout: one naming the main checkout, in a run working in a
        # worktree, came from the wrong engine.
        if main in r["text"]:
            reasons.append("%s answered about the main checkout, not the run's worktree" % r["tool"])
            evidence.append("%s: %s" % (r["tool"], _around(r["text"], main)))

    # A real PR replayed (no javac gold sites, only its own hidden tests): failing them is the
    # agent's work as often as Lathe's, so the run is noted and its transcript reviewed, not stopped.
    if summary["lathe_calls"] and not score.get("correct", True) and score.get("n_gold", 1) == 0:
        notes.append("hidden tests failed after %d Lathe call(s): review the transcript" % summary["lathe_calls"])
    elif summary["lathe_calls"] and not score.get("correct", True):
        reasons.append("wrong result after %d Lathe call(s): %d missed, %d wrong%s"
                       % (summary["lathe_calls"], score.get("n_missed", 0), score.get("n_wrong", 0),
                          "" if score.get("compiles", True) else ", does not compile"))
        evidence += ["missed: %s" % score.get("missed", [])[:8], "wrong: %s" % score.get("wrong", [])[:8]]

    if reasons:
        return verdict("stop-lathe", _dedupe(reasons), evidence, server, notes)
    return verdict("ok", [], [], server, _dedupe(notes))


def verdict(kind: str, reasons: list, evidence: list, server: dict = None, notes: list = None) -> dict:
    return {"verdict": kind, "reasons": reasons, "evidence": [e for e in evidence if e], "server": server or {},
            "notes": notes or []}


def _around(text: str, needle: str, width: int = 300) -> str:
    i = text.find(needle)
    return text[max(0, i - width // 2): i + width]


def _dedupe(items: list) -> list:
    return list(dict.fromkeys(items))
