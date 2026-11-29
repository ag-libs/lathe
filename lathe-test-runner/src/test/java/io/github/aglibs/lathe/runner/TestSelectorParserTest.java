package io.github.aglibs.lathe.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.aglibs.lathe.core.launch.TestSelectionKind;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.discovery.ClassNameFilter;
import org.junit.platform.engine.discovery.ClassSelector;
import org.junit.platform.engine.discovery.MethodSelector;
import org.junit.platform.engine.discovery.ModuleSelector;
import org.junit.platform.engine.discovery.PackageSelector;

final class TestSelectorParserTest {

  @Test
  void parse_classSelector_returnsClassSelector() {
    assertSelector(TestSelectionKind.CLASS, "com.example.T", ClassSelector.class);
  }

  // Static nested classes, at any depth, are selected with their outer class; an inner class is
  // left to JUnit, which reaches it only when it is @Nested.
  @Test
  void parse_classWithStaticNestedClasses_selectsThemAlongside() {
    final var selectors =
        TestSelectorParser.parse(
                new String[] {TestSelectionKind.CLASS.runnerFlag(), Outer.class.getName()})
            .selectors();

    assertThat(selectors)
        .map(selector -> ((ClassSelector) selector).getClassName())
        .containsExactly(
            Outer.class.getName(),
            Outer.StaticNested.class.getName(),
            Outer.StaticNested.Deeper.class.getName());
  }

  // A static nested class the build's test filter leaves out is no test of its own: a class run
  // leaves it out too, and still looks inside it for nested classes the filter takes.
  @Test
  void parse_classWithFilteredStaticNested_selectsOnlyWhatTheFilterTakes() {
    final var request =
        TestSelectorParser.parse(
            new String[] {
              TestSelectionKind.CLASS.runnerFlag(),
              Outer.class.getName(),
              TestSelectionKind.CLASS_NAME_EXCLUDE.runnerFlag(),
              ".*\\$StaticNested"
            });

    assertThat(request.selectors())
        .map(selector -> ((ClassSelector) selector).getClassName())
        .containsExactly(Outer.class.getName(), Outer.StaticNested.Deeper.class.getName());
    assertThat(request.filters()).isEmpty();
  }

  // The class a run names runs, whatever the filter says.
  @Test
  void parse_namedClassTheFilterLeavesOut_stillSelected() {
    final var request =
        TestSelectorParser.parse(
            new String[] {
              TestSelectionKind.CLASS.runnerFlag(),
              Outer.class.getName(),
              TestSelectionKind.CLASS_NAME_INCLUDE.runnerFlag(),
              ".*Deeper"
            });

    assertThat(request.selectors())
        .map(selector -> ((ClassSelector) selector).getClassName())
        .containsExactly(Outer.class.getName(), Outer.StaticNested.Deeper.class.getName());
    assertThat(request.filters()).isEmpty();
  }

  // A package run among named classes runs what it names: the filter narrows none of it.
  @Test
  void parse_packageBesideAClass_noFilters() {
    final var request =
        TestSelectorParser.parse(
            new String[] {
              TestSelectionKind.PACKAGE.runnerFlag(), "com.example",
              TestSelectionKind.CLASS.runnerFlag(), "com.example.T",
              TestSelectionKind.CLASS_NAME_INCLUDE.runnerFlag(), ".*Test"
            });

    assertThat(request.selectors()).hasSize(2);
    assertThat(request.filters()).isEmpty();
  }

  // The class-name filters narrow the selection; they select nothing themselves.
  @Test
  void parse_classNameFlags_becomeFiltersBesideTheSelectors() {
    final var request =
        TestSelectorParser.parse(
            new String[] {
              TestSelectionKind.PACKAGE.runnerFlag(), "com.example",
              TestSelectionKind.CLASS_NAME_INCLUDE.runnerFlag(), ".*Test",
              TestSelectionKind.CLASS_NAME_EXCLUDE.runnerFlag(), ".*\\$.*"
            });

    assertThat(request.selectors()).singleElement().isInstanceOf(PackageSelector.class);
    assertThat(request.filters()).hasSize(2).allMatch(ClassNameFilter.class::isInstance);
  }

  @Test
  void parse_methodSelector_returnsMethodSelector() {
    assertSelector(TestSelectionKind.METHOD, "com.example.T#m", MethodSelector.class);
  }

  @Test
  void parse_packageSelector_returnsPackageSelector() {
    assertSelector(TestSelectionKind.PACKAGE, "com.example", PackageSelector.class);
  }

  @Test
  void parse_moduleSelector_returnsModuleSelector() {
    assertSelector(TestSelectionKind.MODULE, "com.example.module", ModuleSelector.class);
  }

  @Test
  void parse_missingValue_throwsIllegalArgumentException() {
    assertThatThrownBy(
            () -> TestSelectorParser.parse(new String[] {TestSelectionKind.CLASS.runnerFlag()}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Missing value for selector --select-class");
  }

  @Test
  void parse_unknownSelector_throwsIllegalArgumentException() {
    assertThatThrownBy(() -> TestSelectorParser.parse(new String[] {"--select-unknown", "x"}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Unknown selector --select-unknown");
  }

  static final class Outer {

    static final class StaticNested {

      static final class Deeper {}
    }

    final class Inner {}
  }

  private static void assertSelector(
      final TestSelectionKind kind,
      final String value,
      final Class<? extends DiscoverySelector> selectorType) {
    final var selectors =
        TestSelectorParser.parse(new String[] {kind.runnerFlag(), value}).selectors();

    assertThat(selectors).singleElement().isInstanceOf(selectorType);
  }
}
