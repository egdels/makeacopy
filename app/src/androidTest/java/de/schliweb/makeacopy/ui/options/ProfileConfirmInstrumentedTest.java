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
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.RootMatchers.isPlatformPopup;
import static androidx.test.espresso.matcher.ViewMatchers.hasDescendant;
import static androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom;
import static androidx.test.espresso.matcher.ViewMatchers.isChecked;
import static androidx.test.espresso.matcher.ViewMatchers.isEnabled;
import static androidx.test.espresso.matcher.ViewMatchers.withClassName;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Looper;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.espresso.ViewInteraction;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import de.schliweb.makeacopy.HiltTestActivity;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsProfile;
import de.schliweb.makeacopy.settings.SettingsProfiles;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.Matcher;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The options dialog with its profile row, on preference files of its own: the debug build shares
 * the application id with the release, so the app's own files may be a user's.
 */
@RunWith(AndroidJUnit4.class)
public class ProfileConfirmInstrumentedTest {
  private static final String SKIP_OCR = "skip_ocr";
  private static final String SKIP_CROPPING = "skip_cropping";
  private static final String BOOKS = "id-books";
  private static final String FORMS = "id-forms";
  private static final String RECEIPTS = "id-receipts";

  private final Context context = ApplicationProvider.getApplicationContext();
  private final TestPreferences files = new TestPreferences(context);
  private final SettingsProfiles profiles = new SettingsProfiles(files::open);
  private Map<String, Object> ownSettings;

  @Before
  public void setUp() {
    ownSettings = settingsOfTheApp();
    HiltTestActivity.preferences = files::open;
    SettingsSnapshot.defaults().apply(files::open);
    store(BOOKS, "Books", SettingsSnapshot.defaults());
    store(FORMS, "Forms", SettingsSnapshot.defaults());
    store(RECEIPTS, "Receipts", snapshot(true, true));
    main().edit().putString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, BOOKS).commit();
  }

  @After
  public void tearDown() {
    HiltTestActivity.preferences = null;
    files.delete();
    assertEquals("the app's own settings were touched", ownSettings, settingsOfTheApp());
  }

  @Test
  public void aFailedSaveChangesNothingAndLeavesTheDraftForRetry() {
    // why: a full disk must cost neither the edits nor a half-done switch.
    // catches: Confirm saves one profile or switches although the write failed, or dismisses the
    // sheet on failure.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      onView(withId(R.id.dialog_checkbox_skip_ocr)).inRoot(isDialog()).perform(click());
      choose(scenario, "Forms");
      onView(withId(R.id.dialog_checkbox_skip_cropping)).inRoot(isDialog()).perform(click());
      choose(scenario, "Receipts");

      AtomicInteger rejected = new AtomicInteger();
      files.onCommit(
          SettingsCatalog.PREFS_PROFILES,
          () -> {
            rejected.incrementAndGet();
            return false;
          });
      confirm();
      await().atMost(Duration.ofSeconds(5)).until(() -> rejected.get() == 1);
      awaitConfirmEnabled(scenario);
      assertEquals(SettingsSnapshot.defaults(), stored(BOOKS));
      assertEquals(SettingsSnapshot.defaults(), stored(FORMS));
      assertEquals(BOOKS, activeProfile());
      assertLive(false, false);
      awaitLabel(scenario, "Receipts");

      files.onCommit(SettingsCatalog.PREFS_PROFILES, () -> true);
      confirm();
      awaitActive(RECEIPTS);

      // The same pending edits are saved on retry without changing either draft again
      assertEquals(snapshot(true, false), stored(BOOKS));
      assertEquals(snapshot(false, true), stored(FORMS));
      assertLive(true, true);
      awaitClosed(scenario);
      showOptions(scenario);
      awaitLabel(scenario, "Receipts");
    }
  }

  @Test
  public void aBlockedSaveLeavesTheUiResponsiveAndCompletesAfterRecreation() {
    // why: the save runs in the background and can outlive the activity that started it.
    // catches: waiting for the disk in Confirm, or delivering through a retired dialog after
    // recreation.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      AtomicInteger results = new AtomicInteger();
      listenForCameraResult(scenario, results);
      choose(scenario, "Receipts");

      CountDownLatch reached = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      AtomicReference<Thread> saving = new AtomicReference<>();
      files.onCommit(
          SettingsCatalog.PREFS_PROFILES,
          () -> {
            saving.set(Thread.currentThread());
            reached.countDown();
            if (saving.get() != Looper.getMainLooper().getThread()) waitFor(release);
            return true;
          });
      try {
        confirm();
        waitFor(reached);
        assertNotEquals("saved by", Looper.getMainLooper().getThread(), saving.get());
        onView(withText(R.string.confirm)).inRoot(isDialog()).check(matches(not(isEnabled())));
        assertEquals(BOOKS, activeProfile());
        assertEquals(0, results.get());

        scenario.recreate();
        listenForCameraResult(scenario, results);
        awaitLabel(scenario, "Receipts");
        onView(withText(R.string.confirm)).inRoot(isDialog()).check(matches(not(isEnabled())));
        assertEquals(BOOKS, activeProfile());
        assertEquals(0, results.get());
      } finally {
        release.countDown();
      }
      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals(1, results.get()));
      assertEquals(RECEIPTS, activeProfile());
      awaitClosed(scenario);
      assertEquals(1, results.get());
    }
  }

  @Test
  public void openingOptionsRepairsAMissingActiveIdWithoutChangingSettings() {
    // why: only opening the sheet must not change a setting.
    // catches: opening the sheet leaves a dangling id, marks a profile with other settings active,
    // or creates a duplicate on reopening.
    snapshot(false, true).apply(files::open);
    main().edit().putString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, "missing").commit();
    String label = context.getString(R.string.settings_profile_default);
    try (ActivityScenario<HiltTestActivity> scenario = openOptions(label)) {
      String active = activeProfile();
      assertEquals(snapshot(false, true), stored(active));
      assertLive(false, true);
      scenario.recreate();
      awaitLabel(scenario, label);
      assertEquals(active, activeProfile());
      assertEquals(List.of("Books", label, "Forms", "Receipts"), names());
    }
  }

  @Test
  public void deletingTheActiveProfileAppliesTheFirstRemainingOne() {
    // why: the live settings belong to the active profile, so they go with it.
    // catches: deleting the active profile leaves its settings or selects the wrong replacement.
    snapshot(true, true).apply(files::open);
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      AtomicInteger results = new AtomicInteger();
      listenForCameraResult(scenario, results);
      menu(R.string.settings_profile_delete);
      onView(withText(R.string.delete)).inRoot(isDialog()).perform(click());
      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals(1, results.get()));
      assertEquals(FORMS, activeProfile());
      assertNull(profiles.get(BOOKS));
      assertLive(false, false);
      awaitClosed(scenario);
      showOptions(scenario);
      awaitLabel(scenario, "Forms");
    }
  }

  @Test
  public void deletingAPreviewRestoresThePreviousDraftWithoutChangingLiveSettings() {
    // why: the sheet has to show some profile afterwards, with what was edited there.
    // catches: deleting a preview applies its settings or discards the previous staged edits.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      onView(withId(R.id.dialog_checkbox_skip_ocr)).inRoot(isDialog()).perform(click());
      choose(scenario, "Receipts");
      menu(R.string.settings_profile_delete);
      onView(withText(R.string.delete)).inRoot(isDialog()).perform(click());
      awaitLabel(scenario, "Books");
      assertNull(profiles.get(RECEIPTS));
      assertEquals(BOOKS, activeProfile());
      assertLive(false, false);
      onView(withId(R.id.dialog_checkbox_skip_ocr)).inRoot(isDialog()).check(matches(isChecked()));
    }
  }

  @Test
  public void editThenSaveAsKeepsTheSourceAsItWasOpened() {
    // why: "Save as" is how someone keeps the old settings and the edited ones.
    // catches: staging the edited state for the profile being left as well.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      onView(withId(R.id.dialog_checkbox_skip_ocr)).inRoot(isDialog()).perform(click());
      saveAs(scenario, "Trips");
      confirm();
      awaitClosed(scenario);

      assertEquals("Trips", profiles.get(activeProfile()).name());
      assertEquals(snapshot(true, false), stored(activeProfile()));
      assertLive(true, false);
      assertEquals(SettingsSnapshot.defaults(), stored(BOOKS));
    }
  }

  @Test
  public void saveAsThenEditKeepsTheSourceAsItWasOpened() {
    // why: both orders of saving and editing must leave the source alone.
    // catches: edits made after "Save as" going to the source, or missing from the new profile.
    // The source is a previewed profile here, whose edits are staged, not live.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      choose(scenario, "Forms");
      onView(withId(R.id.dialog_checkbox_skip_ocr)).inRoot(isDialog()).perform(click());
      saveAs(scenario, "Trips");
      onView(withId(R.id.dialog_checkbox_skip_cropping)).inRoot(isDialog()).perform(click());
      confirm();
      awaitClosed(scenario);

      assertEquals("Trips", profiles.get(activeProfile()).name());
      assertEquals(snapshot(true, true), stored(activeProfile()));
      assertEquals(SettingsSnapshot.defaults(), stored(FORMS));
      assertEquals(SettingsSnapshot.defaults(), stored(BOOKS));
    }
  }

  @Test
  public void saveAsTakesBackInboxOptionsThatWereSavedAtOnce() {
    // why: the inbox options are saved as they are changed, so the live settings of the source no
    //      longer are those it was opened with.
    // catches: storing the live settings for the source instead of the opened ones.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      main().edit().putBoolean("inbox_auto_new_scan", true).commit();
      saveAs(scenario, "Trips");
      confirm();
      awaitClosed(scenario);

      assertTrue(main().getBoolean("inbox_auto_new_scan", false));
      assertEquals("Trips", profiles.get(activeProfile()).name());
      assertEquals(SettingsSnapshot.defaults(), stored(BOOKS));
    }
  }

  @Test
  public void cancelAfterSaveAsLeavesNoProfile() {
    // why: Cancel changes nothing.
    // catches: storing the new profile before Confirm.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      saveAs(scenario, "Trips");
      onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click());
      awaitClosed(scenario);
      showOptions(scenario);
      awaitLabel(scenario, "Books");
      assertEquals(List.of("Books", "Forms", "Receipts"), names());
    }
  }

  @Test
  public void theOnlyProfileCannotBeDeleted() {
    // why: one profile always has to be active.
    // catches: an entry that is enabled and ends in an error, or one that is missing.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      openMenu();
      checkDeleteEntry(true);
    }
    profiles.delete(FORMS);
    profiles.delete(RECEIPTS);
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      openMenu();
      checkDeleteEntry(false);
    }
  }

  @Test
  public void theNameDialogRejectsATakenNameAndProposesAFreeOne() {
    // why: two entries that look the same, next to a delete that cannot be undone.
    // catches: a check that is case-sensitive, or that only the store makes, after the dialog.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      menu(R.string.settings_profile_save_as);
      nameField().perform(replaceText(" receipts"));
      onView(withText(R.string.btn_save)).inRoot(isDialog()).check(matches(not(isEnabled())));
      nameField().perform(replaceText("Receipts 2027"));
      onView(withText(R.string.btn_save)).inRoot(isDialog()).check(matches(isEnabled()));
      onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click());

      choose(scenario, "Receipts");
      menu(R.string.settings_profile_duplicate);
      nameField().check(matches(withText("Receipts (2)")));
      onView(withText(R.string.btn_save)).inRoot(isDialog()).perform(click());
      awaitLabel(scenario, "Receipts (2)");
      menu(R.string.settings_profile_duplicate);
      nameField().check(matches(withText("Receipts (3)")));
    }
  }

  @Test
  public void aPreviewSurvivesProcessDeath() {
    // why: after the process died, for example behind the folder picker, the restored controls
    //      showed the previewed profile while the row and Confirm meant the active one.
    // catches: keeping the preview, the staged edits or a new profile only in the ViewModel.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      onView(withId(R.id.dialog_checkbox_skip_ocr)).inRoot(isDialog()).perform(click());
      choose(scenario, "Receipts");
      saveAs(scenario, "Trips");
      onView(withId(R.id.dialog_checkbox_skip_ocr)).inRoot(isDialog()).perform(click());

      recreateAfterProcessDeath(scenario);

      awaitLabel(scenario, "Trips");
      onView(withId(R.id.dialog_checkbox_skip_ocr))
          .inRoot(isDialog())
          .check(matches(not(isChecked())));
      onView(withId(R.id.dialog_checkbox_skip_cropping))
          .inRoot(isDialog())
          .check(matches(isChecked()));
      assertLive(false, false);
      confirm();
      awaitClosed(scenario);
      assertEquals("Trips", profiles.get(activeProfile()).name());
      assertLive(false, true);
      assertEquals("the staged edit", snapshot(true, false), stored(BOOKS));
      assertEquals(snapshot(true, true), stored(RECEIPTS));
    }
  }

  @Test
  public void aSheetRestoredAfterItsProfileWasReplacedShowsTheNewSettings() {
    // why: a delete that outlived the saved state of the sheet, or was finished when the app was
    //      started again, left the controls on the settings of the deleted profile. Confirm then
    //      saved them into the profile that had taken its place.
    // catches: trusting the saved state although another profile has become active.
    snapshot(true, true).apply(files::open);
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      afterStateIsSaved(scenario, () -> profiles.delete(BOOKS));
      recreateAfterProcessDeath(scenario);

      awaitLabel(scenario, "Forms");
      onView(withId(R.id.dialog_checkbox_skip_ocr))
          .inRoot(isDialog())
          .check(matches(not(isChecked())));
      confirm();
      awaitClosed(scenario);
      assertEquals(FORMS, activeProfile());
      assertLive(false, false);
    }
  }

  @Test
  public void aRenameThatOutlivesTheDialogIsSaved() {
    // why: the sheet can be closed while the disk is slow.
    // catches: submitting another task to the executor that was shut down with the dialog, which
    // ends the process with a RejectedExecutionException.
    AtomicReference<Throwable> uncaught = new AtomicReference<>();
    Thread.UncaughtExceptionHandler handler = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler(
        (thread, error) -> {
          uncaught.compareAndSet(null, error);
          // Without its loop the main thread would end here, and the test hang instead of fail
          if (thread == Looper.getMainLooper().getThread()) Looper.loop();
        });
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      CountDownLatch reached = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      files.onCommit(
          SettingsCatalog.PREFS_PROFILES,
          () -> {
            reached.countDown();
            waitFor(release);
            return true;
          });
      try {
        menu(R.string.settings_profile_rename);
        nameField().perform(replaceText("Novels"));
        onView(withText(R.string.btn_save)).inRoot(isDialog()).perform(click());
        waitFor(reached);
        onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click());
        awaitClosed(scenario);
      } finally {
        release.countDown();
      }
      // Awaitility would otherwise put its own handler in place of the one above
      await()
          .dontCatchUncaughtExceptions()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertEquals("Novels", profiles.get(BOOKS).name()));
      await()
          .dontCatchUncaughtExceptions()
          .during(Duration.ofMillis(500))
          .atMost(Duration.ofSeconds(2))
          .untilAsserted(() -> assertNull(uncaught.get()));
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(handler);
    }
  }

  @Test
  public void theNameAndDeleteDialogsSurviveRotation() {
    // why: a rotation must not lose a name that was typed.
    // catches: plain AlertDialogs, which are gone after recreation, and a lost typed name.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      menu(R.string.settings_profile_save_as);
      nameField().perform(replaceText("Trips"));
      scenario.recreate();
      assertStillAsks(scenario, ProfileNameDialogFragment.REQUEST_KEY);
      nameField().check(matches(withText("Trips")));
      onView(withText(R.string.btn_save)).inRoot(isDialog()).perform(click());
      awaitLabel(scenario, "Trips");
      choose(scenario, "Receipts");

      menu(R.string.settings_profile_delete);
      scenario.recreate();
      assertStillAsks(scenario, ProfileDeleteDialogFragment.REQUEST_KEY);
      onView(withText(R.string.delete)).inRoot(isDialog()).perform(click());
      awaitLabel(scenario, "Books");
      assertNull(profiles.get(RECEIPTS));
    }
  }

  @Test
  public void editsOfDeviceSettingsOutliveAChosenProfile() {
    // why: retention and the flashlight prompt share the sheet with the profile settings, but
    //      belong to no profile.
    // catches: refilling their controls from the saved settings when a profile is chosen.
    try (ActivityScenario<HiltTestActivity> scenario = openOptions("Books")) {
      scenario.onActivity(
          activity -> {
            Dialog dialog = options(activity).getDialog();
            CheckBox prompt = dialog.findViewById(R.id.dialog_checkbox_low_light_prompt);
            prompt.setChecked(false);
            TextView maxAge = dialog.findViewById(R.id.dialog_cleanup_max_age);
            maxAge.setText("7");
          });
      choose(scenario, "Receipts");
      confirm();
      awaitActive(RECEIPTS);
      awaitClosed(scenario);
      assertFalse(main().getBoolean("low_light_prompt_enabled", true));
      assertEquals(
          7, files.open(SettingsCatalog.PREFS_CLEANUP).getInt("completed_scans_max_age_days", 0));
    }
  }

  // ---- the dialog ----

  /**
   * Recreates the activity from its saved state alone. A dead process loses the ViewModels, which
   * {@link ActivityScenario#recreate()} keeps.
   */
  private static void recreateAfterProcessDeath(ActivityScenario<HiltTestActivity> scenario) {
    scenario.onActivity(activity -> options(activity).getViewModelStore().clear());
    scenario.recreate();
  }

  /** Runs {@code change} once, as soon as the activity has saved its state. */
  private static void afterStateIsSaved(
      ActivityScenario<HiltTestActivity> scenario, Runnable change) {
    scenario.onActivity(
        activity ->
            activity.registerActivityLifecycleCallbacks(
                new StateSavedCallback(change)));
  }

  private record StateSavedCallback(Runnable change)
      implements Application.ActivityLifecycleCallbacks {
    @Override
    public void onActivityPostSaveInstanceState(Activity activity, Bundle state) {
      change.run();
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle state) {}

    @Override
    public void onActivityStarted(Activity activity) {}

    @Override
    public void onActivityResumed(Activity activity) {}

    @Override
    public void onActivityPaused(Activity activity) {}

    @Override
    public void onActivityStopped(Activity activity) {}

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle state) {}

    @Override
    public void onActivityDestroyed(Activity activity) {}
  }

  private static void openMenu() {
    onView(withId(R.id.row_profile)).inRoot(isDialog()).perform(click());
  }

  private static void checkDeleteEntry(boolean enabled) {
    Matcher<View> entry =
        allOf(
            withClassName(endsWith("ListMenuItemView")),
            hasDescendant(withText(R.string.settings_profile_delete)));
    onView(entry)
        .inRoot(isPlatformPopup())
        .check(
            (view, missing) -> {
              assertNotNull("no entry to delete the profile", view);
              assertEquals(enabled, view.isEnabled());
            });
  }

  private static void assertStillAsks(ActivityScenario<HiltTestActivity> scenario, String tag) {
    scenario.onActivity(
        activity ->
            assertNotNull(tag, options(activity).getChildFragmentManager().findFragmentByTag(tag)));
  }

  private static ViewInteraction nameField() {
    return onView(isAssignableFrom(EditText.class)).inRoot(isDialog());
  }

  private static void saveAs(ActivityScenario<HiltTestActivity> scenario, String name) {
    menu(R.string.settings_profile_save_as);
    nameField().perform(replaceText(name));
    onView(withText(R.string.btn_save)).inRoot(isDialog()).perform(click());
    awaitLabel(scenario, name);
  }

  private ActivityScenario<HiltTestActivity> openOptions(String expectedLabel) {
    ActivityScenario<HiltTestActivity> scenario = ActivityScenario.launch(HiltTestActivity.class);
    showOptions(scenario);
    awaitLabel(scenario, expectedLabel);
    return scenario;
  }

  private static void showOptions(ActivityScenario<HiltTestActivity> scenario) {
    scenario.onActivity(
        activity -> OptionsDialogFragment.show(activity.getSupportFragmentManager()));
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

  /** Picks an entry of the profile menu. */
  private static void menu(int entry) {
    onView(withId(R.id.row_profile)).inRoot(isDialog()).perform(click());
    onView(withText(entry)).inRoot(isPlatformPopup()).perform(click());
  }

  private static void choose(ActivityScenario<HiltTestActivity> scenario, String name) {
    onView(withId(R.id.row_profile)).inRoot(isDialog()).perform(click());
    onView(withText(name)).inRoot(isPlatformPopup()).perform(click());
    awaitLabel(scenario, name);
  }

  private static void confirm() {
    onView(withText(R.string.confirm)).inRoot(isDialog()).perform(click());
  }

  private static OptionsDialogFragment options(HiltTestActivity activity) {
    for (androidx.fragment.app.Fragment fragment :
        activity.getSupportFragmentManager().getFragments()) {
      if (fragment instanceof OptionsDialogFragment options) return options;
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
                      OptionsDialogFragment options = options(activity);
                      assertNotNull("options dialog", options);
                      Dialog dialog = options.getDialog();
                      assertNotNull("options sheet", dialog);
                      TextView label = dialog.findViewById(R.id.text_profile_value);
                      assertEquals(name, label.getText().toString());
                    }));
  }

  private static void awaitClosed(ActivityScenario<HiltTestActivity> scenario) {
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> scenario.onActivity(activity -> assertNull(options(activity))));
  }

  private static void awaitConfirmEnabled(ActivityScenario<HiltTestActivity> scenario) {
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              scenario.onActivity(activity -> assertNotNull("options dialog", options(activity)));
              onView(withText(R.string.confirm)).inRoot(isDialog()).check(matches(isEnabled()));
            });
  }

  private static void waitFor(CountDownLatch latch) {
    try {
      assertTrue("waiting for the test gate", latch.await(10, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  // ---- the stored settings ----

  private static SettingsSnapshot snapshot(boolean skipOcr, boolean skipCropping) {
    return SettingsSnapshot.fromJson(
        "{\"settings\":{\"export_options/skip_ocr\":"
            + skipOcr
            + ",\"export_options/skip_cropping\":"
            + skipCropping
            + "}}");
  }

  private void store(String id, String name, SettingsSnapshot settings) {
    profiles.confirm(
        new SettingsProfiles.Edits(null, Map.of(id, settings), Map.of(id, name)), Map.of(), null);
  }

  private SettingsSnapshot stored(String id) {
    SettingsProfile profile = profiles.get(id);
    assertNotNull("no profile " + id, profile);
    return profile.snapshot();
  }

  private List<String> names() {
    return profiles.list().stream().map(SettingsProfile::name).toList();
  }

  private SharedPreferences main() {
    return files.open(SettingsCatalog.PREFS_MAIN);
  }

  private String activeProfile() {
    return SettingsProfiles.activeId(main());
  }

  private void awaitActive(String id) {
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertEquals(id, activeProfile()));
  }

  private void assertLive(boolean skipOcr, boolean skipCropping) {
    assertEquals(SKIP_OCR, skipOcr, main().getBoolean(SKIP_OCR, false));
    assertEquals(SKIP_CROPPING, skipCropping, main().getBoolean(SKIP_CROPPING, false));
  }

  /** The catalogued settings and the profiles in the app's own files. */
  private Map<String, Object> settingsOfTheApp() {
    Map<String, Object> all = new HashMap<>();
    for (SettingsCatalog.Setting s : SettingsCatalog.ALL) {
      Object value =
          context.getSharedPreferences(s.prefsFile(), Context.MODE_PRIVATE).getAll().get(s.key());
      all.put(s.prefsFile() + "/" + s.key(), value);
    }
    for (String file :
        List.of(SettingsCatalog.PREFS_PROFILES, SettingsCatalog.PREFS_PROFILE_LOCATIONS)) {
      all.put(file, new HashMap<>(context.getSharedPreferences(file, 0).getAll()));
    }
    return all;
  }
}
