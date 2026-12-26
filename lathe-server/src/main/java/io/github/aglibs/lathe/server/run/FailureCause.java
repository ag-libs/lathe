package io.github.aglibs.lathe.server.run;

import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;

/**
 * An exception behind a test failure: how it relates to it ("caused by"), its text, and its frames
 * the one it led to lacks.
 */
public record FailureCause(String relation, String message, List<StackFrame> stackTrace) {

  public FailureCause {
    ValidCheck.check()
        .notBlank(relation, "relation")
        .notNull(message, "message")
        .notNull(stackTrace, "stackTrace")
        .validate();
    stackTrace = List.copyOf(stackTrace);
  }
}
