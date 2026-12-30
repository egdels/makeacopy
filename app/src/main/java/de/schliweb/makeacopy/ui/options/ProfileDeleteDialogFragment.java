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
import android.view.View;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.FragmentManager;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.utils.ui.DialogUtils;

/**
 * Offers to delete a settings profile, either because the user asked to or because its settings
 * cannot be read; then "Details" shows why. The id of a profile to delete goes to the fragment
 * manager the dialog was shown with, under {@link #REQUEST_KEY}.
 */
public final class ProfileDeleteDialogFragment extends DialogFragment {

  static final String REQUEST_KEY = "profile_delete";
  static final String RESULT_PROFILE_ID = "profile_id";

  /**
   * What the dialog says.
   *
   * @param details shown on request; {@code null} offers none
   * @param deletable whether Delete can be tapped
   */
  record Offer(
      String profileId,
      String title,
      String message,
      @Nullable String details,
      boolean deletable) {}

  private static final String ARG_TITLE = "title";
  private static final String ARG_MESSAGE = "message";
  private static final String ARG_DETAILS = "details";
  private static final String ARG_DELETABLE = "deletable";
  private static final String SAVED_DETAILS_SHOWN = "details_shown";

  private boolean detailsShown;

  static void show(@NonNull FragmentManager fm, @NonNull Offer offer) {
    if (fm.isStateSaved() || fm.findFragmentByTag(REQUEST_KEY) != null) return;
    Bundle args = new Bundle();
    args.putString(RESULT_PROFILE_ID, offer.profileId());
    args.putString(ARG_TITLE, offer.title());
    args.putString(ARG_MESSAGE, offer.message());
    args.putString(ARG_DETAILS, offer.details());
    args.putBoolean(ARG_DELETABLE, offer.deletable());
    ProfileDeleteDialogFragment dialog = new ProfileDeleteDialogFragment();
    dialog.setArguments(args);
    dialog.showNow(fm, REQUEST_KEY);
  }

  @NonNull
  @Override
  public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
    Bundle args = requireArguments();
    detailsShown = savedInstanceState != null && savedInstanceState.getBoolean(SAVED_DETAILS_SHOWN);
    MaterialAlertDialogBuilder builder =
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(args.getString(ARG_TITLE))
            .setMessage(args.getString(ARG_MESSAGE))
            .setPositiveButton(R.string.delete, (d, w) -> answer())
            .setNegativeButton(R.string.cancel, null);
    if (args.getString(ARG_DETAILS) != null) {
      builder.setNeutralButton(R.string.settings_profile_details, null);
    }
    return builder.create();
  }

  @Override
  public void onStart() {
    super.onStart();
    Bundle args = requireArguments();
    AlertDialog dialog = (AlertDialog) requireDialog();
    DialogUtils.improveAlertDialogButtonContrastForNight(dialog, requireContext());
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(args.getBoolean(ARG_DELETABLE));
    if (args.getString(ARG_DETAILS) == null) return;
    // Set after show(): the default handler would dismiss instead of revealing the details
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> showDetails());
    if (detailsShown) showDetails();
  }

  private void showDetails() {
    detailsShown = true;
    Bundle args = requireArguments();
    AlertDialog dialog = (AlertDialog) requireDialog();
    dialog.setMessage(args.getString(ARG_MESSAGE) + "\n\n" + args.getString(ARG_DETAILS));
    TextView message = dialog.findViewById(android.R.id.message);
    if (message != null) message.setTextIsSelectable(true);
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setVisibility(View.GONE);
  }

  @Override
  public void onSaveInstanceState(@NonNull Bundle outState) {
    super.onSaveInstanceState(outState);
    outState.putBoolean(SAVED_DETAILS_SHOWN, detailsShown);
  }

  private void answer() {
    Bundle result = new Bundle();
    result.putString(RESULT_PROFILE_ID, requireArguments().getString(RESULT_PROFILE_ID));
    getParentFragmentManager().setFragmentResult(REQUEST_KEY, result);
  }
}
