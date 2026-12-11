/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.espresso.Espresso;
import androidx.test.espresso.action.ViewActions;
import androidx.test.espresso.assertion.ViewAssertions;
import androidx.test.espresso.matcher.RootMatchers;
import androidx.test.espresso.matcher.ViewMatchers;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.rule.GrantPermissionRule;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.testutil.HiltFragmentScenario;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The camera screen holds its camera back while a file opened with the app is imported (issue
 * #109) and starts it only when the import is given up. For that, {@link PdfImportHelper} has to
 * report every import that ends without a page.
 */
@RunWith(AndroidJUnit4.class)
public class PdfImportAbandonedInstrumentedTest {

  @Rule public GrantPermissionRule camPerm = GrantPermissionRule.grant(Manifest.permission.CAMERA);

  private File pdf;

  @After
  public void removePdf() {
    if (pdf != null) pdf.delete();
  }

  private static File threePagePdf() throws Exception {
    Context ctx = ApplicationProvider.getApplicationContext();
    File file = new File(ctx.getCacheDir(), "abandoned_import_test.pdf");
    PdfDocument doc = new PdfDocument();
    for (int i = 1; i <= 3; i++) {
      PdfDocument.Page page =
          doc.startPage(new PdfDocument.PageInfo.Builder(595, 842, i).create());
      doc.finishPage(page);
    }
    try (FileOutputStream out = new FileOutputStream(file)) {
      doc.writeTo(out);
    } finally {
      doc.close();
    }
    return file;
  }

  @Test
  public void unreadablePdf_isReportedAsAbandoned() throws Exception {
    CountDownLatch abandoned = new CountDownLatch(1);
    AtomicInteger pages = new AtomicInteger();
    HiltFragmentScenario<CameraFragment> scenario =
        HiltFragmentScenario.launchInHiltContainer(
            CameraFragment.class, null, R.style.Theme_MakeACopy, Lifecycle.State.RESUMED);
    scenario.onFragment(
        fragment ->
            PdfImportHelper.handlePdfImport(
                fragment,
                Uri.parse("content://de.schliweb.makeacopy.test.nosuchprovider/missing.pdf"),
                bitmap -> pages.incrementAndGet(),
                (uri, indices) -> pages.incrementAndGet(),
                abandoned::countDown));

    assertTrue("the failed import is reported", abandoned.await(10, TimeUnit.SECONDS));
    assertEquals("no page was delivered", 0, pages.get());
  }

  @Test
  public void cancelledPageSelection_isReportedAsAbandoned() throws Exception {
    pdf = threePagePdf();
    CountDownLatch abandoned = new CountDownLatch(1);
    AtomicInteger pages = new AtomicInteger();
    HiltFragmentScenario<CameraFragment> scenario =
        HiltFragmentScenario.launchInHiltContainer(
            CameraFragment.class, null, R.style.Theme_MakeACopy, Lifecycle.State.RESUMED);
    scenario.onFragment(
        fragment ->
            PdfImportHelper.handlePdfImport(
                fragment,
                Uri.fromFile(pdf),
                bitmap -> pages.incrementAndGet(),
                (uri, indices) -> pages.incrementAndGet(),
                abandoned::countDown));

    // The page selection opens from a background thread
    long deadline = System.currentTimeMillis() + 10_000;
    while (true) {
      try {
        Espresso.onView(ViewMatchers.withId(R.id.dialog_title))
            .inRoot(RootMatchers.isDialog())
            .check(ViewAssertions.matches(ViewMatchers.isDisplayed()));
        break;
      } catch (Throwable notYet) {
        if (System.currentTimeMillis() > deadline) throw notYet;
        Thread.sleep(200);
      }
    }
    assertEquals("an open page selection is not abandoned", 1, abandoned.getCount());

    Espresso.onView(ViewMatchers.withId(android.R.id.button2))
        .inRoot(RootMatchers.isDialog())
        .perform(ViewActions.click());

    assertTrue("the cancelled import is reported", abandoned.await(10, TimeUnit.SECONDS));
    assertEquals("no page was delivered", 0, pages.get());
  }
}
