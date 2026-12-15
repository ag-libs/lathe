package io.github.aglibs.lathe.server;

import io.github.aglibs.lathe.analysis.CodeActionRequest;
import io.github.aglibs.lathe.analysis.CompletionOutcome;
import io.github.aglibs.lathe.analysis.DefinitionResult;
import io.github.aglibs.lathe.analysis.DiagnosticPayload;
import io.github.aglibs.lathe.analysis.HierarchyFeatures;
import io.github.aglibs.lathe.analysis.LearnedStaticImports;
import io.github.aglibs.lathe.analysis.MissingImportsResult;
import io.github.aglibs.lathe.analysis.NavigationFeatures;
import io.github.aglibs.lathe.analysis.RunTarget;
import io.github.aglibs.lathe.analysis.RunnableKind;
import io.github.aglibs.lathe.analysis.SemanticToken;
import io.github.aglibs.lathe.analysis.SourceFeatureRequest;
import io.github.aglibs.lathe.analysis.SourcelessSymbol;
import io.github.aglibs.lathe.analysis.TokenScanner;
import io.github.aglibs.lathe.analysis.TransientSource;
import io.github.aglibs.lathe.analysis.TypeHierarchyExplorerResult;
import io.github.aglibs.lathe.analysis.TypeHierarchyItemDataCodec;
import io.github.aglibs.lathe.analysis.WorkspaceTypeIndex;
import io.github.aglibs.lathe.core.IOUtil;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.core.LatheUri;
import io.github.aglibs.lathe.core.Stopwatch;
import io.github.aglibs.lathe.server.module.CompilationWorker;
import io.github.aglibs.lathe.server.module.ModuleNameDiscovery;
import io.github.aglibs.lathe.server.module.ModuleSourceConfig;
import io.github.aglibs.lathe.server.run.TestCounterparts;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionContext;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.FoldingRange;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.MessageType;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SemanticTokens;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TypeHierarchyItem;
import org.eclipse.lsp4j.jsonrpc.CancelChecker;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

// What an editor or agent asks about the code: the open document's features (hover, navigation,
// completion, code actions, tokens, symbols, folds), type hierarchies, workspace symbols, runnable
// targets and a file's test counterparts. Event-loop state: it reads the open documents, the router
// and the reactor index, each of which checks the loop.
final class DocumentFeatures {

  private static final Logger LOG = Logger.getLogger(DocumentFeatures.class.getName());

  // Upper bound on transitive subtypes returned by the type-hierarchy explorer, so a near-Object or
  // huge marker-interface anchor cannot flood the picker or the source-locating pass. Beyond it the
  // result is flagged truncated.
  private static final int TYPE_HIERARCHY_NODE_CAP = 2000;

  private final WorkspaceState state;
  private final ReactorTypeIndex reactorIndex;
  private final FeatureRouter router;
  private final DocumentRegistry docs;
  private final LatheLanguageClient client;
  private final ServerEventLoop eventLoop;
  // Whether this session has told the user that JDK sources are missing: once is enough.
  private boolean jdkSourcesNoteShown;
  // The dependencies without sources this session has told the user about, each once.
  private final Set<String> sourcelessNotesShown = new HashSet<>();
  // The workspace types written in Kotlin or Groovy it has told the user about, each once: a file
  // name alone is not one file, as two packages may each hold an Extensions.kt.
  private final Set<String> otherLanguageNotesShown = new HashSet<>();

  DocumentFeatures(
      final WorkspaceState state,
      final ReactorTypeIndex reactorIndex,
      final FeatureRouter router,
      final DocumentRegistry docs,
      final LatheLanguageClient client,
      final ServerEventLoop eventLoop) {
    this.state = state;
    this.reactorIndex = reactorIndex;
    this.router = router;
    this.docs = docs;
    this.client = client;
    this.eventLoop = eventLoop;
  }

  // The tests of the file's type, or from a test the type it tests.
  TestCounterparts testCounterparts(final String uri) {
    final Path file = LatheUri.toPath(uri);
    return TestCounterparts.find(
        file,
        state.layout().filePackage(file),
        state.registry()::moduleSourceFor,
        reactorIndex.current(),
        state.registry().allSourceRoots());
  }

  CompletableFuture<List<RunTarget>> runnablesFuture(final String uri) {
    // Only an open document has editor content to analyze. The neotest client discovers against the
    // server-confirmed open (its first publishDiagnostics), so a miss here means the file genuinely
    // isn't open — answer empty rather than speculatively compile from disk.
    final OpenDocument doc = docs.get(uri);
    if (doc == null) {
      LOG.fine(() -> "[runnables] %s no open doc → empty".formatted(uri));
      return CompletableFuture.completedFuture(List.of());
    }

    final var t = Stopwatch.start();
    if (router.routeCompiler(uri) instanceof final CompilerRoute.Module module) {
      router.touchAnalysisCache(uri);
      final String moduleRel = state.layout().moduleRel(module.config());
      // A package run replays the test tree's launch: from another source set's file it would run
      // the test tree's package, not this one.
      final boolean sourceSetTree =
          module.config().sourceTree().startsWith(LatheLayout.SOURCE_SET_TREE_PREFIX);
      return module
          .worker()
          .submit(
              session -> session.files().runnables(uri, doc.content(), doc.version(), moduleRel))
          .thenApply(targets -> sourceSetTree ? withoutPackageRuns(targets) : targets)
          .thenApply(FeatureAnswers.logged(LOG, "runnables", uri, t, "targets"));
    }

    return CompletableFuture.completedFuture(List.of());
  }

  private static List<RunTarget> withoutPackageRuns(final List<RunTarget> targets) {
    return targets.stream().filter(target -> target.kind() != RunnableKind.TEST_PACKAGE).toList();
  }

  // A reactor file checked without opening it: no open document, no analysis kept.
  CompletableFuture<List<Diagnostic>> diagnosticsTransientFuture(
      final String uri, final String content) {
    return router.routeCompiler(uri) instanceof final CompilerRoute.Module module
        ? module.worker().submit(session -> session.diagnosticsTransient(uri, content))
        : CompletableFuture.completedFuture(List.of());
  }

  // Many reactor files checked that way, by URI, as verify_change checks a change's callers: a
  // tree's files share a task, up to the batch cap, and the trees run side by side on their own
  // workers. A file no module compiles is left out. context: sources each task analyzes with its
  // files for what they declare, without diagnosing them.
  CompletableFuture<Map<String, List<Diagnostic>>> diagnosticsTransientFuture(
      final Map<String, String> contents,
      final List<TransientSource> context,
      final CancelChecker cancelChecker) {
    eventLoop.checkOnLoop();
    final Map<ModuleSourceConfig, List<TransientSource>> byTree =
        contents.entrySet().stream()
            .flatMap(this::withTree)
            .collect(
                Collectors.groupingBy(
                    Map.Entry::getKey,
                    Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    return FeatureAnswers.concatAll(
            byTree.entrySet().stream()
                .flatMap(
                    tree ->
                        checkedInChunks(
                            state.registry().workerFor(tree.getKey()),
                            tree.getValue(),
                            seenBy(tree.getKey(), context),
                            cancelChecker)))
        .thenApply(
            checked ->
                checked.stream()
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue)));
  }

  private Stream<Map.Entry<ModuleSourceConfig, TransientSource>> withTree(
      final Map.Entry<String, String> file) {
    return state
        .registry()
        .moduleSourceFor(LatheUri.toPath(file.getKey()))
        .map(tree -> Map.entry(tree, new TransientSource(file.getKey(), file.getValue())))
        .stream();
  }

  // The context a tree's files can see: of the tree itself or one it compiles against. Elsewhere a
  // context source fails to resolve, and an error in a task makes javac skip flow analysis there.
  private List<TransientSource> seenBy(
      final ModuleSourceConfig tree, final List<TransientSource> context) {
    return context.stream()
        .filter(
            source ->
                state
                    .registry()
                    .moduleSourceFor(LatheUri.toPath(source.uri()))
                    .filter(
                        own ->
                            own.equals(tree)
                                || tree.compiledAgainst().contains(own.latheClassesDir()))
                    .isPresent())
        .toList();
  }

  private static Stream<CompletableFuture<List<Map.Entry<String, List<Diagnostic>>>>>
      checkedInChunks(
          final CompilationWorker worker,
          final List<TransientSource> sources,
          final List<TransientSource> context,
          final CancelChecker cancelChecker) {
    return IntStream.iterate(
            0, from -> from < sources.size(), from -> from + CompilationWorker.ANALYSIS_BATCH_MAX)
        .mapToObj(
            from ->
                List.copyOf(
                    sources.subList(
                        from,
                        Math.min(from + CompilationWorker.ANALYSIS_BATCH_MAX, sources.size()))))
        .map(
            chunk ->
                worker.submit(
                    session ->
                        List.copyOf(
                            session
                                .diagnosticsTransientBatch(chunk, context, cancelChecker)
                                .entrySet())));
  }

  CompletableFuture<Hover> hoverFuture(
      final String uri, final Position pos, final CancelChecker cancelChecker) {
    return router.positionFeature(
        "hover",
        uri,
        pos,
        null,
        cancelChecker,
        (session, request) -> session.navigation().hover(request));
  }

  // Hover without the argument hint: the symbol at the position, for the agent tools.
  CompletableFuture<Hover> describeFuture(
      final String uri, final Position pos, final CancelChecker cancelChecker) {
    return router.positionFeature(
        "describe",
        uri,
        pos,
        null,
        cancelChecker,
        (session, request) -> session.navigation().describe(request));
  }

  // Whether the position is on a name. What cannot be checked (a file no module compiles, a failed
  // check) passes, and the tool gives its own answer.
  CompletableFuture<Boolean> onNameFuture(final String uri, final Position pos) {
    return router.positionFeature(
        "onName",
        uri,
        pos,
        true,
        CompilationWorker.NOT_CANCELLED,
        (session, request) -> session.navigation().onName(request));
  }

  CompletableFuture<SignatureHelp> signatureHelpFuture(
      final String uri, final Position pos, final CancelChecker cancelChecker) {
    return router.positionFeature(
        "signatureHelp",
        uri,
        pos,
        null,
        cancelChecker,
        (session, request) -> session.navigation().signatureHelp(request));
  }

  CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>>
      definitionFuture(final String uri, final Position pos) {
    return explainedDefinitionFuture(uri, pos)
        .thenApply(answer -> showEmptyAnswerNotes(uri, answer))
        .thenApply(FeatureAnswers::definitionResult);
  }

  // A definition's locations, with why it found none: the manifest's explanation when it named a
  // JDK element while the workspace has no JDK sources, the dependency without sources that
  // declares the type it named, or the language javac cannot read a workspace type it named is
  // written in. MCP shows the explanation with each empty answer; the editor shows the JDK one
  // once,
  // each dependency's once, and each such type's once.
  CompletableFuture<ExplainedDefinition> explainedDefinitionFuture(
      final String uri, final Position pos) {
    logPositionRequest("definition", uri, pos);
    return router
        .positionFeature(
            "definition",
            uri,
            pos,
            DefinitionResult.none(),
            CompilationWorker.NOT_CANCELLED,
            (session, request) -> session.navigation().definitionResult(request))
        .thenApply(this::explain);
  }

  private ExplainedDefinition explain(final DefinitionResult result) {
    eventLoop.checkOnLoop();
    return new ExplainedDefinition(
        result.locations(),
        result.needsJdkSources() ? state.manifest().jdkSourcesNote().orElse(null) : null,
        result.sourceless(),
        result.otherLanguage());
  }

  // An empty jump looks like a Lathe failure: the session's first one into the JDK, its first into
  // each dependency without sources, and its first to each type written in Kotlin or Groovy, says
  // why.
  private List<Location> showEmptyAnswerNotes(final String uri, final ExplainedDefinition answer) {
    eventLoop.checkOnLoop();
    if (!jdkSourcesNoteShown && answer.jdkSourcesNote().isPresent()) {
      jdkSourcesNoteShown = true;
      LOG.info(() -> "[definition] %s jdk sources missing, told the user".formatted(uri));
      client.showMessage(
          new MessageParams(MessageType.Warning, answer.jdkSourcesNote().orElseThrow()));
    }

    if (answer.sourceless() != null && sourcelessNotesShown.add(answer.sourceless().dependency())) {
      LOG.info(
          () ->
              "[definition] %s %s has no sources, told the user"
                  .formatted(uri, answer.sourceless().dependency()));
      client.showMessage(
          new MessageParams(
              MessageType.Info, "%s.".formatted(answer.sourcelessNote().orElseThrow())));
    }

    if (answer.otherLanguage() != null
        && otherLanguageNotesShown.add(answer.otherLanguage().typeName())) {
      LOG.info(
          () ->
              "[definition] %s %s not read, told the user"
                  .formatted(uri, answer.otherLanguage().sourceFileName()));
      client.showMessage(
          new MessageParams(
              MessageType.Info, "%s.".formatted(answer.otherLanguageNote().orElseThrow())));
    }

    return answer.locations();
  }

  CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>>
      declarationFuture(final String uri, final Position pos) {
    return locationFuture("declaration", uri, pos, NavigationFeatures::declaration);
  }

  CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>>
      typeDefinitionFuture(final String uri, final Position pos) {
    return locationFuture("typeDefinition", uri, pos, NavigationFeatures::typeDefinition);
  }

  private static void logPositionRequest(
      final String operation, final String uri, final Position pos) {
    LOG.info(
        () ->
            "[%s] %s line=%d character=%d"
                .formatted(operation, uri, pos.getLine(), pos.getCharacter()));
  }

  // The locations for the open document's position, found by the document's module worker.
  private CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>>
      locationFuture(
          final String operation,
          final String uri,
          final Position pos,
          final BiFunction<NavigationFeatures, SourceFeatureRequest, List<Location>> find) {
    logPositionRequest(operation, uri, pos);
    return router
        .positionFeature(
            operation,
            uri,
            pos,
            List.<Location>of(),
            CompilationWorker.NOT_CANCELLED,
            (session, request) -> find.apply(session.navigation(), request))
        .thenApply(FeatureAnswers::definitionResult);
  }

  CompletableFuture<List<TypeHierarchyItem>> prepareTypeHierarchyFuture(
      final String uri, final Position pos) {
    final var indexSnapshot = reactorIndex.current();
    final var t = Stopwatch.start();
    return router
        .positionFeature(
            "typeHierarchy:prepare",
            uri,
            pos,
            List.<TypeHierarchyItem>of(),
            CompilationWorker.NOT_CANCELLED,
            (session, request) -> session.hierarchy().prepareTypeHierarchy(request, indexSnapshot))
        .thenApply(FeatureAnswers.logged(LOG, "typeHierarchy:prepare", uri, t, "items"));
  }

  CompletableFuture<List<TypeHierarchyItem>> typeHierarchySupertypesFuture(
      final TypeHierarchyItem item) {
    return typeHierarchyLevel(
        "typeHierarchy:supertypes", item, HierarchyFeatures::typeHierarchySupertypes);
  }

  CompletableFuture<List<TypeHierarchyItem>> typeHierarchySubtypesFuture(
      final TypeHierarchyItem item) {
    return typeHierarchyLevel(
        "typeHierarchy:subtypes", item, HierarchyFeatures::typeHierarchySubtypes);
  }

  // One level of a type's hierarchy, answered by the worker of the module that holds it.
  private CompletableFuture<List<TypeHierarchyItem>> typeHierarchyLevel(
      final String operation, final TypeHierarchyItem item, final TypeHierarchyStep step) {
    final var data = TypeHierarchyItemDataCodec.decode(item.getData());
    if (data == null) {
      return CompletableFuture.completedFuture(List.of());
    }

    final var indexSnapshot = reactorIndex.current();
    final List<Path> sourceDirs = state.typeSourceDirs();
    final var t = Stopwatch.start();
    return router
        .routeFeature(
            operation,
            data.routingUri(),
            List.of(),
            worker ->
                worker.<List<TypeHierarchyItem>>submit(
                    session -> step.apply(session.hierarchy(), item, indexSnapshot, sourceDirs)))
        .thenApply(FeatureAnswers.logged(LOG, operation, data.binaryName(), t, "items"));
  }

  @FunctionalInterface
  private interface TypeHierarchyStep {
    List<TypeHierarchyItem> apply(
        HierarchyFeatures hierarchy,
        TypeHierarchyItem item,
        WorkspaceTypeIndex index,
        List<Path> sourceDirs);
  }

  CompletableFuture<TypeHierarchyExplorerResult> typeHierarchyExplorerFuture(
      final String uri, final Position pos) {
    final var t = Stopwatch.start();
    return prepareTypeHierarchyFuture(uri, pos)
        .thenCompose(
            items -> {
              if (items.isEmpty()) {
                return CompletableFuture.completedFuture(TypeHierarchyExplorerResult.empty());
              }

              final var self = items.get(0);
              final var data = TypeHierarchyItemDataCodec.decode(self.getData());
              final var indexSnapshot = reactorIndex.current();
              final List<Path> sourceDirs = state.typeSourceDirs();
              return router.routeFeature(
                  "typeHierarchy:explore",
                  data.routingUri(),
                  TypeHierarchyExplorerResult.empty(),
                  worker ->
                      worker.submit(
                          session ->
                              session
                                  .hierarchy()
                                  .typeHierarchyExplore(
                                      self, indexSnapshot, sourceDirs, TYPE_HIERARCHY_NODE_CAP)));
            })
        .thenApply(
            result -> {
              LOG.info(
                  () ->
                      "[typeHierarchy:explore] %s %dms supertypes=%d subtypes=%d%s"
                          .formatted(
                              uri,
                              t.elapsedMs(),
                              result.supertypes().size(),
                              result.subtypes().size(),
                              result.truncated() ? " truncated" : ""));
              return result;
            });
  }

  CompletableFuture<CompletionOutcome> completionFuture(
      final String uri,
      final Position pos,
      final CompletionContext context,
      final CancelChecker cancelChecker) {
    final var route = router.routeCompiler(uri);
    // Narrowed on the loop to the trees the file sees: a value, as the snapshot is.
    final var indexSnapshot = reactorIndex.current().seenFrom(route.seenTrees());
    final LearnedStaticImports staticImports = router.learnedStaticImports(route);
    return router.openDocFeature(
        "completion",
        uri,
        CompletionOutcome.of(List.of()),
        (worker, doc) ->
            // A module-info's names scan the module path, so on the worker: the route is a value.
            worker.submit(
                session ->
                    session.complete(
                        uri,
                        doc.content(),
                        doc.version(),
                        pos,
                        context,
                        indexSnapshot,
                        completionModuleNames(route, uri),
                        staticImports),
                cancelChecker));
  }

  CompletableFuture<List<Either<Command, CodeAction>>> codeActionFuture(
      final String uri,
      final Range range,
      final CodeActionContext context,
      final boolean resolveSupported) {
    final OpenDocument openFile = docs.get(uri);
    if (openFile == null) {
      return CompletableFuture.completedFuture(List.of());
    }

    final CompilerRoute route = router.routeCompiler(uri);
    if (!(route instanceof final CompilerRoute.Module module)) {
      return CompletableFuture.completedFuture(List.of());
    }

    final Path tree = module.config().latheClassesDir();
    final Set<Path> seenTrees = route.seenTrees();

    final List<CodeActionRequest> requests =
        context.getDiagnostics().stream()
            .map(diag -> toCodeActionRequest(uri, diag))
            .filter(Objects::nonNull)
            .toList();

    final Set<String> neededTypeNames =
        requests.stream()
            .filter(r -> r.payload().kind().offersTypeImport())
            .map(r -> r.payload().name())
            .collect(Collectors.toUnmodifiableSet());
    final LearnedStaticImports staticImports = router.learnedStaticImports(route);
    return router.routeFeature(
        "codeAction",
        uri,
        List.of(),
        moduleWorker ->
            moduleWorker
                .submit(session -> session.cachedTypeEntries(neededTypeNames))
                .thenCompose(entries -> reactorIndex.withOpenEntries(tree, entries))
                .thenApply(index -> index.seenFrom(seenTrees))
                .thenCompose(
                    enriched ->
                        moduleWorker.submit(
                            session ->
                                session
                                    .files()
                                    .codeAction(
                                        uri,
                                        openFile.content(),
                                        openFile.version(),
                                        range,
                                        requests,
                                        enriched,
                                        staticImports)))
                .thenApply(
                    actions ->
                        resolveSupported
                            ? CompileCheckedActions.defer(uri, openFile.version(), actions)
                            : actions));
  }

  // The check may compile twice (the rewritten text, then the original to compare errors); the
  // second starts from the first one's result, which the worker delivers on the loop.
  CompletableFuture<CodeAction> resolveCodeActionFuture(final CodeAction action) {
    return CompileCheckedActions.resolve(action, docs::get, this::diagnosticsTransientFuture);
  }

  CompletableFuture<MissingImportsResult> missingImportsFuture(final String uri) {
    final OpenDocument openFile = docs.get(uri);
    final CompilerRoute route = router.routeCompiler(uri);
    if (openFile == null || route instanceof CompilerRoute.External) {
      return CompletableFuture.completedFuture(MissingImportsResult.empty());
    }

    final var indexSnapshot = reactorIndex.current().seenFrom(route.seenTrees());
    final LearnedStaticImports staticImports = router.learnedStaticImports(route);
    return router.routeFeature(
        "missingImports",
        uri,
        MissingImportsResult.empty(),
        moduleWorker ->
            moduleWorker.submit(
                session ->
                    session
                        .files()
                        .missingImports(
                            uri,
                            openFile.content(),
                            openFile.version(),
                            indexSnapshot,
                            staticImports)));
  }

  private static CodeActionRequest toCodeActionRequest(final String uri, final Diagnostic diag) {
    final DiagnosticPayload payload = DiagnosticPayloadCodec.extractPayload(diag.getData());
    return payload != null ? new CodeActionRequest(uri, diag, payload) : null;
  }

  CompletableFuture<SemanticTokens> semanticTokensFuture(
      final String uri, final CancelChecker cancelChecker) {
    return router.openDocFeature(
        "semanticTokens",
        uri,
        null,
        (worker, doc) ->
            worker
                .submit(
                    session -> session.files().semanticTokens(uri, doc.content(), doc.version()),
                    cancelChecker)
                .thenApply(DocumentFeatures::encodeTokensOrNull));
  }

  // An open file is outlined from its buffer; one the agent asks about that no module compiles is
  // never opened, so it is read from the disk, on the worker.
  CompletableFuture<List<DocumentSymbol>> documentSymbolFuture(final String uri) {
    final OpenDocument doc = docs.get(uri);
    return router.parseFeature(
        "documentSymbol",
        uri,
        List.of(),
        worker ->
            worker.submit(session -> session.files().documentSymbol(uri, contentOf(doc, uri))));
  }

  // The whole declaration whose name stands at pos, as the outline spans it: a type, method,
  // constructor or field from its first annotation or modifier through its end. A name the outline
  // does not list, such as a local variable's, has none.
  CompletableFuture<Optional<Range>> declarationRangeFuture(final String uri, final Position pos) {
    return documentSymbolFuture(uri).thenApply(symbols -> declarationRange(symbols, pos));
  }

  private static Optional<Range> declarationRange(
      final List<DocumentSymbol> symbols, final Position pos) {
    return symbols.stream()
        .flatMap(DocumentFeatures::withNested)
        .filter(symbol -> symbol.getSelectionRange().getStart().equals(pos))
        .findFirst()
        .map(DocumentSymbol::getRange);
  }

  private static Stream<DocumentSymbol> withNested(final DocumentSymbol symbol) {
    final List<DocumentSymbol> children =
        symbol.getChildren() == null ? List.of() : symbol.getChildren();
    return Stream.concat(
        Stream.of(symbol), children.stream().flatMap(DocumentFeatures::withNested));
  }

  private static String contentOf(final OpenDocument doc, final String uri) {
    return doc != null
        ? doc.content()
        : IOUtil.unchecked(() -> Files.readString(LatheUri.toPath(uri), StandardCharsets.UTF_8));
  }

  CompletableFuture<List<FoldingRange>> foldingRangeFuture(final String uri) {
    final OpenDocument doc = docs.get(uri);
    if (doc == null) {
      LOG.warning(() -> "[foldingRange] %s no folds document not open".formatted(uri));
      return CompletableFuture.completedFuture(List.of());
    }

    return router.parseFeature(
        "foldingRange",
        uri,
        List.of(),
        worker -> worker.submit(session -> session.files().foldingRange(uri, doc.content())));
  }

  List<SymbolInformation> workspaceSymbol(final String query, final boolean reactorOnly) {
    final var t = Stopwatch.start();
    final List<SymbolInformation> results = reactorIndex.symbols(query, reactorOnly);
    LOG.info(
        () -> "[symbol] query=%s %dms hits=%d".formatted(query, t.elapsedMs(), results.size()));
    return results;
  }

  // The types the same search finds in dependencies without sources: MCP lists them by their
  // dependency; an editor's symbol needs a file to open, so workspaceSymbol leaves them out.
  List<SourcelessSymbol> sourcelessSymbols(final String query, final boolean reactorOnly) {
    return reactorIndex.sourcelessSymbols(query, reactorOnly);
  }

  private static List<String> completionModuleNames(final CompilerRoute route, final String uri) {
    if (!LatheLayout.MODULE_INFO_JAVA.equals(LatheUri.toPath(uri).getFileName().toString())) {
      return List.of();
    }

    if (route instanceof final CompilerRoute.Module module) {
      return ModuleNameDiscovery.observableModuleNames(module.config());
    }

    return List.of();
  }

  private static SemanticTokens encodeTokensOrNull(final List<SemanticToken> tokens) {
    if (tokens == null) {
      return null;
    }

    final int[] encoded = TokenScanner.encode(tokens);
    return new SemanticTokens(IntStream.of(encoded).boxed().toList());
  }
}
