package io.github.aglibs.lathe.mcp;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.Json;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.LatheWorkspace;
import io.github.aglibs.lathe.core.Platform;
import io.github.aglibs.lathe.core.Stopwatch;
import io.github.aglibs.lathe.core.schema.ModuleConfigData;
import io.github.aglibs.validcheck.ValidCheck;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Sets up a linked worktree that has no {@code .lathe/} from its main checkout's, so the first call
 * about a new worktree is answered without a build of its own: the main checkout's {@code .lathe/}
 * copied, its paths moved to the worktree, and the sources build plugins generated copied beside
 * them. What the copy gets wrong the server already finds: it recompiles every source whose content
 * differs from what was compiled, and reports {@code Sync required} for a build file that differs
 * from the one synced.
 */
final class WorktreeSeed {

  private static final Logger LOG = Logger.getLogger(WorktreeSeed.class.getName());

  private static final String JSON_SUFFIX = ".json";
  // Beside .lathe/ while it is filled, one for each seed, so a crash, a build or another session
  // seeding at the same moment never leaves half of one.
  private static final String SEEDING_PREFIX = ".lathe.seeding-";
  // What a writer of the main checkout's .lathe/ leaves while it works: a file written beside its
  // target before the rename into place, and the locks of a running build. Neither belongs in a
  // copy.
  private static final String TEMP_SUFFIX = ".tmp";

  // The workspace a worktree with no .lathe/ is seeded from: its root in the main checkout, and
  // the root at the same place in the worktree.
  record Source(Path main, Path mainRoot, Path root) {
    Source {
      ValidCheck.check()
          .notNull(main, "main")
          .notNull(mainRoot, "mainRoot")
          .notNull(root, "root")
          .validate();
    }
  }

  private WorktreeSeed() {}

  // What dir, a directory in worktree with no .lathe/ above it, is seeded from: the main checkout's
  // workspace at the same place in the checkout. Empty when the main checkout has none.
  static Optional<Source> source(final Path worktree, final Path dir) {
    return LatheWorkspace.mainCheckout(worktree)
        .flatMap(
            main ->
                LatheWorkspace.nearestRoot(main.resolve(worktree.relativize(dir)), main)
                    .map(
                        mainRoot ->
                            new Source(
                                main, mainRoot, worktree.resolve(main.relativize(mainRoot)))));
  }

  /**
   * Seeds the workspace that dir, a directory in worktree with no {@code .lathe/} above it, belongs
   * to: the main checkout's at the same place in the checkout. Returns its root, or empty when the
   * main checkout has none to seed from.
   */
  static Optional<Path> seed(final Path worktree, final Path dir) throws IOException {
    final Optional<Source> source = source(worktree, dir);
    if (source.isEmpty()) {
      return Optional.empty();
    }

    final Path main = source.get().main();
    final Path mainRoot = source.get().mainRoot();

    final var watch = Stopwatch.start();
    final Path root = source.get().root();
    final Path latheDir = root.resolve(LatheLayout.LATHE_DIR);
    final Path seeding = Files.createTempDirectory(Files.createDirectories(root), SEEDING_PREFIX);
    final int rewritten;
    try {
      FileUtil.copyLiveDir(
          mainRoot.resolve(LatheLayout.LATHE_DIR), seeding, WorktreeSeed::belongsInACopy);
      rewritten = rewritePaths(seeding, spellings(main), worktree);
      // A .lathe/ a build or another session put there meanwhile is kept, and this copy dropped.
      if (!FileUtil.moveDirUnlessPresent(seeding, latheDir)) {
        LOG.info(() -> "[seed] %s appeared meanwhile, kept".formatted(latheDir));
        return Optional.of(root);
      }
    } finally {
      FileUtil.deleteDir(seeding);
    }

    // Into the worktree only once its .lathe/ is in place, so a seed that fails leaves nothing.
    final int generated = copyGeneratedRoots(latheDir, main, worktree);
    LOG.info(
        () ->
            "[seed] %s from %s json=%d generated-roots=%d %dms"
                .formatted(root, mainRoot, rewritten, generated, watch.elapsedMs()));
    return Optional.of(root);
  }

  private static boolean belongsInACopy(final Path file) {
    final String name = file.getFileName().toString();
    return !name.endsWith(TEMP_SUFFIX) && !name.endsWith(LatheLayout.CACHE_LOCK_SUFFIX);
  }

  // git records the main checkout by its real path; the build wrote its paths as it was started,
  // which may go through a symlink.
  private static Set<Path> spellings(final Path main) throws IOException {
    return Set.copyOf(List.of(main, main.toRealPath()));
  }

  // Every path in the JSON files that is the main checkout or below it, in any of its spellings,
  // now
  // names the worktree's.
  private static int rewritePaths(final Path lathe, final Set<Path> main, final Path worktree)
      throws IOException {
    final Pattern mainPath = mainPath(main, Platform.WINDOWS);
    final String replacement = Matcher.quoteReplacement(jsonText(worktree.toString()));
    int rewritten = 0;
    for (final Path file :
        FileUtil.walkFiles(lathe, path -> path.getFileName().toString().endsWith(JSON_SUFFIX))) {
      final String json = Files.readString(file, StandardCharsets.UTF_8);
      final String moved = mainPath.matcher(json).replaceAll(replacement);
      if (!moved.equals(json)) {
        FileUtil.writeAtomically(file.getParent(), file, moved, false);
        rewritten++;
      }
    }

    return rewritten;
  }

  // The main checkout's path as JSON writes it (Gson escapes a path's '\' and '='), only where it
  // ends or a separator follows, so a sibling whose name starts the same (repo-feature beside repo)
  // stays. Windows paths ignore case, and the drive letter's case is whatever the shell that
  // started the build used.
  static Pattern mainPath(final Set<Path> main, final boolean ignoreCase) {
    final String anyMain =
        main.stream()
            .map(spelling -> Pattern.quote(jsonText(spelling.toString())))
            .collect(Collectors.joining("|"));
    return Pattern.compile(
        "(?:%s)(?=%s|%s)"
            .formatted(anyMain, Pattern.quote("\""), Pattern.quote(jsonText(File.separator))),
        ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
  }

  // A string as it appears inside a JSON string literal.
  static String jsonText(final String value) {
    final String quoted = Json.toJson(value);
    return quoted.substring(1, quoted.length() - 1);
  }

  // The source roots a build plugin generated (under the module's build directory, which git
  // ignores, so a new worktree has none): copied from the main checkout when the worktree lacks
  // them. A source root outside the build directory that the worktree lacks is one its branch
  // removed, and stays removed.
  private static int copyGeneratedRoots(final Path lathe, final Path main, final Path worktree)
      throws IOException {
    final var missing = new LinkedHashSet<Path>();
    for (final Path params : FileUtil.walkFiles(lathe, LatheLayout::isParamsFile)) {
      final ModuleConfigData module = Json.read(params, ModuleConfigData.class);
      if (module.buildDir() == null) {
        continue;
      }

      final Path buildDir = Path.of(module.buildDir());
      for (final String sourceRoot : sourceRoots(module)) {
        final Path generated = Path.of(sourceRoot);
        if (generated.startsWith(buildDir)
            && generated.startsWith(worktree)
            && Files.notExists(generated)) {
          missing.add(generated);
        }
      }
    }

    int copied = 0;
    for (final Path generated : missing) {
      final Path source = main.resolve(worktree.relativize(generated));
      if (Files.isDirectory(source)) {
        // The main checkout's build may be writing it.
        FileUtil.copyLiveDir(source, generated, file -> true);
        copied++;
      }
    }

    return copied;
  }

  private static List<String> sourceRoots(final ModuleConfigData module) {
    return module.generatedSourcesDir() == null
        ? module.sourceRoots()
        : Stream.concat(module.sourceRoots().stream(), Stream.of(module.generatedSourcesDir()))
            .toList();
  }
}
