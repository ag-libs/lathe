package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.lathe.core.LatheUri;
import io.github.aglibs.validcheck.ValidCheck;
import java.nio.file.Path;
import java.util.List;

// The result of an applied rename: the new name, the total edits made, the files touched, and the
// first places the old name survives as text (string literals, qualified in resources), of
// mentionCount in all, which the rename left alone. Then the files no synced module compiles that
// name the old name, which it neither edited nor checked. Then the first occurrences it left in
// generated source, of generatedCount in all, which their generator rewrites. Last the touched
// files whose renamed lines the project's formatter rewrote.
public record LatheRename(
    String newName,
    int totalEdits,
    List<LatheFileEdit> files,
    List<LatheLocation> mentions,
    int mentionCount,
    LatheOutside outside,
    List<LatheLocation> generated,
    int generatedCount,
    List<String> formatted) {

  public LatheRename {
    ValidCheck.check()
        .notNull(newName, "newName")
        .notNull(files, "files")
        .notNull(mentions, "mentions")
        .assertTrue(mentionCount >= mentions.size(), "mentionCount")
        .notNull(outside, "outside")
        .notNull(generated, "generated")
        .assertTrue(generatedCount >= generated.size(), "generatedCount")
        .notNull(formatted, "formatted")
        .validate();
    files = List.copyOf(files);
    mentions = List.copyOf(mentions);
    generated = List.copyOf(generated);
    formatted = List.copyOf(formatted);
  }

  // Where the touched files are now: a type rename moved its file, so the asked-about path is gone.
  public List<Path> paths() {
    return files.stream().map(LatheFileEdit::uri).map(LatheUri::toPath).toList();
  }
}
