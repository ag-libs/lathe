package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;

/**
 * An exception behind a failed test: how it relates to the failure ("caused by"), its text, and the
 * first of its stack frames that are in the project's own sources.
 */
public record LatheFailureTrace(String relation, String summary, List<Frame> frames) {

  public LatheFailureTrace {
    ValidCheck.check()
        .notBlank(relation, "relation")
        .notNull(summary, "summary")
        .notNull(frames, "frames")
        .validate();
    frames = List.copyOf(frames);
  }

  /** A frame by its source's path in the workspace, its line, and its method. */
  public record Frame(String path, int line, String method) {

    public Frame {
      ValidCheck.check().notBlank(path, "path").notBlank(method, "method").validate();
    }
  }
}
