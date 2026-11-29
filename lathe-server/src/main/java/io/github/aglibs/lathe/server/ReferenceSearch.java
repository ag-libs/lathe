package io.github.aglibs.lathe.server;

import static java.util.logging.Level.SEVERE;

import io.github.aglibs.lathe.analysis.AttributedFileAnalysis;
import io.github.aglibs.lathe.analysis.CallHierarchyItemData;
import io.github.aglibs.lathe.analysis.CallHierarchyItemDataCodec;
import io.github.aglibs.lathe.analysis.ImplementationHit;
import io.github.aglibs.lathe.analysis.MethodImplementationLocator;
import io.github.aglibs.lathe.analysis.ReferenceFeatures;
import io.github.aglibs.lathe.analysis.ReferenceMatch;
import io.github.aglibs.lathe.analysis.ReferenceRole;
import io.github.aglibs.lathe.analysis.ReferenceTarget;
import io.github.aglibs.lathe.analysis.SearchHits;
import io.github.aglibs.lathe.analysis.SourceAnalysisSession;
import io.github.aglibs.lathe.analysis.SourceFeatureRequest;
import io.github.aglibs.lathe.analysis.TransientAnalysis;
import io.github.aglibs.lathe.analysis.TransientSource;
import io.github.aglibs.lathe.analysis.TypeSourceLocator;
import io.github.aglibs.lathe.analysis.WorkspaceTypeIndex;
import io.github.aglibs.lathe.core.CollectionUtil;
import io.github.aglibs.lathe.core.ExceptionUtil;
import io.github.aglibs.lathe.core.LatheUri;
import io.github.aglibs.lathe.core.Stopwatch;
import io.github.aglibs.lathe.core.typeindex.TypeIndexEntry;
import io.github.aglibs.lathe.server.engine.LatheChangeImpact.Family;
import io.github.aglibs.lathe.server.files.ServerFiles;
import io.github.aglibs.lathe.server.module.CompilationWorker;
import io.github.aglibs.lathe.server.module.ModuleSourceConfig;
import io.github.aglibs.validcheck.ValidCheck;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.lang.model.element.ElementKind;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.jsonrpc.CancelChecker;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

// Finds what refers to a symbol across the workspace: references, instantiations, highlights,
// implementations and callers. A search plans on the event loop from the workspace and its indexes,
// reads the candidate files off it, and searches each module's candidates on that module's worker,
// open documents from their editor content.
final class ReferenceSearch {

  private static final Logger LOG = Logger.getLogger(ReferenceSearch.class.getName());

  // Files attributed in one javac task share its class reading, the largest cost of a search; a
  // batch still bounds peak memory, cancellation latency, and analyze()-crash blast radius. 32 cut
  // references to a common name by up to 43% against 8 at the same peak memory, and 64 added
  // little.
  private static final int SEARCH_BATCH_SIZE = 32;

  private final ServerEventLoop eventLoop;
  private final WorkspaceState state;
  private final ReactorTypeIndex reactorIndex;
  private final FeatureRouter router;
  private final DocumentRegistry docs;

  ReferenceSearch(
      final ServerEventLoop eventLoop,
      final WorkspaceState state,
      final ReactorTypeIndex reactorIndex,
      final FeatureRouter router,
      final DocumentRegistry docs) {
    this.eventLoop = eventLoop;
    this.state = state;
    this.reactorIndex = reactorIndex;
    this.router = router;
    this.docs = docs;
  }

  CompletableFuture<List<ReferenceMatch>> referencesFuture(
      final String uri,
      final Position pos,
      final boolean includeDeclaration,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress) {
    return targetedReferencesFuture(uri, pos, includeDeclaration, cancelChecker, progress)
        .thenApply(TargetedReferences::matches);
  }

  // The references with the target the cursor names, null when it names none: what an answer
  // needs about the symbol (whether only its file can use it, the type declaring it) without
  // resolving it a second time.
  CompletableFuture<TargetedReferences> targetedReferencesFuture(
      final String uri,
      final Position pos,
      final boolean includeDeclaration,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress) {
    cancelChecker.checkCanceled();
    final Optional<FeatureRouter.OpenRoute> route = router.openRoute(uri);
    if (route.isEmpty()) {
      return CompletableFuture.completedFuture(TargetedReferences.NONE);
    }

    final OpenDocument openFile = route.get().doc();
    final CompilationWorker cursorWorker = route.get().worker();
    final ModuleSourceConfig cursorConfig = route.get().config();
    final var request = router.featureRequest(openFile, pos);

    final var t = Stopwatch.start();
    final var targetName = new AtomicReference<String>();
    final var resolved = new AtomicReference<ReferenceTarget>();
    return cursorWorker
        .submit(session -> session.references().resolveTarget(request), cancelChecker)
        .thenCompose(
            target -> {
              cancelChecker.checkCanceled();
              if (target == null) {
                return CompletableFuture.completedFuture(List.<ReferenceMatch>of());
              }

              resolved.set(target);

              return referenceSearchTarget(cursorWorker, request, target, cancelChecker)
                  .thenCompose(
                      contract -> {
                        // The contract's uses, kept where they can reach the cursor's method
                        // (FR-038): `LocalDate.toString()` never reaches an override of
                        // `Object.toString`.
                        final ReferenceTarget searchTarget =
                            contract.equals(target)
                                ? target
                                : contract.reachingOnly(target.qualifiedName());
                        targetName.set(searchTarget.simpleName());
                        return searchReferencesForTarget(
                                openFile,
                                cursorWorker,
                                cursorConfig,
                                searchTarget,
                                includeDeclaration,
                                cancelChecker,
                                progress,
                                "Finding references to %s".formatted(searchTarget.simpleName()))
                            .thenCompose(
                                matches ->
                                    withGeneratedAccessors(
                                        matches,
                                        openFile,
                                        cursorWorker,
                                        cursorConfig,
                                        request,
                                        cancelChecker,
                                        progress));
                      });
            })
        .thenApply(
            matches -> {
              cancelChecker.checkCanceled();
              final var name = targetName.get();
              if (name != null) {
                LOG.info(
                    () ->
                        "[references] %s %dms target=%s hits=%d"
                            .formatted(uri, t.elapsedMs(), name, matches.size()));
              }
              return new TargetedReferences(matches, resolved.get());
            })
        .exceptionally(
            ex -> {
              if (ExceptionUtil.completionCause(ex) instanceof CancellationException cancellation) {
                throw cancellation;
              }
              LOG.log(
                  SEVERE,
                  ex,
                  () ->
                      "[references] %s target=%s %dms failed"
                          .formatted(uri, targetName.get(), t.elapsedMs()));
              throw ExceptionUtil.asCompletion(ex);
            });
  }

  CompletableFuture<List<Location>> instantiationsFuture(
      final String uri,
      final Position pos,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress) {
    cancelChecker.checkCanceled();
    final Optional<FeatureRouter.OpenRoute> route = router.openRoute(uri);
    if (route.isEmpty()) {
      return CompletableFuture.completedFuture(List.of());
    }

    final OpenDocument openFile = route.get().doc();
    final CompilationWorker cursorWorker = route.get().worker();
    final ModuleSourceConfig cursorConfig = route.get().config();
    final var request = router.featureRequest(openFile, pos);
    final var t = Stopwatch.start();

    return cursorWorker
        .submit(session -> session.references().instantiationTargets(request), cancelChecker)
        .thenCompose(
            targets -> {
              cancelChecker.checkCanceled();
              if (targets.isEmpty()) {
                return CompletableFuture.completedFuture(List.<Location>of());
              }

              // One reference search per constructor overload, unioned -- each match sits at the
              // `new XXX` identifier, so these are exactly the instantiation sites. All overloads
              // share the one progress task the caller finishes, so a multi-ctor type shows one
              // bar.
              final List<CompletableFuture<List<ReferenceMatch>>> searches =
                  targets.stream()
                      .map(
                          target ->
                              searchReferencesForTarget(
                                  openFile,
                                  cursorWorker,
                                  cursorConfig,
                                  target,
                                  false,
                                  cancelChecker,
                                  progress,
                                  "Finding instantiation sites"))
                      .toList();
              return joinCandidateResults(searches, cancelChecker)
                  .thenApply(ReferenceSearch::toLocations);
            })
        .thenApply(
            locations -> {
              cancelChecker.checkCanceled();
              LOG.info(
                  () ->
                      "[instantiations] %s %dms hits=%d"
                          .formatted(uri, t.elapsedMs(), locations.size()));
              return locations;
            });
  }

  CompletableFuture<ReferenceTarget> referenceSearchTarget(
      final CompilationWorker cursorWorker,
      final SourceFeatureRequest request,
      final ReferenceTarget target,
      final CancelChecker cancelChecker) {
    if (target.kind() != ElementKind.METHOD) {
      return CompletableFuture.completedFuture(target);
    }

    return cursorWorker
        .submit(session -> session.references().resolveContractTarget(request), cancelChecker)
        .thenApply(contract -> contract != null ? contract : target);
  }

  // A field Lombok generated accessors from is used through them too: their calls join its own
  // matches, and their searches' work joins its progress.
  private CompletableFuture<List<ReferenceMatch>> withGeneratedAccessors(
      final List<ReferenceMatch> fieldMatches,
      final OpenDocument openFile,
      final CompilationWorker cursorWorker,
      final ModuleSourceConfig cursorConfig,
      final SourceFeatureRequest request,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress) {
    return cursorWorker
        .submit(session -> session.references().generatedAccessorTargets(request))
        .thenCompose(
            accessors -> {
              CompletableFuture<List<ReferenceMatch>> all =
                  CompletableFuture.completedFuture(fieldMatches);
              for (final ReferenceTarget accessor : accessors) {
                all =
                    all.thenCompose(
                        matches ->
                            searchReferencesForTarget(
                                    openFile,
                                    cursorWorker,
                                    cursorConfig,
                                    accessor,
                                    false,
                                    cancelChecker,
                                    progress,
                                    accessor.simpleName())
                                .thenApply(
                                    more ->
                                        Stream.concat(
                                                matches.stream(),
                                                more.stream()
                                                    .map(call -> asFieldAccess(call, accessor)))
                                            .distinct()
                                            .toList()));
              }

              return all;
            });
  }

  CompletableFuture<List<ReferenceMatch>> searchReferencesForTarget(
      final OpenDocument openFile,
      final CompilationWorker cursorWorker,
      final ModuleSourceConfig cursorConfig,
      final ReferenceTarget target,
      final boolean includeDeclaration,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress,
      final String progressTitle) {
    if (target.scope() == ReferenceTarget.SearchScope.DECLARING_FILE) {
      progress.begin(progressTitle, 1);
      return searchOpenDocument(
              cursorWorker, openFile, target, includeDeclaration, Set.of(), cancelChecker, progress)
          .thenApply(SearchHits::hits);
    }

    final var planningTimer = Stopwatch.start();
    return readSearchInputs(planSearch(cursorConfig, target))
        .thenCompose(
            searchInputs ->
                withDeferredCandidates(
                    searchInputs,
                    target,
                    cancelChecker,
                    progress,
                    inputs ->
                        runSearch(
                            inputs,
                            openFile.uri(),
                            planningTimer,
                            target,
                            includeDeclaration,
                            cancelChecker,
                            progress,
                            progressTitle)));
  }

  // Runs a planned search, then, when a searched file exposes the target's family to files that
  // never name it (a static method's search only), the files the plan deferred.
  private <T> CompletableFuture<List<T>> withDeferredCandidates(
      final List<ModuleSearchInputs> searchInputs,
      final ReferenceTarget target,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress,
      final Function<List<ModuleSearchInputs>, CompletableFuture<SearchHits<T>>> search) {
    return search
        .apply(searchInputs)
        .thenCompose(
            first -> {
              cancelChecker.checkCanceled();
              if (first.exposures().isEmpty()) {
                return CompletableFuture.completedFuture(first.hits());
              }

              return readSearchInputs(deferredPlans(searchInputs))
                  .thenCompose(
                      deferredInputs -> {
                        final int deferred =
                            deferredInputs.stream()
                                .mapToInt(inputs -> inputs.inputs().size())
                                .sum();
                        LOG.fine(
                            () ->
                                "[references:deferred] %s exposed by %s searching deferred=%d"
                                    .formatted(target.simpleName(), first.exposures(), deferred));
                        progress.extend(deferred);
                        return search.apply(deferredInputs);
                      })
                  .thenApply(
                      second ->
                          Stream.concat(first.hits().stream(), second.hits().stream()).toList());
            });
  }

  // The second phase: each module's deferred files, with no exposure check, as nothing is
  // deferred past them.
  private static List<ModuleSearchPlan> deferredPlans(final List<ModuleSearchInputs> searched) {
    return searched.stream()
        .map(
            module ->
                new ModuleSearchPlan(
                    module.worker(), List.of(), module.deferredUris(), List.of(), Set.of()))
        .toList();
  }

  private List<ModuleSearchPlan> planSearch(
      final ModuleSourceConfig cursorConfig, final ReferenceTarget target) {
    final Path packageRel =
        target.scope() == ReferenceTarget.SearchScope.DECLARING_PACKAGE
            ? ReferenceCandidatePlanner.packageRelForQualifiedName(target.qualifiedName())
            : null;
    return planSearchScope(target, declaringConfigFor(target, cursorConfig)).stream()
        .map(config -> planModuleSearch(config, target, packageRel))
        .toList();
  }

  // Planning reads session state, so the caller plans on the event loop; reading the candidate
  // files does not, so it runs off it, where a search over thousands of files cannot stall the
  // loop. The search then routes open documents, which is loop state again, so it rejoins the loop.
  private CompletableFuture<List<ModuleSearchInputs>> readSearchInputs(
      final List<ModuleSearchPlan> plans) {
    final List<ModuleSearchPlan> checked = checkingExposureOnlyWhenDeferred(searchedOnce(plans));
    return eventLoop.rejoin(
        CompletableFuture.supplyAsync(
            () -> checked.stream().map(ReferenceSearch::readCandidates).toList()));
  }

  // A folder two trees compile (a Gradle test suite adding another source set's folder) puts its
  // files in both trees' plans: each is searched once, by the first planned tree holding it (the
  // scope lists the declaring tree first), or every use there is reported twice and a rename edits
  // it twice. A file to search at once wins over the same file deferred.
  private static List<ModuleSearchPlan> searchedOnce(final List<ModuleSearchPlan> plans) {
    final Set<String> taken = new HashSet<>();
    for (final ModuleSearchPlan plan : plans) {
      for (final OpenDocument doc : plan.openDocuments()) {
        taken.add(doc.uri());
      }
    }

    final List<List<String>> candidates = new ArrayList<>();
    for (final ModuleSearchPlan plan : plans) {
      final List<String> kept = new ArrayList<>();
      for (final String uri : plan.candidateUris()) {
        if (taken.add(uri)) {
          kept.add(uri);
        }
      }

      candidates.add(kept);
    }

    final List<ModuleSearchPlan> once = new ArrayList<>();
    for (int i = 0; i < plans.size(); i++) {
      final ModuleSearchPlan plan = plans.get(i);
      final List<String> deferred = new ArrayList<>();
      for (final String uri : plan.deferredUris()) {
        if (taken.add(uri)) {
          deferred.add(uri);
        }
      }

      once.add(
          new ModuleSearchPlan(
              plan.worker(),
              plan.openDocuments(),
              candidates.get(i),
              deferred,
              plan.exposureFamily()));
    }

    return List.copyOf(once);
  }

  // With nothing deferred in any module, an exposure would change nothing: skip the check.
  private static List<ModuleSearchPlan> checkingExposureOnlyWhenDeferred(
      final List<ModuleSearchPlan> plans) {
    if (plans.stream().anyMatch(plan -> !plan.deferredUris().isEmpty())) {
      return plans;
    }

    return plans.stream()
        .map(
            plan ->
                new ModuleSearchPlan(
                    plan.worker(), plan.openDocuments(), plan.candidateUris(), List.of(), Set.of()))
        .toList();
  }

  private static ModuleSearchInputs readCandidates(final ModuleSearchPlan plan) {
    return new ModuleSearchInputs(
        plan.worker(),
        new WorkspaceSearchInputs(
            plan.openDocuments(),
            plan.candidateUris().stream().flatMap(uri -> readDiskCandidate(uri).stream()).toList()),
        plan.deferredUris(),
        plan.exposureFamily());
  }

  private CompletableFuture<SearchHits<ReferenceMatch>> runSearch(
      final List<ModuleSearchInputs> searchInputs,
      final String uri,
      final Stopwatch planningTimer,
      final ReferenceTarget target,
      final boolean includeDeclaration,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress,
      final String progressTitle) {
    final int openCount =
        searchInputs.stream()
            .map(ModuleSearchInputs::inputs)
            .mapToInt(inputs -> inputs.openDocuments().size())
            .sum();
    final int diskCount =
        searchInputs.stream()
            .map(ModuleSearchInputs::inputs)
            .mapToInt(inputs -> inputs.diskCandidates().size())
            .sum();
    final int maxModuleCandidates =
        searchInputs.stream()
            .map(ModuleSearchInputs::inputs)
            .mapToInt(WorkspaceSearchInputs::size)
            .max()
            .orElse(0);
    LOG.fine(
        () ->
            "[references:plan] %s planned modules=%d open=%d disk=%d maxModule=%d ready %dms"
                .formatted(
                    uri,
                    searchInputs.size(),
                    openCount,
                    diskCount,
                    maxModuleCandidates,
                    planningTimer.elapsedMs()));
    progress.begin(
        progressTitle,
        searchInputs.stream()
            .map(ModuleSearchInputs::inputs)
            .mapToInt(WorkspaceSearchInputs::size)
            .sum());

    final List<CompletableFuture<SearchHits<ReferenceMatch>>> searches =
        searchInputs.stream()
            .flatMap(
                inputs ->
                    searchFutures(inputs, target, includeDeclaration, cancelChecker, progress))
            .toList();
    return joinSearchHits(searches, cancelChecker);
  }

  private Stream<CompletableFuture<SearchHits<ReferenceMatch>>> searchFutures(
      final ModuleSearchInputs searchInputs,
      final ReferenceTarget target,
      final boolean includeDeclaration,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress) {
    cancelChecker.checkCanceled();
    final CompilationWorker worker = searchInputs.worker();
    final WorkspaceSearchInputs inputs = searchInputs.inputs();
    final Set<String> family = searchInputs.exposureFamily();
    final Stream<CompletableFuture<SearchHits<ReferenceMatch>>> openSearches =
        inputs.openDocuments().stream()
            .map(
                doc ->
                    searchOpenDocument(
                        worker, doc, target, includeDeclaration, family, cancelChecker, progress));
    final Stream<CompletableFuture<SearchHits<ReferenceMatch>>> diskSearches =
        CollectionUtil.partition(inputs.diskCandidates(), SEARCH_BATCH_SIZE).stream()
            .map(
                chunk ->
                    searchDiskChunk(
                        worker,
                        chunk,
                        target,
                        includeDeclaration,
                        family,
                        cancelChecker,
                        progress));
    return Stream.concat(openSearches, diskSearches);
  }

  private CompletableFuture<SearchHits<ReferenceMatch>> searchOpenDocument(
      final CompilationWorker worker,
      final OpenDocument doc,
      final ReferenceTarget target,
      final boolean includeDeclaration,
      final Set<String> exposureFamily,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress) {
    cancelChecker.checkCanceled();
    router.touchAnalysisCache(doc.uri());
    return worker
        .submit(
            session -> {
              final AttributedFileAnalysis analysis =
                  session.analysis(doc.uri(), doc.content(), doc.version(), cancelChecker);
              cancelChecker.checkCanceled();
              return session
                  .references()
                  .references(analysis, doc.uri(), target, includeDeclaration, exposureFamily);
            },
            cancelChecker)
        .whenComplete(advancing(progress, false));
  }

  private CompletableFuture<SearchHits<ReferenceMatch>> searchDiskChunk(
      final CompilationWorker worker,
      final List<DiskCandidate> chunk,
      final ReferenceTarget target,
      final boolean includeDeclaration,
      final Set<String> exposureFamily,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress) {
    cancelChecker.checkCanceled();
    final List<TransientSource> sources = transientSources(chunk);
    return worker.submit(
        session ->
            searchBatch(
                session,
                sources,
                target,
                includeDeclaration,
                exposureFamily,
                hits -> progress.advance(true, hits),
                cancelChecker),
        cancelChecker);
  }

  // A references search over files attributed together, as searchFiles runs one.
  static SearchHits<ReferenceMatch> searchBatch(
      final SourceAnalysisSession session,
      final List<TransientSource> sources,
      final ReferenceTarget target,
      final boolean includeDeclaration,
      final Set<String> exposureFamily,
      final IntConsumer hitsPerFile,
      final CancelChecker cancelChecker) {
    return searchFiles(
        session,
        sources,
        (searching, analysis) ->
            searching
                .references()
                .references(
                    analysis.analysis(),
                    analysis.uri(),
                    target,
                    includeDeclaration,
                    exposureFamily),
        hitsPerFile,
        cancelChecker);
  }

  // Attributes the files together in one javac task, sharing its class reading, then searches
  // each, reporting each file's hit count; on the module's worker.
  private static <T> SearchHits<T> searchFiles(
      final SourceAnalysisSession session,
      final List<TransientSource> sources,
      final BiFunction<SourceAnalysisSession, TransientAnalysis, SearchHits<T>> search,
      final IntConsumer hitsPerFile,
      final CancelChecker cancelChecker) {
    final List<TransientAnalysis> analyses = session.transientAnalyses(sources, cancelChecker);
    cancelChecker.checkCanceled();
    final var results = new ArrayList<SearchHits<T>>();
    for (final TransientAnalysis analysis : analyses) {
      cancelChecker.checkCanceled();
      final SearchHits<T> found = search.apply(session, analysis);
      results.add(found);
      hitsPerFile.accept(found.hits().size());
    }

    return SearchHits.merge(results);
  }

  List<ModuleSourceConfig> planSearchScope(
      final ReferenceTarget target, final ModuleSourceConfig cursorConfig) {
    eventLoop.checkOnLoop();
    final List<ModuleSourceConfig> candidates =
        switch (target.scope()) {
          case DECLARING_FILE -> List.of();
          case DECLARING_PACKAGE ->
              cursorConfig != null
                  ? state.moduleGraph().referenceSearchScope(cursorConfig)
                  : List.of();
          case REACTOR_MODULES ->
              cursorConfig != null
                  ? state.moduleGraph().referenceSearchScope(cursorConfig)
                  : state.registry().allConfigs();
        };
    return candidates.stream()
        .filter(
            config -> reactorIndex.sameDeclaration(target.qualifiedName(), cursorConfig, config))
        .toList();
  }

  ModuleSourceConfig declaringConfigFor(
      final ReferenceTarget target, final ModuleSourceConfig fallback) {
    return reactorIndex.declaringConfig(target.qualifiedName(), fallback).orElse(fallback);
  }

  // The candidates' answers in one list; a cancelled search stops as each one arrives.
  private static <T> CompletableFuture<List<T>> joinCandidateResults(
      final List<CompletableFuture<List<T>>> futures, final CancelChecker cancelChecker) {
    return FeatureAnswers.concatAll(
        futures.stream()
            .map(
                future ->
                    future.thenApply(
                        results -> {
                          cancelChecker.checkCanceled();
                          return results;
                        })));
  }

  private static <T> CompletableFuture<SearchHits<T>> joinSearchHits(
      final List<CompletableFuture<SearchHits<T>>> futures, final CancelChecker cancelChecker) {
    return joinCandidateResults(
            futures.stream().map(future -> future.thenApply(List::of)).toList(), cancelChecker)
        .thenApply(SearchHits::merge);
  }

  // A generated getter's call reads the field, a setter's writes it; a wither's returns a copy and
  // does neither.
  private static ReferenceMatch asFieldAccess(
      final ReferenceMatch call, final ReferenceTarget accessor) {
    if (isWither(accessor.simpleName())) {
      return call;
    }

    final ReferenceRole role =
        accessor.erasedDescriptor().startsWith("()") ? ReferenceRole.READ : ReferenceRole.WRITE;
    return new ReferenceMatch(call.uri(), call.range(), role, call.alsoOverrides());
  }

  private static boolean isWither(final String name) {
    return name.length() > 4 && name.startsWith("with") && Character.isUpperCase(name.charAt(4));
  }

  static List<Location> toLocations(final List<ReferenceMatch> matches) {
    return matches.stream().map(ReferenceMatch::toLocation).toList();
  }

  // Document highlight is references narrowed to the current buffer: resolve the symbol under the
  // cursor, then reuse the single-file reference search. No workspace/candidate index is touched,
  // so it stays cheap even for fields and methods.
  CompletableFuture<List<DocumentHighlight>> documentHighlightFuture(
      final String uri, final Position pos, final CancelChecker cancelChecker) {
    return router.openDocFeature(
        "documentHighlight",
        uri,
        List.of(),
        (worker, doc) -> {
          final var request = router.featureRequest(doc, pos);
          final var t = Stopwatch.start();
          return worker
              .submit(session -> session.references().resolveTarget(request), cancelChecker)
              .thenCompose(
                  target -> documentHighlightsForTarget(worker, doc, target, cancelChecker))
              .thenApply(FeatureAnswers.logged(LOG, "documentHighlight", uri, t, "hits"));
        });
  }

  private CompletableFuture<List<DocumentHighlight>> documentHighlightsForTarget(
      final CompilationWorker worker,
      final OpenDocument doc,
      final ReferenceTarget target,
      final CancelChecker cancelChecker) {
    if (target == null) {
      return CompletableFuture.completedFuture(List.of());
    }

    return worker
        .submit(
            session ->
                session
                    .references()
                    .references(
                        session.analysis(doc.uri(), doc.content(), doc.version(), cancelChecker),
                        doc.uri(),
                        target,
                        true,
                        Set.of()),
            cancelChecker)
        .thenApply(found -> toHighlights(found.hits()));
  }

  private static List<DocumentHighlight> toHighlights(final List<ReferenceMatch> matches) {
    return matches.stream().map(ReferenceMatch::toHighlight).toList();
  }

  static boolean isInPackageScope(
      final Path path, final List<Path> sourceRoots, final Path packageRel) {
    if (packageRel == null) {
      return sourceRoots.stream().anyMatch(path::startsWith);
    }

    return sourceRoots.stream().anyMatch(root -> path.startsWith(root.resolve(packageRel)));
  }

  // Counts a file's matches into the search's progress once its search succeeds.
  private static <T> BiConsumer<SearchHits<T>, Throwable> advancing(
      final ProgressReporter.Task progress, final boolean transientFile) {
    return (found, failure) -> {
      if (failure == null) {
        progress.advance(transientFile, found.hits().size());
      }
    };
  }

  private static Optional<DiskCandidate> readDiskCandidate(final String uri) {
    return ServerFiles.readIfPresent(LatheUri.toPath(uri))
        .map(content -> new DiskCandidate(uri, content));
  }

  private record DiskCandidate(String uri, String content) {

    DiskCandidate {
      ValidCheck.check().notNull(uri, "uri").notNull(content, "content").validate();
    }
  }

  private record WorkspaceSearchInputs(
      List<OpenDocument> openDocuments, List<DiskCandidate> diskCandidates) {

    WorkspaceSearchInputs {
      openDocuments = List.copyOf(openDocuments);
      diskCandidates = List.copyOf(diskCandidates);
    }

    private int size() {
      return openDocuments.size() + diskCandidates.size();
    }
  }

  // deferredUris and exposureFamily as in ModuleSearchPlan, carried to the second phase.
  private record ModuleSearchInputs(
      CompilationWorker worker,
      WorkspaceSearchInputs inputs,
      List<String> deferredUris,
      Set<String> exposureFamily) {

    ModuleSearchInputs {
      ValidCheck.check().notNull(worker, "worker").notNull(inputs, "inputs").validate();
      deferredUris = List.copyOf(deferredUris);
      exposureFamily = Set.copyOf(exposureFamily);
    }
  }

  // A module's search as planned from session state: its open documents, and the files on disk
  // that may reference the target, not read yet; deferredUris are searched only when a searched
  // file exposes exposureFamily (see ReferenceCandidatePlanner.CandidatePlan).
  private record ModuleSearchPlan(
      CompilationWorker worker,
      List<OpenDocument> openDocuments,
      List<String> candidateUris,
      List<String> deferredUris,
      Set<String> exposureFamily) {

    ModuleSearchPlan {
      ValidCheck.check().notNull(worker, "worker").validate();
      openDocuments = List.copyOf(openDocuments);
      candidateUris = List.copyOf(candidateUris);
      deferredUris = List.copyOf(deferredUris);
      exposureFamily = Set.copyOf(exposureFamily);
    }
  }

  private ModuleSearchPlan planModuleSearch(
      final ModuleSourceConfig config, final ReferenceTarget target, final Path packageRel) {
    // Include the generated-sources root so a module's annotation-processor output (a record's
    // @Builder) is in scope; it references the record by simple name and never lives under a
    // regular source root.
    final List<Path> searchRoots = config.searchRoots();
    final var planner =
        new ReferenceCandidatePlanner(state.candidateIndex(), reactorIndex.current());
    final ReferenceCandidatePlanner.CandidatePlan plan =
        planner.planCandidates(
            config,
            target,
            reactorIndex
                .entryFor(target.qualifiedName(), config)
                .or(() -> reactorIndex.current().findType(target.qualifiedName()))
                .orElse(null));
    // A package-private static method's callers share its package, but a declaration exposing its
    // family to them may sit in any package of the module: the first phase looks module-wide.
    final Path firstPhasePackage = plan.exposureFamily().isEmpty() ? packageRel : null;
    final List<OpenDocument> openForConfig =
        docs.all().stream()
            .filter(
                doc ->
                    state
                        .registry()
                        .moduleSourceFor(LatheUri.toPath(doc.uri()))
                        .map(c -> c.equals(config))
                        .orElse(false))
            .filter(
                doc -> isInPackageScope(LatheUri.toPath(doc.uri()), searchRoots, firstPhasePackage))
            .toList();
    final Set<String> openUris =
        openForConfig.stream().map(OpenDocument::uri).collect(Collectors.toUnmodifiableSet());
    return new ModuleSearchPlan(
        state.registry().workerFor(config),
        openForConfig,
        plan.primary().stream()
            .filter(uri -> !openUris.contains(uri))
            .filter(uri -> isInPackageScope(LatheUri.toPath(uri), searchRoots, firstPhasePackage))
            .toList(),
        plan.deferred().stream()
            .filter(uri -> !openUris.contains(uri))
            .filter(uri -> isInPackageScope(LatheUri.toPath(uri), searchRoots, packageRel))
            .toList(),
        plan.exposureFamily());
  }

  CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>>
      implementationFuture(final String uri, final Position pos) {
    final var t = Stopwatch.start();
    return familyFuture(uri, pos)
        .thenApply(
            hits -> {
              final List<Location> locations =
                  hits.stream()
                      .filter(hit -> !hit.redeclaration())
                      .map(ImplementationHit::location)
                      .toList();
              LOG.fine(
                  () ->
                      "[implementation] %s %dms hits=%d"
                          .formatted(uri, t.elapsedMs(), locations.size()));
              return FeatureAnswers.definitionResult(locations);
            });
  }

  // The family below the symbol at the position: its implementations, and the abstract methods
  // that redeclare it, which go to implementation leaves out and the change impact lists apart.
  CompletableFuture<List<ImplementationHit>> familyFuture(final String uri, final Position pos) {
    final Optional<FeatureRouter.OpenRoute> route = router.openRoute(uri);
    if (route.isEmpty()) {
      return CompletableFuture.completedFuture(List.of());
    }

    final CompilationWorker cursorWorker = route.get().worker();
    final var request = router.featureRequest(route.get().doc(), pos);
    final var indexSnapshot = reactorIndex.current();
    final var lambdaSnapshot = reactorIndex.lambdaImplementors();
    return cursorWorker
        .submit(session -> session.references().resolveTarget(request))
        .thenCompose(
            target ->
                implementationForTarget(
                    target, request, cursorWorker, indexSnapshot, lambdaSnapshot));
  }

  // What kind of family the symbol at the position has and, for a method, the methods it
  // overrides, as Type#name(parameters), nearest first.
  CompletableFuture<SymbolFamily> symbolFamilyFuture(final String uri, final Position pos) {
    final Optional<FeatureRouter.OpenRoute> route = router.openRoute(uri);
    if (route.isEmpty()) {
      return CompletableFuture.completedFuture(new SymbolFamily(Family.NONE, List.of()));
    }

    final var request = router.featureRequest(route.get().doc(), pos);
    return route.get().worker().submit(session -> symbolFamily(session.references(), request));
  }

  private static SymbolFamily symbolFamily(
      final ReferenceFeatures references, final SourceFeatureRequest request) {
    final Optional<List<String>> overrides = references.overriddenMethods(request);
    if (overrides.isPresent()) {
      return new SymbolFamily(Family.METHOD, overrides.get());
    }

    final ReferenceTarget target = references.resolveTarget(request);
    return new SymbolFamily(
        target != null && target.isType() ? Family.TYPE : Family.NONE, List.of());
  }

  // A search's matches and the target it searched for, null when the cursor names none.
  record TargetedReferences(List<ReferenceMatch> matches, ReferenceTarget target) {

    static final TargetedReferences NONE = new TargetedReferences(List.of(), null);

    TargetedReferences {
      ValidCheck.check().notNull(matches, "matches").validate();
      matches = List.copyOf(matches);
    }
  }

  record SymbolFamily(Family family, List<String> overrides) {

    SymbolFamily {
      ValidCheck.check().notNull(family, "family").notNull(overrides, "overrides").validate();
      overrides = List.copyOf(overrides);
    }
  }

  private CompletableFuture<List<ImplementationHit>> implementationForTarget(
      final ReferenceTarget target,
      final SourceFeatureRequest request,
      final CompilationWorker cursorWorker,
      final WorkspaceTypeIndex indexSnapshot,
      final Map<String, List<String>> lambdaSnapshot) {
    if (target == null) {
      return CompletableFuture.completedFuture(List.of());
    }

    if (!target.isType() && target.kind() != ElementKind.METHOD) {
      return CompletableFuture.completedFuture(List.of());
    }

    final ModuleSourceConfig asking =
        state.registry().moduleSourceFor(LatheUri.toPath(request.uri())).orElse(null);
    final ModuleSourceConfig declaring = declaringConfigFor(target, asking);

    // Only an interface, or its method, can be implemented by lambdas.
    final CompletableFuture<Optional<String>> samInterface =
        target.kind().isInterface() || target.kind() == ElementKind.METHOD
            ? cursorWorker.submit(session -> session.navigation().functionalInterfaceName(request))
            : CompletableFuture.completedFuture(Optional.empty());
    // Reading the workspace to plan the search runs on the event loop: the worker delivers there.
    return samInterface.thenCompose(
        sam ->
            target.isType()
                ? implementationsOfType(
                    target, request, cursorWorker, sam, indexSnapshot, lambdaSnapshot, declaring)
                : implementationsIn(
                    target,
                    sam,
                    indexSnapshot,
                    lambdaSnapshot,
                    entry -> true,
                    uri -> true,
                    declaring));
  }

  // A type's named subtypes come from the type index alone; its local and anonymous subclasses, and
  // for a functional interface its lambdas and method references, need sources attributed: the
  // bytecode lambda index and the open documents, not every file naming the interface. A failure
  // there leaves the named subtypes.
  private CompletableFuture<List<ImplementationHit>> implementationsOfType(
      final ReferenceTarget target,
      final SourceFeatureRequest request,
      final CompilationWorker cursorWorker,
      final Optional<String> samInterface,
      final WorkspaceTypeIndex indexSnapshot,
      final Map<String, List<String>> lambdaSnapshot,
      final ModuleSourceConfig declaring) {
    final Set<String> reactorDuplicateNames = reactorIndex.ambiguousHierarchyNames();
    return FeatureAnswers.concatAll(
        Stream.of(
            cursorWorker
                .submit(
                    session ->
                        session
                            .navigation()
                            .typeImplementations(request, indexSnapshot, reactorDuplicateNames))
                .thenApply(
                    locations ->
                        locations.stream()
                            .map(location -> new ImplementationHit(location, false))
                            .toList()),
            implementationsIn(
                    target,
                    samInterface,
                    indexSnapshot,
                    lambdaSnapshot,
                    entry ->
                        !TypeSourceLocator.isNamedDeclaration(entry)
                            || reactorDuplicateNames.contains(entry.binaryName()),
                    uri -> docs.get(uri) != null,
                    declaring)
                .exceptionally(
                    failure -> {
                      LOG.log(
                          Level.WARNING,
                          failure,
                          () ->
                              "[implementation:type] %s attributed search failed, named subtypes only"
                                  .formatted(request.uri()));
                      return List.of();
                    })));
  }

  // The implementations found by attributing the files that may hold them: the subtypes the filter
  // keeps (local and anonymous ones among them, matched from the tree), and the files with lambdas
  // and method references when the target is a functional interface or its method: those the
  // bytecode lambda index names, and of the files naming the interface those the filter keeps.
  private CompletableFuture<List<ImplementationHit>> implementationsIn(
      final ReferenceTarget target,
      final Optional<String> samInterface,
      final WorkspaceTypeIndex indexSnapshot,
      final Map<String, List<String>> lambdaSnapshot,
      final Predicate<TypeIndexEntry> subtypes,
      final Predicate<String> namingFiles,
      final ModuleSourceConfig declaring) {
    final Map<Path, Set<String>> candidatesByFile =
        Stream.of(
                subtypeImplementationFiles(target, indexSnapshot, subtypes),
                lambdaImplementationFiles(samInterface, namingFiles),
                bytecodeLambdaImplementationFiles(
                    target, samInterface, indexSnapshot, lambdaSnapshot))
            .flatMap(stream -> stream)
            .filter(entry -> seesDeclaration(target, declaring, entry.getKey()))
            .collect(
                Collectors.toUnmodifiableMap(
                    Map.Entry::getKey, Map.Entry::getValue, ReferenceSearch::unionNames));
    return filesQueryFuture(
        candidatesByFile.keySet(),
        (file, analysis) ->
            MethodImplementationLocator.locate(
                analysis, target, candidatesByFile.get(file), LatheUri.fromPath(file)));
  }

  boolean seesDeclaration(
      final ReferenceTarget target, final ModuleSourceConfig declaring, final Path file) {
    eventLoop.checkOnLoop();
    return state
        .registry()
        .moduleSourceFor(file)
        .map(asking -> reactorIndex.sameDeclaration(target.qualifiedName(), declaring, asking))
        .orElse(true);
  }

  // The files of the target's subtypes the filter keeps; an anonymous `Outer$1` maps to Outer's
  // file.
  Stream<Map.Entry<Path, Set<String>>> subtypeImplementationFiles(
      final ReferenceTarget target,
      final WorkspaceTypeIndex indexSnapshot,
      final Predicate<TypeIndexEntry> subtypes) {
    final Stream<Map.Entry<Path, Set<String>>> staticCandidates =
        indexSnapshot.transitiveSubtypes(target.qualifiedName()).stream()
            .filter(entry -> !indexSnapshot.isReactorType(entry.binaryName()))
            .filter(subtypes)
            .flatMap(
                entry ->
                    TypeSourceLocator.findSourceFile(entry, state.registry().allSourceRoots())
                        .stream()
                        .map(path -> Map.entry(path, Set.of(entry.binaryName()))));
    final Stream<Map.Entry<Path, Set<String>>> reactorCandidates =
        reactorIndex.subtypes(target.qualifiedName()).stream()
            .filter(declaration -> subtypes.test(declaration.entry()))
            .flatMap(
                declaration ->
                    TypeSourceLocator.findSourceFile(
                            declaration.entry(), declaration.owner().searchRoots())
                        .stream()
                        .map(path -> Map.entry(path, Set.of(declaration.entry().binaryName()))));
    return Stream.concat(staticCandidates, reactorCandidates);
  }

  // Files that spell the functional interface (via the identifier index) — the freshest path for
  // lambdas in open/edited files. Empty when the target method is not a functional-interface SAM.
  // Argument-position lambdas, which never spell the interface, are covered instead by
  // bytecodeLambdaImplementationFiles.
  private Stream<Map.Entry<Path, Set<String>>> lambdaImplementationFiles(
      final Optional<String> samInterface, final Predicate<String> namingFiles) {
    return samInterface.stream()
        .flatMap(name -> state.candidateIndex().candidateUris(name).stream())
        .filter(namingFiles)
        .map(LatheUri::toPath)
        .map(path -> Map.entry(path, Set.<String>of()));
  }

  // Classes the compiled bytecode records as converting a lambda / method reference to the target
  // SAM interface or a functional sub-interface of it — including argument-position lambdas whose
  // source never names the interface. Empty when the target method is not a functional-interface
  // SAM.
  private Stream<Map.Entry<Path, Set<String>>> bytecodeLambdaImplementationFiles(
      final ReferenceTarget target,
      final Optional<String> samInterface,
      final WorkspaceTypeIndex indexSnapshot,
      final Map<String, List<String>> lambdaSnapshot) {
    if (samInterface.isEmpty()) {
      return Stream.empty();
    }

    return functionalInterfaceFamily(target.qualifiedName(), indexSnapshot).stream()
        .flatMap(iface -> lambdaSnapshot.getOrDefault(iface, List.of()).stream())
        .distinct()
        .flatMap(
            binaryName ->
                TypeSourceLocator.findSourceFile(binaryName, state.registry().allSourceRoots())
                    .stream())
        .map(path -> Map.entry(path, Set.<String>of()));
  }

  // The interface itself plus its functional sub-interfaces: a lambda converted to a sub-interface
  // compiles to that sub-interface's descriptor, so the index must be queried for each.
  private static Set<String> functionalInterfaceFamily(
      final String interfaceBinaryName, final WorkspaceTypeIndex indexSnapshot) {
    return Stream.concat(
            Stream.of(interfaceBinaryName),
            indexSnapshot.transitiveSubtypes(interfaceBinaryName).stream()
                .filter(
                    entry ->
                        entry.kind() == io.github.aglibs.lathe.core.typeindex.TypeKind.INTERFACE)
                .map(TypeIndexEntry::binaryName))
        .collect(Collectors.toUnmodifiableSet());
  }

  static Set<String> unionNames(final Set<String> left, final Set<String> right) {
    return Stream.concat(left.stream(), right.stream()).collect(Collectors.toUnmodifiableSet());
  }

  // A query over many source files, as fileQueryFuture runs it over one: an open document through
  // its analysis, the files on disk read off the loop and attributed SEARCH_BATCH_SIZE per javac
  // task in their own module, sharing the task's class reading.
  <T> CompletableFuture<List<T>> filesQueryFuture(
      final Set<Path> sourceFiles, final BiFunction<Path, AttributedFileAnalysis, List<T>> query) {
    eventLoop.checkOnLoop();
    final var open = new ArrayList<CompletableFuture<List<T>>>();
    final var diskByWorker = new LinkedHashMap<CompilationWorker, List<Path>>();
    for (final Path file : sourceFiles) {
      if (docs.get(LatheUri.fromPath(file)) != null) {
        open.add(fileQueryFuture(file, analysis -> query.apply(file, analysis)));
      } else {
        state
            .registry()
            .moduleWorkerFor(file)
            .ifPresent(
                worker -> diskByWorker.computeIfAbsent(worker, key -> new ArrayList<>()).add(file));
      }
    }

    return FeatureAnswers.concatAll(
        Stream.concat(
            open.stream(),
            diskByWorker.entrySet().stream()
                .flatMap(
                    entry ->
                        CollectionUtil.partition(entry.getValue(), SEARCH_BATCH_SIZE).stream()
                            .map(chunk -> diskBatchQuery(entry.getKey(), chunk, query)))));
  }

  private <T> CompletableFuture<List<T>> diskBatchQuery(
      final CompilationWorker worker,
      final List<Path> chunk,
      final BiFunction<Path, AttributedFileAnalysis, List<T>> query) {
    // A file listed twice under two spellings of its path is read once, under the first.
    final Map<String, Path> byUri =
        chunk.stream()
            .collect(
                Collectors.toUnmodifiableMap(
                    LatheUri::fromPath, file -> file, (first, second) -> first));
    return eventLoop
        .rejoin(
            CompletableFuture.supplyAsync(
                () ->
                    transientSources(
                        byUri.keySet().stream()
                            .flatMap(uri -> readDiskCandidate(uri).stream())
                            .toList())))
        .thenCompose(
            sources ->
                worker.submit(
                    session ->
                        searchFiles(
                                session,
                                sources,
                                (searching, analysis) ->
                                    new SearchHits<>(
                                        query.apply(byUri.get(analysis.uri()), analysis.analysis()),
                                        List.of()),
                                hits -> {},
                                () -> {})
                            .hits()));
  }

  // A query over a source file's analysis in its own module: the open document's, or else the
  // file on disk, read off the loop and attributed once.
  private <T> CompletableFuture<List<T>> fileQueryFuture(
      final Path sourceFile, final Function<AttributedFileAnalysis, List<T>> query) {
    final Optional<CompilationWorker> worker = state.registry().moduleWorkerFor(sourceFile);
    if (worker.isEmpty()) {
      return CompletableFuture.completedFuture(List.of());
    }

    final var uri = LatheUri.fromPath(sourceFile);
    final OpenDocument openFile = docs.get(uri);
    if (openFile != null) {
      router.touchAnalysisCache(openFile.uri());
      return worker
          .get()
          .submit(
              session -> {
                final AttributedFileAnalysis analysis =
                    session.analysis(uri, openFile.content(), openFile.version(), () -> {});
                return analysis != null ? query.apply(analysis) : List.of();
              });
    }

    return eventLoop
        .rejoin(CompletableFuture.supplyAsync(() -> readDiskCandidate(uri)))
        .thenCompose(
            disk ->
                disk.flatMap(
                        file ->
                            state
                                .registry()
                                .moduleWorkerFor(sourceFile)
                                .map(
                                    w ->
                                        w.submit(
                                            session ->
                                                query.apply(
                                                    session.transientAnalysis(
                                                        uri, file.content(), () -> {})))))
                    .orElseGet(() -> CompletableFuture.completedFuture(List.of())));
  }

  CompletableFuture<List<CallHierarchyOutgoingCall>> outgoingCallsFuture(
      final CallHierarchyItem item) {
    final CallHierarchyItemData data = CallHierarchyItemDataCodec.decode(item.getData());
    if (data == null) {
      return CompletableFuture.completedFuture(List.of());
    }

    final var t = Stopwatch.start();
    final List<Path> sourceDirs = state.typeSourceDirs();
    return router
        .openDocFeature(
            "callHierarchy:outgoing",
            data.routingUri(),
            List.of(),
            (worker, doc) ->
                worker.<List<CallHierarchyOutgoingCall>>submit(
                    session ->
                        session
                            .hierarchy()
                            .outgoingCalls(
                                item, doc.uri(), doc.content(), doc.version(), sourceDirs)))
        .thenApply(
            FeatureAnswers.logged(LOG, "callHierarchy:outgoing", data.routingUri(), t, "calls"));
  }

  CompletableFuture<List<CallHierarchyIncomingCall>> incomingCallsFuture(
      final CallHierarchyItem item,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress) {
    cancelChecker.checkCanceled();
    final CallHierarchyItemData data = CallHierarchyItemDataCodec.decode(item.getData());
    // A field or initializer caller (EG-122) is read, not called: its readers are no callers.
    if (data == null || !data.callable()) {
      return CompletableFuture.completedFuture(List.of());
    }

    final ReferenceTarget target = data.target();
    final var progressTitle = "Finding callers of %s".formatted(target.simpleName());

    final var declaringPath = LatheUri.toPath(data.routingUri());
    final var declaringConfig = state.registry().moduleSourceFor(declaringPath);

    if (target.scope() == ReferenceTarget.SearchScope.DECLARING_FILE) {
      final Optional<CompilationWorker> routedWorker =
          router.routeCompiler(data.routingUri()).analysisWorker();
      if (routedWorker.isEmpty()) {
        return CompletableFuture.completedFuture(List.of());
      }

      progress.begin(progressTitle, 1);
      final OpenDocument declaringDoc = docs.get(data.routingUri());
      final var plan =
          declaringDoc != null
              ? new ModuleSearchPlan(
                  routedWorker.get(), List.of(declaringDoc), List.of(), List.of(), Set.of())
              : new ModuleSearchPlan(
                  routedWorker.get(), List.of(), List.of(data.routingUri()), List.of(), Set.of());
      return readSearchInputs(List.of(plan))
          .thenCompose(
              inputs ->
                  joinSearchHits(
                      incomingCallFutures(inputs.get(0), data, cancelChecker, progress).toList(),
                      cancelChecker))
          .thenApply(SearchHits::hits);
    }

    final Path packageRel =
        target.scope() == ReferenceTarget.SearchScope.DECLARING_PACKAGE
            ? ReferenceCandidatePlanner.packageRelForQualifiedName(target.qualifiedName())
            : null;

    final IncomingScope scope = incomingSearchScope(target, data, declaringConfig.orElse(null));

    final var t = Stopwatch.start();
    return readSearchInputs(
            scope.all().stream()
                .map(
                    config ->
                        scope.byName().contains(config)
                            ? namingAny(
                                planModuleSearch(config, target, packageRel),
                                scope.supertypeNames())
                            : planModuleSearch(config, target, packageRel))
                .toList())
        .thenCompose(
            searchInputs ->
                withDeferredCandidates(
                    searchInputs,
                    target,
                    cancelChecker,
                    progress,
                    inputs -> {
                      progress.begin(
                          progressTitle,
                          inputs.stream()
                              .map(ModuleSearchInputs::inputs)
                              .mapToInt(WorkspaceSearchInputs::size)
                              .sum());
                      final List<CompletableFuture<SearchHits<CallHierarchyIncomingCall>>>
                          searches =
                              inputs.stream()
                                  .flatMap(
                                      module ->
                                          incomingCallFutures(
                                              module, data, cancelChecker, progress))
                                  .toList();
                      return joinSearchHits(searches, cancelChecker);
                    }))
        .thenApply(
            FeatureAnswers.logged(LOG, "callHierarchy:incoming", data.routingUri(), t, "calls"));
  }

  // The modules an incoming-calls search reads, and those (byName) where it reads only the files
  // naming one of supertypeNames.
  private record IncomingScope(
      List<ModuleSourceConfig> all, Set<ModuleSourceConfig> byName, Set<String> supertypeNames) {

    IncomingScope {
      ValidCheck.check()
          .notNull(all, "all")
          .notNull(byName, "byName")
          .notNull(supertypeNames, "supertypeNames")
          .validate();
      ValidCheck.check().assertTrue(all.containsAll(byName), "byName is part of all").validate();
      all = List.copyOf(all);
      byName = Set.copyOf(byName);
      supertypeNames = Set.copyOf(supertypeNames);
    }
  }

  // A method's callers include calls through the methods it overrides, made wherever their classes
  // are visible: in their own modules, upstream of the method's, and in the modules depending on
  // those. Besides the method's own scope, each module declaring an overridden method is read,
  // every source set of it; a module depending on one is read only in the files naming a supertype
  // of the method's class, as a call there reaches the method only on a receiver of such a type. A
  // call on a var or a lambda parameter typed so, in a file never naming it, is missed there: read
  // whole, those modules cost a large reactor tens of seconds for a common base method.
  private IncomingScope incomingSearchScope(
      final ReferenceTarget target,
      final CallHierarchyItemData item,
      final ModuleSourceConfig declaringConfig) {
    final List<ModuleSourceConfig> own = planSearchScope(target, declaringConfig);
    final Map<String, ModuleSourceConfig> declarers = new LinkedHashMap<>();
    for (final String declarer : item.overriddenDeclarers()) {
      reactorIndex
          .declaringConfig(declarer, declaringConfig)
          .ifPresent(config -> declarers.put(declarer, config));
    }

    final List<ModuleSourceConfig> declaring =
        declarers.values().stream()
            .flatMap(config -> state.moduleGraph().configsForModule(config.moduleDir()).stream())
            .toList();
    final List<ModuleSourceConfig> dependents =
        declarers.entrySet().stream()
            .flatMap(
                declarer ->
                    planSearchScope(declaredBy(target, declarer.getKey()), declarer.getValue())
                        .stream())
            .toList();
    final List<ModuleSourceConfig> all =
        Stream.of(own, declaring, dependents).flatMap(List::stream).distinct().toList();
    final Set<ModuleSourceConfig> byName =
        all.stream()
            .filter(config -> !own.contains(config) && !declaring.contains(config))
            .collect(Collectors.toUnmodifiableSet());
    LOG.fine(
        () ->
            "[callHierarchy:incoming] %s modules own=%d searched=%d byName=%d"
                .formatted(target.simpleName(), own.size(), all.size(), byName.size()));
    return new IncomingScope(
        all,
        byName,
        item.receiverTypes().stream()
            .map(ReferenceCandidatePlanner::simpleNameOf)
            .collect(Collectors.toUnmodifiableSet()));
  }

  // The plan's files that spell one of the names.
  private ModuleSearchPlan namingAny(final ModuleSearchPlan plan, final Set<String> names) {
    final Set<String> naming =
        names.stream()
            .flatMap(name -> state.candidateIndex().candidateUris(name).stream())
            .collect(Collectors.toUnmodifiableSet());
    return new ModuleSearchPlan(
        plan.worker(),
        plan.openDocuments().stream().filter(doc -> naming.contains(doc.uri())).toList(),
        plan.candidateUris().stream().filter(naming::contains).toList(),
        plan.deferredUris().stream().filter(naming::contains).toList(),
        plan.exposureFamily());
  }

  private static ReferenceTarget declaredBy(final ReferenceTarget target, final String declarer) {
    return ReferenceTarget.ofExecutable(
        target.kind(),
        declarer,
        target.simpleName(),
        target.erasedDescriptor(),
        target.scope(),
        target.staticMember());
  }

  private Stream<CompletableFuture<SearchHits<CallHierarchyIncomingCall>>> incomingCallFutures(
      final ModuleSearchInputs planned,
      final CallHierarchyItemData item,
      final CancelChecker cancelChecker,
      final ProgressReporter.Task progress) {
    cancelChecker.checkCanceled();
    final var worker = planned.worker();
    final var inputs = planned.inputs();
    final Set<String> family = planned.exposureFamily();
    return Stream.concat(
        inputs.openDocuments().stream()
            .map(
                doc -> {
                  cancelChecker.checkCanceled();
                  router.touchAnalysisCache(doc.uri());
                  return worker
                      .submit(
                          session -> {
                            final AttributedFileAnalysis analysis =
                                session.analysis(
                                    doc.uri(), doc.content(), doc.version(), cancelChecker);
                            cancelChecker.checkCanceled();
                            return session
                                .references()
                                .incomingCalls(analysis, doc.uri(), item, family);
                          },
                          cancelChecker)
                      .whenComplete(advancing(progress, false));
                }),
        CollectionUtil.partition(inputs.diskCandidates(), SEARCH_BATCH_SIZE).stream()
            .map(
                chunk -> {
                  cancelChecker.checkCanceled();
                  return worker.submit(
                      session ->
                          searchFiles(
                              session,
                              transientSources(chunk),
                              (searching, analysis) ->
                                  searching
                                      .references()
                                      .incomingCalls(
                                          analysis.analysis(), analysis.uri(), item, family),
                              hits -> progress.advance(true, hits),
                              cancelChecker),
                      cancelChecker);
                }));
  }

  private static List<TransientSource> transientSources(final List<DiskCandidate> files) {
    return files.stream().map(file -> new TransientSource(file.uri(), file.content())).toList();
  }

  CompletableFuture<List<CallHierarchyItem>> prepareCallHierarchyFuture(
      final String uri, final Position pos) {
    final var t = Stopwatch.start();
    return router
        .positionFeature(
            "callHierarchy:prepare",
            uri,
            pos,
            List.<CallHierarchyItem>of(),
            CompilationWorker.NOT_CANCELLED,
            (session, request) -> session.hierarchy().prepareCallHierarchy(request))
        .thenApply(FeatureAnswers.logged(LOG, "callHierarchy:prepare", uri, t, "items"));
  }
}
