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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Preference files with a disk behind them, for tests of what survives a killed process or a full
 * disk.
 *
 * <p>Models what Android documents: {@code commit()} changes the memory and then the disk, and
 * reports a failed disk write while the memory keeps the change; {@code apply()} changes the memory
 * at once and reaches the disk only later, here never before {@link #flush()}.
 */
final class TestDisk {

  /** The process died. An {@link Error}, so no cleanup code for failures runs. */
  static final class Killed extends Error {}

  private final Map<String, Map<String, Object>> stored = new HashMap<>();
  private final Map<String, MapSharedPreferences> memory = new HashMap<>();
  private int killIn = -1;
  private int failIn = -1;

  SharedPreferences open(String file) {
    return new Prefs(file);
  }

  /** Kills the process at write {@code n}: even numbers before a commit's disk write, odd after. */
  void killAtWrite(int n) {
    killIn = n;
  }

  /** Lets the disk write of commit {@code n} fail, once. */
  void failCommit(int n) {
    failIn = n;
  }

  void flush() {
    memory.forEach((file, prefs) -> stored.put(file, new HashMap<>(prefs.getAll())));
  }

  /** A new process: the memory is read from the disk again. */
  void restart() {
    memory.clear();
    killIn = -1;
    failIn = -1;
  }

  void clear() {
    stored.clear();
    restart();
  }

  /** Files that a backup leaves out, after it was restored on another device. */
  void lose(String... files) {
    stored.keySet().removeAll(List.of(files));
    restart();
  }

  /** What every file holds for this process; files without a value are left out. */
  Map<String, Map<String, ?>> memory() {
    Map<String, Map<String, ?>> all = new TreeMap<>();
    memory.forEach(
        (file, prefs) -> {
          if (!prefs.getAll().isEmpty()) all.put(file, prefs.getAll());
        });
    return all;
  }

  private MapSharedPreferences values(String file) {
    return memory.computeIfAbsent(
        file, f -> new MapSharedPreferences(stored.getOrDefault(f, Map.of())));
  }

  private void killPoint() {
    if (killIn >= 0 && killIn-- == 0) throw new Killed();
  }

  private final class Prefs implements SharedPreferences {
    private final String file;

    Prefs(String file) {
      this.file = file;
    }

    @Override
    public Map<String, ?> getAll() {
      return values(file).getAll();
    }

    @Override
    public String getString(String key, String defValue) {
      return values(file).getString(key, defValue);
    }

    @Override
    public Set<String> getStringSet(String key, Set<String> defValues) {
      return values(file).getStringSet(key, defValues);
    }

    @Override
    public int getInt(String key, int defValue) {
      return values(file).getInt(key, defValue);
    }

    @Override
    public long getLong(String key, long defValue) {
      return values(file).getLong(key, defValue);
    }

    @Override
    public float getFloat(String key, float defValue) {
      return values(file).getFloat(key, defValue);
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
      return values(file).getBoolean(key, defValue);
    }

    @Override
    public boolean contains(String key) {
      return values(file).contains(key);
    }

    @Override
    public Editor edit() {
      return new DiskEditor(file, values(file).edit());
    }

    @Override
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
  }

  private final class DiskEditor implements SharedPreferences.Editor {
    private final String file;
    private final SharedPreferences.Editor editor;

    DiskEditor(String file, SharedPreferences.Editor editor) {
      this.file = file;
      this.editor = editor;
    }

    @Override
    public SharedPreferences.Editor putString(String key, String value) {
      editor.putString(key, value);
      return this;
    }

    @Override
    public SharedPreferences.Editor putStringSet(String key, Set<String> values) {
      editor.putStringSet(key, values);
      return this;
    }

    @Override
    public SharedPreferences.Editor putInt(String key, int value) {
      editor.putInt(key, value);
      return this;
    }

    @Override
    public SharedPreferences.Editor putLong(String key, long value) {
      editor.putLong(key, value);
      return this;
    }

    @Override
    public SharedPreferences.Editor putFloat(String key, float value) {
      editor.putFloat(key, value);
      return this;
    }

    @Override
    public SharedPreferences.Editor putBoolean(String key, boolean value) {
      editor.putBoolean(key, value);
      return this;
    }

    @Override
    public SharedPreferences.Editor remove(String key) {
      editor.remove(key);
      return this;
    }

    @Override
    public SharedPreferences.Editor clear() {
      editor.clear();
      return this;
    }

    @Override
    public boolean commit() {
      editor.commit();
      killPoint();
      if (failIn >= 0 && failIn-- == 0) return false;
      stored.put(file, new HashMap<>(values(file).getAll()));
      killPoint();
      return true;
    }

    @Override
    public void apply() {
      editor.commit();
    }
  }
}
