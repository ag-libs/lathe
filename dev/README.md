# Lathe — Dev Tooling

Scripts for building and testing the server locally against real projects.
All files live in `dev/` and are never shipped with the distribution.

---

## Scripts

| File | Purpose |
|---|---|
| `nvim.sh` | Build server + open Neovim with Lathe attached |
| `check-nvim.sh` | Headless Neovim smoke check for the Lathe runtime |
| `coverage.py` | One coverage report of all modules, unit tests and invoker fixtures together, after `mvn verify -Pcoverage` (see the script's header) |
| `indent-corpus.sh` | How often the Neovim indenter disagrees with a formatter on already formatted files (default: this repo's sources, google-java-format), grouped by construct with examples; `LATHE_NVIM_RUNTIME` compares another indenter |
| *(moved)* | The neotest end-to-end check now lives in `lathe-neovim/test/e2e/` and runs in the build (below) |
| `debug-e2e.sh` | Headless end-to-end check of the debug attach flow (DAP over JDWP) against a live server + real replay |
| `debug_probe.py` | Raw DAP client the debug harness drives (launch → attach → breakpoint → inspect → resume) |
| `lsp.py` | Python LSP client library (`LspClient` base + `LatheClient` preset) and CLI diagnostics tool |
| `jdtls.py` | `JdtlsClient` preset — runs Eclipse jdtls on Corretto 25 for differential testing |
| `jdtls_diff.py` | Differential tester — drives Lathe and jdtls over identical probes, reports divergences |
| `lsp-bench/` | Lathe and jdtls benchmark: the pre-registered projects, queries and metrics (`README.md`); `setup.sh`, then `bench.py <project> --group start|errors|changes` (`--prime` first), one session each, writes `results/<run>/report.md`; `report.py --headline` sums up the sessions; `pick.py` applies the position rules |
| `explore.py` | Interactive LSP shell — explore any file like an engineer would |
| `mcp.py` | Minimal MCP stdio client (`McpClient`) and CLI for the Lathe MCP server |
| `mcp_battery.py` | MCP release battery on a real workspace: every tool, tools agreeing with each other, a probe file of less common constructs, renames that keep what names mean, bad requests, server health |
| `mcp_consistency.py` | The battery's checks that two tools agree about one symbol, and the parsers for MCP answers |
| `mcp_probe.py` | The battery's construct probe (`battery/*.java.tmpl`) and what each tool must answer on it |
| `release_check.py` | The battery on every clone found (plus staleness and scale on request), in one dated report |
| `mcp_staleness.py` | MCP answers after outside changes (file tools, git, a build) on a real workspace |
| `lsp_staleness.py` | The same outside changes seen by an editor session, polled up to a deadline |
| `mixed_staleness.py` | An editor and an MCP session on one workspace at once (EqualsVerifier) |
| `verify_scale.py` | `verify_change` on a type with ~300 callers: time, files checked, server memory (Helidon) |
| `dogfood.py` | How Lathe's MCP tools did in your own Claude Code sessions (`~/.claude/projects`, or `--transcripts` for the benchmark's): adoption beside code searches and builds; value signals (errors `verify_change` caught before a build, clean answers a build confirmed, `run_test` and `verify_change` time beside the median build, outlines that spared a file read, `rename_symbol` edits); missed fits (`spotless:apply`, a Maven run of named tests, a sed rename); incidents to read (Lathe errors, a search right after a Lathe answer about the same name, diagnostics the next build contradicts); `--shadow` sets `find_references` counts beside `git grep -w`. The report quotes private paths: keep it out of the repo |
| `agent_task.py` | A realistic agent task through MCP only, printing every answer for review (Dropwizard) |
| `editor-smoke.sh` | Headless editor smoke on real workspaces, in your own Neovim config |

---

## jdtls_diff.py — differential testing against jdtls

Drives Lathe and Eclipse jdtls over identical probe points on the same project and reports where they
disagree, as triage candidates for the [gap logs](../docs/gaps/gaps.md). Design and rationale:
[lathe-jdtls-differential-testing.md](../docs/done/lathe-jdtls-differential-testing.md).

```bash
# Whole capability surface on one or more files (or a directory):
python3 dev/jdtls_diff.py path/to/File.java
python3 dev/jdtls_diff.py --methods hover,references,rename path/to/File.java
python3 dev/jdtls_diff.py --out dev/jdtls-diff-report.md --max-files 6 path/to/src/main/java/pkg
```

Requirements and behaviour:

- **jdtls** on `PATH` (or `JDTLS_LAUNCHER`), run on **Corretto 25** (`JDTLS_JAVA_HOME`, default
  `/opt/amazon-corretto-25.0.0.36.2-linux-x64`) — jdtls 1.51 cannot run on JDK 26.
- Self-contained coexistence: `JdtlsClient` passes `-Dlathe.disabled=true` as a jdtls-only JVM arg, so
  jdtls imports a plain-`javac` build path even on a Lathe-enabled repo, with no project change.
- First run per workspace imports the project into a cached jdtls `-data` dir (`~/.cache/jdtls-diff/…`);
  later runs reuse it and start in seconds.
- Output: a categorised markdown report — per-capability agreement table plus `lathe_missing` / `differ`
  gap candidates, with a known-difference allowlist for deliberate divergences.

---

## The neotest end-to-end check (moved to `lathe-neovim/test/e2e/`)

Drives the real neotest adapter (`lathe.neotest`) through a headless Neovim against a live Lathe
server and a real replay run over the built `multi-module` invoker fixture — discovery, run, and
per-test results as a user would drive them. It is the red/green signal the
[neotest experience spec](../docs/done/lathe-neotest-experience.md) is written against; each
assertion names the acceptance-criterion id (D1, D3, R1, R3, …) it covers, and known gaps are
printed as `pend` rather than failing until the behaviour is built.

It runs in `lathe-neovim`'s `integration-test` phase, after the headless specs, so CI runs it on
the rows that install Neovim. By hand:

```bash
# one-time: build the fixture so .lathe/ and the launcher cache exist
mvn verify -pl '!lathe-neovim,!lathe-vscode' -Dmaven.test.skip.exec=true -Dinvoker.test=setup-support,multi-module

lathe-neovim/test/e2e/run-e2e.sh
```

It clones `neotest`, `nvim-nio` and `plenary.nvim` at the commits `lathe-neovim/test/e2e/plugins.txt`
pins, into `lathe-neovim/target/`. The driver is `lathe-neovim/test/e2e/driver.lua`; it reuses
`spec_helper.lua` from the plugin's Neovim spec suite.

---

## debug-e2e.sh — end-to-end debug attach harness

Drives the whole debug flow with no editor and no human — the automatable Phase 1 GO/NO-GO for
[debug support](../docs/done/lathe-debug-support.md). It asks the live server to
`lathe.debug.test` a captured test (launched suspended under a JDWP agent, with an in-process DAP
host), then `debug_probe.py` speaks raw DAP to that host exactly as nvim-dap would —
`initialize → attach → setBreakpoints → configurationDone → stopped → stackTrace/scopes/variables →
continue → terminated` — and asserts the breakpoint stops on the expected line, inspects the frame,
and resumes green.

```bash
# builds the server (debug adds jars to the module path) and the multi-module fixture, then probes
./dev/debug-e2e.sh

# reuse an already-built fixture (skip the mvn build)
SKIP_BUILD=1 ./dev/debug-e2e.sh
```

By default it breakpoints `HelloTest.java:16` in the public `multi-module` invoker fixture. A
different workspace/file can be probed by passing them through (e.g. a local project):

```bash
./dev/debug-e2e.sh /abs/workspace /abs/workspace/.../SomeTest.java 42 methodName
```

Only `python3` is required — no Neovim, no nvim-dap. On failure it prints the server-side debug log
(the DAP host and source-lookup path) to show the cause. Because debug puts the java-debug jars on
the server's module path, the fixture's launcher must come from a freshly installed server, so the
harness builds by default; `SKIP_BUILD=1` reuses whatever is already built.

---

## Release smoke on real workspaces — release_check.py, mcp_battery.py, editor-smoke.sh

Batteries for checking a server version against Dropwizard, EqualsVerifier and Helidon clones before
a release.
Sync each workspace with the version under test first: set its `lathe-maven-extension` to that version
and run `mvn process-test-classes` (Helidon's HEAD needs JDK 27, Dropwizard JDK 25).
A local candidate's Lathe jars are unsigned, which Dropwizard's PGP check refuses: sync it with `-Dpgpverify.skip=true`.
`--staleness` runs each workspace's probe, sync included, on the JDK it recorded and, for Dropwizard, with `MAVEN_ARGS` turning that check off (read by Maven 3.9 and later); the report says so under Notes.
`mcp_battery.py`'s two `run_test` checks also need a captured test launch: run its test module once
with `.lathe/lathe-sync.sh --tests <module>` (or `mvn test` on one test class); without it they SKIP.

```bash
# All MCP checks on every clone found under ~/git, one report in dev/reports/
python3 -I dev/release_check.py ~/git --expect-version 0.2.2            # add --staleness, --scale
#   --old-jdk /opt/amazon-corretto-21…: Dropwizard's battery again with the server on JDK 21, where
#   javac keeps type-use annotations in erasure (a bug class JDK 22+ hides)
#   --editor: the editor smoke below as one more run
# The report's table gives each run's pass/fail/known/now-passes/skip/warn/slower counts, its wall
# time and the machine's load (peak / mean); every NOW PASSES, KNOWN and SKIP is listed once.

# MCP battery on one workspace
python3 -I dev/mcp_battery.py ~/git/dropwizard dropwizard --expect-version 0.2.2

# Editor: navigation, references, completion while typing, diagnostics, format, dependency
# sources and neotest, driven inside your own Neovim config with this checkout's Lua client
dev/editor-smoke.sh ~/git                    # all three; or name some: ~/git helidon
```

The MCP battery runs the server the workspace was synced with (`.lathe/lathe-mcp-launcher.sh`;
`LATHE_MCP_LAUNCHER` overrides it) and refuses to run when that server, or the sync, is not the
`--expect-version`, or when a `.java` file in the clone has uncommitted edits.
The other MCP probes (`mcp.py`, `mcp_staleness.py`, `verify_scale.py`, `agent_task.py`, …) pick the
server the same way, so on a clone pinned to a release they run that release, not your checkout: set
`LATHE_MCP_LAUNCHER` to a `~/.cache/lathe/servers/<version>-SNAPSHOT/lathe-mcp-launcher.sh` to test a
server change.
It warns when the clone's HEAD is not the commit its expectations were written against (`pin` in
`CONFIGS`).
Keep each clone checked out at its pin (`git checkout <pin>`): after a pull the exact-count checks skip.
The battery, the staleness probe and `verify_scale.py` each lock their workspace (a second run on it
is refused), refuse to start over probe files a killed run left behind, and print the machine's load
(`LOAD 1m=… ncpu=…`) at start and end: a `SLOWER` or timing `WARN` taken with more than half the CPUs
busy is marked `(machine loaded)` and says more about the machine than the server.
It checks:

- **every tool**, with answers that must hold content (references in several modules, callers, a
  rename that edits several modules), and fails when the server lists a tool the battery has no check for;
- **the pinned commit's exact counts** of the symbol's references and callers and of the interface's
  implementations (`counts` in `CONFIGS`), which a search that drops files would change; skipped when
  HEAD is not the pin; and, on Dropwizard, an override's callers reached through its base method in an
  upstream module;
- **tools agreeing with each other** (`mcp_consistency.py`): every outline item resolves, an interface's
  implementations cover its method's, a method's override family, `analyze_change`'s modules, references
  leading back to their declaration (asked at each row's column), location lists without duplicates,
  every row with its column, a header that counts every row, and modules grouped;
- **a probe file** (`mcp_probe.py`, `battery/LatheProbe.java.tmpl`) copied into one module and deleted
  after: anonymous classes, enum constant bodies, lambdas, records, outgoing calls through `Type::new`, a
  file that stops compiling, `fix_imports` on a nested type and on a CRLF file, incoming calls of an
  override through its base method and not through a type it is not, hover modifiers, supertypes and an
  inherited doc, definition on a call no overload matches, and references to a method whose parameter
  carries a type-use annotation (only JDK 21 and older show that bug: `--old-jdk`); definition on `var` and on
  the `new` of `Type::new` must be refused with a reason, as MCP's position tools take a name (the editor
  navigates from both, which the editor smoke checks);
- **renames that keep what names mean** (`mcp_probe.RENAMES`): a parameter, lambda parameter or local
  renamed onto a field, a field onto a local, a method onto an overload, an enclosing method or a
  subclass method, a type onto a wildcard-imported name, and a method that captures another file's
  call. The reference count of each watched declaration must not move, or the rename must refuse with
  a reason that the use "would then" mean something else: a rename can still compile and change which
  declaration a use binds to;
- **bad requests** (missing file or argument, a position on whitespace, a file outside the workspace or
  reached through a symlink, an unknown tool), each answered with an error an agent can act on;
- **the server's health**: no `SEVERE` or stack trace in its log, an answer after a garbage line, and
  an exit when stdin closes.

Each check prints `PASS`, `FAIL`, `SKIP`, `KNOWN` (a wrong answer already in the gap log; the run still
passes) or `NOW PASSES` (a `KNOWN` one that is right now: drop its `known=` mark).
A `NOW PASSES` on a workspace check (not a `probe` one) can also mean that workspace does not hit the
gap — EqualsVerifier has no lambda implementing `Checker` — so confirm on the probe or another clone first.
A JSON report per workspace and version goes to `dev/reports/battery/`; a check more than twice as slow
(and 500 ms slower) as in the previous version's report is listed as `SLOWER`.
Every request times out after `LATHE_MCP_TIMEOUT` seconds (default 120).
`mcp_battery.py` restores every file it touched; the editor smoke never writes a file.

---

## Staleness after outside changes — mcp_staleness.py, lsp_staleness.py

Change a real workspace the way an agent's file tools, git or a build would, then check that every
answer reflects the disk: types added, renamed, moved and deleted (nested and secondary ones too),
a broken upstream file, a POM edit (live and while no server ran), a test resource added and
deleted, a test edited before `run_test`, a Helidon blueprint whose builder must be regenerated, a
build running meanwhile, two sessions, and a source-only branch switch.
They target the same Dropwizard, EqualsVerifier and Helidon clones as the release smoke above, and
restore every file they touch.

```bash
python3 -I dev/mcp_staleness.py ~/git/helidon helidon             # every scenario
python3 -I dev/mcp_staleness.py ~/git/dropwizard dropwizard add verify
LATHE_PROBE_OLD_REF=HEAD~150 python3 -I dev/mcp_staleness.py ~/git/dropwizard dropwizard branch
python3 -I dev/lsp_staleness.py ~/git/equalsverifier equalsverifier
```

The MCP probe asks each question once and, if the answer is wrong, again after 3 and 8 s, tagging
the failure `[LAG]` or `[NEVER]`; the LSP probe polls the diagnostics the server pushes for an open
file, as an editor shows them.

Three more look at agents' day-to-day use:

```bash
python3 -I dev/mixed_staleness.py ~/git/equalsverifier   # editor + agent: rename, saves, mass edit, undo
python3 -I dev/verify_scale.py ~/git/helidon             # verify_change on GenericType (~300 callers)
python3 -I dev/agent_task.py ~/git/dropwizard            # find, understand, rename, edit, verify, test, undo
```

`mixed_staleness.py` acts as Neovim does beside an agent: it reloads a buffer the agent rewrote and
saves its own edits, and checks both servers' logs for errors. `verify_scale.py` prints each call's
time, the server's memory, and the `[verify]` log lines. `agent_task.py` judges nothing: it prints every
answer in full, to read the way an agent would.

The dev clients (`mcp.py`, `lsp.py`) start servers with `LATHE_JVM_OPTS=-Xmx2g` unless the variable is
set: Lathe itself sets no heap limit.

---

## nvim.sh — interactive testing in a real editor

```bash
./dev/nvim.sh /home/ag-libs/git/helidon/scheduling/src/main/java/io/helidon/scheduling/Scheduling.java
```

On each launch it:
1. Builds `lathe-server` and its dependencies from source
2. Opens Neovim with the built classes (no installed JAR needed)
3. Starts the LSP server automatically on Java files

**Debug port** (attach a debugger):
```bash
LATHE_DEBUG_PORT=5005 ./dev/nvim.sh path/to/File.java
```

---

## check-nvim.sh — headless Neovim runtime smoke check

```bash
./dev/check-nvim.sh
```

The script uses `nvim` from `PATH`, starts it with `--clean --headless`,
loads the Lathe runtime for that process only,
and verifies Java Tree-sitter indentation for `module-info.java`.
It redirects Neovim cache and state writes into a temporary directory.

By default it checks the source runtime under `lathe-neovim/runtime`.
To check the runtime installed by `lathe:sync` into a workspace, point at that workspace's `.lathe/neovim`:

```bash
LATHE_NVIM_RUNTIME="/path/to/workspace/.lathe/neovim" ./dev/check-nvim.sh
```

If your Java parser is not under the common `nvim-treesitter` lazy path,
point the script at a runtime directory containing `parser/java.so`:

```bash
LATHE_NVIM_PARSER_RUNTIME="$HOME/.local/share/nvim/site/pack/plugins/start/nvim-treesitter" \
  ./dev/check-nvim.sh
```

---

## explore.py — interactive LSP shell

`explore.py` opens a single Java file in the Lathe server and drops into a
read-eval-print loop.  You interact with the file the same way a software
engineer would: look at the code, position the cursor at an interesting spot,
ask for completions or hover information, temporarily inject a new line to
see what the engine suggests there, then reset.

No probes are hard-coded.  The file and the questions are entirely up to you.

### Open-file limit

The server retains attributed javac analysis for recently used open files.
That cache is bounded by an LRU with a default cap of **100 open-document analyses**.
Evicted documents stay open; the next feature request recompiles that file and re-enters it into the LRU.

Scripted or agent-driven exploration should still avoid unbounded open sets on memory-constrained machines.
When the goal does not require accumulated open documents, prefer open/probe/close loops.
When stress-testing eviction, monitor heap/RSS and server logs with `LATHE_DEBUG=1`.

### Usage

**Interactive REPL**
```
python3 dev/explore.py path/to/File.java
```

**Single inline command** (remaining args are joined as one command line):
```
python3 dev/explore.py File.java complete after "handler.getServletContext()."
python3 dev/explore.py File.java hover "MongoClients"
python3 dev/explore.py File.java inject "MongoClients."
```

**Piped / sub-agent** (one command per stdin line, no prompt):
```
printf 'grep setAttribute\ncomplete after "handler.getServletContext()."\n' \
    | python3 dev/explore.py AbstractServerFactory.java
```

**External dependency or JDK cache source** (open a file outside the workspace,
but initialize Lathe with the real workspace):
```
python3 dev/explore.py --workspace /home/ag-libs/git/dropwizard \
    /home/ag-libs/.cache/lathe/deps/io.dropwizard.metrics/metrics-core/4.2.38/com/codahale/metrics/MetricRegistry.java
```

Use `--workspace` when the file being probed does not live under a `.lathe/`
directory, such as dependency or JDK sources extracted into the Lathe cache.

### Commands

| Command | What it does |
|---|---|
| `show [<line>]` | Print file with line numbers, centred on `<line>` (1-based) if given |
| `grep <pattern>` | Show every line containing `<pattern>` with its line number |
| `complete <line>:<col>` | Completions at the given 0-based position |
| `complete after <text>` | Find first occurrence of `<text>`, complete right after it |
| `accept <line>:<col> <selector>` | Select one completion item and show the accepted edit |
| `accept after <text> <selector>` | Accept a completion right after the first matching text |
| `accept inject <code> [at <line>] <selector>` | Inject a temporary line, accept one completion, and show the edit |
| `hover <line>:<col>` | Hover info (type, docs) at the given 0-based position |
| `hover <text>` | Hover info at the first occurrence of `<text>` |
| `sig <line>:<col>` | Signature help (overloads, active parameter) at the given 0-based position |
| `sig after <text>` | Find first occurrence of `<text>`, show signature help right after it |
| `definition <line>:<col>` | Definition site of the symbol (alias: `def`) |
| `declaration <line>:<col>` | Declaration site of the symbol (alias: `decl`) |
| `refs <line>:<col>` | Known call/use sites of the symbol (alias: `refs <text>`) |
| `refs <text>` | Find first occurrence of `<text>`, request references there |
| `impl <line>:<col>` | Concrete implementations of the type/method (alias: `implementation`, `impl <text>`) |
| `impl <text>` | Find first occurrence of `<text>`, request implementations there |
| `hierarchy <line>:<col>` | Full type hierarchy: item + supertypes + subtypes (alias: `hier`, `hierarchy <text>`) |
| `hierarchy <text>` | Find first occurrence of `<text>`, show its type hierarchy |
| `callers <line>:<col>` | Incoming callers of the method (alias: `callers <text>`) |
| `callers <text>` | Find first occurrence of `<text>`, show its incoming callers |
| `callees <line>:<col>` | Outgoing callees of the method (alias: `callees <text>`) |
| `callees <text>` | Find first occurrence of `<text>`, show its outgoing callees |
| `sym <query>` | Search the workspace type index for types matching `<query>` (prefix match) |
| `symbols` | Hierarchical document symbols for the open file (alias: `outline`) |
| `folds` | Folding ranges for the open file (alias: `folding`) |
| `diagnostics` | Compiler errors and warnings (alias: `diag`) |
| `runnables` | List discovered run targets (main methods, test methods/classes/packages), numbered for `run` |
| `run <index> [expect-exit <n>]` | Replay the runnable at `<index>` from captured `.lathe/` bytecode; prints `[BLOCKED]`/`[PASSED]`/`[FAILED]` |
| `inject <code> [at <line>]` | Insert a temporary line, complete at its end |
| `reset` | Discard injected content, restore original server view |
| `log [<n>]` | Last `<n>` relevant server log lines (default 20) |
| `help` | Print the command reference |
| `quit` / `exit` / `q` | End the session |

### Assertion qualifiers

Append to `complete`, `inject`, or `refs` commands to turn observation into a
pass/fail check.  Multiple qualifiers may be combined freely.

**Completion / injection assertions** (match against completion item labels):

| Qualifier | Meaning |
|---|---|
| `expect <label> [<label> …]` | Each label must appear as a prefix of at least one returned item |
| `min <n>` | At least `n` items must be returned |
| `max <n>` | At most `n` items may be returned |
| `filter <prefix>` | Every item's label must start with `prefix` (case-insensitive) |

**Reference assertions** (match against result file paths):

| Qualifier | Meaning |
|---|---|
| `expect <substr> [<substr> …]` | Each substring must appear in at least one result's file path |
| `min <n>` | At least `n` references required |
| `max <n>` | At most `n` references allowed |

On success the output line reads `[PASS]`.  On failure it reads `[FAIL]` with
a reason, and the process exits with code 1.  This makes assertions composable
in shell scripts.

```bash
# assert that setAttribute is offered after the chained call
python3 dev/explore.py AbstractServerFactory.java \
    complete after "handler.getServletContext()." expect setAttribute min 1

# assert that a member-access after injection surfaces the right factory method
python3 dev/explore.py MongoDbClient.java \
    inject "MongoClients." expect create min 1

# assert that a bare-dot with no receiver returns nothing
python3 dev/explore.py MongoDbClient.java \
    inject "." max 0

# assert that a public method has at least one cross-module reference
python3 dev/explore.py StringUtils.java refs "upper" min 1 expect "Main.java"

# assert that a private member has no references outside its file
python3 dev/explore.py StringUtils.java refs "StringUtils()" max 0

# pipe multiple reference checks in one server session
printf 'refs "upper" min 1 expect Main.java\nrefs "StringUtils()" max 0\n' \
    | python3 dev/explore.py StringUtils.java
```

### Probing code actions and refactorings end to end

`actions` lists the code actions for a selection, given the way an editor sends it: a caret
(`12:8`), a range (`12:8-14:23`), whole lines as Neovim's `V` sends them (`lines 13-15`, 1-based),
or the span of a text (`"a.trim()"`). `apply` then applies one of them to the live buffer, prints
the diff, and fails the probe if the server reports any error in the rewritten code, so a refactoring
that breaks the file is caught end to end. Like Neovim, the probe client supports `codeAction/resolve`:
an action listed without its edit (extract method, compile-checked by the server when resolved) is
resolved first, and a disabled answer fails the probe with its reason. `absent` asserts a refusal.

```bash
# extract method on an expression offers both actions, and the rewrite compiles
printf 'actions "a.trim().length() * 2" expect "Extract method"\napply "Extract method"\n' \
    | python3 dev/explore.py Service.java

# a line-wise selection finds the expression; a constant is not extracted into a method
python3 dev/explore.py Service.java actions lines 41-43 expect "Extract variable"
python3 dev/explore.py Service.java actions "1 + 2" absent "Extract method"

# statements, with copies elsewhere in the class replaced too (apply by index: titles hold quotes)
printf 'actions lines 196-197 expect "Extract method"\napply 1\n' \
    | python3 dev/explore.py Service.java
```

`expect` and `absent` match a title's start, so `expect "Extract method"` matches the replace-all title too.

The probe runs the installed `0.1.0-SNAPSHOT` server (see `lsp.py`), so install the checkout first.

### Probing accepted completion edits

`accept` inspects what selecting one completion item would do.
It prints the raw selected `CompletionItem`,
applies `textEdit` and `additionalTextEdits` in memory,
and marks the inferred post-accept cursor with `§`.

Selectors can be combined:

| Selector | Meaning |
|---|---|
| `label <label>` | Item label must equal `<label>` |
| `filter-text <text>` | Item `filterText` must equal `<text>` |
| `label-detail <detail>` | Item `labelDetails.detail` must equal `<detail>` |
| `detail-contains <text>` | Item `detail` must contain `<text>` |
| `index <n>` | Choose the nth item after filters, default `0` |

For `accept inject`,
the injected code may contain `§` to place the completion cursor before trailing text.
The marker is removed from the temporary content.

```bash
python3 dev/explore.py /path/to/File.java \
    accept inject 'LOGGER.de' at 63 filter-text debug label-detail '(String)'

python3 dev/explore.py /path/to/File.java \
    accept inject 'import static java.util.Collections.emptyL' at 43 label emptyList

python3 dev/explore.py /path/to/File.java \
    accept inject 'import static java.util.Collections.emptyL§;' at 43 label emptyList
```

### Probing find-references

`refs <text>` is the primary tool for exploring and verifying reference behaviour.
Position the cursor by naming a token — no need to know the exact line and column.
Reference searches display LSP work-done progress as candidates complete.

Long searches can be cancelled through either standard protocol route after a candidate threshold:

```bash
python3 dev/explore.py File.java refs String cancel-progress 100
python3 dev/explore.py File.java refs String cancel-request 100
```

Lifecycle probes verify bounded server exit during an active search:

```bash
python3 dev/explore.py File.java refs String shutdown-after 100
python3 dev/explore.py File.java refs String eof-after 100
```

After completion or cancellation, run `hover <text>` in the same interactive session to verify that the server remains responsive.

**What to probe:**

- **Public methods** — expect cross-module hits (`expect <filename>`), exact count (`min`/`max`)
- **Private members** — scope must not leave the file (`max 0`)
- **Package-private members** — scope must not leave the module
- **Imports** — the import statement itself should count as one reference
- **Enum constants** — `refs "CONSTANT_NAME"` should find all qualified uses
- **Annotations** — `refs "MyAnnotation"` should find annotation use sites
- **Overloaded methods** — two overloads must not bleed into each other

### Typical workflow

```
> grep getServletContext
    577      handler.getServletContext().setAttribute("org.eclipse.jetty.server.webapp...");

> complete after "handler.getServletContext()."
  completing after "handler.getServletContext()."  →  position 576:36
  ────────────────────────────────────────────────────────────────
  ...
  >>> 577    handler.getServletContext().setAttribute("org.eclipse.jetty.server...
  ────────────────────────────────────────────────────────────────
  28 item(s):
    setAttribute  [Method]  void
    getAttribute  [Method]  Object
    ...

> hover "getServletContext"
  found "getServletContext" at 576:11
  javax.servlet.ServletContext Handler.getServletContext()

> inject "MongoClients."
  injected at line 101:  "        MongoClients."
  completing at 100:20
  ────────────────────────────────────────────────────────────────
  3 item(s):
    create  [Method]  MongoClient
    createWithCustomClass  [Method]  MongoClient
    ...

> reset
  reset to original content

> quit
```

### Columns are 0-based

`complete` and `hover` take **0-based** line and column numbers, matching the
LSP wire protocol and the coordinates logged by the Lathe server.  `show` and
`grep` report **1-based** line numbers (as editors do).  `complete after <text>`
and `hover <text>` handle the conversion automatically.

---

## lsp.py — LSP client library

`lsp.py` is the shared foundation for `explore.py` and ad-hoc probes.
It handles work-done progress and wraps the Lathe server process in synchronous and cancellable asynchronous APIs.

There is intentionally no Python test suite for `dev/`.
These scripts are developer tools, not part of the Maven build or release gate.
When changing them, validate the affected path with direct commands against a real workspace.

Useful manual validations:

```bash
python3 -m py_compile dev/lsp.py dev/explore.py

LATHE_TIMEOUT=90 python3 dev/explore.py File.java refs Symbol cancel-progress 100
LATHE_TIMEOUT=90 python3 dev/explore.py File.java refs Symbol cancel-request 100
LATHE_TIMEOUT=90 python3 dev/explore.py File.java refs Symbol shutdown-after 100
LATHE_TIMEOUT=90 python3 dev/explore.py File.java refs Symbol eof-after 100
```

These probes cover progress parsing, progress-token cancellation, `$/cancelRequest` cancellation,
bounded shutdown, EOF handling, and post-cancellation responsiveness.
They do not launch Neovim and they are not a replacement for Java-side LSP request tests.

### CLI — print diagnostics for a file

```bash
python3 dev/lsp.py path/to/Foo.java
python3 dev/lsp.py path/to/Foo.java:42:10   # also prints hover at line 42, col 10 (1-based)
python3 dev/lsp.py --workspace /home/ag-libs/git/dropwizard \
    /home/ag-libs/.cache/lathe/jdks/corretto-25.0.0.36.2/java.base/java/lang/String.java
```

### Importable `LatheClient`

```python
import sys; sys.path.insert(0, "/home/ag-libs/git/lathe/dev")
from lsp import LatheClient, find_workspace_root
from pathlib import Path

file = Path("/home/ag-libs/git/helidon/.../Scheduling.java")
with LatheClient.start(find_workspace_root(file)) as c:
    diags    = c.open(file)
    items    = c.completion(file, line=10, col=5)   # 0-based
    hover    = c.hover(file, line=10, col=5)
    sig      = c.signature_help(file, line=10, col=5)
    defs     = c.definition(file, line=10, col=5)
    decl     = c.declaration(file, line=10, col=5)
    refs     = c.references(file, line=10, col=5)
    impls    = c.implementation(file, line=10, col=5)
    hier     = c.prepare_type_hierarchy(file, line=10, col=5)
    supers   = c.type_hierarchy_supertypes(hier[0]) if hier else []
    subs     = c.type_hierarchy_subtypes(hier[0]) if hier else []
    chier    = c.prepare_call_hierarchy(file, line=10, col=5)
    incoming = c.call_hierarchy_incoming(chier[0]) if chier else []
    outgoing = c.call_hierarchy_outgoing(chier[0]) if chier else []
    fmt      = c.formatting(file)
    symbols  = c.document_symbols(file)
    folds    = c.folding_ranges(file)
    wsym     = c.workspace_symbol("MyClass")
    runnable = c.runnables(file)                     # discover test/main targets
    outcome  = c.run_test("module-rel", "METHOD", "com.example.FooTest#bar()")
    diags    = c.save(file)                          # trigger re-analysis
```

### Environment variables

| Variable | Default | Effect |
|---|---|---|
| `LATHE_DEBUG` | off | Set to `1` for verbose server logs on stderr |
| `LATHE_TIMEOUT` | `15` | Per-request timeout in seconds |

### Prerequisite: build the server

```bash
mvn install -pl lathe-server -am -DskipTests
```

Or run `./dev/nvim.sh` once — it builds automatically.
