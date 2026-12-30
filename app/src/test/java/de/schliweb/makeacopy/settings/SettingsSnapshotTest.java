/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.settings;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import com.google.gson.JsonParser;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public class SettingsSnapshotTest {

  private final Map<String, MapSharedPreferences> files = new HashMap<>();
  private SharedPreferences source(String name) {
    return files.computeIfAbsent(name, n -> new MapSharedPreferences());
  }

  private SharedPreferences main() {
    return source(SettingsCatalog.PREFS_MAIN);
  }

  private SharedPreferences locations() {
    return source(SettingsCatalog.PREFS_LOCATIONS);
  }

  @Test
  public void captureReadsEveryTypeFromEveryFile() {
    // why: a setting that is not read here is missing from the saved profile.
    main().edit().putBoolean("skip_ocr", true).putString("page_format", "A4").apply();
    source(SettingsCatalog.PREFS_CROP).edit().putFloat("aspect_custom_w", 1.5f).apply();
    locations().edit().putString("inbox_uri", "content://tree/x").apply();

    SettingsSnapshot snapshot = SettingsSnapshot.capture(this::source);

    assertEquals(true, snapshot.values().get("export_options/skip_ocr"));
    assertEquals("A4", snapshot.values().get("export_options/page_format"));
    assertEquals(1.5f, snapshot.values().get("crop_options/aspect_custom_w"));
    assertEquals("content://tree/x", snapshot.values().get("export_locations/inbox_uri"));
  }

  @Test
  public void unsetPreferencesAreNotCaptured() {
    // why: a profile must not pin what was never chosen, such as "same language as the system".
    assertTrue(SettingsSnapshot.capture(this::source).values().isEmpty());
  }

  @Test
  public void deviceSettingsAreNeverCaptured() {
    // why: a switch of profile would change the app language or the accessibility mode.
    main()
        .edit()
        .putBoolean("accessibility_mode", true)
        .putString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, "p1")
        .putBoolean("inbox_enabled", true)
        .apply();
    source(SettingsCatalog.PREFS_LANGUAGE).edit().putString("tag", "de").apply();

    Map<String, Object> values = SettingsSnapshot.capture(this::source).values();

    assertEquals(Map.of("export_options/inbox_enabled", true), values);
  }

  @Test
  public void everyProfileSettingRoundTripsThroughPreferences() {
    // why: a setting that is lost on the way is back at its default after a switch.
    // Give every profile setting a value that differs from its default
    for (SettingsCatalog.Setting s : SettingsCatalog.profileSettings()) {
      SharedPreferences.Editor e = source(s.prefsFile()).edit();
      switch (s.type()) {
        case BOOLEAN -> e.putBoolean(s.key(), !Boolean.TRUE.equals(s.defaultValue()));
        case STRING -> e.putString(s.key(), "changed");
        case INT -> e.putInt(s.key(), 12345);
        case FLOAT -> e.putFloat(s.key(), 2.5f);
      }
      e.apply();
    }
    SettingsSnapshot captured = SettingsSnapshot.capture(this::source);
    assertEquals(SettingsCatalog.profileSettings().size(), captured.values().size());

    files.clear();
    captured.apply(this::source);

    assertEquals(captured, SettingsSnapshot.capture(this::source));
  }

  @Test
  public void applyWritesDefaultsForMissingValuesAndRemovesUnsetOnes() {
    // why: choices of the previous profile would stay in place after a switch.
    main().edit().putBoolean("skip_ocr", true).putString("ocr_language", "deu").apply();

    SettingsSnapshot.defaults().apply(this::source);

    assertFalse(main().getBoolean("skip_ocr", true));
    assertTrue(main().getBoolean("paddle_best_ocr", false));
    // Default null means "not set": the key goes away
    assertFalse(main().contains("ocr_language"));
  }

  @Test
  public void applyLeavesDeviceSettingsAlone() {
    // why: a switch must not reset the app language, accessibility mode or active profile.
    main()
        .edit()
        .putBoolean("accessibility_mode", true)
        .putString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, "p1")
        .apply();
    source(SettingsCatalog.PREFS_LANGUAGE).edit().putString("tag", "de").apply();

    SettingsSnapshot.defaults().apply(this::source);

    assertTrue(main().getBoolean("accessibility_mode", false));
    assertEquals("p1", SettingsProfiles.activeId(main()));
    assertEquals("de", source(SettingsCatalog.PREFS_LANGUAGE).getString("tag", ""));
  }

  @Test
  public void captureTreatsAValueOfTheWrongTypeAsUnset() {
    // why: a leftover of another type would crash the options when they are opened.
    main().edit().putString("skip_ocr", "yes").apply();

    assertTrue(SettingsSnapshot.capture(this::source).values().isEmpty());
  }

  @Test
  public void jsonRoundTrip() {
    // why: profiles are stored as this JSON; what it loses is gone after the next switch.
    main().edit().putBoolean("skip_ocr", true).putString("page_format", "A4").apply();
    source(SettingsCatalog.PREFS_CROP).edit().putFloat("aspect_custom_h", 0.25f).apply();
    SettingsSnapshot captured = SettingsSnapshot.capture(this::source);

    SettingsSnapshot read = SettingsSnapshot.fromJson(captured.toJson("4.7.0"));

    assertEquals(captured, read);
    assertEquals(SettingsSnapshot.VERSION, read.version());
    assertEquals("4.7.0", read.app());
  }

  @Test
  public void jsonHasVersionAppAndSettings() {
    // why: profiles stored in this format have to stay readable after an update.
    main().edit().putBoolean("skip_ocr", true).apply();

    String json = SettingsSnapshot.capture(this::source).toJson("4.7.0");

    String expected =
        "{\"version\":1,\"app\":\"4.7.0\",\"settings\":{\"export_options/skip_ocr\":true}}";
    assertEquals(JsonParser.parseString(expected), JsonParser.parseString(json));
  }

  @Test
  public void importingAnOlderFileFillsMissingKeysFromTheDefaults() {
    // why: after an update, an old profile would leave new settings as the last one had them.
    // A version 1 file written before most settings existed
    String old = "{\"version\":1,\"settings\":{\"export_options/skip_ocr\":true}}";

    SettingsSnapshot snapshot = SettingsSnapshot.fromJson(old);
    snapshot.apply(this::source);

    assertTrue(main().getBoolean("skip_ocr", false));
    for (SettingsCatalog.Setting s : SettingsCatalog.profileSettings()) {
      if (s.key().equals("skip_ocr") || s.defaultValue() == null) continue;
      assertEquals(s.key(), s.defaultValue(), source(s.prefsFile()).getAll().get(s.key()));
    }
    assertNull(snapshot.app());
  }

  @Test
  public void importingIgnoresUnknownKeysAndValuesOfTheWrongType() {
    // why: a file of another version must not change device settings or crash the app.
    String json =
        "{\"version\":2,\"app\":\"9.9\",\"settings\":{"
            + "\"export_options/no_such_setting\":true,"
            + "\"export_options/skip_ocr\":\"yes\","
            + "\"export_options/skip_cropping\":true,"
            + "\"export_options/accessibility_mode\":true,"
            + "\"crop_options/aspect_custom_w\":[1]}}";

    SettingsSnapshot snapshot = SettingsSnapshot.fromJson(json);

    assertEquals(Map.of("export_options/skip_cropping", true), snapshot.values());
    assertEquals(2, snapshot.version());
  }

  @Test
  public void importingIgnoresNumbersThatDoNotFitThePreferenceType() {
    // why: an invalid number must not silently become a different setting on import.
    String json =
        "{\"settings\":{"
            + "\"crop_options/aspect_custom_w\":1e100,"
            + "\"crop_options/aspect_custom_h\":1.5,"
            + "\"export_options/skip_ocr\":true}}";

    assertEquals(
        Map.of("crop_options/aspect_custom_h", 1.5f, "export_options/skip_ocr", true),
        SettingsSnapshot.fromJson(json).values());
    // 2^32 + 2: cut down to an int it would be 2, not the 1 that stands for "no version"
    assertEquals(1, SettingsSnapshot.fromJson("{\"version\":4294967298,\"settings\":{}}").version());
  }

  @Test
  public void theInboxFolderIsPartOfAProfile() {
    // why: after a switch, scans would go to the folder of the other profile.
    locations().edit().putString("inbox_uri", "content://tree/x").apply();
    SettingsSnapshot stored =
        SettingsSnapshot.fromJson(SettingsSnapshot.capture(this::source).toJson(null));
    locations().edit().remove("inbox_uri").apply();

    stored.apply(this::source);

    assertEquals("content://tree/x", locations().getString("inbox_uri", null));
  }

  @Test
  public void aValueLeftOutEqualsItsDefault() {
    // why: a profile is compared with the live settings, where applying it wrote every default.
    main().edit().putBoolean("paddle_best_ocr", true).putBoolean("skip_ocr", false).apply();
    assertEquals(SettingsSnapshot.defaults(), SettingsSnapshot.capture(this::source));

    main().edit().putBoolean("paddle_best_ocr", false).apply();
    assertNotEquals(SettingsSnapshot.defaults(), SettingsSnapshot.capture(this::source));
  }

  @Test
  public void anExportedFileNeverCarriesTheInboxFolder() {
    // why: the folder can name a person or an account, and is of no use on another device.
    locations().edit().putString("inbox_uri", "content://tree/x").apply();
    main().edit().putBoolean("inbox_enabled", true).apply();

    String json = SettingsSnapshot.capture(this::source).portable().toJson("4.7.0");

    assertFalse(json, json.contains("inbox_uri"));
    assertTrue(json, json.contains("\"export_options/inbox_enabled\": true"));
  }

  @Test
  public void importingIgnoresTheInboxFolder() {
    // why: the app has no permission for the folder of another device, so scans could not be saved.
    String json =
        "{\"version\":1,\"settings\":{"
            + "\"export_locations/inbox_uri\":\"content://tree/other-device\","
            + "\"export_options/inbox_enabled\":true}}";
    locations().edit().putString("inbox_uri", "content://tree/x").apply();

    SettingsSnapshot.fromJson(json).portable().apply(this::source);

    // Inbox mode stays on, but only takes effect once a folder is chosen on this device
    assertNull(locations().getString("inbox_uri", null));
    assertTrue(main().getBoolean("inbox_enabled", false));
  }

  @Test
  public void importingRejectsWhatIsNotASnapshot() {
    // why: a damaged profile would otherwise be applied as if everything were at its default.
    assertThrows(IllegalArgumentException.class, () -> SettingsSnapshot.fromJson("not json"));
    assertThrows(IllegalArgumentException.class, () -> SettingsSnapshot.fromJson("[1,2]"));
    assertThrows(IllegalArgumentException.class, () -> SettingsSnapshot.fromJson("{\"version\":1}"));
    assertThrows(
        IllegalArgumentException.class, () -> SettingsSnapshot.fromJson("{\"settings\":[]}"));
  }
}
