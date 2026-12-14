package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;

// A declaration as written, from its first annotation or modifier through its end: lines startLine
// to endLine, 0-based. A long one is cut: lines keeps its first lines and omittedLines counts the
// rest, which run to endLine.
public record LatheSource(int startLine, int endLine, List<String> lines, int omittedLines) {

  public LatheSource {
    ValidCheck.check()
        .isNonNegative(startLine, "startLine")
        .assertTrue(endLine >= startLine, "endLine")
        .notNull(lines, "lines")
        .isNonNegative(omittedLines, "omittedLines")
        .validate();
    lines = List.copyOf(lines);
  }
}
