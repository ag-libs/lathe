package io.github.aglibs.lathe.server.run;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.LatheLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SourceSetScopeTest {

  // A class compiled into a Gradle source set's tree, as a sync leaves it: the tree's params and
  // its mirror.
  private static void mirror(final Path workspaceRoot, final String tree, final String className)
      throws IOException {
    final Path moduleDir = workspaceRoot.resolve(LatheLayout.LATHE_DIR).resolve("app");
    final Path classFile = moduleDir.resolve(tree).resolve(className.replace('.', '/') + ".class");
    Files.createDirectories(classFile.getParent());
    Files.writeString(classFile, "");
    Files.writeString(moduleDir.resolve(LatheLayout.paramsFileName(tree)), "{}");
  }

  // Only in integrationTest's tree: that tree, whose launch its tests replay from. Also in the test
  // tree, or in no tree at all: none, the module's own launches decide, as before.
  @Test
  void treeOf_classOnlyInASourceSetTree_namesThatTree(@TempDir final Path ws) throws IOException {
    mirror(ws, LatheLayout.sourceSetTree("integrationTest"), "com.example.app.BookIT");
    mirror(ws, LatheLayout.sourceSetTree("integrationTest"), "com.example.app.Shared");
    mirror(ws, LatheLayout.TEST_CLASSES_DIR, "com.example.app.Shared");

    assertThat(SourceSetScope.treeOf(ws, "app", "com.example.app.BookIT"))
        .contains("classes-integrationTest");
    assertThat(SourceSetScope.treeOf(ws, "app", "com.example.app.Shared")).isEmpty();
    assertThat(SourceSetScope.treeOf(ws, "app", "com.example.app.Missing")).isEmpty();
  }

  // In two source sets' trees: the one with a captured test launch, whichever sorts first; with no
  // launch in either, the first by name.
  @Test
  void treeOf_classInTwoSourceSetTrees_prefersTheCapturedOne(@TempDir final Path ws)
      throws IOException {
    mirror(ws, LatheLayout.sourceSetTree("demo"), "com.example.app.BookDemo");
    mirror(ws, LatheLayout.sourceSetTree("demoTests"), "com.example.app.BookDemo");

    assertThat(SourceSetScope.treeOf(ws, "app", "com.example.app.BookDemo"))
        .contains("classes-demo");

    Files.writeString(
        ws.resolve(LatheLayout.LATHE_DIR)
            .resolve("app")
            .resolve(LatheLayout.testLaunchFile(LatheLayout.sourceSetTree("demoTests"))),
        "{}");

    assertThat(SourceSetScope.treeOf(ws, "app", "com.example.app.BookDemo"))
        .contains("classes-demoTests");
  }
}
