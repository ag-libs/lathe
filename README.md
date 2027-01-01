# Lathe

[![Maven Central](https://img.shields.io/maven-central/v/io.github.ag-libs/lathe-maven-extension?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.ag-libs/lathe-maven-extension)
[![CI](https://github.com/ag-libs/lathe/actions/workflows/ci.yml/badge.svg)](https://github.com/ag-libs/lathe/actions/workflows/ci.yml)

Lathe is a Java language server that learns your project from its build.
It runs `javac` as you edit using compiler settings from Maven, Gradle, or the OpenJDK `make` build.
When one module generates a class and another imports it, you can follow that import straight to the generated Java source.
Coding agents such as Claude Code get the same answers through Lathe's MCP server.

[Set up a project](#set-up-a-project) · [Editors](#editors) · [AI agents](#ai-agents) · [Compared with JDT LS](#compared-with-jdt-ls)

![Java completion, diagnostics, running, debugging and testing with Lathe in Neovim](docs/demo-06ba7580.gif)

<!-- dev/demo/record.sh regenerates the GIF and updates its content hash. -->

*In Neovim, you can run a main method, rerun a single test, or stop at a breakpoint using the classes your build already compiled.*

## Set up a project

Register Lathe in your build and run one build from the project root.
Commit the registration, and every checkout and worktree of the project gets Lathe.
The build installs the language server and creates the `.lathe/` workspace that your editor or coding agent uses.
Your usual builds then keep that workspace current, and Lathe writes a `.gitignore` inside it, so git ignores it.

You can instead try Lathe without changing the build: on Maven, run `mvn -N io.github.ag-libs:lathe-maven-plugin:personal` and then the first build it prints ([details](docs/guide/maven.md#set-up-without-changing-the-project)); on Gradle, pass a [personal init script](docs/guide/gradle.md#setup); in Neovim, open a Java file and run `:LatheInit`, which does either for you.
It sets up only the checkout you run it in, and only its sync script (`.lathe/lathe-sync.sh`, or `:LatheSync` in Neovim) refreshes it; a plain `mvn` or `gradle` run does not.

The first build compiles every module and records how your tests launch without running them, so your editor or coding agent can run them later.

<details>
<summary>Maven</summary>

Use Maven 3.6.3 or later with JDK 17 or newer.
Create `.mvn/extensions.xml` at the project root with the following content.
If the file already exists, add the `<extension>` entry inside its existing `<extensions>` element.

```xml
<extensions>
  <extension>
    <groupId>io.github.ag-libs</groupId>
    <artifactId>lathe-maven-extension</artifactId>
    <version>0.4.3</version>
  </extension>
</extensions>
```

```sh
mvn clean test -Dlathe.capture.only=true
```

In Windows PowerShell, quote the property: `mvn clean test '-Dlathe.capture.only=true'`.
If the project uses the Maven build cache extension, add `-Dmaven.build.cache.enabled=false`.
Otherwise the cache stores this run, whose tests were skipped, and your next build restores it and skips the tests too.
Fix any compile errors first: a build that stops at one does not finish setting Lathe up.
A later sync can stop at one too, before it picks up a new dependency; see [Initialize](docs/guide/maven.md#initialize).

[Maven guide](docs/guide/maven.md)

</details>

<details>
<summary>Gradle</summary>

Use Gradle 8.8 or later with JDK 17 or newer.
Add the plugin to the `plugins` block in your root settings file (`settings.gradle.kts` or `settings.gradle`).

```kotlin
plugins {
    id("io.github.ag-libs.lathe") version "0.4.3"
}
```

```sh
./gradlew latheSync -Plathe.capture.only=true --continue
```

Fix any compile errors first: one can stop the build before it finishes setting Lathe up.
A later sync can stop at one too, before it picks up a new dependency; see [Syncing](docs/guide/gradle.md#syncing).

For Groovy settings files, Windows commands, or a personal init script, see the [Gradle guide](docs/guide/gradle.md#setup).

</details>

<details>
<summary>OpenJDK (make)</summary>

If you work on the JDK itself, configure the OpenJDK checkout and build it with `make jdk`.
Then use Maven 3.6.3 or later running on JDK 17 or newer to sync Lathe with the JDK you built.

```sh
mvn io.github.ag-libs:lathe-openjdk-maven-plugin:sync
```

[OpenJDK setup and demo](docs/guide/openjdk.md#setup)

</details>

### Update Lathe

To move a project to a new Lathe version, change the version where you registered Lathe, then sync.

- **Maven:** change the version in `.mvn/extensions.xml` or the `pom.xml`, then sync: `:LatheSync`, or a build that reaches `process-test-classes`.
  To record every module's settings with the new version, run the first build again, `clean` included; a release that needs this says so in its notes.
  [Updating on Maven](docs/guide/maven.md#updating-lathe)
- **Gradle:** change the version in the settings file or your init script, then run `./gradlew latheSync -Plathe.capture.only=true --continue`.
  The new plugin version makes Gradle compile again, so this records every source set with the new version.
- **`:LatheInit`:** update lathe.nvim, then run `:LatheInit` again to set the project up with the new version.

Update the editor client too: lathe.nvim through your plugin manager, the VS Code extension from the `.vsix` on the [releases page](https://github.com/ag-libs/lathe/releases), which also has the release notes.

## Editors

[Neovim](#neovim) · [VS Code and Cursor](#vs-code-and-cursor) · [Emacs](docs/guide/editors/emacs.md) · [Zed](docs/guide/editors/zed.md)

On Windows, use VS Code, Cursor, or Zed; the Neovim and Emacs clients run on Linux and macOS.

### Neovim

On Linux or macOS with Neovim 0.12+, install the editor plugin once, then [set up each project](#set-up-a-project).
If you already run `nvim-jdtls` and want to keep both servers, follow the [jdtls setup notes](docs/guide/installation.md#coexisting-with-another-java-language-server-jdtls).

#### Install the plugin

Choose the snippet for your plugin manager.

**lazy.nvim** — If your config imports `lua/plugins/`, save this as `~/.config/nvim/lua/plugins/lathe.lua`.
Restart Neovim and run `:Lazy install`.

```lua
return {
  "ag-libs/lathe.nvim",
  ft = "java",
  cmd = { "LatheStart", "LatheInit" },
  main = "lathe",
  opts = {},
}
```

**Built-in package manager** — Add these lines to `~/.config/nvim/init.lua`, restart Neovim, and accept the install prompt.

```lua
vim.pack.add({ "https://github.com/ag-libs/lathe.nvim" })
require("lathe").setup()
```

In a project whose build registers Lathe, the server starts as soon as you open a Java file.
Once the workspace has loaded, use **Go to Definition** on a method call to open its source, even in another module.
For completion, type part of a name and invoke your usual completion command.

To try Lathe on a project whose build doesn't register it, open a Java file and run `:LatheInit`.

![Installing lathe.nvim, setting up spring-petclinic with :LatheInit, then completion and a test run, with the project unchanged](docs/nvim-init-6e51c380.gif)

To run a `main` method, put the cursor inside it and type `:LatheRun`.

Lathe picks up Java source edits automatically.
After changing dependencies, compiler settings, or modules, run `:LatheSync` in Neovim or rerun the Lathe-enabled build.

<details>
<summary>Set up Java indentation, automatic completion, tests, and debugging</summary>

- **Indentation.** Install the Java Tree-sitter parser.
  With nvim-treesitter, run `:TSInstall java`.
- **Completion menu and keymaps.** The demo uses blink.cmp for suggestions as you type and Telescope for navigation.
  You can copy those pieces into your existing config.
  [Example init.lua](examples/nvim/init.lua) · [Try the example separately](examples/nvim/README.md#try-it)
- **JUnit tests.** Install neotest and add `require("lathe.neotest")` to its `adapters` list.
  The Maven and Gradle steps above capture the test launch for supported JUnit Platform projects.
  [Neotest setup](docs/guide/editors/neovim.md#tests-neotest) · [Test capture requirements](docs/guide/test-capture.md#requirements-and-current-limits)
- **Breakpoints.** Load nvim-dap before Lathe so the plugin can register `:LatheDebug`.
  With lazy.nvim, add `dependencies = { "mfussenegger/nvim-dap" },` to the Lathe spec above.
  [Debugger setup and keymaps](docs/guide/editors/neovim.md#debug-nvim-dap)

</details>

### VS Code and Cursor

The **Lathe for Java** preview provides completion, compiler diagnostics, navigation, rename, and refactoring.
Use **Rename Symbol** on an interface method and Lathe updates its implementations and callers across modules.
Lathe's run, test, and debug controls are currently available in Neovim.

1. Complete the [first build](#set-up-a-project) to create the `.lathe/` directory that the extension looks for.
2. Download the `.vsix` release asset and choose **Extensions → ⋯ → Install from VSIX…** in VS Code or Cursor.
   [Lathe releases](https://github.com/ag-libs/lathe/releases)
3. Open the project folder.
   If **Language Support for Java by Red Hat** is installed, disable it for this workspace so only one server handles your Java files.
4. Open a Java file and choose **Go to Definition** on a method call.
   Try a library method to jump into the dependency's source when its sources are available.

[VS Code and Cursor guide](docs/guide/editors/vscode.md)

## AI agents

Lathe's MCP server gives your coding agent the Java compiler's answers, so it can change code across modules and check it in seconds instead of rebuilding.
With grep alone, an agent can't tell one overload from another or see a call through an interface, so it finds out by building the project, again and again.
With Lathe, it gets the exact callers and implementations, checks an edit against every caller, and runs the tests of one or more modules without a build.
After changing a method signature, ask your agent “Which callers in other modules still need updating?”

The [first build](#set-up-a-project) installs the MCP launcher.
Register it once: it serves all your projects and their worktrees, each on the JDK its build uses.
For Claude Code on Linux or macOS (for Windows and other agents, see [Connect your agent](docs/guide/ai-agents.md)):

```sh
claude mcp add --scope user --transport stdio lathe -- ~/.cache/lathe/latest/lathe-mcp-launcher.sh
```

In [our benchmarks](docs/guide/agent-results.md) on Gson, Dropwizard and Helidon, Claude Code with Lathe stayed as correct as with grep alone.
It finished cross-module refactors in a fifth of the time or less, at slightly lower cost, and cost about the same on small fixes, so you can leave Lathe on.
All tests of three open-source projects ran 1.5 to 1.9 times as fast as with Maven on compiled code.

[Connect your agent](docs/guide/ai-agents.md) · [Benchmark results, and where Lathe does not help](docs/guide/agent-results.md)

## Compared with JDT LS

Measured against Eclipse JDT LS 1.63.0 (`jdtls`), the Java language server most editors use, at the same 2 GB heap, on Helidon unless noted:

|                                      | Lathe              | JDT LS                           |
|--------------------------------------|--------------------|----------------------------------|
| Error shown after a save             | 0.2 s              | 1.1 s                            |
| Go to definition / hover             | 12 / 51 ms         | 265 / 489 ms                     |
| Find references, a common name       | 0.5 s              | 2.6 s                            |
| Right again after switching branches and back (Dropwizard) | 12–13 s | 5–8 s |
| Reopening the project                | 4.0 s              | 6.5 s                            |
| Memory while answering queries       | 1.5 GB             | 1.7 GB                           |
| CPU time for the same queries        | 64 s               | 160 s                            |
| Fresh checkout to first answer       | 182 s ¹            | 151 s ²                          |
| A new dependency usable (Dropwizard) | 47–83 s ³          | 5 s                              |

¹ Lathe's first build of the project, then its start.
² With the `mvn install` JDT LS needs first.
³ The sync you confirm, which runs your build.

[How it was measured](docs/guide/jdtls-comparison.md) · [Feature by feature](docs/guide/jdtls-features.md)

## Documentation

[Features](docs/guide/features.md) · [How Lathe works](docs/guide/how-it-works.md) · [Compared with JDT LS](docs/guide/jdtls-comparison.md) · [Features compared with JDT LS](docs/guide/jdtls-features.md) · [Installation](docs/guide/installation.md) · [Troubleshooting](docs/guide/troubleshooting.md) · [Project status](docs/status.md)

## Contributing

We welcome questions, bug reports, and feedback through [GitHub issues](https://github.com/ag-libs/lathe/issues).
Code contributions are currently closed.
[Contributing policy](CONTRIBUTING.md)

Lathe is developed with AI coding tools, mainly Claude Code.
A maintainer reviews every change and takes responsibility for it.
AI-assisted commits carry a `Co-Authored-By` trailer, following the [Apache Software Foundation's guidance](https://www.apache.org/legal/generative-tooling.html).

## License

[Apache License 2.0](LICENSE)
