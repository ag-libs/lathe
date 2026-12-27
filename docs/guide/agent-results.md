# What Lathe changes for a coding agent

We ran the same coding agent on real Java work in public projects, once with grep and the build alone and once with Lathe's MCP server added, and compared the results.

In short:

- **The same correctness.** Every task was judged by the compiler or by the project's own tests, never by Lathe, and both setups got the same results.
- **Refactoring across a large codebase: minutes instead of tens of minutes.** Renaming one overload among several, or adding a method to every implementation of an interface, took the agent a fifth of the time or less with Lathe, at about 10% lower cost.
- **Everyday small fixes: about the same.** On five real one-module bug fixes, the agent with Lathe cost 1% more and took about as long.
- **Tests without a build.** The agent runs all tests of one or more modules in one call, 1.5 to 1.9 times as fast as Maven on three projects that were already compiled.

So you can install Lathe and leave it on: it pays off on cross-module changes and does not get in the way of small ones.

## How it was measured

- **Agent:** Claude Code `2.1.346` in headless mode on Sonnet, a new session and a fresh git worktree for every run.
- **Two setups, one difference:** both had the same tools (shell, grep, Maven, file edits); the second also had Lathe's MCP server.
  The prompt was the same and never mentioned Lathe: whether the agent used it was up to the agent.
- **Projects:** [Gson](https://github.com/google/gson), [Dropwizard](https://github.com/dropwizard/dropwizard), [Spring PetClinic](https://github.com/spring-projects/spring-petclinic) and [Helidon](https://github.com/helidon-io/helidon), set up with Lathe as this guide describes: synced, with test launches captured by the first build.
- **Correct** means the change compiles and touches exactly the call sites javac names (for a rename), or passes the tests the project's own pull request added (for a real fix).
- **Repeats:** every task ran 4 or 5 times in each setup; the numbers are medians, and a ratio is Lathe's median divided by grep's.
- **Lathe:** development builds from before `0.4.2`, with the fixes the runs found; the runs were not repeated on later versions.

## Refactoring across a codebase

| Task | Project | Time, grep → Lathe |
| --- | --- | --- |
| Rename `JsonWriter.value(long)`, one of six `value` overloads | Gson | 27m17s → 1m33s |
| Rename `JsonWriter.value(Number)` | Gson | 16m49s → 38s |
| Rename `register(Class)` beside `register(Object)` | Dropwizard | 8m48s → 32s |
| Add a method to every `ViewRenderer` implementation | Dropwizard | 4m37s → 36s |
| The same, as three commits that must each build | Dropwizard | 9m12s → 1m01s |

Every run in both setups was correct.
Across the refactoring tasks of each round (the geometric mean of the per-task ratios), the agent with Lathe cost 0.89 to 0.90 times as much and took 0.18 to 0.19 times as long.

Without Lathe, the agent finds the call sites grep cannot tell apart by building the project again and again; on Gson one `mvn verify` took 5 to 10 minutes (plain serial Maven: a faster build narrows the gap, it does not close it).
With Lathe, it finds them and checks its edit with `verify_change` and `run_test`, in seconds.
It makes more calls for that: Claude Code counts about 1.5 times as many turns, though only 1.1 to 1.3 times as many requests to the model, and they are short ones, so the cost does not grow.

## Everyday small fixes

Five merged Helidon pull requests, each a bug fix in one module, replayed from the commit before them and judged by the tests the pull request added:

| Fix | Cost, Lathe ÷ grep | Time, Lathe ÷ grep |
| --- | --- | --- |
| `HttpToken` accepts only ASCII token characters | 1.06 | 1.18 |
| `ReadOnlyArrayData` reads stay inside its range | 1.05 | 1.22 |
| WebClient security sets the request's transport | 1.04 | 0.92 |
| Static content answers `Range` requests correctly | 1.08 | 1.00 |
| OIDC redirects keep the endpoint's own query | 0.86 | 0.63 |
| **All five** | **1.01** (0.93 to 1.07) | **0.97** (0.77 to 1.17) |

The last row is the geometric mean of the five, with a 95% interval over the tasks.
All 40 runs were correct.
These fixes take the agent 5 to 17 turns and about two minutes or less either way.
With Lathe it adds a few turns (it loads Lathe's tools and checks its edit), but `run_test` replaces a slower Maven test run, so cost stays where it was; time moves either way by a few seconds, within the noise.

## Running tests

`run_test` runs a method, a class, a package, or all tests of the modules the agent names.
It starts the tests with the settings your build recorded, on the classes Lathe compiled, so there is no build to wait for.
When a test fails, the result gives the causes of the failure and the lines in your project's code it came from.

These are the times for all tests of a project, without an agent:

| Project | Tests | Maven | Lathe, first run | Lathe, next run |
| --- | --- | --- | --- | --- |
| Gson | 4,998 | 10.5 s | 6.7 s | 3.9 s |
| [EqualsVerifier](https://github.com/jqno/equalsverifier) | 1,456 | 23.5 s | 15.5 s | 13.7 s |
| Dropwizard | 2,101 | 307 s | 161 s | 157 s |

The first run includes starting Lathe; the next one is in the same session.
Maven is a serial `mvn -o test` on Maven 3.10.3 after a full build, with the build cache off; in Dropwizard it compiled a few modules again on every run.
The numbers are medians of four runs, two for Dropwizard, on one laptop, with a build of the code after `0.4.2`.
In Gson and EqualsVerifier, Lathe and Maven gave the same results.
In Dropwizard, four tests failed only in Lathe, because they need environment variables the build sets (see below), and two modules differed in how many tests counted as skipped.

## Where Lathe does not help

- **Tests that need more of the build's setup.** Lathe does not yet pass on environment variables set in the build file, and runs a module's test classes in one JVM even where the build starts one for each class.
  A package or module run also includes tests the build leaves out by tag.
  So a few tests that pass in the build, or that it skips, can fail in Lathe: run those with the build.
  [What Lathe records, and its limits](test-capture.md#requirements-and-current-limits)
- **A question one grep answers.** For a distinctive name in a small project, both setups give the same answer, and the agent with Lathe paid up to 1.4 times as much for it on Spring PetClinic.
- **A workspace out of sync.** In a checkout whose build files changed since the last sync, Lathe asks for a sync before it checks an edit; in a module whose tests the build never ran, `run_test` asks for a capture first.
  Each costs the agent a detour of a few turns.
  Run the [first build](../../README.md#set-up-a-project), and a sync after build-file changes, and the agent does not meet them.

## Limits

- One agent and one model: Claude Code on Sonnet.
- Public open-source projects; your codebase may differ.
- Tasks that a compile or a test can check.
  Mistakes that nothing catches, where Lathe's exact answers should matter most, are not measured yet.
- Larger features spread over several modules were tried on three Helidon pull requests, too few runs to report.

The full method and per-task results are in the benchmark reports: [refactoring, first round](../../dev/reports/mcp-value-2026-12-12.md), [refactoring, second round](../../dev/reports/mcp-value-2026-12-13.md) and [everyday fixes](../../dev/reports/mcp-value-2026-12-13-c5.md).
