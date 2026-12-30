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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import de.schliweb.makeacopy.HiltTestActivity;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.settings.MapSharedPreferences;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsProfile;
import de.schliweb.makeacopy.settings.SettingsProfiles;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** What a screen reader is told about the Profile row of the options dialog. */
@RunWith(AndroidJUnit4.class)
public class ProfilePickerA11yTest {

  private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
  private final Map<String, MapSharedPreferences> files = new ConcurrentHashMap<>();
  private ExecutorService io;
  private Context ctx;
  private ActivityScenario<HiltTestActivity> scenario;

  private LinearLayout row;
  private TextView value;
  private ProfilePicker picker;

  @Before
  public void setUp() {
    io = Executors.newSingleThreadExecutor();
    Context themed =
        new ContextThemeWrapper(instrumentation.getTargetContext(), R.style.Theme_MakeACopy);
    // Settings in memory, so the test never touches the app's own
    ctx =
        new ContextWrapper(themed) {
          @Override
          public SharedPreferences getSharedPreferences(String name, int mode) {
            return files.computeIfAbsent(name, n -> new MapSharedPreferences());
          }
        };
    SettingsProfiles profiles = SettingsProfiles.of(ctx);
    SettingsSnapshot settings = SettingsSnapshot.defaults();
    profiles.confirm(
        new SettingsProfiles.Edits(
            null, Map.of("p1", settings, "p2", settings), Map.of("p1", "Books", "p2", "Receipts")),
        Map.of(),
        null);
    ctx.getSharedPreferences(SettingsCatalog.PREFS_MAIN, Context.MODE_PRIVATE)
        .edit()
        .putString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, "p1")
        .apply();
    HiltTestActivity.preferences = name -> ctx.getSharedPreferences(name, Context.MODE_PRIVATE);
    scenario = ActivityScenario.launch(HiltTestActivity.class);
  }

  @After
  public void tearDown() {
    scenario.close();
    HiltTestActivity.preferences = null;
    io.shutdownNow();
  }

  @Test
  public void theRowSaysWhatATapDoes() throws Exception {
    // why: a screen reader would only say "double-tap to activate", not what for.
    open(true);

    AccessibilityNodeInfoCompat node = nodeOf();
    AccessibilityActionCompat click = action(node, AccessibilityNodeInfoCompat.ACTION_CLICK);
    assertTrue(node.isClickable());
    assertNotNull("no click action", click);
    assertEquals(ctx.getString(R.string.settings_profile_change), String.valueOf(click.getLabel()));
    assertTrue(node.isScreenReaderFocusable());
    assertNull(node.getStateDescription());
  }

  @Test
  public void theNameIsReadOutWhenItChanges() throws Exception {
    // why: who cannot see the row would not notice that another profile is shown.
    open(true);

    assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, value.getAccessibilityLiveRegion());
    assertEquals("Books", value.getText().toString());
  }

  @Test
  public void aChosenProfileIsNotAppliedYet() throws Exception {
    // why: a screen reader has to say that the choice still needs Confirm.
    open(true);

    instrumentation.runOnMainSync(() -> picker.choose("p2"));

    assertEquals("Receipts", value.getText().toString());
    assertEquals(
        ctx.getString(R.string.settings_profile_not_applied),
        String.valueOf(nodeOf().getStateDescription()));
  }

  @Test
  public void theReadOnlyRowIsOneItemWithoutAnAction() throws Exception {
    // why: a screen reader would offer a tap that does nothing.
    open(false);

    AccessibilityNodeInfoCompat node = nodeOf();
    assertTrue(node.isScreenReaderFocusable());
    assertFalse(node.isClickable());
    assertNull(action(node, AccessibilityNodeInfoCompat.ACTION_CLICK));
  }

  /**
   * Builds the row as the options dialog does and waits until the profiles are loaded. The row is
   * put on the screen: the node of a view that is not in a window says nothing about a tap.
   */
  private void open(boolean switchable) throws Exception {
    scenario.onActivity(
        activity -> {
          row = new LinearLayout(ctx);
          value = new TextView(ctx);
          row.addView(value);
          picker =
              new ProfilePicker(
                  ctx,
                  row,
                  value,
                  switchable,
                  SettingsProfiles.of(ctx),
                  io,
                  "test",
                  new Host());
          activity.setContentView(row);
        });
    io.submit(() -> {}).get();
    instrumentation.waitForIdleSync();
  }

  /** The row's node as a screen reader gets it. */
  private AccessibilityNodeInfoCompat nodeOf() {
    AtomicReference<AccessibilityNodeInfoCompat> node = new AtomicReference<>();
    instrumentation.runOnMainSync(
        () -> node.set(AccessibilityNodeInfoCompat.wrap(row.createAccessibilityNodeInfo())));
    return node.get();
  }

  private static AccessibilityActionCompat action(AccessibilityNodeInfoCompat node, int id) {
    for (AccessibilityActionCompat a : node.getActionList()) {
      if (a.getId() == id) return a;
    }
    return null;
  }

  private static final class Host implements ProfilePicker.Host {
    @NonNull
    @Override
    public SettingsSnapshot dialogState() {
      return SettingsSnapshot.defaults();
    }

    @Override
    public void showProfile(@NonNull SettingsSnapshot snapshot) {}

    @Override
    public void showSaved() {}

    @Override
    public boolean edited() {
      return false;
    }

    @Override
    public void deleteProfile(SettingsProfile profile) {}

    @Override
    public void askName(
        ProfileNameDialogFragment.Purpose purpose,
        String profileId,
        String initial,
        List<String> taken) {}

    @Override
    public void offerDelete(ProfileDeleteDialogFragment.Offer offer) {}
  }
}
