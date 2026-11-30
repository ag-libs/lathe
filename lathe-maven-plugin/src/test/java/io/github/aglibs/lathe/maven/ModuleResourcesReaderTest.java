package io.github.aglibs.lathe.maven;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.core.schema.ResourceRootData;
import java.nio.file.Path;
import java.util.List;
import org.apache.maven.model.Build;
import org.apache.maven.model.Resource;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModuleResourcesReaderTest {

  @TempDir Path tmp;

  // commons-parent's: the module's directory, for LICENSE.txt and NOTICE.txt, main and test.
  @Test
  void read_rootModulesOwnDirectory_leftOutAndTheOthersKept() {
    final MavenProject root = project(tmp);
    root.getBuild().addResource(resource(tmp.resolve("src/main/resources").toString()));
    root.getBuild().addResource(resource(tmp.toString()));
    root.getBuild().addTestResource(resource(tmp.resolve("src/test/resources").toString()));
    root.getBuild().addTestResource(resource(tmp.toString()));

    assertThat(ModuleResourcesReader.read(tmp, List.of(root)))
        .containsExactly(
            new ResourceRootData("src/main/resources", "target/classes", "", false, "."),
            new ResourceRootData("src/test/resources", "target/test-classes", "", false, "."));
  }

  @Test
  void read_submodulesOwnDirectoryOrOneAboveIt_leftOut() {
    final Path basedir = tmp.resolve("group/app");
    final MavenProject app = project(basedir);
    for (final String directory :
        List.of(basedir.toString(), ".", "..", "../..", tmp.toString(), "src/../")) {
      app.getBuild().addResource(resource(directory));
    }

    assertThat(ModuleResourcesReader.read(tmp, List.of(app))).isEmpty();
  }

  // A directory inside the module, or a sibling whose name starts with the module's.
  @Test
  void read_directoryThatDoesNotHoldTheModule_kept() {
    final MavenProject app = project(tmp.resolve("app"));
    app.getBuild().addResource(resource("conf"));
    app.getBuild().addResource(resource(tmp.resolve("app-shared").toString()));

    assertThat(ModuleResourcesReader.read(tmp, List.of(app)))
        .extracting(ResourceRootData::directory)
        .containsExactly("app/conf", "app-shared");
  }

  private static Resource resource(final String directory) {
    final var resource = new Resource();
    resource.setDirectory(directory);
    return resource;
  }

  private static MavenProject project(final Path basedir) {
    final var build = new Build();
    build.setOutputDirectory(basedir.resolve("target/classes").toString());
    build.setTestOutputDirectory(basedir.resolve("target/test-classes").toString());
    final var project = new MavenProject();
    project.setFile(basedir.resolve("pom.xml").toFile());
    project.setBuild(build);
    return project;
  }
}
