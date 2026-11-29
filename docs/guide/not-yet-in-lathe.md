# What jdtls does that Lathe does not yet

If you come from jdtls (VS Code's Java extension, `nvim-jdtls`), these are the features you may reach for and not find in Lathe.
For how the two compare where both do the same thing, see [Lathe compared with jdtls](jdtls-comparison.md).

## Projects and editors

| Feature | jdtls | Lathe |
|---|---|---|
| A folder of Java files with no build | ✓ | needs a Maven, Gradle or OpenJDK `make` build |
| A fresh checkout, before any build | imports the project itself | waits for your project's [first build](../../README.md#first-build) |
| A dependency added to the build file | picked up by its own update | asks you to sync, which runs your build |
| Gradle included builds | ✓ | not yet |
| Run, test and debug outside Neovim | ✓ in VS Code | not yet: Neovim only |
| Neovim on Windows | ✓ | not yet: Linux and macOS; on Windows use VS Code, Cursor or Zed |

## Generating code

| Feature | jdtls | Lathe |
|---|---|---|
| Generate getters and setters | ✓ | not yet |
| Generate constructors | ✓ | not yet; adds a field to the constructors as a parameter |
| Generate `toString()`, `equals()` and `hashCode()` | ✓ | not yet |
| Generate delegate methods | ✓ | not yet |
| Override or implement methods chosen from a list | ✓ | stubs the methods a class must implement, and completes an override as you type its name |

## Refactoring and quick fixes

| Feature | jdtls | Lathe |
|---|---|---|
| Inline a variable or a method | ✓ | not yet |
| Move a type or a method | ✓ | not yet |
| Change a method's signature | ✓ | not yet |
| Introduce a parameter from an expression | ✓ | not yet |
| Make a method static | ✓ | not yet |
| Surround any statements with try/catch | ✓ | only where an exception is not caught |
| Change a misspelled name to the one it resembles | ✓ | not yet |
| Create a method that a call names but that does not exist | ✓ | not yet |
| Organize imports: remove unused ones and sort | ✓ | adds missing imports; removes and sorts them only through your project's formatter (google-java-format, palantir) |

Both offer extracting a variable, constant, field or method, converting to and from `var`, adding a missing import, and renaming across modules.

## Editor features

| Feature | jdtls | Lathe |
|---|---|---|
| Inlay hints (parameter names, inferred types) | ✓ | not yet |
| Code lenses (reference counts, run and debug above a method) | ✓ | not yet; in Neovim, run and debug through commands and neotest |
| Expand and shrink the selection by syntax | ✓ | not yet |
| Formatting as you type | ✓ | not yet |
| Formatting with no formatter configured | ✓, with Eclipse's formatter | formats only with the formatter your build uses |
| Symbol search for methods and fields | behind a setting; types by default | types only |
| A dependency that ships no sources jar | decompiles it | shows the declaration on hover, no method bodies |
| Folding a comment that is not Javadoc | ✓ | not yet |
| Completion inside a Javadoc `{@link}` | ✓ | not yet; references and highlights there work |
| Assigning to a variable while debugging | ✓ | not yet; evaluating and calling work |

## Large codebases

On a very large codebase, references to a method many files name, implementations of an interface method and incoming calls can take seconds in Lathe, and asking again searches again.
On the projects measured on the [comparison page](jdtls-comparison.md) they take under 2 s, faster than jdtls on most.
