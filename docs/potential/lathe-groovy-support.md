# Lathe — Groovy Support: an Embedded groovyc, Loaded on Demand

## Status

**Potential**, discussed 2026-12-05 after [issue #598](https://github.com/ag-libs/lathe/issues/598) ("Support for Groovy files").
Nothing here is approved for implementation; it needs a design summary against the current implementation and approval first.

**Agreed (2026-12-05):**

- **In the same JVM.** Groovy support runs inside the Lathe server, from the build's own Groovy compiler; a Groovy language server beside Lathe is not the direction ([Alternatives considered](#alternatives-considered)).
- **Loaded on demand.** A workspace without Groovy loads, resolves and holds nothing for it; a mixed one loads the compiler only when a Groovy file needs it.
- **No cross-language references or rename.** References, rename and call hierarchy stay within one language; Java answers keep naming the Groovy callers they cannot read, as they do today.
- **Groovy first, Kotlin not now.** Kotlin would follow the same in-process seam if it is ever wanted ([Kotlin](#kotlin)).
- **Running tests is part of the goal**, not an afterthought ([Running tests](#running-tests)).

Related designs:
- [Pinned Formatters](../done/lathe-pinned-formatters.md): the isolated classloader that runs a project's own tool at its version.
- [Gradle Source Sets](../done/lathe-gradle-source-sets.md): every source set as a tree of its own.
- [Run, Test, Debug](../done/lathe-run-test-debug.md): capture and replay on the JUnit Platform.
- [WS-37](../gaps/gaps.md): Java that groovyc compiles jointly, under `src/<source set>/groovy`.

## Problem / motivation

A `.groovy` file in a Lathe workspace gets nothing: no diagnostics, navigation or completion.
The common case is a Java project with Spock tests: `src/main/java` in Java and `src/test/groovy` in Spock.
Issue #598 is that case on Gradle 9, with Spock 2.5 for Groovy 5, and asks first for method completion.

What Lathe does with Groovy today:

- The Gradle front-end records which source sets hold Groovy (`OtherLanguage.GROOVY`); Maven finds it by extension in the source roots.
- Groovy's compiled classes ride along in launches (`OutputData.extraClasses`), so specs probably replay; not yet verified.
- `verify_change` and the notes name the Groovy callers javac cannot read, found by their compiled classes.

jdtls does no better: it reads neither Groovy nor Kotlin and leaves their callers out of its answers without a word.

## Scope

In:

- diagnostics: syntax errors, and unresolved classes and members where types are known;
- go-to-definition: into Groovy, reactor Java sources, the JDK and dependency sources;
- hover and document symbols;
- completion: members of a receiver whose type is known (declared types, `new Foo()`, fields, method returns, Spock's `Mock(Foo)` and `Stub(Foo)`), and type names with auto-import;
- running and debugging Spock specs ([Running tests](#running-tests)).

Out:

- references, rename and call hierarchy across Java and Groovy;
- refactorings, formatting and semantic tokens for Groovy;
- Groovy that no build compiles, such as scripts under `src/main/resources` that an application loads at run time: no compile gives them a classpath, and their bindings come from the host;
- WS-37, the Java files groovyc compiles, which stays its own gap;
- Kotlin and Scala.

Groovy is dynamic: where the code says `def` and the type cannot be inferred, completion offers nothing rather than guesses.
Lathe's promise is javac-accurate answers, and an engine that guesses would break it.

## Sketch

### 1. Detection and capture

The Gradle front-end captures each source set's `GroovyCompile` task when the source set's `groovy` directory set holds `.groovy` files, as `otherLanguages` already decides:

- the source roots and the encoding;
- the classpath, which holds the source set's Java output;
- `groovyClasspath`, the project's own Groovy jars;
- the target bytecode level and any configuration script.

Each becomes a **Groovy tree** in the manifest, beside the javac trees.
Its classpath is rewritten to the `.lathe/` mirrors as a javac tree's is, so a spec compiles against `src/main/java` as of the last save, not the last Gradle build.
A module without Groovy records nothing new.
Maven (GMavenPlus) follows the same shape in a later slice.

### 2. Loading on demand

There are three gates, so Groovy costs only where and when it is used:

1. **Sync** records Groovy trees and their compiler jars only where the build compiles Groovy.
2. **Server startup** registers the trees from the manifest and loads no Groovy class.
3. **First use** (a `.groovy` file opened in a Groovy tree) builds the tree's engine: an isolated classloader over the project's Groovy jars and Lathe's adapter jar, with the platform loader as parent, as `FormatterLoader` does for the pinned formatters.
   The engine is released after the existing idle period.

The Groovy version is the project's, so Groovy 5 code is read by Groovy 5, and none of Groovy's dependencies meets the server's.

### 3. The engine and its bridge

- **`lathe-groovy`**, a new module: an adapter compiled against groovyc's API, Groovy at `provided` scope.
  It ships in the server directory (small, no dependencies) and is loaded only inside a tree's isolated loader, where it links against the project's Groovy.
- **The bridge**: requests and results as records of JDK types in one package, which the isolated loader delegates to the server's loader, so calls are typed and no reflection is needed beyond creating the engine.
- **Analysis**: a `CompilationUnit` over the tree's sources, with the unsaved text of open documents, run up to semantic analysis.
  Global AST transforms (Spock's) are disabled for analysis, so positions match the source the user sees.
- **Threading**: each Groovy tree has its own worker under the server's threading contract, as a javac tree has its `CompilationWorker`; only immutable values reach the event loop.
- **Server side**: a component that owns the Groovy trees' workers and engines; routing sends a `.groovy` document to it, and `DocumentFeatures` dispatches by language.

Prominic's GroovyLanguageServer (Java, Apache-2.0) does position lookup and completion over the same AST; parts may be adapted, with attribution in NOTICE.

### 4. Clients

Neovim and VS Code attach Lathe to `groovy` buffers inside a Lathe root.
A `.groovy` file in no Groovy tree gets a one-time note that no build compiles it.

## Running tests

Spock 2 is a JUnit Platform engine, and Lathe's capture (a JUnit Platform listener in the test JVM) and replay are built on that platform, so most of the path exists.

1. **Replay today (to verify first).**
   The capture records the Spock engine's launch, and the replay classpath holds the Groovy test classes, so package and module runs should include specs.
   The catch: Lathe keeps only javac's output current in `.lathe/`, so a spec edited since the last Gradle build replays its old classes.
2. **Running one spec or feature from the editor and MCP.**
   Neotest needs each test's position, which the Groovy AST gives (spec classes, feature methods, their lines).
   A feature `def "places an order"()` is `$spock_feature_0_0` in bytecode, so the runner selects it by JUnit Platform unique ID or display name rather than by class and method.
   Data-driven features (`where:`) report one result per iteration under the feature.
3. **Fresh runs without Gradle.**
   The engine runs groovyc to class generation on save and writes the classes into the `.lathe/` mirror, as the write pass does for Java, so edit-then-run needs no build.
4. **Debugging.**
   Breakpoints in `.groovy` map by source file and line, as Java's do; stepping and variables work.
   Expression evaluation is javac-based and does not evaluate Groovy.

If check 1 passes, running specs (on the last build's classes) can ship before the engine, as an early answer to #598.

## Slices

One gap, split into PRs (`Part of <gap>, n of m`).

| # | Slice | Size |
|---|---|---|
| 0 | Check that Spock specs replay today, on a Gradle fixture shaped like #598's project | XS |
| 1 | Gradle capture of Groovy trees, manifest schema, server registers the trees (no engine) | M |
| 2 | `lathe-groovy`, the bridge, loading on demand, diagnostics on open and change | L |
| 3 | Definition, hover, document symbols | M |
| 4 | Completion: members of known types, type names with auto-import from the reactor index | L |
| 5 | Neovim and VS Code attach to `groovy`; a guide page | S |
| 6 | Spec and feature discovery from the AST; run one by unique ID (editor and `run_test`) | M |
| 7 | Compile `.groovy` into `.lathe/` on save, for fresh runs | M |
| 8 | Breakpoints in `.groovy` (likely nearly free; to verify) | S |
| 9 | Maven (GMavenPlus) capture | M |

Slices 1 to 5 make a usable editing release, roughly 6 to 10 weeks; the test slices add 2 to 4.

## Alternatives considered

- **A Groovy language server beside Lathe** (gvy, or Prominic's GroovyLanguageServer, fed Lathe's classpath).
  Cheapest, but rejected on 2026-12-05: support belongs in Lathe's own JVM, one process per workspace, as for the [shared server](lathe-shared-workspace-server.md).
  Prominic's server also builds in Groovy 4 with no way to use the project's version; gvy is early and resolves the classpath by running Gradle itself.
- **Embedding an existing Groovy language server as a library.**
  Neither is on Maven Central; Prominic's is Java 8 code on lsp4j 0.12 with Groovy built in, gvy is a Kotlin application rather than an API.
  Their analysis would live in Lathe's process with none of Lathe's threading, freshness or classpath model.
- **Tree-sitter.**
  Syntax only: it cannot type a receiver, so it cannot give member completion, and on JDK 17 its Java binding needs native libraries per platform.
  Its one good fit, test discovery, the Groovy AST covers once the engine exists.

## Kotlin

The same seam would carry Kotlin: Kotlin's Analysis API in standalone mode (as Dokka, KSP2 and detekt use it), loaded from the build's own compiler jars on demand.
It is much larger than groovyc, its API changes between releases, and its analysis holds more memory per module.
JetBrains' kotlin-lsp is Alpha, partly closed and not redistributable, so it is no base either.
Not pursued until Kotlin users ask.

## Open questions

- **The bridge**: typed, through a delegated package (preferred), or reflective, as `FormatterLoader` calls the formatters?
- **The oldest Groovy supported**: Groovy 4 and 5 (the `org.apache.groovy` coordinates; Spock 2.x has a variant for each) is the proposal; Groovy 3 adds an older parser and AST to support.
- **Analysis cost**: whether one `CompilationUnit` per tree, rerun on each change, is fast enough on large Spock suites, or the engine needs per-file reuse; to measure in slice 2.
- **Spock without its transforms**: whether completion inside `given:`/`when:`/`then:` blocks and `where:` tables reads well with Spock's global transforms off.

## Milestone candidate

Backlog, after the worktree-shared MCP server ([WS-58](../gaps/gaps.md), [MC-87](../gaps/gaps.md)) unless decided otherwise; #598 is its first signal.
