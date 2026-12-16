package io.github.aglibs.lathe.analysis;

import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.util.TreePath;
import io.github.aglibs.lathe.core.IOUtil;
import io.github.aglibs.lathe.core.LatheUri;
import io.github.aglibs.lathe.core.Stopwatch;
import io.github.aglibs.lathe.core.schema.OtherLanguage;
import io.github.aglibs.lathe.core.typeindex.ClassSourceFile;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SignatureHelp;

// What the code at a cursor is and where it is declared: hover, signature help, whether the cursor
// is on a name, definition, declaration, type definition, implementations, and the functional
// interface a lambda search widens to. Reads the session's attributed analysis; keeps no state.
public final class NavigationFeatures {

  private static final Logger LOG = Logger.getLogger(NavigationFeatures.class.getName());

  private final SourceAnalysisSession session;
  private final JavaSourceCompiler compiler;
  private final SourceParser parser;
  private final DefinitionLocator definitionLocator;
  private final JavadocLocator javadocLocator;
  private final TypeHierarchyResolver typeHierarchyResolver;

  NavigationFeatures(
      final SourceAnalysisSession session,
      final JavaSourceCompiler compiler,
      final SourceParser parser,
      final DefinitionLocator definitionLocator,
      final JavadocLocator javadocLocator,
      final TypeHierarchyResolver typeHierarchyResolver) {
    this.session = session;
    this.compiler = compiler;
    this.parser = parser;
    this.definitionLocator = definitionLocator;
    this.javadocLocator = javadocLocator;
    this.typeHierarchyResolver = typeHierarchyResolver;
  }

  public SignatureHelp signatureHelp(final SourceFeatureRequest request) {
    final Optional<Cursor> at = session.cursor(request);
    if (at.isEmpty()) {
      return null;
    }

    final Cursor cur = at.get();
    final long offset =
        Positions.toOffset(
            cur.analysis().tree(), request.pos().getLine(), request.pos().getCharacter());
    return SignatureHelpResolver.resolve(
        cur.analysis(), cur.path(), offset, parser, request.allSourceRoots(), javadocLocator);
  }

  // Whether the request's position is on a name, not on a word of a comment or a literal; true
  // when the file has no analysis to check against.
  public boolean onName(final SourceFeatureRequest request) {
    return session
        .cursor(request)
        .map(
            cur ->
                IOUtil.unchecked(
                    () -> DeclarationNames.onName(cur.analysis(), cur.path(), cur.offset())))
        .orElse(true);
  }

  public Hover hover(final SourceFeatureRequest request) {
    final var t = Stopwatch.start();
    final Optional<Cursor> at = session.cursor(request);
    if (at.isEmpty()) {
      return null;
    }

    final Cursor cur = at.get();
    final CursorElements.ArgumentParameter argument =
        CursorElements.argumentParameterAt(
            cur.analysis().trees(), cur.analysis().types(), cur.path());
    if (argument != null) {
      final VariableElement param = argument.parameter();
      final var callee = (ExecutableElement) param.getEnclosingElement();
      final int index = callee.getParameters().indexOf(param);
      final List<String> paramNames = parser.resolveParamNames(callee, request.allSourceRoots());
      final var fmt = new TypeDisplayFormatter(cur.analysis().types());
      final String label =
          HoverFormatter.formatParam(
              argument.type(),
              param,
              fmt,
              paramNames,
              index,
              callee.isVarArgs() && index == callee.getParameters().size() - 1);
      LOG.fine(() -> "[hover] param=%s %dms".formatted(param, t.elapsedMs()));
      return new Hover(new MarkupContent("markdown", "```java\n%s\n```".formatted(label)));
    }

    return describe(cur, request, "hover", t);
  }

  // The element at the cursor itself, with no argument hint: what an agent asking about a named
  // symbol is answered, the symbol definition resolves.
  public Hover describe(final SourceFeatureRequest request) {
    final var t = Stopwatch.start();
    return session.cursor(request).map(cur -> describe(cur, request, "describe", t)).orElse(null);
  }

  // operation: the log's tag, so an agent's describe is told from an editor's hover.
  private Hover describe(
      final Cursor cur,
      final SourceFeatureRequest request,
      final String operation,
      final Stopwatch t) {
    final Element element = elementForNavigation(cur);
    if (unresolved(element)) {
      LOG.fine(
          () -> "[%s] %dms element=%s unresolved".formatted(operation, t.elapsedMs(), element));
      return null;
    }

    final TypeMirror type =
        cur.path() != null ? cur.analysis().trees().getTypeMirror(cur.path()) : null;
    final List<Path> allRoots = request.allSourceRoots();
    final DocReader reader = javadocLocator.reader(cur.analysis(), allRoots);
    // An undocumented constructor (an implicit one, often) is described by its class's javadoc.
    final Optional<String> javadoc =
        javadocLocator
            .markdown(element, reader)
            .or(
                () ->
                    element != null && element.getKind() == ElementKind.CONSTRUCTOR
                        ? javadocLocator.markdown(element.getEnclosingElement(), reader)
                        : Optional.empty());
    final boolean deprecationShown =
        javadoc.filter(md -> md.startsWith(JavadocMarkdownPrinter.DEPRECATED)).isPresent();
    final String doc =
        Stream.of(
                HoverFormatter.notes(
                    element, deprecationShown, cur.analysis().elements(), cur.analysis().types()),
                javadoc)
            .flatMap(Optional::stream)
            .collect(Collectors.joining("\n\n"));
    final var origin =
        request.libraries().originLabel(element, compiler.fileManager()).orElse(null);
    final var fmt = new TypeDisplayFormatter(cur.analysis().types());
    final List<String> sourceParamNames =
        element instanceof ExecutableElement exe ? parser.resolveParamNames(exe, allRoots) : null;
    LOG.fine(
        () ->
            "[%s] %dms element=%s type=%s doc=%s origin=%s"
                .formatted(operation, t.elapsedMs(), element, type, javadoc.isPresent(), origin));
    return HoverFormatter.format(element, type, doc, origin, fmt, sourceParamNames)
        .map(md -> new Hover(new MarkupContent("markdown", md)))
        .orElse(null);
  }

  // For a name it cannot resolve javac makes up an error symbol, a class bearing the name: there is
  // no declaration to describe, and the diagnostics say what is wrong. A variable declared with an
  // unresolved type is a declaration all the same.
  private static boolean unresolved(final Element element) {
    return element != null
        && (element.getKind().isClass() || element.getKind().isInterface())
        && element.asType().getKind() == TypeKind.ERROR;
  }

  // What hover and definition describe at the cursor: the type a `var` keyword stands for, the
  // constructor `new X(…)` invokes, else the element there. Rename and references keep the plain
  // element: `var` is not a name of the type.
  private static Element elementForNavigation(final Cursor cur) {
    final Element varType = CursorElements.varTypeAt(cur.analysis(), cur.path(), cur.offset());
    if (varType != null) {
      return varType;
    }

    final Element constructor =
        CursorElements.constructorAtNewClassType(cur.analysis().trees(), cur.path());
    return constructor != null ? constructor : cur.elementOrJavadocReference();
  }

  // The simple name of the functional interface under the cursor, or whose single abstract method
  // is; empty otherwise. Lets the workspace widen an implementation search to the lambdas and
  // method references that implement it.
  public Optional<String> functionalInterfaceName(final SourceFeatureRequest request) {
    final Optional<Cursor> at = session.cursor(request);
    if (at.isEmpty()) {
      return Optional.empty();
    }

    final Cursor cur = at.get();
    final var element = CursorElements.elementAt(cur.analysis().trees(), cur.path());
    if (element == null) {
      return Optional.empty();
    }

    final var owner =
        element instanceof final TypeElement type ? type : element.getEnclosingElement();
    if (!(owner instanceof final TypeElement ownerType)
        || ownerType.getKind() != ElementKind.INTERFACE) {
      return Optional.empty();
    }

    final var sam = FunctionalInterfaces.singleAbstractMethod(ownerType, cur.analysis().elements());
    return sam != null && (element == ownerType || sam.equals(element))
        ? Optional.of(ownerType.getSimpleName().toString())
        : Optional.empty();
  }

  private Optional<Location> findDefinitionLocation(
      final SourceFeatureRequest request, final Cursor cur, final Element element) {
    Optional<Location> result =
        definitionLocator.locate(
            element,
            cur.analysis().trees(),
            request.sourceRoots(),
            request.uri(),
            cur.analysis().tree());
    if (result.isEmpty()) {
      result =
          secondaryTypeSource(element, cur.analysis().elements(), request.sourceRoots())
              .flatMap(file -> declarationIn(file, element));
    }

    if (result.isEmpty()) {
      result =
          request
              .libraries()
              .externalSourceRoot(element, compiler.fileManager())
              .flatMap(root -> DefinitionLocator.findSourceFile(element, List.of(root)))
              .flatMap(file -> declarationIn(file, element));
    }

    return result;
  }

  private Optional<Location> declarationIn(final Path file, final Element element) {
    return definitionLocator
        .parsePosition(file, element)
        .map(lspPos -> new Location(LatheUri.fromPath(file), new Range(lspPos, lspPos)));
  }

  // A secondary top-level type (Helper in Foo.java) read from a class file is in no file of its
  // top-level type's name; the class file names the source it was compiled from.
  private Optional<Path> secondaryTypeSource(
      final Element element, final Elements elements, final List<Path> sourceRoots) {
    final TypeElement topLevel = DefinitionLocator.topLevelClass(element);
    if (topLevel == null) {
      return Optional.empty();
    }

    final String packageName = elements.getPackageOf(topLevel).getQualifiedName().toString();
    // A Kotlin file kept in a Java source root is no file javac can find a declaration in.
    return classFileOf(topLevel, elements)
        .flatMap(NavigationFeatures::sourceFileName)
        .filter(name -> OtherLanguage.ofFileName(name).isEmpty())
        .flatMap(name -> TypeSourceLocator.findDeclaringFile(packageName, name, sourceRoots));
  }

  // Where the compile reads a reactor class from: another module's on the module path, this
  // module's own in its compiled output, the rest on the class path.
  private Optional<JavaFileObject> classFileOf(final TypeElement type, final Elements elements) {
    final StandardJavaFileManager fm = compiler.fileManager();
    final String binaryName = elements.getBinaryName(type).toString();
    final ModuleElement module = elements.getModuleOf(type);
    try {
      final var locations = new ArrayList<JavaFileManager.Location>();
      if (module != null && !module.isUnnamed()) {
        final JavaFileManager.Location moduleLocation =
            fm.getLocationForModule(
                StandardLocation.MODULE_PATH, module.getQualifiedName().toString());
        if (moduleLocation != null) {
          locations.add(moduleLocation);
        }
      }

      locations.add(StandardLocation.CLASS_OUTPUT);
      locations.add(StandardLocation.CLASS_PATH);
      for (final JavaFileManager.Location location : locations) {
        final JavaFileObject file =
            fm.getJavaFileForInput(location, binaryName, JavaFileObject.Kind.CLASS);
        if (file != null) {
          return Optional.of(file).filter(NavigationFeatures::isReactorClassFile);
        }
      }
    } catch (final IOException | IllegalArgumentException e) {
      return Optional.empty();
    }

    return Optional.empty();
  }

  // A class read from a jar is a dependency's, whose sources are not the workspace's.
  private static boolean isReactorClassFile(final JavaFileObject classFile) {
    return "file".equals(classFile.toUri().getScheme());
  }

  private static Optional<String> sourceFileName(final JavaFileObject classFile) {
    try (final InputStream in = classFile.openInputStream()) {
      return ClassSourceFile.of(in);
    } catch (final IOException e) {
      return Optional.empty();
    }
  }

  // The declaration of the symbol at the cursor; on a call whose arguments match no overload, or
  // one still being typed (`c.greet(`), every method or constructor the call can name.
  public List<Location> definition(final SourceFeatureRequest request) {
    return definitionResult(request).locations();
  }

  // The definition and, when it finds none, whether that is because it names a JDK element while
  // the workspace has no JDK sources, or a type from a dependency without sources; one cursor and
  // element lookup serves all.
  public DefinitionResult definitionResult(final SourceFeatureRequest request) {
    final var t = Stopwatch.start();
    final Optional<Cursor> at = session.cursor(request);
    if (at.isEmpty()) {
      return DefinitionResult.none();
    }

    final Cursor cur = at.get();
    final Element element = elementForNavigation(cur);
    final Element plain = cur.elementOrJavadocReference();
    // A call javac bound stays bound unless it is still being typed, its binding then a guess.
    final Optional<TreePath> call = callAtName(cur);
    final boolean beingTyped =
        call.filter(path -> SignatureHelpResolver.beingTyped(cur.analysis(), path)).isPresent();
    final List<ExecutableElement> candidates =
        element instanceof ExecutableElement && !beingTyped
            ? List.of()
            : call.map(
                    path ->
                        SignatureHelpResolver.unresolvedOverloads(cur.analysis(), path, beingTyped))
                .orElse(List.of());
    final List<Location> overloads =
        candidates.stream()
            .flatMap(overload -> findDefinitionLocation(request, cur, overload).stream())
            .distinct()
            .toList();
    final List<Location> result =
        overloads.isEmpty()
            // A substitute with no source to show (a JDK type a `var` stands for, without JDK
            // sources) leaves the cursor's own element.
            ? findDefinitionLocation(request, cur, element)
                .or(
                    () ->
                        element == plain
                            ? Optional.empty()
                            : findDefinitionLocation(request, cur, plain))
                .stream()
                .toList()
            : overloads;

    LOG.fine(
        () ->
            "[definition] %dms element=%s overloads=%d → %s"
                .formatted(
                    t.elapsedMs(),
                    element,
                    overloads.size(),
                    result.isEmpty()
                        ? "not found"
                        : result.stream().map(NavigationFeatures::where).toList()));
    if (!result.isEmpty()) {
      return new DefinitionResult(result, false, null, null);
    }

    final LibrarySources libraries = request.libraries();
    if (libraries.jdkElementWithoutSources(element, compiler.fileManager())) {
      return new DefinitionResult(result, true, null, null);
    }

    final Optional<SourcelessDeclaration> sourceless =
        libraries.sourcelessDeclaration(element, compiler.fileManager());
    if (sourceless.isPresent()) {
      return new DefinitionResult(result, false, sourceless.get(), null);
    }

    return new DefinitionResult(
        result,
        false,
        null,
        otherLanguageDeclaration(element, cur.analysis().elements()).orElse(null));
  }

  // A class another compiler wrote into the workspace's classes names its source file, which javac
  // cannot read: Kotlin's ContinuationArgumentBinder.kt for a Java caller.
  private Optional<OtherLanguageDeclaration> otherLanguageDeclaration(
      final Element element, final Elements elements) {
    final TypeElement topLevel = DefinitionLocator.topLevelClass(element);
    if (topLevel == null) {
      return Optional.empty();
    }

    return classFileOf(topLevel, elements)
        .flatMap(NavigationFeatures::sourceFileName)
        .flatMap(
            name ->
                OtherLanguage.ofFileName(name)
                    .map(
                        language ->
                            new OtherLanguageDeclaration(
                                topLevel.getQualifiedName().toString(),
                                name,
                                language.displayName())));
  }

  // The call whose method name, or `new` type, the cursor is on.
  private static Optional<TreePath> callAtName(final Cursor cur) {
    final TreePath parent = cur.path().getParentPath();
    if (parent != null
        && parent.getLeaf() instanceof final MethodInvocationTree call
        && call.getMethodSelect() == cur.path().getLeaf()) {
      return Optional.of(parent);
    }

    return Optional.ofNullable(CursorElements.newClassAtType(cur.path()));
  }

  // The declaration of the type of the symbol at the cursor: a variable's or field's type, a
  // method's return type, a constructor's class, a type itself; an array's element type, a
  // generic's
  // declared type. Nothing for a primitive or void.
  public List<Location> typeDefinition(final SourceFeatureRequest request) {
    final var t = Stopwatch.start();
    final Optional<Cursor> at = session.cursor(request);
    if (at.isEmpty()) {
      return List.of();
    }

    final Cursor cur = at.get();
    final var element = cur.elementOrJavadocReference();
    final Optional<Location> result =
        typeOf(element, cur.analysis().types())
            .flatMap(type -> findDefinitionLocation(request, cur, type));
    LOG.fine(
        () ->
            "[typeDefinition] %dms element=%s → %s"
                .formatted(
                    t.elapsedMs(),
                    element,
                    result.map(NavigationFeatures::where).orElse("not found")));
    return result.stream().toList();
  }

  private static Optional<Element> typeOf(final Element element, final Types types) {
    if (element == null || element instanceof TypeElement) {
      return Optional.ofNullable(element);
    }

    TypeMirror type =
        element instanceof final ExecutableElement method
            ? method.getKind() == ElementKind.CONSTRUCTOR
                ? method.getEnclosingElement().asType()
                : method.getReturnType()
            : element.asType();
    while (type instanceof final ArrayType array) {
      type = array.getComponentType();
    }

    return Optional.ofNullable(types.asElement(type));
  }

  public List<Location> declaration(final SourceFeatureRequest request) {
    final var t = Stopwatch.start();
    final Optional<Cursor> at = session.cursor(request);
    if (at.isEmpty()) {
      return List.of();
    }

    final Cursor cur = at.get();
    final var element = CursorElements.elementAt(cur.analysis().trees(), cur.path());
    if (element != null) {
      final var contractOpt =
          DeclarationLocator.findContract(
              element, cur.analysis().types(), cur.analysis().elements());
      if (contractOpt.isPresent()) {
        final var contract = contractOpt.get();
        final var result = findDefinitionLocation(request, cur, contract);

        LOG.fine(
            () ->
                "[declaration] %dms element=%s contract=%s → %s"
                    .formatted(
                        t.elapsedMs(),
                        element,
                        contract,
                        result.map(NavigationFeatures::where).orElse("not found")));
        return result.stream().toList();
      }
    }

    final var fallback = findDefinitionLocation(request, cur, element);

    LOG.fine(
        () ->
            "[declaration] %dms fallback to definition %s → %s"
                .formatted(
                    t.elapsedMs(),
                    element,
                    fallback.map(NavigationFeatures::where).orElse("not found")));
    return fallback.stream().toList();
  }

  public List<Location> typeImplementations(
      final SourceFeatureRequest request, final WorkspaceTypeIndex typeIndex) {
    return typeImplementations(request, typeIndex, Set.of());
  }

  public List<Location> typeImplementations(
      final SourceFeatureRequest request,
      final WorkspaceTypeIndex typeIndex,
      final Set<String> excludedTypes) {
    final var t = Stopwatch.start();
    final Optional<Cursor> at = session.cursor(request);
    if (at.isEmpty()) {
      return List.of();
    }

    final Cursor cur = at.get();
    final var element = CursorElements.elementAt(cur.analysis().trees(), cur.path());
    if (!(element instanceof final TypeElement typeElement)) {
      return List.of();
    }

    final var binaryName = cur.analysis().elements().getBinaryName(typeElement).toString();
    final List<Path> sourceRoots = request.typeSourceRoots();
    final List<Location> results =
        typeIndex.transitiveSubtypes(binaryName).stream()
            .filter(entry -> !excludedTypes.contains(entry.binaryName()))
            .flatMap(entry -> typeHierarchyResolver.locateSource(entry, sourceRoots).stream())
            .toList();
    LOG.fine(
        () ->
            "[implementation:type] %s %dms hits=%d"
                .formatted(request.uri(), t.elapsedMs(), results.size()));
    return results;
  }

  private static String where(final Location location) {
    return "%s:%d".formatted(location.getUri(), location.getRange().getStart().getLine());
  }
}
