package io.github.aglibs.lathe.server.module;

import io.github.aglibs.lathe.analysis.AttributedFileAnalysis;
import io.github.aglibs.lathe.analysis.BatchWrite;
import io.github.aglibs.lathe.analysis.CompileMode;
import io.github.aglibs.lathe.analysis.CompilerResult;
import io.github.aglibs.lathe.analysis.JavaSourceCompiler;
import io.github.aglibs.lathe.analysis.JavacDiagnosticMapper;
import io.github.aglibs.lathe.analysis.TransientAnalysis;
import io.github.aglibs.lathe.analysis.TransientSource;
import io.github.aglibs.lathe.core.FileUtil;
import io.github.aglibs.lathe.core.IOUtil;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.LatheUri;
import io.github.aglibs.lathe.core.launch.ReactorRewrite;
import io.github.aglibs.lathe.core.schema.AnalysisMode;
import io.github.aglibs.lathe.server.files.ServerFiles;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import org.eclipse.lsp4j.jsonrpc.CancelChecker;

public final class ModuleSourceCompiler implements JavaSourceCompiler, AutoCloseable {

  private static final Logger LOG = Logger.getLogger(ModuleSourceCompiler.class.getName());
  // Far past what one change breaks, still short of a flood: a module whose classpath did not
  // resolve fails on every name, and every diagnostic reaches the editor and the agent.
  private static final String REPORT_LIMIT = "1000";
  private static final String PATCH_MODULE = "--patch-module";
  private static final String MODULE_SOURCE_PATH = "--module-source-path";
  private static final String SYSTEM = "--system";
  private static final String LOMBOK_STOP_BUBBLING = "config.stopBubbling = true";

  private final ModuleSourceConfig config;
  private final StandardJavaFileManager fm;
  private final JavacRunner runner;
  private final Path tempDir;
  private final List<String> compilerArgs;
  // Full compiles' processor path (the only compiles that run processors): the build's, else the
  // classpath, where javac finds them by default. generate() closes the loader javac opens over it.
  private final List<Path> processorPath;
  private final LombokProcessors lombok;

  ModuleSourceCompiler(
      final ModuleSourceConfig config, final CompilationAdmission compilationAdmission) {
    this.config = config;
    try {
      this.tempDir = CompileTempDirs.create();
      this.fm = JavaSourceCompiler.createFileManager();
      final List<Path> classpath = initLocations();
      this.processorPath =
          config.processorPath().isEmpty() ? classpath : config.remappedProcessorPath();
      LOG.fine(() -> "[cache] ANNOTATION_PROCESSOR_PATH (full)=%s".formatted(processorPath));
      this.lombok =
          LatheFlags.PROC_NONE.equals(config.proc())
              ? LombokProcessors.none()
              : LombokProcessors.find(processorPath, fm.getClass().getClassLoader());
      this.runner = new JavacRunner(fm, compilationAdmission, lombok);
      this.compilerArgs =
          processPatchModules(
              hoistFileManagerOptions(
                  dropForkedLauncherArgs(config.compilerArgs()),
                  fm,
                  JdkSupport.released(config),
                  config.analysisMode() == AnalysisMode.MODULE_SYSTEM),
              fm);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public StandardJavaFileManager fileManager() {
    return fm;
  }

  @Override
  public CompilerResult compile(final String uri, final String content, final CompileMode mode) {
    return compile(uri, content, mode, () -> {});
  }

  @Override
  public CompilerResult compile(
      final String uri,
      final String content,
      final CompileMode mode,
      final CancelChecker cancelChecker) {
    final var tempFile = writeTempFile(uri, content);
    final var options = buildOptions(mode);
    LOG.fine(() -> "[compile:%s] tempDir=%s opts=%s".formatted(mode.tag, tempDir, options));
    final JavaFileObject jfo = fm.getJavaFileObjects(tempFile).iterator().next();
    return runner.run(jfo, options, cancelChecker);
  }

  @Override
  public CompilerResult compileDetached(final String uri, final String content) {
    return keepingTempText(List.of(tempFileOf(uri)), () -> compile(uri, content, CompileMode.OPEN));
  }

  // Another module's files may be attributed here too, so their edited declarations are what this
  // module's files see; every other path refuses a file outside this module's source roots.
  @Override
  public <T> T analyzeDetached(
      final List<TransientSource> sources,
      final CancelChecker cancelChecker,
      final Function<List<TransientAnalysis>, T> use) {
    return keepingTempText(
        sources.stream().map(source -> detachedTempFileOf(source.uri())).toList(),
        () ->
            use.apply(
                analyze(
                    writeTempSources(sources, cancelChecker, this::detachedTempFileOf),
                    cancelChecker)));
  }

  // javac reads a compiled file's text lazily, from the per-document temp file, which is what trees
  // cached from the document's last compile read their text from too: put its text back after, and
  // remove a temp file the detached run created, which no compile of its own would read.
  private <T> T keepingTempText(final List<Path> tempFiles, final Supplier<T> run) {
    final Map<Path, String> kept =
        tempFiles.stream()
            .filter(Files::isRegularFile)
            .distinct()
            .collect(
                Collectors.toMap(
                    tempFile -> tempFile,
                    tempFile -> IOUtil.unchecked(() -> readTempText(tempFile))));
    try {
      return run.get();
    } finally {
      tempFiles.stream()
          .filter(tempFile -> !kept.containsKey(tempFile))
          .forEach(tempFile -> IOUtil.unchecked(() -> Files.deleteIfExists(tempFile)));
      kept.forEach((tempFile, text) -> IOUtil.unchecked(() -> writeTempText(tempFile, text)));
    }
  }

  @Override
  public BatchWrite compileBatch(
      final List<TransientSource> sources, final CancelChecker cancelChecker) {
    final var options = buildOptions(CompileMode.FULL);
    final Map<Path, String> uriByTempFile = writeTempSources(sources, cancelChecker);
    JavaSourceCompiler.setProcessorPath(fm, processorPath);
    try {
      final CompilerResult result =
          runner.compileBatch(javaFilesOf(uriByTempFile), options, cancelChecker);
      final Map<String, String> contentByUri =
          sources.stream()
              .collect(Collectors.toMap(TransientSource::uri, TransientSource::content));
      final Map<String, List<Diagnostic<? extends JavaFileObject>>> bySource =
          result.diagnostics().stream()
              .filter(diagnostic -> uriByTempFile.containsKey(sourcePathOf(diagnostic)))
              .collect(
                  Collectors.groupingBy(diagnostic -> uriByTempFile.get(sourcePathOf(diagnostic))));
      // An error of no source file (-Werror's "warnings found", a bad class in a jar) fails the
      // whole task: javac wrote no class, so every source carries it, or the batch looks clean.
      final List<Diagnostic<? extends JavaFileObject>> taskErrors =
          result.diagnostics().stream().filter(ModuleSourceCompiler::isTaskError).toList();
      return new BatchWrite(
          result.writtenBinaryNames(),
          contentByUri.keySet().stream()
              .filter(uri -> bySource.containsKey(uri) || !taskErrors.isEmpty())
              .collect(
                  Collectors.toUnmodifiableMap(
                      uri -> uri,
                      uri ->
                          JavacDiagnosticMapper.filterAndMap(
                              Stream.concat(
                                      bySource.getOrDefault(uri, List.of()).stream(),
                                      taskErrors.stream())
                                  .toList(),
                              contentByUri.get(uri)))));
    } finally {
      JavaSourceCompiler.setProcessorPath(fm, List.of());
      IOUtil.unchecked(fm::flush);
    }
  }

  @Override
  public List<TransientAnalysis> analyzeBatch(
      final List<TransientSource> sources, final CancelChecker cancelChecker) {
    return analyze(writeTempSources(sources, cancelChecker), cancelChecker);
  }

  private List<TransientAnalysis> analyze(
      final Map<Path, String> uriByTempFile, final CancelChecker cancelChecker) {
    final List<AttributedFileAnalysis> analyses =
        runner.analyzeBatch(
            javaFilesOf(uriByTempFile), buildOptions(CompileMode.FAST), cancelChecker);
    return analyses.stream().map(analysis -> toTransientAnalysis(analysis, uriByTempFile)).toList();
  }

  // Analyze open documents in one task, one result per source as its own OPEN compile would give.
  @Override
  public List<CompilerResult> analyzeOpenBatch(
      final List<TransientSource> sources, final CancelChecker cancelChecker) {
    return openBatch(sources, List.of(), cancelChecker, true);
  }

  // Context sources are analyzed with the others for what they declare, and answer nothing; one of
  // another module is placed as analyzeDetached places it.
  @Override
  public List<CompilerResult> analyzeOpenBatchDetached(
      final List<TransientSource> sources,
      final List<TransientSource> context,
      final CancelChecker cancelChecker) {
    return keepingTempText(
        Stream.concat(
                sources.stream().map(source -> tempFileOf(source.uri())),
                context.stream().map(source -> detachedTempFileOf(source.uri())))
            .toList(),
        () -> openBatch(sources, context, cancelChecker, false));
  }

  // The sources are this tree's own, and a misrouted one fails; withTokens: only an analysis that
  // is kept serves semantic tokens.
  private List<CompilerResult> openBatch(
      final List<TransientSource> sources,
      final List<TransientSource> context,
      final CancelChecker cancelChecker,
      final boolean withTokens) {
    final var options = buildOptions(CompileMode.OPEN);
    final Map<Path, String> uriByTempFile =
        new LinkedHashMap<>(writeTempSources(sources, cancelChecker));
    uriByTempFile.putAll(writeTempSources(context, cancelChecker, this::detachedTempFileOf));
    final JavacRunner.BatchAnalysis batch =
        runner.analyzeBatchDiagnosed(
            javaFilesOf(uriByTempFile), options, withTokens, cancelChecker);
    return sources.stream().map(source -> resultFor(batch, uriByTempFile, source.uri())).toList();
  }

  private static CompilerResult resultFor(
      final JavacRunner.BatchAnalysis batch,
      final Map<Path, String> uriByTempFile,
      final String uri) {
    final AttributedFileAnalysis analysis =
        batch.analyses().stream()
            .filter(candidate -> uri.equals(uriByTempFile.get(sourcePathOf(candidate))))
            .findFirst()
            .orElseGet(AttributedFileAnalysis::diagnosticsOnly);
    final List<Diagnostic<? extends JavaFileObject>> diagnostics =
        batch.diagnostics().stream()
            .filter(diagnostic -> uri.equals(uriByTempFile.get(sourcePathOf(diagnostic))))
            .toList();
    final boolean parsedCleanly =
        analysis.tree() != null
            && !batch.parseFailed().contains(analysis.tree().getSourceFile().toUri());
    return new CompilerResult(diagnostics, analysis, Set.of(), parsedCleanly);
  }

  private static TransientAnalysis toTransientAnalysis(
      final AttributedFileAnalysis analysis, final Map<Path, String> uriByTempFile) {
    return new TransientAnalysis(uriByTempFile.get(sourcePathOf(analysis)), analysis);
  }

  private static Path sourcePathOf(final AttributedFileAnalysis analysis) {
    return analysis.tree() == null
        ? null
        : Path.of(analysis.tree().getSourceFile().toUri()).normalize();
  }

  private static boolean isTaskError(final Diagnostic<? extends JavaFileObject> diagnostic) {
    return diagnostic.getKind() == Diagnostic.Kind.ERROR && sourcePathOf(diagnostic) == null;
  }

  // javac can report on a class file in a jar: that has no source file, so no source path,
  // rather than a request that fails.
  private static Path sourcePathOf(final Diagnostic<? extends JavaFileObject> diagnostic) {
    if (diagnostic.getSource() == null) {
      return null;
    }

    final String uri = diagnostic.getSource().toUri().toString();
    return LatheUri.isFileUri(uri) ? Path.of(diagnostic.getSource().toUri()).normalize() : null;
  }

  // Write each source to a temp file, keyed by normalized temp path -> original uri, so callers can
  // map compiler outputs back to their source.
  private Map<Path, String> writeTempSources(
      final List<TransientSource> sources, final CancelChecker cancelChecker) {
    return writeTempSources(sources, cancelChecker, this::tempFileOf);
  }

  private Map<Path, String> writeTempSources(
      final List<TransientSource> sources,
      final CancelChecker cancelChecker,
      final Function<String, Path> location) {
    final Map<Path, String> uriByTempFile = new LinkedHashMap<>();
    for (final var source : sources) {
      cancelChecker.checkCanceled();
      final Path tempFile = location.apply(source.uri());
      uriByTempFile.put(
          writeAt(tempFile, source.uri(), source.content()).normalize(), source.uri());
    }

    return uriByTempFile;
  }

  private Iterable<? extends JavaFileObject> javaFilesOf(final Map<Path, String> uriByTempFile) {
    return fm.getJavaFileObjects(uriByTempFile.keySet().toArray(Path[]::new));
  }

  // A temp copy is written in the module's -encoding, as javac reads it with the module's own
  // files:
  // in UTF-8, an ISO-8859-1 module's non-ASCII character would shift every offset after it. A
  // character the encoding cannot hold is written as '?', one character, so offsets stay.
  private void writeTempText(final Path tempFile, final String text) throws IOException {
    Files.write(tempFile, text.getBytes(sourceCharset()));
  }

  private String readTempText(final Path tempFile) throws IOException {
    return new String(Files.readAllBytes(tempFile), sourceCharset());
  }

  private Charset sourceCharset() {
    return Charset.forName(config.encoding());
  }

  private Path writeTempFile(final String uri, final String content) {
    return writeAt(tempFileOf(uri), uri, content);
  }

  private Path writeAt(final Path tempFile, final String uri, final String content) {
    final var filePath = LatheUri.toPath(uri);
    try {
      final Optional<Path> sourceRoot = ownSourceRoot(filePath);
      if (lombok.present() && sourceRoot.isPresent()) {
        mirrorLombokConfigs(sourceRoot.get(), filePath.getParent());
      }

      Files.createDirectories(tempFile.getParent());
      writeTempText(tempFile, content);
      return tempFile;
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // Where a document's text is written for javac.
  private Path tempFileOf(final String uri) {
    final var filePath = LatheUri.toPath(uri);
    return ServerFiles.tempSourceFile(
        tempDir,
        ownSourceRoot(filePath)
            .orElseThrow(() -> new IllegalStateException("no source root for %s".formatted(uri))),
        filePath);
  }

  // Where a detached run writes a file's text: its own temp file, or for another module's file one
  // under a directory of its own mirroring the file's path, as javac needs only a source's file
  // name to match its public class.
  private Path detachedTempFileOf(final String uri) {
    final var filePath = LatheUri.toPath(uri);
    return ownSourceRoot(filePath).isPresent()
        ? tempFileOf(uri)
        : tempDir
            .resolve(LatheLayout.FOREIGN_SOURCES_DIR)
            .resolve(filePath.getRoot().relativize(filePath));
  }

  private Optional<Path> ownSourceRoot(final Path filePath) {
    return config.sourceRoots().stream()
        .filter(filePath::startsWith)
        .max(Comparator.comparingInt(Path::getNameCount))
        .or(() -> Optional.of(config.generatedSourcesDir()).filter(filePath::startsWith));
  }

  // Lombok reads lombok.config from the compiled file's directory up, and javac compiles a copy
  // under tempDir laid out by package (tempDir is also a patched module's source root). So a config
  // inside the source root goes to the same package directory there, and the ones above it into
  // tempDir's own, outermost first: Lombok applies a chain outermost first, later settings winning,
  // which one file in that order repeats. Its stopBubbling then keeps Lombok out of tempDir's own
  // ancestors, as the source's whole chain was read here.
  private void mirrorLombokConfigs(final Path sourceRoot, final Path sourceDir) throws IOException {
    final Set<Path> mirroredDirs = new HashSet<>();
    final var merged = new StringBuilder();
    for (final Path lombokConfig :
        ServerFiles.ancestorFiles(sourceDir, LatheLayout.LOMBOK_CONFIG_FILE)) {
      final Path dir = lombokConfig.getParent();
      final String settings = Files.readString(lombokConfig, StandardCharsets.UTF_8);
      if (dir.startsWith(sourceRoot) && !dir.equals(sourceRoot)) {
        final Path target = tempDir.resolve(sourceRoot.relativize(lombokConfig));
        FileUtil.writeIfChanged(target.getParent(), target, settings, false);
        mirroredDirs.add(dir);
      } else {
        merged.insert(0, "%s%n".formatted(settings));
      }

      if (stopsBubbling(settings)) {
        break;
      }
    }

    // A config the source no longer has, or one beyond a stopBubbling, must not stay in force.
    for (Path dir = sourceDir; !dir.equals(sourceRoot); dir = dir.getParent()) {
      if (!mirroredDirs.contains(dir)) {
        Files.deleteIfExists(
            tempDir.resolve(sourceRoot.relativize(dir)).resolve(LatheLayout.LOMBOK_CONFIG_FILE));
      }
    }

    merged.append("%s%n".formatted(LOMBOK_STOP_BUBBLING));
    FileUtil.writeIfChanged(
        tempDir, tempDir.resolve(LatheLayout.LOMBOK_CONFIG_FILE), merged.toString(), false);
  }

  private static boolean stopsBubbling(final String settings) {
    return settings
        .lines()
        .map(line -> line.replaceAll("\\s+", ""))
        .anyMatch(line -> line.equalsIgnoreCase(LOMBOK_STOP_BUBBLING.replace(" ", "")));
  }

  @Override
  public void close() {
    closeLogged(fm::close, "close file manager");
    closeLogged(lombok::close, "close Lombok's class loader");
    closeLogged(() -> FileUtil.deleteDir(tempDir), "delete temp dir %s".formatted(tempDir));
  }

  private static void closeLogged(final IOUtil.IORunnable action, final String what) {
    try {
      action.run();
    } catch (final IOException e) {
      LOG.log(Level.WARNING, e, () -> "[cache] failed to %s".formatted(what));
    }
  }

  // Returns the classpath it set, empty when it sets none.
  private List<Path> initLocations() throws IOException {
    // MODULE_SYSTEM has no bytecode mirror: write throwaway output under the temp dir, not .lathe/.
    final var classOutput =
        config.analysisMode() == AnalysisMode.MODULE_SYSTEM
            ? tempDir.resolve("classes")
            : config.latheClassesDir();
    Files.createDirectories(classOutput);
    fm.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(classOutput));
    LOG.fine(() -> "[cache] CLASS_OUTPUT=%s".formatted(classOutput));

    final var genSourcesDir = config.generatedSourcesDir();
    Files.createDirectories(genSourcesDir);
    fm.setLocationFromPaths(StandardLocation.SOURCE_OUTPUT, List.of(genSourcesDir));
    LOG.fine(() -> "[cache] SOURCE_OUTPUT=%s".formatted(genSourcesDir));

    // MODULE_SYSTEM resolves dependencies from the host JDK's module system plus the --patch-module
    // overlay, so it sets no class/module path (no mirror) — unlike the Maven classpath model.
    if (config.analysisMode() == AnalysisMode.MODULE_SYSTEM) {
      return List.of();
    }

    // External output (OpenJDK build tools) resolves siblings from the build's own compiled dir,
    // added raw — it is not mirrored into .lathe/, so it must not be remapped like Maven outputs.
    final var externalOutput =
        config.externalOutput() ? Stream.of(config.outputDir()) : Stream.<Path>empty();
    final var classpath =
        Stream.of(Stream.of(classOutput), externalOutput, config.remappedClasspath().stream())
            .flatMap(stream -> stream)
            .distinct()
            .toList();
    if (!classpath.isEmpty()) {
      fm.setLocationFromPaths(StandardLocation.CLASS_PATH, classpath);
      LOG.fine(() -> "[cache] CLASS_PATH=%s".formatted(classpath));
    }

    final var modulepath = config.remappedModulepath();
    if (!modulepath.isEmpty()) {
      fm.setLocationFromPaths(StandardLocation.MODULE_PATH, modulepath);
      LOG.fine(() -> "[cache] MODULE_PATH=%s".formatted(modulepath));
    }

    return classpath;
  }

  // Reused file manager: javac rejects re-applying --module-source-path, so set these once and drop
  // them from the per-compile options (keeping any the file manager doesn't accept).
  private static List<String> hoistFileManagerOptions(
      final List<String> args,
      final StandardJavaFileManager fm,
      final boolean released,
      final boolean moduleSystem) {
    final boolean systemGiven =
        args.stream().anyMatch(arg -> arg.equals(SYSTEM) || arg.startsWith(SYSTEM + "="));
    final List<String> remaining =
        consumeFileManagerFlags(
            args,
            Set.of(MODULE_SOURCE_PATH, SYSTEM),
            (flag, value) -> hoistOption(fm, flag, value, released));
    // A build that sets its level in its own compiler arguments (-source 17) records no --system,
    // and javac warns without one all the same: the server's own JDK stands in. The OpenJDK mode
    // compiles against the host JDK's module system on purpose, and names its own.
    if (!systemGiven && !released && !moduleSystem) {
      applyOption(fm, SYSTEM, System.getProperty(LatheLayout.JAVA_HOME_PROPERTY));
    }

    return remaining;
  }

  private static boolean hoistOption(
      final StandardJavaFileManager fm,
      final String flag,
      final String value,
      final boolean released) {
    if (!SYSTEM.equals(flag)) {
      return applyOption(fm, flag, value);
    }

    // --release takes its API from the server's JDK, and javac refuses --system beside it.
    if (released) {
      return true;
    }

    // Always a --system, the server's own when the build's cannot be used: without one, javac warns
    // of a -source older than itself, and a build's -Werror turns that warning into an error that
    // stops the compile before attribution.
    final String serverJdk = System.getProperty(LatheLayout.JAVA_HOME_PROPERTY);
    return applyOption(fm, SYSTEM, isUsableOtherJdk(value, serverJdk) ? value : serverJdk);
  }

  // The JDK a build compiled against (--system), when it is not the server's own. One gone since
  // the sync cannot be opened, and one newer than the server's cannot be read by its javac (its
  // class files are of a later version, and javac then fails every compile of the module with an
  // assertion): the compile runs against the server's JDK, with a warning. A module without
  // --release that needs a newer JDK is left out at load (JdkSupport), so reaching here with one is
  // unexpected.
  private static boolean isUsableOtherJdk(final String home, final String serverJdk) {
    final Path jdk = Path.of(home);
    if (isSameFile(jdk, Path.of(serverJdk))) {
      return false;
    }

    if (!Files.isRegularFile(jdk.resolve(LatheLayout.JDK_MODULES_IMAGE))) {
      LOG.warning(
          () ->
              "[compile] JDK %s the build compiled against not found; compiling against the server's"
                  .formatted(home));
      return false;
    }

    final int feature = JdkSupport.jdkFeature(jdk);
    final int serverFeature = Runtime.version().feature();
    if (feature > serverFeature) {
      LOG.warning(
          () ->
              "[compile] JDK %s the build compiled against is %d, newer than the server's %d; compiling against the server's"
                  .formatted(home, feature, serverFeature));
      return false;
    }

    return true;
  }

  private static boolean isSameFile(final Path a, final Path b) {
    try {
      return Files.isSameFile(a, b);
    } catch (final IOException e) {
      return false;
    }
  }

  // Repoint each patched module at tempDir (edited buffers, first so they win) plus the module's
  // compiled output, so cross-file references and module-info exports/opens see the module's own
  // packages — which the overlay alone (just the open file) does not contain. A reactor output the
  // build patched in stays, as its mirror: a test tree declaring the main module again in its own
  // module-info.java is that module only with the main classes patched in.
  private List<String> processPatchModules(
      final List<String> args, final StandardJavaFileManager fm) {
    final String own = tempDir + File.pathSeparator + config.outputDir();
    return consumeFileManagerFlags(
        args,
        Set.of(PATCH_MODULE),
        (flag, spec) -> patchModule(fm, spec, own, config.reactorRewrite()));
  }

  private static boolean patchModule(
      final StandardJavaFileManager fm,
      final String spec,
      final String own,
      final ReactorRewrite rewrite) {
    final int eq = spec.indexOf('=');
    if (eq > 0) {
      final String patch =
          Stream.concat(Stream.of(own), patchedReactorMirrors(spec.substring(eq + 1), rewrite))
              .distinct()
              .collect(Collectors.joining(File.pathSeparator));
      applyOption(fm, PATCH_MODULE, "%s=%s".formatted(spec.substring(0, eq), patch));
    }
    return true;
  }

  // Only reactor outputs: any other entry (an OpenJDK module's source directories, a relative
  // path) stays dropped, as the overlay and the module's output stand for what the tree compiles.
  // An output takes what a class path takes for it: every mirror, then a jar that holds classes no
  // mirror has (Kotlin, Groovy) or that is shaded.
  private static Stream<String> patchedReactorMirrors(
      final String paths, final ReactorRewrite rewrite) {
    final Set<Path> outputs = rewrite.mirrors().keySet();
    return Arrays.stream(paths.split(File.pathSeparator))
        .flatMap(ModuleSourceCompiler::patchEntryPath)
        .filter(outputs::contains)
        .flatMap(output -> rewrite.expand(output).stream())
        .map(Path::toString);
  }

  // The build's value is its own text: an entry no path on this OS can hold (a wildcard on Windows)
  // is no reactor output, and must not fail the module's compiler.
  private static Stream<Path> patchEntryPath(final String entry) {
    if (entry.isBlank()) {
      return Stream.empty();
    }

    try {
      return Stream.of(Path.of(entry).normalize());
    } catch (final InvalidPathException e) {
      return Stream.empty();
    }
  }

  private static boolean applyOption(
      final StandardJavaFileManager fm, final String option, final String value) {
    return fm.handleOption(option, List.of(value).iterator());
  }

  // Feeds each matched `<flag> <value>`/`<flag>=<value>` pair to handler; a false result keeps the
  // pair in the returned args.
  private static List<String> consumeFileManagerFlags(
      final List<String> args, final Set<String> flags, final BiPredicate<String, String> handler) {
    final var remaining = new ArrayList<String>(args.size());
    final var it = args.iterator();
    while (it.hasNext()) {
      final var arg = it.next();
      final String inlineFlag =
          flags.stream().filter(flag -> arg.startsWith(flag + "=")).findFirst().orElse(null);
      final boolean spaced = inlineFlag == null && flags.contains(arg) && it.hasNext();
      if (inlineFlag == null && !spaced) {
        remaining.add(arg);
        continue;
      }

      final String flag = inlineFlag != null ? inlineFlag : arg;
      final String value = inlineFlag != null ? arg.substring(flag.length() + 1) : it.next();
      if (!handler.test(flag, value)) {
        remaining.add(arg);
        if (inlineFlag == null) {
          remaining.add(value);
        }
      }
    }
    return List.copyOf(remaining);
  }

  private List<String> buildOptions(final CompileMode mode) {
    final var opts = new ArrayList<String>();
    if (config.release() != null && !config.release().isBlank()) {
      opts.add("--release");
      opts.add(config.release());
    }
    opts.add("-encoding");
    opts.add(config.encoding());
    if (config.parameters()) {
      opts.add("-parameters");
    }
    if (config.enablePreview()) {
      opts.add("--enable-preview");
    }

    // A batch write puts .class files into .lathe/, overwriting the Maven-mirrored bytecode that
    // the debugger replays. javac's default without -g omits the LocalVariableTable, so those
    // classes would keep line numbers (breakpoints bind) but lose locals -- the Variables view and
    // local evaluation then fail even when the project's own build emits full debug info. Force -g
    // so the replayed bytecode always carries locals (DB-5). FAST/OPEN only analyze, never
    // generate.
    if (mode == CompileMode.FULL) {
      opts.add("-g");
    }

    // javac stops reporting at 100 errors and 100 warnings a task, silently: a check of 50 callers
    // listed 156 of about 221 errors. An analysis reports up to REPORT_LIMIT; the project's own
    // limit, later in the arguments, still wins.
    if (mode != CompileMode.FULL) {
      opts.addAll(List.of("-Xmaxerrs", REPORT_LIMIT, "-Xmaxwarns", REPORT_LIMIT));
    }

    opts.addAll(modeCompilerArgs(compilerArgs, mode));
    // A write runs processors only where the build does: with <proc>none</proc> a module's own
    // processor, visible through its class mirror, must not run over its sources. An analysis runs
    // none but Lombok, which JavacRunner hands its tasks.
    if (mode == CompileMode.FULL ? LatheFlags.PROC_NONE.equals(config.proc()) : !lombok.present()) {
      opts.add("-proc:none");
    }
    return opts;
  }

  public static List<String> modeCompilerArgs(final List<String> args, final CompileMode mode) {
    return mode == CompileMode.FULL
        ? args
        : args.stream().filter(ModuleSourceCompiler::isInteractiveCompilerArg).toList();
  }

  private static boolean isInteractiveCompilerArg(final String arg) {
    return !arg.startsWith("-Xplugin:") && !arg.startsWith("-Xep");
  }

  // -J flags forward JVM options to a forked javac executable (fork=true); the in-process javac API
  // has no launcher to receive them and rejects them as invalid flags, where Maven's own non-forked
  // compiler would ignore them. Sync carries their --add-exports/--add-opens over to the server JVM
  // via .lathe/jvm.args; anything else can be restored via LATHE_JVM_OPTS.
  static List<String> dropForkedLauncherArgs(final List<String> args) {
    final Map<Boolean, List<String>> partitioned =
        args.stream().collect(Collectors.partitioningBy(arg -> arg.startsWith("-J")));
    final List<String> dropped = partitioned.get(true);
    if (!dropped.isEmpty()) {
      LOG.fine(
          () ->
              "[compile] dropped %d forked-javac -J option(s) %s; module access is applied via .lathe/jvm.args, others need LATHE_JVM_OPTS"
                  .formatted(dropped.size(), dropped));
    }

    return List.copyOf(partitioned.get(false));
  }
}
