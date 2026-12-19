# Use Lathe with your coding agent

Lathe lets your agent follow Java code across modules and check edits with the same compiler settings your build uses.
Once connected through the Model Context Protocol (MCP), the agent discovers the tools automatically.

## What to expect

The agent uses Lathe on its own: it finds callers and implementations through the compiler, and checks its edits in seconds instead of rebuilding.
In [our benchmarks](agent-results.md), refactors across modules finished in a fifth of the time or less, and small fixes cost about the same.
Keep the workspace synced: run a sync whenever build files change, or Lathe asks the agent to run one first.

## Connect Claude Code

1. If your project is new to Lathe, start with the [first build](../../README.md#set-up-a-project).
   To leave the project unchanged, set up only your checkout: on [Maven](maven.md#set-up-without-changing-the-project) with `mvn -N io.github.ag-libs:lathe-maven-plugin:personal` and the build it prints, on [Gradle](gradle.md#setup) with a personal init script.
   For an OpenJDK checkout, run [Lathe's OpenJDK sync](openjdk.md#setup).
   If you already use Lathe in your editor, your project has the MCP launcher in `.lathe/`.
2. Register Lathe once, for all your projects.
   The first build put this launcher in your home directory, and later syncs keep it at the newest Lathe version you have installed.

   **Linux or macOS**

   ```sh
   claude mcp add --scope user --transport stdio lathe -- ~/.cache/lathe/latest/lathe-mcp-launcher.sh
   ```

   **Windows (PowerShell)**

   ```powershell
   claude mcp add --scope user --transport stdio lathe -- cmd.exe /d /c "$env:USERPROFILE\.cache\lathe\latest\lathe-mcp-launcher.cmd"
   ```

3. Start Claude Code in your project and ask **“Use Lathe to list the Java modules in this project.”**
   The answer lists the modules the build captured.

If you registered Lathe in a project before, that registration wins over this one there.
Run `claude mcp remove lathe --scope local` in the project to use the shared one.

<details>
<summary>Register Lathe for one project only, or share it with teammates</summary>

Each project also has its own launcher in `.lathe/`.
Register it from the project root, and start Claude Code there so the relative path resolves.

**Linux or macOS**

```sh
claude mcp add --transport stdio lathe -- .lathe/lathe-mcp-launcher.sh
```

**Windows (PowerShell)**

```powershell
claude mcp add --transport stdio lathe -- cmd.exe /d /s /c .lathe\lathe-mcp-launcher.cmd
```

Add `--scope project` to save the registration in `.mcp.json` for teammates on the same platform.
A new worktree has no `.lathe/` yet, so a session started in one needs the shared registration.

</details>

## Worktrees, several projects and different JDKs

One registration covers them all.
Lathe compiles each checkout with the JDK, Lathe version and JVM options its last sync recorded, and starts a separate Java process, a worker, for each different combination.
Checkouts that match share a worker.

| Situation | What happens |
| --- | --- |
| You work in a project and its worktrees | They share one worker. Lathe sets up a new worktree from the main checkout on the first call about it, so it needs no build first. |
| The agent opens a file in another project | Lathe answers for that project, on its own JDK. The project needs its own first build. |
| One call names files in projects with different JDKs, Lathe versions or JVM options | Lathe asks the agent to call once for each project. |
| You sync a project with a new JDK, Lathe version or JVM options | The next call uses them. You don’t need to restart the agent. |
| A JDK update removed the JDK a project recorded | Lathe names the missing JDK. Sync the project again with the JDK you build it with now. |
| `LATHE_JAVA_HOME` is set where the agent starts | Every project uses that JDK instead of its own. Leave it unset if your projects need different ones. |
| You start the agent outside any Lathe project | Lathe needs Java 17 or newer on the `PATH` to start. It answers once the agent names a file in a project that has been built with Lathe. |

Each worker stays in memory until the session ends or a sync replaces its setup.
[Limit the memory a worker uses](installation.md#tuning-the-server-jvm-lathe_jvm_opts)

## Connect another MCP client

Add a server named `lathe`, choose the **stdio** transport, and set its working directory to your project root if the client lets you.
Write your home directory out in full: many clients don’t expand `~` or variables.

| Platform | Command | Arguments (in order) |
| --- | --- | --- |
| Linux or macOS | `<home>/.cache/lathe/latest/lathe-mcp-launcher.sh` | None |
| Windows | `cmd.exe` | `/d`, `/c`, `<home>\.cache\lathe\latest\lathe-mcp-launcher.cmd` |

## Try it on your code

- **Before an edit**, name a method and ask “Which classes override it, and which tests use it?”
- **After an edit**, ask “Check my Java changes and tell me which callers no longer compile.”
  Lathe checks saved files and their callers across modules and reports errors with file names and line numbers.
- **For a failing test**, name a JUnit class or method and ask the agent to run it.
  Lathe reuses the launch recorded by your build.
  [Test capture and supported tests](test-capture.md#requirements-and-current-limits)

Asking the agent to rename a symbol, fix imports, or format a file changes project files on disk.
To have the agent check Java edits before finishing, copy the [example project instructions](../../examples/agents/lathe-mcp.md) into your `AGENTS.md` or `CLAUDE.md`.
Claude Code also supports a [verification hook](../../examples/agents/verify-before-stop.py).

## Troubleshooting

- **Claude Code can’t find the launcher.** Run the [first build](../../README.md#set-up-a-project) of any project to install it.
  If you registered a project’s own `.lathe/` launcher, start Claude Code from the directory containing `.lathe/`.
- **Lathe starts but answers for the wrong version or JDK.** Run `claude mcp get lathe` in the project to see which registration is in use.
- **Lathe reports `Sync required`.** Run the suggested command from the build root to refresh the workspace.
  A partial Maven build (for example, with `-pl`) can leave `.lathe/workspace.json` missing.
  Until a full sync records the module graph, Lathe can only check the file’s own module and refuses project-wide renames.
- **Another build or Lathe server is updating `.lathe/`.** Wait for the update to finish, then ask the agent to check your changes again.
- **Lathe reports `Not compiled`.** Fix the compiler error it reports and ask again.
  Until then, callers may still see the last version that compiled.

[What Lathe changes for a coding agent: benchmark results](agent-results.md)

[Full list of Lathe’s agent tools](../status.md#ai-agent-integration-mcp)
