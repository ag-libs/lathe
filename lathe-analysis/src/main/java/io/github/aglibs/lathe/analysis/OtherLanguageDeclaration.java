package io.github.aglibs.lathe.analysis;

import io.github.aglibs.validcheck.ValidCheck;

// A workspace type another compiler wrote (Kotlin, Groovy), by its qualified name, the source file
// its class file names and that file's language: javac cannot read the source, so navigating to it
// says where it is declared instead.
public record OtherLanguageDeclaration(String typeName, String sourceFileName, String language) {

  public OtherLanguageDeclaration {
    ValidCheck.check()
        .notBlank(typeName, "typeName")
        .notBlank(sourceFileName, "sourceFileName")
        .notBlank(language, "language")
        .validate();
  }
}
