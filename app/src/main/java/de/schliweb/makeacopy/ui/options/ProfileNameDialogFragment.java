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

import android.app.Dialog;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.FragmentManager;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputLayout;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.settings.ProfileNames;
import de.schliweb.makeacopy.utils.ui.DialogUtils;
import java.util.ArrayList;
import java.util.List;

/**
 * Asks for the name of a settings profile. It can only be saved with a name that is acceptable; the
 * reason is shown below the field otherwise. The answer goes to the fragment manager it was shown
 * with, under {@link #REQUEST_KEY}.
 */
public final class ProfileNameDialogFragment extends DialogFragment {

  static final String REQUEST_KEY = "profile_name";

  /** What the name is for. */
  enum Purpose {
    SAVE_AS(R.string.settings_profile_save_as_title),
    RENAME(R.string.settings_profile_rename_title),
    DUPLICATE(R.string.settings_profile_duplicate_title);

    @StringRes private final int title;

    Purpose(@StringRes int title) {
      this.title = title;
    }
  }

  /**
   * @param profileId the profile to rename; {@code null} for a new one
   */
  record Answer(@Nullable String profileId, String name) {
    static Answer from(Bundle result) {
      return new Answer(result.getString(ARG_PROFILE_ID), result.getString(RESULT_NAME));
    }
  }

  private static final String ARG_PURPOSE = "purpose";
  private static final String ARG_PROFILE_ID = "profile_id";
  private static final String ARG_INITIAL = "initial";
  private static final String ARG_TAKEN = "taken";
  private static final String RESULT_NAME = "name";

  private TextInputLayout layout;
  private EditText input;

  /**
   * @param initial the proposed name
   * @param taken the names of the other profiles
   */
  static void show(
      @NonNull FragmentManager fm,
      @NonNull Purpose purpose,
      @Nullable String profileId,
      @NonNull String initial,
      @NonNull List<String> taken) {
    if (fm.isStateSaved() || fm.findFragmentByTag(REQUEST_KEY) != null) return;
    Bundle args = new Bundle();
    args.putString(ARG_PURPOSE, purpose.name());
    args.putString(ARG_PROFILE_ID, profileId);
    args.putString(ARG_INITIAL, initial);
    args.putStringArrayList(ARG_TAKEN, new ArrayList<>(taken));
    ProfileNameDialogFragment dialog = new ProfileNameDialogFragment();
    dialog.setArguments(args);
    dialog.showNow(fm, REQUEST_KEY);
  }

  @NonNull
  @Override
  public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
    Bundle args = requireArguments();
    View view = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_profile_name, null);
    layout = view.findViewById(R.id.profile_name_layout);
    input = view.findViewById(R.id.profile_name);
    // The dialog restores a typed name after this
    String initial = args.getString(ARG_INITIAL, "");
    input.setText(initial);
    input.setSelection(initial.length());
    input.addTextChangedListener(
        new TextWatcher() {
          @Override
          public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

          @Override
          public void onTextChanged(CharSequence s, int start, int before, int count) {}

          @Override
          public void afterTextChanged(Editable s) {
            validate(true);
          }
        });
    return new MaterialAlertDialogBuilder(requireContext())
        .setTitle(Purpose.valueOf(args.getString(ARG_PURPOSE)).title)
        .setView(view)
        .setPositiveButton(R.string.btn_save, (d, w) -> answer())
        .setNegativeButton(R.string.cancel, null)
        .create();
  }

  @Override
  public void onStart() {
    super.onStart();
    AlertDialog dialog = (AlertDialog) requireDialog();
    DialogUtils.improveAlertDialogButtonContrastForNight(dialog, requireContext());
    // An empty field is no mistake before anything was typed
    validate(false);
  }

  private String name() {
    return input.getText().toString().trim();
  }

  private void validate(boolean typed) {
    List<String> taken = requireArguments().getStringArrayList(ARG_TAKEN);
    String error = null;
    if (name().isEmpty()) error = getString(R.string.settings_profile_name_required);
    else if (taken != null && ProfileNames.isTaken(name(), taken)) {
      error = getString(R.string.settings_profile_name_taken);
    }
    if (typed) layout.setError(error);
    View save = ((AlertDialog) requireDialog()).getButton(AlertDialog.BUTTON_POSITIVE);
    if (save != null) save.setEnabled(error == null);
  }

  private void answer() {
    Bundle result = new Bundle();
    result.putString(ARG_PROFILE_ID, requireArguments().getString(ARG_PROFILE_ID));
    result.putString(RESULT_NAME, name());
    getParentFragmentManager().setFragmentResult(REQUEST_KEY, result);
  }
}
