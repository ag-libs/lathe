#!/usr/bin/env python3
"""Where a campaign stands: progress, time left, spend, the run in progress, results so far, any stop.

    status.py <name>                 # print once
    watch -n 30 python3 -I dev/bench/status.py <name>

The campaign writes the same text to results/<name>/status.md after every run.
"""

import statistics
import sys
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import agent  # noqa: E402
import benchlib  # noqa: E402


def records(d: Path) -> list:
    return [r for r in (benchlib.read_json(p) for p in sorted(d.glob("runs/*/*/*/record.json"))) if r]


# The finished runs a campaign's results compare: its own, and the baseline runs of the campaign it
# reuses them from (--baseline-from), for its tasks; the baseline arm does not depend on Lathe.
def compared(config: dict, own: list) -> list:
    runs = [r for r in own if r["check"]["verdict"] == "ok"]
    source = config.get("baseline_from")
    if not source:
        return runs
    borrowed = [r for r in records(benchlib.RESULTS_DIR / source)
                if r["arm"] == "baseline" and r["check"]["verdict"] == "ok" and r["task"] in config["tasks"]]
    return runs + borrowed


def med(values):
    values = [v for v in values if isinstance(v, (int, float))]
    return statistics.median(values) if values else None


def fmt_s(seconds) -> str:
    if seconds is None:
        return "-"
    seconds = int(seconds)
    h, rest = divmod(seconds, 3600)
    return "%dh%02dm" % (h, rest // 60) if h else "%dm%02ds" % divmod(rest, 60)


def fmt(v, spec="%.2f"):
    return "-" if v is None else spec % v


def render(name: str) -> str:
    d = benchlib.RESULTS_DIR / name
    config = benchlib.read_json(d / "campaign.json")
    if not config:
        return "no campaign %s" % name
    state = benchlib.read_json(d / "state.json", {})
    recs = records(d)
    done = [r for r in recs if r["check"]["verdict"] == "ok"]
    total = len(config["plan"])
    builds = sorted({"%s %s" % (r["check"]["server"].get("version"), r["check"]["server"].get("git"))
                     for r in done if r["check"].get("server")})
    shown = compared(config, recs)
    out = []
    out.append("campaign %s [%s]  model %s  server %s  %s" % (
        name, state.get("status", "new"), config["model"], config["server"], config.get("claude_version", "")))
    if config.get("baseline_from"):
        out.append("baseline runs from campaign %s" % config["baseline_from"])
    if builds:
        out.append("server builds seen: %s" % ", ".join(builds))
    walls = [r["outcome"]["wall_s"] + r.get("score_s", 0) for r in done]
    # The mean, not the median: a few long grep runs (a build, a bytecode scan) make most of the time.
    per_run = statistics.mean(walls) if walls else None
    left = total - len(done)
    started = datetime.fromisoformat(config["created"])
    out.append("progress %d/%d (%d%%)  running for %s  left ~%s (mean run %s)" % (
        len(done), total, 100 * len(done) // max(total, 1), fmt_s((datetime.now() - started).total_seconds()),
        fmt_s(per_run * left) if per_run else "-", fmt_s(per_run)))
    spend = {arm: sum(r["metrics"].get("cost_usd") or 0 for r in recs if r["arm"] == arm) for arm in ("baseline", "lathe")}
    out.append("spend $%.2f  (baseline $%.2f, lathe $%.2f; includes runs done again)" % (
        sum(spend.values()), spend["baseline"], spend["lathe"]))

    current = state.get("current")
    if state.get("status") == "running" and current and current.get("transcript"):
        live = agent.live(Path(current["transcript"]))
        elapsed = (datetime.now() - datetime.fromisoformat(current["started"])).total_seconds()
        out.append("now: %s / %s / rep %s  %s  %d tool calls  last: %s" % (
            current["task"], current["arm"], current["rep"], fmt_s(elapsed), live["tool_calls"], live["last_tool"] or "-"))
    if state.get("status") == "waiting":
        out.append("waiting until %s: %s" % (state.get("waiting_until"), state.get("waiting_reason")))
    if state.get("status") == "stopped" and state.get("stop"):
        stop = state["stop"]
        out.append("STOPPED at %s (%s): %s" % (stop["run_id"], stop["verdict"], "; ".join(stop["reasons"])))
        out.append("  details: %s" % (d / "STOPPED.md"))

    out.append("")
    out.append("%-36s %-8s %3s %7s %7s %6s %7s %6s %6s %5s %5s" % (
        "task", "arm", "n", "correct", "cost$", "turns", "time", "lathe", "search", "miss", "silent"))
    tasks = config["tasks"]
    for task in tasks:
        for arm in ("baseline", "lathe"):
            rs = [r for r in shown if r["task"] == task and r["arm"] == arm]
            if not rs:
                continue
            m = [r["metrics"] for r in rs]
            s = [r["score"] for r in rs]
            out.append("%-36s %-8s %3d %7s %7s %6s %7s %6s %6s %5s %5s" % (
                task[:36], arm, len(rs), "%d/%d" % (sum(1 for x in s if x.get("correct")), len(rs)),
                fmt(med(x.get("cost_usd") for x in m)), fmt(med(x.get("turns") for x in m), "%.0f"),
                fmt_s(med(r["outcome"]["wall_s"] for r in rs)),
                fmt(med(x.get("lathe_calls") for x in m), "%.0f") if arm == "lathe" else "",
                fmt(med(x.get("search_calls") for x in m), "%.0f"),
                fmt(med(x.get("n_missed") for x in s), "%.0f"), fmt(med(x.get("n_silent_missed") for x in s), "%.0f")))
        b = med(r["metrics"].get("cost_usd") for r in shown if r["task"] == task and r["arm"] == "baseline")
        l = med(r["metrics"].get("cost_usd") for r in shown if r["task"] == task and r["arm"] == "lathe")
        if b and l:
            out.append("%-36s %-8s cost lathe/baseline %.2fx" % ("", "", l / b))

    notes = []
    for r in done:
        m = r["metrics"]
        if r["arm"] == "lathe" and not m.get("lathe_calls"):
            notes.append("%s: Lathe arm made no Lathe call" % r["run_id"])
        for note in r["check"].get("notes") or []:
            notes.append("%s: known defect: %s" % (r["run_id"], note))
        if m.get("lathe_refusals"):
            notes.append("%s: %d Lathe refusal(s)" % (r["run_id"], m["lathe_refusals"]))
        if m.get("result_subtype") not in (None, "success"):
            notes.append("%s: ended %s" % (r["run_id"], m.get("result_subtype")))
    if notes:
        out.append("")
        out.append("notes (%d, last 8):" % len(notes))
        out += ["  " + n for n in notes[-8:]]

    recent = sorted(done, key=lambda r: r["finished"])[-5:]
    if recent:
        out.append("")
        out.append("recent:")
        for r in recent:
            out.append("  %s  %-45s %s  $%s  %s" % (
                r["finished"][11:16], r["run_id"], "correct" if r["score"].get("correct") else "NOT correct",
                fmt(r["metrics"].get("cost_usd")), fmt_s(r["outcome"]["wall_s"])))
    return "\n".join(out)


def write_markdown(name: str):
    d = benchlib.RESULTS_DIR / name
    text = render(name)
    (d / "status.md").write_text("```\n%s\n```\nupdated %s\n" % (text, datetime.now().isoformat(timespec="seconds")),
                                 encoding="utf-8")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    print(render(sys.argv[1]))
