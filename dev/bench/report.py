#!/usr/bin/env python3
"""The campaign's result: per task both arms side by side, then the Lathe/grep ratios across tasks.

    report.py <name> [--build <git-sha>] [--compare <campaign>]   # writes results/<name>/report.md, prints it

Cost, turns and time are compared as the ratio of each task's medians (Lathe / baseline); across tasks
the geometric mean, with a 95% bootstrap interval that resamples tasks, not runs (a task's repeats are not
independent). Correctness is the share of correct runs per arm. Controls (axis: control) are reported
apart: there Lathe is expected to tie, and an overhead shows. Only runs with an `ok` verdict count, and
with --build only Lathe runs of that server build (and every baseline run). A campaign that reuses another's
baseline (--baseline-from) compares against those runs. Then the tools each arm called, per run, and with
--compare the Lathe arm set beside another campaign's, task by task: what a change to Lathe bought.
"""

import argparse
import math
import random
import statistics
import sys
from collections import defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import benchlib  # noqa: E402
import status  # noqa: E402

METRICS = [("cost", lambda r: r["metrics"].get("cost_usd")),
           ("turns", lambda r: r["metrics"].get("turns")),
           ("time", lambda r: r["outcome"].get("wall_s"))]


def geo_mean(values):
    return math.exp(sum(math.log(v) for v in values) / len(values))


def bootstrap(values, stat, n=5000, seed=7):
    if len(values) < 2:
        return (None, None)
    rng = random.Random(seed)
    samples = sorted(stat([rng.choice(values) for _ in values]) for _ in range(n))
    return samples[int(0.025 * n)], samples[int(0.975 * n) - 1]


def by_task(recs):
    tasks = defaultdict(lambda: {"baseline": [], "lathe": []})
    for r in recs:
        tasks[r["task"]][r["arm"]].append(r)
    return tasks


def cv(values):
    values = [v for v in values if isinstance(v, (int, float))]
    if len(values) < 2 or not statistics.mean(values):
        return None
    return statistics.stdev(values) / statistics.mean(values)


def task_row(task, arms):
    row = {"task": task, "axis": (arms["baseline"] or arms["lathe"])[0]["axis"]}
    for arm, rs in arms.items():
        row[arm] = {
            "n": len(rs),
            "correct": sum(1 for r in rs if r["score"].get("correct")) / len(rs),
            "silent_missed": statistics.mean(r["score"].get("n_silent_missed", 0) for r in rs),
            "cost_cv": cv([r["metrics"].get("cost_usd") for r in rs]),
            **{name: status.med(f(r) for r in rs) for name, f in METRICS},
        }
    lathe = arms["lathe"]
    row["adoption"] = sum(1 for r in lathe if r["metrics"].get("lathe_calls")) / len(lathe)
    row["ratios"] = {name: (row["lathe"][name] / row["baseline"][name]
                            if row["lathe"].get(name) and row["baseline"].get(name) else None)
                     for name, _ in METRICS}
    return row


def pct(v):
    return "-" if v is None else "%.0f%%" % (100 * v)


def num(v, spec="%.2f"):
    return "-" if v is None else spec % v


def summary_lines(title, rows):
    out = ["", "## %s (%d tasks)" % (title, len(rows)), ""]
    if not rows:
        return out + ["No tasks."]
    out.append("| measure | Lathe / baseline | 95% interval (over tasks) |")
    out.append("|---|---|---|")
    for name, _ in METRICS:
        ratios = [r["ratios"][name] for r in rows if r["ratios"][name]]
        if not ratios:
            continue
        lo, hi = bootstrap(ratios, geo_mean)
        out.append("| %s | %.2fx | %s |" % (name, geo_mean(ratios), "-" if lo is None else "%.2fx to %.2fx" % (lo, hi)))
    diffs = [r["lathe"]["correct"] - r["baseline"]["correct"] for r in rows]
    lo, hi = bootstrap(diffs, statistics.mean)
    out.append("| correct runs | %s vs %s (%+.0f points) | %s |" % (
        pct(statistics.mean(r["lathe"]["correct"] for r in rows)),
        pct(statistics.mean(r["baseline"]["correct"] for r in rows)),
        100 * statistics.mean(diffs), "-" if lo is None else "%+.0f to %+.0f points" % (100 * lo, 100 * hi)))
    out.append("| Lathe arm runs that used Lathe | %s | |" % pct(statistics.mean(r["adoption"] for r in rows)))
    return out


def tool_lines(rows_by_task):
    out = ["", "## Tools called (mean per run)", "",
           "| task | arm | calls |", "|---|---|---|"]
    for task, arms in sorted(rows_by_task.items()):
        for arm in ("baseline", "lathe"):
            rs = arms[arm]
            if not rs:
                continue
            calls = defaultdict(int)
            for r in rs:
                for tool, n in (r["metrics"].get("calls") or {}).items():
                    calls[tool.replace("mcp__lathe__", "lathe:")] += n
            top = sorted(calls.items(), key=lambda kv: -kv[1])
            out.append("| %s | %s | %s |" % (task, arm, ", ".join(
                "%s %.1f" % (tool, n / len(rs)) for tool, n in top) or "-"))
    return out


def lathe_compare_lines(recs, other: str):
    theirs = [r for r in status.records(benchlib.RESULTS_DIR / other)
              if r["arm"] == "lathe" and r["check"]["verdict"] == "ok"]
    out = ["", "## Lathe arm against campaign %s (medians)" % other, "",
           "| task | n | correct | cost $ | turns | time s | cost now / then |", "|---|---|---|---|---|---|---|"]
    ours_by, theirs_by = by_task([r for r in recs if r["arm"] == "lathe"]), by_task(theirs)
    ratios = []
    for task in sorted(ours_by):
        now_rs, then_rs = ours_by[task]["lathe"], theirs_by.get(task, {}).get("lathe", [])
        if not now_rs or not then_rs:
            continue
        cells = []
        for rs in (then_rs, now_rs):
            cells.append({"n": len(rs), "correct": sum(1 for r in rs if r["score"].get("correct")) / len(rs),
                          **{name: status.med(f(r) for r in rs) for name, f in METRICS}})
        ratio = cells[1]["cost"] / cells[0]["cost"] if cells[0]["cost"] and cells[1]["cost"] else None
        if ratio:
            ratios.append(ratio)
        out.append("| %s | %d → %d | %s → %s | %s → %s | %s → %s | %s → %s | %s |" % (
            task, cells[0]["n"], cells[1]["n"], pct(cells[0]["correct"]), pct(cells[1]["correct"]),
            num(cells[0]["cost"]), num(cells[1]["cost"]), num(cells[0]["turns"], "%.0f"), num(cells[1]["turns"], "%.0f"),
            num(cells[0]["time"], "%.0f"), num(cells[1]["time"], "%.0f"), num(ratio, "%.2fx")))
    if ratios:
        lo, hi = bootstrap(ratios, geo_mean)
        out += ["", "Cost now / then across tasks: %.2fx (95%% interval %s to %s)." % (
            geo_mean(ratios), num(lo, "%.2fx"), num(hi, "%.2fx"))]
    return out


def render(name: str, build: str = None, compare: str = None) -> str:
    d = benchlib.RESULTS_DIR / name
    config = benchlib.read_json(d / "campaign.json")
    recs = status.compared(config, status.records(d))
    if build:
        recs = [r for r in recs if r["arm"] == "baseline" or r["check"]["server"].get("git") == build]
    builds = sorted({r["check"]["server"].get("git") for r in recs if r["arm"] == "lathe" and r["check"].get("server")})
    rows = [task_row(t, arms) for t, arms in sorted(by_task(recs).items()) if arms["baseline"] and arms["lathe"]]
    out = ["# MCP value campaign %s" % name, "",
           "Model %s, %s, server %s (builds: %s), %d runs counted of %d planned." % (
               config["model"], config.get("claude_version", ""), config["server"], ", ".join(builds) or "-",
               len(recs), len(config["plan"])),
           "Arms: grep/sed baseline, and the same agent with Lathe's MCP server; nothing else differs.%s" % (
               " Baseline runs from campaign %s." % config["baseline_from"] if config.get("baseline_from") else ""), "",
           "## Per task (medians)", "",
           "| task | axis | arm | n | correct | silent missed | cost $ | turns | time s | cost CV | Lathe/base cost |",
           "|---|---|---|---|---|---|---|---|---|---|---|"]
    for row in rows:
        for arm in ("baseline", "lathe"):
            a = row[arm]
            first = arm == "baseline"
            out.append("| %s | %s | %s | %d | %s | %s | %s | %s | %s | %s | %s |" % (
                row["task"] if first else "", row["axis"] if first else "", arm, a["n"], pct(a["correct"]),
                num(a["silent_missed"], "%.1f"), num(a["cost"]), num(a["turns"], "%.0f"), num(a["time"], "%.0f"),
                num(a["cost_cv"]), "" if first else num(row["ratios"]["cost"], "%.2fx")))
    moat = [r for r in rows if r["axis"] != "control"]
    controls = [r for r in rows if r["axis"] == "control"]
    out += summary_lines("Tasks where Lathe should help", moat)
    out += summary_lines("Controls (grep should tie)", controls)
    axes = sorted({r["axis"] for r in moat})
    if len(axes) > 1:
        for axis in axes:
            out += summary_lines("Axis: %s" % axis, [r for r in moat if r["axis"] == axis])
    kill = [r for r in moat if r["ratios"]["cost"] and r["ratios"]["cost"] >= 1.5
            and r["lathe"]["correct"] <= r["baseline"]["correct"]]
    out += ["", "## Pre-registered kill check", "",
            "Tasks where Lathe ties or loses on correctness and costs 1.5x or more: %s." % (
                ", ".join(r["task"] for r in kill) or "none")]
    out += tool_lines(by_task(recs))
    if compare:
        out += lathe_compare_lines(recs, compare)
    return "\n".join(out) + "\n"


def main(argv):
    ap = argparse.ArgumentParser()
    ap.add_argument("name")
    ap.add_argument("--build", help="count only Lathe runs of this server git sha")
    ap.add_argument("--compare", help="a campaign whose Lathe arm this one's is set beside")
    args = ap.parse_args(argv[1:])
    text = render(args.name, args.build, args.compare)
    (benchlib.RESULTS_DIR / args.name / "report.md").write_text(text, encoding="utf-8")
    print(text)


if __name__ == "__main__":
    main(sys.argv)
