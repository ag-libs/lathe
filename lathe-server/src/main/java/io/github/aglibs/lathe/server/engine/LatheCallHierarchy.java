package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;

/**
 * A call hierarchy of a symbol, depth levels deep: incoming callers or outgoing callees, each call
 * with the next level below it. total counts every call found, truncated says the cap left some out
 * or stopped the expansion.
 */
public record LatheCallHierarchy(
    boolean incoming, int depth, int total, boolean truncated, List<LatheCall> calls) {

  public LatheCallHierarchy {
    ValidCheck.check()
        .assertTrue(depth >= 1, "depth")
        .isNonNegative(total, "total")
        .notNull(calls, "calls")
        .validate();
    calls = List.copyOf(calls);
  }
}
