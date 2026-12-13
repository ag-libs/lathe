# Lathe MCP value: the benchmark campaign

This directory measures whether Lathe's MCP server makes a coding agent better at Java work than the same agent with grep and sed alone.
It is written down before the scaled run, so the analysis cannot be steered by the data.
The design rationale lives in [`docs/planned/lathe-mcp-value-benchmark.md`](../../docs/planned/lathe-mcp-value-benchmark.md); the October pilot's results are in `results/PILOT-R1.md` and `results/PILOT-R4.md`.

## The question

> On Java tasks where types decide the answer, an agent with Lathe's MCP server beats the same agent with grep and sed on cost per correct result and on missed sites, without losing correctness; where one grep answers the task (the controls), it ties.

Each half can fail on its own; the 2026-12-09 pass already showed Lathe costing 10–25% more where a single grep suffices.

## Design

Two arms, one difference.

| | baseline | lathe |
|---|---|---|
| Agent | `claude -p`, stream-json, `--strict-mcp-config`, no session persistence | identical |
| Tools | Bash (grep, sed, mvn), Read, Edit, Write, Grep, Glob | identical, plus the `lathe` MCP server |
| Denied | LSP, WebFetch, WebSearch, Agent, Task | identical |
| Prompt | the task's prompt, nothing added (no priming) | identical |
| Worktree | a fresh worktree at the task's base commit, made from a seed clone synced at that base (below) | identical; Lathe seeds its `.lathe/` from the seed's |

- **No LSP tool.** Claude Code offers an `LSP` tool, and pushes diagnostics after every edit, once a code-intelligence plugin is installed; that would hand the grep arm semantic answers. Both arms deny it, and a run whose agent was offered one stops the campaign.
- **No priming.** Users get the agent as it comes, so whether it reaches for Lathe is part of the result (adoption, reported per task).
- **Same JDK and Maven.** Both arms build with the JDK the repository's Lathe sync recorded (`.lathe/java-home`).
- **Seed clones.** A user's new task starts in a worktree of a main checkout they synced before, so every task's worktrees come from its own clone of the repository (`seeds.py`, under `$BENCH_WORK/seeds/`), checked out at the task's base and set up with Lathe's documented first build: synced, with each module's test launch captured. Seeded from the bench's own clone at another commit, a run waits for a sync its differing build files ask for; seeded without capture, its first `run_test` is sent off to capture one. A project's usual Maven arguments (Helidon's `-Ptests`) go in the seed's `.mvn/maven.config`, copied into each worktree, as Lathe's Maven guide advises.
- **Isolation.** Each run has its own worktree path, and its Claude Code project memory is deleted afterwards, so no repeat inherits another's notes.
- **Order.** Repeat by repeat: every task once, then again; within a task the two arms in random order (seeded). A campaign stopped early still holds balanced, paired data.

## Tasks

One directory per task under `tasks/`, with a `task.yaml`:

| Field | Meaning |
|---|---|
| `repo`, `base` | the repository (looked up by name under `BENCH_REPOS`, default `~/git`) and the commit both arms start from |
| `kind` | `change` (the agent edits code) or `question` (it writes `ANSWER.txt`) |
| `axis` | what the task tests: `overload-rename`, `implement-interface`, `find-implementations`, …, or `control` |
| `prompt` | the agent's whole prompt: what to do, never where (no site lists, no hints about traps) |
| `gold.sites` | `path:line` (base lines) every correct change touches; `granularity: file` where placement is free |
| `gold.silent` | the sites that still compile if missed (bound to another overload): the misses no build catches |
| `gold.optional` | lines a correct change may touch or leave (comments are optional anyway) |
| `gold.answers` | a question's exact answer set |
| `check.compile` | plain Maven arguments that must succeed after the change |
| `check.oracle` | hidden tests (`test.patch`, never shown to the agent) and the Maven arguments that run them; a run of them that hangs past 15 minutes fails |
| `check.tests_from`, `check.test_files` | a real PR replayed: its own test files, checked out from its commit over the agent's work, take the place of `test.patch`; such a task has no gold sites, and its hidden tests alone decide |
| `check.steps` | a feature chain: the run must leave exactly that many commits on the base, each built alone with `check.compile`, and nothing uncommitted |

**Gold sets come from javac, never from Lathe**, so the oracle cannot share Lathe's bugs: `gold.py calls` marks the declarations `@Deprecated` in a scratch worktree and collects javac's deprecation warnings; `gold.py implementors` lists implementing classes with `javap`.
Each gold set is checked by hand before a task is admitted; `campaign.py validate` checks that every site exists at the base and that the base (and, with an oracle, the gold patch) builds; for a replayed PR, that its tests fail at the base and pass with the PR's own change. A task that passed is not checked again until its `task.yaml` changes.
A replayed PR's prompt states every behaviour its tests check, and never where to change the code; one baseline run per task before a campaign shows a prompt that still misses one.

The set is meant to grow toward these groups:

- **where types decide** — renames of one overload among several, signature changes across modules, an SPI method implemented everywhere, safe removal, generated sources (Helidon);
- **questions with exact answers** — who calls this, what implements this;
- **edit and check** — work where `get_diagnostics`, `verify_change` and `run_test` replace a build;
- **controls** — a distinctive name in a small project, where one grep is the whole answer;
- **feature chains** — the main way Lathe is used: a feature in its own worktree, delivered as several stacked PR-sized steps, each building on the last (`check.steps`).

## Measures

Per run: correct or not; missed and wrong sites (line level), silent misses; cost in dollars as Claude Code reports it (cache included), turns, wall time, tokens; tool calls by name, Lathe calls, searches (Read, Grep, Glob, Bash) and searches after the first Lathe call (the distrust tax: answers re-checked by hand); Lathe refusals, and Lathe's non-answers by kind (a deferred check, a file outside the build, a test run blocked for want of a capture, an error), each a detour for the agent whatever its cause; each Lathe call's time as the server logged it.

`report.py` compares each task's medians and, across tasks, the geometric mean of the Lathe/baseline ratios with a 95% bootstrap interval that resamples tasks (a task's repeats are not independent), correctness as the share of correct runs per arm, adoption, and run-to-run variance (coefficient of variation).
Controls are reported apart.

**Kill check:** a task where Lathe ties or loses on correctness and costs 1.5x or more counts against the claim, and is reported as such.
No measure is dropped, reweighted or added afterwards to rescue a result.

## Stopping on bugs

After every run `checks.py` gives a verdict:

| Verdict | When | What happens |
|---|---|---|
| `stop-lathe` | no server log (the server did not start); a SEVERE line or stack trace in its log; a failed call (protocol error, lost connection); an answer about the main checkout instead of the run's worktree; a server of another version; a wrong result after the agent used Lathe (for a replayed PR, failing its tests is only noted, and the transcript reviewed: the agent's own mistakes there are common) | the campaign stops |
| `stop-harness` | no transcript or no result; a timeout; an LSP tool, another MCP server, or Lathe in the baseline arm | the campaign stops |
| `retry` | a usage or rate limit | waits 5, 10, 20, then 30 minutes at a time (up to 8 hours) and runs the same cell again |
| `ok` | anything else, whatever the result: a grep run that misses sites is data | the next run |

A refusal (Lathe answers `isError` to a request it cannot serve, such as a position not on a name) is the agent's mistake, not a stop; it is counted and listed in the status.
A stopped run keeps its worktree; `STOPPED.md` says why, with the evidence, and where the transcript, server log, record and diff are.

## Running a campaign

```bash
# once per repository: a Lathe setup, so .lathe/ exists (personal mode or the extension)
export BENCH_REPOS=~/repos:~/git               # where task repositories live, searched in order
python3 -I dev/bench/campaign.py validate      # preflight: repositories, gold sites, base builds

# the campaign, in the background (8-11 hours for every task, 5 repeats, Sonnet)
nohup python3 -I dev/bench/campaign.py start c1 --repeats 5 --server 0.4.99 > /dev/null 2>&1 &

watch -n 30 python3 -I dev/bench/status.py c1  # progress, time left, spend, the run in progress, results
python3 -I dev/bench/campaign.py stop c1       # pause after the current run
python3 -I dev/bench/campaign.py resume c1     # after a stop: the stopped run is done again first
python3 -I dev/bench/campaign.py resume c1 --rerun dw-rename-register-class   # drop a task's runs after a fix
python3 -I dev/bench/report.py c1              # results/c1/report.md
```

After a change to Lathe, run its arm alone against the baseline already measured, since the baseline does not depend on Lathe:

```
python3 -I dev/bench/campaign.py start c2 --arms lathe --baseline-from c1 --server <fixed> --expected-version <its version>
python3 -I dev/bench/report.py c2 --compare c1   # adds the Lathe arm of c1 beside c2's, task by task
```

`--server` names a directory under `~/.cache/lathe/servers`; each Lathe run's log must show that version, and the server's git sha is recorded per run, so a fix mid-campaign shows as a second build in the status and `report.py --build <sha>` counts one build only.
Runs, transcripts, server logs and diffs stay under `results/<name>/` and are not committed (they carry local paths); curated summaries (`results/*.md`) are.

## Files

| File | Role |
|---|---|
| `campaign.py` | plans, runs, resumes and stops a campaign; preflight |
| `agent.py` | one headless agent run and the metrics read from its transcript |
| `scoring.py` | the verdict on the agent's work: sites, compile, hidden tests, answers |
| `checks.py` | stop, retry or go on |
| `status.py` | the campaign's state, also written to `results/<name>/status.md` |
| `report.py` | the paired result |
| `gold.py` | gold sets from javac |
| `benchlib.py` | tasks, repositories, JDK, Maven, git and diffs |
