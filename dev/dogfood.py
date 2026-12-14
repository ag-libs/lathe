#!/usr/bin/env python3
"""Dogfooding report: how Lathe's MCP tools did in your own Claude Code sessions.

    python3 -I dev/dogfood.py [--since 2026-12-14] [--cwd lathe] [--include-bench] [--shadow]
                              [--transcripts DIR] [--out report.md]

Reads the transcripts Claude Code keeps under ~/.claude/projects (both sides of every tool call,
which Lathe's own log cannot see) and reports, in Markdown:

- adoption: per session that had a .lathe/, the Lathe calls beside grep, builds and sed renames,
  the moments where a Lathe tool would have fit;
- incidents to read by hand, each with the session and time to find it in the transcript:
  a Lathe error; a grep for the name a Lathe answer was just about (an incomplete answer, or one
  the agent did not trust); a diagnostics answer with errors that the next build, with no edit
  between, does not have (a false error); a clean verify_change that the next build contradicts
  (a missed error);
- with --shadow, each find_references count beside `git grep -w` on today's tree: where grep
  finds far more, the name is ambiguous and Lathe earned its call (approximate: the tree moved).

Sessions under the benchmark's worktrees (~/work/eff, ~/work/bench) and /tmp are left out unless
--include-bench. --transcripts reads another folder instead, such as the benchmark's saved
stream-json transcripts (~/work/eff/results), and keeps every session. The report quotes your sessions' paths and answers: keep it out of the repo.
"""
import argparse
import collections
import datetime
import re
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / "bench"))
import agent  # noqa: E402

PROJECTS = Path.home() / ".claude" / "projects"
LATHE = agent.LATHE_PREFIX
BENCH_CWD = re.compile(r"/work/(eff|bench)/|^/tmp/")
EDIT_TOOLS = {"Edit", "Write", "MultiEdit", "NotebookEdit"}
EDITING_LATHE_TOOLS = {"rename_symbol", "fix_imports", "format_file"}
# Lathe answers about one named symbol: a grep for that name soon after is worth a look.
SYMBOL_TOOLS = {"find_references", "find_implementations", "call_hierarchy", "rename_symbol",
                "describe_symbol", "get_definition", "search_symbols"}
DIAGNOSTIC_TOOLS = {"verify_change", "get_diagnostics"}
REGREP_WINDOW = 6
QUOTE_CHARS = 300

# A search of the code starts a command; `... | grep x` only filters another command's output.
GREP_CMD = re.compile(r"(^|[;&(\n])\s*(grep|egrep|rg|ugrep|ag|git\s+grep)\s")
BUILD_CMD = re.compile(r"(^|[\s;&(/])(mvn|mvnd|mvnw|gradle|gradlew)(\s|$)")
BUILD_GOAL = re.compile(r"\b(compile|test-compile|verify|install|package|test|build|check)\b")
SED_JAVA = re.compile(r"\b(sed|perl)\s+(-[a-zA-Z]*i|-i)\b.*\.java\b|\.java\b.*\b(sed|perl)\s+(-[a-zA-Z]*i|-i)\b")
BUILD_OK = re.compile(r"BUILD SUCCESS")
COMPILE_FAILED = re.compile(r"COMPILATION ERROR|Compilation failed|\.java:\[?\d+[,:\]]\d*\]?:? error:?")
DIAG_ERRORS = re.compile(r"^(\d+) error\(s\)", re.MULTILINE)
REF_COUNT = re.compile(r"^(\d+) reference\(s\)", re.MULTILINE)
IDENTIFIER = re.compile(r"^[A-Za-z_$][A-Za-z0-9_$]*$")


class Step:
    """One tool call and its answer."""

    def __init__(self, name, args, when):
        self.name = name
        self.args = args if isinstance(args, dict) else {}
        self.when = when
        self.text = ""
        self.error = False

    @property
    def lathe(self):
        return self.name[len(LATHE):] if self.name.startswith(LATHE) else None

    @property
    def command(self):
        return str(self.args.get("command", "")) if self.name == "Bash" else ""

    def is_search(self):
        return self.name == "Grep" or bool(GREP_CMD.search(self.command))

    def search_text(self):
        return str(self.args.get("pattern", "")) if self.name == "Grep" else self.command

    def is_build(self):
        return bool(BUILD_CMD.search(self.command) and BUILD_GOAL.search(self.command))

    def is_sed_rename(self):
        return bool(SED_JAVA.search(self.command))

    def is_edit(self):
        return self.name in EDIT_TOOLS or self.lathe in EDITING_LATHE_TOOLS or self.is_sed_rename()

    def build_outcome(self):
        if COMPILE_FAILED.search(self.text):
            return "compile-failed"

        return "ok" if BUILD_OK.search(self.text) else "unknown"

    def quote(self):
        return " ".join(self.text.split())[:QUOTE_CHARS]


class Session:
    def __init__(self, path, root):
        self.path = path
        subagent = path.parent.name == "subagents"
        self.parent = path.parent.parent.name[:8] if subagent else None
        if subagent:
            self.id = "%s/%s" % (self.parent, path.stem[6:12])
        elif root == PROJECTS:
            self.id = path.stem[:8]
        else:
            self.id = path.relative_to(root).as_posix()
        self.offered = False
        self.cwd = ""
        self.start = ""
        self.steps = []

    def has_lathe(self):
        return self.offered or any(step.lathe for step in self.steps)

    def where(self, step):
        return "`%s` %s" % (self.id, step.when[:19].replace("T", " "))


def offers_lathe(event):
    """Whether the event lists Lathe's tools among the session's tools (interactive or headless)."""
    attachment = event.get("attachment") if isinstance(event.get("attachment"), dict) else {}
    names = attachment.get("addedNames") or event.get("tools") or []
    return any(isinstance(name, str) and name.startswith(LATHE) for name in names)


def load(path, root):
    session = Session(path, root)
    pending = {}
    for event in agent.read_events(path):
        session.offered = session.offered or offers_lathe(event)
        if event.get("type") not in ("user", "assistant"):
            continue

        session.cwd = session.cwd or event.get("cwd", "")
        session.start = session.start or event.get("timestamp", "")
        message = event.get("message") if isinstance(event.get("message"), dict) else {}
        content = message.get("content") if isinstance(message.get("content"), list) else []
        for block in content:
            if block.get("type") == "tool_use":
                step = Step(block.get("name", "?"), block.get("input"), event.get("timestamp", ""))
                pending[block.get("id")] = step
                session.steps.append(step)
            elif block.get("type") == "tool_result" and block.get("tool_use_id") in pending:
                step = pending.pop(block.get("tool_use_id"))
                step.text = agent.result_text(block)
                step.error = bool(block.get("is_error"))
    return session


def sessions(args):
    since = datetime.datetime.fromisoformat(args.since).timestamp() if args.since else 0
    root = Path(args.transcripts).expanduser().resolve() if args.transcripts else PROJECTS
    found = []
    for path in sorted(root.rglob("*.jsonl")):
        if path.stat().st_mtime < since:
            continue

        session = load(path, root)
        if not session.steps:
            continue

        if not (args.include_bench or args.transcripts) and BENCH_CWD.search(session.cwd):
            continue

        if args.cwd and args.cwd not in session.cwd:
            continue

        found.append(session)
    offered = {session.id for session in found if session.offered}
    for session in found:
        session.offered = session.offered or session.parent in offered
    return sorted(found, key=lambda session: session.start)


def symbol_of(step):
    name = str(step.args.get("symbol") or step.args.get("query") or "")
    name = name.rsplit(".", 1)[-1].split("(", 1)[0]
    return name if IDENTIFIER.match(name) else None


def next_build(steps, index):
    """The first build after steps[index], unless an edit comes first."""
    for step in steps[index + 1:]:
        if step.is_edit():
            return None

        if step.is_build():
            return step
    return None


def incidents(session):
    found = []
    steps = session.steps
    for index, step in enumerate(steps):
        tool = step.lathe
        if tool is None:
            continue

        if step.error:
            found.append(("lathe-error", session, step, step.quote(), None))

        name = symbol_of(step) if tool in SYMBOL_TOOLS else None
        if name:
            word = re.compile(r"\b%s\b" % re.escape(name))
            for later in steps[index + 1:index + 1 + REGREP_WINDOW]:
                if later.is_search() and word.search(later.search_text()):
                    found.append(("re-grep", session, step, "%s `%s` then: `%s`" % (
                        tool, name, later.search_text()[:120]), later))
                    break

        if tool not in DIAGNOSTIC_TOOLS:
            continue

        build = next_build(steps, index)
        if build is None:
            continue

        has_errors = bool(DIAG_ERRORS.search(step.text))
        outcome = build.build_outcome()
        if has_errors and outcome == "ok":
            found.append(("false-error?", session, step, step.quote(), build))

        if tool == "verify_change" and not has_errors and outcome == "compile-failed":
            found.append(("missed-error?", session, step, build.quote(), build))
    return found


def adoption(session):
    lathe = collections.Counter(step.lathe for step in session.steps if step.lathe)
    return {
        "lathe": sum(lathe.values()),
        "tools": lathe,
        "grep": sum(1 for step in session.steps if step.is_search()),
        "build": sum(1 for step in session.steps if step.is_build()),
        "sed": sum(1 for step in session.steps if step.is_sed_rename()),
        "verify": lathe["verify_change"],
    }


def grep_count(cwd, name):
    result = subprocess.run(["git", "-C", cwd, "grep", "-w", "-I", "-c", "-e", name, "--", "*.java"],
                            capture_output=True, text=True, encoding="utf-8", errors="replace")
    if result.returncode not in (0, 1):
        return None

    return sum(int(line.rsplit(":", 1)[1]) for line in result.stdout.splitlines() if ":" in line)


def shadow_rows(found):
    rows = []
    for session in found:
        for step in session.steps:
            match = REF_COUNT.search(step.text) if step.lathe == "find_references" else None
            name = symbol_of(step) if match else None
            if name is None or not Path(session.cwd).is_dir():
                continue

            grep = grep_count(session.cwd, name)
            rows.append((session.where(step), name, int(match.group(1)), grep))
    return rows


def report(found, args):
    lines = ["# Lathe dogfooding report", ""]
    scope = "since %s" % args.since if args.since else "all time"
    with_lathe = [s for s in found if s.has_lathe()]
    lines.append("%d sessions (%s), %d with Lathe's tools offered (subagents count as sessions)."
                 % (len(found), scope, len(with_lathe)))
    lines += ["", "## Adoption", ""]
    totals = collections.Counter()
    tools = collections.Counter()
    errors = collections.Counter()
    for session in with_lathe:
        counts = adoption(session)
        tools.update(counts.pop("tools"))
        totals.update(counts)
        totals["used"] += 1 if counts["lathe"] else 0
        totals["builds-unverified"] += 1 if counts["build"] and not counts["verify"] else 0
        totals["sed-sessions"] += 1 if counts["sed"] else 0
        errors.update(step.lathe for step in session.steps if step.lathe and step.error)
    lines += [
        "| Sessions with Lathe | Used it | Lathe calls | Greps | Builds | sed renames |",
        "| --- | --- | --- | --- | --- | --- |",
        "| %d | %d | %d | %d | %d | %d |" % (len(with_lathe), totals["used"], totals["lathe"],
                                           totals["grep"], totals["build"], totals["sed"]),
        "",
        "Sessions that built without calling verify_change: %d. Sessions that renamed with sed: %d."
        % (totals["builds-unverified"], totals["sed-sessions"]),
        "",
    ]
    if tools:
        lines += ["| Tool | Calls | Errors |", "| --- | --- | --- |"]
        lines += ["| %s | %d | %d |" % (tool, count, errors[tool]) for tool, count in tools.most_common()]
        lines.append("")

    lines += ["## Incidents to read", ""]
    all_incidents = [incident for session in with_lathe for incident in incidents(session)]
    if not all_incidents:
        lines += ["None.", ""]

    for kind, session, step, detail, _ in all_incidents:
        lines.append("- **%s** %s %s — %s" % (kind, session.where(step), step.lathe, detail))
    lines.append("")
    if args.shadow:
        lines += ["## find_references beside grep (today's tree)", "",
                  "| Where | Name | Lathe | `git grep -w` |", "| --- | --- | --- | --- |"]
        for where, name, lathe, grep in shadow_rows(with_lathe):
            lines.append("| %s | `%s` | %d | %s |" % (where, name, lathe, "?" if grep is None else grep))
        lines.append("")

    lines += ["## Sessions", "", "| Session | Started | Directory | Lathe | Greps | Builds |",
              "| --- | --- | --- | --- | --- | --- |"]
    for session in with_lathe:
        counts = adoption(session)
        lines.append("| `%s` | %s | %s | %d | %d | %d |" % (session.id, session.start[:10], session.cwd,
                                                         counts["lathe"], counts["grep"], counts["build"]))
    lines.append("")
    if not args.transcripts:
        lines.append("A session id is the start of its transcript's file name under %s." % PROJECTS)
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    parser.add_argument("--since", help="only sessions from this day on (YYYY-MM-DD)")
    parser.add_argument("--cwd", help="only sessions whose directory contains this text")
    parser.add_argument("--transcripts", help="read the *.jsonl transcripts under this folder instead")
    parser.add_argument("--include-bench", action="store_true", help="keep benchmark and /tmp sessions")
    parser.add_argument("--shadow", action="store_true", help="compare find_references with git grep")
    parser.add_argument("--out", help="write the report here instead of stdout")
    args = parser.parse_args()
    text = report(sessions(args), args)
    if args.out:
        Path(args.out).write_text(text, encoding="utf-8")
        return

    sys.stdout.write(text)


if __name__ == "__main__":
    main()
