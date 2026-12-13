#!/usr/bin/env python3
"""A long benchmark campaign: every (task, arm, repeat), one at a time, stopping on the first bug.

    campaign.py start <name> [--tasks a,b] [--repeats 5] [--model sonnet] [--server 0.4.99] [--seed 1]
    campaign.py resume <name> [--server <version>] [--rerun task,...] [--once]
    campaign.py stop <name>            # finish the current run, then stop
    campaign.py validate [--tasks a,b] # preflight only: repositories, gold sets, base builds

Runs go repeat by repeat (every task once, then every task again), arms in random order within a task, so
a campaign stopped early still holds paired, balanced data. A run that ends in a stop verdict keeps its
worktree for debugging and is run again on resume; `--rerun` drops a task's finished runs (after a fix
changed what Lathe answers). Status: status.py <name>, or results/<name>/status.md.
"""

import argparse
import hashlib
import random
import shutil
import signal
import subprocess
import sys
import time
from datetime import datetime, timedelta
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import agent  # noqa: E402
import benchlib  # noqa: E402
import checks  # noqa: E402
import scoring  # noqa: E402
import seeds  # noqa: E402
import status  # noqa: E402

ARMS = ["baseline", "lathe"]
SERVERS_DIR = Path.home() / ".cache" / "lathe" / "servers"
RETRY_WAITS_MIN = [5, 10, 20, 30]
MAX_WAIT_H = 8
DONE = "ok"


class Campaign:
    def __init__(self, name: str):
        self.name = name
        self.dir = benchlib.RESULTS_DIR / name
        self.file = self.dir / "campaign.json"
        self.state_file = self.dir / "state.json"
        self.stop_request = self.dir / "STOP_REQUEST"
        self.config = benchlib.read_json(self.file)
        if self.config is None:
            raise SystemExit("no campaign %r (%s)" % (name, self.file))

    def save(self):
        benchlib.write_json(self.file, self.config)

    def set_state(self, **fields):
        state = benchlib.read_json(self.state_file, {})
        state.update(fields, updated=now())
        benchlib.write_json(self.state_file, state)
        status.write_markdown(self.name)

    def run_dir(self, cell: dict) -> Path:
        return self.dir / "runs" / cell["task"] / cell["arm"] / str(cell["rep"])

    def record(self, cell: dict):
        return benchlib.read_json(self.run_dir(cell) / "record.json")

    def pending(self) -> list:
        return [c for c in self.config["plan"]
                if (self.record(c) or {}).get("check", {}).get("verdict") not in (DONE,)]

    @property
    def launcher(self) -> Path:
        return SERVERS_DIR / self.config["server"] / "lathe-mcp-launcher.sh"


def now() -> str:
    return datetime.now().isoformat(timespec="seconds")


def make_plan(tasks: list, repeats: int, seed: int, arm_names: list = ARMS) -> list:
    rng = random.Random(seed)
    plan = []
    for rep in range(1, repeats + 1):
        order = list(tasks)
        rng.shuffle(order)
        for task in order:
            arms = list(arm_names)
            rng.shuffle(arms)
            plan += [{"task": task, "arm": arm, "rep": rep} for arm in arms]
    return plan


# ---------------------------------------------------------------- preflight

def validate(task_ids: list, deep: bool = True) -> dict:
    """Per task: None if fit to run, else the reason. deep: also build the base (and the gold, with an oracle)."""
    problems = {}
    for task_id in task_ids:
        try:
            problems[task_id] = validate_task(benchlib.load_task(task_id), deep)
        except Exception as e:  # noqa: BLE001 - any failure makes the task unfit; say which
            problems[task_id] = "%s: %s" % (type(e).__name__, e)
        print("  %-40s %s" % (task_id, problems[task_id] or "ok"), flush=True)
    return problems


def validate_task(task: dict, deep: bool):
    origin = benchlib.repo_path(task["repo"])
    if not (origin / ".lathe" / "workspace.json").is_file():
        return "%s has no .lathe/workspace.json: set it up with Lathe" % origin
    benchlib.java_home(origin)
    if benchlib.git(origin, "cat-file", "-e", "%s^{commit}" % task["base"], check=False).returncode:
        return "base %s not in %s" % (task["base"], origin)
    try:
        repo = seeds.ensure_seed(task)
    except (RuntimeError, subprocess.SubprocessError) as e:
        return str(e)
    gold = task.get("gold") or {}
    for site in (gold.get("sites") or []) + (gold.get("answers") or [] if task.get("answer_format") == "site" else []):
        path, line = benchlib.parse_site(site)
        text = benchlib.git(repo, "show", "%s:%s" % (task["base"], path), check=False)
        if text.returncode or line > len(text.stdout.splitlines()):
            return "gold site %s is not in the base" % site
    if not deep or task["kind"] == "question":
        return None
    # A task's base and its tests do not change: one deep check per task.yaml is enough, and a base whose
    # hidden tests hang would otherwise cost the oracle's whole timeout at every campaign start.
    passed = benchlib.WORK_DIR / "validated" / ("%s.ok" % task["id"])
    fingerprint = hashlib.sha256((task["dir"] / "task.yaml").read_bytes()).hexdigest()
    if passed.is_file() and passed.read_text(encoding="utf-8").strip() == fingerprint:
        return None
    problem = _validate_deep(task, repo)
    if problem is None:
        passed.parent.mkdir(parents=True, exist_ok=True)
        passed.write_text(fingerprint + "\n", encoding="utf-8")
    return problem


def _validate_deep(task: dict, repo: Path):
    check = task.get("check") or {}
    wt = benchlib.WORK_DIR / "validate" / task["id"]
    benchlib.add_worktree(repo, wt, task["base"])
    seeds.prepare_worktree(task, wt)
    try:
        if check.get("compile"):
            build = benchlib.run_maven(repo, wt, check["compile"].split())
            if build.returncode:
                return "the base does not compile with %r: %s" % (check["compile"], build.stdout[-600:])
        if check.get("oracle") and check.get("tests_from"):
            # A real PR: its tests must fail at the base and pass with its own change.
            before = scoring.run_oracle(task, repo, wt)
            if before["oracle_green"]:
                return "the PR's tests already pass at the base: %s" % before.get("fail_to_pass")
            benchlib.git(wt, "checkout", "--", ".", check=False)
            benchlib.git(wt, "clean", "-fdq", check=False)
            taken = benchlib.git(wt, "checkout", check["tests_from"], "--", ".", check=False)
            if taken.returncode:
                return "the PR commit %s does not check out: %s" % (check["tests_from"], taken.stderr[:300])
            result = scoring.run_oracle(task, repo, wt)
            if not result["oracle_green"]:
                return "the PR's own change does not pass its tests: %s" % result
        elif check.get("oracle"):
            gold = benchlib.git(wt, "apply", str(task["dir"] / "gold.patch"), check=False)
            if gold.returncode:
                return "gold.patch does not apply: %s" % gold.stderr[:300]
            result = scoring.run_oracle(task, repo, wt)
            if not result["oracle_green"]:
                return "the gold does not pass the oracle: %s" % result
    finally:
        benchlib.remove_worktree(repo, wt)
    return None


# ---------------------------------------------------------------- one run

def run_cell(c: Campaign, cell: dict) -> dict:
    task = benchlib.load_task(cell["task"])
    repo = seeds.ensure_seed(task)
    run_id = "%s-%s-%d" % (cell["task"], cell["arm"], cell["rep"])
    worktree = benchlib.WORK_DIR / "runs" / c.name / run_id
    out = c.run_dir(cell)
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)
    base_sha = benchlib.add_worktree(repo, worktree, task["base"])
    seeds.prepare_worktree(task, worktree)
    run = agent.Run(worktree, out, task["prompt"].strip(), cell["arm"], c.config["model"], c.launcher,
                    benchlib.java_env(repo), c.config["max_run_usd"])
    started = now()
    c.set_state(status="running", current={**cell, "started": started, "transcript": str(run.transcript),
                                           "worktree": str(worktree)})
    outcome = run.execute(c.config["timeout_min"] * 60)
    outcome["stderr_tail"] = run.stderr.read_text(encoding="utf-8", errors="replace")[-3000:]
    summary = agent.summarize(agent.read_events(run.transcript))
    server_log = run.server_log() if cell["arm"] == "lathe" else None
    if server_log:
        shutil.copyfile(server_log, out / "server.log")
        summary["lathe_tool_ms"] = agent.tool_latencies(Path(server_log))
    score = {}
    scoring_started = time.monotonic()
    if summary["has_result"]:
        score = scoring.score(task, repo, worktree, base_sha)
        (out / "prediction.patch").write_text(score.pop("patch"), encoding="utf-8")
    score_s = round(time.monotonic() - scoring_started, 1)
    check = checks.classify(cell["arm"], summary, outcome, score, server_log, c.config["expected_version"],
                            repo, worktree)
    record = {**cell, "run_id": run_id, "started": started, "finished": now(), "base_sha": base_sha,
              "axis": task["axis"], "kind": task["kind"], "cardinality": task.get("cardinality"),
              "session_id": run.session_id, "outcome": outcome, "score_s": score_s,
              "metrics": {k: v for k, v in summary.items() if k != "lathe_results"},
              "score": score, "check": check, "worktree": str(worktree),
              "server_log": str(server_log) if server_log else None}
    benchlib.write_json(out / "record.json", record)
    run.forget_project_memory()
    if check["verdict"] in (DONE, "retry"):
        benchlib.remove_worktree(repo, worktree)
    return record


# ---------------------------------------------------------------- the loop

def loop(c: Campaign, once: bool = False) -> int:
    c.stop_request.unlink(missing_ok=True)
    (c.dir / "STOPPED.md").unlink(missing_ok=True)
    interrupted = {"flag": False}

    def on_signal(signum, _frame):
        interrupted["flag"] = True
        print("signal %d: stopping after the current run" % signum, flush=True)

    signal.signal(signal.SIGTERM, on_signal)
    signal.signal(signal.SIGINT, on_signal)
    waited_since = None
    for cell in c.pending():
        if interrupted["flag"] or c.stop_request.exists():
            c.set_state(status="paused", current=None)
            print("paused on request; resume with: campaign.py resume %s" % c.name)
            return 0
        attempt = 0
        while True:
            record = run_cell(c, cell)
            verdict = record["check"]["verdict"]
            print("%s  %-45s %-8s rep %d  %s  $%s  %s" % (
                now(), cell["task"], cell["arm"], cell["rep"], verdict,
                record["metrics"].get("cost_usd"), "correct" if record["score"].get("correct") else "not correct"),
                flush=True)
            if verdict != "retry":
                waited_since = None
                break
            waited_since = waited_since or datetime.now()
            if datetime.now() - waited_since > timedelta(hours=MAX_WAIT_H):
                record["check"] = checks.verdict("stop-harness", ["still rate limited after %dh" % MAX_WAIT_H], [])
                benchlib.write_json(c.run_dir(cell) / "record.json", record)
                verdict = "stop-harness"
                break
            wait = RETRY_WAITS_MIN[min(attempt, len(RETRY_WAITS_MIN) - 1)]
            attempt += 1
            until = datetime.now() + timedelta(minutes=wait)
            c.set_state(status="waiting", current={**cell}, waiting_until=until.isoformat(timespec="seconds"),
                        waiting_reason="; ".join(record["check"]["reasons"]))
            print("rate limited: waiting %d min (until %s)" % (wait, until.strftime("%H:%M")), flush=True)
            time.sleep(wait * 60)
        if verdict.startswith("stop"):
            write_stopped(c, record)
            c.set_state(status="stopped", current=None, stop={"run_id": record["run_id"], "verdict": verdict,
                                                               "reasons": record["check"]["reasons"]})
            print("STOPPED (%s): %s\n  see %s" % (verdict, "; ".join(record["check"]["reasons"]), c.dir / "STOPPED.md"))
            return 2
        c.set_state(status="running", current=None, stop=None, waiting_until=None)
        if once:
            c.set_state(status="paused", current=None)
            return 0
    c.set_state(status="done", current=None)
    print("campaign %s done: report.py %s" % (c.name, c.name))
    return 0


def write_stopped(c: Campaign, record: dict):
    check = record["check"]
    out = c.run_dir(record)
    lines = [
        "# Campaign %s stopped: %s" % (c.name, check["verdict"]),
        "",
        "Run: %s (task %s, arm %s, repeat %d), %s to %s." % (record["run_id"], record["task"], record["arm"],
                                                            record["rep"], record["started"], record["finished"]),
        "Server: %s" % (check.get("server") or "n/a"),
        "",
        "## Why",
        "",
        *["- %s" % r for r in check["reasons"]],
        "",
        "## Evidence",
        "",
        "```",
        *([e.strip() for e in check["evidence"]] or ["(none)"]),
        "```",
        "",
        "## Where",
        "",
        "- worktree, kept as the agent left it: `%s`" % record["worktree"],
        "- transcript: `%s`" % (out / "transcript.jsonl"),
        "- server log: `%s`" % (record.get("server_log") or "none"),
        "- record: `%s`" % (out / "record.json"),
        "- the agent's diff: `%s`" % (out / "prediction.patch"),
        "",
        "## Next",
        "",
        "Fix the bug (or the harness), then `campaign.py resume %s`: this run is done again first." % c.name,
        "If the fix changes what Lathe answers, add `--rerun <task>` to drop that task's finished runs, and",
        "`--server <version>` if the fixed server is installed under another version.",
        "Remove the kept worktree with `git -C <repo> worktree remove --force <worktree>` once done with it.",
    ]
    (c.dir / "STOPPED.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


# ---------------------------------------------------------------- commands

def cmd_start(args) -> int:
    d = benchlib.RESULTS_DIR / args.name
    if (d / "campaign.json").exists():
        raise SystemExit("campaign %s exists; use resume" % args.name)
    tasks = args.tasks.split(",") if args.tasks else benchlib.all_task_ids()
    arms = args.arms.split(",")
    if not arms or set(arms) - set(ARMS):
        raise SystemExit("--arms takes %s" % ",".join(ARMS))
    if args.baseline_from:
        if "baseline" in arms:
            raise SystemExit("--baseline-from reuses another campaign's baseline: leave baseline out of --arms")
        if not (benchlib.RESULTS_DIR / args.baseline_from / "campaign.json").exists():
            raise SystemExit("no campaign %s to take the baseline from" % args.baseline_from)
    launcher = SERVERS_DIR / args.server / "lathe-mcp-launcher.sh"
    if not launcher.is_file():
        raise SystemExit("no server %s (%s)" % (args.server, launcher))
    print("preflight (builds each task's base once):")
    problems = {k: v for k, v in validate(tasks).items() if v}
    if problems:
        raise SystemExit("unfit tasks, fix or leave them out: %s" % ", ".join(problems))
    config = {"name": args.name, "created": now(), "tasks": tasks, "repeats": args.repeats, "model": args.model,
              "server": args.server, "expected_version": args.expected_version or args.server, "seed": args.seed,
              "max_run_usd": args.max_run_usd, "timeout_min": args.timeout_min,
              "arms": arms, "baseline_from": args.baseline_from,
              "claude_version": agent_version(), "plan": make_plan(tasks, args.repeats, args.seed, arms),
              "history": [{"at": now(), "event": "start", "server": args.server}]}
    benchlib.write_json(d / "campaign.json", config)
    print("campaign %s: %d runs planned" % (args.name, len(config["plan"])))
    return loop(Campaign(args.name), once=args.once)


def cmd_resume(args) -> int:
    c = Campaign(args.name)
    if args.server and args.server != c.config["server"]:
        if not (SERVERS_DIR / args.server / "lathe-mcp-launcher.sh").is_file():
            raise SystemExit("no server %s" % args.server)
        c.config["server"] = args.server
        c.config["expected_version"] = args.expected_version or args.server
    for task in (args.rerun.split(",") if args.rerun else []):
        shutil.rmtree(c.dir / "runs" / task, ignore_errors=True)
    c.config["history"].append({"at": now(), "event": "resume", "server": c.config["server"],
                                "rerun": args.rerun, "claude_version": agent_version()})
    c.save()
    print("problems before resuming:")
    problems = {k: v for k, v in validate(c.config["tasks"], deep=False).items() if v}
    if problems:
        raise SystemExit("unfit tasks: %s" % problems)
    return loop(c, once=args.once)


def cmd_stop(args) -> int:
    c = Campaign(args.name)
    c.stop_request.write_text(now(), encoding="utf-8")
    print("stop requested: the campaign pauses after its current run")
    return 0


def cmd_validate(args) -> int:
    tasks = args.tasks.split(",") if args.tasks else benchlib.all_task_ids()
    return 1 if any(validate(tasks).values()) else 0


def agent_version() -> str:
    import subprocess
    return subprocess.run(["claude", "--version"], capture_output=True, text=True).stdout.strip()


def main(argv) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("start")
    s.add_argument("name")
    s.add_argument("--tasks")
    s.add_argument("--repeats", type=int, default=5)
    s.add_argument("--model", default="sonnet")
    s.add_argument("--server", default="0.4.99", help="a directory under ~/.cache/lathe/servers")
    s.add_argument("--expected-version", help="the version= its log must show (default: --server)")
    s.add_argument("--seed", type=int, default=1)
    s.add_argument("--max-run-usd", type=float, default=5.0, help="per-run cap (claude --max-budget-usd)")
    s.add_argument("--timeout-min", type=int, default=45)
    s.add_argument("--once", action="store_true", help="run one cell, then pause")
    s.add_argument("--arms", default=",".join(ARMS), help="the arms to run (baseline,lathe)")
    s.add_argument("--baseline-from", help="a campaign whose baseline runs this one compares against")
    r = sub.add_parser("resume")
    r.add_argument("name")
    r.add_argument("--server")
    r.add_argument("--expected-version")
    r.add_argument("--rerun", help="tasks whose finished runs are dropped and run again")
    r.add_argument("--once", action="store_true")
    p = sub.add_parser("stop")
    p.add_argument("name")
    v = sub.add_parser("validate")
    v.add_argument("--tasks")
    args = ap.parse_args(argv[1:])
    return {"start": cmd_start, "resume": cmd_resume, "stop": cmd_stop, "validate": cmd_validate}[args.cmd](args)


if __name__ == "__main__":
    sys.exit(main(sys.argv))
