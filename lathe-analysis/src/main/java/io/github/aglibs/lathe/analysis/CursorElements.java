package io.github.aglibs.lathe.analysis;

import com.sun.source.tree.AnnotatedTypeTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.YieldTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import io.github.aglibs.validcheck.ValidCheck;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Types;

// The tree path and element at a cursor: the element a position names, an enum constant, the
// constructor of `new X()`, the parameter an argument binds to, statically imported members.
public final class CursorElements {

  private CursorElements() {}

  public static TreePath pathAt(
      final Trees trees, final CompilationUnitTree cu, final long offset) {
    final var positions = trees.getSourcePositions();
    final var result = new AtomicReference<TreePath>();
    final var size = new AtomicLong(Long.MAX_VALUE);

    new TreePathScanner<Void, Void>() {
      @Override
      public Void scan(final Tree tree, final Void unused) {
        if (tree == null || GeneratedCode.isGenerated(tree)) {
          return null;
        }
        final long start = positions.getStartPosition(cu, tree);
        final long end = positions.getEndPosition(cu, tree);
        if (start <= offset && offset < end) {
          final long span = end - start;
          if (span <= size.get()) {
            size.set(span);
            result.set(new TreePath(getCurrentPath(), tree));
          }
        }
        return super.scan(tree, unused);
      }
    }.scan(cu, null);

    return enumConstantAt(trees, cu, result.get(), offset);
  }

  // A constant with a body, `RED { … }`, is a variable initialised by `new Color() { … }`, whose
  // anonymous class tree javac starts at the constant's name; on the name, before the `new`
  // itself, the tree meant is the constant.
  private static TreePath enumConstantAt(
      final Trees trees, final CompilationUnitTree cu, final TreePath path, final long offset) {
    final TreePath creation =
        path != null && path.getLeaf() instanceof ClassTree ? path.getParentPath() : null;
    if (creation == null
        || !(creation.getLeaf() instanceof NewClassTree)
        || !(creation.getParentPath().getLeaf() instanceof VariableTree)
        || offset >= trees.getSourcePositions().getStartPosition(cu, creation.getLeaf())) {
      return path;
    }

    final var element = trees.getElement(creation.getParentPath());
    return element != null && element.getKind() == ElementKind.ENUM_CONSTANT
        ? creation.getParentPath()
        : path;
  }

  public static Element elementAt(final Trees trees, final TreePath path) {
    TreePath p = path;
    while (p != null) {
      final var element = trees.getElement(p);
      if (element != null && element.getKind() != ElementKind.PACKAGE) {
        return element;
      }

      // A package segment of a qualified name (`util` in `java.util.Locale`) names the package,
      // never the type the name goes on to: no element, as on the package line (EG-124).
      if (element != null && isName(p.getLeaf())) {
        return null;
      }

      if (p.getLeaf() instanceof final MethodInvocationTree inv) {
        final var sel = trees.getElement(new TreePath(p, inv.getMethodSelect()));
        if (sel != null) {
          return sel;
        }
      }
      if (p.getLeaf() instanceof final ImportTree imp && imp.isStatic()) {
        return resolveStaticImportMember(trees, p, imp);
      }
      p = p.getParentPath();
    }
    return null;
  }

  private static boolean isName(final Tree tree) {
    return tree instanceof IdentifierTree || tree instanceof MemberSelectTree;
  }

  /**
   * The invoked constructor when {@code path} sits on the type-name of a {@code new XXX(...)}
   * expression, else null. {@link #elementAt} resolves that identifier to the type element (all its
   * uses), so references/definition callers consult this first to prefer the constructor's call
   * sites. Returns null when the cursor is on the arguments or class body of the {@code new}, or
   * when the enclosing element is not a constructor.
   */
  static Element constructorAtNewClassType(final Trees trees, final TreePath path) {
    final TreePath creationPath = newClassAtType(path);
    if (creationPath == null) {
      return null;
    }

    final Element element = newClassConstructor(trees, creationPath);
    return element != null && element.getKind() == ElementKind.CONSTRUCTOR ? element : null;
  }

  // The `new` expression whose created type the path is on.
  static TreePath newClassAtType(final TreePath path) {
    final TreePath creationPath = TreePaths.nearest(path, NewClassTree.class);
    return creationPath != null
            && path.getLeaf() == newClassType((NewClassTree) creationPath.getLeaf())
        ? creationPath
        : null;
  }

  // The type a `var` declaration declares when the offset is on its `var` keyword, else null; also
  // null for a primitive, array or unresolved type, which has no declaration to show.
  static Element varTypeAt(
      final AttributedFileAnalysis analysis, final TreePath path, final long offset) {
    final TreePath variablePath = TreePaths.nearest(path, VariableTree.class);
    if (variablePath == null) {
      return null;
    }

    // The keyword comes before the initializer: a cursor in it, often far into the file, is not on
    // the keyword, and the source need not be read.
    final var variable = (VariableTree) variablePath.getLeaf();
    final var positions = analysis.trees().getSourcePositions();
    if (variable.getInitializer() != null
        && offset >= positions.getStartPosition(analysis.tree(), variable.getInitializer())) {
      return null;
    }

    final long start = DeclarationNames.varKeywordStart(analysis, variable);
    if (start < 0 || offset < start || offset >= start + DeclarationNames.VAR.length()) {
      return null;
    }

    final TypeMirror type = analysis.trees().getTypeMirror(variablePath);
    return type != null && type.getKind() == TypeKind.DECLARED
        ? ((DeclaredType) type).asElement()
        : null;
  }

  static Tree newClassType(final NewClassTree creation) {
    Tree type = creation.getIdentifier();
    while (true) {
      if (type instanceof final ParameterizedTypeTree parameterized) {
        type = parameterized.getType();
      } else if (type instanceof final AnnotatedTypeTree annotated) {
        type = annotated.getUnderlyingType();
      } else {
        return type;
      }
    }
  }

  // javac binds an anonymous creation to its synthetic constructor. Its attributed delegation
  // identifies the superclass overload without guessing from erased or inferred argument types.
  static Element newClassConstructor(final Trees trees, final TreePath path) {
    final Element constructor = trees.getElement(path);
    if (!(path.getLeaf() instanceof final NewClassTree creation)
        || creation.getClassBody() == null
        || constructor == null) {
      return constructor;
    }

    if (creation.getClassBody().getExtendsClause() == null) {
      return null;
    }

    final var constructorPath = trees.getPath(constructor);
    if (constructorPath == null
        || !(constructorPath.getLeaf() instanceof final MethodTree method)
        || method.getBody() == null) {
      return constructor;
    }

    final var bodyPath = new TreePath(constructorPath, method.getBody());
    for (final var statement : method.getBody().getStatements()) {
      if (!(statement instanceof final ExpressionStatementTree expression)
          || !(expression.getExpression() instanceof MethodInvocationTree)) {
        continue;
      }

      final var callPath =
          new TreePath(new TreePath(bodyPath, statement), expression.getExpression());
      final Element delegated = trees.getElement(callPath);
      if (delegated != null && delegated.getKind() == ElementKind.CONSTRUCTOR) {
        return delegated;
      }
    }

    return constructor;
  }

  private static Element resolveStaticImportMember(
      final Trees trees, final TreePath impPath, final ImportTree imp) {
    return staticImportMembers(trees, impPath, imp).stream().findFirst().orElse(null);
  }

  // Every member a single static import names: overloads, and a field of the same name, alike.
  public static List<Element> staticImportMembers(
      final Trees trees, final TreePath impPath, final ImportTree imp) {
    if (!(imp.getQualifiedIdentifier() instanceof final MemberSelectTree ms)) {
      return List.of();
    }
    final var msPath = new TreePath(impPath, ms);
    final var exprPath = new TreePath(msPath, ms.getExpression());
    if (!(trees.getTypeMirror(exprPath) instanceof final DeclaredType dt)) {
      return List.of();
    }
    final var memberName = ms.getIdentifier().toString();
    return dt.asElement().getEnclosedElements().stream()
        .filter(e -> e.getSimpleName().contentEquals(memberName))
        .map(Element.class::cast)
        .toList();
  }

  // The parameter an argument at the cursor binds to, with its callee's type as seen from the
  // call's receiver (`E` reads `Owner` on a `List<Owner>`); the declared type where no receiver
  // fixes it.
  public record ArgumentParameter(VariableElement parameter, TypeMirror type) {

    public ArgumentParameter {
      ValidCheck.check().notNull(parameter, "parameter").notNull(type, "type").validate();
    }
  }

  public static ArgumentParameter argumentParameterAt(
      final Trees trees, final Types types, final TreePath path) {
    if (path == null) {
      return null;
    }

    final var leafElement = trees.getElement(path);
    if (leafElement != null && masksParameterContext(leafElement, types)) {
      return null;
    }

    TreePath argPath = path;
    TreePath parent = path.getParentPath();
    while (parent != null) {
      // Inside a method reference the cursor names its own symbol (the receiver of `x::m`, or m),
      // not the argument value the callee parameter describes. The lambda itself is the argument,
      // its body not.
      final Tree inner = argPath.getLeaf();
      if (inner instanceof MemberReferenceTree
          || ownStatement(inner)
          || inner instanceof LambdaExpressionTree && argPath != path) {
        return null;
      }

      final var leaf = parent.getLeaf();
      if (leaf instanceof final MethodInvocationTree inv) {
        final var receiver =
            inv.getMethodSelect() instanceof final MemberSelectTree select
                ? trees.getTypeMirror(
                    new TreePath(new TreePath(parent, select), select.getExpression()))
                : null;
        return bound(
            types,
            trees.getElement(new TreePath(parent, inv.getMethodSelect())),
            receiver,
            indexIn(inv.getArguments(), inner));
      }

      if (leaf instanceof final NewClassTree nc) {
        return bound(
            types,
            trees.getElement(parent),
            trees.getTypeMirror(parent),
            indexIn(nc.getArguments(), inner));
      }

      argPath = parent;
      parent = parent.getParentPath();
    }

    return null;
  }

  // A statement in an argument (a declaration, a class body, a statement of a lambda's or a switch
  // block's) is no argument's value; a switch block's `yield`, and the block and case around it,
  // give the value. javac's case tree is a statement too.
  private static boolean ownStatement(final Tree tree) {
    return tree instanceof StatementTree
        && !(tree instanceof YieldTree)
        && !(tree instanceof BlockTree)
        && !(tree instanceof CaseTree);
  }

  private static ArgumentParameter bound(
      final Types types, final Element element, final TypeMirror receiver, final int index) {
    if (!(element instanceof final ExecutableElement callee)
        || index < 0
        || index >= callee.getParameters().size()) {
      return null;
    }

    final ExecutableType seen = HoverFormatter.asSeenFrom(types, receiver, callee);
    return new ArgumentParameter(
        callee.getParameters().get(index), seen.getParameterTypes().get(index));
  }

  /**
   * Suppresses the argument param-hint when the cursor's own element is a named symbol worth
   * showing on its own — types, fields, enum constants, and a record component referenced inside
   * the compact constructor. javac models that component reference as the canonical-constructor
   * {@code PARAMETER}, so without this it would show the callee's parameter instead of the
   * component (as a backing-field read elsewhere in the record body already does).
   */
  private static boolean masksParameterContext(final Element element, final Types types) {
    return switch (element.getKind()) {
      case ANNOTATION_TYPE, CLASS, ENUM, ENUM_CONSTANT, FIELD, INTERFACE, RECORD -> true;
      case PARAMETER -> isRecordComponentParameter(element, types);
      default -> false;
    };
  }

  // Inside a compact constructor a component reads as the parameter of its own name.
  private static boolean isRecordComponentParameter(final Element parameter, final Types types) {
    if (!isCanonicalConstructorParameter(parameter, types)) {
      return false;
    }

    final var constructor = (ExecutableElement) parameter.getEnclosingElement();
    final int index = constructor.getParameters().indexOf(parameter);
    final var record = (TypeElement) constructor.getEnclosingElement();
    return parameter
        .getSimpleName()
        .contentEquals(record.getRecordComponents().get(index).getSimpleName());
  }

  // A record's canonical constructor takes its components' types in order, whatever the names.
  static boolean isCanonicalConstructorParameter(final Element parameter, final Types types) {
    final var constructor = parameter.getEnclosingElement();
    if (constructor.getKind() != ElementKind.CONSTRUCTOR
        || constructor.getEnclosingElement().getKind() != ElementKind.RECORD) {
      return false;
    }

    final List<? extends RecordComponentElement> components =
        ((TypeElement) constructor.getEnclosingElement()).getRecordComponents();
    final List<? extends VariableElement> params =
        ((ExecutableElement) constructor).getParameters();
    return params.size() == components.size()
        && IntStream.range(0, params.size())
            .allMatch(i -> types.isSameType(params.get(i).asType(), components.get(i).asType()));
  }

  private static int indexIn(final List<? extends Tree> list, final Tree target) {
    return IntStream.range(0, list.size())
        .filter(i -> list.get(i) == target)
        .findFirst()
        .orElse(-1);
  }
}
