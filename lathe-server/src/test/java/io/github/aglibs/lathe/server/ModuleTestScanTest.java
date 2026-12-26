package io.github.aglibs.lathe.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.schema.OtherLanguage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ModuleTestScanTest {

  @TempDir private Path tmp;

  @Test
  void of_testsNoRunCovers_namesThem() throws IOException {
    write("core/src/test/java/com/example/FooTest.java");
    write("core/src/test/java/SmokeTest.java");
    write("core/src/test/java/Fixture.java");
    write("core/src/test/kotlin/com/example/BarTest.kt");
    write("core/src/main/scala/com/example/Main.scala");

    final ModuleTestScan scan = scan(List.of(OtherLanguage.KOTLIN, OtherLanguage.SCALA));

    assertThat(scan.hasTests()).isTrue();
    assertThat(scan.notCovered()).containsExactly("its Kotlin tests", "SmokeTest, in no package");
  }

  @Test
  void of_onlyClassesTheBuildsFilterLeavesOut_hasNoTests() throws IOException {
    write("core/src/test/java/com/example/FooIT.java");
    assertThat(scan(List.of()).hasTests()).isTrue();

    write(
        ".lathe/core/test-filter.json",
        """
        {"classNameIncludes":["(.*\\\\.)?[^.]*Test"],"classNameExcludes":[]}
        """);
    assertThat(scan(List.of()).hasTests()).isFalse();

    write("core/src/test/java/com/example/FooTest.java");
    assertThat(scan(List.of()).hasTests()).isTrue();
  }

  private ModuleTestScan scan(final List<OtherLanguage> unread) throws IOException {
    return ModuleTestScan.of(tmp, "core", List.of(tmp.resolve("core/src/test/java")), unread);
  }

  private void write(final String file) throws IOException {
    write(file, "");
  }

  private void write(final String file, final String content) throws IOException {
    final Path path = tmp.resolve(file);
    Files.createDirectories(path.getParent());
    Files.writeString(path, content);
  }
}
