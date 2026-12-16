package io.github.aglibs.lathe.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.analysis.testing.SampleFixture;
import io.github.aglibs.lathe.analysis.testing.TempSourceCompiler;
// Sample.java DocHelper positions (0-based lines):
//
// 115:   public static class DocHelper {                     DocHelper=22
// 142:       var instance = new DocHelper();                 DocHelper=25
// 143:       var max = MAX;                                  MAX=16
// 144:       var greeting = greet();                         greet=21
// 145:       var items = repeat("hi", 3);                    repeat=18
// 146:       var upper = repeat("hi", 3).stream()...greet()  greet=52
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.eclipse.lsp4j.Hover;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HoverTest extends SampleFixture {

  // Drives the real SourceAnalysisSession.hover() path (unlike hoverAt, which bypasses the
  // argument param-hint branch). `token` is located as the first occurrence at/after `after`.
  private static String hoverText(final String source, final String after, final String token) {
    try (final var session = new SourceAnalysisSession(new TempSourceCompiler())) {
      session.compile(TempSourceCompiler.TEST_URI, source, 1, CompileMode.OPEN);
      final int offset = source.indexOf(token, source.indexOf(after));
      final var request =
          new SourceFeatureRequest(
              TempSourceCompiler.TEST_URI,
              source,
              0,
              Positions.offsetToPosition(source, offset),
              List.of(),
              LibrarySources.none());
      final Hover hover = session.navigation().hover(request);
      return hover == null ? null : hover.getContents().getRight().getValue();
    }
  }

  // EG-124: a package segment of a qualified name describes the package, never the type the name
  // goes on to; the type's own name still describes the type.
  @Test
  void hover_packageSegmentOfQualifiedName_describesThePackageNotTheType() {
    final var src =
        """
        import java.util.Locale;
        class Test {
          java.util.List<String> names;
        }
        """;

    assertThat(hoverText(src, "import", "Locale")).contains("class Locale");
    assertThat(hoverText(src, "import", "util")).contains("java.util").doesNotContain("Locale");
    assertThat(hoverText(src, "import", "java")).contains("java").doesNotContain("Locale");
    assertThat(hoverText(src, "java.util.List", "List")).contains("interface List");
    assertThat(hoverText(src, "java.util.List", "util"))
        .contains("java.util")
        .doesNotContain("List", "Test");
  }

  @Test
  void hover_type_showsClassJavadoc() {
    // "DocHelper" in "var instance = new DocHelper()"
    final var md = hoverAt(142, 25);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("class DocHelper").contains("Utility for hover Javadoc tests");
  }

  @Test
  void hover_field_showsFieldJavadoc() {
    // "MAX" in "var max = MAX"
    final var md = hoverAt(143, 16);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("MAX").contains("maximum number of items allowed");
  }

  @Test
  void hover_method_showsMethodJavadoc() {
    // "greet" in "var greeting = greet()"
    final var md = hoverAt(144, 21);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("greet").contains("Returns a greeting message");
  }

  @Test
  void hover_genericMethod_showsJavadoc() {
    // "repeat" in "var items = repeat("hi", 3)"
    final var md = hoverAt(145, 18);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("repeat").contains("Repeats the given value");
  }

  @Test
  void hover_javadocLinkTags_resolveReferencedTypeAndMember() {
    final var src =
        """
        /** A documented greeter. */
        class Greeter {
          /** Returns a greeting. */
          String greet() { return "hi"; }
        }
        /**
         * Use {@link Greeter} and {@link Greeter#greet()}.
         */
        class User {
          /** Delegates to {@link Greeter#greet()} via {@link Nested}. */
          void run() {}
          /** Wraps {@link Greeter}. */
          static class Nested {}
        }
        """;
    assertThat(hoverText(src, "{@link Greeter}", "Greeter"))
        .contains("class Greeter")
        .contains("A documented greeter");
    assertThat(hoverText(src, "Greeter#greet", "greet"))
        .contains("greet")
        .contains("Returns a greeting");
    // A member's or nested type's Javadoc lies outside its tree; the link, not the enclosing
    // class, must resolve.
    assertThat(hoverText(src, "Delegates to {@link Greeter#greet", "greet"))
        .contains("Returns a greeting");
    assertThat(hoverText(src, "via {@link Nested", "Nested")).contains("class Nested");
    assertThat(hoverText(src, "Wraps {@link Greeter", "Greeter"))
        .contains("class Greeter")
        .doesNotContain("class User");
  }

  @Test
  void hover_varargsMethod_rendersEllipsisNotArray() {
    final var src =
        """
        class A {
          /** logs */
          void log(String fmt, Object... args) {}
          void use() { log("x", 1); }
        }
        """;
    final var md = hoverText(src, "log(\"x\"", "log");
    assertThat(md).contains("Object... args").doesNotContain("Object[]");
  }

  @Test
  void hover_constructor_rendersTypeNameNotInitVoid() {
    final var src =
        """
        class Widget {
          /** makes a widget */
          Widget(int size) {}
        }
        """;
    final var md = hoverText(src, "Widget(int size)", "Widget");
    assertThat(md).contains("Widget(int size)").doesNotContain("<init>");
  }

  @Test
  void hover_newExpression_describesConstructorWithClassContext() {
    final var src =
        """
        /** A widget class. */
        class Widget<T> {
          /**
           * Makes a sized widget.
           *
           * @param size the size
           */
          Widget(int size) {}

          Widget() {}
        }

        class User {
          void use() {
            new Widget<String>(3);
            new Widget<String>();
          }
        }
        """;
    assertThat(hoverText(src, "new Widget<String>(3", "Widget"))
        .contains("class Widget<T>\nWidget(int size)")
        .contains("Makes a sized widget.")
        .contains("**@param** `size` the size")
        .doesNotContain("A widget class.");
    assertThat(hoverText(src, "new Widget<String>()", "Widget"))
        .contains("class Widget<T>\nWidget()")
        .contains("A widget class.");
    assertThat(hoverText(src, "Widget() {}", "Widget"))
        .contains("class Widget<T>\nWidget()")
        .contains("A widget class.");
  }

  @Test
  void hover_anonymousClassConstructor_omitsNamelessClassLine() {
    final var src =
        """
        class User {
          Thread make() {
            return new Thread("worker") {};
          }
        }
        """;
    assertThat(hoverText(src, "new Thread", "new")).startsWith("```java\n(String)\n```");
  }

  @Test
  void hover_undocumentedOverride_namesInheritedParamsAsOverrideDoes() {
    final var src =
        """
        interface Shape {
          /**
           * Resizes the shape.
           *
           * @param scale the factor
           */
          void resize(int scale);
        }

        class Box implements Shape {
          @Override
          public void resize(int factor) {}

          void use() { resize(2); }
        }
        """;
    assertThat(hoverText(src, "resize(2)", "resize"))
        .contains("void resize(int factor)")
        .contains("Resizes the shape.")
        .contains("**@param** `factor` the factor")
        .doesNotContain("`scale`");
  }

  @Test
  void hover_inheritDocTags_resolveFromOverriddenMethod() {
    final var src =
        """
        class Base {
          /**
           * Base text.
           *
           * @param value the base value
           * @return the base result
           */
          int run(int value) { return value; }
        }

        class Child extends Base {
          /**
           * {@inheritDoc} Child extra.
           *
           * @param v {@inheritDoc}
           * @return {@inheritDoc}
           */
          @Override
          int run(int v) { return v; }

          void use() { run(1); }
        }
        """;
    assertThat(hoverText(src, "run(1)", "run"))
        .contains("Base text. Child extra.")
        .contains("**@param** `v` the base value")
        .contains("**@return** the base result");
  }

  @Test
  void hover_undocumentedOverride_inheritsThroughChain_ownDocWins() {
    final var src =
        """
        interface Shape {
          /** Root doc. */
          double area();
        }

        class Square implements Shape {
          /** {@inheritDoc} Square part. */
          @Override
          public double area() { return 1; }
        }

        class Tile extends Square {
          @Override
          public double area() { return 2; }
        }

        class Circle implements Shape {
          /** Own doc. */
          @Override
          public double area() { return 3; }

          void use(Tile tile) {
            tile.area();
            area();
          }
        }
        """;
    assertThat(hoverText(src, "tile.area()", "area")).contains("Root doc. Square part.");
    assertThat(hoverText(src, "    area();", "area"))
        .contains("Own doc.")
        .doesNotContain("Root doc.");
  }

  @Test
  void hover_overridingMethod_namesNearestOverriddenMethod_plainMethodDoesNot() {
    final var src =
        """
        interface Lifecycle {
          void beforeStart();
        }

        abstract class Base implements Lifecycle {
          @Override
          public void beforeStart() {}
        }

        class Route extends Base {
          @Override
          public void beforeStart() {}

          void plain() {}

          void use() {
            beforeStart();
            plain();
          }
        }
        """;
    assertThat(hoverText(src, "    beforeStart();", "beforeStart"))
        .contains("**Overrides** `Base.beforeStart`")
        .doesNotContain("Lifecycle.beforeStart");
    assertThat(hoverText(src, "    plain();", "plain")).doesNotContain("Overrides");
  }

  @Test
  void hover_deprecatedMethod_showsDeprecationAndItsText_currentMethodDoesNot() {
    final var src =
        """
        class Api {
          /**
           * Sends the request.
           *
           * @deprecated use {@link #sendAsync()} instead
           */
          @Deprecated
          void send() {}

          void sendAsync() {}

          void use() {
            send();
            sendAsync();
          }
        }
        """;
    final String md = hoverText(src, "    send();", "send");
    assertThat(md).contains("**Deprecated.** use `sendAsync()` instead\n\nSends the request.");
    assertThat(md.split("Deprecated", -1)).hasSize(2);
    assertThat(hoverText(src, "    sendAsync();", "sendAsync")).doesNotContain("Deprecated");
  }

  @Test
  void hover_overrideOfDistantSuperclass_beatsDirectInterface_implementationIsSpecifiedBy() {
    final var src =
        """
        interface Named {
          String name();
        }

        abstract class Root {
          public abstract String name();
        }

        abstract class Middle extends Root {}

        class Leaf extends Middle implements Named {
          @Override
          public String name() { return "leaf"; }

          void use() { name(); }
        }

        class Task implements Runnable {
          @Override
          public void run() {}

          void use() { run(); }
        }
        """;
    assertThat(hoverText(src, "void use() { name", "name"))
        .contains("**Overrides** `Root.name`")
        .doesNotContain("Named");
    assertThat(hoverText(src, "void use() { run", "run"))
        .contains("**Specified by** `Runnable.run`")
        .doesNotContain("Overrides");
  }

  @Test
  void hover_deprecationWithoutTag_constructorOfDeprecatedClass_andInheritedTag() {
    final var src =
        """
        class Api {
          @Deprecated
          void old() {}

          /**
           * Sends.
           *
           * @deprecated use the async one
           */
          @Deprecated
          void send() {}
        }

        @Deprecated
        class OldClient {}

        class Child extends Api {
          /**
           * Child send.
           *
           * @deprecated {@inheritDoc}
           */
          @Deprecated
          @Override
          void send() {}

          void use() {
            old();
            new OldClient();
            send();
          }
        }
        """;
    assertThat(hoverText(src, "    old();", "old")).contains("**Deprecated.**");
    assertThat(hoverText(src, "new OldClient", "OldClient"))
        .contains("OldClient()")
        .contains("**Deprecated.**");
    assertThat(hoverText(src, "    send();", "send"))
        .contains("**Deprecated.** use the async one")
        .contains("Child send.")
        .doesNotContain("Sends.");
  }

  private static final String VAR_SOURCE =
      """
      import java.util.function.Supplier;

      /** A box. */
      class Box {
        /** Makes an empty box. */
        Box() {}
      }

      class User {
        void use() {
          var box = new Box();
          var count = 1;
          final Box var = new Box();
          var broken = undefinedCall();
          Supplier<Box> make = Box::new;
        }
      }
      """;

  @Test
  void hover_varKeyword_describesInferredType() {
    assertThat(hoverText(VAR_SOURCE, "var box", "var")).contains("class Box").contains("A box.");
    assertThat(hoverText(VAR_SOURCE, "var box", "box =")).contains("Box box");
  }

  @Test
  void hover_varWithoutDeclaredType_describesVariable() {
    assertThat(hoverText(VAR_SOURCE, "var count", "var")).doesNotContain("class");
    assertThat(hoverText(VAR_SOURCE, "final Box var", "var")).contains("Box var");
    // An unresolved initializer: the variable, as before, not a made-up class.
    assertThat(hoverText(VAR_SOURCE, "var broken", "var"))
        .contains(" broken")
        .doesNotContain("class ");
  }

  // A name javac cannot resolve stands for an error symbol it made up, printed as a class of that
  // name: there is no declaration to describe. A variable declared with such a type is still one.
  @Test
  void hover_unresolvedName_nothing() {
    final var src =
        """
        class Test {
          Missing field;
          void use(String path) {
            Object probe = MissingEngine.definition(path, 1);
            path.nope();
          }
        }
        """;

    assertThat(hoverText(src, "Object probe", "MissingEngine")).isNull();
    assertThat(hoverText(src, "Object probe", "definition")).isNull();
    assertThat(hoverText(src, "path.nope", "nope")).isNull();
    assertThat(hoverText(src, "Missing field", "Missing")).isNull();
    assertThat(hoverText(src, "Missing field", "field")).contains("Missing field");
  }

  @Test
  void hover_constructorReferenceNew_describesConstructor() {
    assertThat(hoverText(VAR_SOURCE, "Box::new", "new"))
        .contains("class Box\nBox()")
        .contains("Makes an empty box.");
  }

  private static final String DECLARATIONS_SOURCE =
      """
      import java.io.Closeable;
      import java.util.AbstractList;

      interface Crud<T> {}

      interface Repo<T> extends Crud<T> {
        int LIMIT = 10;

        void save(T item);

        default void log() {}
      }

      abstract class Base<T> extends AbstractList<T> {}

      final class Child extends Base<String> implements Runnable, Closeable {
        public static int run(int value) { return value; }

        public void run() {}

        public void close() {}

        public String get(int index) { return ""; }

        public int size() { return 0; }
      }

      sealed interface Shape permits Circle, Square {}

      record Circle(int r) implements Shape {}

      record Square(int side) implements Shape {}

      enum Color { RED }

      enum Op {
        PLUS { int apply() { return 1; } },
        MINUS;

        int apply() { return 0; }
      }

      sealed interface Holder<T> permits Full {
        class Nested {}
      }

      record Full<T>(T t) implements Holder<T> {}

      sealed interface Many permits A, B, C, D, E, F, G {}

      final class A implements Many {}
      final class B implements Many {}
      final class C implements Many {}
      final class D implements Many {}
      final class E implements Many {}
      final class F implements Many {}
      final class G implements Many {}

      @interface Marker {}

      class Plain {
        private java.util.List<String> names;

        void use(Repo<String> repo) {
          Child.run(1);
          repo.save("x");
          repo.log();
          int limit = Repo.LIMIT;
          Child child = null;
          Repo<String> other = repo;
          Shape shape = null;
          Circle circle = null;
          Color color = Color.RED;
          Marker marker = null;
          Plain plain = this;
          Op op = Op.PLUS;
          Holder<String> holder = null;
          Holder.Nested nested = null;
          Many many = null;
          names = null;
          int local = 0;
          local++;
        }
      }
      """;

  @Test
  void hover_members_showModifiersTheSourceWouldWrite() {
    assertThat(hoverText(DECLARATIONS_SOURCE, "Child.run(1)", "run"))
        .contains("public static int run(int value)");
    assertThat(hoverText(DECLARATIONS_SOURCE, "repo.save", "save"))
        .contains("```java\nvoid save(T item)");
    assertThat(hoverText(DECLARATIONS_SOURCE, "repo.log", "log"))
        .contains("```java\ndefault void log()");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Repo.LIMIT", "LIMIT"))
        .contains("```java\nint LIMIT");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Color.RED", "RED")).contains("```java\nColor RED");
    assertThat(hoverText(DECLARATIONS_SOURCE, "names = null", "names"))
        .contains("private List<String> names");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Plain plain = this", "this"))
        .doesNotContain("final");
    assertThat(hoverText(DECLARATIONS_SOURCE, "local++", "local"))
        .contains("int local")
        .doesNotContain("final");
  }

  @Test
  void hover_types_showModifiersAndDeclaredSupertypes() {
    assertThat(hoverText(DECLARATIONS_SOURCE, "Child child", "Child"))
        .contains("final class Child extends Base<String> implements Runnable, Closeable");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Repo<String> other", "Repo"))
        .contains("interface Repo<T> extends Crud<T>")
        .doesNotContain("abstract");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Shape shape", "Shape"))
        .contains("sealed interface Shape permits Circle, Square");
  }

  @Test
  void hover_types_leaveOutWhatTheirKindOrPlaceImplies() {
    assertThat(hoverText(DECLARATIONS_SOURCE, "Op op", "Op"))
        .contains("```java\nenum Op\n")
        .doesNotContain("sealed")
        .doesNotContain("permits");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Holder.Nested nested", "Nested"))
        .contains("```java\nclass Nested\n");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Holder<String> holder", "Holder"))
        .contains("sealed interface Holder<T> permits Full\n");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Many many", "Many"))
        .contains("sealed interface Many permits A, B, C, D, E, … (+2)");
  }

  // A supertype named like the type itself is written qualified: by its simple name the type would
  // read as extending itself.
  @Test
  void hover_types_qualifyASupertypeNamedLikeTheType() {
    final var src =
        """
        class Outer {
          static class Media {}

          interface Listener {}
        }

        class Media extends Outer.Media implements Runnable {
          public void run() {}
        }

        interface Listener extends Outer.Listener {}

        class Use {
          Media media;
          Listener listener;
        }
        """;

    assertThat(hoverText(src, "Media media", "Media"))
        .contains("class Media extends Outer.Media implements Runnable");
    assertThat(hoverText(src, "Listener listener", "Listener"))
        .contains("interface Listener extends Outer.Listener");
  }

  @Test
  void hover_types_omitSupertypesTheirKindImplies() {
    assertThat(hoverText(DECLARATIONS_SOURCE, "Circle circle", "Circle"))
        .contains("record Circle implements Shape")
        .doesNotContain("Record")
        .doesNotContain("final");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Color color", "Color"))
        .contains("enum Color")
        .doesNotContain("extends");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Marker marker", "Marker"))
        .contains("@interface Marker")
        .doesNotContain("Annotation");
    assertThat(hoverText(DECLARATIONS_SOURCE, "Plain plain", "Plain"))
        .contains("class Plain")
        .doesNotContain("extends");
  }

  @Test
  void hover_partlyDocumentedOverride_inheritsWhatItLeavesOut() {
    final var src =
        """
        import java.io.IOException;

        interface Store {
          /**
           * Writes a value.
           *
           * @param key where to write
           * @param value what to write
           * @return the previous value
           * @throws IOException if the disk fails
           * @throws IllegalStateException if closed
           */
          String put(String key, String value) throws IOException;
        }

        class FileStore implements Store {
          /**
           * @param name the file name
           * @throws IOException if the file is locked
           */
          @Override
          public String put(String name, String data) throws IOException { return null; }

          void use() throws IOException { put("k", "v"); }
        }
        """;
    final String md = hoverText(src, "put(\"k\"", "put");
    assertThat(md)
        .contains("Writes a value.")
        .contains("**@param** `name` the file name")
        .contains("**@param** `data` what to write")
        .contains("**@return** the previous value")
        .contains("**@throws** `IOException` if the file is locked")
        .doesNotContain("where to write")
        .doesNotContain("if the disk fails")
        .doesNotContain("IllegalStateException");
    assertThat(md.indexOf("@param** `data`")).isLessThan(md.indexOf("@return"));
  }

  private static final String PARTIAL_DOCS_SOURCE =
      """
      interface Store {
        /**
         * Writes a value.
         *
         * @param key where to write
         * @param value what to write
         * @return the previous value
         */
        String put(String key, String value);

        /**
         * Clears it.
         *
         * @return nothing, wrongly
         */
        void clear();
      }

      class Later implements Store {
        /** @param data the payload */
        @Override
        public String put(String name, String data) { return null; }

        /** Empties the store. */
        @Override
        public void clear() {}

        void use() {
          put("k", "v");
          clear();
        }
      }

      class Mixed implements Store {
        /**
         * @param name {@inheritDoc} for real
         * @param data
         */
        @Override
        public String put(String name, String data) { return null; }

        void use() { put("k", "v"); }
      }
      """;

  @Test
  void hover_overrideDocumentingLaterParam_printsParamsInSignatureOrder() {
    final String md = hoverText(PARTIAL_DOCS_SOURCE, "  put(\"k\"", "put");
    assertThat(md)
        .contains("**@param** `name` where to write")
        .contains("**@param** `data` the payload");
    assertThat(md.indexOf("`name`")).isLessThan(md.indexOf("`data`"));
  }

  @Test
  void hover_voidOverride_inheritsNoReturn() {
    assertThat(hoverText(PARTIAL_DOCS_SOURCE, "  clear();", "clear"))
        .contains("Empties the store.")
        .doesNotContain("@return");
  }

  @Test
  void hover_inheritDocAndEmptyOwnParam_bothTakeTheParentsText() {
    assertThat(hoverText(PARTIAL_DOCS_SOURCE, "void use() { put", "put"))
        .contains("Writes a value.")
        .contains("**@param** `name` where to write for real")
        .contains("**@param** `data` what to write")
        .contains("**@return** the previous value");
  }

  @Test
  void hover_genericMethod_rendersLeadingTypeParameter() {
    final var src =
        """
        class Box {
          /** firsts */
          <T> T first(java.util.List<T> items) { return items.get(0); }
          void use() { first(java.util.List.of("a")); }
        }
        """;
    final var md = hoverText(src, "first(java.util.List.of", "first");
    assertThat(md).contains("<T> T first(").doesNotContain("extends").doesNotContain("throws");
  }

  // EG-111: an agent writing the call needs the bound and the checked exception it must handle.
  @Test
  void hover_methodWithBoundAndThrows_rendersBothAsDeclared() {
    final var src =
        """
        class Jdbi {
          <R, X extends Exception> R withHandle(java.util.concurrent.Callable<R> callback) throws X {
            return null;
          }
          void use() throws Exception { withHandle(() -> 1); }
        }
        """;
    final var md = hoverText(src, "withHandle(() ->", "withHandle");
    assertThat(md).contains("<R, X extends Exception> R withHandle(Callable<R> callback) throws X");
  }

  @Test
  void hover_jdkMethodDeclaringThrows_rendersThrowsClause() {
    final var src =
        """
        class Use {
          int use() throws java.io.IOException { return new java.io.StringReader("a").read(); }
        }
        """;
    final var md = hoverText(src, ".read()", "read");
    assertThat(md).contains("int read() throws IOException");
  }

  @Test
  void hover_constructorDeclaringThrows_rendersThrowsClause() {
    final var src =
        """
        class Conn {
          Conn(String url) throws java.io.IOException {}
          static Conn open() throws java.io.IOException { return new Conn("db"); }
        }
        """;
    final var md = hoverText(src, "new Conn(", "Conn");
    assertThat(md).contains("Conn(String url) throws IOException");
  }

  // An explicit Object bound fixes the erasure, so it is part of the declaration; a lone one is
  // implied and left out.
  @Test
  void hover_explicitObjectBound_keptBesideAnotherBound() {
    final var src =
        """
        class Use {
          Integer use() { return java.util.Collections.max(java.util.List.of(1)); }
        }
        """;
    final var md = hoverText(src, ".max(", "max");
    assertThat(md).contains("<T extends Object & Comparable<? super T>> T max(");
  }

  @Test
  void hover_typeWithIntersectionBound_rendersTheBound() {
    final var src =
        """
        class Box<T extends Number & Comparable<T>> {
          Box<Integer> self;
        }
        """;
    final var md = hoverText(src, "Box<Integer>", "Box");
    assertThat(md).contains("class Box<T extends Number & Comparable<T>>");
  }

  // A type variable's own hover is its declaration, bound included, not `T T`.
  @Test
  void hover_typeVariable_rendersItsDeclaration() {
    final var src =
        """
        class Box<T extends Number, U> {
          T value;
          U other;
        }
        """;
    assertThat(hoverText(src, "T value", "T")).contains("```java\nT extends Number\n```");
    assertThat(hoverText(src, "U other", "U")).contains("```java\nU\n```");
  }

  @Test
  void hover_methodInLambda_showsJavadoc() {
    // "greet" inside ".map(s -> greet())"
    final var md = hoverAt(146, 52);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("greet").contains("Returns a greeting message");
  }

  @Test
  void hover_parameter_showsTypeAndName() {
    // "value" in "Objects.requireNonNull(value)" on line 51
    final var md = hoverAt(50, 27);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("String").contains("value");
  }

  @Test
  void hover_localVariable_showsTypeAndName() {
    // "trimmed" in "var trimmed = input.strip()" on line 90
    final var md = hoverAt(89, 8);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("String").contains("trimmed");
  }

  @Test
  void hover_lambdaParameter_showsTypeAndName() {
    // "s" parameter declaration in ".map(s -> s.toUpperCase())" on line 60
    final var md = hoverAt(59, 30);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("String").contains("s");
  }

  @Test
  void hover_annotationType_showsKindAndName() {
    // "Logged" in "@Logged("summarize")" on line 81
    final var md = hoverAt(80, 3);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("@interface").contains("Logged");
  }

  @Test
  void hover_enumConstant_showsTypeAndName() {
    // "ACTIVE" in "return Status.ACTIVE" on line 103
    final var md = hoverAt(102, 18);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("Status").contains("ACTIVE");
  }

  // --- import declaration ---

  @Test
  void hover_importDeclaration_resolvesImportedType() {
    // "List" in "import java.util.List;" on line 4, col 17
    final var md = hoverAt(4, 17);
    assertThat(md).isPresent();
    assertThat(md.get()).contains("List");
  }

  // --- argument param-hint ---

  @Test
  void hover_recordComponentInCompactConstructor_resolvesComponentNotCalleeParameter() {
    // Hovering the bare component reference inside the compact constructor must show the
    // component itself, not the callee's parameter (`Object value`). Mirrors the FIELD-read case.
    final var source =
        """
        record Config(String bucket) {
            Config { check(bucket, "bucket"); }
            static void check(Object value, String name) {}
        }
        """;
    final var md = hoverText(source, "check(", "bucket");
    assertThat(md).contains("bucket").doesNotContain("value");
  }

  @Test
  void hover_parameterOfANonCanonicalRecordConstructor_showsCalleeParameter() {
    // Named like the component, but of another type: not the canonical constructor, so the
    // argument's hint is the callee's parameter.
    final var source =
        """
        record Config(int bucket) {
            Config(long bucket) { this(check(bucket, "bucket")); }
            static int check(Object value, String name) { return 0; }
        }
        """;
    assertThat(hoverText(source, "check(", "bucket")).contains("value");
  }

  @Test
  void hover_insideMethodRefArgument_showsOwnSymbol_plainArgumentShowsParameter() {
    final var source =
        """
        import java.util.Optional;
        class T {
            void setPattern(String p) {}
            void use(Optional<String> path, T jersey, String plain) {
                path.ifPresent(jersey::setPattern);
                setPattern(plain);
            }
        }
        """;
    assertThat(hoverText(source, "ifPresent(jersey", "jersey"))
        .contains("T jersey")
        .doesNotContain("action");
    assertThat(hoverText(source, "jersey::setPattern", "setPattern"))
        .contains("setPattern(String p)")
        .doesNotContain("action");
    // A plain argument still gets the callee's parameter hint.
    assertThat(hoverText(source, "setPattern(plain", "plain")).contains("String p");
  }

  @Test
  void hover_nameDeclaredInALambdaArgument_showsItselfNotTheCalleesParameter() {
    final var source =
        """
        import java.util.Map;
        class T {
            void use(Map<String, Integer> sockets) {
                sockets.forEach((name, port) -> {
                    String label = name + port;
                });
            }
        }
        """;
    assertThat(hoverText(source, "forEach((name, ", "port"))
        .contains("Integer port")
        .doesNotContain("action");
    assertThat(hoverText(source, "String label", "label"))
        .contains("String label")
        .doesNotContain("action");
  }

  @Test
  void hover_argumentOfACallInALambdaBody_showsThatCallsParameter() {
    final var source =
        """
        import java.util.Map;
        class T {
            void use(Map<String, Integer> sockets) {
                sockets.forEach((name, port) -> check(port));
            }
            static void check(int value) {}
        }
        """;
    assertThat(hoverText(source, "check(port", "port")).contains("int value");
  }

  @Test
  void hover_argumentInsideASwitchOrOnTheLambda_keepsTheCalleesParameter() {
    final var source =
        """
        import java.util.function.IntConsumer;
        class T {
            void use(int k, int a) {
                check(switch (k) { case 1 -> { yield a; } default -> 0; });
                check(switch (k) { case 1 -> { k++; yield 0; } default -> 0; });
                run(x -> {});
            }
            static void check(int value) {}
            static void run(IntConsumer action) {}
        }
        """;
    assertThat(hoverText(source, "yield a", "a")).contains("int value");
    assertThat(hoverText(source, "{ k++", "k")).contains("int k").doesNotContain("value");
    assertThat(hoverText(source, "run(x ", "->")).contains("IntConsumer action");
  }

  @Test
  void hover_argumentOfAGenericReceiver_showsTheParameterAsSeenFromIt() {
    final var source =
        """
        class T {
            static class Bag<E> { void add(E item) {} }
            static class Box<V> { Box(V value) {} }
            void use(Bag<String> names, String s) {
                names.add(s);
                new Box<String>(s);
            }
        }
        """;
    assertThat(hoverText(source, "add(s", "s")).contains("String item").doesNotContain("E item");
    assertThat(hoverText(source, "Box<String>(s", "s"))
        .contains("String value")
        .doesNotContain("V value");
  }

  @Test
  void hover_classFileDependencyArgument_showsSourceParameterName(@TempDir final Path tmpDir)
      throws Exception {
    // Hovering an argument whose callee is a class-file dependency compiled without
    // -parameters must show the resolved source name, not the synthetic `arg0`.
    try (final var fixture = new ClassFileFixture(tmpDir)) {
      final var source =
          """
          class Test {
              void caller() { new Greeter("x").greet("hello", 1); }
          }
          """;
      fixture.session().compile(TempSourceCompiler.TEST_URI, source, 1, CompileMode.OPEN);
      final var pos = Positions.offsetToPosition(source, source.indexOf("\"hello\""));
      final var request =
          new SourceFeatureRequest(
              TempSourceCompiler.TEST_URI,
              source,
              0,
              pos,
              List.of(fixture.srcDir()),
              LibrarySources.none());
      final var hover = fixture.session().navigation().hover(request);

      assertThat(hover).isNotNull();
      final var md = hover.getContents().getRight().getValue();
      assertThat(md).contains("name").doesNotContain("arg0");
    }
  }

  // --- class-file dependency ---

  @Test
  void hover_classFileDependency_showsSourceParameterNames(@TempDir final Path tmpDir)
      throws Exception {
    try (final var fixture = new ClassFileFixture(tmpDir)) {
      final var source =
          """
          class Test {
              void caller() { new Greeter("x").greet("x", 1); }
          }
          """;
      fixture.session().compile(TempSourceCompiler.TEST_URI, source, 1, CompileMode.OPEN);
      final var pos = Positions.offsetToPosition(source, source.indexOf("greet"));
      final var request =
          new SourceFeatureRequest(
              TempSourceCompiler.TEST_URI,
              source,
              0,
              pos,
              List.of(fixture.srcDir()),
              LibrarySources.none());
      final var hover = fixture.session().navigation().hover(request);

      assertThat(hover).isNotNull();
      assertThat(hover.getContents().getRight().getValue()).contains("String name", "int count");
    }
  }

  // EG-131: hover shows a member as declared, as IntelliJ does; signature help reads the call's
  // receiver.
  @Test
  void hover_genericMethodDeclaration_showsItDeclared() {
    final String src =
        """
        class Test {
          interface Repository<T> { <S extends T> S save(S entity); }
        }
        """;

    assertThat(hoverText(src, "S save", "save")).contains("<S extends T> S save(S entity)");
  }

  private Optional<String> hoverAt(final int line, final int character) {
    final var path = pathAt(line, character);
    final var element = CursorElements.elementAt(compiled.trees(), path);
    final var type = path != null ? compiled.trees().getTypeMirror(path) : null;
    final var javadoc =
        new JavadocLocator(compiled.parser())
            .locate(element, compiled.trees(), List.of())
            .map(JavadocMarkdownPrinter::format)
            .orElse(null);
    final var fmt = new TypeDisplayFormatter(compiled.task().getTypes());
    return HoverFormatter.format(element, type, javadoc, null, fmt, null);
  }
}
