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
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.FragmentManager;
import androidx.lifecycle.ViewModelProvider;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import dagger.hilt.android.AndroidEntryPoint;
import de.schliweb.makeacopy.BuildConfig;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.settings.SettingsCatalog;
import de.schliweb.makeacopy.settings.SettingsProfile;
import de.schliweb.makeacopy.settings.SettingsProfiles;
import de.schliweb.makeacopy.settings.SettingsSnapshot;
import de.schliweb.makeacopy.ui.DocumentActivity;
import de.schliweb.makeacopy.ui.export.BackgroundOcr;
import de.schliweb.makeacopy.ui.export.ExportOptionsPanel;
import de.schliweb.makeacopy.ui.library.LibraryOptionsPanel;
import de.schliweb.makeacopy.ui.ocr.OcrOptionsPanel;
import de.schliweb.makeacopy.utils.ui.AppLanguage;
import de.schliweb.makeacopy.utils.ui.DialogUtils;
import de.schliweb.makeacopy.utils.ui.ScreenProtection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The options dialog of the camera screen, which is the start of the workflow and therefore the one
 * place that shows every setting: Scan, Camera, OCR, Export, Library and App. The OCR and Export
 * groups are the same panels the OCR and Export screens open, so each setting exists once.
 */
@AndroidEntryPoint
public class OptionsDialogFragment extends DialogFragment {

  public static final String REQUEST_KEY = "camera_options";
  public static final String BUNDLE_SKIP_OCR = "skip_ocr";
  public static final String BUNDLE_OCR_IN_BACKGROUND = "ocr_in_background";
  public static final String BUNDLE_ANALYSIS_ENABLED = "analysis_enabled";
  public static final String BUNDLE_SKIP_CROPPING = "skip_cropping";
  public static final String BUNDLE_SKIP_EDGE_DETECTION = "skip_edge_detection";
  public static final String BUNDLE_ACCESSIBILITY_MODE = "accessibility_mode";
  public static final String BUNDLE_EXPOSURE_COMPENSATION = "exposure_compensation_enabled";
  public static final String BUNDLE_MANUAL_FOCUS = "manual_focus_enabled";
  public static final String BUNDLE_FOCUS_QUALITY_INDICATOR = "focus_quality_indicator_enabled";

  /** Whether the camera may ask to turn on the flashlight in low light. Default: yes. */
  public static final String BUNDLE_LOW_LIGHT_PROMPT = "low_light_prompt_enabled";

  private static final String FRAGMENT_TAG = "OptionsDialogFragment";
  private static final String ARG_SECTION = "section";
  private static final String STATE_OCR_LANGUAGE = "picked_ocr_language";

  private static final String SAVED_EXPANDED = "expanded_sections";
  private static final String SAVED_PROFILES = "profiles";
  private static final String SAVED_SHOWN = "shown_settings";
  private static final String SAVED_BOUND = "bound_settings";
  private static final String SAVED_PREVIEW = "profile_preview";
  private static final String SAVED_ACCESSIBILITY = "accessibility";
  private static final String SAVED_PROTECT_SCREEN = "protect_screen";

  /**
   * The groups of the dialog, in workflow order. Each screen opens the dialog at its own group and
   * sees only that group and the ones after it: what has already happened to the current document
   * (the scan, the camera) cannot be changed from the OCR or Export screen.
   */
  public enum Section {
    SCAN,
    CAMERA,
    OCR,
    EXPORT,
    /** Runs beside the workflow: shown wherever the groups after it are shown. */
    LIBRARY,
    APP
  }

  private ActivityResultLauncher<android.net.Uri> inboxFolderLauncher;
  @Nullable private ExportOptionsPanel exportPanel;
  @Nullable private OcrOptionsPanel ocrPanel;
  private LibraryOptionsPanel libraryPanel;
  private CheckBox cbSkip;
  private CheckBox cbOcrInBackground;
  private CheckBox cbSkipCropping;
  private CheckBox cbSkipEdgeDetection;
  private CheckBox cbAnalysis;
  private CheckBox cbAccessibility;
  private CheckBox cbProtectScreen;
  private CheckBox cbExposure;
  private CheckBox cbManualFocus;
  private CheckBox cbFocusQuality;
  private CheckBox cbLowLightPrompt;

  /** Where the controls were last filled from: the saved settings, or those of a chosen profile. */
  private Context bindContext;

  /** The profile settings the controls showed when they were last filled. */
  private SettingsSnapshot boundState;

  private Runnable dependencies = () -> {};

  private OptionsConfirmViewModel confirm;
  private DialogUtils.OptionsBottomSheet sheet;
  private View controls;
  private final List<View> disabledForSave = new ArrayList<>();
  @Nullable private ProfilePicker profilePicker;

  public static void show(@NonNull FragmentManager fm) {
    show(fm, Section.SCAN);
  }

  /** Opens the dialog at {@code section}, showing that group and the groups after it. */
  public static void show(@NonNull FragmentManager fm, @NonNull Section section) {
    // Guard against rapid double-taps on the options button: if a dialog with this tag
    // is already added, do not show a second instance. showNow() commits synchronously,
    // so the tag is visible to the very next click event.
    if (fm.findFragmentByTag(FRAGMENT_TAG) != null || fm.isStateSaved()) return;
    OptionsDialogFragment f = new OptionsDialogFragment();
    Bundle args = new Bundle();
    args.putString(ARG_SECTION, section.name());
    f.setArguments(args);
    f.showNow(fm, FRAGMENT_TAG);
  }

  /** Whether a recreated host should reattach its options result listener. */
  public static boolean isShowingFor(@NonNull FragmentManager fm, @NonNull Section section) {
    return fm.findFragmentByTag(FRAGMENT_TAG) instanceof OptionsDialogFragment options
        && options.requestedSection() == section;
  }

  private Section requestedSection() {
    Bundle args = getArguments();
    String name = args != null ? args.getString(ARG_SECTION) : null;
    try {
      return name != null ? Section.valueOf(name) : Section.SCAN;
    } catch (IllegalArgumentException e) {
      return Section.SCAN;
    }
  }

  private static int headingId(Section section) {
    return switch (section) {
      case SCAN -> R.id.section_scan;
      case CAMERA -> R.id.section_camera;
      case OCR -> R.id.section_ocr;
      case EXPORT -> R.id.section_export;
      case LIBRARY -> R.id.section_library;
      case APP -> R.id.section_app;
    };
  }

  private static int groupId(Section section) {
    return switch (section) {
      case SCAN -> R.id.group_scan;
      case CAMERA -> R.id.group_camera;
      case OCR -> R.id.group_ocr;
      case EXPORT -> R.id.group_export;
      case LIBRARY -> R.id.group_library;
      case APP -> R.id.group_app;
    };
  }

  /** The groups that are open; only the requested one at first, so the sheet stays short. */
  private final java.util.EnumSet<Section> expanded = java.util.EnumSet.noneOf(Section.class);

  /**
   * Makes every group heading a row that opens or closes its group. The group opened at first is
   * the one the calling screen asked for (or those restored from {@code savedInstanceState}).
   */
  private void setupGroups(View view, @Nullable Bundle savedInstanceState) {
    expanded.clear();
    String[] saved =
        savedInstanceState != null ? savedInstanceState.getStringArray(SAVED_EXPANDED) : null;
    if (saved != null) {
      for (String name : saved) {
        try {
          expanded.add(Section.valueOf(name));
        } catch (IllegalArgumentException ignore) {
          // Stale state; ignore
        }
      }
    } else {
      expanded.add(requestedSection());
    }
    Section first = requestedSection();
    for (Section section : Section.values()) {
      TextView heading = view.findViewById(headingId(section));
      // With OCR in the background there is no OCR screen: the Export screen is where its options
      // are reached, and pages added later are still read with them.
      boolean ocrFromExport =
          section == Section.OCR
              && first == Section.EXPORT
              && de.schliweb.makeacopy.ui.export.ExportPrefsHelper.isOcrInBackground(
                  requireContext());
      if (section.compareTo(first) < 0 && !ocrFromExport) {
        // A step of the workflow that lies behind the calling screen: not offered from here
        heading.setVisibility(View.GONE);
        view.findViewById(groupId(section)).setVisibility(View.GONE);
        expanded.remove(section);
        continue;
      }
      androidx.core.view.ViewCompat.setAccessibilityHeading(heading, true);
      heading.setOnClickListener(
          v -> {
            if (!expanded.remove(section)) expanded.add(section);
            showGroup(view, section);
          });
      showGroup(view, section);
    }
  }

  private void showGroup(View view, Section section) {
    boolean open = expanded.contains(section);
    view.findViewById(groupId(section)).setVisibility(open ? View.VISIBLE : View.GONE);
    TextView heading = view.findViewById(headingId(section));
    heading.setCompoundDrawablesRelativeWithIntrinsicBounds(
        0, 0, open ? R.drawable.ic_arrow_drop_up : R.drawable.ic_arrow_drop_down, 0);
    androidx.core.view.ViewCompat.setStateDescription(
        heading,
        getString(open ? R.string.options_group_expanded : R.string.options_group_collapsed));
    // Screen readers then offer "double tap to collapse" instead of "double tap to activate"
    androidx.core.view.ViewCompat.replaceAccessibilityAction(
        heading,
        androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
            .ACTION_CLICK,
        getString(open ? R.string.options_group_collapse : R.string.options_group_expand),
        null);
  }

  @Override
  public void onSaveInstanceState(@NonNull Bundle outState) {
    super.onSaveInstanceState(outState);
    String[] names = new String[expanded.size()];
    int i = 0;
    for (Section s : expanded) names[i++] = s.name();
    outState.putStringArray(SAVED_EXPANDED, names);
    outState.putBundle(
        SAVED_PROFILES,
        confirm.profiles.save(
            SettingsProfiles.activeId(
                requireContext()
                    .getSharedPreferences(SettingsCatalog.PREFS_MAIN, Context.MODE_PRIVATE))));
    if (sheet != null && ocrPanel != null) {
      outState.putString(STATE_OCR_LANGUAGE, ocrPanel.pickedLanguage());
      outState.putString(SAVED_SHOWN, dialogState().toJson(null));
      outState.putString(SAVED_BOUND, boundState.toJson(null));
      outState.putBoolean(SAVED_PREVIEW, bindContext instanceof ProfilePreviewContext);
      outState.putBoolean(
          SAVED_ACCESSIBILITY, cbAccessibility != null && cbAccessibility.isChecked());
      outState.putBoolean(
          SAVED_PROTECT_SCREEN, cbProtectScreen != null && cbProtectScreen.isChecked());
    }
  }

  /**
   * Greys out what the other choices make irrelevant, so the dialog cannot show contradicting
   * settings: without OCR there is nothing to auto-rotate, post-process, export as text or put into
   * a PDF text layer; without the crop screen there is no edge detection to skip.
   *
   * <p>Only while the Scan group is shown: opened from the OCR or Export screen, the document is
   * past that step, so a saved "skip OCR" must neither grey out the OCR options nor be hidden
   * behind them.
   */
  private static void applyDependencies(
      boolean scanGroupShown,
      CheckBox cbSkipOcr,
      CheckBox cbOcrInBackground,
      CheckBox cbSkipCropping,
      CheckBox cbSkipEdgeDetection,
      OcrOptionsPanel ocrPanel,
      ExportOptionsPanel exportPanel) {
    boolean ocr = !scanGroupShown || !cbSkipOcr.isChecked();
    ocrPanel.setEnabled(ocr);
    exportPanel.setOcrDependentEnabled(ocr);
    // Without OCR there is nothing to run in the background
    de.schliweb.makeacopy.utils.ui.UIUtils.setEnabledWithAlpha(
        cbOcrInBackground, !cbSkipOcr.isChecked());
    de.schliweb.makeacopy.utils.ui.UIUtils.setEnabledWithAlpha(
        cbSkipEdgeDetection, !cbSkipCropping.isChecked());
  }

  /**
   * Shares relevant logs and environment information for debugging purposes. Depending on the size
   * of the logs, the data is either shared inline as plain text or written to a temporary file and
   * shared as an attachment through a FileProvider. The logs include application metadata, device
   * details, and the latest process-specific logcat output.
   *
   * @param ctx The Android context used for file operations, creating intents, and accessing
   *     resources.
   */
  private void shareLogs(@NonNull Context ctx) {
    try {
      String header = buildEnvHeader(ctx);
      String logs = collectLogcatForThisProcess();
      if (logs == null) logs = "";
      String body = header + "\n\n" + logs;

      // Binder safety thresholds
      final int INLINE_MAX_CHARS = 48 * 1024; // ~48 KiB safe inline payload
      final int FILE_MAX_CHARS = 1024 * 1024; // cap file to ~1 MiB

      if (body.length() <= INLINE_MAX_CHARS) {
        // Share inline as text
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_SUBJECT, ctx.getString(R.string.share_logs_subject));
        share.putExtra(Intent.EXTRA_TEXT, body);
        startActivity(
            Intent.createChooser(share, ctx.getString(R.string.share_logs_chooser_title)));
        return;
      }

      // For large payloads write to a temp file in cache and share via FileProvider
      String displayNote = "[saved as attachment due to size]";
      String content = body;
      if (content.length() > FILE_MAX_CHARS) {
        content = content.substring(content.length() - FILE_MAX_CHARS);
        content =
            header + "\n\n[truncated to last " + (FILE_MAX_CHARS / 1024) + " KB]\n\n" + content;
      }

      java.io.File cacheDir = new java.io.File(ctx.getCacheDir(), "debug");
      if (!cacheDir.exists()) {
        //noinspection ResultOfMethodCallIgnored
        cacheDir.mkdirs();
      }
      String ts =
          new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
              .format(System.currentTimeMillis());
      java.io.File outFile = new java.io.File(cacheDir, "makeacopy-logs-" + ts + ".txt");
      java.io.FileOutputStream fos = null;
      try {
        fos = new java.io.FileOutputStream(outFile);
        byte[] data = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        fos.write(data);
        fos.flush();
      } finally {
        if (fos != null)
          try {
            fos.close();
          } catch (Throwable ignored) {
            // Closing file output stream is best-effort
          }
      }

      androidx.core.content.FileProvider.getUriForFile(
          ctx, BuildConfig.APPLICATION_ID + ".fileprovider", outFile);
      android.net.Uri uri =
          androidx.core.content.FileProvider.getUriForFile(
              ctx, BuildConfig.APPLICATION_ID + ".fileprovider", outFile);

      Intent share = new Intent(Intent.ACTION_SEND);
      share.setType("text/plain");
      share.putExtra(Intent.EXTRA_SUBJECT, ctx.getString(R.string.share_logs_subject));
      share.putExtra(Intent.EXTRA_TEXT, displayNote);
      share.putExtra(Intent.EXTRA_STREAM, uri);
      share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
      startActivity(Intent.createChooser(share, ctx.getString(R.string.share_logs_chooser_title)));
    } catch (Throwable t) {
      Toast.makeText(
              ctx, ctx.getString(R.string.share_logs_error, t.getMessage()), Toast.LENGTH_LONG)
          .show();
    }
  }

  /**
   * Builds and returns a string containing detailed environment information for debugging purposes.
   * The data includes application version, device details, system properties, and user preferences.
   *
   * @param ctx The Android context from which system and application-specific information is
   *     retrieved.
   * @return A string containing the environment header information, which includes details such as
   *     app version, device info, locale, and time. If an error occurs while retrieving this data,
   *     a partial or default header is returned instead.
   */
  private String buildEnvHeader(Context ctx) {
    StringBuilder sb = new StringBuilder();
    String versionName;
    long versionCode;
    try {
      android.content.pm.PackageManager pm = ctx.getPackageManager();
      android.content.pm.PackageInfo pi = pm.getPackageInfo(ctx.getPackageName(), 0);
      versionName = pi.versionName;
      versionCode = pi.getLongVersionCode();
    } catch (Exception e) {
      versionName = "unknown";
      versionCode = -1L;
    }

    try {
      java.util.Locale loc = java.util.Locale.getDefault();
      String abis =
          Build.SUPPORTED_ABIS != null
              ? java.util.Arrays.toString(Build.SUPPORTED_ABIS)
              : "unknown";
      boolean analysisPref =
          ctx.getSharedPreferences("export_options", Context.MODE_PRIVATE)
              .getBoolean(BUNDLE_ANALYSIS_ENABLED, false);
      sb.append("MakeACopy logs\n");
      sb.append("App: ").append(versionName).append(" (code ").append(versionCode).append(")\n");
      sb.append("SDK: ")
          .append(android.os.Build.VERSION.SDK_INT)
          .append(" | Brand: ")
          .append(android.os.Build.BRAND)
          .append(" | Manuf: ")
          .append(android.os.Build.MANUFACTURER)
          .append(" | Model: ")
          .append(android.os.Build.MODEL)
          .append(" | Device: ")
          .append(android.os.Build.DEVICE)
          .append("\n");
      sb.append("Display: ")
          .append(android.os.Build.DISPLAY)
          .append(" | ABIs: ")
          .append(abis)
          .append("\n");
      sb.append("Locale: ")
          .append(loc != null ? loc.toLanguageTag() : "-")
          .append(" | Analysis enabled: ")
          .append(analysisPref)
          .append("\n");
      sb.append("Time: ")
          .append(
              new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", java.util.Locale.US)
                  .format(System.currentTimeMillis()))
          .append("\n");
      sb.append("Process: pid=")
          .append(android.os.Process.myPid())
          .append(" package=")
          .append(BuildConfig.APPLICATION_ID)
          .append("\n");
    } catch (Throwable ignored) {
      // Building env header is best-effort; partial result is acceptable
    }
    return sb.toString();
  }

  /**
   * Collects and returns the logcat output specific to the current process. This method first
   * attempts to fetch logs using the modern logcat command with PID filtering. If this fails, it
   * falls back to collecting all logs and filtering them by application-specific identifiers and
   * tags.
   *
   * @return A string containing the logcat output for the current process. If no relevant logs are
   *     found or an error occurs, an empty string is returned.
   */
  private String collectLogcatForThisProcess() {
    StringBuilder out = new StringBuilder();
    java.io.BufferedReader reader = null;
    try {
      int pid = android.os.Process.myPid();
      // Prefer modern logcat with --pid support
      String[] cmd = new String[] {"logcat", "-d", "--pid", String.valueOf(pid), "-v", "time"};
      try {
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        reader =
            new java.io.BufferedReader(
                new java.io.InputStreamReader(
                    proc.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
          out.append(line).append('\n');
        }
        proc.waitFor();
        if (out.length() > 0) return out.toString();
      } catch (Throwable ignore) {
        // Modern logcat with --pid may not be available; fall back below
      }
      // Fallback: dump all and filter by app id/tag if possible
      out.setLength(0);
      Process proc2 =
          new ProcessBuilder("logcat", "-d", "-v", "time").redirectErrorStream(true).start();
      reader =
          new java.io.BufferedReader(
              new java.io.InputStreamReader(
                  proc2.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
      String line2;
      String appId = BuildConfig.APPLICATION_ID;
      while ((line2 = reader.readLine()) != null) {
        if (line2.contains(appId)
            || line2.contains("CameraFragment")
            || line2.contains("MakeACopy")) {
          out.append(line2).append('\n');
        }
      }
      proc2.waitFor();
    } catch (Throwable ignored) {
      // Logcat collection is best-effort
    } finally {
      try {
        if (reader != null) reader.close();
      } catch (Throwable ignored2) {
        // Closing reader is best-effort
      }
    }
    return out.toString();
  }

  /**
   * Shows a single-choice list of the available UI languages, each named in its own language, with
   * "System default" on top. The choice is applied immediately; AppCompat then recreates the
   * activity (and with it this dialog) in the new language.
   */
  private void showLanguagePicker(
      @NonNull Context ctx, @NonNull List<String> tags, @NonNull String current) {
    String[] labels = new String[tags.size() + 1];
    labels[0] = getString(R.string.app_language_system_default);
    for (int i = 0; i < tags.size(); i++) labels[i + 1] = AppLanguage.displayName(tags.get(i));
    int checked = tags.indexOf(current) + 1; // 0 = system default

    AlertDialog dialog =
        new MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.app_language_label)
            .setSingleChoiceItems(
                labels,
                checked,
                (d, which) -> {
                  d.dismiss();
                  if (which == checked) return;
                  AppLanguage.apply(
                      ctx, which == 0 ? AppLanguage.SYSTEM_DEFAULT : tags.get(which - 1));
                })
            .setNegativeButton(R.string.cancel, (d, w) -> d.dismiss())
            .create();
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

  @Override
  public void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    confirm = new ViewModelProvider(this).get(OptionsConfirmViewModel.class);
    if (confirm.profiles == null) {
      confirm.profiles =
          ProfilePicker.Draft.restore(
              savedInstanceState != null ? savedInstanceState.getBundle(SAVED_PROFILES) : null);
    }
    confirm.result().observe(this, this::onConfirmResult);
    confirm.deletion.observe(this, this::onDeleteResult);
    getChildFragmentManager()
        .setFragmentResultListener(
            ProfileNameDialogFragment.REQUEST_KEY,
            this,
            (request, result) -> {
              if (profilePicker != null) {
                profilePicker.onNamed(ProfileNameDialogFragment.Answer.from(result));
              }
            });
    getChildFragmentManager()
        .setFragmentResultListener(
            ProfileDeleteDialogFragment.REQUEST_KEY,
            this,
            (request, result) -> {
              if (profilePicker != null) {
                profilePicker.onDelete(
                    result.getString(ProfileDeleteDialogFragment.RESULT_PROFILE_ID));
              }
            });
    inboxFolderLauncher =
        registerForActivityResult(
            new ActivityResultContracts.OpenDocumentTree(),
            uri -> {
              // Through the bound context: while a profile is shown, the folder is that profile's
              if (uri != null
                  && !confirm.isPending()
                  && bindContext != null
                  && exportPanel != null) {
                exportPanel.onInboxFolderPicked(bindContext, uri);
              }
            });
  }

  /**
   * Fills the controls of the profile settings from those seen through {@code c}: the saved ones,
   * or, with a {@link ProfilePreviewContext}, those of a profile. The device settings are filled
   * once, when the dialog is created, so choosing a profile keeps what was changed there.
   */
  private void bindControls(Context c) {
    bindContext = c;
    ocrPanel.bind(c);
    exportPanel.bind(c, ExportOptionsPanel.Formats.ALL, inboxFolderLauncher);

    SharedPreferences prefs = c.getSharedPreferences("export_options", Context.MODE_PRIVATE);
    cbSkip.setChecked(prefs.getBoolean(BUNDLE_SKIP_OCR, false));
    cbOcrInBackground.setChecked(prefs.getBoolean(BUNDLE_OCR_IN_BACKGROUND, false));
    if (cbSkipCropping != null) {
      cbSkipCropping.setChecked(prefs.getBoolean(BUNDLE_SKIP_CROPPING, false));
    }
    if (cbSkipEdgeDetection != null) {
      cbSkipEdgeDetection.setChecked(prefs.getBoolean(BUNDLE_SKIP_EDGE_DETECTION, false));
    }
    if (cbAnalysis != null) cbAnalysis.setChecked(prefs.getBoolean(BUNDLE_ANALYSIS_ENABLED, false));
    if (cbExposure != null) {
      cbExposure.setChecked(prefs.getBoolean(BUNDLE_EXPOSURE_COMPENSATION, false));
    }
    if (cbManualFocus != null)
      cbManualFocus.setChecked(prefs.getBoolean(BUNDLE_MANUAL_FOCUS, false));
    if (cbFocusQuality != null) {
      // The setting is only offered while the build-time feature flag is enabled.
      if (de.schliweb.makeacopy.utils.infra.FeatureFlags.isFocusQualityIndicatorEnabled()) {
        cbFocusQuality.setChecked(prefs.getBoolean(BUNDLE_FOCUS_QUALITY_INDICATOR, false));
      } else {
        cbFocusQuality.setVisibility(View.GONE);
      }
    }
    dependencies.run();
    boundState = dialogState();
  }

  /** Puts the dialog's own checkboxes (those that are not part of a panel) into {@code editor}. */
  private SharedPreferences.Editor writeOwnControls(SharedPreferences.Editor editor) {
    return editor
        .putBoolean(BUNDLE_SKIP_OCR, cbSkip.isChecked())
        .putBoolean(BUNDLE_OCR_IN_BACKGROUND, cbOcrInBackground.isChecked())
        .putBoolean(BUNDLE_SKIP_CROPPING, cbSkipCropping != null && cbSkipCropping.isChecked())
        .putBoolean(
            BUNDLE_SKIP_EDGE_DETECTION,
            cbSkipEdgeDetection != null && cbSkipEdgeDetection.isChecked())
        .putBoolean(BUNDLE_ANALYSIS_ENABLED, cbAnalysis != null && cbAnalysis.isChecked())
        .putBoolean(
            BUNDLE_ACCESSIBILITY_MODE, cbAccessibility != null && cbAccessibility.isChecked())
        .putBoolean(ScreenProtection.KEY, cbProtectScreen != null && cbProtectScreen.isChecked())
        .putBoolean(BUNDLE_EXPOSURE_COMPENSATION, cbExposure != null && cbExposure.isChecked())
        .putBoolean(BUNDLE_MANUAL_FOCUS, cbManualFocus != null && cbManualFocus.isChecked())
        .putBoolean(
            BUNDLE_FOCUS_QUALITY_INDICATOR, cbFocusQuality != null && cbFocusQuality.isChecked())
        .putBoolean(
            BUNDLE_LOW_LIGHT_PROMPT, cbLowLightPrompt == null || cbLowLightPrompt.isChecked());
  }

  /**
   * The profile settings the controls show now, edits included, read through a scratch copy so that
   * nothing reaches the saved settings.
   */
  @NonNull
  private SettingsSnapshot dialogState() {
    ProfilePreviewContext scratch = new ProfilePreviewContext(bindContext, null);
    writeOwnControls(mainPreferences(scratch).edit()).apply();
    ocrPanel.apply(scratch);
    exportPanel.apply(scratch);
    libraryPanel.apply(scratch);
    return scratch.capture();
  }

  private void setupProfilePicker(Context ctx, View view) {
    View row = view.findViewById(R.id.row_profile);
    TextView value = view.findViewById(R.id.text_profile_value);
    if (row == null || value == null) return;
    profilePicker =
        new ProfilePicker(
            ctx,
            row,
            value,
            // Only the camera screen may switch: it is the step the profile's Scan and Camera
            // settings belong to
            requestedSection() == Section.SCAN,
            SettingsProfiles.of(ctx),
            confirm.executor,
            BuildConfig.VERSION_NAME,
            new ProfilePicker.Host() {
              @NonNull
              @Override
              public SettingsSnapshot dialogState() {
                return OptionsDialogFragment.this.dialogState();
              }

              @Override
              public void showProfile(@NonNull SettingsSnapshot snapshot) {
                bindControls(new ProfilePreviewContext(ctx, snapshot));
              }

              @Override
              public void showSaved() {
                bindControls(ctx);
              }

              @Override
              public boolean edited() {
                return boundState != null
                    && !OptionsDialogFragment.this.dialogState().equals(boundState);
              }

              @Override
              public void deleteProfile(SettingsProfile profile) {
                setSaving(true);
                confirm.delete(profile, SettingsProfiles.of(ctx));
              }

              @Override
              public void askName(
                  ProfileNameDialogFragment.Purpose purpose,
                  @Nullable String profileId,
                  String initial,
                  List<String> taken) {
                ProfileNameDialogFragment.show(
                    getChildFragmentManager(), purpose, profileId, initial, taken);
              }

              @Override
              public void offerDelete(ProfileDeleteDialogFragment.Offer offer) {
                ProfileDeleteDialogFragment.show(getChildFragmentManager(), offer);
              }
            },
            confirm.profiles);
  }

  @Override
  public void onDestroyView() {
    if (profilePicker != null) profilePicker.destroy();
    profilePicker = null;
    disabledForSave.clear();
    sheet = null;
    controls = null;
    super.onDestroyView();
  }

  @NonNull
  @Override
  public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
    Context ctx = requireContext();
    View view = getLayoutInflater().inflate(R.layout.dialog_options, null);

    // OCR and Export groups: the shared panels, showing both output formats side by side
    ocrPanel = new OcrOptionsPanel(view);
    exportPanel = new ExportOptionsPanel(view);
    java.util.List<de.schliweb.makeacopy.ui.export.session.CompletedScan> openPages =
        new androidx.lifecycle.ViewModelProvider(requireActivity())
            .get(de.schliweb.makeacopy.ui.export.session.ExportSessionViewModel.class)
            .getPages()
            .getValue();
    exportPanel.setPageCount(openPages == null ? 0 : openPages.size());
    libraryPanel = new LibraryOptionsPanel(view);

    cbSkip = view.findViewById(R.id.dialog_checkbox_skip_ocr);
    cbOcrInBackground = view.findViewById(R.id.dialog_checkbox_ocr_in_background);
    cbSkipCropping = view.findViewById(R.id.dialog_checkbox_skip_cropping);
    cbSkipEdgeDetection = view.findViewById(R.id.dialog_checkbox_skip_edge_detection);
    cbAnalysis = view.findViewById(R.id.dialog_checkbox_analysis_enabled);
    cbAccessibility = view.findViewById(R.id.dialog_checkbox_accessibility_mode);
    cbProtectScreen = view.findViewById(R.id.dialog_checkbox_protect_screen);
    cbExposure = view.findViewById(R.id.dialog_checkbox_exposure_compensation);
    cbManualFocus = view.findViewById(R.id.dialog_checkbox_manual_focus);
    cbFocusQuality = view.findViewById(R.id.dialog_checkbox_focus_quality);
    cbLowLightPrompt = view.findViewById(R.id.dialog_checkbox_low_light_prompt);
    // Auto‑Capture/Auto‑Torch options removed to keep it simple

    SharedPreferences prefs = ctx.getSharedPreferences("export_options", Context.MODE_PRIVATE);
    boolean scanGroupShown = requestedSection() == Section.SCAN;
    dependencies =
        () ->
            applyDependencies(
                scanGroupShown,
                cbSkip,
                cbOcrInBackground,
                cbSkipCropping,
                cbSkipEdgeDetection,
                ocrPanel,
                exportPanel);
    bindControls(ctx);
    ocrPanel.setLanguageChoiceVisible(requestedSection() != Section.OCR);
    libraryPanel.bind(ctx);
    if (cbLowLightPrompt != null) {
      cbLowLightPrompt.setChecked(prefs.getBoolean(BUNDLE_LOW_LIGHT_PROMPT, true));
    }
    if (cbAccessibility != null) {
      cbAccessibility.setChecked(prefs.getBoolean(BUNDLE_ACCESSIBILITY_MODE, false));
    }
    if (cbProtectScreen != null) cbProtectScreen.setChecked(ScreenProtection.isEnabled(ctx));
    String shown = savedInstanceState != null ? savedInstanceState.getString(SAVED_SHOWN) : null;
    if (shown != null) {
      // The system fills the controls again with what they showed. Bind them to the same profile
      // first, or Confirm would write its settings over those of the active one.
      if (savedInstanceState.getBoolean(SAVED_PREVIEW)) {
        bindControls(new ProfilePreviewContext(ctx, SettingsSnapshot.fromJson(shown)));
      }
      ocrPanel.restorePickedLanguage(ctx, savedInstanceState.getString(STATE_OCR_LANGUAGE));
      boundState = SettingsSnapshot.fromJson(savedInstanceState.getString(SAVED_BOUND));
      if (cbAccessibility != null) {
        cbAccessibility.setChecked(savedInstanceState.getBoolean(SAVED_ACCESSIBILITY));
      }
      if (cbProtectScreen != null) {
        cbProtectScreen.setChecked(savedInstanceState.getBoolean(SAVED_PROTECT_SCREEN));
      }
    }

    cbSkip.setOnCheckedChangeListener((b, checked) -> dependencies.run());
    cbSkipCropping.setOnCheckedChangeListener((b, checked) -> dependencies.run());
    setupGroups(view, savedInstanceState);

    // App language row: shows the current choice and opens the picker
    View languageRow = view.findViewById(R.id.row_app_language);
    TextView languageValue = view.findViewById(R.id.text_app_language_value);
    if (languageRow != null && languageValue != null) {
      List<String> tags = AppLanguage.supportedTags(ctx);
      String current = AppLanguage.currentTag(tags);
      languageValue.setText(
          current.isEmpty()
              ? getString(R.string.app_language_system_default)
              : AppLanguage.displayName(current));
      languageRow.setOnClickListener(v -> showLanguagePicker(ctx, tags, current));
    }

    view.findViewById(R.id.row_help).setOnClickListener(v -> DocumentActivity.showHelp(ctx));
    view.findViewById(R.id.row_privacy_policy)
        .setOnClickListener(v -> DocumentActivity.showPrivacyPolicy(ctx));
    view.findViewById(R.id.row_licenses)
        .setOnClickListener(v -> DocumentActivity.showLicenses(ctx));

    setupProfilePicker(ctx, view);

    // Wire up the Share Logs button placed under the options
    View shareBtn = view.findViewById(R.id.button_share_logs);
    if (shareBtn != null) {
      shareBtn.setOnClickListener(v -> shareLogs(ctx));
    }

    controls = view;
    sheet =
        DialogUtils.createOptionsBottomSheet(
            ctx, getString(R.string.btn_options), view, this::confirm);
    setSaving(confirm.isPending());
    return sheet.dialog();
  }

  private static SharedPreferences mainPreferences(Context context) {
    return context.getSharedPreferences(SettingsCatalog.PREFS_MAIN, Context.MODE_PRIVATE);
  }

  private void confirm() {
    if (confirm.isPending()) return;

    Context context = requireContext();
    SettingsProfiles.Edits changes =
        profilePicker != null
            ? profilePicker.changesToConfirm()
            : new SettingsProfiles.Edits(null, Map.of(), Map.of());
    ProfilePreviewContext scratch = new ProfilePreviewContext(bindContext, null);
    SharedPreferences preferences = mainPreferences(scratch);
    writeOwnControls(preferences.edit()).apply();
    OcrOptionsPanel.Choice ocrChoice = ocrPanel.apply(scratch);
    Bundle exportResult = exportPanel.apply(scratch);
    libraryPanel.apply(scratch);

    setSaving(true);
    confirm.submit(
        new OptionsConfirmViewModel.Selection(
            changes,
            scratch.changesFrom(context),
            cameraResult(preferences),
            exportResult,
            BackgroundOcr.language(context),
            ocrChoice.language() != null),
        SettingsProfiles.of(context),
        file -> context.getSharedPreferences(file, Context.MODE_PRIVATE));
  }

  private static Bundle cameraResult(SharedPreferences preferences) {
    Bundle cameraResult = new Bundle();
    for (String key :
        new String[] {
          BUNDLE_SKIP_OCR,
          BUNDLE_SKIP_CROPPING,
          BUNDLE_SKIP_EDGE_DETECTION,
          BUNDLE_ANALYSIS_ENABLED,
          BUNDLE_ACCESSIBILITY_MODE,
          BUNDLE_EXPOSURE_COMPENSATION,
          BUNDLE_MANUAL_FOCUS,
          BUNDLE_FOCUS_QUALITY_INDICATOR
        }) {
      cameraResult.putBoolean(key, preferences.getBoolean(key, false));
    }
    return cameraResult;
  }

  private void setSaving(boolean saving) {
    setCancelable(!saving);
    sheet.confirm().setEnabled(!saving);
    sheet.cancel().setEnabled(!saving);
    if (saving) {
      disableForSave(controls);
    } else {
      disabledForSave.forEach(view -> view.setEnabled(true));
      disabledForSave.clear();
    }
  }

  private void disableForSave(View view) {
    if (view.isEnabled()) {
      disabledForSave.add(view);
      view.setEnabled(false);
    }
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) {
        disableForSave(group.getChildAt(i));
      }
    }
  }

  private void onConfirmResult(@Nullable OptionsConfirmViewModel.Result result) {
    if (result == null || sheet == null) return;
    confirm.consumeResult();
    if (result.error() != null) {
      setSaving(false);
      Log.w(FRAGMENT_TAG, "Could not save profile changes", result.error());
      Toast.makeText(requireContext(), R.string.settings_profile_error_confirm, Toast.LENGTH_LONG)
          .show();
      return;
    }

    OptionsConfirmViewModel.Selection selection = result.selection();
    publishOptions(
        selection.cameraResult(),
        selection.exportResult(),
        selection.ocrLanguagePicked()
            || !BackgroundOcr.language(requireContext()).equals(selection.previousOcrLanguage()));
  }

  private void onDeleteResult(@Nullable OptionsConfirmViewModel.Deletion result) {
    if (result == null || sheet == null) return;
    confirm.deletion.setValue(null);
    if (result.error() != null) {
      setSaving(false);
      Log.w(FRAGMENT_TAG, "Could not delete profile", result.error());
      Toast.makeText(
              requireContext(),
              getString(R.string.settings_profile_error_delete, result.profile().name()),
              Toast.LENGTH_LONG)
          .show();
    } else if (result.activated()) {
      Context context = requireContext();
      bindControls(context);
      publishOptions(
          cameraResult(mainPreferences(context)),
          exportPanel.apply(new ProfilePreviewContext(context, null)),
          true);
    } else {
      setSaving(false);
      if (profilePicker != null) profilePicker.deleted(result.profile().id());
    }
  }

  private void publishOptions(Bundle cameraResult, Bundle exportResult, boolean updateOcr) {
    ScreenProtection.apply(getActivity());
    if (updateOcr) {
      new ViewModelProvider(requireActivity())
          .get(de.schliweb.makeacopy.ui.ocr.OCRViewModel.class)
          .setLanguage(BackgroundOcr.language(requireContext()));
    }
    getParentFragmentManager().setFragmentResult(REQUEST_KEY, cameraResult);
    getParentFragmentManager().setFragmentResult(ExportOptionsPanel.REQUEST_KEY, exportResult);
    dismiss();
  }
}
