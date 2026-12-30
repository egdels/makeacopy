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

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * The saved settings profiles and the operations on them. Waits for the disk, so call it off the
 * main thread; only {@link #finishActivation} is made for the start of the app.
 *
 * <p>Profiles live in {@link SettingsCatalog#PREFS_PROFILES}, which is backed up together with the
 * settings and the id of the active profile. Device-bound values (a folder permission) are kept
 * apart in {@link SettingsCatalog#PREFS_PROFILE_LOCATIONS}, which is not.
 *
 * <p>The settings of the active profile are the live ones; its stored copy is refreshed when it is
 * left. Making another profile active therefore touches several files. The order, in which every
 * step is on disk before the next one starts:
 *
 * <ol>
 *   <li>the device-bound values of the profiles being written;
 *   <li>those profiles, together with a note of which profile is becoming active;
 *   <li>the live settings outside {@link SettingsCatalog#PREFS_MAIN};
 *   <li>the live settings in {@code PREFS_MAIN}, together with the active id;
 *   <li>the note is removed.
 * </ol>
 *
 * <p>If the app is killed after step 2 or 3, {@link #finishActivation} finds the note when the app
 * is started again, before anything reads the settings, and finishes the change from the stored
 * profile. Without it, the live settings could be a mix of two profiles, to be used by the next
 * scan and saved by the next switch into the profile being left. If the disk refuses the writes at
 * the start, the note stays and {@link #ensureActive} tries again.
 */
public final class SettingsProfiles {

  private static final String DEFAULT_ID = "default";
  private static final Object LOCK = new Object();

  // A profile is stored as "<id>.name", "<id>.settings", "<id>.created" and "<id>.updated"
  private static final String NAME = ".name";
  private static final String SETTINGS = ".settings";
  private static final String CREATED = ".created";
  private static final String UPDATED = ".updated";

  /** The note of step 2: the profile that is becoming active. */
  private static final String ACTIVATING = "activating";

  private final Function<String, SharedPreferences> prefs;
  private final LongSupplier clock;

  public SettingsProfiles(@NonNull Function<String, SharedPreferences> prefs) {
    this(prefs, System::currentTimeMillis);
  }

  SettingsProfiles(
      @NonNull Function<String, SharedPreferences> prefs, @NonNull LongSupplier clock) {
    this.prefs = prefs;
    this.clock = clock;
  }

  /** The profiles seen through {@code context}, which is not kept. */
  @NonNull
  public static SettingsProfiles of(@NonNull Context context) {
    Map<String, SharedPreferences> files = new HashMap<>();
    for (SettingsCatalog.Setting s : SettingsCatalog.ALL) {
      files.computeIfAbsent(
          s.prefsFile(), f -> context.getSharedPreferences(f, Context.MODE_PRIVATE));
    }
    for (String file :
        List.of(SettingsCatalog.PREFS_PROFILES, SettingsCatalog.PREFS_PROFILE_LOCATIONS)) {
      files.put(file, context.getSharedPreferences(file, Context.MODE_PRIVATE));
    }
    return new SettingsProfiles(files::get);
  }

  /**
   * What a confirmed options dialog changes in the stored profiles.
   *
   * @param target the profile to make active; {@code null} keeps the active one. Its settings must
   *     be in {@code settings}.
   * @param settings the new settings by profile id
   * @param newNames the names of those ids that are new profiles
   */
  public record Edits(
      @Nullable String target,
      @NonNull Map<String, SettingsSnapshot> settings,
      @NonNull Map<String, String> newNames) {
    public Edits {
      if (target != null && !settings.containsKey(target)) {
        throw new IllegalArgumentException("the target needs its settings");
      }
    }

    public boolean isEmpty() {
      return target == null && settings.isEmpty();
    }
  }

  /** All profiles, ordered by name without regard to case. */
  @NonNull
  public List<SettingsProfile> list() {
    List<SettingsProfile> all = new ArrayList<>();
    for (String key : profiles().getAll().keySet()) {
      if (!key.endsWith(NAME)) continue;
      SettingsProfile profile = get(key.substring(0, key.length() - NAME.length()));
      if (profile != null) all.add(profile);
    }
    all.sort(
        Comparator.comparing(SettingsProfile::name, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(SettingsProfile::id));
    return all;
  }

  /** The stored profile, or {@code null} if there is none with this id. */
  @Nullable
  public SettingsProfile get(@NonNull String id) {
    String name = profiles().getString(id + NAME, null);
    if (name == null) return null;
    return new SettingsProfile(
        id,
        name,
        profiles().getString(id + SETTINGS, ""),
        locations().getString(id, null),
        profiles().getLong(id + CREATED, 0),
        profiles().getLong(id + UPDATED, 0));
  }

  /**
   * Finishes a change of profile that was cut short, if there is one. Called on the main thread
   * while the app starts, so without a pending change it only reads the note: it opens no other
   * file and writes nothing.
   *
   * @return whether the live settings changed
   * @throws IllegalStateException if the disk write fails; nothing is changed then
   */
  public boolean finishActivation() {
    synchronized (LOCK) {
      String target = profiles().getString(ACTIVATING, null);
      if (target == null) return false;
      SettingsProfile profile = get(target);
      SettingsSnapshot snapshot = profile != null ? readable(profile) : null;
      // The active id is written last: if it names the profile already, its settings are in place
      boolean apply = snapshot != null && !target.equals(activeId(main()));
      if (apply) commitLive(new PreferenceCommits(), snapshot.settings(), target);
      forgetActivation();
      return apply;
    }
  }

  /**
   * Finishes a change of profile that was cut short, and makes sure that a profile is active. If
   * none is, the one whose settings are the live ones becomes active, else a new profile is made
   * from them. The live settings only change in the first case.
   *
   * @return whether the live settings changed
   */
  public boolean ensureActive(@NonNull String defaultName, @Nullable String appVersion) {
    synchronized (LOCK) {
      boolean changed = finishActivation();
      String active = activeId(main());
      if (active != null && get(active) != null) return changed;

      SettingsSnapshot live = SettingsSnapshot.capture(prefs);
      List<SettingsProfile> all = list();
      PreferenceCommits commits = new PreferenceCommits();
      String id = null;
      for (SettingsProfile profile : all) {
        if (id == null && live.equals(readable(profile))) id = profile.id();
      }
      if (id == null) {
        id = get(DEFAULT_ID) == null ? DEFAULT_ID : UUID.randomUUID().toString();
        String name = ProfileNames.free(defaultName, namesOf(all));
        store(commits, new Edits(null, Map.of(id, live), Map.of(id, name)), appVersion);
      }
      commits.commit(main(), Map.of(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, id));
      return changed;
    }
  }

  /**
   * Saves what the options dialog changed: the profiles, the live settings and which profile is
   * active. Settings of a profile that has been deleted meanwhile are dropped.
   *
   * @param live the live settings to change; a {@code null} value unsets one
   * @throws IllegalArgumentException if a new name is blank or taken
   * @throws IllegalStateException if the target does not exist or the disk write fails; nothing is
   *     changed then
   */
  public void confirm(
      @NonNull Edits edits,
      @NonNull Map<SettingsCatalog.Setting, Object> live,
      @Nullable String appVersion) {
    synchronized (LOCK) {
      PreferenceCommits commits = new PreferenceCommits();
      store(commits, edits, appVersion);
      commitLive(commits, live, edits.target());
      if (edits.target() != null) forgetActivation();
    }
  }

  /**
   * Gives a profile a new name; does nothing if the profile has been deleted.
   *
   * @throws IllegalArgumentException if {@code name} is blank or another profile has it
   */
  public void rename(@NonNull String id, @NonNull String name) {
    synchronized (LOCK) {
      if (get(id) == null) return;
      List<SettingsProfile> others = new ArrayList<>(list());
      others.removeIf(profile -> profile.id().equals(id));
      String newName = ProfileNames.require(name, namesOf(others));
      new PreferenceCommits()
          .commit(profiles(), Map.of(id + NAME, newName, id + UPDATED, clock.getAsLong()));
    }
  }

  /**
   * Deletes a profile. If it is the active one, the first remaining profile becomes active before
   * the row goes, so being killed halfway leaves at worst one profile too many.
   *
   * @return whether the live settings changed
   * @throws IllegalStateException if it is the only profile, is unknown, or the disk write fails;
   *     nothing is changed then
   * @throws IllegalArgumentException if the settings of the replacement cannot be read
   */
  public boolean delete(@NonNull String id) {
    synchronized (LOCK) {
      List<SettingsProfile> others = new ArrayList<>(list());
      if (!others.removeIf(profile -> profile.id().equals(id)) || others.isEmpty()) {
        throw new IllegalStateException("Profile cannot be deleted");
      }
      boolean active = id.equals(activeId(main()));
      PreferenceCommits commits = new PreferenceCommits();
      if (active) {
        String target = others.get(0).id();
        SettingsSnapshot replacement = others.get(0).snapshot();
        Map<String, SettingsSnapshot> settings = new LinkedHashMap<>();
        settings.put(id, SettingsSnapshot.capture(prefs));
        settings.put(target, replacement);
        store(commits, new Edits(target, settings, Map.of()), replacement.app());
        commitLive(commits, replacement.settings(), target);
      }
      Map<String, Object> row = new HashMap<>();
      for (String part : List.of(NAME, SETTINGS, CREATED, UPDATED)) row.put(id + part, null);
      row.put(ACTIVATING, null);
      commits.commit(profiles(), row);
      locations().edit().remove(id).apply();
      return active;
    }
  }

  /** The id of the active profile, or {@code null}. */
  @Nullable
  public static String activeId(@NonNull SharedPreferences main) {
    return main.getString(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, null);
  }

  /** Steps 1 and 2. */
  private void store(PreferenceCommits commits, Edits edits, @Nullable String appVersion) {
    if (edits.isEmpty()) return;
    long now = clock.getAsLong();
    Map<String, Object> rows = new HashMap<>();
    Map<String, Object> locations = new HashMap<>();
    List<String> names = namesOf(list());
    edits
        .settings()
        .forEach(
            (id, snapshot) -> {
              boolean stored = get(id) != null;
              String newName = edits.newNames().get(id);
              if (!stored && newName == null) return;
              if (!stored) {
                String name = ProfileNames.require(newName, names);
                names.add(name);
                rows.put(id + NAME, name);
                rows.put(id + CREATED, now);
              }
              rows.put(id + SETTINGS, snapshot.portable().toJson(appVersion));
              rows.put(id + UPDATED, now);
              locations.put(id, snapshot.hasDeviceBound() ? deviceBoundJson(snapshot) : null);
            });
    if (edits.target() != null) {
      if (!rows.containsKey(edits.target() + SETTINGS)) {
        throw new IllegalStateException("The chosen profile does not exist");
      }
      rows.put(ACTIVATING, edits.target());
    }
    commits.commit(locations(), locations);
    commits.commit(profiles(), rows);
  }

  private static String deviceBoundJson(SettingsSnapshot snapshot) {
    return SettingsSnapshot.defaults().withDeviceBoundFrom(snapshot).toJson(null);
  }

  /** Steps 3 and 4. */
  private void commitLive(
      PreferenceCommits commits,
      Map<SettingsCatalog.Setting, Object> live,
      @Nullable String target) {
    Map<String, Map<String, Object>> files = SettingsSnapshot.byFile(live);
    Map<String, Object> main = files.remove(SettingsCatalog.PREFS_MAIN);
    if (main == null) main = new HashMap<>();
    if (target != null) main.put(SettingsCatalog.PREF_ACTIVE_PROFILE_ID, target);
    files.forEach((file, changes) -> commits.commit(prefs.apply(file), changes));
    commits.commit(main(), main);
  }

  /** Step 5. A note that outlives its change is harmless, so nothing waits for this write. */
  private void forgetActivation() {
    profiles().edit().remove(ACTIVATING).apply();
  }

  @Nullable
  private static SettingsSnapshot readable(SettingsProfile profile) {
    try {
      return profile.snapshot();
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static List<String> namesOf(List<SettingsProfile> profiles) {
    List<String> names = new ArrayList<>();
    for (SettingsProfile profile : profiles) names.add(profile.name());
    return names;
  }

  private SharedPreferences main() {
    return prefs.apply(SettingsCatalog.PREFS_MAIN);
  }

  private SharedPreferences profiles() {
    return prefs.apply(SettingsCatalog.PREFS_PROFILES);
  }

  private SharedPreferences locations() {
    return prefs.apply(SettingsCatalog.PREFS_PROFILE_LOCATIONS);
  }
}
