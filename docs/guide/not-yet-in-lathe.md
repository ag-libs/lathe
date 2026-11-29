# What jdtls does that Lathe does not yet

If you come from jdtls (VS Code's Java extension, `nvim-jdtls`), these are the features you may reach for and not find in Lathe.
Each line names its entry in the [gap registry](../gaps/gaps.md), or says "by design" or "no gap filed" where there is none.
For how the two compare where both do the same thing, see [Lathe compared with jdtls](jdtls-comparison.md).

## Projects Lathe can open

| jdtls | Lathe | Tracked as |
|---|---|---|
| Opens Maven, Gradle and Eclipse projects, and a folder of Java files with no build. | Needs a Maven, Gradle or OpenJDK `make` build, and its [first build](../../README.md#first-build) to have run. | by design |
| Imports the project itself on a fresh checkout. | Learns the project from the build, so a fresh checkout waits for that first build. | by design |
| Picks up a dependency added to the build file on its own update. | Asks you to sync, which runs your build. | by design |
| Opens Gradle included builds. | Does not cover a Gradle included build. | WS-27 |
| | Does not cover Java that Groovy compiles jointly, under `src/<source set>/groovy`. | WS-37 |

## Editors

| jdtls | Lathe | Tracked as |
|---|---|---|
| Runs, tests and debugs in VS Code and other editors through its own plugins. | Runs, tests and debugs in Neovim only; VS Code, Emacs and Zed have code intelligence but no run, test or debug yet. | [VS Code client plan](../planned/lathe-vscode-client.md) |
| Its Neovim client runs on Windows too. | The Neovim and Emacs clients run on Linux and macOS; on Windows use VS Code, Cursor or Zed. | no gap filed |

## Generating code

| jdtls offers | Lathe | Tracked as |
|---|---|---|
| Generate getters and setters | not yet | EG-114 |
| Generate constructors | not yet; Lathe can add a field to the constructors as a parameter | EG-114 |
| Generate `toString()`, `equals()` and `hashCode()` | not yet | EG-114 |
| Generate delegate methods | not yet | EG-114 |
| Override or implement methods chosen from a list | Lathe stubs the methods a class must implement, and completes an override as you type its name | EG-114 |

## Refactoring and quick fixes

| jdtls offers | Lathe | Tracked as |
|---|---|---|
| Inline a variable or a method | not yet | EG-114 |
| Move a type or a method | not yet | EG-114 |
| Change a method's signature | not yet | EG-114 |
| Introduce a parameter from an expression | not yet | EG-114 |
| Make a method static | not yet | EG-114 |
| Surround any statements with try/catch | only where an exception is not caught, from that error | EG-114 |
| Change a misspelled name to the one it resembles | not yet | EG-114 |
| Create a method that a call names but that does not exist | not yet | EG-114 |
| Organize imports: remove unused ones and sort | adds missing imports; your project's formatter removes and sorts them when it is google-java-format or palantir | CA-7 |

Both offer extracting a variable, constant, field or method, converting to and from `var`, adding a missing import, and renaming across modules.

## Editor features

| jdtls offers | Lathe | Tracked as |
|---|---|---|
| Inlay hints (parameter names, inferred types) | not yet | EG-091 |
| Code lenses (reference counts, run and debug above a method) | not yet; in Neovim, run and debug through commands and neotest | EG-064 |
| Expand and shrink the selection by syntax | not yet | EG-018 |
| Formatting as you type | not yet | no gap filed |
| Symbol search for methods and fields | types only | EG-092 |
| Formatting with no formatter configured | formats with the formatter your build uses, and not at all when it has none | by design |
| Reading a dependency that ships no sources jar (decompiled) | shows the declaration on hover, no method bodies | EG-063 |

## Smaller gaps in features both have

| Lathe does not yet | Tracked as |
|---|---|
| Fold a multi-line comment that is not Javadoc, or a package's Javadoc (jdtls folds comments) | EG-053, EG-020 |
| Complete names inside a Javadoc `{@link}`, where jdtls does; references and highlights there work | EG-050 |
| Suggest a deprecated API's replacement; it reports the deprecation | EG-094 |
| Assign to a variable while debugging; evaluating and calling work | DB-1 |
| Create an array in an expression while debugging | DB-2 |

## Large codebases

On a very large codebase, references to a method many files name, implementations of an interface method and incoming calls can take seconds in Lathe, and asking again searches again (FR-029, FR-032).
On the projects measured on the [comparison page](jdtls-comparison.md) they take under 2 s, faster than jdtls on most.
