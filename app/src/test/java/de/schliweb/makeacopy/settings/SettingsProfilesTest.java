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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import de.schliweb.makeacopy.data.library.SettingsProfileEntity;
import de.schliweb.makeacopy.data.library.SettingsProfileRepository;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class SettingsProfilesTest {

  private static final class FakeRepository implements SettingsProfileRepository {
    final List<SettingsProfileEntity> rows = new ArrayList<>();

    @Override
    public List<SettingsProfileEntity> getAll() {
      List<SettingsProfileEntity> sorted = new ArrayList<>(rows);
      sorted.sort(Comparator.comparing(p -> p.name.toLowerCase(Locale.ROOT)));
      return sorted;
    }

    @Override
    public SettingsProfileEntity getById(String id) {
      for (SettingsProfileEntity p : rows) if (p.id.equals(id)) return p;
      return null;
    }

    @Override
    public void insert(SettingsProfileEntity profile) {
      rows.add(profile);
    }

    @Override
    public void update(SettingsProfileEntity profile) {
      // Rows are the same objects
    }

    @Override
    public void updateSnapshots(Map<String, String> snapshots, long updatedAt) {
      snapshots.forEach(
          (id, json) -> {
            SettingsProfileEntity row = getById(id);
            if (row != null) {
              row.json = json;
              row.updatedAt = updatedAt;
            }
          });
    }

    @Override
    public int deleteById(String id) {
      return rows.size() > 1 && rows.removeIf(p -> p.id.equals(id)) ? 1 : 0;
    }
  }

  private final FakeRepository repository = new FakeRepository();
  private final AtomicLong now = new AtomicLong(1000);
  private final SettingsProfiles profiles = new SettingsProfiles(repository, now::incrementAndGet);

  private static SettingsSnapshot snapshotWith(boolean skipOcr) {
    return SettingsSnapshot.fromJson(
        "{\"version\":1,\"settings\":{\"export_options/skip_ocr\":" + skipOcr + "}}");
  }

  @Test
  public void createStoresTheSnapshotUnderATrimmedName() {
    SettingsProfileEntity created = profiles.create("  Receipts ", snapshotWith(true), "4.7.0");

    assertEquals("Receipts", created.name);
    assertEquals(created.createdAt, created.updatedAt);
    assertEquals(snapshotWith(true), SettingsProfiles.snapshotOf(created));
    assertEquals(1, profiles.list().size());
  }

  @Test
  public void createRejectsABlankName() {
    assertThrows(
        IllegalArgumentException.class, () -> profiles.create("   ", snapshotWith(true), null));
    assertEquals(0, profiles.list().size());
  }

  @Test
  public void listIsOrderedByName() {
    profiles.create("book", snapshotWith(false), null);
    profiles.create("Archive", snapshotWith(false), null);

    assertEquals("Archive", profiles.list().get(0).name);
  }

  @Test
  public void renameChangesNameAndTimestamp() {
    SettingsProfileEntity p = profiles.create("Old", snapshotWith(false), null);
    long created = p.updatedAt;

    profiles.rename(p.id, " New ");

    assertEquals("New", repository.getById(p.id).name);
    assertEquals(true, repository.getById(p.id).updatedAt > created);
    assertThrows(IllegalArgumentException.class, () -> profiles.rename(p.id, ""));
  }

  @Test
  public void updateReplacesTheSettings() {
    SettingsProfileEntity p = profiles.create("P", snapshotWith(false), null);

    profiles.update(p.id, snapshotWith(true), "4.8.0");

    assertEquals(snapshotWith(true), SettingsProfiles.snapshotOf(repository.getById(p.id)));
    assertEquals("4.8.0", SettingsProfiles.snapshotOf(repository.getById(p.id)).app());
  }

  @Test
  public void updatingADeletedProfileDoesNothing() {
    SettingsProfileEntity p = profiles.create("P", snapshotWith(false), null);
    profiles.create("Other profile", snapshotWith(false), null);
    profiles.delete(p.id, file -> new MapSharedPreferences());

    profiles.update(p.id, snapshotWith(true), null);
    profiles.rename(p.id, "Other");

    assertEquals(List.of("Other profile"), profiles.list().stream().map(row -> row.name).toList());
  }

  @Test
  public void damagedFirstReplacementLeavesTheActiveProfileUndeleted() {
    // catches: deleting the active row before validating the replacement.
    MapSharedPreferences live = new MapSharedPreferences();
    SettingsProfileEntity active = profiles.create("Books", snapshotWith(true), null);
    SettingsProfileEntity damaged = profiles.create("Archive", snapshotWith(false), null);
    damaged.json = "not-json";
    SettingsProfiles.setActiveId(live, active.id);

    assertThrows(IllegalArgumentException.class, () -> profiles.delete(active.id, file -> live));

    assertEquals(active.id, SettingsProfiles.activeId(live));
    assertNotNull(repository.getById(active.id));
  }

  @Test
  public void activeIdIsADevicePreference() {
    MapSharedPreferences prefs = new MapSharedPreferences();
    assertNull(SettingsProfiles.activeId(prefs));

    SettingsProfiles.setActiveId(prefs, "p1");

    assertEquals("p1", SettingsProfiles.activeId(prefs));
    assertNotNull(
        SettingsCatalog.find(SettingsCatalog.PREFS_MAIN, SettingsCatalog.PREF_ACTIVE_PROFILE_ID));
    assertEquals(
        SettingsCatalog.Scope.DEVICE,
        SettingsCatalog.find(SettingsCatalog.PREFS_MAIN, SettingsCatalog.PREF_ACTIVE_PROFILE_ID)
            .scope());
  }
}
