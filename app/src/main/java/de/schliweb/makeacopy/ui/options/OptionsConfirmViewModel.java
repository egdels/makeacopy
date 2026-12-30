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

import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import de.schliweb.makeacopy.BuildConfig;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsProfile;
import de.schliweb.makeacopy.settings.SettingsProfiles;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** Owns the active Confirm and its draft across configuration changes. */
public final class OptionsConfirmViewModel extends ViewModel {
  record Draft(
      SettingsSnapshot current,
      SettingsSnapshot bound,
      boolean profilePreview,
      boolean accessibility,
      boolean protectScreen,
      @Nullable String pickedOcrLanguage) {}

  record Selection(
      SettingsProfiles.Edits profiles,
      Map<SettingsCatalog.Setting, Object> settings,
      Bundle cameraResult,
      Bundle exportResult,
      String previousOcrLanguage,
      boolean ocrLanguagePicked) {}

  record Result(Selection selection, @Nullable RuntimeException error) {}

  record Deletion(SettingsProfile profile, boolean activated, @Nullable RuntimeException error) {}

  final ProfilePicker.Draft profiles = new ProfilePicker.Draft();
  final ExecutorService executor = Executors.newSingleThreadExecutor();
  @Nullable Draft restoredDraft;

  private final Handler main = new Handler(Looper.getMainLooper());
  private final MutableLiveData<Result> result = new MutableLiveData<>();
  final MutableLiveData<Deletion> deletion = new MutableLiveData<>();
  private boolean pending;

  boolean isPending() {
    return pending;
  }

  LiveData<Result> result() {
    return result;
  }

  void consumeResult() {
    result.setValue(null);
  }

  /**
   * Saves the selection. Without a change to the stored profiles this is what it was before there
   * were any: the settings are written at once, on the caller's thread.
   *
   * @param live the preference files the settings are read from
   */
  void submit(
      Selection selection,
      SettingsProfiles settingsProfiles,
      Function<String, SharedPreferences> live) {
    if (pending || result.getValue() != null) return;
    pending = true;
    if (selection.profiles().isEmpty()) {
      SettingsSnapshot.write(selection.settings(), live);
      complete(selection, null);
      return;
    }
    executor.execute(
        () -> {
          RuntimeException error = null;
          try {
            settingsProfiles.confirm(
                selection.profiles(), selection.settings(), BuildConfig.VERSION_NAME);
          } catch (RuntimeException e) {
            error = e;
          }
          RuntimeException failure = error;
          main.post(() -> complete(selection, failure));
        });
  }

  void delete(SettingsProfile profile, SettingsProfiles settingsProfiles) {
    if (pending) return;
    pending = true;
    executor.execute(
        () -> {
          Deletion deletionResult;
          try {
            deletionResult = new Deletion(profile, settingsProfiles.delete(profile.id()), null);
          } catch (RuntimeException e) {
            deletionResult = new Deletion(profile, false, e);
          }
          Deletion completed = deletionResult;
          main.post(
              () -> {
                pending = false;
                deletion.setValue(completed);
              });
        });
  }

  private void complete(Selection selection, @Nullable RuntimeException error) {
    pending = false;
    result.setValue(new Result(selection, error));
  }

  @Override
  protected void onCleared() {
    executor.shutdown();
  }
}
