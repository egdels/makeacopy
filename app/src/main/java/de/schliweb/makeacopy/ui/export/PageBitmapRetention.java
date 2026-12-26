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

import android.graphics.Bitmap;
import androidx.annotation.Nullable;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import java.io.File;

/** Decides whether a session page still needs its full in-memory bitmap. */
final class PageBitmapRetention {

  private PageBitmapRetention() {}

  /**
   * A page can give up its bitmap once its image is stored, unless the bitmap is still the one in
   * the scan flow (the OCR state in memory belongs to that page, matched by bitmap identity) or the
   * one shown in the preview (the active page is found by bitmap identity).
   */
  static boolean canRelease(
      @Nullable CompletedScan page, @Nullable Bitmap inScanFlow, @Nullable Bitmap shown) {
    if (page == null) return false;
    Bitmap own = page.inMemoryBitmap();
    if (own == null || own == inScanFlow || own == shown) return false;
    String path = page.filePath();
    return path != null && new File(path).isFile();
  }
}
