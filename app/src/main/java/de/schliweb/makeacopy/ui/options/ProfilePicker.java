/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.options;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Menu;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.settings.ProfileNames;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsProfile;
import de.schliweb.makeacopy.settings.SettingsProfiles;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import de.schliweb.makeacopy.utils.ui.UIUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

/**
 * The "Profile: name ▾" row at the top of the options dialog and the menu behind it.
 *
 * <p>Choosing a profile only loads its values into the dialog's controls; nothing is saved until
 * the dialog is confirmed, and Cancel leaves everything as it was. The same goes for the profile a
 * "Save as" or "Duplicate" makes: it is stored, and becomes the active one, on Confirm. Renaming
 * and deleting act on the stored profiles at once.
 *
 * <p>Edits to a profile left by choosing another one are staged and written together on Confirm.
 * "Save as" and "Duplicate" take the edits with them: the profile they start from stays as it was
 * when the dialog opened.
 *
 * <p>Outside the camera screen ({@code switchable == false}) the row only names the active profile,
 * because switching changes the Scan and Camera settings, which the later screens must not touch
 * for the current document.
 */
final class ProfilePicker {

  /** What the picker needs from the dialog it sits in. */
  interface Host {
    /** What the controls show right now, including edits not yet confirmed. */
    @NonNull
    SettingsSnapshot dialogState();

    /** Fills the controls with the values of a profile. */
    void showProfile(@NonNull SettingsSnapshot snapshot);

    /** Fills the controls with the saved settings again. */
    void showSaved();

    /** Whether the controls were changed since they were last filled. */
    boolean edited();

    /** Starts the retained delete operation of a stored profile. */
    void deleteProfile(SettingsProfile profile);

    /** Asks for a name; the answer comes back through {@link #onNamed}. */
    void askName(
        ProfileNameDialogFragment.Purpose purpose,
        @Nullable String profileId,
        String initial,
        List<String> taken);

    /** Asks whether to delete a profile; a yes comes back through {@link #onDelete}. */
    void offerDelete(ProfileDeleteDialogFragment.Offer offer);
  }

  private static final int GROUP_PROFILES = 1;
  private static final int GROUP_ACTIONS = 2;
  private static final int ACTION_SAVE_AS = -1;
  private static final int ACTION_RENAME = -2;
  private static final int ACTION_DUPLICATE = -3;
  private static final int ACTION_DELETE = -4;

  private static final String TAG = "ProfilePicker";

  private final Context ctx;
  private final View row;
  private final TextView value;
  private final boolean switchable;
  private final SettingsProfiles profiles;
  private final ExecutorService io;
  private final String appVersion;
  private final Host host;
  private final Handler main = new Handler(Looper.getMainLooper());

  /**
   * Selection and staged profile edits, shared by recreated instances of the sheet. They are part
   * of its saved state too: the system restores what the controls showed after the process died,
   * and that belongs to this selection.
   */
  static final class Draft {
    private List<SettingsProfile> stored = List.of();

    /** The profile the controls show, unless they show the saved settings. */
    @Nullable private String pendingId;

    /** The settings to save on Confirm, by profile id. */
    private final Map<String, SettingsSnapshot> kept = new LinkedHashMap<>();

    /** The names of the profiles made in this dialog, by id. Their settings are kept as well. */
    private final Map<String, String> created = new LinkedHashMap<>();

    /** The live settings when the dialog was opened. */
    @Nullable private SettingsSnapshot opened;

    /** The profile that was active when a restored draft was saved, if one was. */
    @Nullable private String activeWhenSaved;

    private static final String PENDING = "pending";
    private static final String KEPT = "kept";
    private static final String CREATED = "created";
    private static final String OPENED = "opened";
    private static final String ACTIVE = "active";

    /** Everything but the stored profiles, which are read again. */
    Bundle save(@Nullable String activeId) {
      Bundle keptJson = new Bundle();
      kept.forEach((id, snapshot) -> keptJson.putString(id, snapshot.toJson(null)));
      Bundle names = new Bundle();
      created.forEach(names::putString);
      Bundle state = new Bundle();
      state.putString(PENDING, pendingId);
      state.putBundle(KEPT, keptJson);
      state.putBundle(CREATED, names);
      if (opened != null) state.putString(OPENED, opened.toJson(null));
      state.putString(ACTIVE, activeId);
      return state;
    }

    /** The draft that {@link #save} wrote, or an empty one for {@code null}. */
    static Draft restore(@Nullable Bundle state) {
      Draft draft = new Draft();
      if (state == null) return draft;
      draft.pendingId = state.getString(PENDING);
      draft.activeWhenSaved = state.getString(ACTIVE);
      Bundle keptJson = state.getBundle(KEPT);
      for (String id : keptJson.keySet()) {
        draft.kept.put(id, SettingsSnapshot.fromJson(keptJson.getString(id)));
      }
      Bundle names = state.getBundle(CREATED);
      for (String id : names.keySet()) draft.created.put(id, names.getString(id));
      String opened = state.getString(OPENED);
      if (opened != null) draft.opened = SettingsSnapshot.fromJson(opened);
      return draft;
    }
  }

  /** A line of the menu: a stored profile or one made in this dialog. */
  private record Entry(String id, String name) {}

  private final Draft draft;
  private boolean destroyed;

  ProfilePicker(
      @NonNull Context ctx,
      @NonNull View row,
      @NonNull TextView value,
      boolean switchable,
      @NonNull SettingsProfiles profiles,
      @NonNull ExecutorService io,
      @NonNull String appVersion,
      @NonNull Host host) {
    this(ctx, row, value, switchable, profiles, io, appVersion, host, new Draft());
  }

  ProfilePicker(
      @NonNull Context ctx,
      @NonNull View row,
      @NonNull TextView value,
      boolean switchable,
      @NonNull SettingsProfiles profiles,
      @NonNull ExecutorService io,
      @NonNull String appVersion,
      @NonNull Host host,
      @NonNull Draft draft) {
    this.ctx = ctx;
    this.row = row;
    this.value = value;
    this.switchable = switchable;
    this.profiles = profiles;
    this.io = io;
    this.appVersion = appVersion;
    this.host = host;
    this.draft = draft;
    if (draft.opened == null) draft.opened = SettingsSnapshot.capture(this::prefs);
    row.setClickable(switchable);
    row.setFocusable(switchable);
    // A screen reader reads the row as one item ("Profile, Books"), even where it cannot be tapped.
    // The flag reaches the screen reader through a compat delegate only (the framework leaves it
    // out of the node of a view that is not focusable), so the read-only row gets one as well.
    row.setScreenReaderFocusable(true);
    if (!switchable) {
      row.setBackground(null);
      ViewCompat.setAccessibilityDelegate(row, new AccessibilityDelegateCompat());
    } else {
      row.setOnClickListener(v -> showMenu());
      // "Double-tap to change profile" rather than "to activate"
      ViewCompat.replaceAccessibilityAction(
          row,
          AccessibilityActionCompat.ACTION_CLICK,
          ctx.getString(R.string.settings_profile_change),
          (v, args) -> {
            showMenu();
            return true;
          });
    }
    refresh();
    // A Confirm or Delete may have been finished after the draft was saved. Posted, as the system
    // has yet to fill the controls with what they showed.
    if (draft.activeWhenSaved != null && !draft.activeWhenSaved.equals(activeId())) {
      main.post(this::onLiveSettingsChanged);
    }
    reload();
  }

  void destroy() {
    destroyed = true;
  }

  /** The profiles to save on Confirm, and the one to make active if it is another one. */
  SettingsProfiles.Edits changesToConfirm() {
    String left = activeId();
    String target = Objects.equals(draft.pendingId, left) ? null : draft.pendingId;
    Map<String, SettingsSnapshot> writes = new LinkedHashMap<>(draft.kept);
    writes.remove(draft.pendingId);
    if (target != null) {
      if (left != null) writes.putIfAbsent(left, SettingsSnapshot.capture(this::prefs));
      writes.put(target, host.dialogState());
    }
    return new SettingsProfiles.Edits(target, writes, Map.copyOf(draft.created));
  }

  private SharedPreferences prefs(String file) {
    return ctx.getSharedPreferences(file, Context.MODE_PRIVATE);
  }

  // ---- the row ----

  private void reload() {
    load(
        () -> {
          boolean changed =
              profiles.ensureActive(ctx.getString(R.string.settings_profile_default), appVersion);
          if (changed) main.post(this::onLiveSettingsChanged);
        },
        R.string.settings_profile_error_load,
        null);
  }

  /**
   * Runs {@code change} and then shows the stored profiles, whether it failed or not. Both are one
   * task: the dialog may be closed meanwhile, and its executor then takes no further one.
   */
  private void load(Runnable change, int errorMessage, @Nullable String name) {
    if (destroyed) return;
    io.execute(
        () -> {
          try {
            change.run();
          } catch (RuntimeException e) {
            main.post(() -> fail(errorMessage, name, e));
          }
          List<SettingsProfile> all = profiles.list();
          main.post(() -> onLoaded(all));
        });
  }

  private void onLiveSettingsChanged() {
    if (destroyed) return;
    draft.activeWhenSaved = null;
    draft.opened = SettingsSnapshot.capture(this::prefs);
    if (draft.pendingId == null) host.showSaved();
  }

  private void onLoaded(List<SettingsProfile> all) {
    if (destroyed) return;
    draft.stored = all;
    // The process may have died after Confirm stored them, and the draft was restored
    for (SettingsProfile profile : all) draft.created.remove(profile.id());
    refresh();
    // From now on a screen reader reads out the name when it changes; set only after the first
    // fill, which would otherwise be announced as the dialog opens
    value.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
  }

  /** The profile whose values the controls were loaded from, if any. */
  @Nullable
  private Entry shown() {
    return find(draft.pendingId != null ? draft.pendingId : activeId());
  }

  @Nullable
  private Entry find(@Nullable String id) {
    for (Entry entry : entries()) if (entry.id().equals(id)) return entry;
    return null;
  }

  @Nullable
  private SettingsProfile findStored(String id) {
    for (SettingsProfile profile : draft.stored) if (profile.id().equals(id)) return profile;
    return null;
  }

  /** Everything the menu offers, in its order. */
  private List<Entry> entries() {
    List<Entry> entries = new ArrayList<>();
    for (SettingsProfile p : draft.stored) entries.add(new Entry(p.id(), p.name()));
    draft.created.forEach((id, name) -> entries.add(new Entry(id, name)));
    entries.sort(Comparator.comparing(Entry::name, String.CASE_INSENSITIVE_ORDER));
    return entries;
  }

  private void refresh() {
    Entry shown = shown();
    // Elsewhere than the camera screen the row exists only to say which profile is active
    row.setVisibility(shown != null ? View.VISIBLE : View.GONE);
    value.setText(shown != null ? shown.name() : ctx.getString(R.string.settings_profile_default));
    value.setCompoundDrawablesRelativeWithIntrinsicBounds(
        0, 0, switchable ? R.drawable.ic_arrow_drop_down : 0, 0);
    // A chosen profile only takes effect on Confirm; the screen reader says so
    ViewCompat.setStateDescription(
        row, draft.pendingId != null ? ctx.getString(R.string.settings_profile_not_applied) : null);
  }

  // ---- the menu ----

  private void showMenu() {
    if (!row.isEnabled()) return;
    PopupMenu popup = new PopupMenu(ctx, row);
    Menu menu = popup.getMenu();
    Entry shown = shown();
    List<Entry> entries = entries();
    for (int i = 0; i < entries.size(); i++) {
      Entry entry = entries.get(i);
      menu.add(GROUP_PROFILES, i, i, entry.name()).setChecked(entry.equals(shown));
    }
    menu.setGroupCheckable(GROUP_PROFILES, true, true);
    int order = entries.size();
    menu.add(GROUP_ACTIONS, ACTION_SAVE_AS, order++, R.string.settings_profile_save_as);
    if (shown != null) {
      menu.add(GROUP_ACTIONS, ACTION_RENAME, order++, R.string.settings_profile_rename);
      menu.add(GROUP_ACTIONS, ACTION_DUPLICATE, order++, R.string.settings_profile_duplicate);
      menu.add(GROUP_ACTIONS, ACTION_DELETE, order, R.string.settings_profile_delete)
          .setEnabled(canDelete(shown.id()));
    }
    popup.setOnMenuItemClickListener(
        item -> {
          int id = item.getItemId();
          if (id == ACTION_SAVE_AS) saveAs();
          else if (id == ACTION_RENAME && shown != null) rename(shown);
          else if (id == ACTION_DUPLICATE && shown != null) duplicate(shown);
          else if (id == ACTION_DELETE && shown != null) delete(shown);
          else if (id >= 0 && id < entries.size()) choose(entries.get(id).id());
          return true;
        });
    popup.show();
  }

  /** The last stored profile stays; one that is not stored yet can always be dropped. */
  private boolean canDelete(String id) {
    return draft.created.containsKey(id) || draft.stored.size() > 1;
  }

  @VisibleForTesting
  void choose(String id) {
    Entry shown = shown();
    if (shown != null && shown.id().equals(id)) return;
    SettingsSnapshot stored = null;
    if (!draft.kept.containsKey(id) && !id.equals(activeId())) {
      SettingsProfile profile = findStored(id);
      if (profile == null) return;
      try {
        stored = profile.snapshot();
      } catch (IllegalArgumentException e) {
        Log.w(TAG, "Profile " + id + " has unreadable settings", e);
        showDamaged(find(id), e);
        return;
      }
    }
    if (shown != null && host.edited()) draft.kept.put(shown.id(), host.dialogState());
    show(id, stored);
  }

  /**
   * Fills the controls for profile {@code id}: with the changes saved to it in this dialog, else
   * with the saved settings if it is the active profile, else with {@code stored}.
   */
  private void show(String id, @Nullable SettingsSnapshot stored) {
    SettingsSnapshot changes = draft.kept.get(id);
    if (changes != null) {
      draft.pendingId = id;
      host.showProfile(changes);
    } else if (id.equals(activeId()) || stored == null) {
      draft.pendingId = null;
      host.showSaved();
    } else {
      draft.pendingId = id;
      host.showProfile(stored);
    }
    refresh();
  }

  @Nullable
  private String activeId() {
    return SettingsProfiles.activeId(prefs(SettingsCatalog.PREFS_MAIN));
  }

  private void saveAs() {
    host.askName(ProfileNameDialogFragment.Purpose.SAVE_AS, null, "", namesExcept(null));
  }

  private void duplicate(Entry source) {
    List<String> taken = namesExcept(null);
    host.askName(
        ProfileNameDialogFragment.Purpose.DUPLICATE,
        null,
        ProfileNames.free(source.name(), taken),
        taken);
  }

  private void rename(Entry profile) {
    host.askName(
        ProfileNameDialogFragment.Purpose.RENAME,
        profile.id(),
        profile.name(),
        namesExcept(profile.id()));
  }

  /** The names in the menu, but for that of profile {@code id}. */
  private List<String> namesExcept(@Nullable String id) {
    List<String> names = new ArrayList<>();
    for (Entry entry : entries()) if (!entry.id().equals(id)) names.add(entry.name());
    return names;
  }

  void onNamed(ProfileNameDialogFragment.Answer answer) {
    if (answer.profileId() != null) renameTo(answer.profileId(), answer.name());
    else createFromDialog(answer.name());
  }

  /** Makes a new profile of what the dialog shows, to be stored and activated on Confirm. */
  private void createFromDialog(String name) {
    if (destroyed || !row.isEnabled()) return;
    SettingsSnapshot state = host.dialogState();
    Entry source = shown();
    if (source != null && !draft.created.containsKey(source.id())) restoreOpened(source.id());
    String id = UUID.randomUUID().toString();
    draft.created.put(id, name);
    draft.kept.put(id, state);
    // Shown like a chosen profile, so that what is changed before Confirm (the inbox folder, which
    // is saved as soon as it is picked) goes to the new profile and not to the one being left
    show(id, null);
  }

  /** Drops the edits made to a stored profile since the dialog was opened. */
  private void restoreOpened(String id) {
    draft.kept.remove(id);
    // The inbox options of the active profile are saved as they are changed, not on Confirm
    if (id.equals(activeId()) && !SettingsSnapshot.capture(this::prefs).equals(draft.opened)) {
      draft.kept.put(id, draft.opened);
    }
  }

  private void renameTo(String id, String name) {
    if (draft.created.replace(id, name) != null) {
      refresh();
      return;
    }
    Entry profile = find(id);
    String oldName = profile != null ? profile.name() : name;
    load(() -> profiles.rename(id, name), R.string.settings_profile_error_rename, oldName);
  }

  private void delete(Entry profile) {
    host.offerDelete(
        new ProfileDeleteDialogFragment.Offer(
            profile.id(),
            ctx.getString(R.string.settings_profile_delete_title),
            withDiscardWarning(
                profile, ctx.getString(R.string.settings_profile_delete_message, profile.name())),
            null,
            canDelete(profile.id())));
  }

  void onDelete(String id) {
    SettingsProfile stored = findStored(id);
    if (stored != null) host.deleteProfile(stored);
    else if (draft.created.containsKey(id)) deleted(id);
  }

  private String withDiscardWarning(Entry profile, String message) {
    if (profile.id().equals(activeId())
        && (host.edited()
            || draft.kept.keySet().stream().anyMatch(id -> !id.equals(profile.id())))) {
      return message + "\n\n" + ctx.getString(R.string.msg_discard_changes);
    }
    return message;
  }

  void deleted(String id) {
    draft.stored = new ArrayList<>(draft.stored);
    draft.stored.removeIf(profile -> id.equals(profile.id()));
    draft.created.remove(id);
    draft.kept.remove(id);
    if (id.equals(draft.pendingId)) {
      String active = activeId();
      if (active != null) {
        show(active, null);
        return;
      }
      draft.pendingId = null;
      host.showSaved();
    }
    refresh();
  }

  /**
   * Says that a profile's stored settings cannot be read. Such a profile can never be chosen, so
   * the dialog offers to delete it, and "Details" shows why it was rejected.
   */
  private void showDamaged(Entry profile, Exception error) {
    host.offerDelete(
        new ProfileDeleteDialogFragment.Offer(
            profile.id(),
            ctx.getString(R.string.settings_profile_damaged_title, profile.name()),
            withDiscardWarning(profile, ctx.getString(R.string.settings_profile_damaged_message)),
            describe(error),
            canDelete(profile.id())));
  }

  /**
   * The causes of {@code error}, one per line, as far as they say anything. A cause whose message
   * the line before already quotes is left out.
   */
  private static String describe(Throwable error) {
    StringBuilder out = new StringBuilder();
    String last = null;
    for (Throwable t = error; t != null; t = t.getCause()) {
      String msg = t.getMessage();
      if (t != error && last != null && msg != null && last.contains(msg)) continue;
      String line =
          t == error && msg != null
              ? msg
              : t.getClass().getSimpleName() + (msg != null ? ": " + msg : "");
      if (out.length() > 0) out.append('\n');
      out.append(line);
      last = line;
    }
    return out.toString();
  }

  /**
   * Logs a failed profile operation and says which one failed.
   *
   * @param message a string with one {@code %1$s} for {@code name}, or without one if {@code name}
   *     is {@code null}
   */
  private void fail(int message, @Nullable String name, Throwable error) {
    Log.w(TAG, "Profile operation failed", error);
    if (destroyed) return;
    String text = name != null ? ctx.getString(message, name) : ctx.getString(message);
    UIUtils.showToast(ctx, text, Toast.LENGTH_LONG);
  }
}
