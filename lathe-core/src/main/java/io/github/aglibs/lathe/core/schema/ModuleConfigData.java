package io.github.aglibs.lathe.core.schema;

import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.validcheck.ValidCheck;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

public record ModuleConfigData(
    String sourceTree,
    String outputDir,
    String generatedSourcesDir,
    List<String> sourceRoots,
    List<String> classpath,
    List<String> modulepath,
    List<String> processorPath,
    String release,
    String encoding,
    boolean parameters,
    boolean enablePreview,
    String proc,
    List<String> compilerArgs,
    AnalysisMode analysisMode,
    // True when outputDir is the build's own compiled output, read directly (OpenJDK modules and
    // build tools); false when Lathe mirrors it into .lathe/ (Maven/Gradle).
    boolean externalOutput,
    // Whether the tree is test code, as the build tool counts it: Maven's test compile, a Gradle
    // source set by Gradle's own convention. Decides go-to-test and suggestions, never visibility.
    // A params file written before the flag existed has none: its test tree is test-classes.
    Boolean testCode,
    // The build tool's own output directory (Maven's target, Gradle's build), when the capture
    // knows it: a source root under it is written by a build task, not by hand.
    String buildDir,
    // The compile's own excludes, as Ant patterns relative to a source root (Maven's <excludes>, a
    // Gradle source set's): a file they match is no source of the tree. Includes are not kept: a
    // second execution that compiles only module-info.java into the same output would narrow the
    // whole tree to it. A params file written before them has none.
    List<String> excludes) {

  public ModuleConfigData {
    encoding = Objects.requireNonNullElse(encoding, "UTF-8");
    analysisMode = Objects.requireNonNullElse(analysisMode, AnalysisMode.CLASSPATH);
    sourceRoots = sourceRoots != null ? List.copyOf(sourceRoots) : List.of();
    classpath = classpath != null ? List.copyOf(classpath) : List.of();
    modulepath = modulepath != null ? List.copyOf(modulepath) : List.of();
    processorPath = processorPath != null ? List.copyOf(processorPath) : List.of();
    compilerArgs = compilerArgs != null ? List.copyOf(compilerArgs) : List.of();
    // An <exclude> of an empty property reaches the capture as null or blank: it excludes nothing,
    // and must not fail the build that records it.
    excludes =
        excludes == null
            ? List.of()
            : excludes.stream().filter(ModuleConfigData::isPattern).toList();
    ValidCheck.check()
        .notNull(sourceTree, "sourceTree")
        .notNull(outputDir, "outputDir")
        .when(buildDir != null, v -> v.assertTrue(Path.of(buildDir).isAbsolute(), "buildDir"))
        .validate();
    testCode =
        Objects.requireNonNullElse(testCode, LatheLayout.TEST_CLASSES_DIR.equals(sourceTree));
  }

  private static boolean isPattern(final String pattern) {
    return pattern != null && !pattern.isBlank();
  }

  // A compile that excludes nothing: every Java file under its roots.
  public ModuleConfigData(
      final String sourceTree,
      final String outputDir,
      final String generatedSourcesDir,
      final List<String> sourceRoots,
      final List<String> classpath,
      final List<String> modulepath,
      final List<String> processorPath,
      final String release,
      final String encoding,
      final boolean parameters,
      final boolean enablePreview,
      final String proc,
      final List<String> compilerArgs,
      final AnalysisMode analysisMode,
      final boolean externalOutput,
      final Boolean testCode,
      final String buildDir) {
    this(
        sourceTree,
        outputDir,
        generatedSourcesDir,
        sourceRoots,
        classpath,
        modulepath,
        processorPath,
        release,
        encoding,
        parameters,
        enablePreview,
        proc,
        compilerArgs,
        analysisMode,
        externalOutput,
        testCode,
        buildDir,
        List.of());
  }

  // A compile Lathe reads in place (externalOutput): the OpenJDK build's modules and build tools,
  // with no generated sources, module path, processor path, release, parameters, preview or
  // processing setting of their own.
  public static ModuleConfigData external(
      final String sourceTree,
      final String outputDir,
      final List<String> sourceRoots,
      final List<String> classpath,
      final String encoding,
      final List<String> compilerArgs,
      final AnalysisMode analysisMode,
      final String buildDir) {
    return new ModuleConfigData(
        sourceTree,
        outputDir,
        null,
        sourceRoots,
        classpath,
        List.of(),
        List.of(),
        "",
        encoding,
        false,
        false,
        null,
        compilerArgs,
        analysisMode,
        true,
        false,
        buildDir);
  }
}
