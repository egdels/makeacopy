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
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.Menu;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.data.library.SettingsProfileEntity;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsProfiles;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import de.schliweb.makeacopy.utils.ui.DialogUtils;
import de.schliweb.makeacopy.utils.ui.UIUtils;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The "Profile: name ▾" row at the top of the options dialog and the menu behind it.
 *
 * <p>Choosing a profile only loads its values into the dialog's controls; nothing is saved until
 * the dialog is confirmed ({@link #commit}), and Cancel leaves everything as it was. The same goes
 * for the profile a "Save as" creates: it becomes the active one on Confirm. Renaming and deleting
 * act on the stored profiles at once.
 *
 * <p>Choosing another profile while the controls hold changes asks whether to save them to the
 * profile they were made in. Saved changes are kept here and written on Confirm as well.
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
  }

  private static final int GROUP_PROFILES = 1;
  private static final int GROUP_ACTIONS = 2;
  private static final int ACTION_SAVE_AS = -1;
  private static final int ACTION_RENAME = -2;
  private static final int ACTION_DUPLICATE = -3;
  private static final int ACTION_DELETE = -4;

  private static final String TAG = "ProfilePicker";

  /** How long Confirm waits for the profile being left to be saved; well below an ANR. */
  private static final long SAVE_LEFT_TIMEOUT_MS = 2000;

  private final Context ctx;
  private final View row;
  private final TextView value;
  private final boolean switchable;
  private final SettingsProfiles profiles;
  private final ExecutorService io;
  private final String appVersion;
  private final Host host;
  private final Handler main = new Handler(Looper.getMainLooper());

  private List<SettingsProfileEntity> list = Collections.emptyList();

  /** The profile chosen in this dialog and waiting for Confirm; {@code null} if none was. */
  @Nullable private String pendingId;

  /** Changes saved to a profile when switching away from it, by profile id; written on Confirm. */
  private final Map<String, SettingsSnapshot> kept = new HashMap<>();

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
    this.ctx = ctx;
    this.row = row;
    this.value = value;
    this.switchable = switchable;
    this.profiles = profiles;
    this.io = io;
    this.appVersion = appVersion;
    this.host = host;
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
    reload();
  }

  void destroy() {
    destroyed = true;
  }

  /**
   * Makes the chosen profile the active one and writes the changes saved to profiles in this
   * dialog. Call before the dialog writes its own controls, and only on Confirm. Does nothing if no
   * profile was chosen and no changes were saved.
   *
   * <p>The order keeps the state consistent if the app dies partway: first the settings being left
   * are saved into the profile that is active now (its saved changes, or else the saved settings),
   * waiting for the database; only then is what the dialog shows written, and the choice is
   * remembered last.
   *
   * @return {@code false} if the profile being left could not be saved, in which case nothing has
   *     been written and the dialog must not write its controls either
   */
  boolean commit() {
    String target = pendingId;
    if (target == null && kept.isEmpty()) return true;
    SharedPreferences prefs = prefs(SettingsCatalog.PREFS_MAIN);
    String left = SettingsProfiles.activeId(prefs);
    Map<String, SettingsSnapshot> writes = new LinkedHashMap<>();
    if (target != null && left != null && !left.equals(target)) {
      SettingsSnapshot leaving = kept.get(left);
      writes.put(left, leaving != null ? leaving : SettingsSnapshot.capture(this::prefs));
    }
    for (Map.Entry<String, SettingsSnapshot> e : kept.entrySet()) {
      // The target's changes are in the controls now and reach it through the saved settings
      if (!e.getKey().equals(target)) writes.putIfAbsent(e.getKey(), e.getValue());
    }
    for (Map.Entry<String, SettingsSnapshot> e : writes.entrySet()) {
      if (!save(e.getKey(), e.getValue())) return false;
    }
    if (target != null) {
      host.dialogState().apply(this::prefs);
      SettingsProfiles.setActiveId(prefs, target);
    }
    return true;
  }

  /** Stores {@code snapshot} in profile {@code id}, waiting for the database. */
  private boolean save(String id, SettingsSnapshot snapshot) {
    try {
      io.submit(() -> profiles.update(id, snapshot, appVersion))
          .get(SAVE_LEFT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
      return true;
    } catch (ExecutionException | TimeoutException | RuntimeException e) {
      fail(R.string.settings_profile_error_save_left, nameOf(id), e);
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      fail(R.string.settings_profile_error_save_left, nameOf(id), e);
      return false;
    }
  }

  private SharedPreferences prefs(String file) {
    return ctx.getSharedPreferences(file, Context.MODE_PRIVATE);
  }

  // ---- the row ----

  private void reload() {
    io.execute(
        () -> {
          List<SettingsProfileEntity> all;
          try {
            all = profiles.list();
          } catch (RuntimeException e) {
            main.post(() -> fail(R.string.settings_profile_error_load, null, e));
            return;
          }
          main.post(
              () -> {
                if (destroyed) return;
                list = all;
                refresh();
                // From now on a screen reader reads out the name when it changes; set only after
                // the first fill, which would otherwise be announced as the dialog opens
                value.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
              });
        });
  }

  /** The profile whose values the controls were loaded from, if any. */
  @Nullable
  private SettingsProfileEntity shown() {
    return find(pendingId != null ? pendingId : activeId());
  }

  @Nullable
  private SettingsProfileEntity find(@Nullable String id) {
    if (id == null) return null;
    for (SettingsProfileEntity p : list) if (p.id.equals(id)) return p;
    return null;
  }

  private void refresh() {
    SettingsProfileEntity shown = shown();
    // Elsewhere than the camera screen the row exists only to say which profile is active
    row.setVisibility(switchable || shown != null ? View.VISIBLE : View.GONE);
    value.setText(shown != null ? shown.name : ctx.getString(R.string.settings_profile_none));
    value.setCompoundDrawablesRelativeWithIntrinsicBounds(
        0, 0, switchable ? R.drawable.ic_arrow_drop_down : 0, 0);
    // A chosen profile only takes effect on Confirm; the screen reader says so
    ViewCompat.setStateDescription(
        row, pendingId != null ? ctx.getString(R.string.settings_profile_not_applied) : null);
  }

  // ---- the menu ----

  private void showMenu() {
    PopupMenu popup = new PopupMenu(ctx, row);
    Menu menu = popup.getMenu();
    SettingsProfileEntity shown = shown();
    for (int i = 0; i < list.size(); i++) {
      SettingsProfileEntity p = list.get(i);
      menu.add(GROUP_PROFILES, i, i, p.name).setChecked(shown != null && p.id.equals(shown.id));
    }
    menu.setGroupCheckable(GROUP_PROFILES, true, true);
    menu.add(GROUP_ACTIONS, ACTION_SAVE_AS, list.size(), R.string.settings_profile_save_as);
    if (shown != null) {
      menu.add(GROUP_ACTIONS, ACTION_RENAME, list.size() + 1, R.string.settings_profile_rename);
      menu.add(
          GROUP_ACTIONS, ACTION_DUPLICATE, list.size() + 2, R.string.settings_profile_duplicate);
      menu.add(GROUP_ACTIONS, ACTION_DELETE, list.size() + 3, R.string.settings_profile_delete);
    }
    popup.setOnMenuItemClickListener(
        item -> {
          int id = item.getItemId();
          if (id == ACTION_SAVE_AS) saveAs();
          else if (id == ACTION_RENAME && shown != null) rename(shown);
          else if (id == ACTION_DUPLICATE && shown != null) duplicate(shown);
          else if (id == ACTION_DELETE && shown != null) delete(shown);
          else if (id >= 0 && id < list.size()) choose(list.get(id));
          return true;
        });
    popup.show();
  }

  @VisibleForTesting
  void choose(SettingsProfileEntity profile) {
    SettingsProfileEntity shown = shown();
    if (shown != null && shown.id.equals(profile.id)) return;
    SettingsSnapshot stored = null;
    if (!kept.containsKey(profile.id) && !profile.id.equals(activeId())) {
      try {
        stored = SettingsProfiles.snapshotOf(profile);
      } catch (IllegalArgumentException e) {
        Log.w(TAG, "Profile " + profile.id + " has unreadable settings", e);
        showDamaged(profile, e);
        return;
      }
    }
    SettingsSnapshot snapshot = stored;
    if (host.edited()) {
      askAboutChanges(shown, profile, () -> show(profile.id, snapshot));
    } else {
      show(profile.id, snapshot);
    }
  }

  /**
   * Fills the controls for profile {@code id}: with the changes saved to it in this dialog, else
   * with the saved settings if it is the active profile, else with {@code stored}.
   */
  private void show(String id, @Nullable SettingsSnapshot stored) {
    SettingsSnapshot changes = kept.get(id);
    if (changes != null) {
      pendingId = id;
      host.showProfile(changes);
    } else if (id.equals(activeId()) || stored == null) {
      pendingId = null;
      host.showSaved();
    } else {
      pendingId = id;
      host.showProfile(stored);
    }
    refresh();
  }

  /**
   * Asks what becomes of the changes in the controls before they are replaced by {@code next}: save
   * them to the profile they were made in, or discard them. With no profile shown there is nothing
   * to save them to.
   */
  private void askAboutChanges(
      @Nullable SettingsProfileEntity shown, SettingsProfileEntity next, Runnable then) {
    MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(ctx);
    if (shown != null) {
      builder
          .setTitle(ctx.getString(R.string.settings_profile_unsaved_title, shown.name))
          .setMessage(
              ctx.getString(R.string.settings_profile_unsaved_message, next.name, shown.name))
          .setPositiveButton(
              R.string.btn_save,
              (d, w) -> {
                kept.put(shown.id, host.dialogState());
                then.run();
              })
          .setNegativeButton(R.string.settings_profile_dont_save, (d, w) -> then.run())
          .setNeutralButton(R.string.cancel, null);
    } else {
      builder
          .setTitle(R.string.settings_profile_unsaved_none_title)
          .setMessage(ctx.getString(R.string.settings_profile_unsaved_none_message, next.name))
          .setPositiveButton(R.string.settings_profile_switch, (d, w) -> then.run())
          .setNegativeButton(R.string.cancel, null);
    }
    showWithContrast(builder.create());
  }

  @Nullable
  private String activeId() {
    return SettingsProfiles.activeId(prefs(SettingsCatalog.PREFS_MAIN));
  }

  private void saveAs() {
    askName(R.string.settings_profile_save_as, "", this::createFromDialog);
  }

  private void duplicate(SettingsProfileEntity source) {
    askName(
        R.string.settings_profile_duplicate,
        ctx.getString(R.string.settings_profile_copy_name, source.name),
        this::createFromDialog);
  }

  /** Saves what the dialog shows as a new profile, to become the active one on Confirm. */
  private void createFromDialog(String name) {
    SettingsSnapshot state = host.dialogState();
    io.execute(
        () -> {
          try {
            SettingsProfileEntity created = profiles.create(name, state, appVersion);
            List<SettingsProfileEntity> all = profiles.list();
            main.post(
                () -> {
                  if (destroyed) return;
                  list = all;
                  pendingId = created.id;
                  // Show it like a chosen profile, so that what is changed before Confirm (the
                  // inbox folder, which is saved as soon as it is picked) goes to the new
                  // profile and not to the one being left
                  host.showProfile(state);
                  refresh();
                });
          } catch (RuntimeException e) {
            main.post(() -> fail(R.string.settings_profile_error_create, name, e));
          }
        });
  }

  private void rename(SettingsProfileEntity profile) {
    askName(
        R.string.settings_profile_rename,
        profile.name,
        name ->
            io.execute(
                () -> {
                  try {
                    profiles.rename(profile.id, name);
                  } catch (RuntimeException e) {
                    main.post(() -> fail(R.string.settings_profile_error_rename, profile.name, e));
                  }
                  reload();
                }));
  }

  private void delete(SettingsProfileEntity profile) {
    AlertDialog dialog =
        new MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.settings_profile_delete_title)
            .setMessage(ctx.getString(R.string.settings_profile_delete_message, profile.name))
            .setPositiveButton(R.string.delete, (d, w) -> deleteNow(profile))
            .setNegativeButton(R.string.cancel, null)
            .create();
    showWithContrast(dialog);
  }

  private void deleteNow(SettingsProfileEntity profile) {
    kept.remove(profile.id);
    if (profile.id.equals(pendingId)) {
      // The controls showed the profile that is going away: back to the active one, so that
      // nothing changed from here on is left in the deleted profile's copy
      String active = activeId();
      if (active != null) {
        show(active, null);
      } else {
        pendingId = null;
        host.showSaved();
        refresh();
      }
    }
    io.execute(
        () -> {
          try {
            profiles.delete(profile.id);
          } catch (RuntimeException e) {
            main.post(() -> fail(R.string.settings_profile_error_delete, profile.name, e));
          }
          reload();
        });
  }

  /**
   * Says that a profile's stored settings cannot be read. Such a profile can never be chosen, so
   * the dialog offers to delete it, and "Details" shows why it was rejected.
   */
  private void showDamaged(SettingsProfileEntity profile, Exception error) {
    String summary = ctx.getString(R.string.settings_profile_damaged_message);
    AlertDialog dialog =
        new MaterialAlertDialogBuilder(ctx)
            .setTitle(ctx.getString(R.string.settings_profile_damaged_title, profile.name))
            .setMessage(summary)
            .setPositiveButton(R.string.delete, (d, w) -> deleteNow(profile))
            .setNeutralButton(R.string.settings_profile_details, null)
            .setNegativeButton(R.string.cancel, null)
            .create();
    showWithContrast(dialog);
    // Set after show(): the default handler would dismiss instead of revealing the details
    View details = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
    details.setOnClickListener(
        v -> {
          dialog.setMessage(summary + "\n\n" + describe(error));
          TextView message = dialog.findViewById(android.R.id.message);
          if (message != null) message.setTextIsSelectable(true);
          v.setVisibility(View.GONE);
        });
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

  /** Asks for a profile name; a blank one keeps the dialog open. */
  private void askName(int title, String initial, java.util.function.Consumer<String> onName) {
    EditText input = new EditText(ctx);
    input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
    input.setSingleLine();
    input.setHint(R.string.settings_profile_name_hint);
    input.setText(initial);
    input.setSelection(initial.length());
    FrameLayout holder = new FrameLayout(ctx);
    int pad = (int) (20 * ctx.getResources().getDisplayMetrics().density);
    holder.setPadding(pad, pad / 2, pad, 0);
    holder.addView(input);

    AlertDialog dialog =
        new MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setView(holder)
            .setPositiveButton(R.string.btn_save, null)
            .setNegativeButton(R.string.cancel, null)
            .create();
    showWithContrast(dialog);
    // Set after show(): the default handler would dismiss on a blank name
    dialog
        .getButton(AlertDialog.BUTTON_POSITIVE)
        .setOnClickListener(
            v -> {
              String name = input.getText().toString().trim();
              if (name.isEmpty()) {
                input.setError(ctx.getString(R.string.settings_profile_name_required));
                return;
              }
              dialog.dismiss();
              onName.accept(name);
            });
  }

  private void showWithContrast(AlertDialog dialog) {
    dialog.setOnShowListener(
        dlg -> {
          try {
            DialogUtils.improveAlertDialogButtonContrastForNight(dialog, ctx);
          } catch (Throwable ignore) {
            // Dialog contrast improvement is best-effort
          }
        });
    dialog.show();
  }

  @NonNull
  private String nameOf(@NonNull String id) {
    SettingsProfileEntity p = find(id);
    return p != null ? p.name : ctx.getString(R.string.settings_profile_none);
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
