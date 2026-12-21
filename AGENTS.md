# Lathe — AI Agent Guide

## Design Documents

Design documents live in `docs/`.

Before making non-trivial changes, read the relevant design document first:

- Overall design: `docs/lathe-design.md`
- Roadmap: `docs/roadmap.md`

### Documentation map

Which file answers which question:

- **Behavior / how-to** (user-facing) → `README.md` (short landing page; keep it short) and
  `docs/guide/` (`features.md`, the editor-agnostic feature reference; `how-it-works.md`,
  `installation.md`, `maven.md`, `gradle.md`, `run-configuration.md`, `test-capture.md`, `troubleshooting.md`, `ai-agents.md`, `agent-results.md`,
  `openjdk.md`, and per-editor cheatsheets under `editors/`, e.g. `editors/neovim.md`).
- **Design / why** → `docs/design-index.md`, then the specific design doc under `docs/planned/`
  or `docs/done/`.
- **What's implemented** → `docs/status.md`.
- **Active work items** (authoritative, by ID) → `docs/gaps/gaps.md`.

## Working style

- **CRITICAL**: If a change touches multiple classes, changes a public API, or introduces a new
  abstraction, you **MUST STOP**. You are forbidden from writing code until you output a structured
  design summary and explicitly wait for the user to reply "Approved".
- **NEVER** run `git commit` or `git push` autonomously. You MUST show the `git diff` and wait for
  user authorization.
- **Ask before coding when in doubt** — if the approach is unclear or multiple valid designs exist,
  present the options and ask the user to choose before writing any code.
- **One gap per pull request** — every PR is reviewed by hand.
  A PR resolves one gap from `docs/gaps/gaps.md` and names it in the title or first line (`Fixes MC-41`).
  A gap sized `L` is split into several PRs, each a reviewable step (`Part of FR-029, 1 of 3`).
  Only gap-registry bookkeeping (triage, deferrals) may cover several gaps in one PR.
  Work with no gap gets one filed first, or is a trivial `chore:` or `docs:` PR.
- **Commits within a PR** — a PR may have several commits.
  Each builds, passes its tests, and has its own message; a preparatory refactor comes first, then the change.
  Fold review feedback into the commit it corrects (`git commit --fixup`, `git rebase --autosquash`); never push an "Address review" commit.
  PRs are merged with a merge commit, so the commits stay as written.
- **Commit messages** follow Conventional Commits and the 50/72 rule.
    * Subject: `type(scope): imperative summary`, lowercase after the colon, at most 50 characters (72 is the hard limit), no trailing period.
    * Types: `fix` only for a bug a user would notice; otherwise `feat`, `refactor`, `test`, `docs`, `perf`, `build`, `ci`, or `chore`.
    * Scope: the module without its `lathe-` prefix (`mcp`, `server`, `analysis`, `gradle`), or `gaps` for gap-registry edits; omit it for a change across many modules.
    * Body: wrapped at 72 columns (`git log` does not reflow); the problem first, then the fix and why it is right, in short plain sentences.
      Test results go in the PR description, not the commit.
    * Trailers: `Refs: MC-41` for the gap.
- **Short PR descriptions** — the description is what the reviewer reads first, so a human takes it in at a glance.
  Plain prose, no headings, no template, at most about 100 words:
    * the gap on the first line when there is one (`Fixes MC-41`);
    * the problem as a user or agent meets it, in one or two sentences, with one concrete example;
    * the fix and why it is right, in one or two sentences;
    * how it was checked, in one sentence, only when the tests in the diff do not show it.
  Leave out what the diff, the commits or the gap entry already hold: class and method names, alternatives not taken, trade-offs worth a design note, test commands, rebase notes, review history.
  Those belong in the commit message body or the gap's resolution.
- **No backward compatibility requirement** — the tool has no external adopters yet; schema changes,
  format changes, and API changes may break existing files without migration support.
- **Public repo — genericize private-workspace identifiers** — never commit real paths, packages,
  project/module, or class/field names from a private codebase used for validation; use neutral
  placeholders (`com.example.app`, `AppServer`). Public OSS codebases (Helidon, Dropwizard) may be
  named.

---

## Modules

| Module               | Role                                                                                                                                                             |
|----------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `lathe-core`         | What several modules share (layout, flags, schema records, file helpers); depends only on Gson and ValidCheck; has `module-info.java`; shaded into `lathe-junit` |
| `lathe-junit`        | Test-capture JUnit Platform listener that records the Surefire fork launch inside the fork                                                                       |
| `lathe-junit-legacy` | `lathe-junit`'s capture provider for Surefire before 3.0.0-M5, compiled against that `surefire-api`; packed into `lathe-junit`, never published                    |
| `lathe-test-runner`  | Standalone runner that replays captured tests and main methods outside the build                                                                                 |
| `lathe-compiler`     | Plexus compiler SPI (`hint=lathe`)                                                                                                                               |
| `lathe-install`      | Build-neutral sync code for every front-end (server install, launchers, sync script); no build-tool API: resolves jars through its `ArtifactResolver` interface |
| `lathe-install-maven`| Maven's `ArtifactResolver` (Aether, the build's own repository session), shared by the Maven and OpenJDK plugins                                                |
| `lathe-maven-plugin` | `lathe:init` (auto-bound to `initialize`, creates `.lathe/`) and `lathe:sync` (auto-bound to `process-test-classes`) Mojos; owns Maven invoker integration tests |
| `lathe-maven-extension`| Maven build extension that injects the Lathe build wiring (compiler, sync, capture) in memory                                                                  |
| `lathe-openjdk-maven-plugin`| `sync` goal for the OpenJDK build: reads its per-module compile descriptors and writes an OpenJDK-native `.lathe/`                                        |
| `lathe-analysis`     | javac-backed analysis (`io.github.aglibs.lathe.analysis`): what the server's features compute from a compile; no session state; JPMS, multi-release jar        |
| `lathe-server`       | LSP server; reads the `.lathe/` files the build front-ends write; JPMS module; drives `lathe-analysis` from its module workers                                  |
| `lathe-mcp-server`   | MCP server exposing Lathe's code intelligence to AI coding agents; runs `lathe-server` in process                                                                |
| `lathe-it-support`   | Test-only helpers the invoker fixtures and the Gradle functional tests share (the real servers as a client starts them); never published                         |
| `lathe-neovim`       | Neovim client (Lua), source of truth mirrored to `ag-libs/lathe.nvim`; `mvn` runs its headless specs. No reactor-code dep.                                       |
| `lathe-vscode`       | VS Code extension (TypeScript); `frontend-maven-plugin` fetches Node and packages the `.vsix`. No reactor-code dep.                                              |
| `lathe-gradle-plugin`| Gradle plugin, built by Gradle: this `pom` module fills `target/lathe-repo` with the reactor-built jars and runs `gradle build` (TestKit fixtures) against it.   |

Build order: `lathe-core` → `lathe-junit-legacy` → `lathe-junit` → `lathe-test-runner` → `lathe-install` → `lathe-compiler` →
`lathe-analysis` → `lathe-server` → `lathe-mcp-server` → `lathe-it-support` → `lathe-maven-extension` → `lathe-install-maven` →
`lathe-maven-plugin` → `lathe-openjdk-maven-plugin` → `lathe-neovim` → `lathe-vscode` →
`lathe-gradle-plugin` (listed last).

`lathe-compiler`, `lathe-maven-plugin`, `lathe-analysis` and `lathe-server` use `lathe-core` for shared
layout and property-file helpers.

- `groupId`: `io.github.ag-libs`
- Package root: `io.github.aglibs.lathe`
- Java 17: `<maven.compiler.release>17</maven.compiler.release>` — Lathe runs on JDK 17+; building it needs
  JDK 21+ (see the next point). Java 18+ APIs and syntax are not available.
- javac API newer than Java 17 lives **only** in `lathe-analysis/src/main/java21`, behind `CompilerTrees`
  (a JDK 17 base version plus a JDK 21 version in the multi-release jar's `META-INF/versions/21`).
  Everything else stays version-neutral; a new JDK-specific check is one more method there.
- `lathe-analysis` never reaches into `lathe-server`; the compiler enforces it. Shared test helpers
  (`TestJavac`, `TempSourceCompiler`, `JavacCrashFixtures`, `LoggingConfig`) live in its
  `io.github.aglibs.lathe.analysis.testing` package, which its test-jar carries to `lathe-server`'s tests.
- `lathe-analysis` exports only its root package, the API the server calls. `completion` and `refactor` (the
  code-action providers) are not exported, and `internal` holds what more than one of them shares, so a
  helper they need is public there without widening the API.
- Repo root: this directory

---

## Build commands

```bash
mvn install -DskipTests                                          # build and install all modules
mvn verify -pl lathe-maven-plugin                                # all test layers (unit + invoker)
mvn verify -pl '!lathe-neovim,!lathe-vscode' -Dmaven.test.skip.exec=true  # invoker integration tests only (skipTests would skip them too)
mvn verify -pl lathe-maven-plugin -Dinvoker.test=setup-support,multi-module    # one specific invoker project
mvn verify -pl lathe-junit,lathe-gradle-plugin -am               # the Gradle plugin and its TestKit fixtures
```

The Gradle plugin's fixtures load the `lathe-junit` this build makes, which reaches them as an
`extraArtifact`, not a dependency (the extension pins every `lathe-junit` dependency to its own version):
name `lathe-junit` beside `lathe-gradle-plugin` in a `-pl` build, or the fixtures get an older jar.

The two `-pl lathe-maven-plugin` commands take the Lathe jars the fixtures need (`extraArtifacts`) from
`~/.m2`, so run `mvn install -DskipTests` first; the reactor-wide command builds them itself.

`lathe-gradle-plugin` runs `gradle` from the PATH (Gradle 9.8.2, no wrapper); `-Dlathe.gradle.home=<dir>`
runs `<dir>/bin/gradle` instead, and `-Dlathe.gradle.skip=true` skips it.
`-Dlathe.gradle.fixturesHome=<dir>` runs its TestKit fixtures on another Gradle (and
`-Dlathe.gradle.fixturesJavaHome=<dir>` on another JDK), as CI's older-Gradle jobs do.

A jar's `Lathe-Git-Commit` (and the server's startup `git=`) comes from git-commit-id, which in a linked worktree reads the main checkout's HEAD, not the worktree's: build anything whose label matters (a release, a build a report names) from the main checkout, or check a worktree build by its classes.

## Test projects

**dropwizard** (`~/git/dropwizard`) — used to test lathe end-to-end with a large real-world
codebase.
Requires Java 25 (Corretto 25); set `JAVA_HOME=/opt/amazon-corretto-25.0.0.36.2-linux-x64` before
building.
Run `mvn process-test-classes` to trigger `lathe:sync` and verify the launcher and workspace
manifest.

**helidon** (`../helidon` or `~/git/helidon`) — another large real-world codebase used for
end-to-end testing and validation. Run `mvn process-test-classes` similarly to trigger
synchronization.

`spotless:check` runs on `verify` — run `spotless:apply` to fix formatting before committing.
After a large Java change, agents may run `mvn spotless:apply` before tests to normalize formatting.

### Development overrides (dogfooding lathe on lathe)

The lathe repo enables its own `lathe-maven-extension` in the root `pom.xml`, so Neovim selects the
**published** server pinned by that extension version — not your working tree. A `lathe-server`
or Lua-client edit is invisible in the editor until you override:

- `LATHE_SERVER_DIR` — point the Neovim launcher at a working-tree server build. By default the client
  resolves `<root>/.lathe/lathe-launcher.sh`, the published version this repo pins; set this to a
  `~/.cache/lathe/servers/<version>-SNAPSHOT` dir to run the checkout instead.
- `LATHE_NVIM_DIR` — point at the working-tree Lua client (the client is otherwise the standalone
  `ag-libs/lathe.nvim` plugin, so working-tree Lua edits are invisible without this override).
- `LATHE_DEBUG=1` — `FINE`-level server logging.

To verify server changes **without** the editor (launcher-independent), run `dev/explore.py` or Maven
against the `multi-module` invoker workspace — both use the checkout build directly.

---

## Coding style

- **Java formatting**: Google Java Format via Spotless.
- **CRITICAL WORKFLOW**: Immediately after you modify ANY `.java` file, you **MUST** execute
  `mvn spotless:apply` in the terminal to normalize the formatting. **DO NOT** end your turn or
  present the code to the user until Spotless has successfully run.
- **Records**: Use `record` for all value types (params, results, entries, config objects). **ALL
  records MUST have a compact constructor** (e.g., `public MyRecord { ... }`) that implements
  invariants and validates parameters (e.g. using `ValidCheck.check()`).
- **Variables (`var` vs Types)**:
    * **NEVER** write `final Type x = new X()` — **MUST** use `var` for all constructor calls
      and array creation, even when the declared type would be a supertype.
    * **MUST** use `var` when the return type name appears literally in the method name
      (`getSourcePositions`, `offsetToPosition`, `toPath`, `toString`) or the method is a
      same-class factory (`Stopwatch.start()`, `Trees.instance()`).
    * **NEVER** use `var` for cross-class factory/utility methods, map/collection accessors,
      or any stream terminal — **MUST** write the explicit type (`List<T>`, `Map<K,V>`, `Set<T>`).
    * **NEVER** omit `final` on local variables, parameters, or fields unless the variable is
      explicitly reassigned.
- **KISS & Architecture**:
    * **NEVER** introduce Interfaces for classes that only have a single implementation.
    * **NEVER** introduce Design Patterns (Factories, Builders, Strategies) unless explicitly
      requested.
    * **NEVER** nest `if/else` statements more than 2 levels deep. You **MUST** use early returns (
      guard clauses).
    * **NEVER** hardcode directory names, file names, or shared configuration keys. A name more
      than one module reads **MUST** be a constant in `LatheLayout.java` or `LatheFlags.java`; one
      that a single module owns is a constant in that module.
    * **NEVER** put business logic directly inside Maven Mojo `execute()` methods.
    * **No ad hoc Java parsing:** LSP feature implementations **MUST NOT** parse Java code using
      regex, manual brace matching, string slicing, or custom token scanners. Java syntax and
      semantics must come from javac APIs and Lathe's existing analysis helpers. If incomplete editor
      text cannot be represented directly by javac, first prefer the existing sentinel/recovery
      pipeline. Any remaining text-level fallback must be narrowly scoped, covered by tests, and
      justified in the code.
- **DRY (Don't Repeat Yourself)**:
    * **The 3-Line Rule:** If you copy and paste a block of 3 or more lines (e.g. Future routing or
      telemetry logging) across more than 3 methods, you **MUST** extract that logic into a
      `private` helper method.
    * **Anti-Spaghetti Rule:** **NEVER** prematurely extract logic that is only used *once* into its
      own helper method.
- **Lambdas & Streams**:
    * **Prefer** extracting `{}` block-lambda bodies into a named `private` method passed via method
      reference — this applies especially to stream pipeline operations (`map`, `flatMap`, `filter`)
      and thread/executor factories, where the extracted name adds clarity.
      **Exception:** if the lambda closes over several local variables that would all become parameters
      of the extracted method, an inline block body is acceptable — the added parameter list
      would obscure rather than clarify.
    * **NEVER** use Java Streams for operations that require mutable state, graph traversal, or
      side-effects. You **MUST** use explicit `for` or `while` loops.
- **Strict Utilities**:
    * **NEVER** use `System.currentTimeMillis()` or `System.nanoTime()`. You **MUST** use
      `Stopwatch`.
    * **NEVER** write raw `try-catch` blocks for simple IO closures if `IOUtil` can handle it.
    * **NEVER** write custom file-walking or path-manipulation logic in local classes. You **MUST**
      use `FileUtil`, or a file helper of the module that needs it: `lathe-core` holds only what
      several modules share, as it is shaded into the user's test fork.
- **Strings**:
    * **NEVER** use chained `+` concatenation for more than two parts. You **MUST** use
      `"%s.%s".formatted(...)`.
    * **DO NOT** use `StringBuilder` unless you are appending incrementally inside a loop.
- **General Rules**:
    * **NEVER** use `Optional<T>` as a class field or a method parameter. It **MUST ONLY** be used
      as a return type.
    * **NEVER** write comments that explain *WHAT* the code is doing. Only write comments if the
      *WHY* is highly unintuitive.
    * Always use `{}` braces on `if`/`else`, even for single-line bodies.
    * Always add a blank line after the closing `}` of any block statement (`if`, `for`, `while`, `try`, `switch`) when another statement follows, unless it is the last statement in an enclosing block.
    * **Immutable Collections**: Methods **MUST** return or produce immutable collections (
      `List.of`, `Map.copyOf`, etc.). Any collection passed into a `record` constructor **MUST** be
      defensively copied to an immutable version inside the compact constructor (e.g.,
      `this.items = List.copyOf(items)`).
    * No nullable annotations (`@Nullable`, `@NonNull`).
- **Portability (Linux, macOS, Windows)** — no tool enforces these; follow them by convention
  (design: [Multi-OS](docs/done/lathe-multi-os.md)):
    * **Relative paths stay `Path` values.** Compare them as `Path`s; turn one into a string only
      where it is saved, through `FileUtil.slashed` (`/` on every OS).
    * **Every URI from a client goes through `LatheUri.canonical`** where it enters the server, so a
      file has exactly one URI inside it.
    * **Java argfiles go through `JavaArgfile`** (quoting, and `native.encoding`, the charset the
      launcher reads them in).
    * **Generated scripts come only from `SyncScript` and `LauncherScript`**; never hand-write one.
    * **No symlinks or hard links**, and no reader that depends on the executable bit.
    * **No default-charset APIs**: name the charset (UTF-8 unless the format says otherwise).
    * **No process started from a bare tool name** (`mvn`, `mvnw`): use the recorded build tool or a
      full path.
- **Server threading contract** (`lathe-server`; design:
  [Server Restructuring](docs/planned/lathe-server-restructuring.md)). The `ServerEventLoop`
  (`eventLoop`) owns all session state; each `CompilationWorker` (a module worker) owns its javac
  state; only immutable values cross between them.
    * **A `thenApply`/`thenCompose` lambda runs on whichever thread completed the future.** Module
      workers deliver every result on the loop (`eventLoop::deliver`), so session code may chain on a
      worker future directly. Any other future (the common pool, a process, another thread) is not on
      the loop: `eventLoop.rejoin(future)` before touching session state.
    * **A value in a session field is session state, even when the value is immutable**: read it on
      the loop and hand the snapshot on, as code actions do with the reactor shards.
    * **Reach the loop from outside** with `eventLoop.submit` or `eventLoop.submitCompose` (a task
      that starts async work); never a `session::x` method reference, which reads `session` on the
      caller's thread.
    * **A `CompilationWorker.submit` lambda runs on the module's thread**: it reads no session
      state. Compute its inputs on the loop first (a position feature goes through
      `FeatureRouter.positionFeature`, which builds the request there).
    * **Loop-confined helpers call `eventLoop.checkOnLoop()`**, which fails fast off the loop; a new
      helper that reads or writes session state does too.
    * **Nothing waits on the loop**: no `get`/`join`, no waiting on a process or another thread;
      return a future instead. Formatting runs on `FormatService`'s own thread for this reason: read
      what it needs on the loop (`FormatTarget`), then `rejoin` with the edits.
    * **No locks or concurrent collections for session state**: route the access through the loop.
- **Server components** (`lathe-server`). New behaviour goes into the component that owns it;
  `WorkspaceSession` takes wiring only (the document lifecycle, compile scheduling, the rename
  transaction, the scan tick, reload). Callers reach a component through its session accessor
  (`session.features()`, `session.runs()`), never through a session forwarder.
    * `SessionHost`: the way onto the loop for the LSP services and `LatheEngine` (MCP); it owns
      the loop and the session. The LSP services are adapters over it.
    * `WorkspaceState`: the root, manifest, module registry and graph, swapped together on a reload.
    * `DocumentRegistry`: the open documents. `FeatureRouter`: a file's module worker and the
      analysis LRU.
    * `DocumentFeatures`: what is asked about the code (hover, navigation, completion, code
      actions, tokens, symbols, folds, type hierarchy, runnables).
    * `ReferenceSearch`: references, implementations, callers. `RenameService`: rename checks and
      the edit.
    * `ReactorTypeIndex`: the workspace type index and its reactor shards.
    * `WritePass`: keeps `.lathe/` current with the sources (with `ClassOutputs`,
      `ResourceMirror`). `ChangeVerifier`: what `verify_change` and the MCP notes report.
    * `RunCoordinator`: run, debug and test discovery (`run/`). `FormatService`: formatting, on its
      own thread (engines in `format/`). `WorkspaceQueries`: workspace commands not about a document.

## Markdown style

- Write one sentence per line, the format that is easiest to read and to review in a diff: a change to one sentence shows as a change to one line.
- Split a long sentence at a natural clause boundary, never in the middle of a phrase.
- Do not hard-wrap prose to a fixed column.
- Preserve code blocks, tables, property examples, and directory trees as-is.
- Prefer dedicated formatting-only commits when reflowing large existing documents.

---

## Logging

Code that runs inside a build tool logs through the tool's own logging; the server owns its JVM and
uses JUL.

**`lathe-compiler`** — SLF4J logger.
Visible via Maven logging output.

- `DEBUG` — workspace root found/skipped, params written, copy duration
- `WARN` — post-compile, copy, and lock cleanup errors

**`lathe-install`** — SLF4J logger (`slf4j-api` 1.7, `provided`: Maven 3.6.3+ and Gradle supply it and
show it as their own log lines). Not JUL: Maven prints JUL in its raw format, outside `-q`/`-X`.

**`lathe-maven-plugin`** — Mojo logger via `getLog()`.

**`lathe-server`** and **`lathe-analysis`** — JUL only.
`LATHE_DEBUG=1` enables `FINE` level.

| Level     | When to use                                                                                                                                                                                          |
|-----------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `SEVERE`  | Unrecoverable errors: compile/feature failures surfaced to the client, unexpected exceptions. Always include the `Throwable`.                                                                        |
| `WARNING` | Actionable problems the user should know about: no module found for an open file, workspace config missing.                                                                                          |
| `INFO`    | Lifecycle events that show the server is working: server start/stop, workspace load/reload, file open/close/save, compile result with diag count and elapsed time. One line per user-visible action. |
| `FINE`    | High-frequency or low-value detail: per-keystroke change events, format requests, classpath/option setup, individual diagnostic entries. Enabled only when `LATHE_DEBUG=1`.                          |
| `FINEST`  | Rarely needed deep internals. Avoid unless a feature explicitly calls for it.                                                                                                                        |

Guidelines:

- **CRITICAL**: Every single `LOG.info`, `LOG.warning`, and `LOG.fine` message **MUST** follow this
  exact format: `[operation] target detail outcome`.
- **Timing:** For async operations, heavy computations, or network/disk I/O, you **MUST** append the
  duration (`Xms`) to the end of the string. For instantaneous lifecycle events (e.g. server start),
  omit the timing.
- **NEVER** emit unstructured trace spam (e.g., `LOG.info("enter method")` or
  `LOG.info("[feature] called")`). All logs must be tied to a distinct, timed outcome.
- **NEVER** log raw file content, source code lines, or AST nodes at any log level.
- **INFO fires once per user action** — opening a file, saving, a compile completing. It must not
  fire on every keystroke (`onChange`) or on every request that may repeat rapidly.
- **Compile results always at INFO** — include mode tag, URI, elapsed ms, and diag count.
- **FINE for timed sub-operations** — hover resolution, definition lookup, completion steps.

Logger field name: `LOG` (static final).
Always use lambda form, single space after the operation tag:

```java
LOG.info(() ->"[open] %s".

formatted(uri));
    LOG.

info(() ->"[open] %s %dms diags=%d".

formatted(uri, t.elapsedMs(),diags.

size()));
    LOG.

fine(() ->"[change] %s".

formatted(uri));
    LOG.

log(Level.SEVERE, e, () ->"[save] failed for %s".

formatted(uri));
```

Message format: `[operation] uri-or-module detail Xms outcome`

---

## Testing

### Framework and style
- JUnit 5 + AssertJ in all modules; **NEVER** use Mockito inside `lathe-compiler`.
- Use `@TempDir` for all filesystem tests.
- **ALL** test method names **MUST** match `methodName_condition_result` with underscores.
  **NEVER** use camelCase for test names. (`resolve_missingJavaHome_returnsMissing`)
- **NEVER** use `@Nested` — flatten all tests into the top-level class with descriptive prefixed names.
- Always include both a positive case and a negative/edge case per behaviour.
- Tests run on every supported JDK (17+). A test that needs a newer JDK (a fixture using newer Java
  syntax, a formatter release that needs it) **MUST** say so with `@EnabledForJreRange`, never with a
  hand-written version check. Fixtures compile at the test JDK's level (`TestCompiler.RELEASE`).
- Tests run on Linux, macOS and Windows (CI has a `windows-latest` row), so they **MUST** be portable:
    * Build expected paths through `Path` (OS-native; in JSON with the backslashes escaped), join
      paths with `File.pathSeparator`, and name scripts the way `LatheLayout` does (`.cmd` on Windows).
    * Start helper processes on the test JDK's own `java` (e.g. `TestProcess`), never `sh` or Unix
      tools, and stop a launcher's whole process tree: a `.cmd` launcher can't exec, so its JVM
      outlives it.
    * Close what opens a file before `@TempDir` cleanup: Windows won't delete an open file.
    * Disable a test with `@DisabledOnOs` only for behaviour that is OS-specific by nature (the
      executable bit, OpenJDK builds), never to skip a test that is POSIX-only by accident.
- `lathe-server` and `lathe-analysis` test classes run in parallel, so tests **MUST** be parallel-safe:
  no mutable `static` state, compile through `TestJavac` / `TempSourceCompiler`, and keep only your own
  workspace's part of JVM-wide state (as `CompileLog` keeps the compiles under its workspace).
  `@Isolated` runs a class alone after all the others, so it is the last resort.

### How to write a new test

Test utilities and fixtures evolve. **Before writing any new test, you MUST read at least 2 existing
test classes in the same package** to discover the current fixtures, mock setups, and patterns.
**NEVER** guess or invent new test infrastructure without checking existing tests first.

1. **Follow the nearest existing test pattern.** Open a neighbouring test, understand what fixture it
   uses, and mirror that approach. Do not introduce new boilerplate unless no existing pattern fits.

2. **Reuse the compilation pipeline — never replicate it.** `lathe-server` already has helpers that
   compile Java source and return an attributed AST. Before writing a `javac` call by hand, check
   what neighbouring tests do and use the same path.

3. **Never duplicate setup across test classes.** If multiple tests need the same compile or file
   setup, extract it into a shared helper in the same package or extend an existing base class.

4. **Prefer real objects over mocks.** Mock only at the boundary where a real object would require
   network I/O, a file-system side-effect, or disproportionate multi-class setup.

5. **Use `Mockito.verify(client, timeout(N))` instead of `Thread.sleep` for async assertions.**
   Hard-coded sleeps cause flakiness under load.

Every test module needs `src/test/resources/junit-platform.properties`:

```properties
junit.jupiter.extensions.autodetection.enabled=true
```

`lathe-server` and `lathe-analysis` tests register the shared `LoggingConfig` JUnit extension via
`META-INF/services/org.junit.jupiter.api.extension.Extension`.
It sets Lathe's loggers to `FINE`, so every `LOG.fine` message is built and a bad format fails a test,
and where the server's `logging.properties` is on the classpath it loads it, so log output is consistent.
