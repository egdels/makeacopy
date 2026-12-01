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
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.data.library.SettingsProfileEntity;
import de.schliweb.makeacopy.data.library.SettingsProfileRepository;
import de.schliweb.makeacopy.settings.MapSharedPreferences;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsProfiles;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
  private final Map<String, MapSharedPreferences> files = new HashMap<>();
  private final List<SettingsProfileEntity> stored = new ArrayList<>();
  private ExecutorService io;
  private Context ctx;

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
    String json = SettingsSnapshot.defaults().toJson(null);
    stored.add(new SettingsProfileEntity("p1", "Books", json, 0, 0));
    stored.add(new SettingsProfileEntity("p2", "Receipts", json, 0, 0));
    SettingsProfiles.setActiveId(
        ctx.getSharedPreferences(SettingsCatalog.PREFS_MAIN, Context.MODE_PRIVATE), "p1");
  }

  @After
  public void tearDown() {
    io.shutdownNow();
  }

  @Test
  public void theRowSaysWhatATapDoes() throws Exception {
    open(true);

    AccessibilityNodeInfoCompat node = nodeOf();
    AccessibilityActionCompat click = action(node, AccessibilityNodeInfoCompat.ACTION_CLICK);
    assertNotNull("no click action", click);
    assertEquals(ctx.getString(R.string.settings_profile_change), String.valueOf(click.getLabel()));
    assertTrue(node.isScreenReaderFocusable());
    assertNull(node.getStateDescription());
  }

  @Test
  public void theNameIsReadOutWhenItChanges() throws Exception {
    open(true);

    assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, value.getAccessibilityLiveRegion());
    assertEquals("Books", value.getText().toString());
  }

  @Test
  public void aChosenProfileIsNotAppliedYet() throws Exception {
    open(true);

    instrumentation.runOnMainSync(() -> picker.choose(stored.get(1)));

    assertEquals("Receipts", value.getText().toString());
    assertEquals(
        ctx.getString(R.string.settings_profile_not_applied),
        String.valueOf(nodeOf().getStateDescription()));
  }

  @Test
  public void theReadOnlyRowIsOneItemWithoutAnAction() throws Exception {
    open(false);

    AccessibilityNodeInfoCompat node = nodeOf();
    assertTrue(node.isScreenReaderFocusable());
    assertFalse(node.isClickable());
    assertNull(action(node, AccessibilityNodeInfoCompat.ACTION_CLICK));
  }

  /** Builds the row as the options dialog does and waits until the profiles are loaded. */
  private void open(boolean switchable) throws Exception {
    instrumentation.runOnMainSync(
        () -> {
          row = new LinearLayout(ctx);
          value = new TextView(ctx);
          row.addView(value);
          picker =
              new ProfilePicker(
                  ctx,
                  row,
                  value,
                  switchable,
                  new SettingsProfiles(new Repository()),
                  io,
                  "test",
                  new Host());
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

  private final class Repository implements SettingsProfileRepository {
    @Override
    public List<SettingsProfileEntity> getAll() {
      return new ArrayList<>(stored);
    }

    @Override
    public SettingsProfileEntity getById(String id) {
      for (SettingsProfileEntity p : stored) if (p.id.equals(id)) return p;
      return null;
    }

    @Override
    public void insert(SettingsProfileEntity profile) {
      stored.add(profile);
    }

    @Override
    public void update(SettingsProfileEntity profile) {}

    @Override
    public void updateSnapshots(Map<String, String> snapshots, long updatedAt) {
      snapshots.forEach(
          (id, json) -> {
            SettingsProfileEntity row = getById(id);
            if (row != null) {
              row.json = json;
              row.updatedAt = updatedAt;
            }
          });
    }

    @Override
    public int deleteById(String id) {
      return stored.size() > 1 && stored.removeIf(p -> p.id.equals(id)) ? 1 : 0;
    }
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
    public void deleteProfile(SettingsProfileEntity profile) {}
  }
}
