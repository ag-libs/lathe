package io.github.aglibs.lathe.server.module;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class SourceFilterTest {

  @Test
  void accepts_noExcludes_everySource() {
    assertThat(SourceFilter.NONE.accepts(Path.of("com", "example", "App.java"))).isTrue();
    assertThat(SourceFilter.NONE.accepts(Path.of("module-info.java"))).isTrue();
  }

  // Gson's <exclude>module-info.java</exclude>: a bare name matches at the root only, as in Plexus.
  @Test
  void accepts_bareNameExcluded_onlyTheRootFileLeftOut() {
    final var filter = new SourceFilter(List.of("module-info.java"));

    assertThat(filter.accepts(Path.of("module-info.java"))).isFalse();
    assertThat(filter.accepts(Path.of("com", "example", "module-info.java"))).isTrue();
    assertThat(filter.accepts(Path.of("com", "example", "App.java"))).isTrue();
  }

  @Test
  void accepts_anyDirectoryPattern_matchesAtEveryDepthIncludingTheRoot() {
    final var filter = new SourceFilter(List.of("**/Legacy*.java"));

    assertThat(filter.accepts(Path.of("Legacy.java"))).isFalse();
    assertThat(filter.accepts(Path.of("com", "example", "LegacyClient.java"))).isFalse();
    assertThat(filter.accepts(Path.of("com", "example", "Client.java"))).isTrue();
  }

  // A trailing slash takes everything below; ? stands for one character of a name.
  @Test
  void accepts_directoryAndSingleCharacterPatterns_matchAsAnt() {
    final var filter = new SourceFilter(List.of("com/old/", "com/v?/*.java"));

    assertThat(filter.accepts(Path.of("com", "old", "deep", "A.java"))).isFalse();
    assertThat(filter.accepts(Path.of("com", "v1", "A.java"))).isFalse();
    assertThat(filter.accepts(Path.of("com", "v10", "A.java"))).isTrue();
    assertThat(filter.accepts(Path.of("com", "new", "A.java"))).isTrue();
  }

  // Plexus's own syntaxes: %regex[...] over the whole path, %ant[...] as an Ant pattern.
  @Test
  void accepts_plexusRegexAndAntSyntax_matchAsPlexusDoes() {
    final var filter =
        new SourceFilter(List.of("%regex[.*/legacy/.*\\.java]", "%ant[**/Old.java]"));

    assertThat(filter.accepts(Path.of("com", "legacy", "A.java"))).isFalse();
    assertThat(filter.accepts(Path.of("com", "x", "Old.java"))).isFalse();
    assertThat(filter.accepts(Path.of("com", "x", "New.java"))).isTrue();
  }

  @Test
  void equals_samePatterns_equalElseNot() {
    assertThat(new SourceFilter(List.of("a/**"))).isEqualTo(new SourceFilter(List.of("a/**")));
    assertThat(new SourceFilter(List.of("a/**"))).isNotEqualTo(new SourceFilter(List.of("b/**")));
  }
}
