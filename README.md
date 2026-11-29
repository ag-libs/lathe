# Lathe

[![Maven Central](https://img.shields.io/maven-central/v/io.github.ag-libs/lathe-maven-extension?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.ag-libs/lathe-maven-extension)
[![CI](https://github.com/ag-libs/lathe/actions/workflows/ci.yml/badge.svg)](https://github.com/ag-libs/lathe/actions/workflows/ci.yml)

Lathe is a Java language server that learns your project from its build.
It runs `javac` as you edit using compiler settings from Maven, Gradle, or the OpenJDK `make` build.
When one module generates a class and another imports it, you can follow that import straight to the generated Java source.

[First build](#first-build) · [Editors](#editors) · [AI agents](#ai-agents)

![Java completion, diagnostics, running, debugging and testing with Lathe in Neovim](docs/demo-038eec79.gif)

<!-- dev/demo/record.sh regenerates the GIF and updates its content hash. -->

*In Neovim, you can run a main method, rerun a single test, or stop at a breakpoint using the classes your build already compiled.*

## First build

Choose the build for your project and run its commands from the project root.
This installs the language server and creates the `.lathe/` workspace that your editor or coding agent uses.
Lathe writes a `.gitignore` inside it, so git ignores the directory with no change to your project.
The Maven and Gradle commands below also capture supported JUnit test launches without running the tests.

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
    <version>0.3.1</version>
  </extension>
</extensions>
```

```sh
mvn clean test -Dlathe.capture.only=true
```

In Windows PowerShell, quote the property: `mvn clean test '-Dlathe.capture.only=true'`.

[Maven guide](docs/guide/maven.md)

</details>

<details>
<summary>Gradle</summary>

Use Gradle 8.8 or later with JDK 17 or newer.
Add the plugin to the `plugins` block in your root settings file (`settings.gradle.kts` or `settings.gradle`).

```kotlin
plugins {
    id("io.github.ag-libs.lathe") version "0.3.1"
}
```

```sh
./gradlew latheSync -Plathe.capture.only=true --continue
```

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

## Editors

[Neovim](#neovim) · [VS Code and Cursor](#vs-code-and-cursor) · [Emacs](docs/guide/editors/emacs.md) · [Zed](docs/guide/editors/zed.md)

On Windows, use VS Code, Cursor, or Zed; the Neovim and Emacs clients run on Linux and macOS.

### Neovim

On Linux or macOS with Neovim 0.12+, install the editor plugin once, then set up each project through its build.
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

To set up a Maven or Gradle project, open a Java source file in it and run `:LatheInit`: one build, and the project's build files are not changed.
After the [first build](#first-build) instead, a project whose build registers Lathe attaches as soon as you open a file.
Once the workspace has loaded, use **Go to Definition** on a method call to open its source, even in another module.
For completion, type part of a name and invoke your usual completion command.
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

1. Complete the [first build](#first-build) to create the `.lathe/` directory that the extension looks for.
2. Download the `.vsix` release asset and choose **Extensions → ⋯ → Install from VSIX…** in VS Code or Cursor.
   [Lathe releases](https://github.com/ag-libs/lathe/releases)
3. Open the project folder.
   If **Language Support for Java by Red Hat** is installed, disable it for this workspace so only one server handles your Java files.
4. Open a Java file and choose **Go to Definition** on a method call.
   Try a library method to jump into the dependency's source when its sources are available.

[VS Code and Cursor guide](docs/guide/editors/vscode.md)

## AI agents

An MCP server gives coding agents access to the same compiler and project information as your editor.
After changing a method signature, ask your agent “Which callers in other modules still need updating?”
Lathe can compile the affected callers and report the file and line of each error.
The initial build installs the MCP launcher.
[Connect your agent](docs/guide/ai-agents.md)

## jdtls comparison

<details>
<summary>How Lathe compares with jdtls, the Java language server most editors use</summary>

Lathe reads your project from your build and checks it with javac, the compiler your build uses.
- **Errors match your build.** No false errors and none of the build's missed, on every project measured.
- **Fast feedback.** An error shows within 0.2 s of a save; navigation and hover usually answer in tens of milliseconds.
- **Right after a branch switch.** Answers catch up with a `git checkout` in seconds, with no restart.
- **Small setup.** In Neovim, two lines of configuration and one command per project.
- **The trade-off.** Lathe needs your project's first build before it answers, so on a fresh checkout jdtls, which imports the project itself, is ready sooner.

Measured against jdtls 1.63.0 on Helidon, Dropwizard and spring-petclinic, both servers at the same 2 GB heap, on one machine:

|                                                 | Lathe              | jdtls                            |
|-------------------------------------------------|--------------------|----------------------------------|
| Error shown after a save (Helidon)              | 0.2 s              | 1.1 s                            |
| Find references, a common name (Helidon)        | 0.5 s              | 2.6 s                            |
| Right again after a branch switch (Helidon)     | 8–9 s              | not within 300 s                 |
| Reopening the project (Helidon)                 | 4.0 s              | 6.5 s                            |
| Memory while answering queries (Helidon)        | 1.5 GB             | 1.7 GB                           |
| Fresh checkout to first answer (Helidon)        | 182 s ¹            | 151 s ²                          |
| A new dependency usable (Dropwizard)            | 47–83 s ³          | 5 s                              |
| Setup in Neovim                                 | 2 lines, 1 command | 12 lines, 1 download, 2 commands |

¹ Lathe's first build of the project, 178 s, then its start.
² includes the `mvn install` jdtls needs before it imports Helidon.
³ the sync you confirm, which runs your Maven build.

[How it was measured, and every number per project](docs/guide/jdtls-comparison.md) · [What jdtls does that Lathe does not yet](docs/guide/not-yet-in-lathe.md)

</details>

## Documentation

[Features](docs/guide/features.md) · [How Lathe works](docs/guide/how-it-works.md) · [Compared with jdtls](docs/guide/jdtls-comparison.md) · [Not yet in Lathe](docs/guide/not-yet-in-lathe.md) · [Installation](docs/guide/installation.md) · [Troubleshooting](docs/guide/troubleshooting.md) · [Project status](docs/status.md)

## Contributing

We welcome questions, bug reports, and feedback through [GitHub issues](https://github.com/ag-libs/lathe/issues).
Code contributions are currently closed.
[Contributing policy](CONTRIBUTING.md)

Lathe is developed with AI coding tools, mainly Claude Code.
A maintainer reviews every change and takes responsibility for it.
AI-assisted commits carry a `Co-Authored-By` trailer, following the [Apache Software Foundation's guidance](https://www.apache.org/legal/generative-tooling.html).

## License

[Apache License 2.0](LICENSE)
