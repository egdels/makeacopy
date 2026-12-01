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
import javax.inject.Inject;

/** {@link SettingsProfileRepository} on the Room database. */
public class DefaultSettingsProfileRepository implements SettingsProfileRepository {

  private final SettingsProfileDao dao;

  @Inject
  public DefaultSettingsProfileRepository(SettingsProfileDao dao) {
    this.dao = dao;
  }

  @Override
  public List<SettingsProfileEntity> getAll() {
    return dao.getAll();
  }

  @Override
  public SettingsProfileEntity getById(String id) {
    return dao.getById(id);
  }

  @Override
  public void insert(SettingsProfileEntity profile) {
    dao.insert(profile);
  }

  @Override
  public void update(SettingsProfileEntity profile) {
    dao.update(profile);
  }

  @Override
  public void updateSnapshots(Map<String, String> snapshots, long updatedAt) {
    dao.updateSnapshots(snapshots, updatedAt);
  }

  @Override
  public int deleteById(String id) {
    return dao.deleteById(id);
  }
}
