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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class SettingsProfilesTest {

  private static final String BOOKS_FOLDER = "content://tree/books";
  private static final String RECEIPTS_FOLDER = "content://tree/receipts";

  private final TestDisk disk = new TestDisk();
  private final AtomicLong now = new AtomicLong(1000);
  private SettingsProfiles profiles = new SettingsProfiles(disk::open, now::incrementAndGet);

  /** Two settings of the main file, one of the crop file and the folder: every file a switch writes. */
  private static SettingsSnapshot settings(boolean skipOcr, String aspect, String folder) {
    TestDisk scratch = new TestDisk();
    scratch.open(SettingsCatalog.PREFS_MAIN).edit().putBoolean("skip_ocr", skipOcr).apply();
    scratch.open(SettingsCatalog.PREFS_CROP).edit().putString("aspect", aspect).apply();
    if (folder != null) {
      scratch.open(SettingsCatalog.PREFS_LOCATIONS).edit().putString("inbox_uri", folder).apply();
    }
    return SettingsSnapshot.capture(scratch::open);
  }

  private static final SettingsSnapshot BOOKS = settings(false, "A4", BOOKS_FOLDER);
  private static final SettingsSnapshot RECEIPTS = settings(true, "FREE", RECEIPTS_FOLDER);

  private static final SettingsSnapshot TRIPS = settings(true, "A5", "content://tree/trips");

  private void create(String id, String name, SettingsSnapshot snapshot) {
    profiles.confirm(
        new SettingsProfiles.Edits(null, Map.of(id, snapshot), Map.of(id, name)), Map.of(), "4.12");
  }

  private SharedPreferences main() {
    return disk.open(SettingsCatalog.PREFS_MAIN);
  }

  private String aspect() {
    return disk.open(SettingsCatalog.PREFS_CROP).getString("aspect", null);
  }

  private String activeId() {
    return SettingsProfiles.activeId(main());
  }

  private SettingsSnapshot live() {
    return SettingsSnapshot.capture(disk::open);
  }

  private List<String> names() {
    return profiles.list().stream().map(SettingsProfile::name).toList();
  }

  /** "Books" is active and live, "Receipts" is stored; everything is on disk. */
  private void booksActive() {
    create("b", "Books", BOOKS);
    create("r", "Receipts", RECEIPTS);
    BOOKS.apply(disk::open);
    main().edit().putString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, "b").apply();
    disk.flush();
  }

  /** A new process, as far as {@code MakeACopyApplication} takes the profiles. */
  private boolean startAgain() {
    disk.restart();
    profiles = new SettingsProfiles(disk::open, now::incrementAndGet);
    return profiles.finishActivation();
  }

  private SettingsProfiles.Edits switchToReceipts(SettingsSnapshot left) {
    Map<String, SettingsSnapshot> settings = new LinkedHashMap<>();
    settings.put("b", left);
    settings.put("r", RECEIPTS);
    return new SettingsProfiles.Edits("r", settings, Map.of());
  }

  @Test
  public void aNewProfileIsStoredUnderATrimmedName() {
    // why: the stored row is what every later switch and restore reads.
    create("r", "  Receipts ", RECEIPTS);

    SettingsProfile stored = profiles.get("r");
    assertEquals("Receipts", stored.name());
    assertEquals(1001, stored.createdAt());
    assertEquals(1001, stored.updatedAt());
    assertEquals(RECEIPTS, stored.snapshot());
    assertEquals("4.12", stored.snapshot().app());
    assertNull("storing a profile must not activate it", activeId());
  }

  @Test
  public void aBlankNameIsRejected() {
    // why: a profile without a name cannot be told apart in the menu.
    assertThrows(IllegalArgumentException.class, () -> create("x", "  ", BOOKS));
    assertEquals(List.of(), names());

    create("b", "Books", BOOKS);
    assertThrows(IllegalArgumentException.class, () -> profiles.rename("b", ""));
    assertEquals(List.of("Books"), names());
  }

  @Test
  public void listIsOrderedByName() {
    // why: the menu lists the profiles in this order, and the first one replaces a deleted one.
    // catches: storage order, id order, or an order that puts capitals first.
    create("1", "book", BOOKS);
    create("2", "Cards", BOOKS);
    create("3", "Archive", BOOKS);

    assertEquals(List.of("Archive", "book", "Cards"), names());
  }

  @Test
  public void renameChangesOnlyNameAndTimestamp() {
    // why: a rename must not touch the settings, or bring back a deleted profile.
    create("r", "Receipts", RECEIPTS);

    profiles.rename("r", " Bills ");
    profiles.rename("gone", "Other");

    SettingsProfile stored = profiles.get("r");
    assertEquals("Bills", stored.name());
    assertEquals(1001, stored.createdAt());
    assertEquals(1002, stored.updatedAt());
    assertEquals(RECEIPTS, stored.snapshot());
    assertEquals(List.of("Bills"), names());
  }

  @Test
  public void editsOfAProfileThatWasDeletedAreDropped() {
    // why: a staged edit must not bring back a deleted profile without a name.
    booksActive();
    profiles.delete("r");

    profiles.confirm(
        new SettingsProfiles.Edits(null, Map.of("r", RECEIPTS), Map.of()), Map.of(), null);

    assertEquals(List.of("Books"), names());
  }

  @Test
  public void theFolderIsStoredApartFromTheBackedUpSettings() {
    // why: a folder permission and its name must not leave the device with a backup, while the
    // rest of the profile must. The second file is the one the backup rules exclude.
    create("r", "Receipts", RECEIPTS);

    String backedUp = disk.open(SettingsCatalog.PREFS_PROFILES).getAll().toString();
    assertFalse(backedUp, backedUp.contains("content:"));
    assertTrue(backedUp, backedUp.contains("export_options/skip_ocr"));
    String excluded = disk.open(SettingsCatalog.PREFS_PROFILE_LOCATIONS).getAll().toString();
    assertTrue(excluded, excluded.contains(RECEIPTS_FOLDER));
    assertFalse(excluded, excluded.contains("skip_ocr"));
  }

  @Test
  public void aRestoredBackupKeepsEveryProfileAndTheActiveOne() {
    // why: with the profiles in the excluded database, a restore silently lost all but "Default".
    booksActive();
    disk.lose(SettingsCatalog.PREFS_LOCATIONS, SettingsCatalog.PREFS_PROFILE_LOCATIONS);
    profiles = new SettingsProfiles(disk::open, now::incrementAndGet);

    assertFalse(profiles.ensureActive("Default", null));

    assertEquals("b", activeId());
    assertEquals(List.of("Books", "Receipts"), names());
    assertEquals(RECEIPTS.portable(), profiles.get("r").snapshot());
  }

  @Test
  public void confirmSwitchesAndKeepsTheSettingsOfBoth() {
    // why: the settings of the profile being left live only in the live files until now.
    booksActive();
    SettingsSnapshot edited = settings(false, "A5", BOOKS_FOLDER);

    profiles.confirm(switchToReceipts(edited), RECEIPTS.settings(), "4.12");

    assertEquals("r", activeId());
    assertEquals(RECEIPTS, live());
    assertEquals(edited, profiles.get("b").snapshot());
    assertEquals(RECEIPTS, profiles.get("r").snapshot());
  }

  @Test
  public void switchingLeavesRetentionAndOneTimeAnswersAlone() {
    // why: a profile that brings back "delete after 7 days" makes the cleanup delete older scans of
    //      the whole library, and "Don't ask again" must hold after a switch.
    // catches: either being captured into a profile, or applied from one stored before the change.
    booksActive();
    SharedPreferences retention = disk.open(SettingsCatalog.PREFS_CLEANUP);
    retention.edit().putString("completed_scans_cleanup_policy", "MAX_AGE").apply();
    retention.edit().putInt("completed_scans_max_age_days", 7).apply();
    main().edit().putBoolean("low_light_prompt_enabled", false).apply();
    SettingsSnapshot left = live();
    SettingsSnapshot old =
        SettingsSnapshot.fromJson(
            """
            {"settings":{"export_options/skip_ocr":true,
              "export_options/low_light_prompt_enabled":true,
              "cache_cleanup_prefs/completed_scans_cleanup_policy":"MAX_COUNT",
              "cache_cleanup_prefs/completed_scans_max_age_days":30}}
            """);

    Map<String, SettingsSnapshot> settings = Map.of("b", left, "r", old);
    profiles.confirm(
        new SettingsProfiles.Edits("r", settings, Map.of()), old.settings(), null);

    assertTrue("the switch itself happened", main().getBoolean("skip_ocr", false));
    assertEquals("MAX_AGE", retention.getString("completed_scans_cleanup_policy", null));
    assertEquals(7, retention.getInt("completed_scans_max_age_days", 0));
    assertFalse(main().getBoolean("low_light_prompt_enabled", true));
    String stored = disk.open(SettingsCatalog.PREFS_PROFILES).getAll().toString();
    assertFalse(stored, stored.contains("completed_scans") || stored.contains("low_light"));
  }

  @Test
  public void aNameIsTakenWhateverItsCase() {
    // why: two entries that look the same, next to a delete that cannot be undone.
    create("b", "Books", BOOKS);
    create("r", "Receipts", RECEIPTS);

    assertThrows(IllegalArgumentException.class, () -> create("x", " receipts", BOOKS));
    assertThrows(IllegalArgumentException.class, () -> profiles.rename("b", "RECEIPTS"));
    assertEquals(List.of("Books", "Receipts"), names());

    // Its own name does not count
    profiles.rename("r", "receipts");
    assertEquals(List.of("Books", "receipts"), names());
  }

  @Test
  public void beingKilledDuringConfirmNeverMixesTwoProfiles() {
    // why: a mix of two profiles in the live settings is saved into the one being left on the next
    //      switch. Every write, before and after it reaches the disk, is a point to be killed at.
    // catches: writing the active id before its settings, apply() where the order matters, a
    //      missing note of the pending change.
    SettingsSnapshot edited = settings(false, "A5", BOOKS_FOLDER);
    Map<String, Integer> outcomes = new TreeMap<>();
    int kill = 0;
    for (boolean finished = false; !finished; kill++) {
      disk.clear();
      profiles = new SettingsProfiles(disk::open, now::incrementAndGet);
      booksActive();
      edited.apply(disk::open);
      disk.flush();
      disk.killAtWrite(kill);
      try {
        profiles.confirm(switchToReceipts(edited), RECEIPTS.settings(), null);
        finished = true;
      } catch (TestDisk.Killed expected) {
        // The process is gone; only what reached the disk is left
      }
      startAgain();

      String at = "killed at write " + kill;
      assertEquals(at, "b".equals(activeId()) ? edited : RECEIPTS, live());
      assertEquals(at, List.of("Books", "Receipts"), names());
      assertEquals(at, RECEIPTS, profiles.get("r").snapshot());
      if ("r".equals(activeId())) assertEquals(at, edited, profiles.get("b").snapshot());
      outcomes.merge(activeId(), 1, Integer::sum);
    }
    // Both outcomes were reached, so the kill points really span the change
    assertEquals(outcomes.toString(), 2, outcomes.size());
    assertTrue("only " + kill + " kill points", kill > 8);
  }

  @Test
  public void beingKilledDuringDeleteNeverMixesTwoProfiles() {
    // why: the replacement must be applied and active before the row goes; otherwise the deleted
    //      profile's settings are saved into the replacement on the next switch.
    // catches: removing the row first, or marking the replacement active without applying it.
    Map<String, Integer> outcomes = new TreeMap<>();
    for (int kill = 0; !outcomes.containsKey("finished"); kill++) {
      disk.clear();
      profiles = new SettingsProfiles(disk::open, now::incrementAndGet);
      booksActive();
      disk.killAtWrite(kill);
      boolean finished = false;
      try {
        assertTrue(profiles.delete("b"));
        finished = true;
      } catch (TestDisk.Killed expected) {
        // The process is gone; only what reached the disk is left
      }
      startAgain();

      String at = "killed at write " + kill;
      assertNotNull(at, profiles.get(activeId()));
      assertEquals(at, "b".equals(activeId()) ? BOOKS : RECEIPTS, live());
      assertEquals(at, RECEIPTS, profiles.get("r").snapshot());
      if (profiles.get("b") != null) assertEquals(at, BOOKS, profiles.get("b").snapshot());
      if (finished) assertNull(at, profiles.get("b"));
      outcomes.merge(finished ? "finished" : activeId() + names(), 1, Integer::sum);
    }
    assertEquals(
        outcomes.toString(),
        List.of("b[Books, Receipts]", "finished", "r[Books, Receipts]", "r[Receipts]"),
        List.copyOf(outcomes.keySet()));
  }

  @Test
  public void beingKilledDuringSaveAsNeverMixesTwoProfiles() {
    // why: the profile that becomes active is stored by the same change, so its row and the note
    //      have to reach the disk together.
    // catches: storing the new row before the note, so that its settings are never applied.
    Map<String, Integer> outcomes = new TreeMap<>();
    for (int kill = 0; !outcomes.containsKey("finished"); kill++) {
      disk.clear();
      profiles = new SettingsProfiles(disk::open, now::incrementAndGet);
      booksActive();
      disk.killAtWrite(kill);
      boolean finished = false;
      try {
        profiles.confirm(
            new SettingsProfiles.Edits(
                "t", Map.of("b", BOOKS, "t", TRIPS), Map.of("t", "Trips")),
            TRIPS.settings(),
            null);
        finished = true;
      } catch (TestDisk.Killed expected) {
        // The process is gone; only what reached the disk is left
      }
      startAgain();

      String at = "killed at write " + kill;
      assertEquals(at, "b".equals(activeId()) ? BOOKS : TRIPS, live());
      assertEquals(at, BOOKS, profiles.get("b").snapshot());
      outcomes.merge(finished ? "finished" : activeId() + names(), 1, Integer::sum);
    }
    assertEquals(
        outcomes.toString(),
        List.of("b[Books, Receipts]", "finished", "t[Books, Receipts, Trips]"),
        List.copyOf(outcomes.keySet()));
  }

  @Test
  public void aStartThatCannotWriteLeavesTheChangeToTheOptions() {
    // why: the disk may be full at the start; the options sheet is then the second chance.
    // catches: removing the note although its change was not finished, or an ensureActive() that
    //      relies on the start.
    booksActive();
    disk.killAtWrite(8); // before the last file, with the crop format and the folder on disk
    assertThrows(
        TestDisk.Killed.class,
        () -> profiles.confirm(switchToReceipts(BOOKS), RECEIPTS.settings(), null));
    disk.restart();
    profiles = new SettingsProfiles(disk::open, now::incrementAndGet);
    assertEquals("the kill came at another write", "FREE", aspect());
    assertEquals("the kill came at another write", "b", activeId());

    disk.failCommit(0);
    assertThrows(IllegalStateException.class, profiles::finishActivation);
    assertEquals("b", activeId());

    assertTrue(profiles.ensureActive("Default", null));
    assertEquals("r", activeId());
    assertEquals(RECEIPTS, live());
    assertEquals(BOOKS, profiles.get("b").snapshot());
  }

  @Test
  public void aStartWithNothingToFinishOnlyLooksForTheNote() {
    // why: this runs on the main thread at every start, for people who never made a profile too.
    // catches: opening every settings file, or making the first profile, while the app starts.
    main().edit().putBoolean("skip_ocr", true).apply();
    disk.flush();
    disk.restart();
    List<String> opened = new ArrayList<>();
    profiles =
        new SettingsProfiles(
            file -> {
              opened.add(file);
              return disk.open(file);
            });

    assertFalse(profiles.finishActivation());
    assertEquals(List.of(SettingsCatalog.PREFS_PROFILES), opened);
    assertEquals(Map.of(), disk.memory());
    assertEquals(List.of(), names());

    // Once there is a note, the same start does open the settings
    booksActive();
    disk.open(SettingsCatalog.PREFS_PROFILES).edit().putString("activating", "r").apply();
    opened.clear();
    assertTrue(profiles.finishActivation());
    assertTrue(opened.toString(), opened.contains(SettingsCatalog.PREFS_CROP));
    assertEquals(RECEIPTS, live());
  }

  @Test
  public void aFailedWriteChangesNothing() {
    // why: commit() keeps the new values in memory when the disk write fails, so a rejected Confirm
    //      or Delete would otherwise be half done for the rest of the session.
    // catches: ignoring commit()'s result, or undoing only the write that failed.
    int[] failures = {0, 0};
    List<Runnable> operations =
        List.of(
            () -> profiles.confirm(switchToReceipts(BOOKS), RECEIPTS.settings(), null),
            () -> profiles.delete("b"));
    for (int operation = 0; operation < operations.size(); operation++) {
      Runnable run = operations.get(operation);
      for (int write = 0; ; write++) {
        disk.clear();
        profiles = new SettingsProfiles(disk::open, now::incrementAndGet);
        booksActive();
        Map<String, Map<String, ?>> before = disk.memory();
        disk.failCommit(write);
        boolean failed = false;
        try {
          run.run();
        } catch (IllegalStateException expected) {
          failed = true;
        }
        if (!failed) break;
        failures[operation]++;
        assertEquals("operation " + operation + ", write " + write, before, disk.memory());
      }
    }
    // Confirm commits both profile files and the three settings files; Delete commits the profiles
    // once more
    assertEquals(5, failures[0]);
    assertEquals(6, failures[1]);
  }

  @Test
  public void deletingAnotherProfileLeavesTheLiveSettings() {
    // why: only the active profile is tied to the live settings.
    booksActive();

    assertFalse(profiles.delete("r"));

    assertEquals("b", activeId());
    assertEquals(BOOKS, live());
    assertEquals(List.of("Books"), names());
    assertEquals(
        java.util.Set.of("b"), disk.open(SettingsCatalog.PREFS_PROFILE_LOCATIONS).getAll().keySet());
  }

  @Test
  public void theLastProfileCannotBeDeleted() {
    // why: one profile always has to be active.
    booksActive();
    profiles.delete("r");

    assertThrows(IllegalStateException.class, () -> profiles.delete("b"));

    assertEquals(List.of("Books"), names());
  }

  @Test
  public void damagedFirstReplacementLeavesTheActiveProfileUndeleted() {
    // why: the profile in use would be gone, with nothing readable to take its place.
    // catches: deleting the active row before validating the replacement.
    booksActive();
    disk.open(SettingsCatalog.PREFS_PROFILES).edit().putString("r.settings", "not-json").apply();

    assertThrows(IllegalArgumentException.class, () -> profiles.delete("b"));

    assertEquals("b", activeId());
    assertEquals(BOOKS, live());
    assertNotNull(profiles.get("b"));
  }

  @Test
  public void theFirstUseMakesDefaultFromTheLiveSettings() {
    // why: opening the options for the first time must not change a setting.
    BOOKS.apply(disk::open);

    assertFalse(profiles.ensureActive("Default", null));

    assertEquals(List.of("Default"), names());
    assertEquals(BOOKS, profiles.get(activeId()).snapshot());
    assertEquals(BOOKS, live());
  }

  @Test
  public void aMissingActiveIdNeverMarksAProfileWithOtherSettingsActive() {
    // why: "default" was marked active without applying it, so the next switch saved foreign
    //      settings into it.
    create("default", "Default", BOOKS);
    RECEIPTS.apply(disk::open);
    main().edit().putString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, "gone").apply();

    assertFalse(profiles.ensureActive("Default", null));

    assertEquals("the live settings stay", RECEIPTS, live());
    assertEquals(RECEIPTS, profiles.get(activeId()).snapshot());
    assertEquals("Default keeps its own", BOOKS, profiles.get("default").snapshot());
    assertEquals(List.of("Default", "Default (2)"), names());
  }

  @Test
  public void aMissingActiveIdFindsTheProfileThatIsLive() {
    // why: being killed between storing "Default" and its id must not make a second one.
    create("a", "Archive", RECEIPTS);
    create("b", "Books", BOOKS);
    BOOKS.apply(disk::open);

    assertFalse(profiles.ensureActive("Default", null));

    assertEquals("b", activeId());
    assertEquals(List.of("Archive", "Books"), names());
  }

  @Test
  public void activeIdIsADevicePreference() {
    // why: a profile that carries the active id would switch to another one.
    assertNull(SettingsProfiles.activeId(new MapSharedPreferences()));
    assertEquals(
        SettingsCatalog.Scope.DEVICE,
        SettingsCatalog.find(SettingsCatalog.PREFS_MAIN, SettingsCatalog.PREF_ACTIVE_PROFILE_ID)
            .scope());
  }
}
