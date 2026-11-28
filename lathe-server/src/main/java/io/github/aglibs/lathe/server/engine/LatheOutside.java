package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;

// The Java files no synced module compiles that name the symbol (a module a profile leaves out, a
// project another build compiles, examples): the first place in each, the first of count in all.
// No tool searched or checked them, so where they name it a full build may still break.
public record LatheOutside(List<LatheLocation> listed, int count) {

  public static final LatheOutside NONE = new LatheOutside(List.of(), 0);

  public LatheOutside {
    ValidCheck.check()
        .notNull(listed, "listed")
        .assertTrue(count >= listed.size(), "count")
        .validate();
    listed = List.copyOf(listed);
  }

  public boolean isEmpty() {
    return count == 0;
  }
}
