# Lathe — Roadmap

This document defines release direction, milestone scope, and exit criteria.
It intentionally does not inventory completed implementation details or catalog every design document.

- [status.md](status.md) describes what works today and the known gaps.
- [design-index.md](design-index.md) maps active, completed, and exploratory designs.
- [lathe-design.md](lathe-design.md) defines the stable architecture.

When status wording in a feature design conflicts with this roadmap, this roadmap is authoritative.

---

## Release Sequence

| Milestone | Name | Version | Audience | Distribution |
|---|---|---|---|---|
| M1 | Internal Preview | `0.1.0-SNAPSHOT` | Internal daily use | Build from source |
| M2 | Neovim Public Beta | `0.x.y` (beta) | Public Neovim users | Maven Central (beta) |

M1 and M2 were the two **pre-planned** milestones: M1 (internal) is complete, and M2 (public beta)
publishes beta artifacts to Maven Central so public users install from released coordinates rather than
building from source. Run/test execution and the debugger have shipped and are part of the M2 beta.

**Beyond M2 the roadmap is demand-driven, not a pre-planned ladder** — no *new* `Mn` milestones are
declared. Post-beta work lives in the [Backlog](#backlog), graduates to `Status: accepted` when public-beta
feedback justifies it, and is cut and given a **version number** (`0.2.0`, …) only when the accepted work is
worth shipping. See [Post-beta release model](#post-beta-release-model). General availability (a stable
`1.0.0`) and VS Code are the two named intents in that backlog, both unscheduled.

> Historical note: a handful of early post-beta correctness fixes carry a transitional `M3` target
> in [gaps-archive.md](gaps/gaps-archive.md) (an `Mn` label that predates this model and was never a
> roadmap milestone). They already shipped in the `0.1.x` beta line; the tag is retained as history and
> is superseded by version numbering — no further `Mn` labels are introduced.

---

## M1 — Internal Preview

M1 made the Neovim workflow reliable for daily internal use. It delivered the core LSP surface
(navigation, completion, diagnostics, hover, signature help, workspace/document symbols, type and call
hierarchy, folding, opt-in formatting), the reliability baseline (bounded concurrent compilation,
work-done progress and cancellation, fail-fast on `Error`, proper LSP failures at fan-out boundaries),
and the consolidated M1 refactoring — plus the live-probing correctness fixes found against Helidon,
Dropwizard, and the sample workspace.

The implemented baseline is in [status.md](status.md); the designs behind it in
[design-index.md](design-index.md#completed-designs); the resolved EG/CA/FR/CQ gaps in
[gaps-archive.md](gaps/gaps-archive.md). Per this document's scope, M1's completed details are not
re-listed here. The residual staleness thread moved to M2: the actionable Maven sync prompt (WS-3),
post-sync `workspace/symbol` pickup (WS-4), external-change detection (WS-5, see
[design](done/lathe-external-change-detection.md)), and finally the no-Maven reconciliation (WS-1),
which shipped as [In-Process Workspace Sync](done/lathe-in-process-workspace-sync.md).

### Exit criteria

- The Neovim workflow is reliable for daily use on representative projects and Helidon-scale reactors.
- All M1 unit, integration, invoker, formatting, and Neovim verification layers pass.

---

## M2 — Neovim Public Beta

M2 is a **lean public beta**: the goal is a Lathe that is reliable and trustworthy on real projects,
distributed publicly via Maven Central (beta artifacts), and documented — not a broad new-feature
milestone. Run/test execution (neotest) and the debugger (in-process DAP over a suspended JDWP replay:
breakpoints, stepping, inspection, conditional breakpoints, expression evaluation) already ship and are
headline capabilities of the beta.

Scope is deliberately narrow — reliability and trust, the triaged correctness gaps, rename, and public
onboarding. The broader editing-feature set is deferred to the backlog and re-triaged after the beta
ships (see "Deferred to backlog" below).

### Reliability and trust

- Surface an unexpected server exit to the user (a Neovim notification pointing at the LSP log), and add
  `:LatheStart` to bring the server up for a directory with no Java file open — shipped. One-command
  diagnostics collection (e.g. `:checkhealth lathe`) is deferred and added on demand, not planned scope.
- Workspace freshness slice — keep Lathe honest when the tree changes outside the editor — shipped.
  The Maven sync prompt is actionable (WS-3), an external `mvn` is picked up without a restart (WS-4),
  and externally changed sources — agent edits, branch switches, pulls — are detected
  (WS-5, [design](done/lathe-external-change-detection.md)) and compiled in-process, any number of
  files, with no Maven (WS-1: [In-Process Workspace Sync](done/lathe-in-process-workspace-sync.md),
  since 2026-10-11 the [One Write Pass](done/lathe-recompile-simplification.md)).
  The Maven prompt remains only for build-file changes.

### Correctness gaps (triaged)

All triaged correctness gaps are resolved — see [gaps-archive.md](gaps/gaps-archive.md).

### Refactoring

- Implement prepare-rename and exact reactor rename edits, correctness-gated with explicit non-goals —
  a wrong cross-module rename corrupts code, so it ships tested or it is not advertised.
  See [Rename](design-index.md) → [lathe-rename.md](done/lathe-rename.md): built on the Find
  References pipeline, freshness-gated for method/type renames, minimal conflict checks.

### Run, test, and debug (shipped)

- Run/test execution (neotest) and the debugger (DAP/JDWP attach) are shipped headline capabilities; the
  only deferred debug tail is DB-1 (assignment/`setVariable`) and DB-2 (array-creation) evaluation.

### Distribution (Maven Central beta)

- Publish the Java reactor modules to Maven Central as `0.x.y` releases (the Neovim and VS Code clients
  ship separately; see [RELEASING.md](../RELEASING.md)) (the leading 0 marks the beta; no
  `-beta` qualifier) — source/Javadoc JARs, signatures, checksums, POM/licensing/SCM
  metadata, reproducible release automation, and staging verification.
- Public users install from released coordinates instead of building from source.

### Onboarding and docs

- Update installation and getting-started from build-from-source to the released Maven coordinates
  (done). Getting-started, troubleshooting, and per-feature limitations are otherwise already
  covered by the README and the guides it links to.

### Not in M2

The broader editing-feature set (inlay hints, on-type indentation, semantic-highlighting expansion) and source-browsing references are **not** M2 scope — they are in the [Backlog](#backlog).
(Declaration-name completion, new-type creation, the no-Maven freshness model, incomplete-call definition ([EG-048](gaps/gaps-archive.md)), generic-bound completion and `typeDefinition` were once listed here; all six have since shipped.)

### Exit criteria

- Public Neovim users install from Maven Central (beta coordinates) and perform normal Java editing,
  navigation, and refactoring (including rename) reliably — including after a branch switch, whose
  source changes are compiled in-process rather than shown stale (a build-file change prompts a sync).
- Beta artifacts are published to Maven Central and pass its validation (signatures, POM metadata).
- Every advertised LSP capability has end-to-end coverage and documented limitations.
- Setup, compatibility, and troubleshooting documentation is complete — the README and the guides it
  links to, with install instructions for the released Maven coordinates.
- VS Code parity and general availability (a stable `1.0.0`) are in the [Backlog](#backlog)
  (unscheduled); run/test, the debugger, and a preview VS Code and Cursor extension have shipped as part
  of the beta.

---

## Post-beta release model

Once the M2 beta is public, releases are **cut on demand, named at cut time, and never pre-planned**:

- **No pre-declared milestones.** No new `Mn` milestone with a promised scope is declared (the
  transitional `M3` tag in the archive is retired history, not a plan). The next release's contents are
  unknown until it is cut, by design.
- **A rolling backlog feeds the next cut.** Every post-beta gap starts in the [Backlog](#backlog).
  Public-beta feedback — recorded as a `Signal:` line on the gap (see [gap-process.md](gaps/gap-process.md)) —
  is what graduates it to `Status: accepted`.
  Prioritisation is common-sense impact, not a schedule.
- **A cut is a version.** When the accepted work is worth shipping, it is released under a version number
  (`0.2.0`, `0.3.0`, …, and eventually a stable `1.0.0`).
  The version is the *record* of what shipped, produced at cut time — it is not a container filled in advance.
- **`grep -n 'Status: accepted' docs/gaps/gaps.md`** is the live view of what the next cut is trending
  toward.

This keeps the honest answer to "what is in the next release, and when?" as *"whatever feedback pulls
into the accepted work, cut when it is worth a version"* — rather than a ladder of promises that public users would
hold the project to.

---

## Backlog

Unscheduled — the rolling pool that feeds the next cut (see [Post-beta release model](#post-beta-release-model)).
No post-beta release is planned ahead of time; items graduate by feedback signal and are version-named
when cut. Items are grouped, not ordered.

### General availability (promote the beta to `1.0.0`)

- Promote the Maven Central beta to a stable `1.0.0` under stable coordinates: remove preview/beta
  terminology; define versioning, compatibility, and support policies and the supported JDK, Maven/mvnd,
  OS, and Neovim versions; add rollback and full release qualification CI (large-workspace, clean-install,
  and upgrade verification).
- Finalize manifest module metadata where it improves startup, staleness detection, or upgrades.

### Editing features (deferred from M2)

- Rename beyond the M2 common cases; inlay hints; conservative on-type indentation.
- Snippet (template) completion.
- Semantic-token modifiers (`readonly` for locals, `abstract`, visibility) and `recordComponent`/`annotationMember`.

### Reliability and freshness

- Interactive request priority: keep multi-second background recompiles from blocking interactive
  requests (see [lathe-interactive-request-priority.md](planned/lathe-interactive-request-priority.md)).
- Replay a test written after the last capture without a full Maven capture
  (see [lathe-new-test-replay-loop.md](planned/lathe-new-test-replay-loop.md)).
- References *inside* external sources (source browsing); reference partial-result streaming (only if
  measurements justify it).

### Debug and run tail

- Debug write path — DB-1 (assignment/`setVariable`) and DB-2 (array creation). The debugger itself has
  shipped as part of M2.
- Re-run all failed tests in one replay JVM (re-running the first failure has shipped).

### VS Code

- A supported VS Code integration with workspace-diagnostics UX and editor-specific install/testing.
  The thin passthrough extension is built; Marketplace/Open VSX publishing and parity for the custom
  commands remain (see [lathe-vscode-client.md](planned/lathe-vscode-client.md)).

### Build-tool front-ends

- Gradle follow-ups: included builds (WS-27).
  Every Java source set and its test-task launch are captured (WS-33 and TE-12, completed in PRs #127 and #131).
- OpenJDK jtreg run/test (the OpenJDK code-intelligence front-end has shipped).

### AI coding agents

Accepted on 2026-12-05 as the theme of the next release, and narrowed on 2026-12-08: the release evaluates Lathe for agents through MCP, with Lathe installed and the MCP server configured by hand.
One MCP session serves every git worktree it is asked about ([MC-87](gaps/gaps-archive.md)), and a project can be set up without changing it ([WS-59](gaps/gaps-archive.md)).
Then, from daily use: a launcher that fetches Lathe through the project's own build, setup the agent can start, a Claude Code plugin, and the benchmark against grep and jdtls.
A server shared between sessions ([WS-58](gaps/gaps.md)) waits until measurements call for it.

- The scaled MCP-value benchmark run (local campaigns against grep have run; see
  [lathe-mcp-value-benchmark.md](planned/lathe-mcp-value-benchmark.md)), MCP streaming/cancel, and the thin
  Claude Code LSP plugin (see [lathe-ai-agent-integration.md](planned/lathe-ai-agent-integration.md)).

### Exploration

- External/JDK method-implementation indexing; unsaved-source inheritance overlays; shared workspace
  server; coverage UI, hot code replacement, and launch-configuration UX.
