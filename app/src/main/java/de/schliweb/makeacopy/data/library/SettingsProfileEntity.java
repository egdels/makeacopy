/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.data.library;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;
import lombok.AllArgsConstructor;

/**
 * A named settings profile: the values of every profile-scoped setting, saved as the JSON of a
 * {@link de.schliweb.makeacopy.settings.SettingsSnapshot}. Which profile is active is a device
 * preference, not a column, so that a restored database never switches the settings of a device.
 */
@AllArgsConstructor
@Entity(tableName = "settings_profiles")
public class SettingsProfileEntity {
  @PrimaryKey @NonNull public String id; // UUID

  @NonNull public String name;

  /** The settings, as {@code SettingsSnapshot.toJson}. */
  @NonNull public String json;

  public long createdAt;

  public long updatedAt;
}
