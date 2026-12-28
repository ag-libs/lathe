package io.github.aglibs.lathe.server;

import static io.github.aglibs.lathe.analysis.Positions.offsetToPosition;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import io.github.aglibs.lathe.analysis.CompletionOutcome;
import io.github.aglibs.lathe.analysis.Positions;
import io.github.aglibs.lathe.analysis.TypeHierarchyItemData;
import io.github.aglibs.lathe.analysis.TypeHierarchyItemDataCodec;
import io.github.aglibs.lathe.analysis.testing.TestJavac;
import io.github.aglibs.lathe.core.CollectionUtil;
import io.github.aglibs.lathe.core.Json;
import io.github.aglibs.lathe.core.LatheFlags;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.launch.TestSelection;
import io.github.aglibs.lathe.core.launch.TestSelectionKind;
import io.github.aglibs.lathe.core.schema.FormatterSpec;
import io.github.aglibs.lathe.core.schema.JdkSourceData;
import io.github.aglibs.lathe.core.schema.LaunchMode;
import io.github.aglibs.lathe.core.schema.ModuleConfigData;
import io.github.aglibs.lathe.core.schema.SourceStatus;
import io.github.aglibs.lathe.core.schema.TestFilterData;
import io.github.aglibs.lathe.core.schema.TestLaunchData;
import io.github.aglibs.lathe.core.schema.WorkspaceManifestData;
import io.github.aglibs.lathe.server.format.ExternalCommandFormatEngine;
import io.github.aglibs.lathe.server.format.FormatEngines;
import io.github.aglibs.lathe.server.format.FormatterFixtures;
import io.github.aglibs.lathe.server.run.LaunchTarget;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams;
import org.eclipse.lsp4j.CallHierarchyPrepareParams;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentFormattingParams;
import org.eclipse.lsp4j.DocumentRangeFormattingParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.FoldingRange;
import org.eclipse.lsp4j.FoldingRangeRequestParams;
import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.MessageType;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameDefaultBehavior;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.PrepareRenameResult;
import org.eclipse.lsp4j.ProgressParams;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SemanticTokensParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.TypeDefinitionParams;
import org.eclipse.lsp4j.TypeHierarchyItem;
import org.eclipse.lsp4j.TypeHierarchySubtypesParams;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkDoneProgressCancelParams;
import org.eclipse.lsp4j.WorkDoneProgressEnd;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.mockito.ArgumentCaptor;

// Editor features through the service: analysis on open and change, formatting, navigation,
// symbols.
class LatheTextDocumentServiceTest extends ServiceTestBase {

  // Through Path.toUri, the form the server keeps every URI in (on Windows it gains a drive).
  private static final String URI = Path.of("/workspace/src/main/java/Foo.java").toUri().toString();
  // The module the run fixtures put their source sets in.
  private static final String MODULE = "app";

  @Test
  void didChange_rapidKeystrokes_compilesOnlyOnce() {
    for (int i = 0; i < 5; i++) {
      service.didChange(changeParams("content-" + i));
    }

    verify(client, timeout(TIMEOUT_MS).atLeastOnce())
        .publishDiagnostics(argThat(p -> p.getUri().equals(URI) && !p.getDiagnostics().isEmpty()));
  }

  @Test
  void didChange_rapidKeystrokes_compilesLatestContent() {
    for (int i = 0; i < 5; i++) {
      service.didChange(changeParams("content-" + i));
    }

    verify(client, timeout(TIMEOUT_MS).atLeastOnce())
        .publishDiagnostics(
            argThat(
                p ->
                    !p.getDiagnostics().isEmpty()
                        && p.getDiagnostics()
                            .get(0)
                            .getMessage()
                            .getLeft()
                            .contains("not under any Lathe module source root")));
  }

  @Test
  void didOpen_compilesImmediatelyWithoutDebounce() {
    service.didOpen(
        new DidOpenTextDocumentParams(new TextDocumentItem(URI, "java", 1, "class Foo {}")));

    final var captor = ArgumentCaptor.forClass(PublishDiagnosticsParams.class);
    verify(client, timeout(TIMEOUT_MS)).publishDiagnostics(captor.capture());
    assertThat(captor.getValue().getUri()).isEqualTo(URI);
  }

  @Test
  void didOpen_nonFileUri_ignoredWithoutCrashOrPublish() {
    // Neovim sends file:// for an unnamed [No Name] buffer (e.g. :LatheStart before a file is
    // open); it has no source to analyze, so the event is ignored rather than crashing in
    // LatheUri.toPath.
    assertThatCode(
            () ->
                service.didOpen(
                    new DidOpenTextDocumentParams(
                        new TextDocumentItem("file://", "java", 1, "class Foo {}"))))
        .doesNotThrowAnyException();

    verify(client, after(DEBOUNCE_MS * 4).never()).publishDiagnostics(any());
  }

  @Test
  void foldingRange_nonFileUri_returnsEmptyWithoutThrowing() throws Exception {
    // A virtual-scheme buffer (e.g. Neovim diffview) whose didOpen we drop can still receive
    // requests; the request handler must short-circuit before routing into LatheUri.toPath, which
    // throws FileSystemNotFoundException for a non-file scheme.
    host.initialize(tmp);
    final var params = new FoldingRangeRequestParams();
    params.setTextDocument(new TextDocumentIdentifier("diffview:///workspace/.git/:0:/Foo.java"));

    final List<FoldingRange> ranges = service.foldingRange(params).get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(ranges).isEmpty();
  }

  @Test
  void hover_nonFileUri_returnsNullWithoutThrowing() throws Exception {
    host.initialize(tmp);

    final Hover hover =
        service
            .hover(
                new HoverParams(
                    new TextDocumentIdentifier("diffview:///workspace/.git/:0:/Foo.java"),
                    new Position(0, 0)))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(hover).isNull();
  }

  @Test
  void didClose_publishesEmptyDiagnostics() {
    service.didClose(new DidCloseTextDocumentParams(new TextDocumentIdentifier(URI)));

    final var captor = ArgumentCaptor.forClass(PublishDiagnosticsParams.class);
    verify(client, timeout(TIMEOUT_MS)).publishDiagnostics(captor.capture());
    assertThat(captor.getValue().getUri()).isEqualTo(URI);
    assertThat(captor.getValue().getDiagnostics()).isEmpty();
  }

  @Test
  void formatting_disabled_returnsEmptyEdits() throws Exception {
    final List<? extends TextEdit> edits =
        service.formatting(formattingParams()).get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(edits).isEmpty();
  }

  @Test
  @EnabledForJreRange(minVersion = FormatterFixtures.GOOGLE_JAVA_FORMAT_MIN_JDK)
  void formatting_enabled_delegatesToFormatter() throws Exception {
    host.initialize(tmp);
    useFormatter(FormatterFixtures.googleJavaFormat());
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(URI, "java", 1, "class Foo {\nint x;\n}\n")));

    final List<? extends TextEdit> edits =
        service.formatting(formattingParams()).get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(edits).isNotEmpty();
    verify(client, timeout(TIMEOUT_MS))
        .showMessage(
            argThat(
                m -> m.getType() == MessageType.Info && m.getMessage().contains("formatted in")));
  }

  @Test
  void formatting_springSpec_formatsWithSpringJavaFormat() throws Exception {
    final var spec =
        new FormatterSpec(
            LatheFlags.FORMATTER_SPRING,
            List.of(),
            FormatterFixtures.springJavaFormatRelease(),
            Map.of(),
            FormatterFixtures.springJavaFormatClasspath());
    host.initialize(tmp);
    host.execute(session -> session.formats().use(FormatEngines.forSpec(spec, tmp), spec));
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(URI, "java", 1, "class Foo {\nint x;\n}\n")));

    final List<? extends TextEdit> edits =
        service.formatting(formattingParams()).get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(edits)
        .singleElement()
        .extracting(TextEdit::getNewText)
        .asString()
        .contains("\tint x;");
  }

  @Test
  void formatting_engineFailsRepeatedly_notifiesClientOnceWithReason() throws Exception {
    host.initialize(tmp);
    useFormatter(FormatterFixtures.googleJavaFormat());
    service.didOpen(
        new DidOpenTextDocumentParams(new TextDocumentItem(URI, "java", 1, "class { broken")));

    final List<? extends TextEdit> first =
        service.formatting(formattingParams()).get(TIMEOUT_S, TimeUnit.SECONDS);
    final List<? extends TextEdit> second =
        service.formatting(formattingParams()).get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(first).isEmpty();
    assertThat(second).isEmpty();
    verify(client, timeout(TIMEOUT_MS).times(1))
        .showMessage(
            argThat(
                m ->
                    m.getType() == MessageType.Warning
                        && m.getMessage().startsWith("Lathe: formatting failed: ")
                        && m.getMessage().endsWith("(further failures are only logged)")));
  }

  // A formatter release built for a newer Java than the server's fails to load: the failure names
  // the formatter and the way out, not the JVM's class file versions. The class directory holds the
  // first class the engine loads, stamped with a class file version no JDK reads yet; a directory,
  // as the loader keeps a jar open, which Windows then cannot delete.
  @Test
  void formatting_formatterNeedsNewerJava_namesTheFormatterAndTheWayOut() throws Exception {
    final Path classes = tmp.resolve("too-new");
    final Path options =
        classes.resolve("com/google/googlejavaformat/java/JavaFormatterOptions.class");
    Files.createDirectories(options.getParent());
    Files.write(
        options, new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 99});
    final var spec =
        new FormatterSpec("google", List.of(), "9.9.9", Map.of(), List.of(classes.toString()));
    host.initialize(tmp);
    host.execute(session -> session.formats().use(FormatEngines.forSpec(spec, tmp), spec));
    service.didOpen(
        new DidOpenTextDocumentParams(new TextDocumentItem(URI, "java", 1, "class Foo {}")));

    assertThat(service.formatting(formattingParams()).get(TIMEOUT_S, TimeUnit.SECONDS)).isEmpty();
    verify(client, timeout(TIMEOUT_MS))
        .showMessage(
            argThat(
                m ->
                    m.getMessage()
                        .startsWith(
                            "Lathe: formatting failed: formatter google 9.9.9 does not run on Java %d, the server's: declare a version that runs on it in lathe-style.json"
                                .formatted(Runtime.version().feature()))));
  }

  @Test
  @EnabledForJreRange(minVersion = FormatterFixtures.GOOGLE_JAVA_FORMAT_MIN_JDK)
  void rangeFormatting_inProcessEngine_formatsOnlyTheRange() throws Exception {
    host.initialize(tmp);
    useFormatter(FormatterFixtures.googleJavaFormat());
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(URI, "java", 1, "class Foo {\nint x;\nint   y;\n}\n")));

    final List<? extends TextEdit> edits =
        service.rangeFormatting(rangeFormattingParams(1)).get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(edits).hasSize(1);
    assertThat(edits.get(0).getRange().getStart().getLine()).isEqualTo(1);
    assertThat(edits.get(0).getRange().getEnd().getLine()).isEqualTo(1);
  }

  @Test
  void rangeFormatting_wholeFileEngine_returnsEmptyEdits() throws Exception {
    useFormatter(
        new ExternalCommandFormatEngine(
            List.of("cat"), ExternalCommandFormatEngine.DEFAULT_TIMEOUT, tmp));

    assertThat(service.rangeFormatting(rangeFormattingParams(0)).get(TIMEOUT_S, TimeUnit.SECONDS))
        .isEmpty();
  }

  private static DocumentRangeFormattingParams rangeFormattingParams(final int line) {
    final var params = new DocumentRangeFormattingParams();
    params.setTextDocument(new TextDocumentIdentifier(URI));
    params.setRange(new Range(new Position(line, 0), new Position(line + 1, 0)));
    params.setOptions(new FormattingOptions(2, true));
    return params;
  }

  @Test
  void references_workspaceFile_reportsProgressAndLocations() throws Exception {
    final Path source = writeWorkspaceSource();
    final var content = Files.readString(source);
    final var token = Either.<String, Integer>forLeft("refs-token");
    host.setWorkDoneProgressSupported(true);
    host.initialize(tmp);
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(source.toUri().toString(), "java", 1, content)));

    final List<? extends Location> locations =
        service
            .references(referenceParams(source, content, content.indexOf("target"), token))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    final var progressCaptor = ArgumentCaptor.forClass(ProgressParams.class);
    verify(client, timeout(TIMEOUT_MS).atLeast(2)).notifyProgress(progressCaptor.capture());
    assertThat(locations).hasSize(2);
    assertThat(progressCaptor.getAllValues()).extracting(ProgressParams::getToken).contains(token);
    assertThat(CollectionUtil.last(progressCaptor.getAllValues()).getValue().getLeft())
        .isInstanceOf(WorkDoneProgressEnd.class);
  }

  // A compile that throws (javac refusing an option, as it refuses a release the JVM lacks) fails
  // the engine's request at once with its cause, instead of leaving it to its timeout.
  @Test
  void diagnosticsFuture_compileThrows_failsAtOnceWithTheCause() throws Exception {
    final Path sourceRoot = tmp.resolve("module/src/main/java");
    final Path source = sourceRoot.resolve("com/example/Foo.java");
    Files.createDirectories(source.getParent());
    Files.writeString(source, "package com.example; class Foo {}");
    TestCompiler.writeModuleParams(
        tmp, "module", List.of(sourceRoot), null, List.of(), List.of(), List.of("-Xno-such-flag"));
    host.initialize(tmp);

    final String content = Files.readString(source);
    final var diagnostics =
        host.onLoopFuture(
            session -> session.diagnosticsFuture(source.toUri().toString(), content, 1));

    assertThatThrownBy(() -> diagnostics.get(TIMEOUT_S, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasRootCauseInstanceOf(IllegalArgumentException.class);
  }

  // The engine asks for a file's diagnostics before each tool: an unchanged file is compiled once,
  // calls at once share that compile, and a write to what it compiles against, or a change to the
  // file itself, compiles it again.
  @Test
  void diagnosticsFuture_unchangedFile_compiledOnceUntilItOrWhatItUsesChanges() throws Exception {
    final DepFixture fx = depWithUsers(1);
    final Path user = fx.users().get(0);
    final String uri = user.toUri().toString();
    final String content = Files.readString(user);
    host.setDocumentsFollowDisk(true);
    host.initialize(tmp);
    awaitStartup();

    try (final var compiles = new CompileLog(tmp)) {
      final var first = engineDiagnostics(uri, content);
      final var second = engineDiagnostics(uri, content);
      assertThat(first.get(TIMEOUT_S, TimeUnit.SECONDS)).isEmpty();
      assertThat(second.get(TIMEOUT_S, TimeUnit.SECONDS)).isEmpty();
      assertThat(engineDiagnostics(uri, content).get(TIMEOUT_S, TimeUnit.SECONDS)).isEmpty();
      assertThat(analyses(compiles)).as("three calls on an unchanged file, one compile").hasSize(1);
    }

    TestCompiler.writeAt(
        fx.dep(),
        "package com.example;\npublic class Dep { public int w() { return 1; } }\n",
        5_000L);
    reconcileForVerify().get(TIMEOUT_S, TimeUnit.SECONDS);
    assertThat(engineDiagnostics(uri, content).get(TIMEOUT_S, TimeUnit.SECONDS))
        .as("Dep lost v(), which User0 calls")
        .isNotEmpty();

    TestCompiler.writeAt(
        user, "package com.example;\nclass User0 { int u() { return new Dep().w(); } }\n", 6_000L);
    final String fixed = Files.readString(user);
    reconcileForVerify().get(TIMEOUT_S, TimeUnit.SECONDS);
    assertThat(engineDiagnostics(uri, fixed).get(TIMEOUT_S, TimeUnit.SECONDS)).isEmpty();
  }

  // A parallel call's scan must not take the document from under a query, which would then answer
  // as if the file had no such name; the scan after the last query closes it.
  @Test
  void queryFuture_fileDeletedMeanwhile_keepsTheDocumentUntilTheLastQueryEnds() throws Exception {
    final Path user = depWithUsers(1).users().get(0);
    final String uri = user.toUri().toString();
    final String content = Files.readString(user);
    host.setDocumentsFollowDisk(true);
    host.initialize(tmp);
    awaitStartup();
    final var firstWork = new CompletableFuture<String>();
    final var secondWork = new CompletableFuture<String>();
    final var first =
        host.onLoopFuture(session -> session.queryFuture(uri, content, 1, found -> firstWork));
    final var second =
        host.onLoopFuture(session -> session.queryFuture(uri, content, 1, found -> secondWork));
    engineDiagnostics(uri, content).get(TIMEOUT_S, TimeUnit.SECONDS);
    Files.delete(user);

    assertThat(openAfterAScan()).as("both run").isEqualTo(1);
    firstWork.complete("first");
    assertThat(first.get(TIMEOUT_S, TimeUnit.SECONDS)).isEqualTo("first");
    assertThat(openAfterAScan()).as("the second still runs").isEqualTo(1);
    secondWork.completeExceptionally(new IllegalStateException("second"));
    assertThatThrownBy(() -> second.get(TIMEOUT_S, TimeUnit.SECONDS)).hasRootCauseMessage("second");
    assertThat(openAfterAScan()).as("none runs").isZero();
  }

  // A call hierarchy asks once per level; between two of its requests none runs.
  @Test
  void queryStarted_fileDeletedBetweenRequests_keepsTheDocumentUntilQueryEnded() throws Exception {
    final Path user = depWithUsers(1).users().get(0);
    final String uri = user.toUri().toString();
    final String content = Files.readString(user);
    host.setDocumentsFollowDisk(true);
    host.initialize(tmp);
    awaitStartup();
    host.execute(session -> session.queryStarted(uri));
    host.onLoopFuture(
            session ->
                session.queryFuture(
                    uri, content, 1, found -> CompletableFuture.completedFuture("prepared")))
        .get(TIMEOUT_S, TimeUnit.SECONDS);
    Files.delete(user);

    assertThat(openAfterAScan()).as("between requests").isEqualTo(1);
    host.execute(session -> session.queryEnded(uri));
    assertThat(openAfterAScan()).as("the query ended").isZero();
  }

  private int openAfterAScan() throws Exception {
    reconcileForVerify().get(TIMEOUT_S, TimeUnit.SECONDS);
    return host.onLoop(WorkspaceSession::engineCompileCount).get(TIMEOUT_S, TimeUnit.SECONDS);
  }

  private CompletableFuture<List<Diagnostic>> engineDiagnostics(
      final String uri, final String content) {
    return host.onLoopFuture(session -> session.diagnosticsFuture(uri, content, 1));
  }

  // What an editor asks of every opened file: its semantic tokens and its folds, routed to the
  // file's module.
  @Test
  void semanticTokensAndFoldingRange_openFile_answeredFromItsModule() throws Exception {
    final Path sourceRoot = tmp.resolve("module/src/main/java");
    final Path source = sourceRoot.resolve("com/example/Widget.java");
    Files.createDirectories(source.getParent());
    final var content =
        """
        package com.example;

        import java.util.List;
        import java.util.Map;

        class Widget {
          List<String> names() {
            return List.of();
          }
        }
        """;
    Files.writeString(source, content);
    TestCompiler.writeModuleParams(tmp, "module", sourceRoot, null);
    host.initialize(tmp);
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(source.toUri().toString(), "java", 1, content)));
    final var document = documentOf(source);

    final SemanticTokens tokens =
        service
            .semanticTokensFull(new SemanticTokensParams(document))
            .get(TIMEOUT_S, TimeUnit.SECONDS);
    final var folding = new FoldingRangeRequestParams();
    folding.setTextDocument(document);
    final List<FoldingRange> ranges =
        service.foldingRange(folding).get(TIMEOUT_S, TimeUnit.SECONDS);

    // Five numbers per token: Widget, names, List and String at least.
    assertThat(tokens.getData()).hasSizeGreaterThanOrEqualTo(4 * 5);
    assertThat(ranges).extracting(FoldingRange::getKind).contains("imports");
  }

  // VS Code writes '@' as %40, Path.toUri leaves it alone: both spellings must reach one document.
  @Test
  void documentSymbol_openedUnderTheClientsEncoding_isFoundUnderTheServersForm() throws Exception {
    final Path root = tmp.resolve("a@b");
    final Path sourceRoot = root.resolve("module/src/main/java");
    final Path source = sourceRoot.resolve("com/example/Widget.java");
    Files.createDirectories(source.getParent());
    final var content = "package com.example;\nclass Widget { void run() {} }\n";
    Files.writeString(source, content);
    TestCompiler.writeModuleParams(root, "module", sourceRoot, null);
    host.initialize(root);
    final var serverForm = source.toUri().toString();
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(serverForm.replace("@", "%40"), "java", 1, content)));

    final List<Either<SymbolInformation, DocumentSymbol>> symbols =
        service
            .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(serverForm)))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(symbols).isNotEmpty();
  }

  // A file's declarations and folds need only a parse: a file no module compiles has them too.
  @Test
  void documentSymbol_fileNoModuleCompiles_parsesItsDeclarationsAndFolds() throws Exception {
    final Path sourceRoot = tmp.resolve("module/src/main/java");
    Files.createDirectories(sourceRoot);
    TestCompiler.writeModuleParams(tmp, "module", sourceRoot, null);
    host.initialize(tmp);
    final var uri = tmp.resolve("examples/Book.java").toUri().toString();
    final var content =
        "import java.util.List;\nimport java.util.Map;\nclass Book {\n  void read() {\n  }\n}\n";
    service.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "java", 1, content)));
    final var document = new TextDocumentIdentifier(uri);

    final List<Either<SymbolInformation, DocumentSymbol>> symbols =
        service.documentSymbol(new DocumentSymbolParams(document)).get(TIMEOUT_S, TimeUnit.SECONDS);
    final List<FoldingRange> folds =
        service
            .foldingRange(new FoldingRangeRequestParams(document))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(symbols).extracting(symbol -> symbol.getRight().getName()).containsExactly("Book");
    assertThat(folds).extracting(FoldingRange::getKind).contains("imports");
  }

  @Test
  void instantiations_multiConstructorType_progressAlwaysEnds() throws Exception {
    final Path sourceRoot = tmp.resolve("module/src/main/java");
    final Path source = sourceRoot.resolve("com/example/Widget.java");
    Files.createDirectories(source.getParent());
    final var content =
        """
        package com.example;
        class Widget {
          Widget() {}
          Widget(int n) {}
          static Widget make() { return new Widget(1); }
        }
        """;
    Files.writeString(source, content);
    TestCompiler.writeModuleParams(tmp, "module", sourceRoot, null);
    host.setWorkDoneProgressSupported(true);
    host.initialize(tmp);
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(source.toUri().toString(), "java", 1, content)));

    // Two constructors => two overload searches sharing one progress; the leak was that it never
    // ended. Regression: whatever it reports, its final value must be an End.
    final List<Location> sites =
        host.onLoopCompose(
                null,
                (session, cancelChecker, progress) ->
                    session
                        .search()
                        .instantiationsFuture(
                            source.toUri().toString(),
                            offsetToPosition(content, content.indexOf("Widget {")),
                            cancelChecker,
                            progress))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    final var progressCaptor = ArgumentCaptor.forClass(ProgressParams.class);
    verify(client, timeout(TIMEOUT_MS).atLeast(2)).notifyProgress(progressCaptor.capture());
    assertThat(sites).isNotEmpty();
    assertThat(CollectionUtil.last(progressCaptor.getAllValues()).getValue().getLeft())
        .isInstanceOf(WorkDoneProgressEnd.class);
  }

  @Test
  void references_progressCancelled_cancelsResponseAndKeepsServiceUsable() throws Exception {
    final Path source = writeWorkspaceSource();
    final var content = Files.readString(source);
    final var token = Either.<String, Integer>forLeft("refs-token");
    host.setWorkDoneProgressSupported(true);
    host.initialize(tmp);
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(source.toUri().toString(), "java", 1, content)));

    final var response =
        service.references(referenceParams(source, content, content.indexOf("target"), token));
    host.cancelProgress(new WorkDoneProgressCancelParams(token));

    assertThat(response).isCancelled();
    assertThatThrownBy(() -> response.get(TIMEOUT_S, TimeUnit.SECONDS))
        .isInstanceOf(CancellationException.class);
    assertThatCode(
            () ->
                service
                    .hover(
                        new HoverParams(
                            new TextDocumentIdentifier(source.toUri().toString()),
                            new Position(0, 6)))
                    .get(TIMEOUT_S, TimeUnit.SECONDS))
        .doesNotThrowAnyException();
  }

  @Test
  void prepareRename_projectOrJdkSymbol_acceptsTheProjectOneAndRefusesTheJdkOneWithTheReason()
      throws Exception {
    final Path source = writeWorkspaceSource();
    final var content =
        "package com.example; class Foo { static class Inner {} Object target() { return null; } }";
    Files.writeString(source, content);
    host.initialize(tmp);
    openDoc(source, content);

    // A nested type is found by its canonical name, unlike a member's binary one.
    assertThat(prepareRename(source, content, "Inner").get(TIMEOUT_S, TimeUnit.SECONDS))
        .isNotNull();
    assertThat(prepareRename(source, content, "target").get(TIMEOUT_S, TimeUnit.SECONDS))
        .isNotNull();
    assertThatThrownBy(
            () -> prepareRename(source, content, "Object").get(TIMEOUT_S, TimeUnit.SECONDS))
        .cause()
        .isInstanceOf(ResponseErrorException.class)
        .hasMessageContaining("outside the project");
  }

  // MC-90: in a file whose package is not its directory, a parameter is still renamed from the
  // file's own code, while a field, which a rename finds by its package, is refused with the
  // reason.
  @Test
  void prepareRename_fileWhosePackageIsNotItsDirectory_parameterAcceptedFieldRefused()
      throws Exception {
    final Path source = writeWorkspaceSource();
    final var content = "package com.other; class Foo { int field; void set(int value) {} }";
    Files.writeString(source, content);
    host.initialize(tmp);
    openDoc(source, content);

    assertThat(prepareRename(source, content, "value").get(TIMEOUT_S, TimeUnit.SECONDS))
        .isNotNull();
    assertThatThrownBy(
            () -> prepareRename(source, content, "field").get(TIMEOUT_S, TimeUnit.SECONDS))
        .cause()
        .isInstanceOf(ResponseErrorException.class)
        .hasMessageContaining("`field` cannot be renamed")
        .hasMessageContaining("com.other");
  }

  private CompletableFuture<Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>>
      prepareRename(final Path source, final String content, final String symbol) {
    return service.prepareRename(
        new PrepareRenameParams(
            new TextDocumentIdentifier(source.toUri().toString()),
            offsetToPosition(content, content.indexOf(symbol))));
  }

  @Test
  void completionResult_incompleteOutcome_returnsIncompleteCompletionList() {
    final var item = new CompletionItem("FooService");
    final var result =
        LatheTextDocumentService.completionResult(new CompletionOutcome(List.of(item), null, true));

    assertThat(result.isRight()).isTrue();
    assertThat(result.getRight().isIncomplete()).isTrue();
    assertThat(result.getRight().getItems()).containsExactly(item);
  }

  @Test
  void documentSymbolResult_symbols_returnsDocumentSymbolEitherValues() {
    final var symbol = new DocumentSymbol();
    symbol.setName("Foo");

    final var result = LatheTextDocumentService.documentSymbolResult(List.of(symbol));

    assertThat(result).hasSize(1);
    assertThat(result.get(0).isRight()).isTrue();
    assertThat(result.get(0).getRight()).isSameAs(symbol);
  }

  @Test
  void prepareCallHierarchy_onMethodDeclaration_returnsItem() throws Exception {
    final Path source = writeWorkspaceSource();
    final var content = Files.readString(source);
    host.initialize(tmp);
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(source.toUri().toString(), "java", 1, content)));

    final var params = new CallHierarchyPrepareParams();
    params.setTextDocument(new TextDocumentIdentifier(source.toUri().toString()));
    params.setPosition(offsetToPosition(content, content.indexOf("target")));

    final List<CallHierarchyItem> items =
        service.prepareCallHierarchy(params).get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(items).hasSize(1);
    assertThat(items.get(0).getName()).isEqualTo("target");
  }

  @Test
  void prepareCallHierarchy_notOnMethod_returnsEmpty() throws Exception {
    final Path source = writeWorkspaceSource();
    final var content = Files.readString(source);
    host.initialize(tmp);
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(source.toUri().toString(), "java", 1, content)));

    final var params = new CallHierarchyPrepareParams();
    params.setTextDocument(new TextDocumentIdentifier(source.toUri().toString()));
    params.setPosition(offsetToPosition(content, content.indexOf("Foo")));

    final List<CallHierarchyItem> items =
        service.prepareCallHierarchy(params).get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(items).isEmpty();
  }

  @Test
  void outgoingCalls_fromPreparedItem_returnsCallees() throws Exception {
    final Path sourceRoot = tmp.resolve("module/src/main/java");
    Files.createDirectories(sourceRoot);
    Files.writeString(sourceRoot.resolve("Callee.java"), "class Callee { void run() {} }");
    final Path callerFile = sourceRoot.resolve("Caller.java");
    final String callerContent =
        """
        class Caller { void invoke(Callee c) { c.run(); } }
        class Callee { void run() {} }
        """;
    Files.writeString(callerFile, callerContent);
    TestCompiler.writeModuleParams(tmp, "module", sourceRoot, null);
    host.initialize(tmp);
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(callerFile.toUri().toString(), "java", 1, callerContent)));

    final var prepParams = new CallHierarchyPrepareParams();
    prepParams.setTextDocument(new TextDocumentIdentifier(callerFile.toUri().toString()));
    prepParams.setPosition(offsetToPosition(callerContent, callerContent.indexOf("invoke")));
    final List<CallHierarchyItem> items =
        service.prepareCallHierarchy(prepParams).get(TIMEOUT_S, TimeUnit.SECONDS);
    assertThat(items).hasSize(1);

    final List<CallHierarchyOutgoingCall> calls =
        service
            .callHierarchyOutgoingCalls(new CallHierarchyOutgoingCallsParams(items.get(0)))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(calls).hasSize(1);
    assertThat(calls.get(0).getTo().getName()).isEqualTo("run");
  }

  @Test
  void incomingCalls_fromPreparedItem_returnsCallerAndRanges() throws Exception {
    final Path sourceRoot = tmp.resolve("module/src/main/java");
    final Path source = sourceRoot.resolve("com/example/Foo.java");
    Files.createDirectories(source.getParent());
    final String content =
        "package com.example; class Foo { private void target() {} void caller() { target(); } }";
    Files.writeString(source, content);
    TestCompiler.writeModuleParams(tmp, "module", sourceRoot, null);
    host.initialize(tmp);
    service.didOpen(
        new DidOpenTextDocumentParams(
            new TextDocumentItem(source.toUri().toString(), "java", 1, content)));

    final var prepParams = new CallHierarchyPrepareParams();
    prepParams.setTextDocument(new TextDocumentIdentifier(source.toUri().toString()));
    prepParams.setPosition(offsetToPosition(content, content.indexOf("target")));
    final List<CallHierarchyItem> items =
        service.prepareCallHierarchy(prepParams).get(TIMEOUT_S, TimeUnit.SECONDS);
    assertThat(items).hasSize(1);

    final List<CallHierarchyIncomingCall> calls =
        service
            .callHierarchyIncomingCalls(new CallHierarchyIncomingCallsParams(items.get(0)))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(calls).hasSize(1);
    assertThat(calls.get(0).getFrom().getName()).isEqualTo("caller");
  }

  @Test
  void runTestFuture_freshWorkspace_returnsBlockedOnMissingRunnerJar() throws Exception {
    host.initialize(tmp);

    final var outcome =
        host.onLoopFuture(
                session ->
                    session
                        .runs()
                        .runFuture(
                            new LaunchTarget.Tests(
                                "app",
                                List.of(
                                    new TestSelection(TestSelectionKind.CLASS, "com.example.Foo"))),
                            ""))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(outcome.launched()).isFalse();
    assertThat(outcome.blockedReasons())
        .anyMatch(reason -> reason.startsWith("no lathe-test-runner jar recorded"));
  }

  // A capture an older Lathe wrote, which this one cannot read, is told like a missing one.
  @Test
  void runTestFuture_captureThisLatheCannotRead_blockedWithTheCommandThatCapturesIt()
      throws Exception {
    writeManifest();
    final Path moduleDir =
        Files.createDirectories(tmp.resolve(LatheLayout.LATHE_DIR).resolve("app"));
    Files.writeString(
        moduleDir.resolve(LatheLayout.TEST_LAUNCH_FILE),
        "{\"framework\": \"surefire\"}",
        StandardCharsets.UTF_8);
    host.initialize(tmp);

    assertThat(blockedReasons("com.example.Foo"))
        .containsExactly(
            "no captured test launch for app; run `%s` to capture it"
                .formatted(LatheLayout.captureTestsCommand("app")));
  }

  @Test
  void runTestFuture_moduleWithoutACapturedLaunch_blockedWithTheCommandThatCapturesIt()
      throws Exception {
    writeManifest();
    host.initialize(tmp);

    assertThat(blockedReasons("com.example.Foo"))
        .containsExactly(
            "no captured test launch for app; run `%s` to capture it"
                .formatted(LatheLayout.captureTestsCommand("app")));
  }

  // On Gradle, the sync skips JUnit 4 tests without the vintage engine and captures nothing. The
  // synced path may lack an engine the test runtime has (Gradle's testRuntimeOnly), so that is a
  // hint after the sync, given only where JUnit 4 is on the path and no JUnit Platform is.
  @Test
  void runTestFuture_testPathWithJUnit4AndNoPlatform_addsTheVintageEngineHint() throws Exception {
    writeManifest();
    final Path sourceRoot = tmp.resolve("app/src/test/java");
    final Path repository = tmp.resolve("repository");
    final Path junit4 = repository.resolve("junit-4.13.2.jar");
    final Path commons = repository.resolve("junit-platform-commons-1.13.4.jar");
    final Path standalone = repository.resolve("junit-platform-console-standalone-1.13.4.jar");
    final var syncRemedy =
        "no captured test launch for app; run `%s` to capture it"
            .formatted(LatheLayout.captureTestsCommand("app"));
    TestCompiler.writeTestPathParams(tmp, MODULE, sourceRoot, List.of(junit4), List.of());
    host.initialize(tmp);

    assertThat(blockedReasons("com.example.FooTest"))
        .singleElement()
        .asString()
        .startsWith(syncRemedy + ". Its test path has JUnit 4 but no JUnit Platform")
        .contains("org.junit.vintage:junit-vintage-engine");

    final Map<String, List<List<Path>>> platformPaths =
        Map.of(
            "the platform beside JUnit 4", List.of(List.of(junit4, commons), List.of()),
            "on the module path (JPMS)", List.of(List.of(), List.of(junit4, commons)),
            "the all-in-one launcher", List.of(List.of(junit4, standalone), List.of()),
            "no JUnit 4 (TestNG, say)", List.of(List.of(), List.of()));
    for (final Map.Entry<String, List<List<Path>>> paths : platformPaths.entrySet()) {
      TestCompiler.writeTestPathParams(
          tmp, MODULE, sourceRoot, paths.getValue().get(0), paths.getValue().get(1));
      host.initialize(tmp);

      assertThat(blockedReasons("com.example.FooTest"))
          .as(paths.getKey())
          .containsExactly(syncRemedy);
    }
  }

  // The module at the reactor root reads as "." and adds no module to the command.
  @Test
  void runTestFuture_rootModuleWithoutACapturedLaunch_namesItAsDot() throws Exception {
    writeManifest();
    host.initialize(tmp);

    final var outcome =
        host.onLoopFuture(
                session ->
                    session
                        .runs()
                        .runFuture(
                            new LaunchTarget.Tests(
                                "",
                                List.of(
                                    new TestSelection(TestSelectionKind.CLASS, "com.example.Foo"))),
                            ""))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(outcome.blockedReasons())
        .containsExactly(
            "no captured test launch for .; run `%s` to capture it"
                .formatted(LatheLayout.captureTestsCommand("")));
  }

  // A class the build's test filter leaves out (an integration test) is never captured, so no sync
  // is named for it; a class the filter includes still gets the command that captures it.
  @Test
  void runTestFuture_classTheTestFilterLeavesOut_blockedWithoutASync() throws Exception {
    writeManifest();
    Json.write(
        new TestFilterData(List.of("(.*\\.)?[^.]*Test"), List.of()),
        Files.createDirectories(tmp.resolve(LatheLayout.LATHE_DIR).resolve("app"))
            .resolve(LatheLayout.TEST_FILTER_FILE));
    host.initialize(tmp);

    assertThat(blockedReasons("com.example.SignedJarIT#signs()"))
        .singleElement()
        .asString()
        .startsWith("com.example.SignedJarIT: the build's test filter for app leaves it out")
        .doesNotContain("lathe-sync");
    assertThat(blockedReasons("com.example.FooTest"))
        .singleElement()
        .asString()
        .contains(LatheLayout.captureTestsCommand("app"));
  }

  // A class only a Gradle source set's tree holds replays from that tree's launch: before its test
  // task has captured one, the run names the source set and how its task captures it (the editor's
  // sync never does); classes of two source sets in one run are refused.
  @Test
  void runTestFuture_classesOfSourceSetTrees_blockedNamingTheSourceSet() throws Exception {
    writeManifest();
    sourceSetTree("integrationTest", "com.example.BookIT");
    sourceSetTree("jakartaData", "com.example.DataTest");
    host.initialize(tmp);

    assertThat(blockedReasons("com.example.BookIT#finds()"))
        .singleElement()
        .asString()
        .startsWith("no captured launch of the integrationTest tests of app:")
        .contains("-Plathe.capture.only=true")
        .doesNotContain(LatheLayout.captureTestsCommand("app"));
    assertThat(blockedReasons("com.example.BookIT", "com.example.DataTest"))
        .singleElement()
        .asString()
        .contains("more than one source set of app", "integrationTest", "jakartaData");
  }

  @Test
  void runTestFuture_rootModuleClassesOfSourceSetTrees_blockedNamingTheRootModule()
      throws Exception {
    writeManifest();
    sourceSetTree("", "integrationTest", "com.example.BookIT");
    sourceSetTree("", "jakartaData", "com.example.DataTest");
    host.initialize(tmp);

    assertThat(blockedReasonsIn("", "com.example.BookIT", "com.example.DataTest"))
        .singleElement()
        .asString()
        .contains("more than one source set of . (", "integrationTest", "jakartaData");
  }

  // With its launch captured, a source set's class replays from it, a test and a main alike: here
  // the launch names a jar that is gone, which the gate reports, so no JVM starts. A run of a test
  // class and a source set's together is refused.
  @Test
  void runFutures_classOfASourceSetTree_replayFromItsOwnLaunch() throws Exception {
    writeManifest();
    sourceSetTree("integrationTest", "com.example.BookIT");
    final Path gone = tmp.resolve("gone/lib.jar");
    Json.write(
        new TestLaunchData(
            "junit-platform",
            LaunchMode.CLASSPATH,
            "/jdk",
            "",
            List.of(),
            List.of(gone.toString()),
            Map.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            ""),
        tmp.resolve(LatheLayout.LATHE_DIR)
            .resolve("app")
            .resolve(LatheLayout.testLaunchFile(LatheLayout.sourceSetTree("integrationTest"))));
    host.initialize(tmp);

    assertThat(blockedReasons("com.example.BookIT"))
        .anyMatch(reason -> reason.contains(gone.toString()));
    final var main =
        host.onLoopFuture(
                session ->
                    session
                        .runs()
                        .runFuture(new LaunchTarget.Main("app", "com.example.BookIT"), ""))
            .get(TIMEOUT_S, TimeUnit.SECONDS);
    assertThat(main.launched()).isFalse();
    assertThat(main.blockedReasons()).anyMatch(reason -> reason.contains(gone.toString()));
    assertThat(blockedReasons("com.example.BookIT", "com.example.FooTest"))
        .singleElement()
        .asString()
        .contains("more than one source set of app", "test", "integrationTest");
  }

  // FR-039: a folder two trees compile (Gradle's demoTests suite adding src/demo/java, as JUnit
  // Pioneer's build does) is searched once, in the tree owning it: each use there of a type both
  // trees depend on is one reference, and a rename edits it once.
  @Test
  void referencesAndRename_sourceRootOfTwoTrees_eachUseOnce() throws Exception {
    writeManifest();
    final Path target = tmp.resolve("app/src/lib/java/com/example/Target.java");
    final String targetContent =
        "package com.example;\npublic class Target { public static void target() {} }\n";
    final Path user = tmp.resolve("app/src/demo/java/com/example/User.java");
    final String userContent =
        "package com.example;\nclass User { void use() { Target.target(); Target.target(); } }\n";
    Files.createDirectories(target.getParent());
    Files.createDirectories(user.getParent());
    Files.writeString(target, targetContent);
    Files.writeString(user, userContent);
    final List<String> lib =
        List.of(
            tmp.resolve(LatheLayout.LATHE_DIR)
                .resolve("app")
                .resolve(LatheLayout.sourceSetTree("lib"))
                .toString());
    sourceSetTree("lib", "com.example.Target");
    sourceSetTree(MODULE, "demo", "com.example.User", List.of("demo"), lib);
    sourceSetTree(MODULE, "demoTests", "com.example.UserTest", List.of("demoTests", "demo"), lib);
    host.initialize(tmp);
    // The startup pass writes these trees into .lathe/; ended mid-write, the test left a file
    // being created there, which Windows would not let the temp dir's cleanup delete.
    awaitStartup();
    openDoc(target, targetContent);
    final int offset = targetContent.indexOf("target()");

    final List<? extends Location> locations =
        service
            .references(referenceParams(target, targetContent, offset, null))
            .get(TIMEOUT_S, TimeUnit.SECONDS);
    final WorkspaceEdit edit =
        service
            .rename(
                new RenameParams(
                    new TextDocumentIdentifier(target.toUri().toString()),
                    offsetToPosition(targetContent, offset),
                    "renamed"))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(locations)
        .filteredOn(location -> location.getUri().equals(user.toUri().toString()))
        .hasSize(2);
    assertThat(locations).doesNotHaveDuplicates();
    assertThat(edit.getChanges().get(user.toUri().toString())).hasSize(2);
  }

  // FR-039: searched from the tree that does not own the shared folder, its uses there are still
  // found, once: a type declared in src/demo/java is both trees' own, so the scope is the asking
  // tree alone, and the shared files are its to search.
  @Test
  void references_typeInASharedSourceRootFromTheOtherTree_findsItsUsesThereOnce() throws Exception {
    writeManifest();
    final Path helper = tmp.resolve("app/src/demo/java/com/example/Helper.java");
    final Path user = tmp.resolve("app/src/demo/java/com/example/User.java");
    final Path test = tmp.resolve("app/src/demoTests/java/com/example/HelperTest.java");
    final String testContent =
        "package com.example;\nclass HelperTest { Helper helper = new Helper(); }\n";
    Files.createDirectories(helper.getParent());
    Files.createDirectories(test.getParent());
    Files.writeString(helper, "package com.example;\npublic class Helper {}\n");
    Files.writeString(user, "package com.example;\nclass User { Helper helper; }\n");
    Files.writeString(test, testContent);
    sourceSetTree("demo", "com.example.Helper");
    sourceSetTree(
        MODULE, "demoTests", "com.example.HelperTest", List.of("demoTests", "demo"), List.of());
    host.initialize(tmp);
    // The startup pass writes these trees into .lathe/; ended mid-write, the test left a file
    // being created there, which Windows would not let the temp dir's cleanup delete.
    awaitStartup();
    openDoc(test, testContent);

    final List<? extends Location> locations =
        service
            .references(
                referenceParams(test, testContent, testContent.indexOf("Helper helper"), null))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(locations)
        .filteredOn(location -> location.getUri().equals(user.toUri().toString()))
        .hasSize(1);
    assertThat(locations).doesNotHaveDuplicates();
  }

  // A source set's tree of a module (app unless named) as a sync leaves it: its params and one
  // compiled class. Its
  // source roots are its own folder, or the folders of the source sets named.
  private void sourceSetTree(final String sourceSet, final String className) throws Exception {
    sourceSetTree(MODULE, sourceSet, className);
  }

  private void sourceSetTree(final String module, final String sourceSet, final String className)
      throws Exception {
    sourceSetTree(module, sourceSet, className, List.of(sourceSet), List.of());
  }

  private void sourceSetTree(
      final String module,
      final String sourceSet,
      final String className,
      final List<String> rootSourceSets,
      final List<String> classpath)
      throws Exception {
    final String tree = LatheLayout.sourceSetTree(sourceSet);
    final Path moduleDir = tmp.resolve(LatheLayout.LATHE_DIR).resolve(module);
    final Path classFile = moduleDir.resolve(tree).resolve(className.replace('.', '/') + ".class");
    Files.createDirectories(classFile.getParent());
    Files.writeString(classFile, "");
    Json.write(
        new ModuleConfigData(
            tree,
            tmp.resolve(module).resolve("build/classes/java").resolve(sourceSet).toString(),
            null,
            rootSourceSets.stream()
                .map(
                    root ->
                        tmp.resolve(module).resolve("src").resolve(root).resolve("java").toString())
                .toList(),
            classpath,
            List.of(),
            List.of(),
            null,
            null,
            false,
            false,
            null,
            null,
            null,
            false,
            true,
            null,
            List.of()),
        moduleDir.resolve(LatheLayout.paramsFileName(tree)));
  }

  // The agent's notes share the problem text without the prefix; the editor's message keeps it.
  @Test
  void initialize_latheFromAnotherVersion_warnsWithThePrefixedRemedy() throws Exception {
    Files.writeString(
        Files.createDirectories(tmp.resolve(LatheLayout.LATHE_DIR))
            .resolve(LatheLayout.WORKSPACE_JSON),
        "{\"schemaVersion\": \"0\", \"workspaceRoot\": \".\"}");

    host.initialize(tmp);

    verify(client, timeout(TIMEOUT_MS))
        .showMessage(
            argThat(
                m ->
                    m.getType() == MessageType.Warning
                        && m.getMessage()
                            .startsWith("Lathe: .lathe/ was written by another Lathe version")));
  }

  // A workspace.json that cannot be read (here not UTF-8) is reported with its remedy, rather than
  // failing the load before the editor is told anything.
  @Test
  void initialize_unreadableWorkspaceJson_warnsWithTheRemedy() throws Exception {
    Files.write(
        Files.createDirectories(tmp.resolve(LatheLayout.LATHE_DIR))
            .resolve(LatheLayout.WORKSPACE_JSON),
        new byte[] {(byte) 0xC3, (byte) 0x28});

    host.initialize(tmp);

    verify(client, timeout(TIMEOUT_MS))
        .showMessage(
            argThat(
                m ->
                    m.getType() == MessageType.Warning
                        && m.getMessage()
                            .startsWith(
                                "Lathe: %s/%s could not be read"
                                    .formatted(LatheLayout.LATHE_DIR, LatheLayout.WORKSPACE_JSON))
                        && m.getMessage().contains(LatheLayout.SYNC_SCRIPT_COMMAND)));
  }

  // A build that found every module up to date compiled none through Lathe: each file would only
  // say it is outside every module, so the load says why instead of "ready".
  @Test
  void initialize_workspaceWithoutAModule_warnsThatTheBuildCompiledNothing() throws Exception {
    writeManifest();

    host.initialize(tmp);

    verify(client, timeout(TIMEOUT_MS))
        .showMessage(
            argThat(
                m ->
                    m.getType() == MessageType.Warning
                        && m.getMessage().startsWith("Lathe: the workspace has no module yet")
                        && m.getMessage().contains("`mvn clean`")
                        && m.getMessage()
                            .endsWith("`%s`.".formatted(LatheLayout.SYNC_SCRIPT_COMMAND))));
  }

  @Test
  void initialize_workspaceWithAModule_saysReady() throws Exception {
    openShop();

    verify(client, timeout(TIMEOUT_MS))
        .showMessage(
            argThat(
                m ->
                    m.getType() == MessageType.Info
                        && m.getMessage().equals("Lathe: workspace ready.")));
  }

  private void writeManifest() throws Exception {
    Json.write(
        new WorkspaceManifestData(
            LatheLayout.SCHEMA_VERSION,
            tmp.toString(),
            null,
            List.of(tmp.resolve("lathe-test-runner.jar").toString()),
            null,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            null,
            Map.of(),
            List.of(),
            Map.of()),
        Files.createDirectories(tmp.resolve(LatheLayout.LATHE_DIR))
            .resolve(LatheLayout.WORKSPACE_JSON));
  }

  private List<String> blockedReasons(final String... selected) throws Exception {
    return blockedReasonsIn(MODULE, selected);
  }

  private List<String> blockedReasonsIn(final String module, final String... selected)
      throws Exception {
    final List<TestSelection> selections =
        Arrays.stream(selected)
            .map(
                value ->
                    new TestSelection(
                        value.contains("#") ? TestSelectionKind.METHOD : TestSelectionKind.CLASS,
                        value))
            .toList();
    final var outcome =
        host.onLoopFuture(
                session -> session.runs().runFuture(new LaunchTarget.Tests(module, selections), ""))
            .get(TIMEOUT_S, TimeUnit.SECONDS);
    assertThat(outcome.launched()).isFalse();
    return outcome.blockedReasons();
  }

  private static DidChangeTextDocumentParams changeParams(final String text) {
    final var id = new VersionedTextDocumentIdentifier(URI, 1);
    final var change = new TextDocumentContentChangeEvent();
    change.setText(text);
    return new DidChangeTextDocumentParams(id, List.of(change));
  }

  private static DocumentFormattingParams formattingParams() {
    final var params = new DocumentFormattingParams();
    params.setTextDocument(new TextDocumentIdentifier(URI));
    params.setOptions(new FormattingOptions(2, true));
    return params;
  }

  @Test
  void typeHierarchySubtypes_declarationFileNotOpen_stillResolvesSubtypes() throws Exception {
    // Type-hierarchy relations must not require the type's declaration file to be open.
    final Path sourceRoot = tmp.resolve("module/src/main/java");
    final Path pkg = sourceRoot.resolve("com/example");
    Files.createDirectories(pkg);
    final Path api = pkg.resolve("Api.java");
    final Path impl = pkg.resolve("Impl.java");
    Files.writeString(api, "package com.example; public interface Api {}\n");
    Files.writeString(impl, "package com.example; public class Impl implements Api {}\n");
    // Compile both into the module's reactor classes dir so the reactor scan indexes Impl <: Api.
    TestJavac.compileToDir(tmp.resolve(".lathe/module/classes"), api, impl);
    TestCompiler.writeModuleParams(tmp, "module", sourceRoot, null);
    host.initialize(tmp);

    // Item for Api whose routingUri is Api.java — which is never opened (only usages would be).
    final var data = new TypeHierarchyItemData("com.example.Api", api.toUri().toString());
    final var range = new Range(new Position(0, 0), new Position(0, 0));
    final var item =
        new TypeHierarchyItem("Api", SymbolKind.Interface, api.toUri().toString(), range, range);
    item.setData(TypeHierarchyItemDataCodec.encode(data));

    final List<TypeHierarchyItem> subtypes =
        service
            .typeHierarchySubtypes(new TypeHierarchySubtypesParams(item))
            .get(TIMEOUT_S, TimeUnit.SECONDS);

    assertThat(subtypes).extracting(TypeHierarchyItem::getName).contains("Impl");
  }

  @Test
  void workspaceSymbol_sourceWithoutCompiledClass_foundFromSource_compiledTypeStillFound()
      throws Exception {
    final DepFixture fx = depWithUsers(1);
    // On disk but never compiled into the mirror: it does not compile, as a type restored by a
    // bulk external change the server defers to a sync has no class either.
    TestCompiler.writeModuleSource(
        tmp,
        "com/example/Restored.java",
        "package com.example;\npublic class Restored { Missing m; }\n");
    host.initialize(tmp);
    awaitStartup();

    assertThat(symbolNames("Restored")).contains("Restored");
    assertThat(symbolNames("Dep")).contains("Dep");
  }

  private List<String> symbolNames(final String query) throws Exception {
    return host
        .onLoop(session -> session.features().workspaceSymbol(query, false))
        .get(TIMEOUT_S, TimeUnit.SECONDS)
        .stream()
        .map(SymbolInformation::getName)
        .toList();
  }

  @Test
  void moduleRelOf_sourceInsideOrOutsideAModule_namesTheRegistryModuleOrNone() throws Exception {
    final Path api =
        TestCompiler.writeMirroredModule(
                tmp,
                "platform/api",
                Map.of("com/example/api/Api.java", "package com.example.api; public class Api {}"),
                List.of(),
                1_000L)
            .get(0);

    host.initialize(tmp);
    awaitStartup();

    // On the loop, where the format engine that asks for it runs.
    assertThat(
            host.onLoop(session -> session.formats().moduleRelOf(api))
                .get(TIMEOUT_S, TimeUnit.SECONDS))
        .contains("platform/api");
    assertThat(
            host.onLoop(session -> session.formats().moduleRelOf(tmp.resolve("scripts/Tool.java")))
                .get(TIMEOUT_S, TimeUnit.SECONDS))
        .isEmpty();
  }

  private Path writeWorkspaceSource() throws Exception {
    final Path sourceRoot = tmp.resolve("module/src/main/java");
    final Path source = sourceRoot.resolve("com/example/Foo.java");
    Files.createDirectories(source.getParent());
    Files.writeString(
        source, "package com.example; class Foo { private void target() { target(); } }");
    TestCompiler.writeModuleParams(tmp, "module", sourceRoot, null);
    return source;
  }

  // Go to type definition: the declared type of the symbol at the cursor, an array's element type,
  // a generic's own type, a constructor's class, a method's return type, a type itself; nothing for
  // a primitive.
  @Test
  void typeDefinition_symbolsOfEachKind_goToTheirTypeDeclaration() throws Exception {
    final String use =
        """
        package com.example;
        class Use {
          Foo field;
          Bar make() { return new Bar(); }
          void m(Foo param, Foo[] array, Box<Foo> box, int count) {
            Foo local = param;
            make();
            new Foo();
          }
        }
        """;
    final List<Path> files =
        TestCompiler.writeMirroredModule(
            tmp,
            "module",
            Map.of(
                "com/example/Use.java", use,
                "com/example/Foo.java", "package com.example;\nclass Foo {}\n",
                "com/example/Bar.java", "package com.example;\nclass Bar {}\n",
                "com/example/Box.java", "package com.example;\nclass Box<T> {}\n"),
            List.of(),
            1_000L);
    final Path useFile =
        files.stream().filter(file -> file.endsWith("Use.java")).findFirst().orElseThrow();
    host.initialize(tmp);
    awaitStartup();
    openDoc(useFile, use);
    awaitWorkerIdle();

    final Map<String, String> expected = new LinkedHashMap<>();
    expected.put("field;", "Foo.java");
    expected.put("Foo field", "Foo.java");
    expected.put("make() {", "Bar.java");
    expected.put("make();", "Bar.java");
    expected.put("param,", "Foo.java");
    expected.put("array,", "Foo.java");
    expected.put("box,", "Box.java");
    expected.put("local =", "Foo.java");
    expected.put("Foo();", "Foo.java");
    expected.put("count)", "none");
    final Map<String, String> actual = new LinkedHashMap<>();
    for (final String token : expected.keySet()) {
      final var result =
          service
              .typeDefinition(
                  new TypeDefinitionParams(
                      new TextDocumentIdentifier(useFile.toUri().toString()),
                      Positions.offsetToPosition(use, use.indexOf(token))))
              .get(10, TimeUnit.SECONDS)
              .getLeft();
      actual.put(
          token,
          result.isEmpty()
              ? "none"
              : Path.of(java.net.URI.create(result.get(0).getUri())).getFileName().toString());
    }

    assertThat(actual).isEqualTo(expected);
  }

  @Test
  void definition_jdkTypeWithSourcesMissing_explainsOnceWhatToInstall() throws Exception {
    final String use =
        """
        package com.example;

        class Use {
          Foo foo;
          String text = "x";
          int size = text.length();
        }
        """;
    final List<Path> files =
        TestCompiler.writeMirroredModule(
            tmp,
            "module",
            Map.of(
                "com/example/Use.java",
                use,
                "com/example/Foo.java",
                "package com.example;\nclass Foo {}\n"),
            List.of(),
            1_000L);
    final Path home = tmp.resolve("jdk");
    TestCompiler.recordJdk(
        tmp, new JdkSourceData("Vendor", "21.0.1", SourceStatus.MISSING, home, null, null, null));
    final Path useFile =
        files.stream().filter(file -> file.endsWith("Use.java")).findFirst().orElseThrow();
    host.initialize(tmp);
    awaitStartup();
    openDoc(useFile, use);
    awaitWorkerIdle();

    assertThat(definitionAt(useFile, use, "Foo foo")).hasSize(1);
    assertThat(definitionAt(useFile, use, "String text")).isEmpty();
    assertThat(definitionAt(useFile, use, "length()")).isEmpty();
    verify(client, timeout(TIMEOUT_MS).times(1))
        .showMessage(
            argThat(
                m ->
                    m.getType() == MessageType.Warning
                        && m.getMessage().startsWith("JDK sources are missing: ")
                        && m.getMessage()
                            .contains(home.resolve(LatheLayout.JDK_SOURCE_ZIP).toString())));
  }

  // An empty jump into a dependency without sources says where the type is declared, once per
  // dependency rather than on every jump.
  @Test
  void definition_typeFromADependencyWithoutSources_saysWhereItIsDeclaredOnce() throws Exception {
    final String use = "package com.example; class Use { com.lib.Lib first; com.lib.Lib second; }";
    final Path useFile = TestCompiler.writeModuleSource(tmp, "com/example/Use.java", use);
    TestCompiler.recordSourcelessDependency(
        tmp, "com.lib:lib:1", Map.of("com/lib/Lib.java", "package com.lib; public class Lib {}"));
    host.initialize(tmp);
    awaitStartup();
    openDoc(useFile, use);
    awaitWorkerIdle();

    assertThat(definitionAt(useFile, use, "Lib first")).isEmpty();
    assertThat(definitionAt(useFile, use, "Lib second")).isEmpty();
    verify(client, timeout(TIMEOUT_MS).times(1))
        .showMessage(
            argThat(
                m ->
                    m.getType() == MessageType.Info
                        && m.getMessage()
                            .equals("No source for com.lib.Lib: com.lib:lib:1 has no sources.")));
  }

  // An empty jump to a workspace type written in Kotlin names its language and file, once per file.
  @Test
  void definition_typeWrittenInKotlin_saysSoOnce() throws Exception {
    TestCompiler.kotlinClassInMirror(tmp, "com.example.Binder");
    final String use = "package com.example; class Use { Binder first; Binder second; }";
    final Path useFile = TestCompiler.writeModuleSource(tmp, "com/example/Use.java", use);
    host.initialize(tmp);
    awaitStartup();
    openDoc(useFile, use);
    awaitWorkerIdle();

    assertThat(definitionAt(useFile, use, "Binder first")).isEmpty();
    assertThat(definitionAt(useFile, use, "Binder second")).isEmpty();
    verify(client, timeout(TIMEOUT_MS).times(1))
        .showMessage(
            argThat(
                m ->
                    m.getType() == MessageType.Info
                        && m.getMessage()
                            .equals(
                                "com.example.Binder is written in Kotlin (Binder.kt), which Lathe does not read.")));
  }

  private List<? extends Location> definitionAt(
      final Path file, final String content, final String token) throws Exception {
    return service
        .definition(
            new DefinitionParams(
                new TextDocumentIdentifier(file.toUri().toString()),
                Positions.offsetToPosition(content, content.indexOf(token))))
        .get(10, TimeUnit.SECONDS)
        .getLeft();
  }
}
