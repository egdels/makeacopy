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
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Writes to several preference files, one after the other, each on disk before the next begins. A
 * write that fails takes back all the earlier ones, so the caller sees either every change or none.
 *
 * <p>{@link SharedPreferences.Editor#commit()} alone does not give that: when the disk write fails,
 * the new values stay in memory. Being killed between two writes is not a failure in this sense;
 * whoever orders the writes has to make each prefix of them recoverable.
 */
final class PreferenceCommits {

  private record Undo(SharedPreferences prefs, Map<String, Object> before) {}

  private final Deque<Undo> done = new ArrayDeque<>();

  /**
   * Writes {@code changes}, where a {@code null} value removes the key.
   *
   * @throws IllegalStateException if the file cannot be written; nothing written through this
   *     object is left in place then
   */
  void commit(@NonNull SharedPreferences prefs, @NonNull Map<String, ?> changes) {
    if (changes.isEmpty()) return;
    Map<String, ?> all = prefs.getAll();
    Map<String, Object> before = new HashMap<>();
    for (String key : changes.keySet()) before.put(key, all.get(key));
    done.push(new Undo(prefs, before));
    if (edit(prefs, changes).commit()) return;
    while (!done.isEmpty()) {
      Undo undo = done.pop();
      edit(undo.prefs(), undo.before()).apply();
    }
    throw new IllegalStateException("The settings could not be written");
  }

  /** An editor holding {@code changes}, where a {@code null} value removes the key. */
  @SuppressWarnings("unchecked")
  static SharedPreferences.Editor edit(SharedPreferences prefs, Map<String, ?> changes) {
    SharedPreferences.Editor editor = prefs.edit();
    changes.forEach(
        (key, value) -> {
          if (value == null) editor.remove(key);
          else if (value instanceof Boolean b) editor.putBoolean(key, b);
          else if (value instanceof String s) editor.putString(key, s);
          else if (value instanceof Integer i) editor.putInt(key, i);
          else if (value instanceof Long l) editor.putLong(key, l);
          else if (value instanceof Float f) editor.putFloat(key, f);
          else if (value instanceof Set<?> s) {
            editor.putStringSet(key, new HashSet<>((Set<String>) s));
          } else throw new IllegalArgumentException(key + " has an unsupported type");
        });
    return editor;
  }
}
