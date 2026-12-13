"""Score one finished run in its worktree, never through Lathe: javac-derived gold sets and plain Maven.

A change task is correct when every gold site changed, nothing else changed in code, the build compiles,
and, where the task has hidden tests, they pass. A feature chain (check.steps) must also be delivered as
exactly that many commits on the base, each of which compiles on its own, with nothing left uncommitted.
A question task is correct when ANSWER.txt names exactly the gold answers.
"""

import re
import shlex
from pathlib import Path

import benchlib

# Lathe seeds .lathe/ into a worktree; not every repository ignores it.
PATHSPEC = ["--", ".", ":(exclude).lathe"]
COMMENT = re.compile(r"^\s*(//|/\*|\*|\*/)")


# The hidden tests of a small change run in a minute or two: past this, one has hung.
ORACLE_TIMEOUT_S = 900


def score(task: dict, repo: Path, worktree: Path, base_sha: str) -> dict:
    # Read before the intent-to-add below touches the index.
    steps = check_steps(task, repo, worktree, base_sha) if (task.get("check") or {}).get("steps") else None
    # New files count as changes too: mark them intent-to-add so the diff shows them.
    benchlib.git(worktree, "add", "-A", "-N", *PATHSPEC, check=False)
    diff = benchlib.git(worktree, "diff", base_sha, *PATHSPEC).stdout
    diff_u0 = benchlib.git(worktree, "diff", "-U0", base_sha, *PATHSPEC).stdout
    out = {"patch": diff}
    if task["kind"] == "question":
        out.update(score_answer(task, worktree, diff))
    else:
        out.update(score_change(task, repo, worktree, base_sha, diff, diff_u0))
    if steps is not None:
        out["steps"] = steps
        out["correct"] = bool(out.get("correct") and steps["ok"])
    return out


def check_steps(task: dict, repo: Path, worktree: Path, base_sha: str) -> dict:
    """Each commit on the base, built alone in a scratch worktree with the task's compile arguments."""
    check = task["check"]
    commits = benchlib.git(worktree, "rev-list", "--reverse", "%s..HEAD" % base_sha, check=False).stdout.split()
    left = benchlib.git(worktree, "status", "--porcelain", *PATHSPEC, check=False).stdout.splitlines()
    builds = []
    for i, sha in enumerate(commits, 1):
        scratch = worktree.parent / ("%s.step%d" % (worktree.name, i))
        benchlib.add_worktree(repo, scratch, sha)
        try:
            build = benchlib.run_maven(repo, scratch, shlex.split(check["compile"]))
        finally:
            benchlib.remove_worktree(repo, scratch)
        builds.append({"commit": sha[:10], "compiles": build.returncode == 0,
                       "subject": benchlib.git(worktree, "log", "-1", "--format=%s", sha, check=False).stdout.strip()})
    ok = len(commits) == check["steps"] and not left and all(b["compiles"] for b in builds)
    return {"expected": check["steps"], "commits": len(commits), "uncommitted": left[:20], "builds": builds, "ok": ok}


def score_change(task, repo, worktree, base_sha, diff, diff_u0) -> dict:
    # A real PR replayed has no gold sites: its hidden tests alone decide.
    gold = task.get("gold") or {}
    sites = {benchlib.parse_site(s) for s in gold.get("sites") or []}
    optional = {benchlib.parse_site(s) for s in gold.get("optional") or []}
    silent = {benchlib.parse_site(s) for s in gold.get("silent") or []}
    # Files where any edit is fine: a declaration the build wants moved (Error Prone's grouping).
    free = set(gold.get("free_files") or [])
    changed = benchlib.changed_lines(diff_u0)
    if not sites:
        missed, wrong, silent_missed = [], [], []
    elif gold.get("granularity") == "file":
        gold_files = {p for p, _ in sites}
        files = benchlib.changed_files(diff)
        missed = sorted(gold_files - files)
        # A feature's own new tests are good practice, not a wrong edit: only main code counts.
        wrong = sorted(f for f in files - gold_files if f.endswith(".java") and "/src/test/" not in f)
        silent_missed = []
    else:
        missed = sorted(sites - changed)
        # Only Java code can be a wrong edit: documentation (a manual's code example) may follow the rename.
        wrong = sorted(s for s in changed - sites - optional
                       if s[0].endswith(".java") and s[0] not in free
                       and not _comment_or_blank(worktree, base_sha, s))
        silent_missed = sorted(silent - changed)
    result = {
        "missed": ["%s:%d" % s if isinstance(s, tuple) else s for s in missed],
        "wrong": ["%s:%d" % s if isinstance(s, tuple) else s for s in wrong],
        "silent_missed": ["%s:%d" % s for s in silent_missed],
        "n_missed": len(missed),
        "n_wrong": len(wrong),
        "n_silent_missed": len(silent_missed),
        "n_gold": len(sites),
        "other_files": sorted(f for f in benchlib.changed_files(diff) if not f.endswith(".java")),
    }
    check = task.get("check") or {}
    if check.get("compile"):
        build = benchlib.run_maven(repo, worktree, shlex.split(check["compile"]))
        result["compiles"] = build.returncode == 0
        if build.returncode != 0:
            result["compile_tail"] = build.stdout[-3000:]
    if check.get("oracle"):
        result.update(run_oracle(task, repo, worktree))
    result["correct"] = bool(not missed and not wrong and result.get("compiles", True) and result.get("oracle_green", True))
    return result


def _comment_or_blank(worktree: Path, base_sha: str, site: tuple) -> bool:
    """A changed comment line (Javadoc naming the method) is neither a site nor a wrong edit."""
    path, line = site
    text = benchlib.git(worktree, "show", "%s:%s" % (base_sha, path), check=False).stdout.splitlines()
    if not 0 < line <= len(text):
        return False
    return not text[line - 1].strip() or bool(COMMENT.match(text[line - 1]))


def run_oracle(task: dict, repo: Path, worktree: Path) -> dict:
    check = task["check"]
    if check.get("tests_from"):
        # A real PR's own tests, taken whole from its commit over whatever the agent wrote there.
        taken = benchlib.git(worktree, "checkout", check["tests_from"], "--", *check["test_files"], check=False)
        if taken.returncode != 0:
            return {"oracle_green": False, "oracle_error": "tests not taken from %s: %s"
                    % (check["tests_from"], taken.stderr[:500])}
    else:
        test_patch = task["dir"] / check["test_patch"]
        applied = benchlib.git(worktree, "apply", "--whitespace=nowarn", str(test_patch), check=False)
        if applied.returncode != 0:
            return {"oracle_green": False, "oracle_error": "test.patch did not apply: %s" % applied.stderr[:500]}
    build = benchlib.run_maven(repo, worktree, shlex.split(check["oracle"]), timeout=ORACLE_TIMEOUT_S)
    f2p = {c: surefire_status(worktree, c) for c in check.get("fail_to_pass") or []}
    p2p = {c: surefire_status(worktree, c) for c in check.get("pass_to_pass") or []}
    green = bool(f2p) and all(v == "pass" for v in f2p.values()) and all(v == "pass" for v in p2p.values())
    out = {"oracle_green": green, "fail_to_pass": f2p, "pass_to_pass": p2p, "compiles": "COMPILATION ERROR" not in build.stdout}
    if not green:
        out["oracle_tail"] = build.stdout[-3000:]
    return out


def surefire_status(worktree: Path, fqcn: str) -> str:
    hits = list(worktree.glob("**/target/surefire-reports/%s.txt" % fqcn))
    if not hits:
        return "absent"
    m = re.search(r"Failures: (\d+), Errors: (\d+)", hits[0].read_text(encoding="utf-8", errors="replace"))
    if not m:
        return "absent"
    return "pass" if m.group(1) == "0" and m.group(2) == "0" else "fail"


def score_answer(task: dict, worktree: Path, diff: str) -> dict:
    answer_file = worktree / task.get("answer_file", "ANSWER.txt")
    kind = task.get("answer_format", "site")
    gold = {normalize(a, kind, worktree) for a in task["gold"]["answers"]}
    given = set()
    if answer_file.is_file():
        for line in answer_file.read_text(encoding="utf-8", errors="replace").splitlines():
            entry = normalize(line, kind, worktree)
            if entry:
                given.add(entry)
    other_changes = sorted(f for f in benchlib.changed_files(diff) if f != task.get("answer_file", "ANSWER.txt"))
    missed, wrong = sorted(gold - given), sorted(given - gold)
    return {
        "answer_present": answer_file.is_file(),
        "missed": missed,
        "wrong": wrong,
        "n_missed": len(missed),
        "n_wrong": len(wrong),
        "n_silent_missed": 0,
        "n_gold": len(gold),
        "other_changes": other_changes,
        "correct": answer_file.is_file() and not missed and not wrong and not other_changes,
    }


def normalize(line: str, kind: str, worktree: Path) -> str:
    text = line.strip().strip("`*-• ").strip()
    if not text or text.startswith("#"):
        return ""
    if kind == "site":
        m = re.search(r"([\w./\\-]+\.java):(\d+)", text)
        if not m:
            return ""
        path = m.group(1).replace("\\", "/")
        prefix = str(worktree).rstrip("/") + "/"
        if path.startswith(prefix):
            path = path[len(prefix):]
        return "%s:%s" % (path[2:] if path.startswith("./") else path, m.group(2))
    m = re.search(r"[\w.$]+", text)
    if not m:
        return ""
    name = m.group(0).replace("$", ".")
    # A local class's binary name carries its method's number (Outer$1Local): compare without it.
    return re.sub(r"\.\d+(?=[A-Za-z_])", ".", name).strip(".")
