package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;

/**
 * A references result: the true total, whether the list was capped, the enriched references, how
 * many uses an access filter left out, so an empty answer can say the symbol has uses, and whether
 * the position named a symbol at all, so an unused symbol is not taken for no symbol. Last the Java
 * files no synced module compiles that name it, which the search did not read.
 */
public record LatheReferences(
    int total,
    boolean truncated,
    List<LatheReference> references,
    int filteredOut,
    boolean resolved,
    LatheOutside outside) {

  public LatheReferences {
    ValidCheck.check()
        .notNull(references, "references")
        .isNonNegative(filteredOut, "filteredOut")
        .notNull(outside, "outside")
        .validate();
    references = List.copyOf(references);
  }
}
