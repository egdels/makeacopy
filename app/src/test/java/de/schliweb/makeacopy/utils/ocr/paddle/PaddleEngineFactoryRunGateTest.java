/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.utils.ocr.paddle;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** A release of the shared sessions waits for recognition runs that are still using them. */
public class PaddleEngineFactoryRunGateTest {

  @Test
  public void releaseWhileIdle_happensAtOnce() {
    PaddleEngineFactory.releaseAll();
    assertFalse(PaddleEngineFactory.isReleasePending());
  }

  @Test
  public void releaseDuringARun_waitsForItsEnd() {
    PaddleEngineFactory.beginRun();
    try {
      PaddleEngineFactory.releaseAll();
      assertTrue(PaddleEngineFactory.isReleasePending());
    } finally {
      PaddleEngineFactory.endRun();
    }
    assertFalse(PaddleEngineFactory.isReleasePending());
  }

  @Test
  public void releaseDuringTwoRuns_waitsForTheLastOne() {
    PaddleEngineFactory.beginRun();
    PaddleEngineFactory.beginRun();
    PaddleEngineFactory.releaseAll();
    PaddleEngineFactory.endRun();
    assertTrue("one run is still using the sessions", PaddleEngineFactory.isReleasePending());
    PaddleEngineFactory.endRun();
    assertFalse(PaddleEngineFactory.isReleasePending());
  }
}
