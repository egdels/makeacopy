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
import static androidx.test.espresso.matcher.ViewMatchers.isEnabled;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.awaitility.Awaitility.await;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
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
import java.util.concurrent.atomic.AtomicBoolean;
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
    for (SettingsProfileEntity profile : new SettingsProfileEntity[] {books, forms, receipts}) {
      if (profile != null) dao.deleteById(profile.id);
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
      awaitLabel(books.name);

      onView(withId(R.id.dialog_checkbox_skip_ocr)).perform(click());
      stageEditAndSwitchTo(forms.name);
      onView(withId(R.id.dialog_checkbox_skip_cropping)).perform(click());
      stageEditAndSwitchTo(receipts.name);

      confirm();
      awaitConfirmResult(scenario);
      assertEquals("the first edit must roll back", originalJson, dao.getById(books.id).json);
      assertEquals("the rejected edit must roll back", originalJson, dao.getById(forms.id).json);
      assertEquals(books.id, activeProfile());
      awaitLabel(receipts.name);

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
      awaitLabel(receipts.name);
      assertTrue(preferences(SettingsCatalog.PREFS_MAIN).getBoolean(SKIP_OCR, false));
      assertTrue(preferences(SettingsCatalog.PREFS_MAIN).getBoolean(SKIP_CROPPING, false));
    }
  }

  private static void showOptions(ActivityScenario<HiltTestActivity> scenario) {
    scenario.onActivity(activity -> OptionsDialogFragment.show(activity.getSupportFragmentManager()));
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

  private static void stageEditAndSwitchTo(String name) {
    onView(withId(R.id.row_profile)).perform(click());
    onView(withText(name)).inRoot(isPlatformPopup()).perform(click());
    onView(withText(R.string.btn_save)).inRoot(isDialog()).perform(click());
    awaitLabel(name);
  }

  private static void awaitLabel(String name) {
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> onView(withId(R.id.text_profile_value)).check(matches(withText(name))));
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
