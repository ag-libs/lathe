package io.github.aglibs.lathe.server;

import io.github.aglibs.lathe.analysis.TextMentions;
import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.IOUtil;
import io.github.aglibs.lathe.core.LatheUri;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

// The Java files in the workspace that no synced module compiles: those of a module the build's
// profiles leave out, another build's project, examples, templates. No search or rename reads
// them, so where they name the symbol is where a full build may still break.
final class OutsideSources {

  private static final Logger LOG = Logger.getLogger(OutsideSources.class.getName());

  private OutsideSources() {}

  // The first place each such file names it, ordered by file.
  // Skipped: the synced source roots, the build directories the front-ends recorded (build output,
  // wherever the build put it), and hidden directories (.git, .lathe).
  static List<Location> mentioning(
      final Path root,
      final List<Path> sourceRoots,
      final List<Path> buildDirs,
      final String name) {
    final Set<Path> synced =
        Set.copyOf(Stream.concat(sourceRoots.stream(), buildDirs.stream()).toList());
    final var found = new ArrayList<Location>();
    IOUtil.unchecked(
        () ->
            Files.walkFileTree(
                root,
                new SimpleFileVisitor<>() {
                  @Override
                  public FileVisitResult preVisitDirectory(
                      final Path dir, final BasicFileAttributes attrs) {
                    return dir.equals(root) || !skipped(dir, synced)
                        ? FileVisitResult.CONTINUE
                        : FileVisitResult.SKIP_SUBTREE;
                  }

                  @Override
                  public FileVisitResult visitFile(
                      final Path file, final BasicFileAttributes attrs) {
                    if (!FileUtil.isJavaFile(file) || !Files.isReadable(file)) {
                      return FileVisitResult.CONTINUE;
                    }

                    try {
                      firstMention(file, name).ifPresent(found::add);
                    } catch (final IOException e) {
                      return visitFileFailed(file, e);
                    }

                    return FileVisitResult.CONTINUE;
                  }

                  // The list is advice: a directory it cannot read (a container's volume
                  // owned by root), or a file a build deletes meanwhile, must not fail the answer.
                  @Override
                  public FileVisitResult visitFileFailed(final Path file, final IOException e) {
                    LOG.log(Level.WARNING, e, () -> "[outside] %s not searched".formatted(file));
                    return FileVisitResult.CONTINUE;
                  }
                }));
    return found.stream().sorted(Comparator.comparing(Location::getUri)).toList();
  }

  private static boolean skipped(final Path dir, final Set<Path> synced) {
    final String dirName = dir.getFileName().toString();
    return synced.contains(dir) || dirName.startsWith(".");
  }

  private static Optional<Location> firstMention(final Path file, final String name)
      throws IOException {
    final String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    if (!text.contains(name)) {
      return Optional.empty();
    }

    final List<String> lines = text.lines().toList();
    return IntStream.range(0, lines.size())
        .boxed()
        .flatMap(
            line ->
                TextMentions.wordStarts(lines.get(line), name)
                    .limit(1)
                    .mapToObj(column -> new Position(line, column)))
        .findFirst()
        .map(at -> new Location(LatheUri.fromPath(file), new Range(at, at)));
  }
}
