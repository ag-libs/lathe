package io.github.aglibs.lathe.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

// What the session keeps of the engine's compiles: one per file, of the file as it is now. A
// compile of a snapshot that a change on disk or a reload replaced answers nothing again, and kept
// it would hold the file's old text for as long as the server runs.
class LatheEngineDiagnosticsTest extends LatheEngineTestBase {

  @Test
  void diagnostics_unchangedFileAskedTwice_keepsOneCompile() throws Exception {
    final Path a = moduleSources("A").get(0);
    engine = new LatheEngine(tmp);

    engine.diagnostics(a).value();
    engine.diagnostics(a).value();

    assertThat(engine.engineCompilesKept()).isEqualTo(1);
  }

  @Test
  void diagnostics_fileChangedOnDisk_dropsItsCompileKeepsTheOthers() throws Exception {
    final List<Path> sources = moduleSources("A", "B");
    final Path a = sources.get(0);
    final Path b = sources.get(1);
    engine = new LatheEngine(tmp);
    engine.diagnostics(a).value();
    engine.diagnostics(b).value();

    writeNewer(a, "package com.example; class A { int n; }");
    engine.diagnostics(b).value();

    assertThat(engine.engineCompilesKept()).as("B's, unchanged").isEqualTo(1);
  }

  @Test
  void diagnostics_workspaceReloaded_dropsEveryCompileBeforeIt() throws Exception {
    final List<Path> sources = moduleSources("A", "B");
    final Path a = sources.get(0);
    final Path b = sources.get(1);
    engine = new LatheEngine(tmp);
    engine.diagnostics(a).value();

    // Writing another module rewrites workspace.json, which the next query reloads on.
    TestCompiler.writeMirroredModule(
        tmp, "api", Map.of("com/example/api/Api.java", API_SOURCE), List.of(), 1_000L);
    engine.diagnostics(b).value();

    assertThat(engine.engineCompilesKept()).as("B's, after the reload").isEqualTo(1);
  }

  // Empty classes in the module, compiled into the mirror and stamped together, so they read as
  // synced.
  private List<Path> moduleSources(final String... names) throws Exception {
    final var sources = new ArrayList<Path>();
    for (final String name : names) {
      sources.add(
          TestCompiler.writeModuleSource(
              tmp,
              "com/example/%s.java".formatted(name),
              "package com.example; class %s {}".formatted(name)));
    }

    final Path[] written = sources.toArray(Path[]::new);
    compileIntoMirror(written);
    stampModule(written);
    return List.copyOf(sources);
  }
}
