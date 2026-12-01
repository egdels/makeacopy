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

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import de.schliweb.makeacopy.settings.MapSharedPreferences;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A context whose settings files are copies in memory. The options dialog binds its panels to one
 * to show the values of a profile, and reads the controls back through one to get a snapshot of
 * what the dialog shows, without any of it reaching the saved settings. Files outside {@link
 * SettingsCatalog} pass through to the base context.
 */
final class ProfilePreviewContext extends ContextWrapper {

  private final Map<String, MapSharedPreferences> files = new HashMap<>();

  /**
   * A copy of the settings seen through {@code base}, with the profile settings of {@code profile}
   * laid over it ({@code null} leaves them as they are). Device settings always stay as they are.
   */
  ProfilePreviewContext(@NonNull Context base, @Nullable SettingsSnapshot profile) {
    super(base);
    if (profile != null) profile.apply(this::prefs);
  }

  @Override
  public SharedPreferences getSharedPreferences(String name, int mode) {
    return isCatalogFile(name) ? prefs(name) : super.getSharedPreferences(name, mode);
  }

  /** The settings these files currently hold. */
  @NonNull
  SettingsSnapshot capture() {
    return SettingsSnapshot.capture(this::prefs);
  }

  /** Captures only catalogued writes, without retaining the context or its views. */
  PreferenceChanges changesFrom(@NonNull Context live) {
    Map<String, Map<String, ?>> before = new HashMap<>();
    Map<String, Map<String, ?>> after = new HashMap<>();
    Map<SettingsCatalog.Setting, Object> changes = new LinkedHashMap<>();
    for (SettingsCatalog.Setting setting : SettingsCatalog.ALL) {
      if (setting.group() == SettingsCatalog.Group.APP
          && !setting.prefsFile().equals(SettingsCatalog.PREFS_MAIN)) {
        continue;
      }
      String file = setting.prefsFile();
      Object oldValue =
          before
              .computeIfAbsent(file, f -> live.getSharedPreferences(f, MODE_PRIVATE).getAll())
              .get(setting.key());
      Object newValue = after.computeIfAbsent(file, f -> prefs(f).getAll()).get(setting.key());
      if (!Objects.equals(oldValue, newValue)) changes.put(setting, newValue);
    }
    return new PreferenceChanges(changes);
  }

  record PreferenceChanges(Map<SettingsCatalog.Setting, Object> values) {
    void apply(Context context) {
      Map<String, SharedPreferences.Editor> editors = new LinkedHashMap<>();
      values.forEach(
          (setting, value) -> {
            SharedPreferences.Editor editor =
                editors.computeIfAbsent(
                    setting.prefsFile(), f -> context.getSharedPreferences(f, MODE_PRIVATE).edit());
            String key = setting.key();
            if (value == null) {
              editor.remove(key);
            } else {
              switch (setting.type()) {
                case BOOLEAN -> editor.putBoolean(key, (Boolean) value);
                case STRING -> editor.putString(key, (String) value);
                case INT -> editor.putInt(key, (Integer) value);
                case FLOAT -> editor.putFloat(key, (Float) value);
              }
            }
          });
      editors.values().forEach(SharedPreferences.Editor::apply);
    }
  }

  private MapSharedPreferences prefs(String name) {
    return files.computeIfAbsent(
        name,
        n ->
            new MapSharedPreferences(
                getBaseContext().getSharedPreferences(n, MODE_PRIVATE).getAll()));
  }

  private static boolean isCatalogFile(String name) {
    for (SettingsCatalog.Setting s : SettingsCatalog.ALL) {
      if (s.prefsFile().equals(name)) return true;
    }
    return false;
  }
}
