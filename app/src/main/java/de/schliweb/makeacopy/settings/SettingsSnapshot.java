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

import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * The values of every {@link SettingsCatalog.Scope#PROFILE} setting at one moment. This is what a
 * settings profile stores. It is built from {@link SettingsCatalog#ALL} by type, so no key is named
 * here: a setting added to the catalog is part of the snapshot automatically.
 *
 * <p>A setting without a value in the snapshot stands for its catalog default. That keeps old
 * exports readable after a setting is added, and lets an unset preference ("system language", "by
 * page count") round-trip as an absent key.
 *
 * <p>File format, {@link #VERSION} 1:
 *
 * <pre>{@code
 * {"version": 1, "app": "4.7.0", "settings": {"export_options/skip_ocr": true, ...}}
 * }</pre>
 *
 * Settings are named {@code <prefs file>/<key>}, as keys are only unique within one file. Unknown
 * keys are ignored on import, and so are values of the wrong type. A file meant for another device
 * is written from {@link #portable()}, and an imported one is read through it.
 *
 * <p>No Android dependency beyond the {@link SharedPreferences} interface, so plain unit tests
 * cover it.
 */
public final class SettingsSnapshot {

  /** The version of the file format written by this class. */
  public static final int VERSION = 1;

  private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

  private final int version;
  @Nullable private final String app;
  private final Map<String, Object> values;

  private SettingsSnapshot(int version, @Nullable String app, Map<String, Object> values) {
    this.version = version;
    this.app = app;
    this.values = Collections.unmodifiableMap(values);
  }

  /** The snapshot of all-default settings. */
  @NonNull
  public static SettingsSnapshot defaults() {
    return new SettingsSnapshot(VERSION, null, new LinkedHashMap<>());
  }

  /**
   * Reads the current value of every profile setting.
   *
   * @param source the preference file for a catalog file name
   */
  @NonNull
  public static SettingsSnapshot capture(@NonNull Function<String, SharedPreferences> source) {
    Map<String, Object> values = new LinkedHashMap<>();
    for (SettingsCatalog.Setting s : SettingsCatalog.profileSettings()) {
      SharedPreferences prefs = source.apply(s.prefsFile());
      Object v = read(prefs, s);
      if (v != null) values.put(id(s), v);
    }
    return new SettingsSnapshot(VERSION, null, values);
  }

  /**
   * Writes every profile setting: the captured value, or the catalog default (which for an unset
   * preference means removing the key). Settings of device scope are not touched.
   */
  public void apply(@NonNull Function<String, SharedPreferences> source) {
    write(settings(), source);
  }

  /** Writes {@code settings} to their preference files; a {@code null} value removes the key. */
  public static void write(
      @NonNull Map<SettingsCatalog.Setting, Object> settings,
      @NonNull Function<String, SharedPreferences> source) {
    byFile(settings)
        .forEach((file, changes) -> PreferenceCommits.edit(source.apply(file), changes).apply());
  }

  /** The changes to each preference file, by key. */
  static Map<String, Map<String, Object>> byFile(Map<SettingsCatalog.Setting, Object> settings) {
    Map<String, Map<String, Object>> files = new LinkedHashMap<>();
    settings.forEach(
        (s, v) -> files.computeIfAbsent(s.prefsFile(), f -> new LinkedHashMap<>()).put(s.key(), v));
    return files;
  }

  /**
   * The value of every profile setting, in catalog order: the captured one, or the catalog default,
   * which is {@code null} for a preference that is unset by default.
   */
  @NonNull
  Map<SettingsCatalog.Setting, Object> settings() {
    Map<SettingsCatalog.Setting, Object> all = new LinkedHashMap<>();
    for (SettingsCatalog.Setting s : SettingsCatalog.profileSettings()) {
      all.put(s, values.getOrDefault(id(s), s.defaultValue()));
    }
    return all;
  }

  /** The stored value of a setting; {@code null} when the snapshot leaves it at its default. */
  @Nullable
  public Object get(@NonNull SettingsCatalog.Setting setting) {
    return values.get(id(setting));
  }

  /** The values by {@code <prefs file>/<key>}, in catalog order; defaults are left out. */
  @NonNull
  public Map<String, Object> values() {
    return values;
  }

  /**
   * This snapshot without its {@link SettingsCatalog.Setting#deviceBound() device-bound} values,
   * which then stand for their defaults. This is what an exported file holds, and what is kept of
   * an imported one: a folder permission of one device means nothing on another.
   */
  @NonNull
  public SettingsSnapshot portable() {
    Map<String, Object> kept = new LinkedHashMap<>(values);
    for (SettingsCatalog.Setting s : SettingsCatalog.profileSettings()) {
      if (s.deviceBound()) kept.remove(id(s));
    }
    return new SettingsSnapshot(version, app, kept);
  }

  /** This snapshot with the device-bound values of {@code other} in place of its own. */
  @NonNull
  SettingsSnapshot withDeviceBoundFrom(@NonNull SettingsSnapshot other) {
    Map<String, Object> merged = new LinkedHashMap<>(portable().values);
    for (SettingsCatalog.Setting s : SettingsCatalog.profileSettings()) {
      Object v = s.deviceBound() ? other.get(s) : null;
      if (v != null) merged.put(id(s), v);
    }
    return new SettingsSnapshot(version, app, merged);
  }

  boolean hasDeviceBound() {
    return portable().values.size() < values.size();
  }

  /** The file format version this snapshot was read from, or {@link #VERSION} when captured. */
  public int version() {
    return version;
  }

  /** The app version that wrote the file, if it said so. */
  @Nullable
  public String app() {
    return app;
  }

  /**
   * The snapshot as a file.
   *
   * @param appVersion the {@code versionName} of this app, recorded for whoever reads the file
   */
  @NonNull
  public String toJson(@Nullable String appVersion) {
    JsonObject root = new JsonObject();
    root.addProperty("version", VERSION);
    if (appVersion != null) root.addProperty("app", appVersion);
    JsonObject settings = new JsonObject();
    for (Map.Entry<String, Object> e : values.entrySet()) {
      Object v = e.getValue();
      if (v instanceof Boolean b) settings.addProperty(e.getKey(), b);
      else if (v instanceof Number n) settings.addProperty(e.getKey(), n);
      else settings.addProperty(e.getKey(), v.toString());
    }
    root.add("settings", settings);
    return GSON.toJson(root);
  }

  /**
   * Reads a snapshot from a file written by any version of the app. Unknown keys are dropped, as
   * are values that do not fit their setting's type.
   *
   * @throws IllegalArgumentException if {@code json} is not a settings snapshot at all
   */
  @NonNull
  public static SettingsSnapshot fromJson(@NonNull String json) {
    JsonObject root;
    try {
      JsonElement parsed = JsonParser.parseString(json);
      if (!parsed.isJsonObject()) throw new IllegalArgumentException("not a JSON object");
      root = parsed.getAsJsonObject();
    } catch (JsonParseException e) {
      throw new IllegalArgumentException("not valid JSON", e);
    }
    JsonElement settings = root.get("settings");
    if (settings == null || !settings.isJsonObject()) {
      throw new IllegalArgumentException("no \"settings\" object");
    }
    JsonObject in = settings.getAsJsonObject();
    Map<String, Object> values = new LinkedHashMap<>();
    for (SettingsCatalog.Setting s : SettingsCatalog.profileSettings()) {
      JsonElement el = in.get(id(s));
      Object v = el != null ? parse(el, s.type()) : null;
      if (v != null) values.put(id(s), v);
    }
    return new SettingsSnapshot(
        intOr(root.get("version"), 1), stringOrNull(root.get("app")), values);
  }

  /** Whether both stand for the same settings; a value left out equals its default. */
  @Override
  public boolean equals(Object o) {
    return o instanceof SettingsSnapshot other && settings().equals(other.settings());
  }

  @Override
  public int hashCode() {
    return settings().hashCode();
  }

  private static String id(SettingsCatalog.Setting s) {
    return s.prefsFile() + "/" + s.key();
  }

  @Nullable
  private static Object read(SharedPreferences prefs, SettingsCatalog.Setting s) {
    if (!prefs.contains(s.key())) return null;
    try {
      return switch (s.type()) {
        case BOOLEAN -> prefs.getBoolean(s.key(), false);
        case STRING -> prefs.getString(s.key(), null);
        case INT -> prefs.getInt(s.key(), 0);
        case FLOAT -> prefs.getFloat(s.key(), 0f);
      };
    } catch (ClassCastException e) {
      // A leftover of another type under this key: treat it as unset
      return null;
    }
  }

  @Nullable
  private static Object parse(JsonElement el, SettingsCatalog.Type type) {
    if (!el.isJsonPrimitive()) return null;
    try {
      return switch (type) {
        case BOOLEAN -> el.getAsJsonPrimitive().isBoolean() ? el.getAsBoolean() : null;
        case STRING -> el.getAsJsonPrimitive().isString() ? el.getAsString() : null;
        case INT -> el.getAsJsonPrimitive().isNumber()
            ? el.getAsBigDecimal().intValueExact()
            : null;
        case FLOAT -> {
          if (!el.getAsJsonPrimitive().isNumber()) yield null;
          float value = el.getAsFloat();
          yield Float.isFinite(value) ? value : null;
        }
      };
    } catch (ArithmeticException | NumberFormatException e) {
      return null;
    }
  }

  private static int intOr(@Nullable JsonElement el, int fallback) {
    Object v = el != null && el.isJsonPrimitive() ? parse(el, SettingsCatalog.Type.INT) : null;
    return v != null ? (Integer) v : fallback;
  }

  @Nullable
  private static String stringOrNull(@Nullable JsonElement el) {
    Object v = el != null && el.isJsonPrimitive() ? parse(el, SettingsCatalog.Type.STRING) : null;
    return (String) v;
  }
}
