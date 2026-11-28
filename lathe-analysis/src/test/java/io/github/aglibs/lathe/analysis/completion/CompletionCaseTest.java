package io.github.aglibs.lathe.analysis.completion;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Stream;
import org.eclipse.lsp4j.CompletionItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class CompletionCaseTest extends CompletionTestSupport {

  @Test
  void completion_caseInSealedSwitch_offersPermittedSubtypes() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            sealed interface Shape permits Circle, Square {}
            record Circle() implements Shape {}
            record Square() implements Shape {}
            class Test {
              String describe(Shape s) {
                return switch (s) {
                  case §
                };
              }
            }""");

    assertThat(labels(items))
        .contains("Circle", "Square")
        .doesNotContain("String", "StringBuilder");
    assertThat(itemLabeled(items, "Circle"))
        .hasValueSatisfying(i -> assertThat(i.getInsertText()).isEqualTo("Circle circle ->"));
  }

  @Test
  void completion_caseInEnumSwitch_unchanged() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            enum Color { RED, GREEN, BLUE }
            class Test {
              String describe(Color c) {
                return switch (c) {
                  case §
                };
              }
            }""");

    assertThat(labels(items)).contains("RED", "GREEN", "BLUE");
  }

  // CQ-0079: typed line by line, the switch block is not closed yet, and the next statement
  // follows.
  @ParameterizedTest(name = "{0}")
  @MethodSource("unclosedSwitchLabels")
  void completion_memberAccessInUnclosedSwitchLabel_offersTheReceiversMembers(
      final String label, final String source) {
    assertThat(labels(fixture.complete(source))).as(label).contains("isEmpty");
  }

  static Stream<Arguments> unclosedSwitchLabels() {
    return Stream.of(
        unclosedSwitch("arrowCase", "case String str -> str.§"),
        unclosedSwitch("defaultArrow", "default -> text.§"),
        unclosedSwitch("colonCase", "case String str:\n        str.§"),
        unclosedSwitch("stringLabel", "case \"a;b\" -> text.§"),
        unclosedSwitch("escapedQuoteInStringLabel", "case \"x\\\";y\" -> text.§"),
        unclosedSwitch("charLabel", "case ';' -> text.§"),
        unclosedSwitch("braceCharLabel", "case '}' -> text.§"),
        unclosedSwitch("escapedQuoteCharLabel", "case '\\'' -> text.§"));
  }

  // A guard and a record pattern are Java 21's; the fixture compiles at the test JDK's level.
  @ParameterizedTest(name = "{0}")
  @MethodSource("unclosedJava21SwitchLabels")
  @EnabledForJreRange(min = JRE.JAVA_21)
  void completion_memberAccessInUnclosedJava21SwitchLabel_offersTheReceiversMembers(
      final String label, final String source) {
    assertThat(labels(fixture.complete(source))).as(label).contains("isEmpty");
  }

  static Stream<Arguments> unclosedJava21SwitchLabels() {
    return Stream.of(
        unclosedSwitch("guardedArrowCase", "case String str when str.length() > 2 -> str.§"),
        unclosedSwitch("recordPattern", "case Box(String inner) -> inner.§"));
  }

  private static Arguments unclosedSwitch(final String label, final String caseLine) {
    return Arguments.of(
        label,
        """
        record Box(String inner) {}
        class Test {
          int next;
          void m(Object o, String text) {
            switch (o) {
              %s
            next = 1;
          }
        }"""
            .formatted(caseLine));
  }

  // A lambda's arrow and a ternary's colon still end an expression, not a statement.
  @Test
  void completion_memberAccessInLambdaBodyBeforeAStatement_offersTheReceiversMembers() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            class Test {
              int next;
              void m(java.util.List<String> list) {
                list.forEach(s -> s.§);
                next = 1;
              }
            }""");

    assertThat(labels(items)).contains("isEmpty");
  }

  @Test
  void completion_memberAccessAfterTernaryColon_offersTheReceiversMembers() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            class Test {
              int next;
              void m(boolean b, String s) {
                int n = b ? 0 : s.§
                next = 1;
              }
            }""");

    assertThat(labels(items)).contains("length");
  }

  // As in the editor, the analysis is the file's before the switch was typed: the receiver resolves
  // on a reattribution of the edited text, whose switch block is still open.
  @Test
  void completion_memberAccessInUnclosedSwitchLabelAfterAnEdit_offersTheReceiversMembers() {
    final String before =
        """
        class Test {
          int next;
          void m(Object o) {
            next = 1;
          }
          void n() {}
        }""";
    final List<CompletionItem> items =
        fixture.completeWithCache(
            before,
            """
            class Test {
              int next;
              void m(Object o) {
                switch (o) {
                  case String str -> str.§
                next = 1;
              }
              void n() {}
            }""");

    assertThat(labels(items)).contains("isEmpty");
  }

  @Test
  void completion_memberAccessInClosedSwitchLabelAfterAnEdit_offersTheReceiversMembers() {
    final String before =
        """
        class Test {
          void m(Object o) {
          }
        }""";
    final List<CompletionItem> items =
        fixture.completeWithCache(
            before,
            """
            class Test {
              void m(Object o) {
                switch (o) {
                  case String str -> str.§
                  default -> { }
                }
              }
            }""");

    assertThat(labels(items)).contains("isEmpty");
  }

  // A block typed line by line, not closed yet, before the class's other members: the receiver
  // resolves, a type of the enclosing class among them.
  @ParameterizedTest(name = "{0}")
  @MethodSource("unclosedBlocks")
  void completion_memberAccessInUnclosedBlockAfterAnEdit_offersTheReceiversMembers(
      final String label, final String block, final String member) {
    final String before =
        """
        class Test {
          static class Nested { int width() { return 0; } }
          int next;
          void m(Object o, Nested nested) {
            next = 1;
          }
          void n() {}
        }""";
    final List<CompletionItem> items =
        fixture.completeWithCache(
            before,
            """
            class Test {
              static class Nested { int width() { return 0; } }
              int next;
              void m(Object o, Nested nested) {
                %s
                next = 1;
              }
              void n() {}
            }"""
                .formatted(block));

    assertThat(labels(items)).as(label).contains(member);
  }

  static Stream<Arguments> unclosedBlocks() {
    return Stream.of(
        Arguments.of("switchOnNestedType", "switch (o) {\n case Nested w -> w.§", "width"),
        Arguments.of("ifBlock", "if (next > 0) {\n nested.§", "width"),
        Arguments.of("lambdaBlock", "Runnable r = () -> {\n nested.§", "width"),
        Arguments.of("forBlock", "for (int i = 0; i < 2; i++) {\n nested.§", "width"));
  }

  // Where the switch is closed, or text follows the cursor on its line, the injection is the
  // usual one: no `;` is forced into the label's expression.
  @ParameterizedTest(name = "{0}")
  @MethodSource("switchLabelsKeepingTheirExpression")
  void completion_memberAccessInASwitchLabelsExpression_offersTheReceiversMembers(
      final String label, final String source, final String member) {
    assertThat(labels(fixture.complete(source))).as(label).contains(member);
  }

  static Stream<Arguments> switchLabelsKeepingTheirExpression() {
    return Stream.of(
        Arguments.of(
            "textAfterOnTheLine",
            """
            class Test {
              int m(Object o) {
                return switch (o) {
                  case String s -> s.§ + 1;
                  default -> 0;
                };
              }
            }""",
            "length"),
        Arguments.of(
            "chainAfterTheToken",
            """
            class Test {
              void m(Object o) {
                switch (o) {
                  case String s -> s.toU§.trim();
                  default -> {}
                }
              }
            }""",
            "toUpperCase"),
        Arguments.of(
            "arrayIndexInAnOpenSwitch",
            """
            class Test {
              int next;
              void m(Object o, int[] arr, java.util.List<String> list) {
                switch (o) {
                  case Integer i -> arr[list.§
                next = 1;
              }
            }""",
            "size"),
        Arguments.of(
            "closedSwitchWithABraceOpenLater",
            """
            class Test {
              void m(Object o) {
                switch (o) {
                  case String s -> s.§
                  default -> {}
                }
              }

              void k(boolean b) {
                if (b) {
              }
            }""",
            "isEmpty"));
  }

  // CQ-0082: with the switch closed, as an editor with auto-pairs leaves it, a case of a switch
  // statement is a statement position, so a void member is offered as in a block.
  @ParameterizedTest(name = "{0}")
  @MethodSource("closedSwitchStatementLabels")
  void completion_voidMemberInClosedSwitchStatementLabel_isOffered(
      final String label, final String switchBody) {
    assertThat(labels(fixture.complete(closedSwitch(switchBody)))).as(label).contains("clear");
  }

  static Stream<Arguments> closedSwitchStatementLabels() {
    return Stream.of(
        Arguments.of("arrowCaseWithAPrefix", "case \"a\" -> list.cl§"),
        Arguments.of("arrowCase", "case \"a\" -> list.§"),
        Arguments.of("textAfterTheCursor", "case \"a\" -> list.cl§;"),
        Arguments.of("defaultArrowBeforeACase", "default -> list.cl§\n      case \"b\" -> { }"),
        Arguments.of("colonCaseBeforeBreak", "case \"a\":\n        list.cl§\n        break;"));
  }

  // A type pattern in a switch is Java 21's; the fixture compiles at the test JDK's level.
  @Test
  @EnabledForJreRange(min = JRE.JAVA_21)
  void completion_voidMemberInClosedSwitchStatementPatternLabel_isOffered() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            class Test {
              void m(Object o) {
                switch (o) {
                  case java.util.List<?> l -> l.cl§
                  default -> { }
                }
              }
            }""");

    assertThat(labels(items)).contains("clear");
  }

  // As in the editor, the analysis is the file's before the switch was typed.
  @Test
  void completion_voidMemberInClosedSwitchLabelAfterAnEdit_isOffered() {
    final String before =
        """
        class Test {
          void m(String text, java.util.List<String> list) {
          }
        }""";
    final List<CompletionItem> items =
        fixture.completeWithCache(before, closedSwitch("case \"a\" -> list.cl§"));

    assertThat(labels(items)).contains("clear");
  }

  // A statement may start with a type, as in a block.
  @Test
  void completion_typeNameInClosedSwitchStatementLabel_offersTheType() {
    assertThat(labels(fixture.complete(closedSwitch("case \"a\" -> Str§")))).contains("String");
  }

  // A value inside a case's statement stays a value, as in a block: no void member there.
  @ParameterizedTest(name = "{0}")
  @MethodSource("valuesInClosedSwitchStatementLabels")
  void completion_valueInClosedSwitchStatementLabel_leavesOutVoidMembers(
      final String label, final String switchBody) {
    assertThat(labels(fixture.complete(closedSwitch(switchBody))))
        .as(label)
        .contains("isEmpty")
        .doesNotContain("clear");
  }

  static Stream<Arguments> valuesInClosedSwitchStatementLabels() {
    return Stream.of(
        Arguments.of(
            "forEachIterableInAColonCase",
            "case \"a\":\n        for (String s : list.§) { }\n        break;"),
        Arguments.of(
            "comparisonOperandInAColonCase",
            "case \"a\":\n        boolean ok = 0 < list.§;\n        break;"));
  }

  // A colon case's `yield` in a switch expression is the switch's value.
  @Test
  void completion_memberInSwitchExpressionColonYield_leavesOutVoidMembers() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            class Test {
              boolean m(String text, java.util.List<String> list) {
                return switch (text) {
                  case "a":
                    yield list.§;
                  default:
                    yield false;
                };
              }
            }""");

    assertThat(labels(items)).contains("isEmpty").doesNotContain("clear");
  }

  // A switch expression's arrow body is the switch's value: no void member there.
  @Test
  void completion_memberInSwitchExpressionArrowBody_leavesOutVoidMembers() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            class Test {
              boolean m(String text, java.util.List<String> list) {
                return switch (text) {
                  case "a" -> list.§;
                  default -> false;
                };
              }
            }""");

    assertThat(labels(items)).contains("isEmpty").doesNotContain("clear");
  }

  // CQ-0086: javac reads `list.` and the next line's `yield` as a declaration of type
  // `list.yield`, unless the member access ends there.
  @ParameterizedTest(name = "{0}")
  @MethodSource("memberAccessesBeforeAStatement")
  void completion_memberAccessOnTheLineBeforeAStatement_offersTheReceiversMembers(
      final String label, final String body) {
    final String source =
        """
        class Test {
          int m(String text, java.util.List<String> list) {
            return switch (text) {
              %s
              default -> 0;
            };
          }
        }"""
            .formatted(body);

    assertThat(labels(fixture.complete(source))).as(label).contains("isEmpty", "size");
  }

  // The next line of a switch expression's arrow body is a label, not a declaration: the body
  // stays the switch's value.
  @Test
  void completion_memberAccessEndingAnArrowBodyLine_leavesOutVoidMembers() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            class Test {
              boolean m(String text, java.util.List<String> list) {
                return switch (text) {
                  case "a" -> list.§
                  default -> false;
                };
              }
            }""");

    assertThat(labels(items)).contains("isEmpty").doesNotContain("clear");
  }

  // The gap's own shape: an enum local before a `yield` that names it.
  @Test
  void completion_enumLocalBeforeAYieldNamingIt_offersItsMembers() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            enum Kind { ROUND, ANGULAR }
            class Test {
              Kind m(String text) {
                return switch (text) {
                  case "a" -> {
                    Kind k = Kind.ANGULAR;
                    k.§
                    yield k;
                  }
                  default -> Kind.ROUND;
                };
              }
            }""");

    assertThat(labels(items)).contains("name", "ordinal");
  }

  // A switch statement's colon case before an assignment is a statement: void members too.
  @Test
  void completion_memberAccessInColonCaseBeforeAnAssignment_offersVoidMembers() {
    final List<CompletionItem> items =
        fixture.complete(
            closedSwitch("case \"a\":\n        list.§\n        text = \"b\";\n        break;"));

    assertThat(labels(items)).contains("isEmpty", "clear");
  }

  // A receiver of an unresolved type is no misread declaration: it still completes nothing.
  @Test
  void completion_receiverOfAnUnresolvedTypeBeforeAYield_offersNothing() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            class Test {
              int m(String text, Missing missing) {
                return switch (text) {
                  case "a" -> {
                    missing.§
                    yield 1;
                  }
                  default -> 0;
                };
              }
            }""");

    assertThat(labels(items)).isEmpty();
  }

  static Stream<Arguments> memberAccessesBeforeAStatement() {
    return Stream.of(
        Arguments.of(
            "arrowBlockYield", "case \"a\" -> {\n        list.§\n        yield 1;\n      }"),
        Arguments.of("colonCaseYield", "case \"a\":\n        list.§\n        yield 1;"),
        Arguments.of(
            "colonCaseYieldWithValue", "case \"a\":\n        list.§\n        yield list.size();"),
        Arguments.of(
            "arrowBlockYieldWithValue",
            "case \"a\" -> {\n        list.§\n        yield list.size();\n      }"),
        Arguments.of(
            "arrowBlockDeclaration",
            "case \"a\" -> {\n        list.§\n        int n = 1;\n        yield n;\n      }"));
  }

  private static String closedSwitch(final String switchBody) {
    return """
        class Test {
          void m(String text, java.util.List<String> list) {
            switch (text) {
              %s
            }
          }
        }"""
        .formatted(switchBody);
  }

  // The sentinel in a guard is not the label's body.
  @Test
  @EnabledForJreRange(min = JRE.JAVA_21)
  void completion_memberAccessInASwitchGuard_offersTheReceiversMembers() {
    final List<CompletionItem> items =
        fixture.complete(
            """
            class Test {
              int m(Object o) {
                return switch (o) {
                  case String s when s.length() < s.§ -> 0;
                  default -> 1;
                };
              }
            }""");

    assertThat(labels(items)).contains("length");
  }
}
