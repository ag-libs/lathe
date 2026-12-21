package io.github.aglibs.lathe.install;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

public final class PluginProps {

  static final String GROUP_ID = "io.github.ag-libs";
  static final String SERVER_ARTIFACT_ID = "lathe-server";
  static final String MCP_SERVER_ARTIFACT_ID = "lathe-mcp-server";
  static final String TEST_RUNNER_ARTIFACT_ID = "lathe-test-runner";

  private static final Properties PROPS =
      load("/META-INF/maven/%s/lathe-install/pom.properties".formatted(GROUP_ID));
  private static final Properties PINNED_JUNIT = load("pinned-junit.properties");

  private PluginProps() {}

  static String groupId() {
    return GROUP_ID;
  }

  public static String version() {
    return PROPS.getProperty("version");
  }

  static String junitVersion() {
    return PINNED_JUNIT.getProperty("junit.version");
  }

  private static Properties load(final String resource) {
    final var props = new Properties();
    try (final InputStream in = PluginProps.class.getResourceAsStream(resource)) {
      if (in != null) {
        props.load(in);
      }
    } catch (final IOException ignored) {
    }
    return props;
  }
}
