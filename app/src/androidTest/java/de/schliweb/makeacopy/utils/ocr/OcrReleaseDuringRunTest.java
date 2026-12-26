/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.utils.ocr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * A release of the OCR models during a run (a second run finishing, a memory trim) must not turn
 * that run into an empty result.
 */
@RunWith(AndroidJUnit4.class)
public class OcrReleaseDuringRunTest {

  private static Bitmap page() throws Exception {
    Context test = InstrumentationRegistry.getInstrumentation().getContext();
    try (InputStream in = test.getAssets().open("clean_scan.jpg")) {
      return BitmapFactory.decodeStream(in);
    }
  }

  private static OCRHelper helper() {
    OCRHelper h = new OCRHelper(InstrumentationRegistry.getInstrumentation().getTargetContext());
    h.setLanguage("latin");
    return h;
  }

  @Test
  public void releaseDuringARun_resultIsComplete() throws Exception {
    Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
    Bitmap bmp = page();
    OCRHelper h = helper();
    String expected = h.runOcrWithWords(bmp).text;
    assertTrue("the page has text", expected.length() > 100);

    for (int i = 0; i < 8; i++) {
      final int delayMs = 20 + i * 40;
      Thread release =
          new Thread(
              () -> {
                try {
                  Thread.sleep(delayMs);
                } catch (InterruptedException ignored) {
                  // run the release anyway
                }
                PaddleEngineProvider.releaseAll(app);
              });
      release.start();
      String text = h.runOcrWithWords(bmp).text;
      release.join();
      assertEquals("release " + delayMs + " ms into the run", expected, text);
    }
  }

  @Test
  public void twoRunsAtOnce_bothComplete() throws Exception {
    Bitmap bmp = page();
    String expected = helper().runOcrWithWords(bmp).text;

    for (int i = 0; i < 4; i++) {
      AtomicReference<String> other = new AtomicReference<>();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread second =
          new Thread(
              () -> {
                try {
                  OCRHelper h = helper();
                  other.set(h.runOcrWithWords(bmp).text);
                  h.shutdown();
                } catch (Throwable t) {
                  failure.set(t);
                }
              });
      second.start();
      OCRHelper h = helper();
      String text = h.runOcrWithWords(bmp).text;
      h.shutdown();
      second.join();
      assertEquals(null, failure.get());
      assertEquals(expected, text);
      assertEquals(expected, other.get());
    }
  }
}
