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

import java.util.List;
import java.util.Map;

/**
 * The saved settings profiles. Calls block on the database, so they belong off the main thread;
 * failures propagate to the caller.
 */
public interface SettingsProfileRepository {

  /** All profiles, ordered by name. */
  List<SettingsProfileEntity> getAll();

  /** The profile with this id, or {@code null}. */
  SettingsProfileEntity getById(String id);

  void insert(SettingsProfileEntity profile);

  void update(SettingsProfileEntity profile);

  /** Updates all supplied snapshots as one transaction. Missing profiles are ignored. */
  void updateSnapshots(Map<String, String> snapshots, long updatedAt);

  /** Deletes one profile only when another remains. */
  int deleteById(String id);
}
