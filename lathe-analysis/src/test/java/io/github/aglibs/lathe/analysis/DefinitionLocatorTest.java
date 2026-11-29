package io.github.aglibs.lathe.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.source.util.TreePath;
import io.github.aglibs.lathe.analysis.testing.SampleFixture;
import io.github.aglibs.lathe.analysis.testing.TempSourceCompiler;
import io.github.aglibs.lathe.analysis.testing.TestJavac;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DefinitionLocatorTest extends SampleFixture {
  @ParameterizedTest
  @CsvSource({
    "new Box<String>(42), Box(int value)",
    "new Box<>(\"text\"), Box(String value)",
    "new Test.Box<String>(42), Box(int value)",
    "new Box<String>(\"anonymous\") {}, Box(String value)"
  })
  void definition_constructorCall_returnsInvokedOverload(
      final String invocation, final String declaration) {
    final String source =
        """
        class Test {
          static class Box<T> {
            Box(int value) {}
            Box(String value) {}
          }
          Object value = %s;
        }
        """
            .formatted(invocation);
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, source, 1, CompileMode.OPEN);
      final var request =
          new SourceFeatureRequest(
              TempSourceCompiler.TEST_URI,
              source,
              1,
              posOf(source, invocation, "Box"),
              List.of(),
              LibrarySources.none());

      assertThat(session.navigation().definition(request))
          .singleElement()
          .satisfies(
              location -> {
                assertThat(location.getUri()).endsWith("/Test.java");
                assertThat(location.getRange().getStart())
                    .isEqualTo(posOf(source, declaration, "Box"));
              });
    }
  }

  // EG-124: a package segment of a qualified name is no definition of the type it goes on to.
  @Test
  void definition_packageSegmentOfQualifiedName_none_typeNameItsDeclaration() {
    final String source =
        """
        package p;
        class Test {
          p.Test self;
        }
        """;
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, source, 1, CompileMode.OPEN);

      assertThat(session.navigation().definition(at(source, posOf(source, "p.Test", "p"))))
          .isEmpty();
      assertThat(session.navigation().definition(at(source, posOf(source, "p.Test", "Test"))))
          .singleElement()
          .satisfies(
              location ->
                  assertThat(location.getRange().getStart())
                      .isEqualTo(posOf(source, "class Test", "Test")));
    }
  }

  private static SourceFeatureRequest at(final String source, final Position position) {
    return new SourceFeatureRequest(
        TempSourceCompiler.TEST_URI, source, 1, position, List.of(), LibrarySources.none());
  }

  private static final String MISMATCHED_CALL_SOURCE =
      """
      class Test {
        static class Box {
          Box(int value) {}
          Box(String value) {}
        }
        static class Gen<T> {
          Gen(T value) {}
          Gen(int first, int second) {}
        }
        void solo(String text) {}
        void greet(int count) {}
        void greet(String text, int count) {}
        void calls() {
          solo(42);
          greet();
          this.greet(true);
          greet(7);
          missing(1);
          Object box = new Box(true);
          Object gen = new Gen<>("x") {};
        }
      }
      """;

  // A call whose arguments match no overload, as after a refactoring changed the parameters: javac
  // resolves no method, so definition offers every method the call can name. A call that resolves,
  // even through an anonymous class of a generic type, still leads to its one overload.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "solo(42) | solo | void solo(String text) | solo",
        "greet(); | greet | void greet(int count),void greet(String text | greet",
        "this.greet(true) | greet | void greet(int count),void greet(String text | greet",
        "greet(7) | greet | void greet(int count) | greet",
        "new Box(true) | Box | Box(int value),Box(String value) | Box",
        "new Gen<>(\"x\") {} | Gen | Gen(T value) | Gen",
        "missing(1) | missing | | ",
      })
  void definition_mismatchedArguments_returnsEveryNamedOverload(
      final String call, final String token, final String declarations, final String name) {
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, MISMATCHED_CALL_SOURCE, 1, CompileMode.OPEN);
      final var request =
          new SourceFeatureRequest(
              TempSourceCompiler.TEST_URI,
              MISMATCHED_CALL_SOURCE,
              1,
              posOf(MISMATCHED_CALL_SOURCE, call, token),
              List.of(),
              LibrarySources.none());
      final List<Position> expected =
          declarations == null
              ? List.of()
              : Stream.of(declarations.split(","))
                  .map(declaration -> posOf(MISMATCHED_CALL_SOURCE, declaration, name))
                  .toList();

      assertThat(session.navigation().definition(request))
          .extracting(location -> location.getRange().getStart())
          .containsExactlyElementsOf(expected);
    }
  }

  // A call still being typed: javac binds it to an overload anyway, a guess, so definition offers
  // every overload. That is when an argument has an error type (javac's placeholder for missing
  // input, a half-typed argument, an unknown name) or the call has no `)` and took the next
  // statement for its last argument. A call with its arguments typed keeps its one overload. Each
  // call breaks what follows it, so each gets its own source.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "c.greet( | greet | void greet(String name);void greet(String name, int times);void greet() | greet",
        "c.greet( label = \"x\"; | greet | void greet(String name);void greet(String name, int times);void greet() | greet",
        "c.greet( other(); | greet | void greet(String name);void greet(String name, int times);void greet() | greet",
        "c.greet(name. | greet | void greet(String name);void greet(String name, int times);void greet() | greet",
        "c.greet(trim( | greet | void greet(String name);void greet(String name, int times);void greet() | greet",
        "c.greet(unknownThing | greet | void greet(String name);void greet(String name, int times);void greet() | greet",
        "c.greet(name,  other(); | greet | void greet(String name);void greet(String name, int times);void greet() | greet",
        "c.greet(nmae); | greet | void greet(String name);void greet(String name, int times);void greet() | greet",
        "c.pair( | pair | void pair(String a, String b);void pair(int a) | pair",
        "new C( | C | C() {};C(int n) | C",
        "c.solo( | solo | void solo(String s) | solo",
        "c.greet(\"x\", 1  other(); | greet | void greet(String name, int times) | greet",
        "c.greet(\"x\"); | greet | void greet(String name) | greet",
      })
  void definition_callBeingTyped_offersEveryOverloadUnlessArgumentsAreComplete(
      final String call, final String token, final String declarations, final String name) {
    final String source =
        """
        class C {
          C() {}
          C(int n) {}
          void solo(String s) {}
          void greet(String name) {}
          void greet(String name, int times) {}
          void greet() {}
          void pair(String a, String b) {}
          void pair(int a) {}
        }
        class Use {
          String label;
          String name;
          void other() {}
          String trim(String s) { return s; }
          void use(C c) {
            %s
          }
        }
        """
            .formatted(call);
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, source, 1, CompileMode.OPEN);
      final var request =
          new SourceFeatureRequest(
              TempSourceCompiler.TEST_URI,
              source,
              1,
              posOf(source, call, token),
              List.of(),
              LibrarySources.none());

      assertThat(session.navigation().definition(request))
          .extracting(location -> location.getRange().getStart())
          .containsExactlyInAnyOrderElementsOf(
              Stream.of(declarations.split(";"))
                  .map(declaration -> posOf(source, declaration, name))
                  .toList());
    }
  }

  // EG-115: a statically imported call being typed offers every imported overload, as a call to a
  // method of the class does; a complete one only the overload javac binds.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "greet(name,  other(); | void greet(String name);static void greet(String name, int times)",
        "greet(\"x\"); | static void greet(String name)",
      })
  void definition_staticallyImportedCallBeingTyped_offersEveryImportedOverload(
      final String call, final String declarations) {
    final String source =
        """
        package p;
        import static p.C.greet;
        class C {
          static void greet(String name) {}
          static void greet(String name, int times) {}
        }
        class Use {
          String name;
          void other() {}
          void use() {
            %s
          }
        }
        """
            .formatted(call);
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, source, 1, CompileMode.OPEN);
      final var request =
          new SourceFeatureRequest(
              TempSourceCompiler.TEST_URI,
              source,
              1,
              posOf(source, call, "greet"),
              List.of(),
              LibrarySources.none());

      assertThat(session.navigation().definition(request))
          .extracting(location -> location.getRange().getStart())
          .containsExactlyInAnyOrderElementsOf(
              Stream.of(declarations.split(";"))
                  .map(declaration -> posOf(source, declaration, "greet"))
                  .toList());
    }
  }

  // EG-116: a call being typed on a type-variable receiver offers the overloads of its bound, as
  // one
  // on a receiver of a class type does; a complete one only the overload javac binds.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "entity.put(1,  other(); | void put(int key) {};void put(int key, String value)",
        "entity.put(1); | void put(int key) {}",
      })
  void definition_typeVariableReceiverCallBeingTyped_offersTheOverloadsOfItsBound(
      final String call, final String declarations) {
    final String source =
        """
        package p;
        class Base {
          void put(int key) {}
          void put(int key, String value) {}
        }
        class Use {
          void other() {}
          <T extends Base> void use(T entity) {
            %s
          }
        }
        """
            .formatted(call);
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, source, 1, CompileMode.OPEN);
      final var request =
          new SourceFeatureRequest(
              TempSourceCompiler.TEST_URI,
              source,
              1,
              posOf(source, call, "put"),
              List.of(),
              LibrarySources.none());

      assertThat(session.navigation().definition(request))
          .extracting(location -> location.getRange().getStart())
          .containsExactlyInAnyOrderElementsOf(
              Stream.of(declarations.split(";"))
                  .map(declaration -> posOf(source, declaration, "put"))
                  .toList());
    }
  }

  private static final String VAR_SOURCE =
      """
      import java.util.function.Supplier;
      class Test {
        static class Box {
          Box() {}
        }
        void use() {
          var box = new Box();
          var count = 1;
          final Box var = new Box();
          @SuppressWarnings("var") Box tagged = new Box();
          var list = new java.util.ArrayList<String>();
          Supplier<Box> make = Box::new;
        }
      }
      """;

  @Test
  void definition_varKeyword_reachesInferredType() {
    assertThat(varDefinitionAt("var box", "var"))
        .singleElement()
        .satisfies(
            location ->
                assertThat(location.getRange().getStart())
                    .isEqualTo(posOf(VAR_SOURCE, "static class Box", "Box")));
  }

  @Test
  void definition_varWithoutTypeSource_staysOnVariable() {
    // A primitive has no declaration, and the JDK's ArrayList no source here: the variable's own.
    assertThat(varDefinitionAt("var count", "var"))
        .singleElement()
        .satisfies(
            location ->
                assertThat(location.getRange().getStart())
                    .isEqualTo(posOf(VAR_SOURCE, "var count", "count")));
    assertThat(varDefinitionAt("var list", "var"))
        .singleElement()
        .satisfies(
            location ->
                assertThat(location.getRange().getStart())
                    .isEqualTo(posOf(VAR_SOURCE, "var list", "list")));
  }

  @Test
  void definition_wordVarThatIsNoKeyword_isNotTheType() {
    // A variable named `var`, and `var` in an annotation's string, are not the keyword.
    assertThat(varDefinitionAt("final Box var", "var"))
        .singleElement()
        .satisfies(
            location ->
                assertThat(location.getRange().getStart())
                    .isEqualTo(posOf(VAR_SOURCE, "final Box var", "var")));
    assertThat(varDefinitionAt("@SuppressWarnings(\"var\")", "var")).isEmpty();
  }

  @Test
  void definition_constructorReferenceNew_reachesConstructor() {
    assertThat(varDefinitionAt("Box::new", "new"))
        .singleElement()
        .satisfies(
            location ->
                assertThat(location.getRange().getStart())
                    .isEqualTo(posOf(VAR_SOURCE, "Box() {}", "Box")));
  }

  @Test
  void onName_varKeyword_isNoName() {
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, VAR_SOURCE, 1, CompileMode.OPEN);
      assertThat(session.navigation().onName(varRequest(posOf(VAR_SOURCE, "var box", "var"))))
          .isFalse();
      assertThat(session.navigation().onName(varRequest(posOf(VAR_SOURCE, "var box", "box"))))
          .isTrue();
    }
  }

  private static List<Location> varDefinitionAt(final String context, final String token) {
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, VAR_SOURCE, 1, CompileMode.OPEN);
      return session.navigation().definition(varRequest(posOf(VAR_SOURCE, context, token)));
    }
  }

  private static SourceFeatureRequest varRequest(final Position pos) {
    return new SourceFeatureRequest(
        TempSourceCompiler.TEST_URI, VAR_SOURCE, 1, pos, List.of(), LibrarySources.none());
  }

  @ParameterizedTest
  @CsvSource({"Box<Payload> field, Box", "new Box<Payload>(42), Payload"})
  void definition_typeReference_returnsTypeDeclaration(final String context, final String token) {
    final String source =
        """
        class Test {
          static class Payload {}
          static class Box<T> { Box(int value) {} }
          Box<Payload> field = new Box<Payload>(42);
        }
        """;
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, source, 1, CompileMode.OPEN);
      final var request =
          new SourceFeatureRequest(
              TempSourceCompiler.TEST_URI,
              source,
              1,
              posOf(source, context, token),
              List.of(),
              LibrarySources.none());

      assertThat(session.navigation().definition(request))
          .singleElement()
          .satisfies(
              location ->
                  assertThat(location.getRange().getStart())
                      .isEqualTo(posOf(source, "class " + token, token)));
    }
  }

  private static final String JAVADOC_SIGNATURE_SOURCE =
      """
      class Test {
        static class Payload {}
        static class Sub extends Test {}
        /**
         * See {@link Sub#doc()}, {@link #bounded(Payload)}, {@link #pair(int, Payload[])}, {@link Test#take(Test.Payload)} and
         * {@link #take(Payload named)}; wrapped, {@link #pair(int,
         * Payload[] wrapped)}.
         *
         * @see #take(Payload)
         */
        void doc() {}
        void take(Payload payload) {}
        void pair(int count, Payload[] payloads) {}
        <T extends Payload> void bounded(T value) {}
      }
      """;

  // A parameter type (a type variable's erasure too), or the type before '#' (the subtype written
  // for an inherited member), in a Javadoc reference reaches the type; the member's name, a
  // primitive parameter, a parameter
  // type's qualifier or a parameter name still reaches the member, as does a reference wrapped over
  // comment lines, whose signature text no longer matches the source.
  @ParameterizedTest
  @CsvSource({
    "@see #take(Payload), Payload, class Payload, Payload",
    "'{@link #pair(int, Payload[])}', Payload, class Payload, Payload",
    "'{@link Test#take(Test.Payload)}', Payload, class Payload, Payload",
    "@see #take(Payload), take, void take, take",
    "'{@link #pair(int, Payload[])}', int, void pair, pair",
    "(Test.Payload), Test, void take, take",
    "'{@link Test#take(Test.Payload)}', Test, class Test, Test",
    "'{@link Sub#doc()}', Sub, class Sub, Sub",
    "'{@link Sub#doc()}', doc, void doc, doc",
    "'{@link #bounded(Payload)}', Payload, class Payload, Payload",
    "#take(Payload named), named, void take, take",
    "#take(Payload named), Payload, class Payload, Payload",
    "Payload[] wrapped, Payload, void pair, pair"
  })
  void definition_javadocReferenceSignature_reachesTheNameUnderTheCursor(
      final String context, final String token, final String target, final String targetToken) {
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, JAVADOC_SIGNATURE_SOURCE, 1, CompileMode.OPEN);
      final var request =
          new SourceFeatureRequest(
              TempSourceCompiler.TEST_URI,
              JAVADOC_SIGNATURE_SOURCE,
              1,
              posOf(JAVADOC_SIGNATURE_SOURCE, context, token),
              List.of(),
              LibrarySources.none());

      assertThat(session.navigation().definition(request))
          .singleElement()
          .satisfies(
              location ->
                  assertThat(location.getRange().getStart())
                      .isEqualTo(posOf(JAVADOC_SIGNATURE_SOURCE, target, targetToken)));
    }
  }

  private static final String GREETER_SOURCE =
      """
      public class Greeter {
        public static final String DEFAULT_NAME = "world";

        public void greet() {}
      }
      """;

  private static final String ENUM_ARGUMENT_SOURCE =
      """
      import java.util.HashMap;
      import java.util.Map;

      public class EnumArgument {
        enum Status {
          ACTIVE,
          INACTIVE
        }

        public Status getStatus() {
          final var statuses = new HashMap<String, Status>();
          statuses.put("string", Status.ACTIVE);
          return statuses.get("string");
        }
      }
      """;

  private static final String APP_MODULE =
      """
      module com.example.app {
        requires java.base;
      }
      """;

  @Test
  void locate_sameFile_typeReference_returnsDeclaration() {
    // "Status" in return type of getStatus()
    final var location = definitionAt(pathAt("Status getStatus", "Status"));

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Sample.java");
    // "Status" name at 1-based line 23 col 8 = 0-based line 22 col 7
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(22);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(7);
  }

  @Test
  void locate_sameFile_methodReference_returnsDeclaration() {
    // "overloaded" call at line 75 (0-based), col 4
    final var location = definitionAt(75, 4);

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Sample.java");
    // "overloaded" name at 1-based line 63 col 17 = 0-based line 62 col 16
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(62);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(16);
  }

  @Test
  void locate_sameFile_fieldReference_returnsDeclaration() {
    // "name" in "return name" on line 39 (1-based) = 0-based line 38, col 11
    final var location = definitionAt(38, 11);

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Sample.java");
    // "name" field at 1-based line 30 = 0-based line 29, col 23
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(29);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(23);
  }

  @Test
  void locate_sameFile_staticField_returnsDeclaration() {
    // "PREFIX" in "s.startsWith(PREFIX)" on line 84 (1-based) = 0-based line 83, col 34
    final var location = definitionAt(83, 34);

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Sample.java");
    // "PREFIX" field at 1-based line 28 = 0-based line 27, col 30
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(27);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(30);
  }

  @Test
  void locate_sameFile_overloadedMethod_returnsMatchingDeclaration() {
    // "overloaded(42)" on line 77 (1-based) = 0-based line 76, col 4
    final var location = definitionAt(76, 4);

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Sample.java");
    // int overload at 1-based line 67 = 0-based line 66, col 13
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(66);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(13);
  }

  @Test
  void locate_sameFile_genericMethod_returnsDeclaration() {
    // "identity(\"text\")" on line 78 (1-based) = 0-based line 77, col 4
    final var location = definitionAt(77, 4);

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Sample.java");
    // "identity" at 1-based line 71 = 0-based line 70, col 15
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(70);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(15);
  }

  @Test
  void locate_sameFile_constructorCall_returnsDeclaration() {
    // "DocHelper" in "new DocHelper()" on line 143 (1-based) = 0-based line 142, col 25
    final var location = definitionAt(142, 25);

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Sample.java");
    // "DocHelper" class at 1-based line 116 = 0-based line 115, col 22
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(115);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(22);
  }

  @Test
  void locate_sameFile_methodNameInAnnotationValue_notConfused(@TempDir final Path tempDir)
      throws IOException {
    final var source =
        """
        public class Widget {
            @SuppressWarnings("getter")
            public String get() { return ""; }
        }
        """;
    final var sourceFile = tempDir.resolve("Widget.java");
    Files.writeString(sourceFile, source);
    final var parsed = TestJavac.parse(sourceFile);
    final var widgetType = parsed.task().getElements().getTypeElement("Widget");
    final var getMethod =
        widgetType.getEnclosedElements().stream()
            .filter(e -> e.getSimpleName().contentEquals("get"))
            .findFirst()
            .orElseThrow();

    final var location =
        new DefinitionLocator(parsed.parser())
            .locate(getMethod, parsed.trees(), List.of(), sourceFile.toUri().toString(), null);

    assertThat(location).isPresent();
    // line 2 (0-based), col 18: "    public String get()"
    // indexOf("get") wrongly lands inside "getter" in the annotation string on line 1
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(2);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(18);
  }

  @ParameterizedTest
  @ValueSource(strings = {"greet", "<init>"})
  void locate_sameFile_overlayCompilationUnit_returnsRealWorkspaceFile(
      final String member, @TempDir final Path tempDir) throws IOException {
    // The compiler parses an open buffer from its temp overlay copy, so the attributed compilation
    // unit's source file is that overlay path. Definition must resolve to the real workspace file
    // under the source roots, never the detached overlay copy.
    final var realRoot = tempDir.resolve("real");
    Files.createDirectories(realRoot);
    final var realFile = realRoot.resolve("Greeter.java");
    Files.writeString(realFile, GREETER_SOURCE);

    final var overlayFile = tempDir.resolve("Greeter.java");
    Files.writeString(overlayFile, GREETER_SOURCE);

    try (final var parsed = TestJavac.parse(overlayFile)) {
      final var element =
          memberNamed(parsed.task().getElements().getTypeElement("Greeter"), member);
      assertThat(parsed.trees().getPath(element)).isNotNull();

      final var location =
          new DefinitionLocator(parsed.parser())
              .locate(
                  element, parsed.trees(), List.of(realRoot), overlayFile.toUri().toString(), null);

      assertThat(location).isPresent();
      assertThat(location.get().getUri())
          .isEqualTo(realFile.toUri().toString())
          .isNotEqualTo(overlayFile.toUri().toString());
    }
  }

  // MC-90: a file whose package is not its directory names no file by its package, so a
  // declaration in the file asked about resolves to that file, never its temp overlay copy; one in
  // another compilation unit still falls back to that unit's own file.
  @Test
  void locate_sameFileWhosePackageIsNotItsDirectory_returnsTheFileAskedAbout(
      @TempDir final Path tempDir) throws IOException {
    final var realRoot = tempDir.resolve("real");
    final var realFile = realRoot.resolve("com/example/core/Wrong.java");
    final String source =
        """
        package com.example.other;
        public class Wrong {
          int field;
        }
        """;
    Files.createDirectories(realFile.getParent());
    Files.writeString(realFile, source);
    final var overlayFile = tempDir.resolve("overlay/com/example/core/Wrong.java");
    Files.createDirectories(overlayFile.getParent());
    Files.writeString(overlayFile, source);

    try (final var parsed = TestJavac.parse(overlayFile)) {
      final var field =
          memberNamed(
              parsed.task().getElements().getTypeElement("com.example.other.Wrong"), "field");
      final var locator = new DefinitionLocator(parsed.parser());
      final String realUri = realFile.toUri().toString();

      assertThat(locator.locate(field, parsed.trees(), List.of(realRoot), realUri, parsed.cu()))
          .map(Location::getUri)
          .contains(realUri);
      assertThat(locator.locate(field, parsed.trees(), List.of(realRoot), realUri, null))
          .map(Location::getUri)
          .contains(overlayFile.toUri().toString());
    }
  }

  @Test
  void locate_moduleInfo_overlayCompilationUnit_returnsRealWorkspaceFile(
      @TempDir final Path tempDir) throws IOException {
    // The module resolves to a ModuleElement whose compilation unit is the compiler's temp overlay
    // copy; definition must land on the real module-info under the source roots, not the /tmp copy.
    final var realFile = writeModuleInfo(tempDir.resolve("real"), APP_MODULE);

    final var location =
        locateModule(tempDir, APP_MODULE, "com.example.app", tempDir.resolve("real"));

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).isEqualTo(realFile.toUri().toString());
    // Cursor on the module name "com.example.app": line 0, col 7 (after "module ").
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(0);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(7);
  }

  @Test
  void locate_moduleInfo_moduleSourcePathLayout_returnsModulePrefixedFile(
      @TempDir final Path tempDir) throws IOException {
    // module-source-path layout nests module-info under a <moduleName>/ directory; the file must be
    // found by its declared name, not a bare root/module-info.java.
    final var lib = "module com.example.lib {\n}\n";
    final var srcRoot = tempDir.resolve("src");
    final var realFile = writeModuleInfo(srcRoot.resolve("com.example.lib"), lib);

    final var location = locateModule(tempDir, lib, "com.example.lib", srcRoot);

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).isEqualTo(realFile.toUri().toString());
  }

  @Test
  void locate_moduleInfo_jdkModuleWithoutSource_returnsEmpty(@TempDir final Path tempDir)
      throws IOException {
    // A `requires java.base` directive targets a module with no source on the roots; definition
    // returns nothing rather than falling back to the overlay compilation unit under /tmp.
    final var location = locateModule(tempDir, APP_MODULE, "java.base", tempDir);

    assertThat(location).isNotPresent();
  }

  @Test
  void locate_sameFile_enumConstantArgument_returnsDeclaration(@TempDir final Path tempDir)
      throws IOException {
    final var sourceFile = tempDir.resolve("EnumArgument.java");
    Files.writeString(sourceFile, ENUM_ARGUMENT_SOURCE);
    final var classDir = tempDir.resolve("classes");
    Files.createDirectories(classDir);
    try (final var parsed = TestJavac.parseWithClasspath(sourceFile, classDir)) {
      final var expression = "statuses.put(\"string\", Status.ACTIVE)";
      final var typePath = pathAt(parsed.trees(), parsed.cu(), expression, "Status");
      final var constantPath = pathAt(parsed.trees(), parsed.cu(), expression, "ACTIVE");
      final var typeLocation = definitionAt(parsed, typePath);
      final var constantLocation = definitionAt(parsed, constantPath);
      final var types = parsed.task().getTypes();
      final var typeParameter = CursorElements.argumentParameterAt(parsed.trees(), types, typePath);
      final var constantParameter =
          CursorElements.argumentParameterAt(parsed.trees(), types, constantPath);

      assertThat(typeLocation).isPresent();
      assertThat(typeLocation.get().getUri()).endsWith("EnumArgument.java");
      assertThat(typeLocation.get().getRange().getStart().getLine()).isEqualTo(4);
      assertThat(typeLocation.get().getRange().getStart().getCharacter()).isEqualTo(7);
      assertThat(constantLocation).isPresent();
      assertThat(constantLocation.get().getUri()).endsWith("EnumArgument.java");
      assertThat(constantLocation.get().getRange().getStart().getLine()).isEqualTo(5);
      assertThat(constantLocation.get().getRange().getStart().getCharacter()).isEqualTo(4);
      assertThat(typeParameter).isNull();
      assertThat(constantParameter).isNull();
    }
  }

  @Test
  void locate_staticImportMethod_noSourceRoots_returnsEmpty() {
    // "format" in "return format("result: %s", value)" on line 52 (1-based) = 0-based line 51
    final var location = definitionAt(51, 11);
    assertThat(location).isNotPresent();
  }

  @Test
  void locate_staticImportField_noSourceRoots_returnsEmpty() {
    // "ENGLISH" in "return "hello".toUpperCase(ENGLISH)" on line 56 (1-based) = 0-based line 55
    final var location = definitionAt(55, 31);
    assertThat(location).isNotPresent();
  }

  @Test
  void locate_externalMethodReference_noSourceRoots_returnsEmpty() {
    // "toUpperCase" in ".map(String::toUpperCase)" on line 85 (1-based) = 0-based line 84
    final var location = definitionAt(84, 21);
    assertThat(location).isNotPresent();
  }

  @Test
  void locate_syntheticMember_sourceFileButNoDeclaration_returnsEmpty(@TempDir final Path tempDir)
      throws IOException {
    // A generated member (a record's synthetic toString) resolves to a source file but has no
    // declaration site in it; definition must return no result rather than a file-top (0,0) jump.
    // toString is used rather than an accessor, which definition redirects to its component.
    final var location =
        locateExternalMember(tempDir, "public record Point(int x, int y) {}", "Point", "toString");

    assertThat(location).isNotPresent();
  }

  @Test
  void findSourceFile_packagePath_returnsFile(@TempDir final Path tempDir) throws IOException {
    final var pkgDir = tempDir.resolve("src/com/example");
    Files.createDirectories(pkgDir);
    final var greeterSrc = pkgDir.resolve("Greeter.java");
    Files.writeString(greeterSrc, "package com.example;\npublic class Greeter {}");

    final var classDir = tempDir.resolve("classes");
    Files.createDirectories(classDir);
    TestJavac.compileToDir(classDir, greeterSrc);

    final var userSrc = tempDir.resolve("User.java");
    Files.writeString(userSrc, "import com.example.Greeter; public class User { Greeter g; }");

    try (final var parsed = TestJavac.parseWithClasspath(userSrc, classDir)) {
      final var greeterElement = parsed.task().getElements().getTypeElement("com.example.Greeter");

      final var location =
          new DefinitionLocator(parsed.parser())
              .locate(
                  greeterElement,
                  parsed.trees(),
                  List.of(tempDir.resolve("src")),
                  "file:///x",
                  null);

      assertThat(location).isPresent();
      assertThat(location.get().getUri()).endsWith("Greeter.java");
    }
  }

  @Test
  void findSourceFile_modulePrefixedPath_returnsFile(@TempDir final Path tempDir)
      throws IOException {
    // java.lang.String belongs to java.base — always in the module graph
    final var srcRoot = tempDir.resolve("src");
    Files.createDirectories(srcRoot.resolve("java.base/java/lang"));
    Files.writeString(
        srcRoot.resolve("java.base/java/lang/String.java"),
        "package java.lang;\npublic class String {}");

    final var classDir = tempDir.resolve("classes");
    Files.createDirectories(classDir);
    final var userSrc = tempDir.resolve("User.java");
    Files.writeString(userSrc, "public class User { String s; }");
    try (final var parsed = TestJavac.parseWithClasspath(userSrc, classDir)) {
      final var stringElement = parsed.task().getElements().getTypeElement("java.lang.String");

      final var file = DefinitionLocator.findSourceFile(stringElement, List.of(srcRoot));

      assertThat(file).isPresent();
      assertThat(file.get().getFileName().toString()).isEqualTo("String.java");
    }
  }

  @Test
  void locate_topLevelClass_externalFile_returnsLocation(@TempDir final Path tempDir)
      throws IOException {
    final var srcDir = tempDir.resolve("src");
    Files.createDirectories(srcDir);
    final var greeterSrc = srcDir.resolve("Greeter.java");
    Files.writeString(greeterSrc, GREETER_SOURCE);

    final var classDir = tempDir.resolve("classes");
    Files.createDirectories(classDir);
    TestJavac.compileToDir(classDir, greeterSrc);

    final var userSrc = tempDir.resolve("User.java");
    Files.writeString(userSrc, "public class User { public void run(Greeter g) { g.greet(); } }");

    try (final var parsed = TestJavac.parseWithClasspath(userSrc, classDir)) {
      final var greeterElement = parsed.task().getElements().getTypeElement("Greeter");
      assertThat(parsed.trees().getPath(greeterElement)).isNull();

      final var location =
          new DefinitionLocator(parsed.parser())
              .locate(greeterElement, parsed.trees(), List.of(srcDir), "file:///irrelevant", null);

      assertThat(location).isPresent();
      assertThat(location.get().getUri()).endsWith("Greeter.java");
      assertThat(location.get().getRange().getStart().getLine()).isEqualTo(0);
      assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(13);
    }
  }

  @Test
  void locate_method_externalFile_returnsLocation(@TempDir final Path tempDir) throws IOException {
    final var location = locateExternalMember(tempDir, GREETER_SOURCE, "Greeter", "greet");

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Greeter.java");
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(3);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(14);
  }

  @Test
  void locate_field_externalFile_returnsLocation(@TempDir final Path tempDir) throws IOException {
    final var location = locateExternalMember(tempDir, GREETER_SOURCE, "Greeter", "DEFAULT_NAME");

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Greeter.java");
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(1);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(29);
  }

  @Test
  void locate_recordAccessor_externalFile_redirectsToComponent(@TempDir final Path tempDir)
      throws IOException {
    // A synthetic record accessor has no declaration site of its own; go-to-definition redirects it
    // to the component in the record header rather than returning no result.
    final var location =
        locateExternalElement(
            tempDir,
            "public record Point(int x, int y) {}",
            "Point",
            DefinitionLocatorTest::recordAccessor);

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Point.java");
    // "x" component in the record header: line 0, col 24 of "public record Point(int x, ...".
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(0);
    assertThat(location.get().getRange().getStart().getCharacter()).isEqualTo(24);
  }

  @Test
  void locate_explicitRecordAccessor_externalFile_returnsAccessorNotComponent(
      @TempDir final Path tempDir) throws IOException {
    // A user-written accessor body has its own declaration site and resolves there; the
    // record-accessor redirect only fires for synthetic accessors (whose direct resolution is
    // empty). The explicit "x()" is on line 1, distinct from the header component on line 0.
    final var source =
        """
        public record Point(int x, int y) {
          public int x() {
            return x;
          }
        }
        """;
    final var location =
        locateExternalElement(tempDir, source, "Point", DefinitionLocatorTest::recordAccessor);

    assertThat(location).isPresent();
    assertThat(location.get().getUri()).endsWith("Point.java");
    assertThat(location.get().getRange().getStart().getLine()).isEqualTo(1);
  }

  private static Optional<Location> locateExternalMember(
      final Path tempDir, final String source, final String typeName, final String memberName)
      throws IOException {
    return locateExternalElement(tempDir, source, typeName, type -> memberNamed(type, memberName));
  }

  private static Optional<Location> locateExternalElement(
      final Path tempDir,
      final String source,
      final String typeName,
      final Function<TypeElement, Element> selector)
      throws IOException {
    final var srcDir = tempDir.resolve("src");
    Files.createDirectories(srcDir);
    final var typeSrc = srcDir.resolve(typeName + ".java");
    Files.writeString(typeSrc, source);

    final var classDir = tempDir.resolve("classes");
    Files.createDirectories(classDir);
    TestJavac.compileToDir(classDir, typeSrc);

    final var userSrc = tempDir.resolve("User.java");
    Files.writeString(userSrc, "public class User { %s ref; }".formatted(typeName));

    try (final var parsed = TestJavac.parseWithClasspath(userSrc, classDir)) {
      final var type = parsed.task().getElements().getTypeElement(typeName);
      final var member = selector.apply(type);
      assertThat(parsed.trees().getPath(member)).isNull();

      return new DefinitionLocator(parsed.parser())
          .locate(member, parsed.trees(), List.of(srcDir), "file:///irrelevant", null);
    }
  }

  private static Path writeModuleInfo(final Path dir, final String source) throws IOException {
    Files.createDirectories(dir);
    final var file = dir.resolve("module-info.java");
    Files.writeString(file, source);
    return file;
  }

  // Writes the overlay module-info under overlayDir (the temp-copy stand-in), parses it, and
  // resolves the definition of targetModule against sourceRoot.
  private static Optional<Location> locateModule(
      final Path overlayDir,
      final String overlaySource,
      final String targetModule,
      final Path sourceRoot)
      throws IOException {
    final var overlayFile = writeModuleInfo(overlayDir, overlaySource);
    final var parsed = TestJavac.parse(overlayFile);
    final var module = parsed.task().getElements().getModuleElement(targetModule);
    return new DefinitionLocator(parsed.parser())
        .locate(module, parsed.trees(), List.of(sourceRoot), overlayFile.toUri().toString(), null);
  }

  private static Element memberNamed(final TypeElement type, final String memberName) {
    return type.getEnclosedElements().stream()
        .filter(e -> e.getSimpleName().contentEquals(memberName))
        .findFirst()
        .orElseThrow();
  }

  private static Element recordAccessor(final TypeElement record) {
    return record.getRecordComponents().stream()
        .filter(component -> component.getSimpleName().contentEquals("x"))
        .findFirst()
        .orElseThrow()
        .getAccessor();
  }

  private Optional<Location> definitionAt(final int line, final int character) {
    return definitionAt(pathAt(line, character));
  }

  private Optional<Location> definitionAt(final TreePath path) {
    final var element = CursorElements.elementAt(compiled.trees(), path);
    return new DefinitionLocator(compiled.parser())
        .locate(
            element,
            compiled.trees(),
            List.of(),
            compiled.cu().getSourceFile().toUri().toString(),
            null);
  }

  private static Optional<Location> definitionAt(
      final TestJavac.ParsedSource parsed, final TreePath path) {
    final var element = CursorElements.elementAt(parsed.trees(), path);
    return new DefinitionLocator(parsed.parser())
        .locate(
            element,
            parsed.trees(),
            List.of(),
            parsed.cu().getSourceFile().toUri().toString(),
            null);
  }
}
