package io.github.aglibs.lathe.maven;

import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.install.SyncException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.IntStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.MavenProject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

// Whether the project registers lathe-maven-extension itself: in .mvn/extensions.xml, or as a
// build extension of the root POM, inherited ones included. A build started with Lathe on
// -Dmaven.ext.class.path cannot tell from inside: that copy wins over the project's, whose pin it
// would then override in every sync that replays it.
final class LatheRegistration {

  static final String EXTENSIONS_FILE = "extensions.xml";
  private static final String EXTENSION_ELEMENT = "extension";
  private static final String GROUP_ID_ELEMENT = "groupId";
  private static final String ARTIFACT_ID_ELEMENT = "artifactId";
  private static final String EXTERNAL_GENERAL_ENTITIES =
      "http://xml.org/sax/features/external-general-entities";
  private static final String EXTERNAL_PARAMETER_ENTITIES =
      "http://xml.org/sax/features/external-parameter-entities";
  private static final String LOAD_EXTERNAL_DTD =
      "http://apache.org/xml/features/nonvalidating/load-external-dtd";

  private LatheRegistration() {}

  // Read from where Maven read .mvn/ for this build: its multiModuleProjectDirectory, else the
  // root.
  static boolean registersLathe(final MavenSession session) {
    final MavenProject rootProject = session.getTopLevelProject();
    final var multiModuleDir = session.getRequest().getMultiModuleProjectDirectory();
    final Path mavenProjectDir =
        multiModuleDir == null ? rootProject.getBasedir().toPath() : multiModuleDir.toPath();
    return registersLathe(mavenProjectDir, rootProject);
  }

  // mavenProjectDir is where Maven reads .mvn/ from (its multiModuleProjectDirectory), which a
  // build started with -f on a module still finds above it.
  static boolean registersLathe(final Path mavenProjectDir, final MavenProject rootProject) {
    return rootProject.getBuildExtensions().stream()
            .anyMatch(extension -> isLathe(extension.getGroupId(), extension.getArtifactId()))
        || inCoreExtensions(mavenProjectDir.resolve(MavenJvmArgs.MVN_DIR).resolve(EXTENSIONS_FILE));
  }

  private static boolean inCoreExtensions(final Path file) {
    if (!Files.isRegularFile(file)) {
      return false;
    }

    final NodeList extensions;
    try {
      extensions = parse(file).getDocumentElement().getElementsByTagName(EXTENSION_ELEMENT);
    } catch (final IOException | ParserConfigurationException | SAXException e) {
      throw new SyncException("lathe:sync failed to read %s".formatted(file), e);
    }

    return IntStream.range(0, extensions.getLength())
        .mapToObj(index -> (Element) extensions.item(index))
        .anyMatch(LatheRegistration::isLatheExtension);
  }

  // The JDK's parser: Maven 3.9 gives plugins Xpp3Dom but not its builder. A DOCTYPE is
  // allowed, as Maven allows it, but nothing outside the file is read. Errors are thrown, not
  // printed to the build's output.
  private static Document parse(final Path file)
      throws IOException, ParserConfigurationException, SAXException {
    final var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature(EXTERNAL_GENERAL_ENTITIES, false);
    factory.setFeature(EXTERNAL_PARAMETER_ENTITIES, false);
    factory.setFeature(LOAD_EXTERNAL_DTD, false);
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    final var builder = factory.newDocumentBuilder();
    builder.setErrorHandler(new DefaultHandler());
    try (final var input = Files.newInputStream(file)) {
      return builder.parse(input);
    }
  }

  private static boolean isLatheExtension(final Element extension) {
    return isLathe(text(extension, GROUP_ID_ELEMENT), text(extension, ARTIFACT_ID_ELEMENT));
  }

  private static String text(final Element parent, final String name) {
    final NodeList children = parent.getElementsByTagName(name);
    return children.getLength() == 0 ? "" : children.item(0).getTextContent().trim();
  }

  private static boolean isLathe(final String groupId, final String artifactId) {
    return LatheLayout.Maven.LATHE_GROUP_ID.equals(groupId)
        && LatheLayout.Maven.EXTENSION_ARTIFACT_ID.equals(artifactId);
  }
}
