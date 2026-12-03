/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.export.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.FrameLayout;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import de.schliweb.makeacopy.R;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The page strip of the export screen must never draw the in-memory page bitmap itself: a page
 * above 100 MB crashed it in {@code RecordingCanvas.throwIfCannotDraw} (Play vitals, 4.10.0), and
 * so would a page its owner recycled.
 */
@RunWith(AndroidJUnit4.class)
public class ExportPagesAdapterThumbnailInstrumentedTest {

  private static final ExportPagesAdapter.Callbacks NO_CALLBACKS =
      new ExportPagesAdapter.Callbacks() {
        @Override
        public void onRemoveClicked(int position) {}

        @Override
        public void onPageClicked(int position) {}

        @Override
        public void onReorder(int fromPosition, int toPosition) {}

        @Override
        public void onOcrRequested(int position) {}
      };

  private static CompletedScan scanOf(Bitmap page, int rotationDeg) {
    return new CompletedScan(
        UUID.randomUUID().toString(),
        null,
        rotationDeg,
        null,
        null,
        null,
        System.currentTimeMillis(),
        page.getWidth(),
        page.getHeight(),
        page,
        1,
        "metadata");
  }

  /** Binds {@code scan} to a fresh strip cell and returns what its thumbnail shows. */
  private static Drawable bind(CompletedScan scan) {
    AtomicReference<Drawable> shown = new AtomicReference<>();
    InstrumentationRegistry.getInstrumentation()
        .runOnMainSync(
            () -> {
              Context ctx =
                  new ContextThemeWrapper(
                      InstrumentationRegistry.getInstrumentation().getTargetContext(),
                      R.style.Theme_MakeACopy);
              ExportPagesAdapter adapter = new ExportPagesAdapter(NO_CALLBACKS);
              adapter.submitList(List.of(scan));
              ExportPagesAdapter.PageVH holder =
                  adapter.onCreateViewHolder(new FrameLayout(ctx), 0);
              adapter.onBindViewHolder(holder, 0);
              // What a frame would do with the cell; a recycled or oversized bitmap throws here
              View cell = holder.itemView;
              cell.measure(
                  View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                  View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
              cell.layout(0, 0, cell.getMeasuredWidth(), cell.getMeasuredHeight());
              Bitmap frame =
                  Bitmap.createBitmap(
                      Math.max(1, cell.getMeasuredWidth()),
                      Math.max(1, cell.getMeasuredHeight()),
                      Bitmap.Config.ARGB_8888);
              cell.draw(new Canvas(frame));
              shown.set(holder.thumb.getDrawable());
            });
    return shown.get();
  }

  private static Bitmap bitmapOf(Drawable drawable) {
    assertTrue("thumbnail shows " + drawable, drawable instanceof BitmapDrawable);
    Bitmap bitmap = ((BitmapDrawable) drawable).getBitmap();
    assertNotNull(bitmap);
    return bitmap;
  }

  @Test
  public void pageAboveTheCanvasLimit_isShownAsSmallCopy() {
    // 4000 x 7000 ARGB_8888 = 112 MB, above the 100 MB a hardware canvas draws
    Bitmap page = Bitmap.createBitmap(4000, 7000, Bitmap.Config.ARGB_8888);
    try {
      Bitmap thumb = bitmapOf(bind(scanOf(page, 0)));
      assertNotSame(page, thumb);
      assertEquals(384, thumb.getHeight());
      assertEquals(4000.0 / 7000.0, thumb.getWidth() / (double) thumb.getHeight(), 0.01);
    } finally {
      page.recycle();
    }
  }

  @Test
  public void rotatedPage_isShownRotated() {
    Bitmap page = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888);
    try {
      Bitmap thumb = bitmapOf(bind(scanOf(page, 90)));
      assertNotSame(page, thumb);
      assertEquals(384, thumb.getWidth());
      assertEquals(288, thumb.getHeight());
    } finally {
      page.recycle();
    }
  }

  @Test
  public void pageSmallerThanTheThumbnail_isStillCopied() {
    Bitmap page = Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888);
    Bitmap thumb = bitmapOf(bind(scanOf(page, 0)));
    assertNotSame(page, thumb);
    assertEquals(120, thumb.getWidth());
    assertEquals(160, thumb.getHeight());
    // The owner of the page may recycle it while the cell is on screen
    page.recycle();
    assertFalse(thumb.isRecycled());
  }

  @Test
  public void recycledPage_showsThePlaceholder() {
    Bitmap page = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888);
    page.recycle();
    Drawable shown = bind(scanOf(page, 0));
    assertNotNull(shown);
    assertFalse(
        "a recycled page must not reach the thumbnail",
        shown instanceof BitmapDrawable && ((BitmapDrawable) shown).getBitmap() == page);
  }
}
