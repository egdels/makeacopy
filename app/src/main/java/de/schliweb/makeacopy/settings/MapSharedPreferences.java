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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * A {@link SharedPreferences} that lives in memory only. The options dialog binds its controls to
 * one of these to show the values of a profile without touching the saved settings, and unit tests
 * use it in place of the real preferences.
 *
 * <p>Like the real implementation, a getter throws {@link ClassCastException} when the key holds a
 * value of another type, and {@code apply()} makes the change visible at once.
 */
public final class MapSharedPreferences implements SharedPreferences {

  private final Map<String, Object> values = new HashMap<>();

  public MapSharedPreferences() {}

  /** A copy of {@code initial}. */
  public MapSharedPreferences(Map<String, ?> initial) {
    values.putAll(initial);
  }

  @Override
  public synchronized Map<String, ?> getAll() {
    return new HashMap<>(values);
  }

  @Override
  public synchronized String getString(String key, String defValue) {
    Object v = values.get(key);
    return v != null ? (String) v : defValue;
  }

  @SuppressWarnings("unchecked")
  @Override
  public synchronized Set<String> getStringSet(String key, Set<String> defValues) {
    Object v = values.get(key);
    return v != null ? new HashSet<>((Set<String>) v) : defValues;
  }

  @Override
  public synchronized int getInt(String key, int defValue) {
    Object v = values.get(key);
    return v != null ? (Integer) v : defValue;
  }

  @Override
  public synchronized long getLong(String key, long defValue) {
    Object v = values.get(key);
    return v != null ? (Long) v : defValue;
  }

  @Override
  public synchronized float getFloat(String key, float defValue) {
    Object v = values.get(key);
    return v != null ? (Float) v : defValue;
  }

  @Override
  public synchronized boolean getBoolean(String key, boolean defValue) {
    Object v = values.get(key);
    return v != null ? (Boolean) v : defValue;
  }

  @Override
  public synchronized boolean contains(String key) {
    return values.containsKey(key);
  }

  @Override
  public Editor edit() {
    return new MapEditor();
  }

  @Override
  public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
    // Nobody listens to a preview
  }

  @Override
  public void unregisterOnSharedPreferenceChangeListener(
      OnSharedPreferenceChangeListener listener) {
    // Nobody listens to a preview
  }

  private final class MapEditor implements Editor {
    private final Map<String, Object> pending = new HashMap<>();
    private final Set<String> removed = new HashSet<>();
    private boolean clear;

    @Override
    public Editor putString(String key, String value) {
      return put(key, value);
    }

    @Override
    public Editor putStringSet(String key, Set<String> values) {
      return put(key, values != null ? new HashSet<>(values) : null);
    }

    @Override
    public Editor putInt(String key, int value) {
      return put(key, value);
    }

    @Override
    public Editor putLong(String key, long value) {
      return put(key, value);
    }

    @Override
    public Editor putFloat(String key, float value) {
      return put(key, value);
    }

    @Override
    public Editor putBoolean(String key, boolean value) {
      return put(key, value);
    }

    /** As in the real implementation, putting {@code null} removes the key. */
    private Editor put(String key, Object value) {
      if (value == null) return remove(key);
      pending.put(key, value);
      removed.remove(key);
      return this;
    }

    @Override
    public Editor remove(String key) {
      pending.remove(key);
      removed.add(key);
      return this;
    }

    @Override
    public Editor clear() {
      clear = true;
      pending.clear();
      removed.clear();
      return this;
    }

    @Override
    public boolean commit() {
      synchronized (MapSharedPreferences.this) {
        if (clear) values.clear();
        for (String key : removed) values.remove(key);
        values.putAll(pending);
      }
      return true;
    }

    @Override
    public void apply() {
      commit();
    }
  }
}
