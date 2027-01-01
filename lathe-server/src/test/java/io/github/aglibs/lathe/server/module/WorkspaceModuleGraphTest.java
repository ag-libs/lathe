package io.github.aglibs.lathe.server.module;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.launch.ReactorRewrite;
import io.github.aglibs.lathe.server.TestCompiler;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class WorkspaceModuleGraphTest {

  private static final Path WORKSPACE = Path.of("/workspace");
  private static final Path LATHE_DIR = WORKSPACE.resolve(".lathe");
  // The output map a front-end would write for these modules' main trees.
  private static final ReactorRewrite REWRITE =
      TestCompiler.targetRewrite(WORKSPACE, "api", "app", "core", "left", "right", "service");

  private static ModuleSourceConfig config(
      final String moduleRel, final String sourceTree, final List<Path> classpath) {
    return config(moduleRel, sourceTree, classpath, List.of(), null);
  }

  private static ModuleSourceConfig config(
      final String moduleRel,
      final String sourceTree,
      final List<Path> classpath,
      final List<Path> processorPath,
      final String proc) {
    return new ModuleSourceConfig(
        LATHE_DIR.resolve(moduleRel),
        sourceTree,
        WORKSPACE.resolve(moduleRel).resolve("target").resolve(sourceTree),
        null,
        List.of(WORKSPACE.resolve(moduleRel).resolve("src/main/java")),
        classpath,
        List.of(),
        processorPath,
        TestCompiler.RELEASE,
        "UTF-8",
        false,
        false,
        proc,
        List.of(),
        null,
        false,
        null,
        REWRITE,
        null,
        SourceFilter.NONE);
  }

  private static Path reactorTarget(final String moduleRel) {
    return WORKSPACE.resolve(moduleRel).resolve("target/classes");
  }

  @Test
  void build_empty_producesEmptyGraph() {
    final var graph = WorkspaceModuleGraph.build(List.of());
    assertThat(graph.configsForModule(LATHE_DIR.resolve("core"))).isEmpty();
  }

  @Test
  void configsForModule_singleConfig_returnsThatConfig() {
    final var coreMain = config("core", "classes", List.of());
    final var graph = WorkspaceModuleGraph.build(List.of(coreMain));
    assertThat(graph.configsForModule(LATHE_DIR.resolve("core"))).containsExactly(coreMain);
  }

  @Test
  void configsForModule_multipleSourceTrees_returnsAll() {
    final var coreMain = config("core", "classes", List.of());
    final var coreTest = config("core", "test-classes", List.of(reactorTarget("core")));
    final var graph = WorkspaceModuleGraph.build(List.of(coreMain, coreTest));
    assertThat(graph.configsForModule(LATHE_DIR.resolve("core")))
        .containsExactlyInAnyOrder(coreMain, coreTest);
  }

  @Test
  void referenceSearchScope_noDownstream_returnsDeclaringOnly() {
    final var coreMain = config("core", "classes", List.of());
    final var graph = WorkspaceModuleGraph.build(List.of(coreMain));
    assertThat(graph.referenceSearchScope(coreMain)).containsExactly(coreMain);
  }

  @Test
  void referenceSearchScope_directDownstream_includesDownstream() {
    final var coreMain = config("core", "classes", List.of());
    final var appMain = config("app", "classes", List.of(reactorTarget("core")));
    final var graph = WorkspaceModuleGraph.build(List.of(coreMain, appMain));
    assertThat(graph.referenceSearchScope(coreMain)).containsExactlyInAnyOrder(coreMain, appMain);
  }

  @Test
  void referenceSearchScope_transitiveDownstream_includesTransitive() {
    final var apiMain = config("api", "classes", List.of());
    final var serviceMain = config("service", "classes", List.of(reactorTarget("api")));
    final var appMain = config("app", "classes", List.of(reactorTarget("service")));
    final var graph = WorkspaceModuleGraph.build(List.of(apiMain, serviceMain, appMain));
    assertThat(graph.referenceSearchScope(apiMain))
        .containsExactlyInAnyOrder(apiMain, serviceMain, appMain);
  }

  @Test
  void upstreamModuleDirs_chain_theModulesOnItsClasspath() {
    final var apiMain = config("api", "classes", List.of());
    final var serviceMain = config("service", "classes", List.of(reactorTarget("api")));
    final var appMain =
        config("app", "classes", List.of(reactorTarget("service"), reactorTarget("api")));
    final var graph = WorkspaceModuleGraph.build(List.of(apiMain, serviceMain, appMain));

    assertThat(graph.upstreamModuleDirs(LATHE_DIR.resolve("service")))
        .containsExactly(LATHE_DIR.resolve("api"));
    assertThat(graph.upstreamModuleDirs(LATHE_DIR.resolve("app")))
        .containsExactlyInAnyOrder(LATHE_DIR.resolve("service"), LATHE_DIR.resolve("api"));
    assertThat(graph.upstreamModuleDirs(LATHE_DIR.resolve("api"))).isEmpty();
  }

  @Test
  void referenceSearchScope_upstream_notIncluded() {
    final var coreMain = config("core", "classes", List.of());
    final var appMain = config("app", "classes", List.of(reactorTarget("core")));
    final var graph = WorkspaceModuleGraph.build(List.of(coreMain, appMain));
    assertThat(graph.referenceSearchScope(appMain)).containsExactly(appMain);
  }

  @Test
  void referenceSearchScope_unrelatedModule_notIncluded() {
    final var coreMain = config("core", "classes", List.of());
    final var otherMain = config("other", "classes", List.of());
    final var graph = WorkspaceModuleGraph.build(List.of(coreMain, otherMain));
    assertThat(graph.referenceSearchScope(coreMain)).containsExactly(coreMain);
  }

  @Test
  void referenceSearchScope_allSourceTreesOfDownstreamIncluded() {
    final var coreMain = config("core", "classes", List.of());
    final var appMain = config("app", "classes", List.of(reactorTarget("core")));
    final var appTest =
        config("app", "test-classes", List.of(reactorTarget("app"), reactorTarget("core")));
    final var graph = WorkspaceModuleGraph.build(List.of(coreMain, appMain, appTest));
    assertThat(graph.referenceSearchScope(coreMain))
        .containsExactlyInAnyOrder(coreMain, appMain, appTest);
  }

  @Test
  void referenceSearchScope_selfReferenceOnClasspath_notDuplicated() {
    final var appMain = config("app", "classes", List.of(reactorTarget("app")));
    final var graph = WorkspaceModuleGraph.build(List.of(appMain));
    assertThat(graph.referenceSearchScope(appMain)).containsExactly(appMain);
  }

  @Test
  void downstreamModuleDirs_leafModule_returnsSelfOnly() {
    final var coreMain = config("core", "classes", List.of());
    final var otherMain = config("other", "classes", List.of());
    final var graph = WorkspaceModuleGraph.build(List.of(coreMain, otherMain));
    assertThat(graph.downstreamModuleDirs(LATHE_DIR.resolve("other")))
        .containsExactly(LATHE_DIR.resolve("other"));
  }

  @Test
  void downstreamModuleDirs_transitiveDependents_includesSelfAndAllDownstream() {
    final var apiMain = config("api", "classes", List.of());
    final var serviceMain = config("service", "classes", List.of(reactorTarget("api")));
    final var appMain = config("app", "classes", List.of(reactorTarget("service")));
    final var graph = WorkspaceModuleGraph.build(List.of(apiMain, serviceMain, appMain));

    assertThat(graph.downstreamModuleDirs(LATHE_DIR.resolve("api")))
        .containsExactlyInAnyOrder(
            LATHE_DIR.resolve("api"), LATHE_DIR.resolve("service"), LATHE_DIR.resolve("app"));
    // A downstream module carries only itself; its upstream is unaffected by its edits.
    assertThat(graph.downstreamModuleDirs(LATHE_DIR.resolve("app")))
        .containsExactly(LATHE_DIR.resolve("app"));
  }

  @Test
  void downstreamModuleDirs_unknownModule_returnsSelfOnly() {
    final var coreMain = config("core", "classes", List.of());
    final var graph = WorkspaceModuleGraph.build(List.of(coreMain));
    assertThat(graph.downstreamModuleDirs(LATHE_DIR.resolve("ghost")))
        .containsExactly(LATHE_DIR.resolve("ghost"));
  }

  @Test
  void upstreamFirst_ordersDependenciesBeforeDependents() {
    // Chain api -> service -> app: order is fully pinned.
    final var apiMain = config("api", "classes", List.of());
    final var serviceMain = config("service", "classes", List.of(reactorTarget("api")));
    final var appMain = config("app", "classes", List.of(reactorTarget("service")));
    final var chain = WorkspaceModuleGraph.build(List.of(apiMain, serviceMain, appMain));

    assertThat(
            chain.upstreamFirst(
                Set.of(
                    LATHE_DIR.resolve("app"),
                    LATHE_DIR.resolve("api"),
                    LATHE_DIR.resolve("service"))))
        .containsExactly(
            LATHE_DIR.resolve("api"), LATHE_DIR.resolve("service"), LATHE_DIR.resolve("app"));

    // Diamond api -> {left, right} -> app: the shared dependency leads, the sink trails, siblings
    // tie.
    final var leftMain = config("left", "classes", List.of(reactorTarget("api")));
    final var rightMain = config("right", "classes", List.of(reactorTarget("api")));
    final var app2Main =
        config("app", "classes", List.of(reactorTarget("left"), reactorTarget("right")));
    final var diamond = WorkspaceModuleGraph.build(List.of(apiMain, leftMain, rightMain, app2Main));

    assertThat(
            diamond.upstreamFirst(
                Set.of(
                    LATHE_DIR.resolve("app"),
                    LATHE_DIR.resolve("left"),
                    LATHE_DIR.resolve("right"),
                    LATHE_DIR.resolve("api"))))
        .startsWith(LATHE_DIR.resolve("api"))
        .endsWith(LATHE_DIR.resolve("app"));
  }

  @Test
  void levels_diamondWithTestTreesAndAnUnrelatedModule_groupsIndependentTreesTogether() {
    final var apiMain = config("api", "classes", List.of());
    final var apiTest = config("api", "test-classes", List.of(reactorTarget("api")));
    final var leftMain = config("left", "classes", List.of(reactorTarget("api")));
    final var rightMain = config("right", "classes", List.of(reactorTarget("api")));
    final var appMain =
        config("app", "classes", List.of(reactorTarget("left"), reactorTarget("right")));
    final var coreMain = config("core", "classes", List.of());

    assertThat(
            WorkspaceModuleGraph.levels(
                List.of(apiMain, coreMain, apiTest, leftMain, rightMain, appMain)))
        .as(
            "the shared dependency and the unrelated module first, its dependents next, the sink last")
        .containsExactly(
            List.of(apiMain, coreMain), List.of(apiTest, leftMain, rightMain), List.of(appMain));
    assertThat(WorkspaceModuleGraph.levels(List.of(leftMain, rightMain)))
        .as("siblings without their changed dependency share one level")
        .containsExactly(List.of(leftMain, rightMain));
    assertThat(WorkspaceModuleGraph.levels(List.of())).isEmpty();
  }

  // A Gradle source set compiled against main (a demo set) is no test tree, so nothing orders it
  // after main in the list: its level still follows main's, or the two write side by side and the
  // demo tree compiles against main's old classes.
  @Test
  void levels_sourceSetOnItsMainTree_givenInEitherOrder_writesMainFirst() {
    final var coreMain = config("core", "classes", List.of());
    final var coreDemo = config("core", "classes-demo", List.of(reactorTarget("core")));

    assertThat(WorkspaceModuleGraph.levels(List.of(coreDemo, coreMain)))
        .containsExactly(List.of(coreMain), List.of(coreDemo));
    assertThat(WorkspaceModuleGraph.levels(List.of(coreMain, coreDemo)))
        .containsExactly(List.of(coreMain), List.of(coreDemo));
  }

  // core is a processor built on api, and app only runs it: written beside either, app would load a
  // processor whose classes do not match each other.
  @Test
  void levels_processorBuiltInTheReactor_writesItBeforeTheTreesThatRunIt() {
    final var apiMain = config("api", "classes", List.of());
    final var coreMain = config("core", "classes", List.of(reactorTarget("api")));
    final var appMain =
        config(
            "app",
            "classes",
            List.of(),
            List.of(reactorTarget("core"), reactorTarget("api")),
            null);

    assertThat(WorkspaceModuleGraph.levels(List.of(appMain, coreMain, apiMain)))
        .containsExactly(List.of(apiMain), List.of(coreMain), List.of(appMain));
  }

  // A parent POM gives every module the processor path, the modules the processor is built on too.
  @Test
  void levels_processingTurnedOff_ignoresTheProcessorPath() {
    final var apiMain =
        config("api", "classes", List.of(), List.of(reactorTarget("core")), LatheFlags.PROC_NONE);
    final var coreMain = config("core", "classes", List.of(reactorTarget("api")));

    assertThat(WorkspaceModuleGraph.levels(List.of(apiMain, coreMain)))
        .containsExactly(List.of(apiMain), List.of(coreMain));
  }

  @Test
  void referenceSearchScope_moduleThatOnlyRunsTheProcessor_notIncluded() {
    final var coreMain = config("core", "classes", List.of());
    final var appMain = config("app", "classes", List.of(), List.of(reactorTarget("core")), null);
    final var graph = WorkspaceModuleGraph.build(List.of(coreMain, appMain));

    assertThat(graph.referenceSearchScope(coreMain)).containsExactly(coreMain);
  }

  @Test
  void levels_treesOnEachOthersPath_placesEachOnce() {
    final var leftMain = config("left", "classes", List.of(reactorTarget("right")));
    final var rightMain = config("right", "classes", List.of(reactorTarget("left")));

    assertThat(WorkspaceModuleGraph.levels(List.of(leftMain, rightMain)))
        .containsExactly(List.of(rightMain), List.of(leftMain));
  }
}
