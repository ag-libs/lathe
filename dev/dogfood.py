#!/usr/bin/env python3
"""Dogfooding report: how Lathe's MCP tools did in your own Claude Code sessions.

    python3 -I dev/dogfood.py [--since 2026-12-14] [--cwd lathe] [--include-bench] [--shadow]
                              [--transcripts DIR] [--out report.md]

Reads the transcripts Claude Code keeps under ~/.claude/projects (both sides of every tool call,
which Lathe's own log cannot see) and reports, in Markdown:

- adoption: per session that offered Lathe's tools, the Lathe calls beside code searches, builds
  and sed renames;
- value signals, what Lathe did that grep and the build would not have, or not as fast: errors
  verify_change found before any build, clean answers the next build confirmed, the time run_test
  and verify_change took beside the session's median build, outlines that spared a whole-file
  read, rename_symbol's edits;
- missed fits, where a Lathe tool fit but the agent did not use it: spotless:apply (format_file),
  a Maven run of one test class (run_test), a sed rename (rename_symbol);
- incidents to read by hand, each with the session and time to find it in the transcript:
  a Lathe error; a code search for the name a Lathe answer was just about (an incomplete answer,
  or one the agent did not trust); a diagnostics answer with errors that the next build, with no
  edit between, does not have (a false error); a clean verify_change that the next build
  contradicts (a missed error); a Spotless check, in a shell command's output, that names a file
  format_file passed earlier (a missed format, unless the file was edited since);
- with --shadow, each find_references count beside `git grep -w` on today's tree: where grep
  finds far more, the name is ambiguous and Lathe earned its call (approximate: the tree moved).

The signals are counts for a person to read, not a verdict: a session never ran without Lathe, so
the time a build would have taken is the session's own median build, an estimate.

Sessions under the benchmark's worktrees (~/work/eff, ~/work/bench) and /tmp are left out unless
--include-bench. --transcripts reads another folder instead, such as the benchmark's saved
stream-json transcripts (~/work/eff/results), and keeps every session. The report quotes your sessions' paths and answers: keep it out of the repo.
"""
import argparse
import collections
import datetime
import re
import statistics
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
# Searches that recurse by themselves; grep does with -r, -R, --recursive or --include.
RECURSIVE_TOOLS = {"rg", "ag", "git"}
GREP_TOOLS = {"grep", "egrep", "rg", "ugrep", "ag", "git"}
BUILD_TOOLS = {"mvn", "mvnd", "mvnw", "mvnw.cmd", "gradle", "gradlew", "gradlew.bat"}
# A lifecycle phase or a Gradle task that compiles; a plugin goal such as spotless:apply is not one.
BUILD_GOALS = {"compile", "test-compile", "process-classes", "process-test-classes", "verify", "install",
               "package", "test", "build", "check", "classes", "testClasses", "compileJava"}
SEGMENT = re.compile(r"&&|\|\||[;|\n]")
# Words that run the command after them: VAR=value, env, time, nice, timeout 600, bash -c "...".
PREFIX_WORDS = {"env", "time", "nice", "command", "exec", "sudo"}
SHELLS = {"bash", "sh", "zsh"}
SED_JAVA = re.compile(r"\b(sed|perl)\s+(-[a-zA-Z]*i|-i)\b.*\.java\b|\.java\b.*\b(sed|perl)\s+(-[a-zA-Z]*i|-i)\b")
# A rename replaces one identifier with another: s/\bfoo\b/bar/g, s/Foo/Bar/. The expression starts
# a quoted sed argument or follows a ';' in one, so a path such as a/b/c/ is no match.
SED_RENAME = re.compile(
    r"(['\";]|-e\s)\s*s([/|#])(\\b|\\<)?[A-Za-z_$][\w$]{2,}(\\b|\\>)?\2[A-Za-z_$][\w$]{2,}\2")
SPOTLESS_APPLY = {"spotless:apply", "spotlessApply"}
# Spotless's check lists each file it would change, one indented path per line, the same in Maven and
# Gradle.
# Output written into a file: > or >> before a path, not 2>&1.
REDIRECT = re.compile(r"(?<![\d&])>>?\s*[^\s&|;]+\.java\b")
FORMAT_VIOLATIONS = "format violations"
VIOLATIONS_END = "to fix these violations"
VIOLATING_PROJECT = re.compile(r"on project ([\w.-]+): The following files had format violations")
VIOLATING_FILE = re.compile(r"^(?:\[\w+\])?\s+(?:- )?(\S+\.java)\s*$", re.MULTILINE)
# A heredoc (<<EOF, <<'EOF', <<-"EOF" ... EOF): the rest of its opening line, its body, and the
# line before it, whose first word says whether a shell runs the body or a program reads it as data.
HEREDOC = re.compile(r"^([^\n]*?)<<-?\s*(['\"]?)(\w+)\2([^\n]*)\n(.*?)^\s*\3\s*$", re.MULTILINE | re.DOTALL)
# A path: a word with a slash, outside quotes. A pattern such as '\bFoo\b' has none and is kept.
PATH_TOKEN = re.compile(r"[^\s'\"]*/[^\s'\"]*")
BUILD_OK = re.compile(r"BUILD SUCCESS")
COMPILE_FAILED = re.compile(r"COMPILATION ERROR|Compilation failed|\.java:\[?\d+[,:\]]\d*\]?:? error:?")
DIAG_ERRORS = re.compile(r"^(\d+) error\(s\)", re.MULTILINE)
REF_COUNT = re.compile(r"^(\d+) reference\(s\)", re.MULTILINE)
RENAME_EDITS = re.compile(r"(\d+) edit\(s\) across (\d+) file\(s\)")
NO_ERRORS = "No errors"
IDENTIFIER = re.compile(r"^[A-Za-z_$][A-Za-z0-9_$]*$")


class Step:
    """One tool call and its answer."""

    def __init__(self, id, name, args, when):
        self.id = id
        self.name = name
        self.args = args if isinstance(args, dict) else {}
        self.when = when
        self.done = ""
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

    def is_code_search(self):
        """A search across the code, not a look for a line in one file."""
        if self.name == "Grep":
            return not str(self.args.get("path", "")).endswith(".java")

        return any(recursive_search(words) for words in command_words(self.command))

    def search_text(self):
        """What the search looked for: the pattern, or the command without its paths."""
        if self.name == "Grep":
            return str(self.args.get("pattern", ""))

        return PATH_TOKEN.sub(" ", self.command)

    def tool_runs(self):
        """The words of each part of the command that runs Maven or Gradle (cd, pipes and heredocs aside)."""
        return [words[1:] for words in command_words(self.command)
                if words and words[0].rsplit("/", 1)[-1] in BUILD_TOOLS]

    def is_build(self):
        return any(word.rsplit(":", 1)[-1] in BUILD_GOALS for run in self.tool_runs() for word in run)

    def runs_formatter(self):
        return any(word in SPOTLESS_APPLY for run in self.tool_runs() for word in run)

    def runs_named_tests(self):
        return self.is_build() and any(word.startswith("-Dtest=") for run in self.tool_runs() for word in run)

    def is_sed_edit(self):
        return bool(SED_JAVA.search(self.command))

    def is_sed_rename(self):
        return self.is_sed_edit() and bool(SED_RENAME.search(self.command))

    def is_edit(self):
        if self.lathe in EDITING_LATHE_TOOLS:
            return not self.error and "already formatted" not in self.text

        return self.name in EDIT_TOOLS or self.is_sed_edit()

    def seconds(self):
        """How long the call took, from the transcript's timestamps; None when one is missing or the
        call ran in the background, whose answer comes back at once."""
        if not self.when or not self.done or self.args.get("run_in_background"):
            return None

        return (timestamp(self.done) - timestamp(self.when)).total_seconds()

    def edits_file(self, file):
        """Whether this step may have changed file: an edit tool on it, a rename (which rewrites call
        sites in other files), a formatter run, or a sed edit or redirect that names it. A script that
        edits it without naming it is not seen."""
        if self.name in EDIT_TOOLS:
            return self.args.get("file_path") == file

        if self.lathe == "rename_symbol":
            return self.is_edit()

        if self.lathe in EDITING_LATHE_TOOLS:
            return self.args.get("file") == file and self.is_edit()

        if self.runs_formatter():
            return True

        named = Path(file).name in self.command
        return named and (self.is_sed_edit() or bool(REDIRECT.search(self.command)))

    def format_violations(self):
        """The files a Spotless check in this output would reformat, as it prints them."""
        if FORMAT_VIOLATIONS not in self.text:
            return []

        listing = self.text.split(FORMAT_VIOLATIONS, 1)[1].split(VIOLATIONS_END, 1)[0]
        return VIOLATING_FILE.findall(listing)

    def violating_project(self):
        """The Maven project whose check failed, as `on project X` names it; None from Gradle."""
        match = VIOLATING_PROJECT.search(self.text)
        return match.group(1) if match else None

    def build_outcome(self):
        if COMPILE_FAILED.search(self.text):
            return "compile-failed"

        return "ok" if BUILD_OK.search(self.text) else "unknown"

    def quote(self):
        return " ".join(self.text.split())[:QUOTE_CHARS]


def command_words(command):
    """The words of each command in a shell line, past the words that only run the one after them."""
    found = []
    command = HEREDOC.sub(without_data, command)
    for segment in SEGMENT.split(command.replace("\\\n", " ")):
        words = segment.replace('"', " ").replace("'", " ").split()
        while words:
            if "=" in words[0] and not words[0].startswith("-") or words[0] in PREFIX_WORDS:
                words = words[1:]
            elif words[0] == "timeout":
                words = words[2:]
            elif words[0] in SHELLS and words[1:2] == ["-c"]:
                words = words[2:]
            else:
                break
        found.append(words)
    return found


def without_data(heredoc):
    """A heredoc's lines as commands: its body only when a shell runs it."""
    before, rest, body = heredoc.group(1), heredoc.group(4), heredoc.group(5)
    reader = SEGMENT.split(before)[-1].split()
    shell = bool(reader) and reader[0].rsplit("/", 1)[-1] in SHELLS
    return "%s %s\n%s" % (before, rest, body if shell else "")


def recursive_search(words):
    if not words or words[0] not in GREP_TOOLS:
        return False

    if words[0] == "git":
        return words[1:2] == ["grep"]

    if words[0] in RECURSIVE_TOOLS:
        return True

    flags = [word for word in words[1:] if word.startswith("-")]
    return any(flag in ("--recursive", "--include") or flag.startswith("--include=")
               or (not flag.startswith("--") and ("r" in flag or "R" in flag)) for flag in flags)


def timestamp(text):
    return datetime.datetime.fromisoformat(text.replace("Z", "+00:00"))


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
                step = Step(block.get("id"), block.get("name", "?"), block.get("input"),
                            event.get("timestamp", ""))
                pending[block.get("id")] = step
                session.steps.append(step)
            elif block.get("type") == "tool_result" and block.get("tool_use_id") in pending:
                step = pending.pop(block.get("tool_use_id"))
                step.text = agent.result_text(block)
                step.error = bool(block.get("is_error"))
                step.done = event.get("timestamp", "")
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
    return without_repeats(sorted(found, key=lambda session: session.start))


def without_repeats(found):
    """A resumed or forked session's transcript repeats the calls of the one it came from, ids and
    all: each call counts once, in the session that made it first."""
    seen = set()
    kept = []
    for session in found:
        session.steps = [step for step in session.steps if step.id is None or step.id not in seen]
        seen.update(step.id for step in session.steps)
        if session.steps:
            kept.append(session)
    return kept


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


def format_missed(session):
    """A Spotless check that names a file format_file had passed earlier in the session: in a shell
    command's output, a build's or a grep of its log (a Read or a background task's output is not
    looked at). Maven names the project, matched as the file's folder; Gradle's path alone may match
    another module's file of the same path."""
    found = []
    steps = session.steps
    for index, step in enumerate(steps):
        for printed in step.format_violations() if step.name == "Bash" else []:
            project = step.violating_project()
            suffix = "/%s/%s" % (project, printed) if project else "/" + printed
            passed = [(at, earlier) for at, earlier in enumerate(steps[:index])
                      if earlier.lathe == "format_file" and not earlier.error
                      and str(earlier.args.get("file", "")).endswith(suffix)]
            if not passed:
                continue

            at, check = passed[-1]
            edited = any(later.edits_file(check.args["file"]) for later in steps[at + 1:index])
            found.append(("format-missed?", session, check, "%s; the check at %s %s" % (
                check.quote(), session.where(step), "after a possible edit of the file" if edited else "with no edit of it seen between"),
                step))
    return found


def incidents(session):
    found = format_missed(session)
    steps = session.steps
    for index, step in enumerate(steps):
        tool = step.lathe
        if tool is None:
            continue

        if step.error:
            found.append(("lathe-error", session, step, step.quote(), None))

        # After an error the agent had no answer to doubt: a search then is its way on.
        name = symbol_of(step) if tool in SYMBOL_TOOLS and not step.error else None
        if name:
            word = re.compile(r"\b%s\b" % re.escape(name))
            for later in steps[index + 1:index + 1 + REGREP_WINDOW]:
                if later.is_code_search() and word.search(later.search_text()):
                    found.append(("searched-after", session, step, "%s `%s` then: `%s`" % (
                        tool, name, later.search_text().strip()[:120]), later))
                    break

        if tool not in DIAGNOSTIC_TOOLS or step.error:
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
        "grep": sum(1 for step in session.steps if step.is_code_search()),
        "build": sum(1 for step in session.steps if step.is_build()),
        "sed": sum(1 for step in session.steps if step.is_sed_rename()),
        "verify": lathe["verify_change"],
    }


def next_edit_or_build(steps, index):
    """The first edit or build after steps[index], whichever comes first."""
    for step in steps[index + 1:]:
        if step.is_edit() or step.is_build():
            return step
    return None


def read_whole(step, file):
    return step.name == "Read" and step.args.get("file_path") == file and "offset" not in step.args


def values(session):
    """What Lathe did that grep and the build would not have, or not as fast: counts and examples."""
    found = collections.defaultdict(list)
    steps = session.steps
    for index, step in enumerate(steps):
        tool = step.lathe
        if tool == "verify_change" and not step.error:
            after = next_edit_or_build(steps, index)
            if DIAG_ERRORS.search(step.text) and after is not None and after.is_edit():
                found["caught"].append((session, step, step.quote()))

            build = next_build(steps, index)
            if step.text.startswith(NO_ERRORS) and build is not None and build.build_outcome() == "ok":
                found["confirmed"].append((session, step, ""))

        if tool == "outline" and not step.error:
            file = step.args.get("file")
            window = steps[index + 1:index + 1 + REGREP_WINDOW]
            kind = "outline-read" if any(read_whole(later, file) for later in window) else "outline-spared"
            found[kind].append((session, step, str(file)))

        match = RENAME_EDITS.search(step.text) if tool == "rename_symbol" and not step.error else None
        if match:
            found["renamed"].append((session, step, "%s edit(s) in %s file(s)" % match.groups()))
    return found


def missed(session):
    """Where a Lathe tool fit but the agent used something else."""
    found = collections.defaultdict(list)
    for step in session.steps:
        if step.runs_formatter():
            found["format_file"].append((session, step, step.command[:120]))

        if step.runs_named_tests():
            found["run_test"].append((session, step, step.command[:120]))

        if step.is_sed_rename():
            found["rename_symbol"].append((session, step, step.command[:120]))
    return found


def timings(sessions_with_lathe):
    """Seconds per call of the fast checks, and of the builds in the same sessions."""
    found = collections.defaultdict(list)
    for session in sessions_with_lathe:
        for step in session.steps:
            seconds = step.seconds()
            if seconds is None:
                continue

            if step.lathe in ("run_test", "verify_change"):
                found[step.lathe].append(seconds)

            if step.is_build():
                found["build"].append(seconds)
    return found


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
        "| Sessions with Lathe | Used it | Lathe calls | Code searches | Builds | sed renames |",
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

    lines += value_lines(with_lathe, args)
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


EXAMPLES = 5


def examples(entries):
    return ["  - %s %s%s" % (session.where(step), step.lathe or step.name, " — %s" % detail if detail else "")
            for session, step, detail in entries[:EXAMPLES]]


def seconds_text(values_s):
    if not values_s:
        return "none"

    return "%d, median %.1f s, total %.0f s" % (len(values_s), statistics.median(values_s), sum(values_s))


def value_lines(with_lathe, args):
    found = collections.defaultdict(list)
    fits = collections.defaultdict(list)
    for session in with_lathe:
        for kind, entries in values(session).items():
            found[kind] += entries

        for tool, entries in missed(session).items():
            fits[tool] += entries
    times = timings(with_lathe)
    lines = ["## Value signals", ""]
    labels = [
        ("caught", "verify_change found errors, fixed before any build"),
        ("confirmed", "a clean verify_change the next build confirmed"),
        ("outline-spared", "an outline not followed by a whole-file read"),
        ("outline-read", "an outline followed by a whole-file read anyway"),
        ("renamed", "a rename_symbol that edited the code"),
    ]
    for kind, label in labels:
        lines.append("- %s: %d" % (label, len(found[kind])))
        lines += examples(found[kind])
    lines += [
        "",
        "| Calls | Count, median, total |",
        "| --- | --- |",
        "| run_test | %s |" % seconds_text(times["run_test"]),
        "| verify_change | %s |" % seconds_text(times["verify_change"]),
        "| builds (mvn, gradle) | %s |" % seconds_text(times["build"]),
        "",
    ]
    checks = len(times["run_test"]) + len(times["verify_change"])
    if checks and times["build"]:
        saved = checks * statistics.median(times["build"]) - sum(times["run_test"] + times["verify_change"])
        lines += ["Had each run_test and verify_change been a build of the median length, they would have "
                  "taken about %.0f s more (an estimate)." % saved, ""]

    if args.shadow:
        rows = shadow_rows(with_lathe)
        narrower = sum(1 for _, _, lathe, grep in rows if grep is not None and lathe < grep)
        lines += ["find_references narrower than `git grep -w`: %d of %d." % (narrower, len(rows)), ""]

    lines += ["## Missed fits", ""]
    for tool, label in (("format_file", "spotless:apply"), ("run_test", "a Maven run of named tests"),
                        ("rename_symbol", "a sed rename")):
        lines.append("- %s where %s fits: %d" % (label, tool, len(fits[tool])))
        lines += examples(fits[tool])
    lines.append("")
    return lines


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
