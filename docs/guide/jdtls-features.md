# Lathe and Eclipse JDT LS, feature by feature

The Eclipse JDT Language Server (JDT LS, started as `jdtls`) is the Java language server most editors use: VS Code's Java extension and `nvim-jdtls` both run it.
It is built on Eclipse's Java Development Tools (JDT): it builds its own Eclipse model of your project and checks your code with the Eclipse compiler.
Lathe takes the project model from your build and checks your code with javac, with the flags your build uses.
For how fast each one is on real projects, see [Lathe compared with JDT LS](jdtls-comparison.md).

## What both do

| Feature | JDT LS | Lathe |
|---|---|---|
| Errors and warnings as you type | ✓, from the Eclipse compiler | ✓, from javac with your build's flags |
| Completion: members, types with their imports, lambdas, keywords | ✓ | ✓ |
| Hover with Javadoc, signature help | ✓ | ✓ |
| Go to definition, declaration, type definition, implementation | ✓ | ✓ |
| Library and JDK sources | ✓, and decompiles a class with no sources jar | ✓ where the dependency publishes a sources jar |
| Find references, highlight uses in the file | ✓ | ✓ |
| Call hierarchy and type hierarchy | ✓ | ✓ |
| Document symbols, and workspace symbols for types | ✓ | ✓ |
| Folding and semantic highlighting | ✓ | ✓ |
| Rename across modules | ✓ | ✓, refused where a use would change what it refers to |
| Quick fixes: add an import, add `throws` or try/catch, implement missing methods | ✓ | ✓ |
| Extract a variable, constant, field or method; convert to `var` | ✓ | ✓, and back from `var` |
| Formatting | ✓, with Eclipse's formatter on any project | ✓, with the formatter your build uses |
| Lombok | ✓ | ✓ |
| Run and debug a `main` method or a test, from the cursor | ✓ with its debug and test extensions | ✓ in Neovim |

## What only Lathe does

- **The errors your build would report.** On save Lathe runs your build's annotation processors and compiler plugins, Error Prone for example.
- **Tests run as your build runs them**, with the launch settings Maven's Surefire or Gradle recorded.
- **The JDK itself:** a project built by the OpenJDK `make` build.
- **Tools for AI coding agents:** an [MCP server](ai-agents.md) that answers from the same analysis.

## What Lathe does not do yet

| Area | Not yet in Lathe |
|---|---|
| Generating code | getters and setters, constructors, `toString`, `equals` and `hashCode`, delegate methods, overrides chosen from a list |
| Refactoring | inline, move, change a signature, introduce a parameter, make a method static, surround any statements with try/catch |
| Quick fixes | correct a misspelled name, create a missing method, organize imports (Lathe adds missing imports; your formatter removes and sorts them) |
| Editor | inlay hints, reference counts above declarations, expanding a selection by syntax, formatting as you type, symbol search for methods and fields |
| Debugging | assigning to a variable (evaluating and calling work) |
| Projects | a folder with no build, Gradle included builds, a dependency usable before you sync |
| Editors | run, test and debug outside Neovim; Neovim on Windows (use VS Code, Cursor or Zed there) |

On a very large codebase, references to a method many files name, implementations of an interface method and incoming calls can take seconds in Lathe, and asking again searches again.
On the projects measured on the [comparison page](jdtls-comparison.md) they take under 2 s, faster than JDT LS on most.
