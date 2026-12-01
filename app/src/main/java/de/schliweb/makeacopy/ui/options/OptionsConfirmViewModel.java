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
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import de.schliweb.makeacopy.BuildConfig;
import de.schliweb.makeacopy.data.library.SettingsProfileEntity;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsProfiles;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
      ProfilePicker.Changes profiles,
      ProfilePreviewContext.PreferenceChanges preferences,
      Bundle cameraResult,
      Bundle exportResult,
      String previousOcrLanguage,
      boolean ocrLanguagePicked) {}

  record Result(Selection selection, @Nullable RuntimeException error) {}

  record Deletion(
      SettingsProfileEntity profile, boolean activated, @Nullable RuntimeException error) {}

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

  void submit(Selection selection, SettingsProfiles settingsProfiles, Context application) {
    if (pending || result.getValue() != null) return;
    pending = true;
    if (selection.profiles().writes().isEmpty()) {
      complete(selection, application, null);
      return;
    }
    executor.execute(
        () -> {
          RuntimeException error = null;
          try {
            settingsProfiles.updateSnapshots(
                selection.profiles().writes(), BuildConfig.VERSION_NAME);
          } catch (RuntimeException e) {
            error = e;
          }
          RuntimeException failure = error;
          main.post(() -> complete(selection, application, failure));
        });
  }

  void delete(
      SettingsProfileEntity profile, SettingsProfiles settingsProfiles, Context application) {
    if (pending) return;
    pending = true;
    executor.execute(
        () -> {
          Deletion deletionResult;
          try {
            boolean activated =
                settingsProfiles.delete(
                    profile.id,
                    file -> application.getSharedPreferences(file, Context.MODE_PRIVATE));
            deletionResult = new Deletion(profile, activated, null);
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

  private void complete(
      Selection selection, Context application, @Nullable RuntimeException error) {
    if (error == null) {
      selection.preferences().apply(application);
      String target = selection.profiles().target();
      if (target != null) {
        SettingsProfiles.setActiveId(
            application.getSharedPreferences(SettingsCatalog.PREFS_MAIN, Context.MODE_PRIVATE),
            target);
      }
    }
    pending = false;
    result.setValue(new Result(selection, error));
  }

  @Override
  protected void onCleared() {
    executor.shutdown();
  }
}
