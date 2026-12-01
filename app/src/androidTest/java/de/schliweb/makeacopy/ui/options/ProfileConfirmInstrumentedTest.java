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

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.RootMatchers.isPlatformPopup;
import static androidx.test.espresso.matcher.ViewMatchers.isChecked;
import static androidx.test.espresso.matcher.ViewMatchers.isEnabled;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import de.schliweb.makeacopy.HiltTestActivity;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.data.library.AppDatabase;
import de.schliweb.makeacopy.data.library.SettingsProfileDao;
import de.schliweb.makeacopy.data.library.SettingsProfileEntity;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsProfiles;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class ProfileConfirmInstrumentedTest {
  private static final String TRIGGER =
      "fail_profile_confirm_" + UUID.randomUUID().toString().replace("-", "");
  private static final String SKIP_OCR = "skip_ocr";
  private static final String SKIP_CROPPING = "skip_cropping";

  private final Context context = ApplicationProvider.getApplicationContext();
  private final AppDatabase database = AppDatabase.getInstance(context);
  private final SettingsProfileDao dao = database.settingsProfileDao();
  private final Map<SharedPreferences, Map<String, ?>> originalPreferences = new HashMap<>();

  private SettingsProfileEntity books;
  private SettingsProfileEntity forms;
  private SettingsProfileEntity receipts;
  private String originalJson;
  private String seededId;

  @Before
  public void setUp() {
    for (String file :
        List.of(
            SettingsCatalog.PREFS_MAIN,
            SettingsCatalog.PREFS_CROP,
            SettingsCatalog.PREFS_CLEANUP,
            SettingsCatalog.PREFS_LOCATIONS)) {
      SharedPreferences prefs = preferences(file);
      originalPreferences.put(prefs, new HashMap<>(prefs.getAll()));
    }
    SettingsSnapshot.defaults().apply(this::preferences);
    originalJson = SettingsSnapshot.defaults().toJson(null);
    books = insert("Books", originalJson);
    forms = insert("Forms", originalJson);
    receipts =
        insert(
            "Receipts",
            """
            {"version":1,"settings":{"export_options/skip_ocr":true,
                "export_options/skip_cropping":true}}
            """);
    SettingsProfiles.setActiveId(preferences(SettingsCatalog.PREFS_MAIN), books.id);
    database
        .getOpenHelper()
        .getWritableDatabase()
        .execSQL(
            "CREATE TRIGGER "
                + TRIGGER
                + " BEFORE UPDATE ON settings_profiles WHEN NEW.id = '"
                + forms.id
                + "' BEGIN SELECT RAISE(ABORT, 'forced second profile save failure'); END");
  }

  @After
  public void tearDown() {
    dropFailureTrigger();
    String[] ids = {
      books == null ? null : books.id,
      forms == null ? null : forms.id,
      receipts == null ? null : receipts.id,
      seededId
    };
    for (String id : ids) {
      if (id != null) {
        database
            .getOpenHelper()
            .getWritableDatabase()
            .execSQL("DELETE FROM settings_profiles WHERE id = ?", new Object[] {id});
      }
    }
    originalPreferences.forEach(ProfileConfirmInstrumentedTest::restore);
  }

  @Test
  public void secondSaveFailureRollsBackBothEditsAndLeavesTheDraftForRetry() {
    // catches: Confirm saves the first profile independently, or dismisses the sheet on failure.
    // reaches: a Room trigger aborts the second of two edited profiles during Confirm.
    try (ActivityScenario<HiltTestActivity> scenario =
        ActivityScenario.launch(HiltTestActivity.class)) {
      showOptions(scenario);
      awaitLabel(scenario, books.name);

      onView(withId(R.id.dialog_checkbox_skip_ocr)).inRoot(isDialog()).perform(click());
      stageEditAndSwitchTo(scenario, forms.name);
      onView(withId(R.id.dialog_checkbox_skip_cropping)).inRoot(isDialog()).perform(click());
      stageEditAndSwitchTo(scenario, receipts.name);

      confirm();
      awaitConfirmResult(scenario);
      assertEquals("the first edit must roll back", originalJson, dao.getById(books.id).json);
      assertEquals("the rejected edit must roll back", originalJson, dao.getById(forms.id).json);
      assertEquals(books.id, activeProfile());
      assertFalse(preferences(SettingsCatalog.PREFS_MAIN).getBoolean(SKIP_OCR, false));
      assertFalse(preferences(SettingsCatalog.PREFS_MAIN).getBoolean(SKIP_CROPPING, false));
      awaitLabel(scenario, receipts.name);

      dropFailureTrigger();
      confirm();
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertEquals(receipts.id, activeProfile()));

      // The same pending edits reach Room on retry without changing either draft again.
      assertEquals(true, daoSnapshot(books).values().get("export_options/skip_ocr"));
      assertEquals(false, daoSnapshot(books).values().get("export_options/skip_cropping"));
      assertEquals(false, daoSnapshot(forms).values().get("export_options/skip_ocr"));
      assertEquals(true, daoSnapshot(forms).values().get("export_options/skip_cropping"));
      // Recreating the Activity verifies the dialog reads the new selection when reopened.
      scenario.recreate();
      showOptions(scenario);
      awaitLabel(scenario, receipts.name);
      assertTrue(preferences(SettingsCatalog.PREFS_MAIN).getBoolean(SKIP_OCR, false));
      assertTrue(preferences(SettingsCatalog.PREFS_MAIN).getBoolean(SKIP_CROPPING, false));
    }
  }

  @Test
  public void blockedRoomSaveLeavesUiResponsiveAndCompletesAfterRecreation() throws Exception {
    // catches: Waiting on Room in Confirm, or delivering through a retired dialog after recreation.
    // reaches: A Room transaction holds the write lock until after Activity recreation.
    try (ActivityScenario<HiltTestActivity> scenario =
        ActivityScenario.launch(HiltTestActivity.class)) {
      AtomicInteger results = new AtomicInteger();
      listenForCameraResult(scenario, results);
      showOptions(scenario);
      awaitLabel(scenario, books.name);
      onView(withId(R.id.row_profile)).inRoot(isDialog()).perform(click());
      onView(withText(receipts.name)).inRoot(isPlatformPopup()).perform(click());
      awaitLabel(scenario, receipts.name);

      CountDownLatch roomLocked = new CountDownLatch(1);
      CountDownLatch releaseRoom = new CountDownLatch(1);
      CompletableFuture<Void> blocker =
          CompletableFuture.runAsync(
              () ->
                  database.runInTransaction(
                      () -> {
                        roomLocked.countDown();
                        waitFor(releaseRoom);
                      }));
      try {
        waitFor(roomLocked);
        confirm();
        onView(withText(R.string.confirm)).inRoot(isDialog()).check(matches(not(isEnabled())));
        assertEquals(books.id, activeProfile());
        assertEquals(0, results.get());

        scenario.recreate();
        listenForCameraResult(scenario, results);
        awaitLabel(scenario, receipts.name);
        onView(withText(R.string.confirm)).inRoot(isDialog()).check(matches(not(isEnabled())));
        assertEquals(books.id, activeProfile());
        assertEquals(0, results.get());
      } finally {
        releaseRoom.countDown();
        blocker.get(10, TimeUnit.SECONDS);
      }
      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals(1, results.get()));
      assertEquals(receipts.id, activeProfile());
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () ->
                  scenario.onActivity(
                      activity ->
                          assertFalse(
                              OptionsDialogFragment.isShowingFor(
                                  activity.getSupportFragmentManager(),
                                  OptionsDialogFragment.Section.SCAN))));
      assertEquals(1, results.get());
    }
  }

  @Test
  public void openingOptionsRepairsMissingActiveIdWithoutChangingExistingSettings() {
    // catches: opening the sheet leaves a dangling ID, or creates a duplicate on reopening.
    SharedPreferences live = preferences(SettingsCatalog.PREFS_MAIN);
    live.edit().putBoolean(SKIP_OCR, true).apply();
    List<SettingsProfileEntity> existing = dao.getAll();
    SettingsProfiles.setActiveId(live, "missing-profile");
    try (ActivityScenario<HiltTestActivity> scenario =
        ActivityScenario.launch(HiltTestActivity.class)) {
      showOptions(scenario);
      String label = context.getString(R.string.settings_profile_default);
      awaitLabel(scenario, label);
      String active = activeProfile();
      SettingsProfileEntity row = dao.getById(active);
      assertNotNull(row);
      SettingsProfileEntity previous =
          existing.stream().filter(profile -> profile.id.equals(active)).findFirst().orElse(null);
      seededId = previous == null ? active : null;
      Object expectedSkipOcr =
          previous == null
              ? true
              : SettingsProfiles.snapshotOf(previous).values().get("export_options/skip_ocr");
      assertEquals(expectedSkipOcr, SettingsProfiles.snapshotOf(row).values().get("export_options/skip_ocr"));
      assertTrue(live.getBoolean(SKIP_OCR, false));
      scenario.recreate();
      awaitLabel(scenario, label);
      assertEquals(active, activeProfile());
      assertEquals(existing.size() + (previous == null ? 1 : 0), dao.getAll().size());
    }
  }

  @Test
  public void deletingActiveAppliesFirstRemainingProfile() {
    // catches: deleting the active row leaves its old settings or selects the wrong replacement.
    SharedPreferences live = preferences(SettingsCatalog.PREFS_MAIN);
    live.edit().putBoolean(SKIP_OCR, true).putBoolean(SKIP_CROPPING, true).apply();
    SettingsProfileEntity replacement =
        dao.getAll().stream().filter(profile -> !profile.id.equals(books.id)).findFirst().orElseThrow();
    SettingsSnapshot expected = SettingsProfiles.snapshotOf(replacement);
    try (ActivityScenario<HiltTestActivity> scenario =
        ActivityScenario.launch(HiltTestActivity.class)) {
      AtomicInteger results = new AtomicInteger();
      listenForCameraResult(scenario, results);
      showOptions(scenario);
      awaitLabel(scenario, books.name);
      onView(withId(R.id.row_profile)).inRoot(isDialog()).perform(click());
      onView(withText(R.string.settings_profile_delete)).inRoot(isPlatformPopup()).perform(click());
      onView(withText(R.string.delete)).inRoot(isDialog()).perform(click());
      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals(1, results.get()));
      assertEquals(replacement.id, activeProfile());
      assertNull(dao.getById(books.id));
      assertEquals(expected.values().getOrDefault("export_options/skip_ocr", false),
          live.getBoolean(SKIP_OCR, false));
      assertEquals(expected.values().getOrDefault("export_options/skip_cropping", false),
          live.getBoolean(SKIP_CROPPING, false));
      showOptions(scenario);
      awaitLabel(scenario, replacement.name);
    }
  }

  @Test
  public void deletingPreviewRestoresThePreviousDraftWithoutChangingLiveSettings() {
    // catches: deleting a preview applies its settings or discards the previous staged edits.
    SharedPreferences live = preferences(SettingsCatalog.PREFS_MAIN);
    try (ActivityScenario<HiltTestActivity> scenario =
        ActivityScenario.launch(HiltTestActivity.class)) {
      showOptions(scenario);
      awaitLabel(scenario, books.name);
      onView(withId(R.id.dialog_checkbox_skip_ocr)).inRoot(isDialog()).perform(click());
      stageEditAndSwitchTo(scenario, receipts.name);
      onView(withId(R.id.row_profile)).inRoot(isDialog()).perform(click());
      onView(withText(R.string.settings_profile_delete)).inRoot(isPlatformPopup()).perform(click());
      onView(withText(R.string.delete)).inRoot(isDialog()).perform(click());
      awaitLabel(scenario, books.name);
      assertNull(dao.getById(receipts.id));
      assertEquals(books.id, activeProfile());
      assertFalse(live.getBoolean(SKIP_OCR, false));
      assertFalse(live.getBoolean(SKIP_CROPPING, false));
      onView(withId(R.id.dialog_checkbox_skip_ocr)).inRoot(isDialog()).check(matches(isChecked()));
    }
  }

  private static void listenForCameraResult(
      ActivityScenario<HiltTestActivity> scenario, AtomicInteger results) {
    scenario.onActivity(
        activity ->
            activity
                .getSupportFragmentManager()
                .setFragmentResultListener(
                    OptionsDialogFragment.REQUEST_KEY,
                    activity,
                    (request, bundle) -> results.incrementAndGet()));
  }

  private static void waitFor(CountDownLatch latch) {
    try {
      assertTrue("waiting for the Room test gate", latch.await(10, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void showOptions(ActivityScenario<HiltTestActivity> scenario) {
    scenario.onActivity(
        activity -> OptionsDialogFragment.show(activity.getSupportFragmentManager()));
  }

  private static void awaitConfirmResult(ActivityScenario<HiltTestActivity> scenario) {
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              AtomicBoolean showing = new AtomicBoolean();
              scenario.onActivity(
                  activity ->
                      showing.set(
                          activity.getSupportFragmentManager().getFragments().stream()
                              .filter(OptionsDialogFragment.class::isInstance)
                              .map(OptionsDialogFragment.class::cast)
                              .map(OptionsDialogFragment::getDialog)
                              .filter(Objects::nonNull)
                              .anyMatch(Dialog::isShowing)));
              // The broken path dismisses. A failed save on the fixed path restores Confirm.
              if (showing.get()) {
                onView(withText(R.string.confirm)).inRoot(isDialog()).check(matches(isEnabled()));
              }
            });
  }

  private static void stageEditAndSwitchTo(
      ActivityScenario<HiltTestActivity> scenario, String name) {
    onView(withId(R.id.row_profile)).inRoot(isDialog()).perform(click());
    onView(withText(name)).inRoot(isPlatformPopup()).perform(click());
    awaitLabel(scenario, name);
  }

  private static Dialog optionsDialog(HiltTestActivity activity) {
    for (androidx.fragment.app.Fragment fragment :
        activity.getSupportFragmentManager().getFragments()) {
      if (fragment instanceof OptionsDialogFragment options) return options.getDialog();
    }
    return null;
  }

  private static void awaitLabel(ActivityScenario<HiltTestActivity> scenario, String name) {
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                scenario.onActivity(
                    activity -> {
                      Dialog dialog = optionsDialog(activity);
                      assertNotNull("options dialog", dialog);
                      TextView label = dialog.findViewById(R.id.text_profile_value);
                      assertNotNull("profile label", label);
                      assertEquals(name, label.getText().toString());
                    }));
  }

  private static void confirm() {
    onView(withText(R.string.confirm)).inRoot(isDialog()).perform(click());
  }

  private String activeProfile() {
    return SettingsProfiles.activeId(preferences(SettingsCatalog.PREFS_MAIN));
  }

  private SettingsSnapshot daoSnapshot(SettingsProfileEntity profile) {
    return SettingsSnapshot.fromJson(dao.getById(profile.id).json);
  }

  private SettingsProfileEntity insert(String name, String json) {
    String id = UUID.randomUUID().toString();
    SettingsProfileEntity profile =
        new SettingsProfileEntity(id, name + " " + id.substring(0, 8), json, 0, 0);
    dao.insert(profile);
    return profile;
  }

  private SharedPreferences preferences(String file) {
    return context.getSharedPreferences(file, Context.MODE_PRIVATE);
  }

  private void dropFailureTrigger() {
    database.getOpenHelper().getWritableDatabase().execSQL("DROP TRIGGER IF EXISTS " + TRIGGER);
  }

  @SuppressWarnings("unchecked")
  private static void restore(SharedPreferences prefs, Map<String, ?> values) {
    SharedPreferences.Editor editor = prefs.edit().clear();
    values.forEach(
        (key, value) -> {
          if (value instanceof Boolean b) editor.putBoolean(key, b);
          else if (value instanceof Float f) editor.putFloat(key, f);
          else if (value instanceof Integer i) editor.putInt(key, i);
          else if (value instanceof Long l) editor.putLong(key, l);
          else if (value instanceof String s) editor.putString(key, s);
          else if (value instanceof Set<?> s) editor.putStringSet(key, (Set<String>) s);
        });
    editor.commit();
  }
}
