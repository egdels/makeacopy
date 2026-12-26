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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

/** A single page that only exists on disk must be exported from its stored image. */
public class SinglePageOnDiskTest {

  private static CompletedScan stored(String id) {
    return new CompletedScan(
        id, "/data/scans/" + id + "/page.jpg", 0, null, null, null, 1L, 3000, 4000, null, 2,
        "baked");
  }

  private static CompletedScan notStoredYet(String id) {
    return new CompletedScan(id, null, 0, null, null, null, 1L, 3000, 4000, null, 1, "metadata");
  }

  @Test
  public void singleStoredPageWithoutBitmap_isExportedFromDisk() {
    CompletedScan page = stored("a");
    assertSame(page, ExportFragment.singlePageOnDisk(Collections.singletonList(page)));
  }

  @Test
  public void severalPages_orNone_areNotASinglePage() {
    assertNull(ExportFragment.singlePageOnDisk(Arrays.asList(stored("a"), stored("b"))));
    assertNull(ExportFragment.singlePageOnDisk(Collections.emptyList()));
    assertNull(ExportFragment.singlePageOnDisk(null));
  }

  @Test
  public void pageWithoutStoredImage_keepsThePreviewPath() {
    assertNull(ExportFragment.singlePageOnDisk(Collections.singletonList(notStoredYet("a"))));
  }

  @Test
  public void withoutInMemoryBitmap_keepsEverythingElse() {
    CompletedScan page =
        new CompletedScan(
            "a", "/p/page.jpg", 90, "/p/text.txt", "plain", "/p/thumb.jpg", 7L, 30, 40, null, 2,
            "baked", "pdf", 3, CompletedScan.STATUS_OCR_FAILED);
    assertEquals(page, page.withoutInMemoryBitmap());
  }
}
