# Lathe — Java Language Server Design (v3)

> This document records the original architecture and may lag the code.
> For current behaviour see [status.md](status.md), [lathe-workspace-contract.md](lathe-workspace-contract.md),
> and the [user guide](guide/).

## 1. Vision & Scope

Lathe is a JPMS-first Java Language Server for Maven projects.
Every existing Java LSP reimplements Maven's project model —
parsing POMs, guessing classpaths, playing catch-up with plugins.
Lathe sidesteps this entirely: a compiler shim captures the exact javac invocation parameters Maven used,
and the language server uses them directly.

This makes Lathe correct by construction for projects where other tools fail:
- JPMS monorepos with complex module path configurations
- Heavy annotation processing setups (MapStruct, Dagger, Hibernate metamodel) —
  AP runs on `didSave`, not on every keystroke, keeping `didChange` latency low
  while preserving full AP correctness at save boundaries
- Custom Maven plugins that add source roots or modify compilation parameters

JPMS projects define Lathe's primary correctness target,
especially reactor type discovery, exported-package visibility, and module-aware completion.
Ordinary classpath Maven projects are still supported for the core features that replay Maven's exact javac invocation:
diagnostics, hover, semantic tokens, formatting, and many definition cases.
Type-name completion also uses the type index for dependency, JDK, and reactor candidates.
Lathe does not try to support split-package behavior beyond whatever javac accepts from the captured Maven invocation.
Lathe does not support Lombok.
It operates on source as written.

Lathe assumes a workflow of small modules and small files.
The language server holds no per-module javac state between requests — every compilation pass is built fresh.
This trades a fixed per-pass cost for the absence of an entire class of staleness and memory-growth bugs.
The target is 500ms p95 from `didChange` debounce-fire to `publishDiagnostics` for a representative file (≤500 LOC) in
a representative module (≤50 source files, ≤50 classpath entries).
AP-heavy modules meet this budget because annotation processing runs only on `didSave`.

---

## 2. Components

Four components, no circular dependencies.

**`lathe-core`** — shared filesystem, JSON-serialization, schema, file, and timing helpers used by the compiler shim,
Maven plugin, and server.
It is a JPMS module.

**`lathe-compiler`** — a Plexus compiler SPI implementation.
Registered as the compiler for `maven-compiler-plugin`.
Delegates to real javac unchanged, then writes compilation parameters to `.lathe/` and copies compiled artifacts to
`.lathe/<rel>/classes/`, `.lathe/<rel>/test-classes/`, and `.lathe/<rel>/generated-sources/` after each build.

**`lathe-maven-plugin`** — provides `lathe:init` and `lathe:sync`.
`init` auto-binds to the `initialize` phase; its only job is `Files.createDirectories(.lathe/)`.
It runs silently before compilation so the shim always finds `.lathe/` on the very first build.
`sync` auto-binds to `process-test-classes`; it refreshes shared dependency/JDK sources,
writes `workspace.json` (skipped when content is unchanged or when Maven is invoked with `-pl`),
installs the server launcher,
builds dependency and JDK type-index shards,
and owns integration tests via maven-invoker.

**`lathe-server`** — the LSP server.
Reads params files written by the shim and the workspace manifest written by the Maven plugin, builds a fresh
`JavacTask` per compilation pass, and serves LSP requests.
It replays Maven's captured javac options but drops forked-launcher-only `-J` flags:
these forward JVM options to a forked `javac` executable (`maven-compiler-plugin` `fork=true`), and the
in-process javac API has no launcher to receive them — it rejects them as `invalid flag`, where
Maven's own non-forked compiler would ignore them. The module grants among them (and in
`.mvn/jvm.config`, plus `jdk.compiler` grants in `MAVEN_OPTS`) reach the server JVM through
`.lathe/jvm.args`, written by sync
(see [Workspace JVM Args](done/lathe-jvm-args.md)); anything else via `LATHE_JVM_OPTS`
(see [Launcher JVM Options](done/lathe-launcher-jvm-opts.md)).
It reads dependency/JDK sources from `~/.cache/lathe/`.
`WorkspaceWatcher` watches `workspace.json` and reactor POM fingerprints,
prompting the user to re-sync when Maven project files change.
External on-disk source/resource changes are detected server-side by comparing per-source compile
stamps against the mirrored bytecode and routed to the same re-sync prompt
(see [external-change detection](done/lathe-external-change-detection.md) and
[compile-stamp staleness](done/lathe-staleness-compile-stamps.md)); changed resources are copied into
`.lathe/` without a build. A build-file change prompts a full `.lathe/lathe-sync.sh`; the scoped form
`.lathe/lathe-sync.sh <modules>` (`-am`) appears only in remediation messages for a named module.
`LatheWorkspaceService.didChangeWatchedFiles` is an unused no-op.
Type indexes back dependency, JDK, and reactor type-name completion.
Beyond the standard LSP methods, the server exposes an `executeCommand` surface for run/test/debug,
new-type scaffolding, and workspace queries — see §7.

```
lathe-core
    provides   → layout, JSON, schema, file, and timing helpers

lathe-compiler
    implements → Plexus compiler SPI
    delegates  → plexus-compiler-javac
    depends on → lathe-core

lathe-maven-plugin
    provides   → init + sync goals
    reads      → Maven session/reactor/dependency resolution
    writes     → .lathe/ (init), .lathe/workspace.json (sync)
    writes     → ~/.cache/lathe/ (dependency sources, JDK sources)
    depends on → lathe-core

lathe-analysis
    javac-backed analysis the server's features compute from a compile; no session state
    depends on   → lathe-core, lsp4j

lathe-server
    reads        → .lathe/ params files + workspace manifest
    reads/writes → .lathe/<rel>/classes/, .lathe/<rel>/test-classes/, .lathe/<rel>/generated-sources/
    reads        → ~/.cache/lathe/ (sources)
    depends on   → lathe-core, lathe-analysis, lsp4j (formatters are loaded from the project's pinned
                   jars, not bundled)
```

`lathe:init` does not install server binaries.
`lathe:sync` installs the server launcher into `~/.cache/lathe/servers/<version>/` and copies it into each workspace as `.lathe/lathe-launcher.sh` for that version.

---

## 3. Setup & User Configuration

### One-time setup: the Maven extension

Setup is a single build-extension registration at the reactor root — either in `.mvn/extensions.xml`
or under `<build><extensions>` in the root `pom.xml`; no other `pom.xml` edits are needed:

```xml
<extensions>
  <extension>
    <groupId>io.github.ag-libs</groupId>
    <artifactId>lathe-maven-extension</artifactId>
    <version>VERSION</version>  <!-- use the latest release from Maven Central -->
  </extension>
</extensions>
```

The extension (`lathe-maven-extension`, an `AbstractMavenLifecycleParticipant`) mutates the resolved
reactor model in memory at `afterProjectsRead()`, injecting into the effective build what the user
would otherwise hand-edit — see [lathe-maven-extension.md](done/lathe-maven-extension.md):

- the `lathe-compiler` shim on `maven-compiler-plugin`, selected via the
  `maven.compiler.compilerId=lathe` property, for every module;
- the `lathe-maven-plugin` `init` (default phase `initialize`) and `sync` (default phase
  `process-test-classes`) executions, once at the reactor root only;
- the `lathe-junit` test-scope capture dependency, for every module.

All injected artifacts use the extension's own version, so they stay in lockstep. Because the
extension operates on each resolved `MavenProject` directly, split reactor-root/parent layouts and
per-module compiler blocks need no special handling.

Maven only runs a third-party plugin during normal lifecycle builds when it has bound executions, so
the injected `init`/`sync` executions are what let any `mvn process-test-classes`, `mvn package`, or
`mvn install` refresh Lathe automatically. `lathe:init` never writes to or inspects `pom.xml`, and
the capture listener is `.lathe/`-gated and fails open, so a build without capture is degraded, not
broken.

### Initializing

With the extension registered, the injected `lathe:init` runs on any build that reaches the
`initialize` phase, creating `.lathe/` at the session top-level project if missing — so a plain
`mvn process-test-classes` initializes Lathe. It can also be invoked directly:

```bash
mvn io.github.ag-libs:lathe-maven-plugin:VERSION:init
```

`lathe:init` does not validate Maven configuration.
Maven setup can be inherited from parents, profiles, plugin management, or external build conventions,
so the M3 initial release treats POM validation as out of scope.
Missing or incorrect setup is surfaced later by the compiler shim, sync goal, or language server based on files that
Lathe actually needs.

### Ongoing workflow

For the first metadata generation, a capture-only build snapshots every launch template without
running the test suite:

```bash
mvn clean test -Dlathe.capture.only=true    # capture params + run/test launch templates, skip test bodies
```

`-Dlathe.capture.only=true` forks each module to record its run/test launch template but skips
executing the tests: the extension makes `lathe-junit`'s `SurefireCaptureProvider` the one Surefire runs,
and it captures the launch without loading a test or its framework; `clean` forces a first compile through the shim. Thereafter any build refreshes
Lathe incidentally:

```bash
mvnd process-test-classes    # refresh Lathe — init creates .lathe/, shim writes params, sync refreshes metadata
```

Run `.lathe/lathe-sync.sh` when you want to refresh Lathe directly (before the first sync, which writes it, run `mvnd process-test-classes`);
ordinary `mvnd package` and `mvnd install` runs also reach this phase and refresh Lathe automatically.
The shim updates `lsp-params-classes.json` and `lsp-params-test-classes.json` for every module it compiles.
The bound `lathe:sync` goal then resolves external dependency source JARs,
refreshes extracted dependency sources under `~/.cache/lathe/deps/`,
extracts JDK sources when available,
builds dependency and JDK type-index shards,
writes `.lathe/workspace.json`,
and installs the server launcher into `~/.cache/lathe/servers/<version>/` (idempotent).
The LS reads shim params on startup and registry reload;
it also reads the workspace manifest for dependency/JDK source roots, external-source classpaths,
type-index shard paths, reactor POM paths, server version, and hover origin labels.

If a module has no params file yet (first checkout, new module added), the LS has no compiler
configuration for it until the next sync (`.lathe/lathe-sync.sh`).

Stale-POM detection compares watched POM modification time and size against the baseline loaded from
`workspace.json` and prompts "Maven project changed. Lathe will run a full refresh."; accepting it has
the client run `.lathe/lathe-sync.sh`.

After cloning a checkout or changing the `.mvn/extensions.xml` registration, run a build:
the next `process-test-classes`, `package`, or `install` run refreshes params and synchronized metadata.

### JVM customization

JVM customization should stay outside project files and generated launcher edits.
Launcher support for user-provided `LATHE_JVM_OPTS` is described in
[lathe-launcher-jvm-opts.md](done/lathe-launcher-jvm-opts.md);
its status is tracked in the roadmap.

### Javac API Boundary

Lathe server code may use the public `javax.tools`, `javax.lang.model`, and exported `com.sun.source.*` APIs.
It must not import `com.sun.tools.javac.*`.
JVM `--add-exports` / `--add-opens` flags for `com.sun.tools.javac.*` are allowed only for third-party modules that
require them, such as `com.google.googlejavaformat` and classpath-loaded javac plugins.
Interactive attribution (`didOpen` / `didChange`) does not replay javac plugins from captured Maven compiler arguments.
Options such as `-Xplugin:ErrorProne` and Error Prone's `-Xep*` flags are stripped for interactive passes.
Full save passes replay them for Maven-faithful diagnostics.

---

## 4. File Layout

Lathe uses two directories with distinct purposes.

**`.lathe/`** — workspace-level, project-specific metadata and LS bytecode.
Created by `lathe:init`.
Written by the shim on every compile for params files and class copies,
and by `lathe:sync` for the workspace manifest.
Written by the LS for compilation outputs.
Add to `.gitignore`.
The directory structure mirrors the Maven project hierarchy —
each module's subdirectory is keyed by its path relative to the workspace root and contains all params, lock,
and output files for that module.

**`~/.cache/lathe/`** — user-level cache, shared across all projects on the machine.
JDK sources, dependency sources, server launchers, and shared type-index shards are written by `lathe:sync`.
Never needs to be gitignored.

```
~/.cache/lathe/
├── servers/                              ← server launchers installed by lathe:sync
│   └── 0.1.0/
│       ├── lathe-launcher.sh            ← generated; picks the JDK, then runs @lathe-server.args (.cmd on Windows)
│       ├── lathe-server.args            ← argfile: --add-modules, the module path of absolute .m2 jars, the entry point
│       ├── lathe-mcp-launcher.sh        ← the same for the MCP router (.cmd on Windows)
│       ├── lathe-mcp-router.args        ← the MCP router's argfile: it starts a worker per recorded JDK, Lathe version and JVM options
│       └── lathe-mcp.args               ← a worker's argfile (classpath of absolute .m2 jars), on the checkout's JDK
├── latest/                              ← copies of the newest launchers; for a user-global MCP registration only
│                                           (version-correct clients use <project>/.lathe/lathe-launcher.sh)
├── jdks/                                ← JDK sources extracted by lathe:sync
│   └── Eclipse-Adoptium/
│       └── 21.0.7/
│           └── java/lang/String.java
├── deps/                                ← dependency source jars extracted by lathe:sync
│   └── com.google.guava/guava/32.0.0-jre/
│       └── com/google/common/collect/ImmutableList.java
└── type-index/                           ← shared dependency/JDK type indexes
    ├── deps/
    │   └── com.google.guava/
    │       └── guava/
    │           └── 32.0.0-jre/
    │               └── index.json
    └── jdks/
        └── Eclipse-Adoptium/
            └── 21.0.7/
                └── index.json

.lathe/
├── workspace.json                                 ← written by lathe:sync
├── module-a/
│   ├── lsp-params-classes.json                    ← written by shim
│   ├── lsp-params-test-classes.json               ← written by shim
│   ├── lathe.lock                                 ← written by shim
│   ├── classes/                                   ← seeded by shim, written by LS
│   │   └── com/example/alpha/
│   │       └── Foo.class
│   ├── test-classes/                              ← seeded by shim, written by LS
│   │   └── com/example/alpha/
│   │       └── FooTest.class
│   └── generated-sources/                         ← seeded by shim, written by LS
│       └── com/example/alpha/
│           └── FooBuilder.java
└── platform/
    └── core/                                      ← nested module, path preserved
        ├── lsp-params-classes.json
        ├── lsp-params-test-classes.json
        ├── lathe.lock
        ├── classes/
        │   └── com/example/platform/
        │       └── Bar.class
        ├── test-classes/
        │   └── com/example/platform/
        │       └── BarTest.class
        └── generated-sources/
            └── com/example/platform/
                └── BarBuilder.java
```

**Nothing committed to the repo.** `.lathe/` is gitignored and fully regenerated.
`~/.cache/lathe/` is outside the project entirely.

**Shared across projects.** JDK sources, dependency sources, server distributions, and type indexes are shared across
all projects on the machine.
Extracted or built once per version, reused everywhere.

**Survives `mvn clean`.** Both directories are outside Maven's build output management.
`mvn clean` deletes `target/` only — `.lathe/<rel>/classes/`, `.lathe/<rel>/test-classes/`,
and `.lathe/<rel>/generated-sources/` survive intact.

**Concurrent safety.** `lathe:sync` writes extracted sources to a temp directory first,
then atomically renames into the shared cache where the platform supports it.
Server launchers and workspace manifests are written atomically.

### Workspace manifest

`lathe:sync` writes `.lathe/workspace.json` after a successful refresh.
The manifest is workspace-local because it records the current Maven project shape,
but it points at user-cache entries shared across workspaces.
It is not the workspace bootstrap marker.
The `.lathe/` directory is the stable signal that a checkout is Lathe-enabled,
while `workspace.json` is a disposable synchronized snapshot that may be missing or stale.

```json
{
  "schemaVersion": "1",
  "workspaceRoot": "/workspace",
  "serverVersion": "0.1.0",
  "jdk": {
    "vendor": "Eclipse-Adoptium",
    "version": "21.0.7",
    "status": "PRESENT",
    "home": "/usr/lib/jvm/temurin-21",
    "sourceZip": "/usr/lib/jvm/temurin-21/lib/src.zip",
    "sourceDir": "/home/user/.cache/lathe/jdks/Eclipse-Adoptium/21.0.7",
    "typeIndex": "/home/user/.cache/lathe/type-index/jdks/Eclipse-Adoptium/21.0.7/index.json"
  },
  "dependencySources": [
    {
      "gav": "com.google.guava:guava:32.0.0-jre",
      "jar": "/home/user/.m2/repository/com/google/guava/guava/32.0.0-jre/guava-32.0.0-jre.jar",
      "status": "PRESENT",
      "dir": "/home/user/.cache/lathe/deps/com.google.guava/guava/32.0.0-jre",
      "classpath": [
        "/home/user/.m2/repository/com/google/guava/failureaccess/1.0.2/failureaccess-1.0.2.jar"
      ],
      "typeIndex": "/home/user/.cache/lathe/type-index/deps/com.google.guava/guava/32.0.0-jre/index.json"
    },
    {
      "gav": "org.example:no-sources:1.0",
      "jar": "/home/user/.m2/repository/org/example/no-sources/1.0/no-sources-1.0.jar",
      "status": "MISSING",
      "dir": null,
      "classpath": [],
      "typeIndex": null
    }
  ],
  "pomPaths": [
    "pom.xml",
    "module-a/pom.xml"
  ]
}
```

`lathe:sync` writes the manifest atomically:
write a complete temporary file in `.lathe/`,
then move it over `workspace.json`.
The LS therefore sees either the previous complete manifest or the next complete manifest,
never a partially written file.

The manifest records the workspace root,
server version,
external dependency source lookup entries,
JDK source lookup,
type-index shard paths,
and reactor POM paths for stale-project detection.
It does not describe the full Maven reactor yet.
The server still discovers modules from the shim-written `lsp-params-*.json` files.
Later manifest slices may add module metadata,
but they must not duplicate per-module classpath or test dependency lists.

For dependency source lookup,
the server matches absolute classpath and modulepath JAR paths from the params files against `dependencySources[].jar`.
If `dependencySources[].status` is `present`,
the server uses `dependencySources[].dir` as the extracted source root for that JAR.
`dependencySources[].classpath` stores the compile/provided external JARs from the first reactor module that resolved
the dependency.
The server uses those entries, plus the dependency's own JAR, when compiling opened dependency source files.
`dependencySources[].gav` is retained for diagnostics and logging,
but the JAR path is the lookup key.
Missing source JARs are recorded with `status` set to `missing` and no `dir`.

JDK source lookup follows the same manifest-backed model.
`lathe:sync` reads `JAVA_HOME`, extracts `$JAVA_HOME/lib/src.zip` to
`~/.cache/lathe/jdks/<sanitizedVendor>/<sanitizedVersion>/` when present,
builds a JDK type-index shard,
and records `jdk.home`,
`jdk.vendor`,
`jdk.version`,
`jdk.status`,
`jdk.sourceZip`,
`jdk.sourceDir`,
and `jdk.typeIndex` in the manifest.
The server uses `jdk.sourceDir` directly and does not derive or rediscover the JDK source cache path.

When reactor module metadata is added to the manifest,
module identity will be the path relative to the workspace root,
for example `module-a` or `platform/core`.
Those module blocks would point at the main and test params files produced by the shim.
The params files remain the compile source of truth:
main dependencies live in `lsp-params-classes.json`,
and test dependencies live in `lsp-params-test-classes.json`.
The manifest must not duplicate per-module classpath or test dependency lists.

The LS loads the manifest into an immutable `WorkspaceManifest` snapshot during startup and registry reload.
`WorkspaceManifest.load(workspaceRoot)` reads `.lathe/workspace.json`,
builds binary-JAR to source-root maps,
builds source-root to per-dependency classpath maps,
reads `jdk.sourceDir` and `jdk.version`,
collects dependency/JDK type-index shard paths,
and resolves reactor POM paths.
The snapshot is also reloaded whenever `workspace.json` or params-file changes are detected.
Reloading the snapshot clears cached external source analyses so definition and hover use the new source/classpath map.
Feature handlers read that snapshot directly; handlers do not re-read `workspace.json` on every request.
Stale-POM polling uses the manifest's reactor POM paths.
Future slices may add module-to-params metadata.

---

## 5. Compiler Shim

The shim is a Plexus compiler SPI implementation (`org.codehaus.plexus.compiler.Compiler`, hint `lathe`).
The Maven compiler plugin invokes it instead of javac directly.
The shim delegates to real javac unchanged — the build is unaffected — then captures the invocation parameters.

### Locating the workspace

**Module root** — `CompilerConfiguration.getWorkingDirectory()`,
which Maven sets to the module's base directory for each compilation invocation.

**Workspace root** — walk up from the module root until a directory containing `.lathe/` is found.
If not found — the shim skips writing params silently.
The LS will prompt the user to run `mvn lathe:init`.

**Relative path** — the module root path relative to the workspace root.
Used as the key for the module's `.lathe/` subdirectory:

```
workspaceRoot = /workspace
moduleRoot    = /workspace/platform/core
relativePath  = platform/core
outputDir     = .lathe/platform/core/
```

### Invocation sequence

1. Locate workspace root and derive relative path — skip silently if `.lathe/` is not found
2. Create `.lathe/<relativePath>/` if it does not exist, then write empty `lathe.lock`
3. Delegate to `plexus-compiler-javac` — real javac runs, AP executes, generated sources are produced
4. In `finally` — write params file
5. Copy all files from `outputDir` to `.lathe/<relativePath>/classes/` (main) or `.lathe/<relativePath>/test-classes/`
   (test)
6. If AP ran, copy all files from `target/generated-sources/annotations/` to `.lathe/<relativePath>/generated-sources/`
7. Delete `lathe.lock` — last action, signals LS that params and bytecode are both ready

Steps 4–7 run unconditionally in `finally` — regardless of compilation success or failure.
The copied bytecode reflects the actual state of the module after this compile, which is exactly what the LS needs.

**Lock ordering.** The lock is deleted last, after the copy is complete.
The LS waits while the lock exists — there is no concurrent access to `.lathe/<rel>/classes/` between shim and LS,
so a plain bulk copy is sufficient.
No per-file atomicity is needed.

Source tree (main vs test) is detected from the output directory — whether it contains `classes` or `test-classes`.

### Lock file protocol

`lathe.lock` is an empty file.
The LS uses its modification time:

- **Lock exists, mtime < 2 minutes** — Maven is compiling.
  LS pauses compilation passes for this module
- **Lock exists, mtime ≥ 2 minutes** — Maven was killed.
  Treat as stale, ignore
- **Lock deleted** — compilation finished.
  LS re-reads the module's params file on its next compilation pass for any open file in that module.
  No state to invalidate — the next pass builds a fresh `JavacTask` from the new params.

### `lsp-params-classes.json`

```json
{
  "sourceTree": "classes",
  "outputDir": "/workspace/module-a/target/classes",
  "generatedSourcesDir": "/workspace/module-a/target/generated-sources/annotations",
  "sourceRoots": [
    "/workspace/module-a/src/main/java",
    "/workspace/module-a/target/generated-sources/annotations"
  ],
  "classpath": [
    "/root/.m2/repository/com/google/guava/guava/32.0.0-jre/guava-32.0.0-jre.jar"
  ],
  "modulepath": [
    "/workspace/platform/core/target/classes"
  ],
  "processorPath": [
    "/root/.m2/repository/org/mapstruct/mapstruct-processor/1.5.5/mapstruct-processor-1.5.5.jar"
  ],
  "release": "21",
  "encoding": "UTF-8",
  "parameters": true,
  "enablePreview": false,
  "proc": "",
  "compilerArgs": [
    "-Xlint:unchecked",
    "-Amapstruct.defaultComponentModel=spring"
  ]
}
```

`projectDir` and `buildDir` are not stored —
the LS derives `projectDir` from the params file's location within `.lathe/`,
and `buildDir` by convention (`<projectDir>/target`).

### Overhead

Shim overhead above normal javac is one directory walk, one file write,
and a bulk directory copy per compilation invocation.
The copy cost is proportional to the module's class file count — typically 50–200ms I/O for a small module.
Safe with parallel builds (`mvnd -T N`) — each module writes to its own independent `.lathe/<rel>/` directory.
Copy duration is logged when `LATHE_DEBUG=1`.

---

## 6. Language Server — Module Model

### Startup

The LS scans `.lathe/` at the workspace root,
finds all `lsp-params-*.json` files,
and derives the module registry from them.
`workspace.json` is written by sync and read for dependency/JDK source lookup,
but it is not yet used for module discovery.
For each params file:

- **Relative path** — the directory containing the params file, relative to `.lathe/`.
  A file at `.lathe/platform/core/lsp-params-classes.json` belongs to module `platform/core`.
- **Project directory** — `<workspaceRoot>/<relativePath>`.
- **Reactor dependency graph** — built by cross-referencing all modules' `outputDir` values against each other's
  classpath entries.
  If module A's `classpath.N` matches module B's `outputDir`, A depends on B.
  Both main and test classpath entries are cross-referenced.

No `JavacTask` is created at startup.
No compiler or javac state is created at startup; per-module compilation state is built lazily on first use.
Startup cost is bounded by the number of params files, not by reactor complexity or classpath size.

If `.lathe/` does not exist, the LS shows `LatheLayout.SETUP_REMEDIATION`: add the Lathe extension, then
run `mvn process-test-classes` (the first sync, which also writes `.lathe/lathe-sync.sh`).
If `.lathe/` is present but dependency source lookup is unavailable,
the LS may still serve compiler-backed features from params files and should prompt for
`.lathe/lathe-sync.sh` only when a feature needs synced source metadata.
If a module directory has no params files, it has no compiler configuration until the next sync.

The LS watches `workspace.json` and `lsp-params-*.json` files.
Manifest or params changes trigger a full LS reload:
module source configs are re-scanned from `.lathe/`,
all `CompilationWorker` instances and result caches are dropped,
and open files are re-attributed.
The user sees a brief "Workspace reloaded" notification.

### Compilation state model

Lathe holds no long-lived cross-module javac symbol cache.
Every operation that needs javac — diagnostics on `didChange`, member-access completion, find-references attribution
against open files, hover, semantic tokens — builds a fresh `JavacTask` from the module's params and runs the pass.
When an attributed result is cached for later hover, definition, or semantic-token requests,
the cached `AttributedFileAnalysis` retains the javac task-backed state needed by `Trees` and the attributed
`CompilationUnitTree`.
Those references are dropped when the cached context is replaced, invalidated, evicted by the analysis LRU,
dropped on `didClose`, or cleared during registry reload and server shutdown.

The only durable per-module-source state is:

- **Parsed params** — read from disk on startup and re-read after the module's `lathe.lock` disappears.
- **`CompilationWorker`** — one lazy worker per `ModuleSourceConfig`, which means main and test params get
  separate workers.
  The worker owns one long-lived `SourceAnalysisSession`.
- **`SourceAnalysisSession`** — owns one `JavaSourceCompiler`, feature helpers, and the per-file analysis cache.
- **`ModuleSourceCompiler`** — one instance per module source tree.
  Owns one `StandardJavaFileManager`.
  The file manager is initialized eagerly in the constructor, sets explicit javac locations
  (`CLASS_OUTPUT` → `.lathe/<rel>/classes`, `SOURCE_OUTPUT` → `.lathe/<rel>/generated-sources`),
  and holds no attributed javac task state.
  `ModuleSourceCompiler` is closed when its `SourceAnalysisSession` closes during workspace reload or server shutdown.
  There is no file-manager LRU — workers are created on demand and live for the duration of the current
  `WorkspaceModuleRegistry` snapshot.

_The temp-dir approach is straightforward to implement and test.
An in-memory `JavaFileObject` implementation could replace it later to avoid the disk round-trip._
- **Per-file result cache** — `Map<Path, CompileResponse>` keyed by document content hash.
  Holds the post-attribution `AttributedFileAnalysis` from the most recent pass for each open file.
  The analysis includes `Trees`, `CompilationUnitTree`, and pre-computed semantic tokens.
  Because `Trees` is backed by javac task state, the analysis intentionally keeps that state reachable while cached.
  At most one entry per currently-open file, and the total retained interactive analyses are bounded by the
  event-loop-owned analysis LRU, currently capped at 100 open-document analyses.
  The previous context is dropped when replaced by a new compile result,
  invalidated on next `didChange` for that file,
  evicted by the analysis LRU,
  dropped on `didClose`,
  and cleared during registry reload or server shutdown.
  Used by hover, definition, and semantic-tokens to avoid re-running javac for read-only queries.

Because there is no symbol cache across passes, there is no cross-module staleness.
When module B is recompiled by Maven, the shim copies fresh bytecode to `.lathe/platform/core/classes/`;
when the LS compiles a file in B, it writes directly to `.lathe/platform/core/classes/`.
Either way, module A's next compilation pass reads B's current `.class` from `.lathe/platform/core/classes/` via the
file manager.
No invalidation logic, no propagation graph, no `Symtab` eviction.

### LS write semantics

Maven owns `target/classes/`, `target/test-classes/`, and `target/generated-sources/annotations/`.
The LS never writes there.
The LS owns `.lathe/<rel>/classes/`, `.lathe/<rel>/test-classes/`, and `.lathe/<rel>/generated-sources/`.
Maven never writes there.
The two output spaces are fully separate.

**Classpath remapping.** The params file records Maven's output paths.
For example: `classpath.0=/workspace/platform/core/target/classes`.
Before building a `JavacTask`, the LS rewrites the classpath to point at the `.lathe/` copies instead:

- Any `classpath.N` or `modulepath.N` entry matching a reactor module's `outputDir` from
  `lsp-params-classes.json` is remapped to `.lathe/<that-module-rel>/classes/`.
- Any entry matching a reactor module's `outputDir` from `lsp-params-test-classes.json` is remapped to
  `.lathe/<that-module-rel>/test-classes/`.
- The `generatedSourcesDir` entry in `sourceRoots.N` is remapped to `.lathe/<this-module-rel>/generated-sources/`.

Non-reactor entries (JARs in `~/.m2/repository/`) are used as-is.
The `outputDir` field in the params file is used only as a lookup key for this remapping —
the LS never reads from or writes to it.

**LS output redirection.** Each compilation pass writes its output under `.lathe/<this-module-rel>/` —
class files to `classes/` and generated sources to `generated-sources/` — never to Maven's `target/`.
This is independent of the params `outputDir`, which the LS uses only as a remapping lookup key.

**Orphan handling.** When a compile pass produces fewer class files than the previous pass for the same
source (for example, a removed nested class), the stale class files from the previous pass are removed from
`.lathe/<rel>/classes/` so cached bytecode matches the current source.
The same applies to `.lathe/<rel>/generated-sources/` for annotation-processor outputs.

**Source file deletion** — *in-process handling removed.*
The former `didChangeWatchedFiles → onDeletedFile` path (walk `.lathe/<rel>/classes/<package>/` for class
files matching the deleted source's basename, including `$Inner` variants, delete them, then refresh the
shard) was dead client-watch code and has been removed.
On-disk deletions are now surfaced by the server-side detection scan → Maven re-sync prompt
(see [external-change detection](done/lathe-external-change-detection.md)); the next `mvn` cleans the
stale outputs.
The `deleteClassOutputs` helper is retained for reuse.

**Maven recompiles the module** (lock file deleted):
the shim has already copied fresh bytecode to `.lathe/<rel>/classes/` and generated sources to
`.lathe/<rel>/generated-sources/` as part of the compile.
The LS re-reads params on the next pass automatically.
No LS-side action needed.

### Single-file compilation semantics

Each pass compiles exactly one source file — the file being edited or opened.
Dependencies within the same module are resolved based on whether each sibling file is
currently open:

- **Open sibling files** — served from the module's temp directory (current content written there on
  `didOpen`/`didChange`).
  javac resolves them via the prepended temp source root; no class file is generated for them in this pass.
- **Closed sibling files** — resolved from `.lathe/<rel>/classes/` (main) or `.lathe/<rel>/test-classes/` (test) via
  CLASS_PATH.
  Their on-disk source is not read.
- **Reactor dependencies** — resolved from `.lathe/<that-module-rel>/classes/` for main deps,
  or `.lathe/<that-module-rel>/test-classes/` for test-scoped deps such as shared test utilities.
- **JAR and JDK dependencies** — resolved from `~/.m2/repository/` and the JDK as normal.

**New files** not yet compiled (no `.class` in `.lathe/<rel>/classes/`) are visible because `didOpen` writes them
to the module's temp directory immediately.
That makes them resolvable via the temp source root.

### File-to-module matching

When `didOpen` fires, the LS finds the owning module by scanning loaded params for a `sourceRoots.N` entry that is a
prefix of the opened file path.
Main and test are distinguished — a file under `src/test/java/` matches `lsp-params-test-classes.json`.
Generated source files under `.lathe/<rel>/generated-sources/` match correctly
because the LS registers this directory as a source root.

### `didChange` flow — fast pass

```
didChange received (LSP receive thread)
  → capture URI and full-content snapshot
  → enqueue didChange work on the server worker

server worker:
  → store the open-document snapshot
  → keep the published diagnostics: the debounced analysis replaces them
  → cancel any pending debounce for this URI
  → schedule debounce (500ms)

debounce fires (server worker):
  → wait for the file's own module's lathe.lock to disappear if present
  → wait for any direct reactor dependency's lathe.lock to disappear if present
  → build fresh JavacTask from params (proc=none — AP skipped)
  → single-file attribution pass for the changed file
  → flush file manager after the pass as needed
  → publish diagnostics and store `AttributedFileAnalysis` in the analysis cache
```

AP is skipped on the fast pass.
Target: 500ms p95.

### `didSave` flow — full pass

```
didSave received (LSP receive thread)
  → capture URI
  → enqueue didSave work on the server worker

server worker:
  → cancel any pending debounce
  → wait for the file's own module's lathe.lock to disappear if present
  → wait for any direct reactor dependency's lathe.lock to disappear if present
  → build a fresh compilation pass from params (proc= from params — AP runs)
  → single-file compilation pass for the changed file
  → flush file manager after the pass
  → write .class to .lathe/<rel>/classes/ and generated sources
     to .lathe/<rel>/generated-sources/, publish diagnostics, store `AttributedFileAnalysis` in the analysis cache
```

Target: ~1–2s p95 for AP-heavy modules.

### `didOpen` flow — full pass

Cancels any in-flight pass for the module and any pending debounce,
then runs immediately with no debounce, using the same full-pass logic as `didSave`.
First-file-in-module open also pays for one-time module compiler setup and params-file parse.

If the module has no params yet, it has no compiler configuration until the next sync.

Target: ~1s p95.

### `didClose` flow

Delete the file from the module's temp directory.
Drop and close its result cache entry.
Publish empty diagnostics array to clear client display.
Remove the file from the analysis LRU.

### File deletion — *removed*

The in-process reaction to a `workspace/didChangeWatchedFiles` deleted event (evict the URI, drop
caches, delete the `.class` files, refresh the shard, reschedule the module's open files) has been
removed together with the dead client-watch handler.
On-disk deletions are covered by the server-side detection scan → Maven re-sync prompt (see
[external-change detection](done/lathe-external-change-detection.md)), where the next `mvn` cleans
the stale outputs.

### Threading

Lathe uses one server worker thread for all work that touches mutable server state or javac-backed objects.
LSP4J message threads and the workspace watcher capture immutable request data, enqueue work, and return futures.
The server worker owns `WorkspaceSession`, `WorkspaceModuleRegistry`, open-document snapshots, routing, stale checks,
client publishing, debounced compilation, and workspace reload.
Each `CompilationWorker` or external worker owns its `SourceAnalysisSession`, `JavaSourceCompiler`,
and javac-backed analysis cache on a single worker thread.
This keeps javac file managers thread-confined and avoids method-level synchronization around compiler internals.
If profiling later shows this is too restrictive, the worker boundary can split into per-module or project/external
lanes without changing the request boundary: immutable data in, LSP DTOs or client notifications out.

**Dependency lock wait.** Before starting any pass,
the server worker checks not only the file module's lock but also the locks of all direct reactor dependencies
(derived from the in-memory reactor graph).
This prevents reading stale `.lathe/<dep-rel>/classes/`
while the shim is mid-copy for a dependency during a parallel `mvnd -T N` build.

**Resource cleanup.** `AttributedFileAnalysis` retains any javac task-backed state needed by cached `Trees`.
The public `JavacTask` API has no supported close method,
so cleanup means dropping cached context references when replaced,
invalidated, evicted by the analysis LRU, dropped on `didClose`, or cleared during registry reload and server shutdown.
The closeable javac resource Lathe owns is the `StandardJavaFileManager` inside each `JavaSourceCompiler`;
it is flushed after full passes and closed on workspace reload and server shutdown.

---

## 7. Language Server — Feature Mechanics

### Member access completion

> Full design: [completion-design.md](done/lathe-completion-design.md)

Completion uses three layers kept strictly separate:

**Layer 1 — Live buffer** — the current content string.
Used for prefix extraction and scanning only.
Never passed to javac at completion time.

**Layer 2 — Parse-only sentinel** — a synthetic copy of the live buffer with the cursor token replaced by
`__LATHE_SENTINEL__` is parsed by javac with no attribution (~10ms).
The sentinel node's ancestor chain reveals syntactic context: member access, simple name, argument position,
constructor call, annotation.
A per-file sentinel cache avoids re-parsing while the user extends the current token —
cache hits cost under 1ms with no javac invocation.

**Layer 3 — Background attributed snapshot** — the `CachedFileAnalysis` produced by the debounced attribution pass.
Used read-only at completion time for receiver type lookup, local variable scanning, and member enumeration.
No attribution runs during completion.

Injection: backward scan extracts the prefix and detects STATEMENT vs EXPRESSION context;
forward scan counts unmatched open delimiters;
the file tail is preserved so lambda-enclosing method calls remain parseable.
`__LATHE_SENTINEL__` is followed by `";"` in STATEMENT context;
in EXPRESSION context the tail provides the necessary closing tokens.

Fallback: when sentinel parse fails or the receiver type cannot be resolved from the snapshot,
index-backed type-name proposals are returned when the type index is available, otherwise an empty list.
The fallback never returns an error — always a possibly-empty list.
See [lathe-type-index.md](done/lathe-type-index.md) for the index design.

### Go-to-definition

**Reactor types in an open-file module** — if the target source file is open, return the declaration location from that
file's cached `CompilationUnitTree`, or run a fresh pass for that file if its cache is empty.

**Reactor types in a module with no open files** —
locate the source file via the target module's `sourceRoots.N` entries, return the `file://` URI.

**JDK types** — `lathe:sync` writes `jdk.sourceDir` to `.lathe/workspace.json` when
`$JAVA_HOME/lib/src.zip` is present.
The server resolves attributed JDK elements through `SYSTEM_MODULES`,
then searches `jdk.sourceDir` for the matching source file.

**Dependency types** — the binary JAR path is resolved from the attributed element through the active javac file manager.
`lathe:sync` resolves the matching source artifacts through Maven, extracts available source JARs to
`~/.cache/lathe/deps/<gav-path>/`, and records source status in `.lathe/workspace.json`.
The LS uses that state:

1. `dependencySources[].status=present` → return the extracted `file://` URI under `dependencySources[].dir`
2. `dependencySources[].status=missing` or no matching JAR entry → return no location
3. no workspace manifest → prompt the user to run `mvn process-test-classes` when opening files outside any module

Extracted sources are shared across all projects.

The protocol result is a plain `file://` URI under the extracted cache directory.
This keeps Neovim and simple LSP clients working without extension-specific URI support.
Extracted source files are marked read-only on disk,
and editor integrations may add path-pattern handling for cache files.
Lathe does not use a custom external-source URI scheme.
See [lathe-file-uri-scheme.md](done/lathe-file-uri-scheme.md) for the implemented design.

### Find-references

**Open-file AST scan** — scan the cached `CompilationUnitTree` of each open file across all modules with open files.
Trigger a compilation pass for files with empty cache.
Scans that read javac-backed cached analysis run on the server worker.
The request boundary permits per-module parallelism if profiling shows find-references latency needs it.

**Closed-module Class-File API scan** — parallel scan of `.class` files in both `.lathe/<rel>/classes/` and
`.lathe/<rel>/test-classes/` across all reactor modules with no currently-open files, using virtual threads.
`InvokeInstruction` and `FieldInstruction` entries identify references.
`LineNumberTable` gives line numbers from bytecode.
Modules with no `.lathe/<rel>/classes/` are silently skipped.

**Limitations** — surfaced explicitly:
- After an API change in a dependency, closed-module `.class` files may reference the old method descriptor until `mvn
  process-test-classes` runs.
- Constants inlined by the compiler, `@PolymorphicSignature` targets,
  and `invokedynamic`-based method references are missed in closed-module scans.
- Partially-open modules have a blind spot: the open-document AST scan covers only the open files,
  and the bytecode scan skips the module entirely because it has open files.
  References in the remaining closed files of a partially-open module are not found.
  Closing all files in the module (or opening all of them) eliminates the gap.

### Document highlight

`textDocument/documentHighlight` reuses the single-file reference search over the cursor's symbol,
restricted to the open buffer — no workspace scope or candidate index is touched.
Each occurrence's role maps to an LSP highlight kind (read / write / text).
It inherits the same-name-local over-match limitation of the single-file reference scan.

### Instantiation sites

`lathe.types.instantiations` (an `executeCommand` query) reports where the type under the cursor is
constructed. It matches `NewClassTree` sites across the reactor — including synthetic default and
record constructors — rather than filtering `references` by a constructor symbol.

### Opening dependency source files

`ExternalCompiler` handles source files outside any reactor module when their path is under a manifest
dependency source root or `jdk.sourceDir`.
It owns reusable compilation state for external sources — a file manager, a temp source root, and a cached
analysis — independent of reactor module compilation.
For dependency sources it sets `CLASS_PATH` from the manifest's per-dependency classpath entries plus the dependency's
own JAR;
for JDK sources the classpath is empty.
The file being edited is copied to the temp source root before attribution so unsaved content is analyzed.
Diagnostics are published for opened dependency sources.
Attributed trees and semantic tokens are cached by external source URI until close, shutdown, or manifest reload.

### Hover

Served from the result cache.
`Trees.getPath()` at cursor → `Trees.getElement()` → `Trees.getTypeMirror()`.
Formats type signature and javadoc as markdown.
No recompilation.
If cache is empty, trigger a pass first.

**Origin label** — the hover response includes a `*source: …*` footer derived from `WorkspaceManifest.originLabel()`:

- **JDK types** — element's enclosing `ModuleElement` is found in `SYSTEM_MODULES` → `java.lang (JDK 21.0.7)`
- **Modular dependency types** — element's `ModuleElement` is found on `MODULE_PATH`;
  JAR path resolved from the class file URI → matched against `dependencySources[].jar` →
  `io.grpc (com.google:grpc-core:1.60.0)`; if no GAV match, module name alone is shown
- **Classpath dependency types** — class file URI resolved via `CLASS_PATH` → JAR path → GAV lookup →
  `com.google.guava:guava:32.0.0-jre`
- **Reactor types** — class file has a `file:` URI under `.lathe/<moduleName>/classes/…` →
  segment after `.lathe/` extracted → `dropwizard-jetty`
- If no origin can be determined, the footer is omitted.

### Diagnostics publishing

Diagnostics are published through `textDocument/publishDiagnostics` after compilation passes.
Fast passes publish parser and attribution diagnostics for the current source without annotation processing.
Full passes replay Maven's annotation-processing configuration and refresh AP-derived diagnostics.
`didClose` publishes an empty diagnostic array so clients clear stale messages for closed documents.

### Semantic tokens

`TreeScanner` walk over the cached `CompilationUnitTree`.
Computed once per compilation pass and cached alongside the `CompilationUnitTree`.
Invalidated on next `didChange`.

Coverage is intentionally driven by attributed javac facts rather than text heuristics.
Token coverage is tracked in the roadmap and the feature-specific semantic-token design docs.

### Formatting

Formatting is resolved per workspace from a style file (a committed `lathe-style.json` over the
generated `.lathe/style.json`, merged per section), auto-detected from `spotless-maven-plugin` by
`lathe:sync`.
For Spotless `googleJavaFormat`, `palantirJavaFormat`, and `eclipse`, sync resolves the formatter
release the project's Spotless pins and the server runs it in-process from an isolated classloader,
reflectively, so no formatter is a dependency of Lathe; these engines also format ranges.
google-java-format and palantir also remove unused imports (and reorder them where the project enables
it), as their Spotless steps do; Eclipse leaves imports alone.
Only the formatter step runs, not the rest of the Spotless `<java>` section.
An arbitrary tool can be selected instead: `command` (stdin/stdout) or `command-file` (formats a file in
place, e.g. the project's full `spotless:apply`).
Failures leave the buffer unchanged; the first one notifies the user with its reason.
On-type formatting is not supported.
See [pinned formatters](done/lathe-pinned-formatters.md) and
[workspace-scoped style](done/lathe-workspace-style.md).

### Code action dispatch

Compiler diagnostics are enriched with a small `DiagnosticPayload` before they are serialized to the client.
The payload records the diagnostic kind and relevant symbol/type name so `textDocument/codeAction` can route without
parsing human-readable javac messages again.

Code-action providers are small classes behind a shared `CodeActionProvider` interface.
They receive the current attributed analysis,
the diagnostic payload,
and the workspace type index when type lookup is needed.
The dispatcher lives in `SourceAnalysisSession`,
keeping provider logic close to the javac-backed analysis state while the LSP service remains a thin transport layer.

Providers also cover selection-driven refactorings that need no diagnostic. Extract Variable is a
`refactor.extract` action that introduces a local for the selected expression (with a
replace-all-occurrences variant and an inferred-name heuristic) as a pure `WorkspaceEdit`, no command —
it lays the shared scaffolding a later Extract Method slice reuses. See
[extract variable](done/lathe-extract-variable.md).

Feature-specific provider coverage is tracked in the roadmap and code-action design docs.

### New-type scaffolding and workspace queries

The server owns every Java/Maven decision behind `:LatheNew` through a small `executeCommand` surface,
so editor clients stay thin pickers:

- `lathe.types.create` — resolve placement (module, source root, package, main/test scope), render the
  `class`/`interface`/`record`/`enum`/`test`/`package-info`/`module-info` skeleton, write the file, and
  return the caret.
- `lathe.workspace.modules`, `lathe.workspace.packages`, `lathe.workspace.context` — workspace queries that back the guided
  module → package pick and the current-file context default.

These read the same module registry and source-root model as the compiler-backed features; no client
parses Java or Maven layout. See [new-type ergonomics](done/lathe-new-type-ergonomics.md).

### Document symbols

Document symbols are derived from the current file's `CompilationUnitTree`.
The server emits classes, methods, and field declarations as LSP `DocumentSymbol` entries without running a separate
indexing pipeline.

### Refactoring boundary

Lathe should not try to clone the full Eclipse JDT refactoring stack.
Its core responsibility is to provide compiler-accurate facts from Maven's real javac state:
symbol identity,
diagnostics,
definitions,
references,
module ownership,
source roots,
test roots,
dependency/JDK source locations,
and stale-workspace state.

Native LSP refactorings should stay limited to deterministic,
fast edits where Lathe can produce a precise `WorkspaceEdit` without design judgment or long-running iteration.
Large or design-sensitive refactorings belong in agentic workflows that can plan,
edit multiple files,
run Maven/tests,
interpret failures,
and ask the user when architectural choices are needed.

This makes Lathe a JPMS/Maven-accurate Java backend for editors and coding agents,
not a feature-for-feature clone of JDT LS.

---

## 8. Feature Status and Roadmap

This document describes Lathe's stable architecture and mechanics.
It intentionally does not track feature completion status.

Release scope and milestone exit criteria are tracked in [roadmap.md](roadmap.md).
The implemented capability matrix and known gaps are tracked in [status.md](status.md).
Active, completed, and exploratory designs are cataloged in [design-index.md](design-index.md).
Feature-specific designs live under [docs/done/](done/), [docs/planned/](planned/), and
[docs/potential/](potential/).
When feature status in this document appears to conflict with the roadmap or status document,
the roadmap defines scope and the status document defines current behavior.

---

## 9. Distribution

### Server distribution

`lathe:sync` writes the server launchers and argfiles that match the Maven plugin version into
`~/.cache/lathe/servers/<version>/`, rewriting a file only when its content changes.
It then copies that version's launchers into each workspace as `.lathe/lathe-launcher.sh` and
`.lathe/lathe-mcp-launcher.sh`: plain files rather than symlinks, which Windows only creates with admin rights.
A launcher reads the argfile beside it (copied too), which names only absolute jar paths, so a copy of the pair runs exactly like the original.
On Windows the launchers are `.cmd` files; see [Multi-OS](done/lathe-multi-os.md). The `servers/<version>/` tree is immutable and shared across every workspace that
pins the same version; version-correct discovery is per-workspace, not through any machine-global
pointer. The one exception is `~/.cache/lathe/latest/`, best-effort copies of the newest installed
version's launchers for a user-global MCP registration that has no project context; sync also deletes a leftover
`current` symlink so an un-upgraded client fails loudly instead of silently running a stale server.

Upgrading the Maven plugin and running any build that reaches `process-test-classes` also updates the
workspace's launcher copies to the new version.
Old versions are left in place; they are small and can be deleted manually.

Editor integrations stay thin.
They do not need to understand Maven or resolve Lathe artifacts;
they launch the workspace's `.lathe/lathe-launcher.sh`, which `lathe:sync` keeps at the right
version — so two projects on different Lathe versions each get the server they pin.

### Server upgrade and restart

`lathe:sync` is the only component that installs server distributions and rewrites each workspace's
`.lathe/lathe-launcher.sh`.
The launcher does not poll for updates and does not run a restart loop.
It starts exactly one server process using the module path in the argfile copied with it.

The running server records its own implementation version.
The workspace manifest records the server version that wrote it.
The server can compare its running version with that manifest version and warn when they differ.
If they differ, the server reports that the workspace was synced with a different Lathe server version.
The server should continue serving requests when the manifest schema is compatible,
but features that require a newer manifest schema may degrade with a clear message.

The restart policy belongs to the editor integration:

- **M3 Neovim release** — show a normal LSP message:
  `Lathe server updated. Restart the language server.`
  Users can run `:lsp restart` (Neovim 0.12+).
- **Post-M3 VS Code extension** — listen for a Lathe-specific server-update notification,
  stop the current `LanguageClient`,
  and start a new one from the workspace's `.lathe/lathe-launcher.sh`.
  The restarted client naturally picks up the new module path because `lathe:sync` has already rewritten
  the launcher's argfile for the new version.

The custom notification payload is intentionally small:

```json
{
  "runningVersion": "0.1.0",
  "workspaceVersion": "0.2.0",
  "launcher": "/home/user/project/.lathe/lathe-launcher.sh"
}
```

This keeps upgrade behavior explicit without teaching the shell launcher about workspace roots,
LSP initialization state, exit-code protocols, or crash-loop handling.

### Launcher script

The launcher starts `lathe-server`.
It carries no JDK compiler grants of its own: the server needs none.
Everything that does — classpath javac plugins (e.g. Error Prone) and the project's pinned formatter, both
running in the unnamed module — gets its `--add-exports`/`--add-opens` per workspace from `.lathe/jvm.args`,
written by sync (see [Workspace JVM Args](done/lathe-jvm-args.md) and
[Pinned Formatters](done/lathe-pinned-formatters.md)).
It is installed by `lathe:sync` as part of the server distribution.

```sh
#!/bin/sh
# lathe-server <version>, generated by the Lathe sync; do not edit
<JDK prologue: .lathe/java-home>
exec "$java_bin" <stdout guard> -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  $jvm_args ${LATHE_JVM_OPTS:-} @"$(dirname "$0")/lathe-server.args" "$@"
```

The launcher only picks the JDK and the JVM options; everything else is in the argfile beside it,
`lathe-server.args`: `--add-modules java.net.http`, the module path of absolute `.m2` JAR paths and the
`-m` entry point, rendered by `ServerInstaller` at install time and written in `native.encoding`, the
charset the launcher reads it in.
No staging `lib/` directory is created.
On Windows the same model renders as `lathe-launcher.cmd`, which runs `@"%~dp0lathe-server.args"`.
Launcher JVM options are described in [lathe-launcher-jvm-opts.md](done/lathe-launcher-jvm-opts.md).

### Neovim

```lua
vim.lsp.config('lathe', {
    -- Resolve the launcher from the buffer's own workspace: <root>/.lathe/lathe-launcher.sh.
    cmd = function(dispatchers, config)
        return vim.lsp.rpc.start(
            { config.root_dir .. '/.lathe/lathe-launcher.sh' }, dispatchers, { cwd = config.root_dir })
    end,
    filetypes = { 'java' },
    root_dir = function(fname)
        return vim.fs.root(fname, '.lathe')
    end,
})
vim.lsp.enable('lathe')
```

Static personal configuration — never project-specific, never committed.
Resolving the launcher from each workspace's `.lathe/` means this config needs no version-specific
edits, and every project automatically gets the server version it pins.

For dependency and JDK source files opened from the extracted cache,
the Neovim integration marks buffers read-only at the editor layer.
It should also attach the already-running Lathe client silently so hover, definition, diagnostics, and semantic tokens
continue to work without prompting on each dependency source buffer.
Lathe keeps `file://` buffers for maximum compatibility:

```lua
local function lathe_readonly_external_sources(args)
    local name = vim.fs.normalize(vim.api.nvim_buf_get_name(args.buf))
    local cache = vim.fs.normalize(vim.fn.expand('~/.cache/lathe'))
    if vim.startswith(name, cache .. '/deps/') or vim.startswith(name, cache .. '/jdks/') then
        vim.bo[args.buf].readonly = true
        vim.bo[args.buf].modifiable = false
        vim.bo[args.buf].bufhidden = 'hide'
    end
end

vim.api.nvim_create_autocmd({ 'BufReadPost', 'BufNewFile' }, {
    pattern = '*.java',
    callback = lathe_readonly_external_sources,
})
```

The extracted files are also read-only on disk,
so accidental edits fail even outside Neovim.

### VS Code

A minimal `vscode-lathe` extension would start the launcher script and connect via LSP.
It can surface `LATHE_JVM_OPTS` as a VS Code setting once launcher support exists.
It requires disabling `vscjava.vscode-java-pack` — documented as a prerequisite.

VS Code should also consume standard `file://` locations for extracted dependency and JDK sources.
Read-only presentation is an editor concern backed by the read-only extracted files on disk.

---

## 10. Testing Strategy

### Layer 1 — Unit tests (JUnit 5)

Compiler engine tests with no LSP involvement.
`JavacTask` initialization from params files, single-file compilation, class file writing, diagnostics.
Fast — milliseconds per test.

### Layer 2 — Integration (maven-invoker)

`lathe-maven-plugin` owns the Maven integration tests: the invoker builds real projects under `src/it/` with Lathe enabled, and JUnit tests inside each fixture check the result (no verify scripts).
[`lathe-maven-plugin/src/it/README.md`](../lathe-maven-plugin/src/it/README.md) lists the fixtures and what each covers.
The main one, `multi-module`, is a reactor whose `verify` module checks the sync output and drives the real LSP and MCP servers.
The Neovim client has headless specs and an end-to-end run over the built `multi-module` fixture (`lathe-neovim/test`);
the Gradle plugin's fixtures are TestKit tests (`lathe-gradle-plugin/src/functionalTest`).

### Running locally

```bash
mvn verify -pl '!lathe-neovim,!lathe-vscode' -Dmaven.test.skip.exec=true  # the invoker suite, building the jars it needs
mvn verify -pl lathe-maven-plugin -Dinvoker.test=setup-support,multi-module             # one fixture, Lathe's jars from ~/.m2
```

### CI — GitHub Actions

`.github/workflows/ci.yml` runs the invoker suite in every build row (JDK 17 to 27; Linux, macOS and Windows) and in invoker-only rows on Maven 3.6.3, 3.8.8 and 3.10.

---

## 11. What's Not Supported

**Full non-JPMS workspace intelligence** — core classpath Maven projects work for features that replay captured javac
params:
diagnostics, hover, semantic tokens, formatting, many definition/member-access cases, and type-name completion.
Workspace-wide intelligence remains centered on captured javac params and type-index facts rather than a full Maven
project model.
Without `module-info.java`, Lathe still relies on javac validation and public top-level type indexes rather than JPMS
export metadata.

**Split-package support** — Lathe does not try to model or repair split-package behavior.
It relies on the captured Maven javac invocation and accepts what javac accepts.

**Gradle** — Lathe hooks into the Maven compiler plugin via the Plexus SPI.
Gradle support would require a separate Gradle plugin writing the same params file format.
The LS itself is build-tool-agnostic and would work unchanged.

**Lombok** — Lathe operates on source as written.
Lombok rewrites the AST during annotation processing in ways that conflict with Lathe's per-pass model.
Not advertised and not tested.

**Multi-JDK projects** — Lathe uses `$JAVA_HOME` consistently, matching Maven's behaviour.
Projects requiring multiple JDKs for different modules are not supported in the M3 initial release.

**IDE plugins beyond Neovim and VS Code** — Lathe speaks standard LSP.
Any LSP-capable editor can connect using the launcher script.
