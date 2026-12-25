package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;

// One failed test: its Class#method id, the exception summary, the line (-1 if unknown), the
// project's frames it was thrown through besides that line, its causes, and the last lines it
// printed, which often explain the failure.
public record LatheTestFailure(
    String test,
    String summary,
    int line,
    List<LatheFailureTrace.Frame> frames,
    List<LatheFailureTrace> causes,
    List<String> output) {

  public LatheTestFailure {
    ValidCheck.check()
        .notNull(test, "test")
        .notNull(summary, "summary")
        .notNull(frames, "frames")
        .notNull(causes, "causes")
        .notNull(output, "output")
        .validate();
    frames = List.copyOf(frames);
    causes = List.copyOf(causes);
    output = List.copyOf(output);
  }
}
