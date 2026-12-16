package io.github.aglibs.lathe.server.engine;

import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;
import java.util.Map;
import java.util.Optional;

// Where the symbol is declared and, when it is nowhere to be found, why: what to install when it is
// the JDK's and the workspace has no JDK sources, or the dependency without sources that declares
// it; null otherwise. When asked for, sources holds each target's declaration as written; a target
// with none (a local variable) has no entry.
public record LatheDefinition(
    List<LatheLocation> targets, Map<LatheLocation, LatheSource> sources, String note) {

  public LatheDefinition {
    ValidCheck.check().notNull(targets, "targets").notNull(sources, "sources").validate();
    targets = List.copyOf(targets);
    sources = Map.copyOf(sources);
  }

  public Optional<String> explanation() {
    return Optional.ofNullable(note);
  }

  public Optional<LatheSource> source(final LatheLocation target) {
    return Optional.ofNullable(sources.get(target));
  }
}
