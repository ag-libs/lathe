package com.example;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

public class LegacyTest {

  // Leaves a mark where it ran: no capture-only build may.
  @Test
  public void runs() throws Exception {
    Files.writeString(Path.of("ran.txt"), "ran");
  }
}
