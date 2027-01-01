package io.github.aglibs.lathe.mcp;

import static io.github.aglibs.lathe.mcp.McpFixtures.location;
import static io.github.aglibs.lathe.mcp.McpFixtures.text;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.analysis.MissingImportsResult.MissingImport;
import io.github.aglibs.lathe.core.LatheLayout;
import io.github.aglibs.lathe.server.LatheEngine.SymbolScope;
import io.github.aglibs.lathe.server.ReconcileOutcome;
import io.github.aglibs.lathe.server.engine.LatheCall;
import io.github.aglibs.lathe.server.engine.LatheCallHierarchy;
import io.github.aglibs.lathe.server.engine.LatheChangeImpact;
import io.github.aglibs.lathe.server.engine.LatheChangeImpact.Family;
import io.github.aglibs.lathe.server.engine.LatheDefinition;
import io.github.aglibs.lathe.server.engine.LatheDiagnostic;
import io.github.aglibs.lathe.server.engine.LatheFailureTrace;
import io.github.aglibs.lathe.server.engine.LatheFileEdit;
import io.github.aglibs.lathe.server.engine.LatheFormat;
import io.github.aglibs.lathe.server.engine.LatheImplementations;
import io.github.aglibs.lathe.server.engine.LatheImports;
import io.github.aglibs.lathe.server.engine.LatheLocation;
import io.github.aglibs.lathe.server.engine.LatheModuleDiagnostics;
import io.github.aglibs.lathe.server.engine.LatheModuleSummary;
import io.github.aglibs.lathe.server.engine.LatheModuleTests;
import io.github.aglibs.lathe.server.engine.LatheNotes;
import io.github.aglibs.lathe.server.engine.LatheOutlineItem;
import io.github.aglibs.lathe.server.engine.LatheOutside;
import io.github.aglibs.lathe.server.engine.LatheReference;
import io.github.aglibs.lathe.server.engine.LatheReferences;
import io.github.aglibs.lathe.server.engine.LatheRename;
import io.github.aglibs.lathe.server.engine.LatheSource;
import io.github.aglibs.lathe.server.engine.LatheSymbol;
import io.github.aglibs.lathe.server.engine.LatheTestFailure;
import io.github.aglibs.lathe.server.engine.LatheTestRun;
import io.github.aglibs.lathe.server.engine.LatheVerifyChange;
import io.github.aglibs.lathe.server.engine.UnreadSources;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class McpTextTest {

  @TempDir private Path tmp;

  // In a session working in several checkouts, an answer names its own, and a sync command it
  // gives runs from any directory.
  @Test
  void inCheckout_answer_endsWithTheCheckoutAndGivesTheSyncScriptsAbsolutePath() {
    final Path root = tmp.resolve("repo-feature");
    final CallToolResult answer =
        McpText.result(
            "1 module(s); build them with `%s`, one with `%s app`."
                .formatted(LatheLayout.SYNC_SCRIPT_COMMAND, LatheLayout.SYNC_SCRIPT_COMMAND),
            McpText.NO_NOTES);

    final String text = text(McpText.inCheckout(answer, root));

    final String script = root.resolve(LatheLayout.SYNC_SCRIPT_COMMAND).toString();
    assertThat(text)
        .startsWith(
            "1 module(s); build them with `%s`, one with `%s app`.".formatted(script, script))
        .endsWith("%s %s".formatted(McpText.CHECKOUT_LABEL, root));
  }

  // An error keeps its exact text, which agents act on, apart from the sync command's path.
  @Test
  void inCheckout_error_noCheckoutLineButTheAbsoluteSyncScript() {
    final Path root = tmp.resolve("repo");
    final CallToolResult refused =
        McpText.error("Sync required: run `%s`".formatted(LatheLayout.SYNC_SCRIPT_COMMAND));

    final CallToolResult result = McpText.inCheckout(refused, root);

    assertThat(result.isError()).isTrue();
    assertThat(text(result))
        .isEqualTo("Sync required: run `%s`".formatted(McpText.syncScript(root)));
  }

  // A path that already ends in the script, such as one the setup advice names, is left alone.
  @Test
  void inCheckout_scriptInsideALongerPath_leftAlone() {
    final Path root = tmp.resolve("repo");
    final String longer = tmp.resolve("other").resolve(LatheLayout.SYNC_SCRIPT_COMMAND).toString();

    assertThat(text(McpText.inCheckout(McpText.error("run `%s`".formatted(longer)), root)))
        .isEqualTo("run `%s`".formatted(longer));
  }

  @Test
  void syncScript_pathWithASpace_quotedElseBare() {
    assertThat(McpText.syncScript(tmp.resolve("my repo"))).startsWith("\"").endsWith("\"");
    assertThat(McpText.syncScript(tmp.resolve("repo"))).doesNotContain("\"");
  }

  @Test
  void definitionResult_emptyWithExplanation_showsIt_otherwiseNoneFound() {
    final var notes = LatheNotes.ofNotChecked(List.of());

    assertThat(
            McpFixtures.text(
                McpText.definitionResult(
                    new LatheDefinition(
                        List.of(), Map.of(), "JDK sources are missing: install them"),
                    notes)))
        .isEqualTo("JDK sources are missing: install them");
    assertThat(
            McpFixtures.text(
                McpText.definitionResult(new LatheDefinition(List.of(), Map.of(), null), notes)))
        .isEqualTo("No definition found.");
  }

  @Test
  void describeResult_empty_pointsToTheDiagnostics_otherwiseTheMarkup() {
    assertThat(McpFixtures.text(McpText.describeResult("", McpText.NO_NOTES)))
        .isEqualTo(
            "No symbol information at that position. If the name there does not resolve,"
                + " get_diagnostics shows the compiler's error.");
    assertThat(McpFixtures.text(McpText.describeResult("```java\nint x\n```", McpText.NO_NOTES)))
        .isEqualTo("```java\nint x\n```");
  }

  // A cut declaration says how much is left out and where it ends; a whole one says nothing more.
  @Test
  void sourceBlock_cutDeclaration_namesTheLinesLeftOut_wholeOneDoesNot() {
    final var cut = new LatheSource(9, 509, List.of("class Big {"), 500);
    final var whole = new LatheSource(9, 9, List.of("int x;"), 0);

    assertThat(McpText.sourceBlock(cut))
        .isEqualTo(
            String.join(
                System.lineSeparator(),
                "lines 10–510:",
                "```java",
                "class Big {",
                "```",
                "… 500 more line(s), to line 510; outline lists its members."));
    assertThat(McpText.sourceBlock(whole)).doesNotContain("more line(s)");
  }

  // MC-31: each target's line, then its declaration's lines; a target without one (a local
  // variable) keeps its line alone; the targets stand a blank line apart.
  @Test
  void definitionResult_withSources_eachTargetFollowedByItsDeclaration() {
    final var method =
        new LatheLocation(
            "file:///w/app/A.java",
            "app/A.java",
            1,
            6,
            LatheLocation.Origin.REACTOR,
            "int size() {");
    final var local =
        new LatheLocation(
            "file:///w/app/A.java", "app/A.java", 4, 8, LatheLocation.Origin.REACTOR, "int n = 1;");
    final var definition =
        new LatheDefinition(
            List.of(method, local),
            Map.of(
                method,
                new LatheSource(1, 3, List.of("  int size() {", "    return 1;", "  }"), 0)),
            null);

    assertThat(McpFixtures.text(McpText.definitionResult(definition, McpText.NO_NOTES)))
        .isEqualTo(
            String.join(
                System.lineSeparator(),
                "app/A.java:2:7: int size() {",
                "lines 2–4:",
                "```java",
                "  int size() {",
                "    return 1;",
                "  }",
                "```",
                "",
                "app/A.java:5:9: int n = 1;"));
  }

  @Test
  void locatedDiagnosticLine_warning_grepStyleWithPathLineAndColumn() {
    final var diagnostic =
        new Diagnostic(
            new Range(new Position(757, 8), new Position(757, 20)),
            "setMinResponseDataRate(long) has been deprecated",
            DiagnosticSeverity.Warning,
            "javac");

    assertThat(
            McpText.locatedDiagnosticLine(
                LatheDiagnostic.of("jetty/src/main/java/Http.java", diagnostic)))
        .isEqualTo(
            "jetty/src/main/java/Http.java:758:9: Warning: setMinResponseDataRate(long) has been deprecated");
  }

  @Test
  void modulesResult_modules_oneLineEachWithUpstreamAndTestStatus_longListsCut() {
    final List<String> upstream =
        IntStream.rangeClosed(1, 12).mapToObj("lib%02d"::formatted).toList();

    final String text =
        text(
            McpText.modulesResult(
                List.of(
                    new LatheModuleSummary("app", upstream, true, true),
                    new LatheModuleSummary("lib01", List.of(), true, false),
                    new LatheModuleSummary("docs", List.of(), false, false)),
                McpText.NO_NOTES));

    assertThat(text.lines())
        .contains(
            "app  depends on: lib01, lib02, lib03, lib04, lib05, lib06, lib07, lib08, lib09, lib10, and 2 more  tests: captured",
            "lib01  tests: not captured",
            "docs  tests: none")
        .first()
        .asString()
        .startsWith("3 module(s); build them with `%s`".formatted(LatheLayout.SYNC_SCRIPT_COMMAND));
    assertThat(text).endsWith("`%s`.".formatted(LatheLayout.captureTestsCommand("<module>")));
    assertThat(text).doesNotContain("Kotlin");
  }

  // A module of only Kotlin or Groovy sources is none Lathe compiles: the summary names it apart,
  // under its language, and every one, past the ten a long list of dependents is cut to.
  @Test
  void modulesResult_workspaceWithKotlinAndGroovy_namesEveryModuleByLanguage() {
    final List<String> kotlin = IntStream.rangeClosed(1, 11).mapToObj("kt%02d"::formatted).toList();
    final String text =
        text(
            McpText.modulesResult(
                List.of(new LatheModuleSummary("app", List.of(), false, false)),
                withUnread(
                    new UnreadSources("Kotlin", kotlin),
                    new UnreadSources("Groovy", List.of("specs")))));

    assertThat(text.lines())
        .containsSubsequence(
            "app  tests: none",
            "",
            "Kotlin sources, which Lathe does not analyze, in: %s"
                .formatted(String.join(", ", kotlin)),
            "Groovy sources, which Lathe does not analyze, in: specs");
  }

  @Test
  void outlineResult_nestedDeclarations_indentedLinesUnderOneHeader_orNoDeclarations() {
    final List<LatheOutlineItem> items =
        List.of(
            outlineItem("class", "Shop", 0, 3, "public class Shop {"),
            outlineItem("method", "sell", 1, 8, "int sell(int count) {"));

    assertThat(text(McpText.outlineResult(tmp.resolve("Shop.java"), items, null, McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "2 declaration(s) in app/Shop.java:",
                "class Shop  3:1: public class Shop {",
                "  method sell  8:1: int sell(int count) {"));
    assertThat(
            text(
                McpText.outlineResult(
                    tmp.resolve("Empty.java"), List.of(), null, McpText.NO_NOTES)))
        .isEqualTo("No declarations in Empty.java.");
  }

  // A file over the cap answers its types with their own member counts, so the answer fits; one
  // type is then asked for by name, its nested types as one line each.
  @Test
  void outlineResult_fileOverTheCap_answersItsTypes_oneTypeByName() {
    final List<LatheOutlineItem> items = bigOutline(201);

    assertThat(text(McpText.outlineResult(tmp.resolve("Shop.java"), items, null, McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "app/Shop.java is too large for one outline: 205 declarations. Its types, with their own members; call outline with type=<Name> for one:",
                "class Big  1:1  202 member(s)",
                "  record Inner  203:1  2 member(s)"));
    assertThat(
            text(McpText.outlineResult(tmp.resolve("Shop.java"), items, "Inner", McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "record Inner in app/Shop.java, 2 member(s):",
                "  record Inner  203:1: record Inner(int a, int b) {",
                "    field a  204:1: int a",
                "    field b  205:1: int b"));
  }

  // A type whose own members still pass the cap lists them without their code, which fits; a name
  // the file has no type of is an error that lists its types.
  @Test
  void outlineResult_typeOverTheCapOrUnknown_membersWithoutCodeOrAnErrorListingTheTypes() {
    final List<LatheOutlineItem> items = bigOutline(201);

    final String big =
        text(McpText.outlineResult(tmp.resolve("Shop.java"), items, "Big", McpText.NO_NOTES));
    assertThat(big.lines())
        .startsWith(
            "class Big in app/Shop.java, 202 member(s) (their code left out: over 200):",
            "class Big  1:1: public class Big {",
            "  method m1  2:1")
        .contains("  record Inner  203:1  2 member(s)")
        .hasSize(204);
    final CallToolResult unknown =
        McpText.outlineResult(tmp.resolve("Shop.java"), items, "Missing", McpText.NO_NOTES);
    assertThat(unknown.isError()).isTrue();
    assertThat(text(unknown))
        .isEqualTo(
            lines(
                "No type Missing in Shop.java; its types:",
                "class Big  1:1  202 member(s)",
                "  record Inner  203:1  2 member(s)"));
  }

  // No answer lists more than the line cap: past it, how many more and the line they start at, from
  // which the agent reads the file.
  @Test
  void outlineResult_typeWithMoreMembersThanTheLineCap_listsTheCapAndWhereTheRestStart() {
    final String big =
        text(
            McpText.outlineResult(
                tmp.resolve("Shop.java"), bigOutline(650), "Big", McpText.NO_NOTES));

    assertThat(big.lines())
        .hasSize(McpText.OUTLINE_MAX_LINES + 3)
        .last()
        .isEqualTo("… and 51 more members, from line 602");
  }

  // A class declared in a method is no member of the type around it: the types of a file over the
  // cap leave it out, and the type's member count does not hold it.
  @Test
  void outlineResult_localClassInAMethod_notAMemberType() {
    final List<LatheOutlineItem> items =
        Stream.concat(
                bigOutline(201).stream().limit(2),
                Stream.concat(
                    Stream.of(outlineItem("class", "Local", 2, 3, "class Local {")),
                    bigOutline(201).stream().skip(2)))
            .toList();

    assertThat(text(McpText.outlineResult(tmp.resolve("Shop.java"), items, null, McpText.NO_NOTES)))
        .contains("class Big  1:1  202 member(s)")
        .doesNotContain("Local");
  }

  // Class Big with the given number of methods, then a nested record Inner of two fields.
  private static List<LatheOutlineItem> bigOutline(final int methods) {
    return Stream.of(
            Stream.of(outlineItem("class", "Big", 0, 1, "public class Big {")),
            IntStream.rangeClosed(1, methods)
                .mapToObj(
                    i ->
                        outlineItem(
                            "method", "m%d".formatted(i), 1, i + 1, "void m%d() {".formatted(i))),
            Stream.of(
                outlineItem("record", "Inner", 1, methods + 2, "record Inner(int a, int b) {"),
                outlineItem("field", "a", 2, methods + 3, "int a"),
                outlineItem("field", "b", 2, methods + 4, "int b")))
        .flatMap(stream -> stream)
        .toList();
  }

  @Test
  void importsResult_addedAmbiguousAndUnknown_listsEachKind_onlyTheAddedLineWhenNothingIsLeft() {
    final var imports =
        new LatheImports(
            "app/src/main/java/a/Foo.java",
            List.of("java.time.Duration", "java.util.ArrayList"),
            List.of(
                new MissingImport("List", List.of("java.util.List", "java.awt.List"), List.of()),
                new MissingImport(
                    "Item", List.of("com.a.Item", "com.b.Item"), List.of("com.c.Outer.Item")),
                new MissingImport("Fooo", List.of(), List.of()),
                new MissingImport("Entry", List.of(), List.of("java.util.Map.Entry"))));

    assertThat(text(McpText.importsResult(imports, McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "Added 2 import(s) to app/src/main/java/a/Foo.java: java.time.Duration, java.util.ArrayList",
                "Ambiguous — add one yourself:",
                "  List: java.util.List, java.awt.List",
                "  Item: com.a.Item, com.b.Item (nested type com.c.Outer.Item: qualify it from its outer type)",
                "No import found for: Fooo, Entry (nested type java.util.Map.Entry: qualify it from its outer type)"));
    assertThat(
            text(
                McpText.importsResult(
                    new LatheImports("a/Foo.java", List.of(), List.of()), McpText.NO_NOTES)))
        .isEqualTo("No import added to a/Foo.java.");
  }

  // A running build is not a sync to start: the agent re-checks once it ends.
  @Test
  void verifyChangeResult_deferred_namesTheSyncOnlyWhenOneHelps() {
    assertThat(
            text(
                McpText.verifyChangeResult(
                    new LatheVerifyChange(
                        ReconcileOutcome.DeferReason.BUILD_FILES_PENDING,
                        List.of(),
                        List.of(),
                        ".lathe/lathe-sync.sh",
                        List.of(),
                        List.of()),
                    McpText.NO_NOTES)))
        .isEqualTo(
            "Verification deferred: a pending build-file or dependency change needs a sync. Run `.lathe/lathe-sync.sh`, then re-check.");
    assertThat(
            text(
                McpText.verifyChangeResult(
                    new LatheVerifyChange(
                        ReconcileOutcome.DeferReason.BUILD_IN_PROGRESS,
                        List.of(),
                        List.of(),
                        null,
                        List.of(),
                        List.of()),
                    McpText.NO_NOTES)))
        .isEqualTo("Verification deferred: a build is in progress. Re-check once it ends.");
    assertThat(
            text(
                McpText.verifyChangeResult(
                    new LatheVerifyChange(
                        ReconcileOutcome.DeferReason.OTHER_SERVER_WRITING,
                        List.of(),
                        List.of(),
                        null,
                        List.of(),
                        List.of()),
                    McpText.NO_NOTES)))
        .isEqualTo(
            "Verification deferred: another Lathe server on this workspace is updating .lathe/. Re-check once it ends.");
  }

  // The Kotlin modules are no note of their own: only an answer about uses names them.
  @Test
  void noteLines_eachKindOfNote_rendersItsLine_noneWhenNothingToSay() {
    assertThat(McpText.noteLines(McpText.NO_NOTES)).isEmpty();
    assertThat(
            McpText.noteLines(
                new LatheNotes(
                    List.of("a/A.java:3: cannot find symbol", "b/B.java:1: ';' expected"),
                    List.of("build files changed — run `.lathe/lathe-sync.sh`"),
                    false,
                    List.of("x/X.java is outside the modules the last build compiled"),
                    true,
                    List.of(new UnreadSources("Kotlin", List.of("app-kotlin"))))))
        .containsExactly(
            "Not compiled: a/A.java:3: cannot find symbol; b/B.java:1: ';' expected — fix the code; cross-module answers use their last good classes.",
            "Sync required: build files changed — run `.lathe/lathe-sync.sh`",
            "Not checked: x/X.java is outside the modules the last build compiled",
            "A build is running: this answer reflects Lathe's classes from before it; re-query when it ends.");
    assertThat(LatheMcpServer.INSTRUCTIONS)
        .as("the routing instructions explain every note")
        .contains("\"Not compiled:\"")
        .contains("\"Sync required:\"")
        .contains("\"Not checked:\"")
        .doesNotContain("Stale:");
  }

  // A client may truncate server instructions (Claude Code at about 2KB): what to do after an edit
  // comes first, where agents left to themselves ran a full build instead of verify_change.
  @Test
  void instructions_afterAnEdit_verifyAndRunTestFirstAndUnderTheLimit() {
    final String instructions = LatheMcpServer.INSTRUCTIONS;

    assertThat(instructions.length()).isLessThan(2_000);
    assertThat(instructions)
        .contains("verify_change", "run_test", "Choose by task", "rename_symbol");
    assertThat(instructions.indexOf("verify_change"))
        .isLessThan(instructions.indexOf("Choose by task"))
        .isLessThan(instructions.indexOf("rename_symbol"));
    assertThat(instructions.indexOf("run_test")).isLessThan(instructions.indexOf("Choose by task"));
  }

  // The module at the workspace root has the empty path: the summary names it ".", and so does a
  // module that depends on it (MC-108).
  @Test
  void modulesResult_rootModuleAndADependent_namedAsDot() {
    assertThat(
            text(
                McpText.modulesResult(
                    List.of(
                        new LatheModuleSummary("", List.of(), true, true),
                        new LatheModuleSummary("child", List.of(""), true, false)),
                    McpText.NO_NOTES)))
        .contains("%n.  tests: captured%n".formatted())
        .contains("%nchild  depends on: .  tests: not captured".formatted());
  }

  @Test
  void analyzeResult_referencesInTheRootModule_affectedModulesNamesDot() {
    assertThat(
            text(
                McpText.analyzeResult(
                    new LatheChangeImpact(
                        "void run()",
                        Family.METHOD,
                        List.of(),
                        List.of(),
                        0,
                        List.of(),
                        0,
                        1,
                        1,
                        List.of(""),
                        List.of("AppTest"),
                        LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .contains("affected modules: .%n".formatted());
  }

  @Test
  void crossModuleNote_rootModuleDepends_namedAsDot() {
    assertThat(
            McpText.crossModuleNote(
                new LatheVerifyChange(
                    null,
                    List.of(),
                    List.of("", "lib"),
                    ".lathe/lathe-sync.sh",
                    List.of(),
                    List.of()),
                0))
        .contains("2 module(s) depend on your change (., lib)");
  }

  @Test
  void crossModuleNote_dependents_namesTheFirstTenAndSaysWhetherTheBuildIsNeeded() {
    final List<String> twelve = IntStream.rangeClosed(1, 12).mapToObj("mod%d"::formatted).toList();
    final String sync = ".lathe/lathe-sync.sh core";

    assertThat(
            McpText.crossModuleNote(
                new LatheVerifyChange(null, List.of(), twelve, sync, List.of(), List.of()), 0))
        .contains("12 module(s) depend on your change (mod1, mod2,")
        .contains("mod10, and 2 more)")
        .doesNotContain("mod11")
        .endsWith(sync);
    assertThat(
            McpText.crossModuleNote(
                new LatheVerifyChange(
                    null, List.of(), List.of("a", "b"), sync, List.of(), List.of()),
                0))
        .contains(
            "2 module(s) depend on your change (a, b); their callers compile, so a full build is optional")
        .doesNotContain("more");
    assertThat(
            McpText.crossModuleNote(
                new LatheVerifyChange(
                    null, List.of(), List.of("a", "b"), sync, List.of(), List.of()),
                1))
        .contains("(a, b); fix the errors and re-check, or build them with")
        .endsWith(sync);
    assertThat(
            McpText.crossModuleNote(
                new LatheVerifyChange(null, List.of(), twelve, null, List.of(), List.of()), 0))
        .isEmpty();
  }

  // Callers of a change the build's own compile fails saw its previous classes; the answer says so.
  @Test
  void failedWritesNote_changedFileTheBuildFails_namesIt_noneOtherwise() {
    assertThat(
            McpText.failedWritesNote(
                new LatheVerifyChange(
                    null, List.of(), List.of(), null, List.of("app/A.java"), List.of())))
        .isEqualTo(
            "%n%nThe build's compile fails app/A.java; its callers were checked against its edited source."
                .formatted());
    assertThat(
            McpText.failedWritesNote(
                new LatheVerifyChange(null, List.of(), List.of(), null, List.of(), List.of())))
        .isEmpty();
  }

  // A generated file left by a deleted source fails until a build: the answer says what clears it,
  // as an edit there would be lost.
  @Test
  void generatedFilesNote_errorInAGeneratedFile_countsItAndNamesTheSync() {
    final var verify =
        verifyOf(
            new LatheDiagnostic(
                ".lathe/app/generated-sources/com/x/Foo__Descriptor.java",
                35,
                89,
                LatheDiagnostic.Severity.ERROR,
                "cannot find symbol"),
            new LatheDiagnostic(
                "app/src/main/java/com/x/Bar.java",
                3,
                4,
                LatheDiagnostic.Severity.ERROR,
                "cannot find symbol"));

    assertThat(text(McpText.verifyChangeResult(verify, McpText.NO_NOTES)))
        .startsWith("2 error(s).")
        .contains(
            "1 error(s) are in generated files, which may be left over from a deleted or changed source; do not edit them, run `%s` to regenerate them."
                .formatted(LatheLayout.SYNC_SCRIPT_COMMAND));
  }

  @Test
  void generatedFilesNote_onlyAWarningThereOrErrorsElsewhere_isEmpty() {
    assertThat(
            McpText.generatedFilesNote(
                verifyOf(
                    new LatheDiagnostic(
                        ".lathe/app/generated-sources/com/x/Foo__Descriptor.java",
                        1,
                        1,
                        LatheDiagnostic.Severity.WARNING,
                        "deprecated"),
                    new LatheDiagnostic(
                        "app/src/main/java/com/x/Bar.java",
                        3,
                        4,
                        LatheDiagnostic.Severity.ERROR,
                        "cannot find symbol"))))
        .isEmpty();
  }

  // Errors only in generated files are not the agent's to fix, and a sync of the dependents alone
  // may miss the module holding them: the one command named is the full sync.
  @Test
  void verifyChangeResult_dependentsAndOnlyGeneratedErrors_namesOnlyTheFullSync() {
    final var generated =
        new LatheDiagnostic(
            ".lathe/app/generated-sources/com/x/Foo__Descriptor.java",
            35,
            89,
            LatheDiagnostic.Severity.ERROR,
            "cannot find symbol");
    final var own =
        new LatheDiagnostic(
            "app/src/main/java/com/x/Bar.java",
            3,
            4,
            LatheDiagnostic.Severity.ERROR,
            "cannot find symbol");

    assertThat(text(McpText.verifyChangeResult(verifyOf(generated), McpText.NO_NOTES)))
        .contains("run `%s` to regenerate them".formatted(LatheLayout.SYNC_SCRIPT_COMMAND))
        .contains(
            "1 module(s) depend on your change (app); regenerate the generated files, then re-check.")
        .doesNotContain("fix the errors")
        .doesNotContain("sync app");
    assertThat(text(McpText.verifyChangeResult(verifyOf(generated, own), McpText.NO_NOTES)))
        .contains("fix the errors and re-check, or build them with");
  }

  private static LatheVerifyChange verifyOf(final LatheDiagnostic... diagnostics) {
    return new LatheVerifyChange(
        null,
        List.of(new LatheModuleDiagnostics("app", List.of(diagnostics))),
        List.of("app"),
        "sync app",
        List.of(),
        List.of());
  }

  @Test
  void verifyHeadline_errorsAndWarnings_leadsWithErrors() {
    assertThat(McpText.verifyHeadline(0, 0, 0, 0))
        .isEqualTo("No errors — the changed files and their callers compile.");
    assertThat(McpText.verifyHeadline(0, 7, 0, 0))
        .isEqualTo(
            "No errors — the changed files and their callers compile; 7 warning(s) in the changed files.");
    assertThat(McpText.verifyHeadline(2, 1, 0, 0))
        .isEqualTo("2 error(s); 1 warning(s) in the changed files.");
    assertThat(McpText.verifyHeadline(3, 0, 1, 0)).isEqualTo("3 error(s).");
  }

  @Test
  void verifyHeadline_namedFileNotChecked_neverSaysEverythingCompiles() {
    assertThat(McpText.verifyHeadline(0, 0, 1, 0))
        .isEqualTo("No errors in what was checked; 1 named file(s) not checked.");
    assertThat(McpText.verifyHeadline(0, 2, 3, 0))
        .isEqualTo(
            "No errors in what was checked; 2 warning(s) in the changed files; 3 named file(s) not checked.");
  }

  // A Kotlin or Groovy caller javac cannot read is not checked: the answer never says everything
  // compiles, names those callers, and does not call the build optional.
  @Test
  void verifyChangeResult_uncheckedKotlinCaller_namesItAndAsksForTheBuild() {
    final String sync = ".lathe/lathe-sync.sh app";
    final String text =
        text(
            McpText.verifyChangeResult(
                new LatheVerifyChange(
                    null,
                    List.of(),
                    List.of("app"),
                    sync,
                    List.of(),
                    List.of("app/src/test/kotlin/com/x/FooTest.kt")),
                McpText.NO_NOTES));

    assertThat(text)
        .startsWith("No errors in what was checked; 1 Kotlin or Groovy caller(s) not checked.")
        .contains(
            "Not checked — 1 Kotlin or Groovy caller(s), which javac cannot read: app/src/test/kotlin/com/x/FooTest.kt; build their modules to check them.")
        .contains("build them to check the callers Lathe could not")
        .doesNotContain("optional");
  }

  @Test
  void verifyHeadline_namedAndCallersNotChecked_namesBoth() {
    assertThat(McpText.verifyHeadline(0, 0, 1, 2))
        .isEqualTo(
            "No errors in what was checked; 1 named file(s) and 2 Kotlin or Groovy caller(s) not checked.");
    assertThat(McpText.verifyHeadline(1, 0, 0, 2)).isEqualTo("1 error(s).");
  }

  @Test
  void uncheckedCallersNote_noneUnchecked_isEmpty() {
    assertThat(
            McpText.uncheckedCallersNote(
                new LatheVerifyChange(null, List.of(), List.of(), null, List.of(), List.of())))
        .isEmpty();
  }

  // A reactor file carries no tag (most answers are reactor code); anything else says where it is.
  @Test
  void locationLine_reactorAndExternal_oneGrepStyleLineTaggedOnlyOutsideTheReactor() {

    assertThat(
            McpText.locationLine(
                new LatheLocation(
                    "file:///ws/app/src/main/java/App.java",
                    "app/src/main/java/App.java",
                    411,
                    8,
                    LatheLocation.Origin.REACTOR,
                    "client.connect();")))
        .isEqualTo("app/src/main/java/App.java:412:9: client.connect();");
    assertThat(
            McpText.locationLine(
                new LatheLocation(
                    "jar:file:///repo/lib-sources.jar!/Lib.java",
                    "jar:file:///repo/lib-sources.jar!/Lib.java",
                    411,
                    8,
                    LatheLocation.Origin.EXTERNAL,
                    "void connect() {")))
        .isEqualTo("jar:file:///repo/lib-sources.jar!/Lib.java:412:9 [EXTERNAL]: void connect() {");
  }

  // Without the module graph (its manifest missing, say) a search saw one module: the answer drops
  // the grep advice and says what the sync fixes. A build-file change needs a sync too, but leaves
  // the search whole.
  @Test
  void
      referencesResult_moduleGraphMissingOrBuildFilesChanged_dropsTheGrepAdviceOnlyWithoutTheGraph() {
    final var use =
        new LatheLocation(
            "file:///w/app/App.java", "app/App.java", 3, 4, LatheLocation.Origin.REACTOR, "run();");
    final var noGraph =
        new LatheNotes(
            List.of(),
            List.of(".lathe/workspace.json is missing"),
            true,
            List.of(),
            false,
            List.of());
    final var buildFilesChanged =
        new LatheNotes(
            List.of(),
            List.of("build files changed — run `.lathe/lathe-sync.sh`"),
            false,
            List.of(),
            false,
            List.of());

    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(1, false, uses(use), 0, true, LatheOutside.NONE), noGraph)))
        .doesNotContain("no need to re-verify")
        .endsWith("Sync required: .lathe/workspace.json is missing");
    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(1, false, uses(use), 0, true, LatheOutside.NONE),
                    buildFilesChanged)))
        .contains("no need to re-verify with grep.")
        .endsWith("Sync required: build files changed — run `.lathe/lathe-sync.sh`");
  }

  // Lathe reads no Kotlin or Groovy: where there is some, an answer about uses no longer says grep
  // is needless and names each language's modules to check: an empty one, verify_change's, deferred
  // too, and the callers in a call hierarchy, though not its callees.
  @Test
  void referencesResult_workspaceWithKotlinOrGroovy_namesItsModulesInsteadOfTheGrepAdvice() {
    final var use =
        new LatheLocation(
            "file:///w/app/App.java", "app/App.java", 3, 4, LatheLocation.Origin.REACTOR, "run();");
    final var withKotlin = withUnread(new UnreadSources("Kotlin", List.of("app-kotlin")));
    final String kotlinLine =
        "Kotlin sources in app-kotlin are not searched; check them with grep.";
    final var withGroovyToo =
        withUnread(
            new UnreadSources("Kotlin", List.of("app-kotlin")),
            new UnreadSources("Groovy", List.of("specs", "app-kotlin")));

    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(1, false, uses(use), 0, true, LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .endsWith("no need to re-verify with grep.")
        .doesNotContain("Kotlin");
    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(1, false, uses(use), 0, true, LatheOutside.NONE),
                    withKotlin)))
        .endsWith(kotlinLine)
        .doesNotContain("no need to re-verify");
    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(0, false, List.of(), 0, true, LatheOutside.NONE),
                    withKotlin)))
        .isEqualTo(
            "No uses: the symbol is declared, and no Java code in the project uses it; %s.%n%n%s"
                .formatted(McpText.NO_FRAMEWORK_USES, kotlinLine));
    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(1, false, uses(use), 0, true, LatheOutside.NONE),
                    withGroovyToo)))
        .endsWith(
            "Kotlin sources in app-kotlin and Groovy sources in specs, app-kotlin are not searched; check them with grep.")
        .doesNotContain("no need to re-verify");
    assertThat(
            text(
                McpText.verifyChangeResult(
                    new LatheVerifyChange(null, List.of(), List.of(), null, List.of(), List.of()),
                    withKotlin)))
        .endsWith(kotlinLine);
    assertThat(
            text(
                McpText.verifyChangeResult(
                    new LatheVerifyChange(
                        ReconcileOutcome.DeferReason.OTHER_SERVER_WRITING,
                        List.of(),
                        List.of(),
                        null,
                        List.of(),
                        List.of()),
                    withKotlin)))
        .endsWith(kotlinLine);
    final var caller = new LatheCall("run", location("app/App.java", 12, "shop.sell(1);"));
    assertThat(
            text(
                McpText.callHierarchyResult(
                    new LatheCallHierarchy(true, 1, 1, false, List.of(caller)),
                    SymbolScope.REACTOR,
                    withKotlin)))
        .as("its callers may be in Kotlin")
        .endsWith(kotlinLine);
    assertThat(
            text(
                McpText.callHierarchyResult(
                    new LatheCallHierarchy(false, 1, 1, false, List.of(caller)),
                    SymbolScope.REACTOR,
                    withKotlin)))
        .as("its callees are on the classpath")
        .doesNotContain("Kotlin");
  }

  // Two uses on one line are two rows the column tells apart, not one row printed twice.
  @Test
  void referencesResult_twoHitsOnOneLine_rowsDifferByColumn() {
    final var first =
        new LatheLocation(
            "file:///w/app/App.java",
            "app/App.java",
            11,
            4,
            LatheLocation.Origin.REACTOR,
            "sell(sell(1));");
    final var second =
        new LatheLocation(
            "file:///w/app/App.java",
            "app/App.java",
            11,
            9,
            LatheLocation.Origin.REACTOR,
            "sell(sell(1));");

    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(2, false, uses(first, second), 0, true, LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .startsWith(
            lines(
                "2 reference(s):",
                "app/App.java:12:5: sell(sell(1));",
                "app/App.java:12:10: sell(sell(1));"));
  }

  // A capped list says how many there are in all; an empty one says none, without the authority. A
  // field's use says after its position whether it reads or writes the field.
  @Test
  void referencesAndImplementationsResult_cappedListAndEmpty_headerLinesThenAuthority_orNone() {
    final var call = location("app/App.java", 12, "shop.sell(1);");
    final var dependency =
        location("lib/Lib.java", 3, LatheLocation.Origin.EXTERNAL, "void sell(int n) {");
    final var written = location("app/App.java", 14, "shop.sold = 1;");
    final var read = location("app/App.java", 15, "return shop.sold;");

    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(
                        5,
                        true,
                        List.of(
                            new LatheReference(call, LatheReference.Access.OTHER),
                            new LatheReference(dependency, LatheReference.Access.OTHER),
                            new LatheReference(written, LatheReference.Access.WRITE),
                            new LatheReference(read, LatheReference.Access.READ)),
                        0,
                        true,
                        LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .startsWith(
            lines(
                "5 references (showing first 4):",
                "app/App.java:12:1: shop.sell(1);",
                "lib/Lib.java:3:1 [EXTERNAL]: void sell(int n) {",
                "app/App.java:14:1 [write]: shop.sold = 1;",
                "app/App.java:15:1 [read]: return shop.sold;",
                "",
                "All javac-resolved references"));
    assertThat(
            text(
                McpText.implementationsResult(
                    new LatheImplementations(1, false, List.of(call)), McpText.NO_NOTES)))
        .startsWith(
            lines(
                "1 implementation(s):",
                "app/App.java:12:1: shop.sell(1);",
                "",
                "All javac-resolved implementers"));
    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(0, false, List.of(), 0, true, LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .isEqualTo(
            "No uses: the symbol is declared, and no Java code in the project uses it; %s."
                .formatted(McpText.NO_FRAMEWORK_USES));
  }

  // MC-101: an unused symbol is told from a position that names none, where an agent could take a
  // used symbol for dead code.
  @Test
  void referencesResult_noUsesOrNoSymbol_saysWhich() {
    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(0, false, List.of(), 0, true, LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .startsWith("No uses: the symbol is declared");
    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(0, false, List.of(), 0, false, LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .isEqualTo("No symbol at that position.");
  }

  // MC-93: an access filter that left out every use (a method's calls are neither reads nor
  // writes) says the symbol has uses, never that it has none.
  @Test
  void referencesResult_accessFilterLeftOutEveryUse_saysHowManyUsesThereAre() {
    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(0, false, List.of(), 3, true, LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .startsWith("No references with that access found. 3 other use(s) are listed when")
        .doesNotContain("No uses");
  }

  // The places where the old name is still text are listed for the agent to decide, never edited,
  // then the files no synced module compiles that name it, then what generated source still uses.
  @Test
  void renameResult_editsMentionsAndGenerated_filesThenWhatToReview_orNothingToRename() {
    final var rename =
        new LatheRename(
            "total",
            3,
            List.of(
                new LatheFileEdit(
                    "file:///w/app/Shop.java", "app/Shop.java", LatheLocation.Origin.REACTOR, 2),
                new LatheFileEdit(
                    "file:///w/gen/ShopView.java",
                    "gen/ShopView.java",
                    LatheLocation.Origin.GENERATED,
                    1)),
            List.of(location("app/Shop.java", 7, "// the count of items")),
            4,
            new LatheOutside(List.of(location("it/ShopIT.java", 12, "shop.count();")), 1),
            List.of(location("gen/ShopModel_.java", 5, "shop.count();")),
            2,
            List.of("app/Shop.java"));

    final String text = text(McpText.renameResult(rename, McpText.NO_NOTES));

    assertThat(text)
        .startsWith(
            lines(
                "Renamed to total: 3 edit(s) across 2 file(s):",
                "  app/Shop.java — 2 edit(s)",
                "  gen/ShopView.java [GENERATED] — 1 edit(s)"))
        .contains(
            lines(
                "",
                "Formatted the renamed lines with the project's formatter in: app/Shop.java",
                "",
                "Not renamed — review:"))
        .endsWith(
            lines(
                "Not renamed — review: the old name is still text in 4 place(s) (showing first 1):",
                "app/Shop.java:7:1: // the count of items",
                "",
                "Not checked — 1 Java file(s) outside every synced source root name it:",
                "it/ShopIT.java:12:1: shop.count();",
                "",
                "Left to the generator — 2 place(s) in generated source still use the old name until it regenerates them (showing first 1):",
                "gen/ShopModel_.java:5:1: shop.count();",
                "verify_change reports them until they are regenerated."));
    assertThat(
            text(
                McpText.renameResult(
                    new LatheRename(
                        "total",
                        0,
                        List.of(),
                        List.of(),
                        0,
                        LatheOutside.NONE,
                        List.of(),
                        0,
                        List.of()),
                    McpText.NO_NOTES)))
        .isEqualTo("No references to rename.");
  }

  // A Java file no synced module compiles is one no search read: the answer lists it and leaves out
  // the advice that grep is not needed.
  @Test
  void referencesResult_fileOutsideEverySourceRoot_listsItWithoutTheGrepAdvice() {
    final var use =
        new LatheLocation(
            "file:///w/app/App.java", "app/App.java", 3, 4, LatheLocation.Origin.REACTOR, "run();");
    final var outside =
        new LatheOutside(List.of(location("plugin/Task.java", 9, "Json.toJson(spec);")), 3);

    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(1, false, uses(use), 0, true, outside), McpText.NO_NOTES)))
        .doesNotContain("no need to re-verify")
        .endsWith(
            lines(
                "same-named but unrelated symbols are already excluded.",
                "",
                "Not checked — 3 Java file(s) outside every synced source root name it (showing first 1):",
                "plugin/Task.java:9:1: Json.toJson(spec);"));
    assertThat(
            text(
                McpText.referencesResult(
                    new LatheReferences(0, false, List.of(), 0, true, outside), McpText.NO_NOTES)))
        .startsWith(
            "No uses: the symbol is declared, and no Java code in the synced modules uses it")
        .contains("Not checked — 3 Java file(s) outside every synced source root name it");
  }

  @Test
  void analyzeResult_fileOutsideEverySourceRoot_listsItAfterTheCounts() {
    final var outside =
        new LatheOutside(List.of(location("plugin/Task.java", 9, "Json.toJson(spec);")), 1);

    assertThat(
            text(
                McpText.analyzeResult(
                    new LatheChangeImpact(
                        "String toJson(Object value)",
                        Family.METHOD,
                        List.of(),
                        List.of(),
                        0,
                        List.of(),
                        0,
                        2,
                        0,
                        List.of("core"),
                        List.of(),
                        outside),
                    McpText.NO_NOTES)))
        .endsWith(
            lines(
                "overridden by: none",
                "",
                "Not checked — 1 Java file(s) outside every synced source root name it:",
                "plugin/Task.java:9:1: Json.toJson(spec);"));
  }

  // Outgoing entries are call sites; an empty reactor-only answer points at scope=all.
  @Test
  void callHierarchyResult_incomingOutgoingAndEmpty_arrowLinesOrWhatTheScopeLeftOut() {
    final var caller = new LatheCall("run", location("app/App.java", 12, "shop.sell(1);"));
    final var callee = new LatheCall("total", location("app/Shop.java", 9, "return total();"));

    assertThat(
            text(
                McpText.callHierarchyResult(
                    new LatheCallHierarchy(true, 1, 3, true, List.of(caller)),
                    SymbolScope.REACTOR,
                    McpText.NO_NOTES)))
        .isEqualTo(
            lines("3 callers (showing first 1):", "← run  app/App.java:12:1: shop.sell(1);"));
    assertThat(
            text(
                McpText.callHierarchyResult(
                    new LatheCallHierarchy(false, 1, 1, false, List.of(callee)),
                    SymbolScope.ALL,
                    McpText.NO_NOTES)))
        .isEqualTo(lines("1 call(s):", "→ total  app/Shop.java:9:1: return total();"));
    assertThat(
            text(
                McpText.callHierarchyResult(
                    new LatheCallHierarchy(false, 1, 0, false, List.of()),
                    SymbolScope.REACTOR,
                    McpText.NO_NOTES)))
        .isEqualTo(
            "No callees in the reactor; scope=all includes calls into the JDK and dependencies.");
    assertThat(
            text(
                McpText.callHierarchyResult(
                    new LatheCallHierarchy(false, 1, 0, false, List.of()),
                    SymbolScope.ALL,
                    McpText.NO_NOTES)))
        .isEqualTo("No calls found.");
    assertThat(
            text(
                McpText.callHierarchyResult(
                    new LatheCallHierarchy(true, 1, 0, false, List.of()),
                    SymbolScope.REACTOR,
                    McpText.NO_NOTES)))
        .isEqualTo("No callers found.");
  }

  // MC-50: each level indented under the call it came from; a method expanded elsewhere says so;
  // a capped tree counts every call it shows, at every level.
  @Test
  void callHierarchyResult_depth3_levelsIndentedRepeatMarkedCapCountsEveryLevel() {
    final var main = new LatheCall("main", location("app/Main.java", 9, "route();"));
    final var route =
        new LatheCall("route", location("app/Service.java", 5, "handle();"), List.of(main), false);
    final var again =
        new LatheCall("route", location("app/Service.java", 5, "handle();"), List.of(), true);
    final var handle =
        new LatheCall(
            "handle",
            location("app/Service.java", 4, "store.save();"),
            List.of(route, again),
            false);

    assertThat(
            text(
                McpText.callHierarchyResult(
                    new LatheCallHierarchy(true, 3, 4, false, List.of(handle)),
                    SymbolScope.REACTOR,
                    McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "4 caller(s) over 3 levels:",
                "← handle  app/Service.java:4:1: store.save();",
                "  ← route  app/Service.java:5:1: handle();",
                "    ← main  app/Main.java:9:1: route();",
                "  ← route  app/Service.java:5:1: handle();  (its callers are listed elsewhere in this answer)"));
    assertThat(
            text(
                McpText.callHierarchyResult(
                    new LatheCallHierarchy(true, 3, 9, true, List.of(handle)),
                    SymbolScope.REACTOR,
                    McpText.NO_NOTES)))
        .startsWith("9 callers over 3 levels (showing first 4):");
  }

  @Test
  void searchResult_symbolsAndNoMatch_oneLineEachWithItsContainer_orTheQuery() {
    final var symbols =
        List.of(
            new LatheSymbol(
                "Shop", "class", "com.example", location("app/Shop.java", 3, "class Shop {")),
            new LatheSymbol("sell", "method", "", location("app/Shop.java", 8, "int sell() {")));

    assertThat(text(McpText.searchResult("S", SymbolScope.ALL, symbols, McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "2 symbol(s):",
                "Shop (class) — com.example  app/Shop.java:3:1",
                "sell (method)  app/Shop.java:8:1"));
    assertThat(text(McpText.searchResult("Cart", SymbolScope.ALL, List.of(), McpText.NO_NOTES)))
        .isEqualTo(
            "No symbols matching 'Cart'. search_symbols finds types only; for a method or field,"
                + " run outline on its type.");
    assertThat(
            text(
                McpText.searchResult("Duration", SymbolScope.REACTOR, List.of(), McpText.NO_NOTES)))
        .as("a reactor-only miss may be a JDK or dependency type")
        .contains("scope all also finds the JDK's and dependencies'");
  }

  // A type from a dependency without sources names its dependency where a file would be.
  @Test
  void searchResult_typeFromADependencyWithoutSources_namesTheDependency() {
    final var symbols =
        List.of(new LatheSymbol("DataSource", "Class", "com.db", null, "com.db:driver:1.0"));

    assertThat(text(McpText.searchResult("Data", SymbolScope.ALL, symbols, McpText.NO_NOTES)))
        .isEqualTo(
            lines("1 symbol(s):", "DataSource (Class) — com.db  com.db:driver:1.0, no sources"));
  }

  // A run that reported no test says how the JVM ended instead of a PASS over nothing.
  @Test
  void testRunResult_blockedNothingRanFailedAndPassed_eachSaysWhatHappened() {
    assertThat(
            text(
                McpText.testRunResult(
                    testRun(false, List.of("no runner jar", "not captured"), 0, 0, 0, List.of()),
                    McpText.NO_NOTES)))
        .isEqualTo("Test run blocked: no runner jar; not captured");
    assertThat(
            text(
                McpText.testRunResult(
                    new LatheTestRun(
                        true,
                        List.of(),
                        List.of("com.example.ShopTest"),
                        0,
                        0,
                        0,
                        0,
                        List.of(),
                        1,
                        List.of("Error: could not find the main class"),
                        List.of(),
                        false),
                    McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "No test ran (exit 1)",
                "Ran: com.example.ShopTest",
                "    | Error: could not find the main class"));
    assertThat(
            text(
                McpText.testRunResult(
                    testRun(
                        true,
                        List.of(),
                        1,
                        1,
                        1,
                        List.of(
                            new LatheTestFailure(
                                "ShopTest.sell",
                                "expected 2 but was 1",
                                14,
                                List.of(
                                    new LatheFailureTrace.Frame("app/src/Till.java", 7, "close")),
                                List.of(
                                    new LatheFailureTrace(
                                        "caused by",
                                        "java.io.IOException: shut",
                                        List.of(
                                            new LatheFailureTrace.Frame(
                                                "app/src/Door.java", 3, "open")))),
                                List.of("at ShopTest.sell")))),
                    McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "FAIL — 1 passed, 1 failed, 1 skipped",
                "Ran: com.example.ShopTest",
                "  ShopTest.sell:14 — expected 2 but was 1",
                "    at app/src/Till.java:7 close",
                "    caused by: java.io.IOException: shut",
                "    at app/src/Door.java:3 open",
                "    | at ShopTest.sell",
                "Note: classes from the last build"));
    assertThat(
            text(
                McpText.testRunResult(
                    testRun(true, List.of(), 2, 0, 0, List.of()), McpText.NO_NOTES)))
        .startsWith(lines("PASS — 2 passed, 0 failed, 0 skipped", "Ran: com.example.ShopTest"));
  }

  // PASS only when every module's tests ran to the end; a module without tests takes nothing away.
  @Test
  void moduleTestsResult_everyOutcome_verdictThenAModuleALine() {
    final var pass = new LatheModuleTests("core", true, moduleRun(true, 3, 0, 1, 0), List.of());
    final var none = new LatheModuleTests("api", false, moduleRun(false, 0, 0, 0, -1), List.of());
    final var blocked = new LatheModuleTests("app", true, moduleRun(false, 0, 0, 0, -1), List.of());
    final var empty =
        new LatheModuleTests("", true, moduleRun(true, 0, 0, 0, 0), List.of("its Kotlin tests"));
    final var crashed = new LatheModuleTests("web", true, moduleRun(true, 2, 0, 0, 134), List.of());
    final var failing = new LatheModuleTests("db", true, moduleRun(true, 1, 1, 0, 1), List.of());
    final var unexplained =
        new LatheModuleTests("arch", true, moduleRun(true, 2, 0, 0, 1), List.of());
    final var diedFailing =
        new LatheModuleTests("cli", true, moduleRun(true, 20, 1, 0, 137), List.of());

    assertThat(text(McpText.moduleTestsResult(List.of(pass, none), McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "PASS — 2 module(s): 3 passed, 0 failed, 1 skipped",
                "  core  PASS: 3 passed, 0 failed, 1 skipped",
                "  api  no tests"));
    assertThat(
            text(
                McpText.moduleTestsResult(
                    List.of(pass, blocked, empty, crashed), McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "INCOMPLETE — 4 module(s): 5 passed, 0 failed, 1 skipped; not every test ran in 3 module(s)",
                "  core  PASS: 3 passed, 0 failed, 1 skipped",
                "  app  NOT RUN: not captured",
                "  .  no test found",
                "    not covered, run with the build: its Kotlin tests",
                "  web  STOPPED EARLY (exit 134): 2 passed, 0 failed, 0 skipped"));
    assertThat(text(McpText.moduleTestsResult(List.of(failing, blocked), McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "FAIL — 2 module(s): 1 passed, 1 failed, 0 skipped; not every test ran in 1 module(s)",
                "  db  FAIL: 1 passed, 1 failed, 0 skipped",
                "  app  NOT RUN: not captured",
                "  com.example.T#t0:7 — boom",
                "    | printed"));
    assertThat(text(McpText.moduleTestsResult(List.of(diedFailing), McpText.NO_NOTES)))
        .startsWith(
            lines(
                "FAIL — 1 module(s): 20 passed, 1 failed, 0 skipped; not every test ran in 1 module(s)",
                "  cli  STOPPED EARLY (exit 137): 20 passed, 1 failed, 0 skipped"));
    assertThat(text(McpText.moduleTestsResult(List.of(none), McpText.NO_NOTES)))
        .startsWith("NO TESTS — ");
    assertThat(text(McpText.moduleTestsResult(List.of(unexplained), McpText.NO_NOTES)))
        .startsWith("INCOMPLETE — ");
    assertThat(text(McpText.testRunResult(unexplained.run(), McpText.NO_NOTES)))
        .startsWith("STOPPED EARLY (exit 1) — 2 passed");
  }

  // Many failures: the first with their output, more by name, the rest counted.
  @Test
  void moduleTestsResult_manyFailures_limitsWhatIsPrinted() {
    final String text =
        text(
            McpText.moduleTestsResult(
                List.of(new LatheModuleTests("db", true, moduleRun(true, 0, 53, 0, 1), List.of())),
                McpText.NO_NOTES));

    assertThat(text.lines().filter(line -> line.contains("| printed"))).hasSize(10);
    assertThat(text.lines().filter(line -> line.contains("com.example.T#"))).hasSize(50);
    assertThat(text).endsWith("  and 3 more");
  }

  private static LatheTestRun moduleRun(
      final boolean launched,
      final int passed,
      final int failed,
      final int skipped,
      final int exitCode) {
    return new LatheTestRun(
        launched,
        launched ? List.of() : List.of("not captured"),
        List.of("module"),
        passed + failed + skipped,
        passed,
        failed,
        skipped,
        IntStream.range(0, failed)
            .mapToObj(
                i ->
                    new LatheTestFailure(
                        "com.example.T#t%d".formatted(i),
                        "boom",
                        7,
                        List.of(),
                        List.of(),
                        List.of("printed")))
            .toList(),
        exitCode,
        List.of(),
        List.of(),
        launched && exitCode <= 1);
  }

  // A run no engine found a test in exits 0 with nothing printed: the launch's notes say why.
  @Test
  void testRunResult_noTestRanWithNotes_listsTheNotes() {
    assertThat(
            text(
                McpText.testRunResult(
                    new LatheTestRun(
                        true,
                        List.of(),
                        List.of("com.example.ShopTest"),
                        0,
                        0,
                        0,
                        0,
                        List.of(),
                        0,
                        List.of(),
                        List.of("JUnit 4 tests need the JUnit Vintage engine"),
                        true),
                    McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "No test ran (exit 0)",
                "Ran: com.example.ShopTest",
                "Note: JUnit 4 tests need the JUnit Vintage engine"));
  }

  // A method's family both ways: what it overrides by name, what overrides it, and apart what
  // redeclares it abstract. A type lists its subtypes; a field, or no symbol, has no family line.
  @Test
  void analyzeResult_impactAndNoSymbol_everyFieldOnItsLine_noneWhereEmpty() {
    final var base = location("app/Base.java", 4, "abstract int sell(int count);");
    final var override = location("app/Shop.java", 8, "int sell(int count) {");
    final var redeclaration = location("app/Store.java", 3, "int sell(int count);");

    assertThat(
            text(
                McpText.analyzeResult(
                    new LatheChangeImpact(
                        "int sell(int count)",
                        Family.METHOD,
                        List.of("app.Seller#sell(int)"),
                        List.of(base, override),
                        5,
                        List.of(redeclaration),
                        1,
                        4,
                        2,
                        List.of("app", "core"),
                        List.of("ShopTest"),
                        LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "int sell(int count)",
                "references: 4 production, 2 test",
                "affected modules: app, core",
                "tests referencing it: ShopTest",
                "overrides: app.Seller#sell(int)",
                "overridden by: 5 (showing first 2)",
                "app/Base.java:4:1: abstract int sell(int count);",
                "app/Shop.java:8:1: int sell(int count) {",
                "redeclared by: 1",
                "app/Store.java:3:1: int sell(int count);"));
    assertThat(
            text(
                McpText.analyzeResult(
                    new LatheChangeImpact(
                        "",
                        Family.NONE,
                        List.of(),
                        List.of(),
                        0,
                        List.of(),
                        0,
                        0,
                        0,
                        List.of(),
                        List.of(),
                        LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "(no symbol at that position)",
                "references: 0 production, 0 test",
                "affected modules: none",
                "tests referencing it: none"));
    assertThat(
            text(
                McpText.analyzeResult(
                    new LatheChangeImpact(
                        "class Shop",
                        Family.TYPE,
                        List.of(),
                        List.of(location("app/BigShop.java", 2, "class BigShop extends Shop {")),
                        1,
                        List.of(),
                        0,
                        3,
                        0,
                        List.of("app"),
                        List.of(),
                        LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "class Shop",
                "references: 3 production, 0 test",
                "affected modules: app",
                "tests referencing it: none",
                "subtypes: 1",
                "app/BigShop.java:2:1: class BigShop extends Shop {"));
  }

  // An unused symbol may still be used where javac does not look; the answer says so without
  // naming any framework's rules (FR-036). A used symbol, or no symbol, has no such line.
  @Test
  void analyzeResult_noReferences_saysJavacSeesNoFrameworkUses() {
    assertThat(
            text(
                McpText.analyzeResult(
                    new LatheChangeImpact(
                        "String city",
                        Family.NONE,
                        List.of(),
                        List.of(),
                        0,
                        List.of(),
                        0,
                        0,
                        0,
                        List.of(),
                        List.of(),
                        LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .isEqualTo(
            lines(
                "String city",
                "references: 0 production, 0 test",
                "affected modules: none",
                "tests referencing it: none",
                "no Java references: %s".formatted(McpText.NO_FRAMEWORK_USES)));
    assertThat(
            text(
                McpText.analyzeResult(
                    new LatheChangeImpact(
                        "String city",
                        Family.NONE,
                        List.of(),
                        List.of(),
                        0,
                        List.of(),
                        0,
                        0,
                        1,
                        List.of("app"),
                        List.of("OwnerTest"),
                        LatheOutside.NONE),
                    McpText.NO_NOTES)))
        .doesNotContain("no Java references");
  }

  // Never "compiles cleanly": a file no module checked says so, and a clean one says no problems.
  @Test
  void diagnosticsText_notCheckedCleanAndDiagnostics_saysWhichWithOneLinePerDiagnostic() {
    final Path file = tmp.resolve("Shop.java");
    final var error =
        diagnostic(
            new Range(new Position(4, 9), new Position(4, 12)),
            "cannot find symbol",
            DiagnosticSeverity.Error,
            "javac");
    final var warning =
        diagnostic(
            new Range(new Position(0, 0), new Position(0, 1)),
            "unchecked call",
            DiagnosticSeverity.Warning,
            "javac");

    assertThat(
            McpText.diagnosticsText(
                file, List.of(error), LatheNotes.ofNotChecked(List.of("Shop.java: no module"))))
        .isEqualTo("Shop.java was not checked.");
    assertThat(McpText.diagnosticsText(file, List.of(), McpText.NO_NOTES))
        .isEqualTo("No errors or warnings in Shop.java.");
    assertThat(McpText.diagnosticsText(file, List.of(error, warning), McpText.NO_NOTES))
        .isEqualTo(
            lines(
                "2 diagnostic(s) in Shop.java:",
                "  Error [5:10] cannot find symbol",
                "  Warning [1:1] unchecked call"));
  }

  // The engine's lines are 0-based like every position; the agent reads them 1-based.
  @Test
  void formatResult_oneLineOrASpanOrNothing_linesAsTheAgentReadsThem() {
    final Path file = tmp.resolve("Shop.java");

    assertThat(
            text(
                McpText.formatResult(
                    file, new LatheFormat("app/Shop.java", 5, 7), McpText.NO_NOTES)))
        .isEqualTo("Formatted app/Shop.java: lines 6–8 changed.");
    assertThat(
            text(
                McpText.formatResult(
                    file, new LatheFormat("app/Shop.java", 0, 0), McpText.NO_NOTES)))
        .isEqualTo("Formatted app/Shop.java: line 1 changed.");
    assertThat(text(McpText.formatResult(file, null, McpText.NO_NOTES)))
        .isEqualTo("Shop.java was already formatted.");
  }

  private static LatheOutlineItem outlineItem(
      final String kind, final String name, final int depth, final int line, final String code) {
    return new LatheOutlineItem(kind, name, depth, location("app/Shop.java", line, code));
  }

  private static List<LatheReference> uses(final LatheLocation... locations) {
    return Arrays.stream(locations)
        .map(location -> new LatheReference(location, LatheReference.Access.OTHER))
        .toList();
  }

  private static String lines(final String... lines) {
    return String.join(System.lineSeparator(), lines);
  }

  private static LatheTestRun testRun(
      final boolean launched,
      final List<String> blockedReasons,
      final int passed,
      final int failed,
      final int skipped,
      final List<LatheTestFailure> failures) {
    return new LatheTestRun(
        launched,
        blockedReasons,
        launched ? List.of("com.example.ShopTest") : List.of(),
        passed + failed + skipped,
        passed,
        failed,
        skipped,
        failures,
        failed == 0 ? 0 : 1,
        List.of(),
        launched ? List.of("classes from the last build") : List.of(),
        launched);
  }

  private static LatheDiagnostic diagnostic(
      final Range range,
      final String message,
      final DiagnosticSeverity severity,
      final String source) {
    return LatheDiagnostic.of("Shop.java", new Diagnostic(range, message, severity, source));
  }

  private static LatheNotes withUnread(final UnreadSources... unread) {
    return new LatheNotes(List.of(), List.of(), false, List.of(), false, List.of(unread));
  }
}
