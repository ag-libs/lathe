package io.github.aglibs.lathe.server;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.launch.TestSelectionKind;
import io.github.aglibs.lathe.server.module.ModuleSourceConfig;
import io.github.aglibs.lathe.server.run.TestSource;
import io.github.aglibs.validcheck.ValidCheck;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

// Where the workspace's modules keep their sources, packages and tests, read from the module
// configs and the disk alone: no javac and no session state, so it is covered without a loaded
// workspace. Before the workspace loads there are no configs and no root, and every query answers
// empty.
record SourceLayout(List<ModuleSourceConfig> configs, Path workspaceRoot) {

  private static final Logger LOG = Logger.getLogger(SourceLayout.class.getName());

  SourceLayout {
    ValidCheck.check().notNull(configs, "configs").validate();
    configs = List.copyOf(configs);
  }

  // A file's module and whether its tree is test code: the config whose source root holds it most
  // closely, as a test root may lie inside a main one (`src`, `src/test`). A file in no tree (a
  // dependency's, a build's own output) has none.
  Optional<Placement> placementOf(final Path file) {
    ModuleSourceConfig closest = null;
    int closestDepth = -1;
    for (final ModuleSourceConfig config : configs) {
      for (final Path root : config.sourceRoots()) {
        if (file.startsWith(root) && root.getNameCount() > closestDepth) {
          closest = config;
          closestDepth = root.getNameCount();
        }
      }
    }

    return Optional.ofNullable(closest)
        .map(config -> new Placement(moduleRel(config), config.isTestTree()));
  }

  record Placement(String moduleRel, boolean test) {
    Placement {
      ValidCheck.check().notNull(moduleRel, "moduleRel").validate();
    }
  }

  // A module's .lathe directory as the reactor-relative module path the tools and the sync use.
  static String moduleRel(final Path workspaceRoot, final Path moduleDir) {
    return FileUtil.slashed(workspaceRoot.resolve(LatheLayout.LATHE_DIR).relativize(moduleDir));
  }

  // The module's reactor-relative path, as the tools and the sync name it.
  String moduleRel(final ModuleSourceConfig config) {
    return moduleRel(workspaceRoot, config.moduleDir());
  }

  // The module's directory under .lathe/, the inverse of moduleRel.
  static Path moduleLatheDir(final Path workspaceRoot, final String moduleRel) {
    return workspaceRoot.resolve(LatheLayout.LATHE_DIR).resolve(moduleRel);
  }

  List<String> modules() {
    return configs.stream().map(config -> moduleRel(config)).distinct().sorted().toList();
  }

  List<String> testModules() {
    return testConfigs().stream().map(config -> moduleRel(config)).distinct().sorted().toList();
  }

  // A source set's own tree is left out, as from the context: a type created in one of its
  // packages would land in another source set.
  List<PackageEntry> packages(final String moduleRel) {
    return configs.stream()
        .filter(config -> moduleRel(config).equals(moduleRel))
        .filter(config -> !isSourceSetTree(config))
        .flatMap(SourceLayout::packageEntries)
        .distinct()
        .sorted(Comparator.comparing(PackageEntry::pkg).thenComparing(PackageEntry::scope))
        .toList();
  }

  // Where a new type of the kind may go: each package of each module, once per scope it exists in,
  // ranked for the file the user is in -- its own package, then the rest of its module, then the
  // other modules -- with the scope the kind targets first in each rank (a test lands in the test
  // root), then by module, package and scope.
  // With a package, only that package's destinations, best first. The context may be null. A
  // source set's own tree is left out, as from packages(). It walks every module's source trees, so
  // it is not for the event loop.
  List<TypeDestination> destinations(
      final ContextInfo context, final TypeKind kind, final String pkg) {
    final String scope = (kind == TypeKind.TEST ? SourceScope.TEST : SourceScope.MAIN).wire;
    final Comparator<TypeDestination> order =
        Comparator.comparing(TypeDestination::module)
            .thenComparing(TypeDestination::pkg)
            .thenComparing(TypeDestination::scope);
    final Comparator<TypeDestination> ranked =
        pkg.isEmpty()
            ? Comparator.comparingInt((TypeDestination destination) -> rank(destination, context))
                .thenComparing(destination -> !destination.scope().equals(scope))
                .thenComparing(order)
            : Comparator.comparingInt(
                    (TypeDestination destination) -> -preference(destination, context, scope))
                .thenComparing(order);
    return configs.stream()
        .filter(config -> !isSourceSetTree(config))
        .flatMap(
            config ->
                packageEntries(config)
                    .filter(entry -> !entry.pkg().isEmpty())
                    .map(
                        entry ->
                            new TypeDestination(moduleRel(config), entry.scope(), entry.pkg())))
        .filter(destination -> pkg.isEmpty() || destination.pkg().equals(pkg))
        .distinct()
        .sorted(ranked)
        .toList();
  }

  private static int rank(final TypeDestination destination, final ContextInfo context) {
    final boolean inModule = context != null && destination.module().equals(context.moduleRel());
    if (inModule && !context.pkg().isEmpty() && destination.pkg().equals(context.pkg())) {
      return 0;
    }

    if (inModule) {
      return 1;
    }

    return 2;
  }

  // For a typed package: the user's module counts more than the kind's scope.
  private static int preference(
      final TypeDestination destination, final ContextInfo context, final String scope) {
    final int module = context != null && destination.module().equals(context.moduleRel()) ? 2 : 0;
    return module + (destination.scope().equals(scope) ? 1 : 0);
  }

  // A module's base package, the JPMS convention's module name: the longest common prefix, on dot
  // boundaries, of its main packages; empty when it has none.
  String basePackage(final String moduleRel) {
    final List<String> mains =
        packages(moduleRel).stream()
            .filter(entry -> entry.scope().equals(SourceScope.MAIN.wire))
            .map(PackageEntry::pkg)
            .filter(pkg -> !pkg.isEmpty())
            .toList();
    return mains.stream().reduce(SourceLayout::commonPackage).orElse("");
  }

  private static String commonPackage(final String first, final String second) {
    final String[] a = first.split("\\.");
    final String[] b = second.split("\\.");
    int shared = 0;
    while (shared < Math.min(a.length, b.length) && a[shared].equals(b[shared])) {
      shared++;
    }

    return String.join(".", Arrays.asList(a).subList(0, shared));
  }

  // A source set's own tree has no place in the create-type scopes yet, so a file there has no
  // context: one created from it would land in another source set.
  ContextInfo resolveContext(final Path path) {
    return configs.stream()
        .filter(config -> !isSourceSetTree(config))
        .flatMap(config -> contextIn(config, path).stream())
        .findFirst()
        .orElse(null);
  }

  // The real (non-generated) source directory a new file of the module and scope lands in.
  Path sourceRootFor(final String moduleRel, final SourceScope scope) {
    return configsFor(moduleRel).stream()
        .filter(config -> scope.sourceTree.equals(config.sourceTree()))
        .flatMap(config -> primarySourceRoot(config).stream())
        .findFirst()
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "no %s source root for module '%s'"
                        .formatted(scope, LatheLayout.displayedModule(moduleRel))));
  }

  // Test selectors to run for a directory, from the real reactor layout, not the path string.
  // A dir inside a module's test tree runs just that package (selectPackage recurses); the
  // source root, or anything above it (module root, src/), runs every test package in one
  // launch. A dir enclosing more than one module (the reactor root) resolves to nothing.
  DirRun dirRun(final Path dirPath) {
    final List<ModuleSourceConfig> testConfigs = testConfigs();

    for (final ModuleSourceConfig config : testConfigs) {
      final Optional<Path> root = primarySourceRoot(config);
      if (root.isEmpty() || !dirPath.startsWith(root.get())) {
        continue;
      }

      final String pkg = packageOf(root.get(), dirPath);
      final String moduleRel = moduleRel(config);
      if (pkg.isEmpty()) {
        return moduleRun(moduleRel);
      }

      return new DirRun(
          moduleRel, List.of(new DirRun.Selector(TestSelectionKind.PACKAGE.name(), pkg)));
    }

    // At or above a module's test tree (module root, src/): its real test root is a descendant
    // of the dir -- deterministic, no path parsing. Only when exactly one module lives under it;
    // several is a multi-module directory, which is not run.
    final List<ModuleSourceConfig> enclosed =
        testConfigs.stream().filter(config -> testRootUnder(config, dirPath)).toList();
    if (enclosed.size() == 1) {
      return moduleRun(moduleRel(enclosed.get(0)));
    }

    return new DirRun("", List.of());
  }

  // Source file for each test class, resolved from the module's real test source roots by path math
  // (top-level class -> <root>/<pkg>/<Simple>.java, existence-checked). No attribution, so it works
  // for classes whose files were never opened. Unresolved classes get an empty path.
  List<TestSource> testSources(final String moduleRel, final List<String> classNames) {
    final List<Path> roots =
        testConfigs().stream()
            .filter(config -> moduleRel(config).equals(moduleRel))
            .flatMap(config -> config.sourceRoots().stream())
            .toList();
    return classNames.stream()
        .distinct()
        .map(name -> new TestSource(name, sourcePath(roots, name)))
        .toList();
  }

  private List<ModuleSourceConfig> configsFor(final String moduleRel) {
    final List<ModuleSourceConfig> matching =
        configs.stream().filter(config -> moduleRel(config).equals(moduleRel)).toList();
    if (matching.isEmpty()) {
      throw new IllegalStateException("no module for " + moduleRel);
    }

    return matching;
  }

  // The tree whose tests a module's captured test launch runs.
  private List<ModuleSourceConfig> testConfigs() {
    return configs.stream()
        .filter(config -> LatheLayout.TEST_CLASSES_DIR.equals(config.sourceTree()))
        .toList();
  }

  // The package of a file in any tree, from the deepest source root that holds it; empty outside
  // them.
  String filePackage(final Path file) {
    return configs.stream()
        .flatMap(config -> config.sourceRootOf(file).stream())
        .max(Comparator.comparingInt(Path::getNameCount))
        .map(root -> packageOf(root, file.getParent()))
        .orElse("");
  }

  private static boolean isSourceSetTree(final ModuleSourceConfig config) {
    return config.sourceTree().startsWith(LatheLayout.SOURCE_SET_TREE_PREFIX);
  }

  // Every package of the module's test tree, in one launch: its captured test launch runs no other
  // tree's tests.
  DirRun moduleRun(final String moduleRel) {
    final List<DirRun.Selector> selectors =
        testRoots(moduleRel).stream()
            .flatMap(root -> packagesUnder(root).stream())
            .filter(pkg -> !pkg.isEmpty())
            .distinct()
            .map(pkg -> new DirRun.Selector(TestSelectionKind.PACKAGE.name(), pkg))
            .toList();
    return new DirRun(moduleRel, selectors);
  }

  // Every root of the module's test tree, one a build plugin adds too.
  List<Path> testRoots(final String moduleRel) {
    return testConfigs().stream()
        .filter(config -> moduleRel(config).equals(moduleRel))
        .flatMap(config -> config.sourceRoots().stream())
        .distinct()
        .filter(Files::isDirectory)
        .toList();
  }

  private Optional<ContextInfo> contextIn(final ModuleSourceConfig config, final Path path) {
    return primarySourceRoot(config)
        .filter(path::startsWith)
        .map(
            root ->
                new ContextInfo(
                    moduleRel(config), scopeWire(config), packageOf(root, path.getParent())));
  }

  // The real (non-generated) source directory a new file lands in.
  private static Optional<Path> primarySourceRoot(final ModuleSourceConfig config) {
    return config.sourceRoots().stream().findFirst();
  }

  private static boolean testRootUnder(final ModuleSourceConfig config, final Path dirPath) {
    return primarySourceRoot(config).filter(root -> root.startsWith(dirPath)).isPresent();
  }

  private static String sourcePath(final List<Path> roots, final String className) {
    final int inner = className.indexOf('$');
    final String topLevel = inner < 0 ? className : className.substring(0, inner);
    final String rel = topLevel.replace('.', '/') + ".java";
    for (final Path root : roots) {
      final Path candidate = root.resolve(rel);
      if (Files.isRegularFile(candidate)) {
        return candidate.toString();
      }
    }
    return "";
  }

  private static Stream<PackageEntry> packageEntries(final ModuleSourceConfig config) {
    final String scope = scopeWire(config);
    return primarySourceRoot(config).stream()
        .flatMap(root -> packagesUnder(root).stream().map(pkg -> new PackageEntry(pkg, scope)));
  }

  private static String scopeWire(final ModuleSourceConfig config) {
    return SourceScope.of(config).wire;
  }

  // A package is a directory that holds Java sources (the parent of each `.java`).
  // Intermediate dirs like `com` are not packages and must not be offered.
  private static List<String> packagesUnder(final Path root) {
    try {
      return FileUtil.walkFiles(root, FileUtil::isJavaFile).stream()
          .map(source -> packageOf(root, source.getParent()))
          .distinct()
          .sorted()
          .toList();
    } catch (final IOException e) {
      LOG.log(Level.WARNING, e, () -> "[packages] scan failed under %s".formatted(root));
      return List.of();
    }
  }

  private static String packageOf(final Path root, final Path dir) {
    return root.relativize(dir).toString().replace(root.getFileSystem().getSeparator(), ".");
  }
}
