# Lathe compared with Eclipse JDT LS

The Eclipse JDT Language Server (JDT LS, started as `jdtls`) is the Java language server most editors use, including VS Code's Java extension and `nvim-jdtls`; it is built on Eclipse's Java Development Tools.
This page shows how the two compare on three public projects, measured on one machine, so you can tell where Lathe is the better fit and where it is not.

In short: once your project is built, Lathe answers faster, reports errors after a save in under 0.2 s, and agrees with your build, including after a branch switch.
JDT LS is ready sooner on a fresh checkout and picks up a new dependency faster, because Lathe learns your project from the build and needs it to run first.

## How it was measured

The projects are spring-petclinic (small, one module), Dropwizard (about 40 modules) and Helidon (several hundred modules).
Lathe and JDT LS 1.63.0 ran one after the other on the same laptop (AMD Ryzen AI 7, 16 cores, 60 GB, Linux), each with a 2 GB heap, driven by a client that sends what Neovim sends, with JDT LS on VS Code's Java extension settings.
Times are what you wait for: from the request to the answer, with the server already started and the project open.
Each query was asked once per run, the first time you would ask it, over several runs.
The bench, its rules and every number are in the repository: [`dev/lsp-bench`](../../dev/lsp-bench/README.md) and the [2026-11-29 report](../../dev/reports/lsp-bench-2026-11-29.md).

## While you edit

| | Project | Lathe | JDT LS |
|---|---|---|---|
| An error shows after you save | petclinic | 87 ms | 704 ms |
| | Dropwizard | 75 ms | 665 ms |
| | Helidon | 173 ms | 1134 ms |
| An error shows while you type, unsaved | petclinic, Dropwizard | about 0.5 s | about 0.5 s |
| | Helidon | 563 ms | 1260 ms |
| A change breaks code in another module | Dropwizard | 618 ms | not shown within 60 s |
| Errors compared with the build's | all three | none missed, none extra | none missed, none extra; a few warnings differ |

## Finding your way around

First answers, in milliseconds; lower is better.

| | petclinic Lathe / JDT LS | Dropwizard Lathe / JDT LS | Helidon Lathe / JDT LS |
|---|---|---|---|
| Go to definition | 6 / 30 | 14 / 60 | 12 / 265 |
| Hover | 31 / 192 | 60 / 125 | 51 / 489 |
| Find references, a widely used method | 452 / 2629 | 1675 / 1893 | 550 / 967 |
| Find references, a common name | - | 967 / 1521 | 495 / 2578 |
| Find implementations of an interface method | - | 240 / 522 | 1144 / 2788 |
| Incoming calls | 16 / 79 | 750 / 640 | 295 / 163 |
| Workspace symbol search | 18 / 157 | 39 / 248 | 288 / 531 |
| Rename a widely used method | 355 / 2456 | 1551 / 691 | 525 / 653 |
| Completion | 50–90 / 20–70 | 30–60 / 25–100 | 80–255 / 75–130 |

Both servers gave the same answers on petclinic and Dropwizard, apart from a few differences by design (JDT LS also lists a field's getter calls as the field's references).
On Helidon JDT LS missed references, subclasses and subtypes in the webserver's test code, which Lathe found, and its import quick fix and debugger did not work on the case measured.

## After a change outside the editor

| | Project | Lathe | JDT LS |
|---|---|---|---|
| Switch to an older commit and back: answers right again | petclinic | 3.4–4.7 s | not counted ¹ |
| | Dropwizard | 12.2–12.6 s | 5.4–8.4 s |
| | Helidon | 8.2–8.6 s | not measured ² |
| Add a dependency to the build file: usable | petclinic | 12 s | 1.4–3.0 s |
| | Dropwizard | 47–83 s | 4.6–4.8 s |

The switches ran as Neovim on Linux drives them: it reloads the open files, and sends no file-change events, which Neovim does not offer there.

¹ On petclinic, JDT LS's answers after the switch back did not come back to what they were before the switch, so the bench recorded no time; on Dropwizard they did.
We have not found why, and it may come from how the bench drives the switch rather than from JDT LS, so the row is not counted.

² JDT LS resolves Helidon's own annotation processors only from a Maven repository, so it needs Helidon installed at each version it opens; the older commit is version 27, and only version 28 was installed, so no JDT LS started there gave the answers to compare against.

When a build file changes, Lathe asks you to sync, and the sync runs your build (Maven or Gradle), so its time is mostly the build's.
JDT LS's time is after its own "update project configuration" command.

## Starting up

| | Project | Lathe | JDT LS |
|---|---|---|---|
| Fresh checkout: first answer, including what has to run first | petclinic | 11 s | 5 s |
| | Dropwizard | 119 s | 12 s |
| | Helidon | 182 s | 151 s |
| Opening the project again | petclinic | 1.7 s | 3.5 s |
| | Dropwizard | 2.4 s | 4.4 s |
| | Helidon | 4.0 s | 6.5 s |

On a fresh checkout Lathe needs your project's [first build](../../README.md#set-up-a-project), which compiles it once; after that it starts from what the build recorded.
JDT LS imports the project itself (Helidon has to be installed with Maven first, about 96 s of its 151 s).

## Resources

| | Project | Lathe | JDT LS |
|---|---|---|---|
| Memory while answering queries | petclinic | 682 MB | 693 MB |
| | Dropwizard | 2039 MB | 1576 MB |
| | Helidon | 1501 MB | 1705 MB |
| CPU over a run of queries | petclinic | 19 s | 59 s |
| | Dropwizard | 78 s | 137 s |
| | Helidon | 64 s | 160 s |
| Disk for the project | all three | 4–59 MB in `.lathe/` | 175–331 MB in its workspace |

Memory is the resident memory of the server's processes.
To keep Lathe's lower, see [Keeping memory use low](installation.md#keeping-memory-use-low).

## Where JDT LS fits better

- You open many projects you never build, or want answers the moment a checkout lands.
- You change dependencies often and want them usable without running the build.
- You want formatting without configuring a formatter: Lathe formats with the formatter your build uses (Spotless, spring-javaformat or a command), and does not format a project that has none.
- Your build is not Maven, Gradle or the OpenJDK `make` build.

Feature by feature, including what Lathe does not do yet: [Lathe and JDT LS, feature by feature](jdtls-features.md).

Both servers can run side by side in Neovim: see [Coexisting with another Java language server](installation.md#coexisting-with-another-java-language-server-jdtls).
