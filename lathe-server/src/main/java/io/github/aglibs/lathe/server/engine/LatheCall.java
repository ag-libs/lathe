package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;

/**
 * One end of a call-hierarchy edge: the caller/callee method and the call-site (or decl) location,
 * with the next level of the hierarchy below it when one was asked for. A method expanded elsewhere
 * in the answer is not expanded again: expandedElsewhere marks it, which also cuts a cycle.
 */
public record LatheCall(
    String name, LatheLocation location, List<LatheCall> calls, boolean expandedElsewhere) {

  public LatheCall {
    ValidCheck.check()
        .notNull(name, "name")
        .notNull(location, "location")
        .notNull(calls, "calls")
        .validate();
    calls = List.copyOf(calls);
  }

  public LatheCall(final String name, final LatheLocation location) {
    this(name, location, List.of(), false);
  }
}
