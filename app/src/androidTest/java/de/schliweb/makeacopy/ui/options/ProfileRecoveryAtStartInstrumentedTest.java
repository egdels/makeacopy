/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.options;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import de.schliweb.makeacopy.MakeACopyApplication;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsProfiles;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import de.schliweb.makeacopy.ui.crop.CropAspectRatio;
import de.schliweb.makeacopy.ui.crop.CropPrefsHelper;
import de.schliweb.makeacopy.ui.export.ExportPrefsHelper;
import java.util.HashMap;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * What cropping and export read after a change of profile was cut short and the app was started
 * again, without the options being opened. Runs the start of the real application class on
 * preference files of its own.
 */
@RunWith(AndroidJUnit4.class)
public class ProfileRecoveryAtStartInstrumentedTest {
  private static final String BOOKS = "id-books";
  private static final String RECEIPTS = "id-receipts";
  private static final String TRIPS = "id-trips";
  private static final String BOOKS_FOLDER = "content://tree/books";
  private static final String RECEIPTS_FOLDER = "content://tree/receipts";

  private static final SettingsSnapshot OF_BOOKS = snapshot(false, "A4", BOOKS_FOLDER);
  private static final SettingsSnapshot OF_RECEIPTS = snapshot(true, "US_LETTER", RECEIPTS_FOLDER);

  private final Context context = ApplicationProvider.getApplicationContext();
  private final TestPreferences files = new TestPreferences(context);
  private final SettingsProfiles profiles = new SettingsProfiles(files::open);

  /** Stands for the process dying: nothing after it is written, and nothing is taken back. */
  private static final class Killed extends Error {}

  @Before
  public void setUp() {
    profiles.confirm(
        new SettingsProfiles.Edits(
            null,
            Map.of(BOOKS, OF_BOOKS, RECEIPTS, OF_RECEIPTS),
            Map.of(BOOKS, "Books", RECEIPTS, "Receipts")),
        Map.of(),
        null);
    OF_BOOKS.apply(files::open);
    files
        .open(SettingsCatalog.PREFS_MAIN)
        .edit()
        .putString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, BOOKS)
        .commit();
  }

  @After
  public void tearDown() {
    files.delete();
  }

  @Test
  public void aConfirmThatWasCutShortIsFinished() {
    // why: the next scan was cropped for one profile and sent to its folder with the OCR choice of
    //      the other, until the options happened to be opened (review of PR #113, S1).
    // catches: finishing the change only from the options sheet, or after onCreate returned.
    cutShort(
        () ->
            profiles.confirm(
                new SettingsProfiles.Edits(
                    RECEIPTS, Map.of(BOOKS, OF_BOOKS, RECEIPTS, OF_RECEIPTS), Map.of()),
                liveOfReceipts(),
                null));

    assertReceiptsAreUsedAfterStart(RECEIPTS);
  }

  @Test
  public void aDeleteThatWasCutShortIsFinished() {
    // why: as for Confirm; the settings of the deleted profile's replacement were half in place.
    // catches: a start that finishes only what Confirm left behind.
    cutShort(() -> profiles.delete(BOOKS));

    assertReceiptsAreUsedAfterStart(RECEIPTS);
  }

  @Test
  public void aSaveAsThatWasCutShortIsFinished() {
    // why: as for Confirm, but the profile that becomes active did not exist before.
    // catches: a start that applies only profiles the interrupted change did not create.
    cutShort(
        () ->
            profiles.confirm(
                new SettingsProfiles.Edits(
                    TRIPS,
                    Map.of(BOOKS, OF_BOOKS, TRIPS, OF_RECEIPTS),
                    Map.of(TRIPS, "Trips")),
                liveOfReceipts(),
                null));

    assertReceiptsAreUsedAfterStart(TRIPS);
  }

  /** What the sheet hands to Confirm while it shows "Receipts". */
  private static Map<SettingsCatalog.Setting, Object> liveOfReceipts() {
    Map<String, Object> shown =
        Map.of("skip_ocr", true, "aspect", "US_LETTER", "inbox_uri", RECEIPTS_FOLDER);
    Map<SettingsCatalog.Setting, Object> live = new HashMap<>();
    for (SettingsCatalog.Setting setting : SettingsCatalog.ALL) {
      if (shown.containsKey(setting.key())) live.put(setting, shown.get(setting.key()));
    }
    assertEquals(shown.size(), live.size());
    return live;
  }

  /** Runs {@code change} until the crop format and the folder are saved but not yet the rest. */
  private void cutShort(Runnable change) {
    files.onCommit(
        SettingsCatalog.PREFS_MAIN,
        () -> {
          throw new Killed();
        });
    assertThrows(Killed.class, change::run);
    files.onCommit(SettingsCatalog.PREFS_MAIN, () -> true);

    // The mix that a start has to resolve
    assertEquals(BOOKS, SettingsProfiles.activeId(files.open(SettingsCatalog.PREFS_MAIN)));
    assertEquals(
        RECEIPTS_FOLDER, files.open(SettingsCatalog.PREFS_LOCATIONS).getString("inbox_uri", null));
  }

  private void assertReceiptsAreUsedAfterStart(String active) {
    Context app = startApp();

    assertEquals(CropAspectRatio.US_LETTER, CropPrefsHelper.getLastAspect(app));
    assertEquals(RECEIPTS_FOLDER, ExportPrefsHelper.getInboxUri(app));
    assertTrue("skip OCR", ExportPrefsHelper.isSkipOcr(app));
    assertEquals(active, SettingsProfiles.activeId(ExportPrefsHelper.getPrefs(app)));
    assertNull(
        "the note of the pending change",
        files.open(SettingsCatalog.PREFS_PROFILES).getString("activating", null));
  }

  /** Creates the application as Android does, but on the files of this test. */
  private Context startApp() {
    AppContext base = new AppContext(context, files);
    InstrumentationRegistry.getInstrumentation()
        .runOnMainSync(
            () -> {
              try {
                base.app = Instrumentation.newApplication(MakeACopyApplication.class, base);
              } catch (ReflectiveOperationException e) {
                throw new LinkageError(e.getMessage(), e);
              }
              base.app.onCreate();
            });
    return base.app;
  }

  /** Leads every preference file to the test and leaves the cleanup service alone. */
  private static final class AppContext extends ContextWrapper {
    private final TestPreferences files;
    private Application app;

    AppContext(Context context, TestPreferences files) {
      super(context);
      this.files = files;
    }

    @Override
    public SharedPreferences getSharedPreferences(String name, int mode) {
      return files.open(name);
    }

    @Override
    public Context getApplicationContext() {
      return app;
    }

    @Override
    public ComponentName startService(Intent service) {
      return null;
    }
  }

  private static SettingsSnapshot snapshot(boolean skipOcr, String aspect, String folder) {
    return SettingsSnapshot.fromJson(
        "{\"settings\":{\"export_options/skip_ocr\":"
            + skipOcr
            + ",\"crop_options/aspect\":\""
            + aspect
            + "\",\"export_locations/inbox_uri\":\""
            + folder
            + "\"}}");
  }
}
