package io.github.aglibs.lathe.server;

import io.github.aglibs.lathe.analysis.ReferenceTarget;
import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.WorkspaceEdit;

// A rename's edit, null when there is nothing to edit, the occurrences it left in generated source
// for their generator to rewrite, and the symbol it renames, null when it renames none.
record RenameEdit(WorkspaceEdit edit, List<Location> leftInGenerated, ReferenceTarget target) {

  RenameEdit {
    ValidCheck.check().notNull(leftInGenerated, "leftInGenerated").validate();
    leftInGenerated = List.copyOf(leftInGenerated);
  }

  static RenameEdit none() {
    return new RenameEdit(null, List.of(), null);
  }
}
