/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.settings;

import static org.junit.Assert.assertEquals;

import java.util.List;
import org.junit.Test;

public class ProfileNamesTest {

  @Test
  public void aProposedNameIsTheFirstFreeOne() {
    // why: "Duplicate" proposed the same name every time.
    // catches: counting the profiles, comparing with case, or stacking "(2) (2)".
    List<String> names = List.of("Receipts", "receipts (2)", "Receipts (4)", "2027 (5)");

    assertEquals("Books", ProfileNames.free("Books", names));
    assertEquals("Receipts (3)", ProfileNames.free("Receipts", names));
    assertEquals("Receipts (3)", ProfileNames.free("Receipts (4)", names));
    assertEquals("2027 (2)", ProfileNames.free("2027 (5)", names));
  }
}
