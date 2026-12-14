package io.github.aglibs.lathe.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.aglibs.lathe.analysis.testing.SampleFixture;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

// Sample.java (0-based lines):
//  16:   @Retention(RetentionPolicy.RUNTIME)     RUNTIME=29
//  17:   @Target(ElementType.METHOD)             METHOD=22
//  22:   enum Status {
//  23:     ACTIVE, INACTIVE                       ACTIVE=4  INACTIVE=12
//  26:   private static final String PREFIX       PREFIX=30
//  54:     return "hello".toUpperCase(ENGLISH)    ENGLISH=31
//  69:   public <T> T identity(final T value)    T(decl)=10  T(ret)=13  T(param)=30
//  82:         .filter(s -> s.startsWith(PREFIX)) PREFIX=34
//  87:   public static String staticHelper(...)   staticHelper=23
//  90:     return PREFIX + upper;                 PREFIX=11
// 104:   @Deprecated
// 105:   public String oldFormat(...)             oldFormat=16
// 110:     return oldFormat(value);               oldFormat=11
class SemanticTokensTest extends SampleFixture {

  List<SemanticToken> tokens;

  @BeforeEach
  void scanTokens() throws IOException {
    tokens = TokenScanner.scan(compiled.trees(), compiled.task().getElements(), compiled.cu());
  }

  @Test
  void class_annotation_is_annotation_type() {
    // @SuppressWarnings at 0-based line 13: @ col 0, name at col 1
    assertToken(13, 1, "annotation");
  }

  @Test
  void method_annotation_is_annotation_type() {
    // @Logged at 0-based line 80: @ col 2, name at col 3
    assertToken(80, 3, "annotation");
  }

  @Test
  void deprecated_annotation_is_annotation_type() {
    // @Deprecated at 0-based line 105: @ col 2, name at col 3
    assertToken(105, 3, "annotation");
  }

  @Test
  void typeParam_decl_is_typeParameter_with_declaration() {
    assertToken(70, 10, "typeParameter", "declaration");
  }

  @Test
  void enumConst_decl_is_enumMember_with_declaration() {
    assertToken(23, 4, "enumMember", "declaration");
    assertToken(24, 4, "enumMember", "declaration");
  }

  @Test
  void scan_staticFinalFieldDeclaration_hasStaticAndReadonly() {
    assertToken(27, 30, "property", "declaration", "static", "readonly");
  }

  @Test
  void staticMethod_decl_has_static_modifier() {
    assertToken(88, 23, "method", "declaration", "static");
  }

  @Test
  void deprecated_method_decl_has_deprecated_modifier() {
    assertToken(106, 16, "method", "declaration", "deprecated");
  }

  @Test
  void typeParam_in_return_type_is_typeParameter() {
    assertToken(70, 13, "typeParameter");
  }

  @Test
  void typeParam_in_param_type_is_typeParameter() {
    assertToken(70, 30, "typeParameter");
  }

  @Test
  void enumConst_in_field_access_is_enumMember() {
    // Status.ACTIVE
    assertToken(102, 18, "enumMember");
  }

  @Test
  void enumConst_in_annotation_arg_is_enumMember() {
    // RetentionPolicy.RUNTIME and ElementType.METHOD
    assertToken(16, 29, "enumMember");
    assertToken(17, 22, "enumMember");
  }

  @Test
  void scan_staticFinalFieldReferences_haveStaticAndReadonly() {
    // ENGLISH from static import
    assertToken(55, 31, "property", "static", "readonly");
    // PREFIX in summarize
    assertToken(83, 34, "property", "static", "readonly");
    // PREFIX in staticHelper
    assertToken(91, 11, "property", "static", "readonly");

    final int[] encoded = TokenScanner.encode(List.of(tokenAt(91, 11)));
    final int staticBit = 1 << TokenScanner.TOKEN_MODIFIERS.indexOf("static");
    final int readonlyBit = 1 << TokenScanner.TOKEN_MODIFIERS.indexOf("readonly");
    assertThat(encoded[4]).isEqualTo(staticBit | readonlyBit);
  }

  @Test
  void deprecated_method_usage_has_deprecated_modifier() {
    assertToken(111, 11, "method", "deprecated");
  }

  @Test
  void javadocOnlyDeprecated_methodAndUsage_haveDeprecatedModifier(@TempDir final Path tmp)
      throws IOException {
    final List<SemanticToken> scanned =
        TokenScannerTestHelper.scanFile(
            tmp,
            "Old.java",
            """
            class Old {
              /** @deprecated use another */
              void old() {}
              void use() { old(); }
            }
            """);

    assertThat(TokenScannerTestHelper.tokenAt(scanned, 2, 7).modifiers()).contains("deprecated");
    assertThat(TokenScannerTestHelper.tokenAt(scanned, 3, 15).modifiers()).contains("deprecated");
  }

  // A deprecated class's or enum constant's use is struck through like a deprecated method's; a
  // current one's is not.
  @Test
  void deprecatedTypeAndEnumConstant_usages_haveDeprecatedModifier(@TempDir final Path tmp)
      throws IOException {
    final List<SemanticToken> scanned =
        TokenScannerTestHelper.scanFile(
            tmp,
            "Use.java",
            """
            class Use {
              @Deprecated static class Old {}
              static class Current {}
              enum Mode { @Deprecated LEGACY, MODERN }
              Old old; Current current;
              Mode a = Mode.LEGACY, b = Mode.MODERN;
            }
            """);

    assertThat(TokenScannerTestHelper.tokenAt(scanned, 4, 2).modifiers()).contains("deprecated");
    assertThat(TokenScannerTestHelper.tokenAt(scanned, 4, 11).modifiers())
        .doesNotContain("deprecated");
    assertThat(TokenScannerTestHelper.tokenAt(scanned, 5, 16).modifiers()).contains("deprecated");
    assertThat(TokenScannerTestHelper.tokenAt(scanned, 5, 34).modifiers())
        .doesNotContain("deprecated");
  }

  @Test
  void regular_method_decl_is_method_with_declaration() {
    // "getName" — instance method declaration (no interesting modifiers)
    assertToken(37, 16, "method", "declaration");
  }

  @Test
  void scan_instanceFields_onlyFinalFieldHasReadonly() {
    assertToken(29, 23, "property", "declaration", "readonly"); // final String name
    assertToken(30, 14, "property", "declaration"); // int count
    assertToken(33, 9, "property", "readonly"); // this.name
    assertToken(34, 9, "property"); // this.count
    assertToken(38, 11, "property", "readonly"); // return name
    assertToken(46, 11, "property"); // return count
  }

  @Test
  void parameter_decl_is_parameter_with_declaration() {
    // "value" in "public String run(final String value)"
    assertToken(49, 33, "parameter", "declaration");
  }

  @Test
  void local_variable_decl_is_variable_with_declaration() {
    // "trimmed" in "var trimmed = input.strip();"
    assertToken(89, 8, "variable", "declaration");
  }

  @Test
  void class_declaration_has_class_token_with_declaration_modifier() {
    // "Sample" in "public class Sample {"
    assertToken(14, 13, "class", "declaration");
  }

  @Test
  void enum_declaration_has_enum_token_with_declaration_modifier() {
    // "Status" in "enum Status {"
    assertToken(22, 7, "enum", "declaration");
  }

  @Test
  void type_reference_in_code_body_is_class() {
    // "String" return type of getName()
    assertToken(37, 9, "class");
  }

  @Test
  void class_import_has_class_token_on_simple_type_name() {
    // "Objects" in "import java.util.Objects;"
    assertToken(7, 17, "class");
  }

  @Test
  void interface_import_has_interface_token_on_simple_type_name() {
    // "List" in "import java.util.List;"
    assertToken(4, 17, "interface");
  }

  @Test
  void variables_parameters_and_record_components_are_tokenized() throws IOException {
    final var source =
        """
        class T {
          int run(int p) {
            int x = p;
            return x + run(p);
          }
        }
        record R(int a) {}
        """;
    final List<SemanticToken> toks = TokenScannerTestHelper.scanFile(tmp, "T.java", source);

    assertThat(TokenScannerTestHelper.tokenAt(toks, 1, 6).type()).isEqualTo("method"); // run decl
    assertThat(TokenScannerTestHelper.tokenAt(toks, 1, 14).type()).isEqualTo("parameter"); // p decl
    assertThat(TokenScannerTestHelper.tokenAt(toks, 2, 8).type()).isEqualTo("variable"); // x decl
    assertThat(TokenScannerTestHelper.tokenAt(toks, 2, 12).type()).isEqualTo("parameter"); // p use
    assertThat(TokenScannerTestHelper.tokenAt(toks, 3, 11).type()).isEqualTo("variable"); // x use
    assertThat(TokenScannerTestHelper.tokenAt(toks, 3, 15).type()).isEqualTo("method"); // run use
    assertThat(TokenScannerTestHelper.tokenAt(toks, 6, 7).type()).isEqualTo("class"); // record R

    // A record component's synthetic parameter+field share the header offset; only one token emits.
    assertThat(toks.stream().filter(t -> t.line() == 6 && t.character() == 13).toList())
        .singleElement()
        .satisfies(
            t -> assertThat(t.type()).isEqualTo("property"),
            t -> assertThat(t.modifiers()).contains("readonly"));
  }

  // A class literal's `class`, `Outer.this` and `Outer.super` are keywords javac models as fields:
  // they get no token, while the type before them and a real field or method after them do.
  @Test
  void memberSelect_keywordMember_noToken() throws IOException {
    final var source =
        """
        import java.util.Map;
        class Outer {
          int count;
          class Inner {
            Object a = Map.class;
            Object b = Map.Entry.class;
            int c = Outer.this.count;
            String d = Outer.super.toString();
          }
        }
        """;
    final List<SemanticToken> toks = TokenScannerTestHelper.scanFile(tmp, "Outer.java", source);

    assertThat(TokenScannerTestHelper.tokenAt(toks, 4, 19)).as("Map.class").isNull();
    assertThat(TokenScannerTestHelper.tokenAt(toks, 5, 25)).as("Map.Entry.class").isNull();
    assertThat(TokenScannerTestHelper.tokenAt(toks, 6, 18)).as("Outer.this").isNull();
    assertThat(TokenScannerTestHelper.tokenAt(toks, 7, 21)).as("Outer.super").isNull();

    assertThat(TokenScannerTestHelper.tokenAt(toks, 4, 15))
        .extracting(SemanticToken::type)
        .isEqualTo("interface");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 5, 19))
        .extracting(SemanticToken::type)
        .isEqualTo("interface");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 6, 12))
        .extracting(SemanticToken::type)
        .isEqualTo("class");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 6, 23))
        .extracting(SemanticToken::type)
        .isEqualTo("property");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 7, 27))
        .extracting(SemanticToken::type)
        .isEqualTo("method");
  }

  // EG-123: a method reference's name is a method, whatever qualifies it; a constructor reference's
  // `new` stays the keyword.
  @Test
  void methodReference_eachQualifier_methodTokenOnTheName_noneOnNew() throws IOException {
    final var source =
        """
        import java.util.List;
        import java.util.function.IntFunction;
        import java.util.function.Supplier;
        class Outer {
          void g() {}
          class Inner {
            void use(List<Object> xs) {
              xs.stream().map(Object::toString);
              Runnable a = Outer.this::g;
              IntFunction<String> b = String::valueOf;
              Supplier<Integer> c = super::hashCode;
              Supplier<List<String>> d = List::<String>of;
              Supplier<Inner> e = Inner::new;
              Runnable f = this :: toString;
            }
          }
        }
        """;
    final List<SemanticToken> toks = TokenScannerTestHelper.scanFile(tmp, "Outer.java", source);

    assertThat(TokenScannerTestHelper.tokenAt(toks, 7, 31))
        .as("Object::toString")
        .extracting(SemanticToken::type)
        .isEqualTo("method");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 7, 23))
        .as("Object")
        .extracting(SemanticToken::type)
        .isEqualTo("class");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 8, 31))
        .as("Outer.this::g")
        .extracting(SemanticToken::type)
        .isEqualTo("method");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 9, 39))
        .as("String::valueOf")
        .extracting(SemanticToken::type)
        .isEqualTo("method");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 10, 36))
        .as("super::hashCode")
        .extracting(SemanticToken::type)
        .isEqualTo("method");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 11, 47))
        .as("List::<String>of")
        .extracting(SemanticToken::type)
        .isEqualTo("method");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 12, 34)).as("Inner::new").isNull();
    assertThat(TokenScannerTestHelper.tokenAt(toks, 13, 28))
        .as("this :: toString")
        .extracting(SemanticToken::type)
        .isEqualTo("method");
  }

  // A declaration token lands on the name, not on the same word in an annotation string before it.
  @Test
  void declaration_nameRepeatedInItsAnnotation_tokenOnTheName() throws IOException {
    final var source =
        """
        class T {
          @SuppressWarnings("items") int items;
        }
        """;
    final List<SemanticToken> toks = TokenScannerTestHelper.scanFile(tmp, "T.java", source);

    assertThat(TokenScannerTestHelper.tokenAt(toks, 1, 33).type()).isEqualTo("property");
    assertThat(TokenScannerTestHelper.tokenAt(toks, 1, 22)).isNull();
  }

  @Test
  void encode_produces_five_ints_per_token() {
    final int[] encoded = TokenScanner.encode(tokens);
    assertThat(encoded.length).isEqualTo(tokens.size() * 5);
  }

  @Test
  void encode_first_token_deltaLine_equals_absoluteLine() {
    final int[] encoded = TokenScanner.encode(tokens);
    assertThat(encoded.length).isGreaterThanOrEqualTo(5);
    assertThat(encoded[0]).isEqualTo(tokens.get(0).line());
  }

  @Test
  void encode_tokenTypeIndex_isWithinLegendBounds() {
    final int[] encoded = TokenScanner.encode(tokens);
    for (int i = 3; i < encoded.length; i += 5) {
      assertThat(encoded[i]).isBetween(0, TokenScanner.TOKEN_TYPES.size() - 1);
    }
  }

  private void assertToken(
      final int line, final int character, final String type, final String... modifiers) {
    final var tok = tokenAt(line, character);
    assertThat(tok).as("token at %d:%d", line, character).isNotNull();
    assertThat(tok.type()).isEqualTo(type);
    if (modifiers.length > 0) {
      assertThat(tok.modifiers()).containsExactlyInAnyOrder(modifiers);
    } else {
      assertThat(tok.modifiers()).isEmpty();
    }
  }

  private SemanticToken tokenAt(final int line, final int character) {
    return TokenScannerTestHelper.tokenAt(tokens, line, character);
  }
}
