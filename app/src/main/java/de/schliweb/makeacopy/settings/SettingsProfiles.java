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
import java.util.function.LongSupplier;

/**
 * The operations on saved settings profiles: create, rename, update, delete. Blocks on the
 * database, so call it off the main thread. Which profile is active is a device preference, kept
 * with {@link #activeId} and {@link #setActiveId}; an id that no longer names a profile means that
 * none is active.
 */
public final class SettingsProfiles {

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

  public void delete(@NonNull String id) {
    repository.deleteById(id);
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
