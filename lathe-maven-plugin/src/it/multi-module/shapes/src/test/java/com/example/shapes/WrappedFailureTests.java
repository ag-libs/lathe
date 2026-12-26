package com.example.shapes;

import org.junit.jupiter.api.Test;

// Fails on purpose, with a cause, below the test method. The build's filter leaves the class out.
class WrappedFailureTests {

  @Test
  void open_missingFile_failsWithItsCause() {
    open();
  }

  private static void open() {
    try {
      read();
    } catch (final IllegalStateException e) {
      throw new IllegalArgumentException("cannot open", e);
    }
  }

  private static void read() {
    throw new IllegalStateException("no such file");
  }
}
