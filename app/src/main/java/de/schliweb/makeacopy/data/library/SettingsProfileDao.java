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

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;
import androidx.room.Transaction;
import androidx.room.Update;
import java.util.List;
import java.util.Map;

/** Data Access Object for the {@code settings_profiles} table. */
@Dao
public interface SettingsProfileDao {
  @Insert(onConflict = OnConflictStrategy.ABORT)
  void insert(SettingsProfileEntity profile);

  @Update
  void update(SettingsProfileEntity profile);

  @Query("UPDATE settings_profiles SET json = :json, updatedAt = :updatedAt WHERE id = :id")
  void updateSnapshot(String id, String json, long updatedAt);

  @Transaction
  default void updateSnapshots(Map<String, String> snapshots, long updatedAt) {
    for (Map.Entry<String, String> snapshot : snapshots.entrySet()) {
      updateSnapshot(snapshot.getKey(), snapshot.getValue(), updatedAt);
    }
  }

  @Query("SELECT * FROM settings_profiles ORDER BY name COLLATE NOCASE ASC, createdAt ASC")
  List<SettingsProfileEntity> getAll();

  @Query("SELECT * FROM settings_profiles WHERE id = :id LIMIT 1")
  SettingsProfileEntity getById(String id);

  @Query(
      "DELETE FROM settings_profiles WHERE id = :id AND (SELECT COUNT(*) FROM settings_profiles) >"
          + " 1")
  int deleteById(String id);
}
