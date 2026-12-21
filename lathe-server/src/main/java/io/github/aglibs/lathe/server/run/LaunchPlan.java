package io.github.aglibs.lathe.server.run;

import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.launch.ReactorRewrite;
import io.github.aglibs.lathe.core.launch.TestSelection;
import io.github.aglibs.lathe.core.schema.LaunchMode;
import io.github.aglibs.lathe.core.schema.MainLaunchData;
import io.github.aglibs.lathe.core.schema.TestLaunchData;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public final class LaunchPlan {

  // What the JUnit launcher uses of the platform's commons without commons exporting it.
  private static final List<String> PLATFORM_OPENS =
      List.of(
          "org.junit.platform.commons/org.junit.platform.commons.logging=ALL-UNNAMED",
          "org.junit.platform.commons/org.junit.platform.commons.util=ALL-UNNAMED");

  private LaunchPlan() {}

  public static List<String> forTest(
      final TestLaunchData data,
      final ReactorRewrite reactorRewrite,
      final List<Path> runnerClasspath,
      final List<TestSelection> selections,
      final Path resultsSink,
      final LaunchOverlay overlay,
      final JdwpOptions jdwp) {
    final List<String> modulePath = reactorRewrite.toLathe(data.modulePath());
    final List<String> classPath =
        Stream.concat(data.classPath().stream(), runnerClasspath.stream().map(Path::toString))
            .toList();
    final List<String> rewrittenClassPath = reactorRewrite.toLatheClassPath(classPath);
    final Map<String, String> patchModules = reactorRewrite.toLathe(data.patchModules());

    final var args = baseJavaArgs(data.javaHome(), data.jvmArgs(), overlay.jvmArgs());
    if (jdwp.enabled()) {
      args.add(jdwp.agentArg());
    }

    args.add("-D%s=%s".formatted(LatheFlags.RESULTS_SINK, resultsSink));
    addRuntimeShape(
        args,
        append(modulePath, overlay.modulePathAppend()),
        append(rewrittenClassPath, overlay.classpathAppend()),
        patchModules,
        withPlatformOpens(modulePath, completeAddOpens(patchModules, data.addOpens())),
        data.addReads(),
        data.addExports(),
        data.addModules());
    args.add(LatheLayout.TEST_RUNNER_MAIN_CLASS);
    selections.forEach(selection -> args.addAll(selection.toRunnerArgs()));
    args.addAll(overlay.programArgs());
    return List.copyOf(args);
  }

  public static List<String> forMain(
      final MainLaunchData data,
      final ReactorRewrite reactorRewrite,
      final String mainClass,
      final LaunchOverlay overlay,
      final JdwpOptions jdwp) {
    final List<String> modulePath = reactorRewrite.toLathe(data.modulePath());
    final List<String> classPath = reactorRewrite.toLatheClassPath(data.classPath());

    final var args = baseJavaArgs(data.javaHome(), data.jvmArgs(), overlay.jvmArgs());
    if (jdwp.enabled()) {
      args.add(jdwp.agentArg());
    }

    addRuntimeShape(
        args,
        append(modulePath, overlay.modulePathAppend()),
        append(classPath, overlay.classpathAppend()),
        Map.of(),
        data.addOpens(),
        data.addReads(),
        data.addExports(),
        data.addModules());
    addMainEntry(args, data.mode(), data.mainModule(), mainClass, overlay);
    return List.copyOf(args);
  }

  /**
   * A {@code main} class that lives in a module's test sources: it runs against the module's
   * captured test launch template (which patches the test-classes into the module and carries the
   * test-scope dependency graph), with the user's class as the entry point instead of the JUnit
   * runner — the only faithful way to run a test-scope {@code main}, since its class is not on the
   * main module path. Differs from {@link #forTest} only in the entry point (no runner, no
   * selections, no results sink).
   */
  public static List<String> forTestMain(
      final TestLaunchData data,
      final ReactorRewrite reactorRewrite,
      final String mainClass,
      final LaunchOverlay overlay,
      final JdwpOptions jdwp) {
    final List<String> modulePath = reactorRewrite.toLathe(data.modulePath());
    final List<String> classPath = reactorRewrite.toLatheClassPath(data.classPath());
    final Map<String, String> patchModules = reactorRewrite.toLathe(data.patchModules());

    final var args = baseJavaArgs(data.javaHome(), data.jvmArgs(), overlay.jvmArgs());
    if (jdwp.enabled()) {
      args.add(jdwp.agentArg());
    }

    addRuntimeShape(
        args,
        append(modulePath, overlay.modulePathAppend()),
        append(classPath, overlay.classpathAppend()),
        patchModules,
        completeAddOpens(patchModules, data.addOpens()),
        data.addReads(),
        data.addExports(),
        data.addModules());
    addMainEntry(args, data.mode(), data.mainModule(), mainClass, overlay);
    return List.copyOf(args);
  }

  private static void addMainEntry(
      final List<String> args,
      final LaunchMode mode,
      final String mainModule,
      final String mainClass,
      final LaunchOverlay overlay) {
    if (mode == LaunchMode.MODULE) {
      args.add("-m");
      args.add("%s/%s".formatted(mainModule, mainClass));
    } else {
      args.add(mainClass);
    }

    args.addAll(overlay.programArgs());
  }

  private static ArrayList<String> baseJavaArgs(
      final String javaHome,
      final List<String> templateJvmArgs,
      final List<String> overlayJvmArgs) {
    final var args = new ArrayList<String>();
    args.add(Path.of(javaHome, "bin", "java").toString());
    // First, so the build's and the user's own JVM arguments still override them.
    args.addAll(LatheFlags.UTF8_OUTPUT_JVM_ARGS);
    args.addAll(templateJvmArgs);
    args.addAll(overlayJvmArgs);
    return args;
  }

  private static List<String> append(final List<String> base, final List<String> extra) {
    return Stream.concat(base.stream(), extra.stream()).toList();
  }

  private static void addRuntimeShape(
      final List<String> args,
      final List<String> modulePath,
      final List<String> classPath,
      final Map<String, String> patchModules,
      final List<String> addOpens,
      final List<String> addReads,
      final List<String> addExports,
      final List<String> addModules) {
    addPathOption(args, "--module-path", modulePath);
    addPathOption(args, "--class-path", classPath);
    addPatchModules(args, patchModules);
    addRepeatedOption(args, "--add-opens", addOpens);
    addRepeatedOption(args, "--add-reads", addReads);
    addRepeatedOption(args, "--add-exports", addExports);
    addRepeatedOption(args, "--add-modules", addModules);
  }

  private static void addPathOption(
      final List<String> args, final String option, final List<String> paths) {
    if (paths.isEmpty()) {
      return;
    }

    args.add(option);
    args.add(String.join(File.pathSeparator, paths));
  }

  private static void addPatchModules(
      final List<String> args, final Map<String, String> patchModules) {
    for (final Map.Entry<String, String> entry : patchModules.entrySet()) {
      args.add("--patch-module");
      args.add("%s=%s".formatted(entry.getKey(), entry.getValue()));
    }
  }

  private static void addRepeatedOption(
      final List<String> args, final String option, final List<String> values) {
    for (final String value : values) {
      args.add(option);
      args.add(value);
    }
  }

  // A module with a module-info of its own in its test sources has JUnit on the module path, while
  // the runner brings the launcher on the class path: Surefire's JUnit provider opens commons to
  // it, the one that captures the launch does not.
  private static List<String> withPlatformOpens(
      final List<String> modulePath, final List<String> addOpens) {
    final boolean platformIsModular =
        modulePath.stream()
            .anyMatch(
                entry ->
                    FileUtil.jarVersion(Path.of(entry), LatheLayout.JUNIT_PLATFORM_COMMONS)
                        .isPresent());
    return platformIsModular
        ? Stream.concat(addOpens.stream(), PLATFORM_OPENS.stream()).distinct().toList()
        : addOpens;
  }

  // Captured --add-opens covers only the packages the capturing Surefire fork ran; a package added
  // after capture is missing entirely. Derive the complete set at replay from each patched module's
  // compiled test-classes (kept fresh on save), keeping captured opens that target other modules
  // (JDK/dependency opens the scan cannot see) verbatim.
  private static List<String> completeAddOpens(
      final Map<String, String> patchModules, final List<String> capturedOpens) {
    if (patchModules.isEmpty()) {
      return capturedOpens;
    }

    try {
      final var derived = new ArrayList<String>();
      for (final var entry : patchModules.entrySet()) {
        for (final var pkg : FileUtil.packagesWithClasses(Path.of(entry.getValue()))) {
          derived.add("%s/%s=ALL-UNNAMED".formatted(entry.getKey(), pkg));
        }
      }

      if (derived.isEmpty()) {
        return capturedOpens;
      }

      final var merged = new LinkedHashSet<>(derived);
      for (final String open : capturedOpens) {
        if (!targetsPatchedModule(open, patchModules)) {
          merged.add(open);
        }
      }

      return merged.stream().sorted().toList();
    } catch (final IOException | RuntimeException e) {
      return capturedOpens;
    }
  }

  private static boolean targetsPatchedModule(
      final String open, final Map<String, String> patchModules) {
    final int slash = open.indexOf('/');
    return slash > 0 && patchModules.containsKey(open.substring(0, slash));
  }
}
