package io.github.aglibs.lathe.server.module;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.validcheck.ValidCheck;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;

// A compile's own excludes: the patterns of Maven's <excludes> or a Gradle source set's, matched
// against a source's path below its root as Plexus and Gradle match them. An Ant pattern takes `**`
// for any number of directories, `*` and `?` within one name, and a trailing `/` for everything
// below; Plexus's `%regex[...]` matches the whole path and `%ant[...]` is an Ant pattern. Each is
// compiled once, as every source of a tree is checked on each scan. A class, not a record: equal by
// its patterns, not by the matchers compiled from them.
public final class SourceFilter {

  public static final SourceFilter NONE = new SourceFilter(List.of());

  private static final String ANY_DIRS = "**";
  private static final String SEPARATOR = "/";
  private static final String REGEX_PREFIX = "%regex[";
  private static final String ANT_PREFIX = "%ant[";
  private static final String PATTERN_SUFFIX = "]";
  // Stands for `**` among a pattern's names, told apart by identity.
  private static final Pattern ANY_DIRS_NAME = Pattern.compile(ANY_DIRS, Pattern.LITERAL);

  private final List<String> excludes;
  private final List<Predicate<String>> matchers;

  public SourceFilter(final List<String> excludes) {
    ValidCheck.check().notNull(excludes, "excludes").validate();
    this.excludes = List.copyOf(excludes);
    final List<Predicate<String>> compiled = new ArrayList<>();
    for (final String exclude : this.excludes) {
      compiled.add(matcher(exclude));
    }

    this.matchers = List.copyOf(compiled);
  }

  public List<String> excludes() {
    return excludes;
  }

  // Whether the compile takes the source at relative, its path below its source root.
  public boolean accepts(final Path relative) {
    final String path = FileUtil.slashed(relative);
    for (final Predicate<String> matcher : matchers) {
      if (matcher.test(path)) {
        return false;
      }
    }

    return true;
  }

  @Override
  public boolean equals(final Object other) {
    return other instanceof final SourceFilter filter && excludes.equals(filter.excludes);
  }

  @Override
  public int hashCode() {
    return excludes.hashCode();
  }

  @Override
  public String toString() {
    return "SourceFilter%s".formatted(excludes);
  }

  private static Predicate<String> matcher(final String pattern) {
    if (pattern.startsWith(REGEX_PREFIX) && pattern.endsWith(PATTERN_SUFFIX)) {
      return Pattern.compile(
              pattern.substring(REGEX_PREFIX.length(), pattern.length() - PATTERN_SUFFIX.length()))
          .asMatchPredicate();
    }

    final String ant =
        pattern.startsWith(ANT_PREFIX) && pattern.endsWith(PATTERN_SUFFIX)
            ? pattern.substring(ANT_PREFIX.length(), pattern.length() - PATTERN_SUFFIX.length())
            : pattern;
    final List<Pattern> names = antNames(ant);
    return path -> matches(names, 0, names(path), 0);
  }

  // The pattern's names, each a regex for one path name, `**` as ANY_DIRS_NAME.
  private static List<Pattern> antNames(final String pattern) {
    final String slashed = pattern.replace('\\', '/');
    final String whole = slashed.endsWith(SEPARATOR) ? slashed + ANY_DIRS : slashed;
    final List<Pattern> names = new ArrayList<>();
    for (final String name : names(whole)) {
      names.add(ANY_DIRS.equals(name) ? ANY_DIRS_NAME : nameRegex(name));
    }

    return names;
  }

  private static List<String> names(final String path) {
    final List<String> names = new ArrayList<>();
    for (final String name : path.split(SEPARATOR)) {
      if (!name.isEmpty()) {
        names.add(name);
      }
    }

    return names;
  }

  private static boolean matches(
      final List<Pattern> pattern, final int at, final List<String> names, final int from) {
    if (at == pattern.size()) {
      return from == names.size();
    }

    if (pattern.get(at) == ANY_DIRS_NAME) {
      for (int next = from; next <= names.size(); next++) {
        if (matches(pattern, at + 1, names, next)) {
          return true;
        }
      }

      return false;
    }

    return from < names.size()
        && pattern.get(at).matcher(names.get(from)).matches()
        && matches(pattern, at + 1, names, from + 1);
  }

  private static Pattern nameRegex(final String name) {
    final var regex = new StringBuilder();
    for (final char c : name.toCharArray()) {
      switch (c) {
        case '*' -> regex.append(".*");
        case '?' -> regex.append('.');
        default -> regex.append(Pattern.quote(String.valueOf(c)));
      }
    }

    return Pattern.compile(regex.toString());
  }
}
