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
import de.schliweb.makeacopy.data.library.SettingsProfileEntity;
import de.schliweb.makeacopy.data.library.SettingsProfileRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * The operations on saved settings profiles: create, rename, update, delete. Blocks on the
 * database, so call it off the main thread. Which profile is active is a device preference, kept
 * with {@link #activeId} and {@link #setActiveId}.
 */
public final class SettingsProfiles {

  private static final String DEFAULT_ID = "default";
  private static final Object LIFECYCLE_LOCK = new Object();

  private final SettingsProfileRepository repository;
  private final LongSupplier clock;

  public SettingsProfiles(@NonNull SettingsProfileRepository repository) {
    this(repository, System::currentTimeMillis);
  }

  public SettingsProfiles(
      @NonNull SettingsProfileRepository repository, @NonNull LongSupplier clock) {
    this.repository = repository;
    this.clock = clock;
  }

  /** All profiles, ordered by name. */
  @NonNull
  public List<SettingsProfileEntity> list() {
    return repository.getAll();
  }

  /**
   * Saves {@code snapshot} as a new profile.
   *
   * @throws IllegalArgumentException if {@code name} is blank
   */
  @NonNull
  public SettingsProfileEntity create(
      @NonNull String name, @NonNull SettingsSnapshot snapshot, @Nullable String appVersion) {
    long now = clock.getAsLong();
    SettingsProfileEntity profile =
        new SettingsProfileEntity(
            UUID.randomUUID().toString(), requireName(name), snapshot.toJson(appVersion), now, now);
    repository.insert(profile);
    return profile;
  }

  /** Establishes an active profile from live preferences when the saved ID has no row. */
  public void ensureActive(
      String defaultName, @Nullable String appVersion, Function<String, SharedPreferences> prefs) {
    synchronized (LIFECYCLE_LOCK) {
      SharedPreferences main = prefs.apply(SettingsCatalog.PREFS_MAIN);
      String id = activeId(main);
      if (id != null && repository.getById(id) != null) return;
      if (repository.getById(DEFAULT_ID) == null) {
        long now = clock.getAsLong();
        repository.insert(
            new SettingsProfileEntity(
                DEFAULT_ID,
                defaultName,
                SettingsSnapshot.capture(prefs).toJson(appVersion),
                now,
                now));
      }
      setActiveId(main, DEFAULT_ID);
    }
  }

  /**
   * Gives a profile a new name.
   *
   * @throws IllegalArgumentException if {@code name} is blank
   */
  public void rename(@NonNull String id, @NonNull String name) {
    String trimmed = requireName(name);
    SettingsProfileEntity profile = repository.getById(id);
    if (profile == null) return;
    profile.name = trimmed;
    profile.updatedAt = clock.getAsLong();
    repository.update(profile);
  }

  /** Replaces the settings of a profile; does nothing if the profile has been deleted. */
  public void update(
      @NonNull String id, @NonNull SettingsSnapshot snapshot, @Nullable String appVersion) {
    SettingsProfileEntity profile = repository.getById(id);
    if (profile == null) return;
    profile.json = snapshot.toJson(appVersion);
    profile.updatedAt = clock.getAsLong();
    repository.update(profile);
  }

  /** Writes the outgoing profiles atomically. Serialization failures leave every row untouched. */
  public void updateSnapshots(
      @NonNull Map<String, SettingsSnapshot> snapshots, @Nullable String appVersion) {
    Map<String, String> serialized = new LinkedHashMap<>();
    snapshots.forEach((id, snapshot) -> serialized.put(id, snapshot.toJson(appVersion)));
    repository.updateSnapshots(serialized, clock.getAsLong());
  }

  /**
   * Deletes the profile if another remains. The first surviving profile replaces a deleted active
   * profile. Returns whether live settings changed.
   */
  public boolean delete(@NonNull String id, Function<String, SharedPreferences> prefs) {
    synchronized (LIFECYCLE_LOCK) {
      SharedPreferences main = prefs.apply(SettingsCatalog.PREFS_MAIN);
      SettingsProfileEntity replacement = null;
      SettingsSnapshot snapshot = null;
      if (id.equals(activeId(main))) {
        for (SettingsProfileEntity profile : repository.getAll()) {
          if (!id.equals(profile.id)) {
            replacement = profile;
            snapshot = snapshotOf(profile);
            break;
          }
        }
      }
      if (repository.deleteById(id) == 0)
        throw new IllegalStateException("Profile cannot be deleted");
      if (replacement == null) return false;
      snapshot.apply(prefs);
      setActiveId(main, replacement.id);
      return true;
    }
  }

  /**
   * The settings of a profile.
   *
   * @throws IllegalArgumentException if the stored JSON is not a settings snapshot
   */
  @NonNull
  public static SettingsSnapshot snapshotOf(@NonNull SettingsProfileEntity profile) {
    return SettingsSnapshot.fromJson(profile.json);
  }

  /** The id of the active profile, or {@code null}. */
  @Nullable
  public static String activeId(@NonNull SharedPreferences main) {
    return main.getString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, null);
  }

  public static void setActiveId(@NonNull SharedPreferences main, @NonNull String id) {
    main.edit().putString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, id).apply();
  }

  private static String requireName(String name) {
    String trimmed = name.trim();
    if (trimmed.isEmpty()) throw new IllegalArgumentException("A profile needs a name");
    return trimmed;
  }
}
