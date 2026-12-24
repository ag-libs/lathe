package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;

/**
 * One module's part of a run over several: whether it has tests the build's test run would take,
 * the run, which says why when it did not happen, and the module's tests the run cannot cover.
 */
public record LatheModuleTests(
    String module, boolean hasTests, LatheTestRun run, List<String> notCovered) {

  public LatheModuleTests {
    ValidCheck.check()
        .notNull(module, "module")
        .notNull(run, "run")
        .notNull(notCovered, "notCovered")
        .validate();
    notCovered = List.copyOf(notCovered);
  }

  /** Whether every test of the module ran: nothing left out, and the run reached its end. */
  public boolean complete() {
    return notCovered.isEmpty() && ranToTheEnd();
  }

  /**
   * Whether what was selected ran to its end. A run that ends well and finds no test is one: the
   * same launch finds none in the build either.
   */
  public boolean ranToTheEnd() {
    return !hasTests
        || run.launched() && run.finished() && (run.total() > 0 || run.exitCode() == 0);
  }

  public boolean passed() {
    return ranToTheEnd() && run.failed() == 0;
  }
}
