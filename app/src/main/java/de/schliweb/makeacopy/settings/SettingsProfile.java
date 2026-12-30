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

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * A stored settings profile.
 *
 * @param json the settings that may leave the device, as written by {@link SettingsSnapshot#toJson}
 * @param locationsJson the device-bound settings in the same format; {@code null} when there are
 *     none, which is also the case after a restore from a backup
 */
public record SettingsProfile(
    @NonNull String id,
    @NonNull String name,
    @NonNull String json,
    @Nullable String locationsJson,
    long createdAt,
    long updatedAt) {

  /**
   * The settings of this profile.
   *
   * @throws IllegalArgumentException if the stored JSON is not a settings snapshot
   */
  @NonNull
  public SettingsSnapshot snapshot() {
    SettingsSnapshot portable = SettingsSnapshot.fromJson(json).portable();
    return locationsJson == null
        ? portable
        : portable.withDeviceBoundFrom(SettingsSnapshot.fromJson(locationsJson));
  }
}
