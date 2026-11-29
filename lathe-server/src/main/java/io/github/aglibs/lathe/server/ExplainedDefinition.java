package io.github.aglibs.lathe.server;

import io.github.aglibs.lathe.analysis.OtherLanguageDeclaration;
import io.github.aglibs.lathe.analysis.SourcelessDeclaration;
import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;
import java.util.Optional;
import org.eclipse.lsp4j.Location;

// A definition's locations and, when it found none, why: what to install when it named a JDK
// element while the workspace has no JDK sources (note), or the type and its dependency when it
// named a type from a dependency without sources (sourceless), or the language javac cannot read
// a workspace type it named is written in (otherLanguage); each null otherwise.
record ExplainedDefinition(
    List<Location> locations,
    String note,
    SourcelessDeclaration sourceless,
    OtherLanguageDeclaration otherLanguage) {

  ExplainedDefinition {
    ValidCheck.check().notNull(locations, "locations").validate();
    locations = List.copyOf(locations);
  }

  Optional<String> jdkSourcesNote() {
    return Optional.ofNullable(note);
  }

  // The type and its dependency, which fits a member's jump too; each client ends it its own way.
  Optional<String> sourcelessNote() {
    return Optional.ofNullable(sourceless)
        .map(
            declaration ->
                "No source for %s: %s has no sources"
                    .formatted(declaration.typeName(), declaration.dependency()));
  }

  Optional<String> otherLanguageNote() {
    return Optional.ofNullable(otherLanguage)
        .map(
            declaration ->
                "%s is written in %s (%s), which Lathe does not read"
                    .formatted(
                        declaration.typeName(),
                        declaration.language(),
                        declaration.sourceFileName()));
  }
}
