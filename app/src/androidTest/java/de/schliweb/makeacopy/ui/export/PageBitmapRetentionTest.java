/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.export;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import java.io.File;
import org.junit.Test;
import org.junit.runner.RunWith;

/** A stored page gives up its full bitmap unless it is still in the scan flow or shown. */
@RunWith(AndroidJUnit4.class)
public class PageBitmapRetentionTest {

  private static Bitmap bitmap() {
    return Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
  }

  private static CompletedScan page(String path, Bitmap bmp) {
    return new CompletedScan("a", path, 0, null, null, null, 1L, 4, 4, bmp, 2, "baked");
  }

  private static String storedFile() throws Exception {
    File dir = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
    File f = File.createTempFile("retention", ".jpg", dir);
    f.deleteOnExit();
    return f.getAbsolutePath();
  }

  @Test
  public void storedPage_notInUse_canRelease() throws Exception {
    CompletedScan p = page(storedFile(), bitmap());
    assertTrue(PageBitmapRetention.canRelease(p, bitmap(), bitmap()));
    assertTrue(PageBitmapRetention.canRelease(p, null, null));
    assertNull(p.withoutInMemoryBitmap().inMemoryBitmap());
  }

  @Test
  public void pageInTheScanFlow_keepsItsBitmap() throws Exception {
    Bitmap own = bitmap();
    assertFalse(PageBitmapRetention.canRelease(page(storedFile(), own), own, bitmap()));
  }

  @Test
  public void pageShownInThePreview_keepsItsBitmap() throws Exception {
    Bitmap own = bitmap();
    assertFalse(PageBitmapRetention.canRelease(page(storedFile(), own), bitmap(), own));
  }

  @Test
  public void pageNotStoredYet_keepsItsBitmap() {
    assertFalse(PageBitmapRetention.canRelease(page(null, bitmap()), null, null));
    assertFalse(
        PageBitmapRetention.canRelease(page("/nowhere/page.jpg", bitmap()), null, null));
  }

  @Test
  public void pageWithoutBitmap_nothingToRelease() throws Exception {
    assertFalse(PageBitmapRetention.canRelease(page(storedFile(), null), null, null));
    assertFalse(PageBitmapRetention.canRelease(null, null, null));
  }
}
