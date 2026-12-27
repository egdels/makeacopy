/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.export;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.ViewCompat;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.navigation.NavOptions;
import androidx.navigation.Navigation;
import dagger.hilt.android.AndroidEntryPoint;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.data.library.ScansRepository;
import de.schliweb.makeacopy.databinding.FragmentExportBinding;
import de.schliweb.makeacopy.ui.camera.CameraViewModel;
import de.schliweb.makeacopy.ui.crop.CropViewModel;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import de.schliweb.makeacopy.ui.ocr.OCRViewModel;
import de.schliweb.makeacopy.ui.options.OptionsDialogFragment;
import de.schliweb.makeacopy.utils.export.*;
import de.schliweb.makeacopy.utils.export.jpeg.JpegExportOptions;
import de.schliweb.makeacopy.utils.export.jpeg.JpegExporter;
import de.schliweb.makeacopy.utils.image.*;
import de.schliweb.makeacopy.utils.infra.FeatureFlags;
import de.schliweb.makeacopy.utils.infra.FileUtils;
import de.schliweb.makeacopy.utils.infra.LogSafe;
import de.schliweb.makeacopy.utils.infra.SessionIds;
import de.schliweb.makeacopy.utils.ocr.*;
import de.schliweb.makeacopy.utils.ui.A11yUtils;
import de.schliweb.makeacopy.utils.ui.DialogUtils;
import de.schliweb.makeacopy.utils.ui.HapticsUtils;
import de.schliweb.makeacopy.utils.ui.TransitionUtils;
import de.schliweb.makeacopy.utils.ui.UIUtils;
import de.schliweb.makeacopy.utils.ui.ViewSizeUtils;
import java.io.File;
import java.io.OutputStream;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.inject.Inject;

/**
 * ExportFragment is a UI component that extends Fragment and facilitates exporting scanned or
 * captured documents in various formats such as PDF or TXT. It integrates with ViewModel classes to
 * manage and interact with export logic, OCR text, and camera functionalities.
 *
 * <p>Fields: - TAG: A string tag used for logging. - binding: Represents view binding used for
 * interacting with the fragment's layout. - exportViewModel: Manages the state and logic related to
 * exporting documents. - cropViewModel: Handles the cropping functionality of the document. -
 * ocrViewModel: Manages Optical Character Recognition (OCR) results and data. - cameraViewModel:
 * Manages camera operations and captures. - createDocumentLauncher: ActivityResultLauncher for
 * creating a document. - createTxtDocumentLauncher: ActivityResultLauncher for creating TXT files.
 * - lastExportedDocumentUri: The URI of the last exported document for reference. -
 * lastExportedPdfName: The name of the last exported PDF document.
 *
 * <p>Methods: - onCreateView: Inflates the fragment's layout, initializes ViewModels, sets up event
 * listeners, and manages shared preferences. - checkDocumentReady: Validates if the document is
 * ready for export. - performExport: Executes the export operation based on the specified
 * configurations. - selectFileLocation: Opens the file chooser to select the export file location.
 * - launchTxtFileCreation: Launches the dialog for creating a TXT file. - exportOcrTextToTxt:
 * Exports OCR text data to a specified TXT file. - shareDocument: Facilitates sharing the exported
 * document. - onDestroyView: Handles cleanup tasks when the fragment's view is destroyed. -
 * getOcrTextFromState: Retrieves the OCR text content from the application state. -
 * getOcrWordsFromState: Retrieves a list of recognized OCR words from the application state.
 */
@AndroidEntryPoint
public class ExportFragment extends Fragment {

  @Override
  public void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    // Enter/return only: "New"/"Add page" navigate to the camera screen (SurfaceView preview),
    // which must not be animated by view transitions.
    TransitionUtils.applySharedAxisXEnterReturnOnly(this);
  }

  @Inject ScansRepository scansRepository;
  @Inject javax.inject.Provider<OCRHelper> ocrHelperProvider;
  private static final String TAG = "ExportFragment";
  // Main thread handler for safe UI updates
  private final android.os.Handler mainHandler =
      new android.os.Handler(android.os.Looper.getMainLooper());
  // Track last pages count to avoid repetitive announcements
  private int lastPagesCount = -1;
  // When Include OCR Text is selected, delay the library assignment snackbar
  // until the TXT file has been successfully saved.
  private boolean deferAssignUntilTxt = false;
  private FragmentExportBinding binding;
  private ExportViewModel exportViewModel;
  private CropViewModel cropViewModel;
  private OCRViewModel ocrViewModel;
  private CameraViewModel cameraViewModel;
  // Multipage session (v1 increment)
  private de.schliweb.makeacopy.ui.export.session.ExportSessionViewModel exportSessionViewModel;
  private int activeSessionPageIndex = -1;
  private Bitmap lastFreshMultipagePreviewBitmap;
  private String lastFreshMultipagePageId;
  private final ExecutorService previewExecutor = Executors.newSingleThreadExecutor();

  // Session 3: serializes all DocumentSession persistence I/O (sync/restore/discard) so writes
  // stay ordered and off the main thread.
  // One for the whole app: the export screen is rebuilt for every scan, and an executor per
  // instance was never shut down. A shared one also keeps the session writes of two screens in
  // order.
  private static final ExecutorService documentSessionExecutor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "document-session");
            t.setDaemon(true);
            return t;
          });
  private int previewRenderGeneration = 0;
  // Multipage: guards against stale results when the user quickly selects several pages while
  // page bitmaps are decoded off the main thread.
  private int previewPageLoadGeneration = 0;

  /**
   * Loads the preview bitmap for the given session page off the main thread and delivers the result
   * back on the UI thread. Decoding multi-page bitmaps from disk (plus rotation) is expensive and
   * previously blocked the main thread, causing long delays until the preview appeared. A
   * generation counter ensures only the most recent request wins when the user switches pages
   * quickly.
   *
   * @param page the session page whose preview should be loaded; no-op when null
   * @param onLoaded callback invoked on the main thread with the decoded bitmap (never null)
   */
  private void loadPageIntoPreviewAsync(
      CompletedScan page, java.util.function.Consumer<Bitmap> onLoaded) {
    if (page == null) return;
    int[] sz =
        ViewSizeUtils.sizeOrDefault(binding != null ? binding.documentPreview : null, 2048, 2048);
    final int reqW = sz[0];
    final int reqH = sz[1];
    final int generation = ++previewPageLoadGeneration;
    // Fast path: show the small thumbnail immediately as a placeholder so the preview reacts
    // instantly to a filmstrip selection; the fully decoded and processed bitmap replaces it
    // as soon as it is ready. Skipped when the page bitmap is already in memory.
    if (page.inMemoryBitmap() == null && page.thumbPath() != null) {
      previewExecutor.execute(
          () -> {
            Bitmap quick = BitmapUtils.loadQuickThumbBitmapForCompletedScan(page, 512, 512);
            if (quick == null) return;
            mainHandler.post(
                () -> {
                  if (!isAdded() || binding == null || generation != previewPageLoadGeneration)
                    return;
                  binding.documentPreview.setImageBitmap(quick);
                  binding.documentPreview.setVisibility(View.VISIBLE);
                });
          });
    }
    previewExecutor.execute(
        () -> {
          Bitmap bmp = BitmapUtils.loadPreviewBitmapForCompletedScan(page, reqW, reqH);
          // A persisted page is stored upright, and its in-memory bitmap (if kept) shows the same
          // page: an unrotated preview is page.jpg, and its cleaned version may come from the
          // page's preview cache.
          if (bmp != null && page.rotationDeg() % 360 == 0) {
            de.schliweb.makeacopy.utils.image.CleanedPreviewCache.associate(bmp, page);
          }
          mainHandler.post(
              () -> {
                if (!isAdded()
                    || binding == null
                    || generation != previewPageLoadGeneration
                    || bmp == null) return;
                onLoaded.accept(bmp);
              });
        });
  }

  /**
   * A BroadcastReceiver to handle updates from OCR processing jobs. This receiver listens for
   * broadcasts containing information about the OCR processing status and updates the session data
   * accordingly.
   *
   * <p>The receiver performs the following tasks: - Extracts the associated page ID and success
   * status from the received Intent. - If the processing was successful, updates the session data
   * using the OCR result. - If the processing failed, displays a user notification indicating the
   * failure.
   *
   * <p>It expects the following extras in the received Intent: - {@link
   * de.schliweb.makeacopy.jobs.OcrBackgroundJobs#EXTRA_PAGE_ID}: A String representing the ID of
   * the page that was processed. This is used to associate the OCR result with the correct session.
   * - {@link de.schliweb.makeacopy.jobs.OcrBackgroundJobs#EXTRA_SUCCESS}: A boolean indicating
   * whether the OCR processing was successful.
   *
   * <p>In case of any exceptions during the session update, a warning message is logged.
   */
  private final android.content.BroadcastReceiver ocrUpdateReceiver =
      new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, android.content.Intent intent) {
          if (intent == null) return;
          String id =
              intent.getStringExtra(de.schliweb.makeacopy.jobs.OcrBackgroundJobs.EXTRA_PAGE_ID);
          boolean success =
              intent.getBooleanExtra(
                  de.schliweb.makeacopy.jobs.OcrBackgroundJobs.EXTRA_SUCCESS, false);
          if (id == null) return;
          boolean batchActive = ocrBatchController != null && ocrBatchController.isRunning();
          // OCR in the background reports through the page badge, not through toasts; a failure
          // is only worth a toast while the page is still part of the document.
          boolean background = exportSessionViewModel.isBackgroundOcrPending(id);
          exportSessionViewModel.backgroundOcrDone(id);
          if (success) {
            // The page's files now hold a newer result than the scan flow's in-memory state.
            exportSessionViewModel.markOcrStateReplaced(id);
            try {
              SessionOcrUpdater.applyOcrResultToSession(
                  requireContext(), exportSessionViewModel, id, !background);
            } catch (Exception e) {
              Log.w(TAG, "Failed to update session after OCR job", e);
            }
            if (background) refreshOcrBadges();
          } else if (background && !exportSessionViewModel.contains(id)) {
            // The page was removed while its OCR ran: nothing to report
          } else if (!batchActive) {
            UIUtils.showToast(
                requireContext(), getString(R.string.ocr_processing_failed), Toast.LENGTH_SHORT);
          }
          // Drive the batch (if any): the controller starts the next page after each completion.
          if (ocrBatchController != null) {
            ocrBatchController.onOcrJobFinished(id, success);
          }
          ocrJobsAwaitingResult.remove(id);
          exportOcrWait.onJobFinished(id);
        }
      };

  // Document-wide OCR batch coordination (Session 2). The controller reuses the existing
  // per-page OCR pipeline; completion is driven by the ACTION_OCR_UPDATED broadcast above.
  private de.schliweb.makeacopy.jobs.OcrBatchController ocrBatchController;
  private androidx.appcompat.app.AlertDialog ocrBatchProgressDialog;
  private com.google.android.material.progressindicator.LinearProgressIndicator ocrBatchProgressBar;
  private android.widget.TextView ocrBatchProgressLabel;

  // An export waits for OCR jobs still running for pages of the document (OcrExportWait).
  // Jobs started here stay in ocrJobsAwaitingResult until their result reached the session, so
  // the export cannot slip in between the job ending and the session being updated.
  private final OcrExportWait exportOcrWait = new OcrExportWait();
  private final java.util.Set<String> ocrJobsAwaitingResult = new java.util.HashSet<>();
  private androidx.appcompat.app.AlertDialog exportOcrWaitDialog;

  private de.schliweb.makeacopy.ui.export.session.ExportPagesAdapter pagesAdapter;
  private ActivityResultLauncher<String> createDocumentLauncher;
  private ActivityResultLauncher<String> createTxtDocumentLauncher;
  private ActivityResultLauncher<String> createJpegDocumentLauncher;
  private ActivityResultLauncher<String> createZipDocumentLauncher;

  private static class CreateDocumentWithInitialUri extends ActivityResultContracts.CreateDocument {
    public CreateDocumentWithInitialUri(@NonNull String mimeType) {
      super(mimeType);
    }

    @NonNull
    @Override
    public android.content.Intent createIntent(@NonNull Context context, @NonNull String input) {
      android.content.Intent intent = super.createIntent(context, input);
      // Restore last export folder location if available.
      // EXTRA_INITIAL_URI is only a hint — OEM pickers may ignore it.
      String lastExportUri = ExportPrefsHelper.getLastExportUri(context);
      if (lastExportUri != null) {
        try {
          Uri initialUri = Uri.parse(lastExportUri);
          intent.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, initialUri);
        } catch (Exception e) {
          Log.w("ExportFragment", "Ignoring invalid last export URI", e);
        }
      }
      return intent;
    }
  }

  // URI of the last exported document for sharing
  private Uri lastExportedDocumentUri;
  private String lastExportedPdfName;
  // Tracks whether the current export was triggered via Inbox Mode (for auto-new-scan)
  private boolean inboxExportInProgress = false;
  // Library assignment helper: remember last indexed scan id (only when feature flag is on)
  private boolean ocrReceiverRegistered = false;

  /**
   * Posts a runnable to the main thread only if the Fragment is still added and the view binding
   * exists. If called on the main thread, runs immediately; otherwise posts to main.
   */
  private void postToUiSafe(@NonNull Runnable action) {
    if (!isAdded() || binding == null) return;
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
      action.run();
    } else {
      mainHandler.post(
          () -> {
            if (!isAdded() || binding == null) return;
            action.run();
          });
    }
  }

  /**
   * Renders the preview image based on user-selected options such as grayscale, black-and-white, or
   * JPEG BW mode. This method fetches user preferences for export options, processes the provided
   * bitmap accordingly, and updates the preview image in the user interface.
   *
   * @param source The source bitmap image to be processed and displayed in the preview.
   */
  private void renderPreview(Bitmap source) {
    if (binding == null || source == null) return;
    Context ctx = getContext();
    if (ctx == null) return;
    Context appContext = ctx.getApplicationContext();
    final int generation = ++previewRenderGeneration;
    previewExecutor.execute(
        () -> {
          Bitmap out = BitmapUtils.processForPreview(source, appContext);
          mainHandler.post(
              () -> {
                if (!isAdded() || binding == null || generation != previewRenderGeneration) return;
                binding.documentPreview.setImageBitmap(out);
                binding.documentPreview.setVisibility(View.VISIBLE);
                updateEditCropOverlayVisibility();
                updatePreviewOcrBadge();
              });
        });
  }

  /**
   * Updates the OCR badge overlay shown on top of the document preview, mirroring the per-page OCR
   * indicator used in the filmstrip ({@link
   * de.schliweb.makeacopy.ui.export.session.ExportPagesAdapter}).
   *
   * <p>Behavior:
   *
   * <ul>
   *   <li>Hidden when the preview is not visible or no active page can be determined.
   *   <li>Shows {@code [OCR]} on a green background when the active page has an existing OCR text
   *       file on disk.
   *   <li>Shows {@code [⚠]} on an orange background when OCR is missing.
   * </ul>
   *
   * <p>Tapping the badge opens the same OCR options as the filmstrip badge via {@link
   * #showOcrBatchOptions(int)}: OCR of this page (or selected/all pages), the OCR language and,
   * when the page has OCR words, the Review of its text.
   */
  /** Redraws the preview badge and the filmstrip badges, e.g. when a background OCR ended. */
  private void refreshOcrBadges() {
    updatePreviewOcrBadge();
    if (pagesAdapter != null) pagesAdapter.notifyDataSetChanged();
  }

  private void updatePreviewOcrBadge() {
    if (binding == null || binding.previewOcrBadge == null) return;
    android.widget.TextView badge = binding.previewOcrBadge;
    try {
      // Hide while no preview image is shown.
      if (binding.documentPreview == null
          || binding.documentPreview.getVisibility() != View.VISIBLE) {
        badge.setVisibility(View.GONE);
        badge.setOnClickListener(null);
        return;
      }
      List<CompletedScan> pages =
          (exportSessionViewModel != null) ? exportSessionViewModel.getPages().getValue() : null;
      // Resolve the active page like the edit entry points do (multi-page pages restored from
      // disk have a freshly decoded preview bitmap, so the in-memory identity lookup alone
      // would fail): filmstrip selection first, then bitmap identity, then single-page fallback.
      int idx = activeSessionPageIndex;
      int n = (pages == null) ? 0 : pages.size();
      if (idx < 0 || idx >= n) idx = findActivePageIndex();
      if ((idx < 0 || idx >= n) && n == 1) idx = 0;
      // Single-page hot workflow without session entry: no badge to show.
      if (idx < 0 || pages == null || idx >= pages.size()) {
        badge.setVisibility(View.GONE);
        badge.setOnClickListener(null);
        return;
      }
      CompletedScan s = pages.get(idx);
      if (s == null) {
        badge.setVisibility(View.GONE);
        badge.setOnClickListener(null);
        return;
      }
      String ocrPath = s.ocrTextPath();
      boolean hasOcr = false;
      if (ocrPath != null) {
        try {
          File f = new File(ocrPath);
          hasOcr = f.exists() && f.isFile();
        } catch (Throwable ignore) {
          // Best-effort; failure is non-critical
        }
      }
      if (hasOcr) {
        badge.setText("[OCR]");
        badge.setBackgroundColor(0x8032CD32); // semi green
      } else if (exportSessionViewModel.isBackgroundOcrPending(s.id())) {
        badge.setText("[\u2026]"); // OCR in the background still runs
        badge.setBackgroundColor(0x80808080); // semi gray
      } else {
        badge.setText("[\u26A0]");
        badge.setBackgroundColor(0x80FFA500); // semi orange
      }
      final int pos = idx;
      badge.setOnClickListener(v -> showOcrBatchOptions(pos));
      badge.setVisibility(View.VISIBLE);
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
      badge.setVisibility(View.GONE);
      badge.setOnClickListener(null);
    }
  }

  /**
   * Toggles the visibility of the Re-Edit overlay (FR #72) on the document preview.
   *
   * <p>The overlay is shown when:
   *
   * <ul>
   *   <li>the document preview is currently visible,
   *   <li>the {@link CropViewModel} holds the previously accepted trapezoid corners, and
   *   <li>the original image source (path or URI) for the active page is still reachable via {@link
   *       CameraViewModel}.
   * </ul>
   *
   * In V1 this effectively limits Re-Edit to the freshly captured / imported single-page workflow.
   * Multi-page Re-Edit per page is tracked as a follow-up issue.
   */
  private void updateEditCropOverlayVisibility() {
    if (binding == null || binding.buttonEditCrop == null) return;
    boolean show = false;
    try {
      if (cropViewModel != null
          && cameraViewModel != null
          && binding.documentPreview.getVisibility() == View.VISIBLE) {
        boolean hasCorners = cropViewModel.getLastAcceptedCornersOriginal().getValue() != null;
        String path =
            cameraViewModel.getImagePath() != null
                ? cameraViewModel.getImagePath().getValue()
                : null;
        Uri u =
            cameraViewModel.getImageUri() != null ? cameraViewModel.getImageUri().getValue() : null;
        boolean hasOriginal = (path != null && !path.isEmpty()) || u != null;
        show = hasCorners && hasOriginal && isActivePageReEditable();
        // Session 3: any persisted page (page.jpg on disk) is editable via the persisted-page
        // edit path, regardless of whether the original capture is still reachable.
        if (!show) {
          CompletedScan active = getActivePageForEdit();
          show = active != null && active.filePath() != null;
        }
      }
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
    binding.buttonEditCrop.setVisibility(show ? View.VISIBLE : View.GONE);
  }

  /**
   * FR #72 V1: Re-Edit is only possible for the page whose original capture is still tracked by
   * {@link CameraViewModel} — that is effectively the most recently captured/imported page (its
   * {@code inMemoryBitmap} is the very last entry in the session pages list). For any other page we
   * have neither the original source path nor the persisted corners, so editing it would re- crop
   * the wrong source. We therefore only enable Re-Edit when the currently previewed bitmap matches
   * the last entry in the session, or when there is only one page (no filmstrip).
   *
   * <p>FR #72 multi-page (sibling helper {@link #findActivePageIndex()}): the index lookup below
   * locates the active page even when it is not the last one, used by the Re-Edit confirm path to
   * update the correct session slot.
   */

  /**
   * FR #72 multi-page: returns the index in {@code ExportSessionViewModel.pages} whose {@code
   * inMemoryBitmap()} matches the currently previewed bitmap. Returns {@code -1} when unknown (no
   * session, no preview, or no match — e.g. single-page hot workflow with no session entry yet, in
   * which case the legacy "page 0" fallback is appropriate).
   */
  private int findActivePageIndex() {
    try {
      if (exportSessionViewModel == null || exportViewModel == null) return -1;
      List<CompletedScan> pages = exportSessionViewModel.getPages().getValue();
      if (pages == null || pages.isEmpty()) return -1;
      Bitmap curPreview = exportViewModel.getDocumentBitmap().getValue();
      if (curPreview == null) return -1;
      for (int i = 0; i < pages.size(); i++) {
        CompletedScan s = pages.get(i);
        if (s != null && s.inMemoryBitmap() == curPreview) return i;
      }
      return -1;
    } catch (Throwable ignore) {
      return -1;
    }
  }

  private boolean isActivePageReEditable() {
    // FR #72 V1.3: in the single-page workflow, updateEditCropOverlayVisibility() already requires
    // persisted corners and a reachable original source, so bitmap identity must not decide
    // editability. Preview/rotation/filter paths may legitimately create a new Bitmap instance. In
    // multi-page workflows, keep the strict identity check so selecting another filmstrip page
    // hides
    // the Edit overlay.
    try {
      if (exportViewModel == null || cropViewModel == null) return false;
      Bitmap cur = exportViewModel.getDocumentBitmap().getValue();
      if (cur == null) return false;
      int n = 0;
      if (exportSessionViewModel != null) {
        List<CompletedScan> pages = exportSessionViewModel.getPages().getValue();
        n = (pages == null) ? 0 : pages.size();
      }
      if (n <= 1) return true;
      if (activeSessionPageIndex < 0 || activeSessionPageIndex >= n) return false;
      if (lastFreshMultipagePageId == null) return false;
      List<CompletedScan> pages = exportSessionViewModel.getPages().getValue();
      if (pages == null || activeSessionPageIndex >= pages.size()) return false;
      CompletedScan activePage = pages.get(activeSessionPageIndex);
      if (activePage == null || !lastFreshMultipagePageId.equals(activePage.id())) return false;
      Bitmap fresh = cropViewModel.getLastFreshPageBitmap();
      if (fresh != null) return cur == fresh;
      return false;
    } catch (Throwable ignore) {
      return false;
    }
  }

  private void renderPreviewFromCurrent() {
    if (exportViewModel == null) return;
    Bitmap cur = exportViewModel.getDocumentBitmap().getValue();
    if (cur != null) renderPreview(cur);
  }

  /**
   * Creates and initializes the view hierarchy associated with this fragment: view models, the page
   * filmstrip, document launchers, buttons and observers.
   */
  @Override
  public View onCreateView(
      @NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
    binding = FragmentExportBinding.inflate(inflater, container, false);
    View root = binding.getRoot();

    Context context = requireContext();
    ExportPrefsHelper.getPrefs(context);

    // ViewModel
    exportViewModel = new ViewModelProvider(this).get(ExportViewModel.class);
    exportViewModel.setIncludeOcr(ExportPrefsHelper.isIncludeOcr(context));
    exportViewModel.setConvertToGrayscale(ExportPrefsHelper.isGrayscaleFromPdfMode(context));
    setupExportFormatToggle(ExportPrefsHelper.isExportAsJpeg(context));

    // Include OCR option is now managed solely via the shared options dialog.
    // Keep the inline checkbox hidden and do not alter its visibility here.

    // Observe exporting state and progress to update progress bar (delegated)
    ExportUiBindings.bindExportProgress(binding, getViewLifecycleOwner(), exportViewModel);

    // Back button: navigate to OCR (if not skipping OCR) or Crop (if skipping OCR)
    View backBtn = root.findViewById(R.id.button_back);
    if (backBtn != null) {
      // Delegate to the same back handling as system Back to ensure identical behavior
      backBtn.setOnClickListener(
          v -> requireActivity().getOnBackPressedDispatcher().onBackPressed());
    }

    cropViewModel = new ViewModelProvider(requireActivity()).get(CropViewModel.class);
    ocrViewModel = new ViewModelProvider(requireActivity()).get(OCRViewModel.class);
    cameraViewModel = new ViewModelProvider(requireActivity()).get(CameraViewModel.class);

    ensureBitmapWhenArrivingDirectly();
    setupEditCropButton();

    // Multipage session setup (v1 increment) - use Activity scope so it survives navigation
    exportSessionViewModel =
        new ViewModelProvider(requireActivity())
            .get(de.schliweb.makeacopy.ui.export.session.ExportSessionViewModel.class);
    setupPagesFilmstrip();
    exportSessionViewModel.getPages().observe(getViewLifecycleOwner(), this::onPagesChanged);
    seedOrAppendCurrentPage(context);

    binding.buttonAddPage.setOnClickListener(v -> openCompletedScansPicker());
    binding.buttonClearPages.setOnClickListener(v -> confirmClearPages());
    binding.buttonLibraryActions.setOnClickListener(
        v -> {
          try {
            Navigation.findNavController(requireView()).navigate(R.id.navigation_scans_library);
          } catch (IllegalArgumentException | IllegalStateException ex) {
            Log.w(TAG, "Navigation to library failed", ex);
          }
        });

    registerDocumentLaunchers();

    // Listen for results from CompletedScansPickerFragment
    getParentFragmentManager()
        .setFragmentResultListener(
            de.schliweb.makeacopy.ui.export.picker.CompletedScansPickerFragment.RESULT_KEY,
            getViewLifecycleOwner(),
            (requestKey, bundle) ->
                addPickedScans(
                    bundle.getStringArrayList(
                        de.schliweb.makeacopy.ui.export.picker.CompletedScansPickerFragment
                            .RESULT_IDS)));

    // Back-Handling
    requireActivity()
        .getOnBackPressedDispatcher()
        .addCallback(
            getViewLifecycleOwner(),
            new OnBackPressedCallback(true) {
              @Override
              public void handleOnBackPressed() {
                onBackRequested();
              }
            });

    exportViewModel.getText().observe(getViewLifecycleOwner(), binding.textExport::setText);

    // No inline option listeners: options are managed exclusively via the shared options dialog.
    binding.buttonExport.setOnClickListener(v -> onExportClicked());
    // Options button opens the export options dialog without starting export
    binding.buttonOptions.setOnClickListener(v -> openExportOptions());
    binding.buttonAddScan.setOnClickListener(
        v -> {
          Context ctx = getContext();
          if (ctx != null) ExportPrefsHelper.setPendingAddPage(ctx);
          resetCaptureState();
          navigateToCamera(requireView());
        });
    binding.buttonShareSmall.setOnClickListener(v -> shareDocument());

    ViewCompat.setOnApplyWindowInsetsListener(
        root,
        (v, insets) -> {
          UIUtils.adjustTextViewTopMarginForStatusBar(binding.textExport, 8);
          UIUtils.applyBottomBarInsets(binding.exportOptionsGroup);
          return insets;
        });

    exportViewModel
        .isDocumentReady()
        .observe(
            getViewLifecycleOwner(),
            ready -> {
              binding.buttonExport.setEnabled(ready);
              setShareButtonsEnabled(false); // erst nach Export aktiv
              binding.textExport.setText(
                  ready
                      ? R.string.document_ready_for_export
                      : R.string.no_document_ready_process_ocr_first);
            });

    exportViewModel
        .getDocumentBitmap()
        .observe(
            getViewLifecycleOwner(),
            bitmap -> {
              if (bitmap != null) {
                markSinglePageBitmapFreshForReEdit(bitmap);
                renderPreview(bitmap);
              } else {
                binding.documentPreview.setVisibility(View.INVISIBLE);
                updatePreviewOcrBadge();
              }
            });

    // No inline PDF preset UI setup: presets are chosen in the dialog and stored in
    // SharedPreferences.

    checkDocumentReady();

    return root;
  }

  /**
   * Inline export format selector (PDF | JPEG): mirrors the persisted preference and updates it
   * immediately so the Save button uses the visible selection.
   */
  private void setupExportFormatToggle(boolean exportAsJpeg) {
    exportViewModel.setExportFormat(exportAsJpeg ? "JPEG" : "PDF");
    binding.exportFormatToggle.check(exportAsJpeg ? R.id.format_jpeg : R.id.format_pdf);
    binding.exportFormatToggle.addOnButtonCheckedListener(
        (group, checkedId, isChecked) -> {
          if (!isChecked) return;
          boolean jpegSelected = checkedId == R.id.format_jpeg;
          Context c = getContext();
          if (c == null || ExportPrefsHelper.isExportAsJpeg(c) == jpegSelected) return;
          ExportPrefsHelper.setExportAsJpeg(c, jpegSelected);
          exportViewModel.setExportFormat(jpegSelected ? "JPEG" : "PDF");
          renderPreviewFromCurrent();
        });
  }

  /** Ensure we have a bitmap if arriving here directly (skipping Crop/OCR). */
  private void ensureBitmapWhenArrivingDirectly() {
    if (cropViewModel.getImageBitmap().getValue() != null) return;
    Context ctx = getContext();
    if (ctx == null) return;
    Bitmap bmp = ImageLoader.decode(ctx, capturedImagePath(), capturedImageUri());
    if (bmp != null) cropViewModel.setImageBitmap(bmp);
  }

  private String capturedImagePath() {
    return cameraViewModel.getImagePath() != null
        ? cameraViewModel.getImagePath().getValue()
        : null;
  }

  private Uri capturedImageUri() {
    return cameraViewModel.getImageUri() != null ? cameraViewModel.getImageUri().getValue() : null;
  }

  /**
   * FR #72 — Edit-Overlay: re-enter CropFragment to adjust the trapezoid for the currently
   * displayed preview page. The overlay is only shown when the original image source for the active
   * page is reachable (single-page hot workflow in V1): a known image path / URI in CameraViewModel
   * and previously persisted corners in CropViewModel.
   */
  private void setupEditCropButton() {
    if (binding.buttonEditCrop == null) return;
    binding.buttonEditCrop.setOnClickListener(this::onEditCropClicked);
    // Visibility is recomputed whenever the preview is rendered; default hidden.
    updateEditCropOverlayVisibility();
  }

  private void onEditCropClicked(View v) {
    android.graphics.PointF[] lastCorners =
        cropViewModel.getLastAcceptedCornersOriginal().getValue();
    String path = capturedImagePath();
    boolean hasOriginal = (path != null && !path.isEmpty()) || capturedImageUri() != null;
    CompletedScan active = getActivePageForEdit();
    // Any page whose original capture was kept can be re-cropped from that original — in a
    // multi-page document not only the most recent capture that CameraViewModel still tracks.
    if (active != null && startOriginalPageEdit(v, active)) return;
    if (!hasOriginal || lastCorners == null || !isActivePageReEditable()) {
      // Session 3: fall back to editing the persisted page image (page.jpg) so ANY
      // persisted page of the document can be re-edited, not only the fresh one.
      if (active != null && active.filePath() != null) {
        startPersistedPageEdit(v, active);
        return;
      }
      UIUtils.showToast(
          requireContext(), getString(R.string.edit_crop_original_unavailable), Toast.LENGTH_SHORT);
      return;
    }
    // Mark Re-Edit entry so CropFragment can:
    //   - reload the original from disk (the in-memory original was nulled here),
    //   - pre-populate the trapezoid with lastAcceptedCornersOriginal,
    //   - on confirm/back, pop directly back to Export instead of advancing to OCR.
    cropViewModel.setReEditFromOriginal(true);
    cropViewModel.setCameFromExport(true);
    cropViewModel.setImageCropped(false);
    // FR #72 multi-page: remember which session page is being re-edited so the
    // confirm path can update the correct page instead of hardcoded index 0.
    cropViewModel.setReEditPageIndex(findActivePageIndex());
    // Session 3: also record the stable page id — the id survives page moves/deletes
    // while the editor is open, unlike the index.
    cropViewModel.setReEditPageId(active != null ? active.id() : null);
    try {
      // FR #72 — use forward navigate (not popBackStack) so the existing Export
      // entry is preserved on the back stack. On confirm/back the Re-Edit flow can
      // then popBackStack(navigation_export, false) and the very same Export
      // instance (with its observers) receives the updated cropped bitmap and
      // re-renders the preview correctly.
      Navigation.findNavController(v).navigate(R.id.navigation_crop);
    } catch (Throwable t) {
      Log.w(TAG, "Re-Edit navigation failed", t);
      cropViewModel.setCameFromExport(false);
      cropViewModel.setReEditPageIndex(-1);
      cropViewModel.setReEditPageId(null);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Page filmstrip
  // ---------------------------------------------------------------------------------------------

  private void setupPagesFilmstrip() {
    pagesAdapter =
        new de.schliweb.makeacopy.ui.export.session.ExportPagesAdapter(
            new de.schliweb.makeacopy.ui.export.session.ExportPagesAdapter.Callbacks() {
              @Override
              public void onRemoveClicked(int position) {
                confirmRemovePage(position);
              }

              @Override
              public void onRemoveConfirmed(int position) {
                if (isAdded()) removePage(position);
              }

              @Override
              public void onPageClicked(int position) {
                selectPage(position);
              }

              @Override
              public void onReorder(int fromPosition, int toPosition) {
                movePage(fromPosition, toPosition);
              }

              @Override
              public void onOcrRequested(int position) {
                showOcrBatchOptions(position);
              }
            });
    androidx.recyclerview.widget.LinearLayoutManager lm =
        new androidx.recyclerview.widget.LinearLayoutManager(
            requireContext(), androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false);
    binding.pagesRecycler.setLayoutManager(lm);
    pagesAdapter.setOcrPendingPredicate(exportSessionViewModel::isBackgroundOcrPending);
    binding.pagesRecycler.setAdapter(pagesAdapter);

    // Enable drag & drop reordering via ItemTouchHelper (horizontal)
    androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback cb =
        new androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
            androidx.recyclerview.widget.ItemTouchHelper.LEFT
                | androidx.recyclerview.widget.ItemTouchHelper.RIGHT,
            0) {
          @Override
          public boolean onMove(
              @NonNull androidx.recyclerview.widget.RecyclerView recyclerView,
              @NonNull androidx.recyclerview.widget.RecyclerView.ViewHolder viewHolder,
              @NonNull androidx.recyclerview.widget.RecyclerView.ViewHolder target) {
            int from = viewHolder.getBindingAdapterPosition();
            int to = target.getBindingAdapterPosition();
            return pagesAdapter.onItemMove(from, to);
          }

          @Override
          public void onSwiped(
              @NonNull androidx.recyclerview.widget.RecyclerView.ViewHolder viewHolder,
              int direction) {
            // no-op (we don't support swipe to dismiss here)
          }

          @Override
          public boolean isLongPressDragEnabled() {
            // Long-press on the item starts drag
            return true;
          }
        };
    new androidx.recyclerview.widget.ItemTouchHelper(cb)
        .attachToRecyclerView(binding.pagesRecycler);
  }

  /** Confirm removal to avoid accidental fat-finger deletions (analog to back navigation). */
  private void confirmRemovePage(int position) {
    if (!isAdded()) return;
    showConfirmDialog(
        R.string.confirm_remove_page_title,
        R.string.confirm_remove_page_message,
        () -> removePage(position));
  }

  private void removePage(int position) {
    if (exportSessionViewModel == null) return;
    List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
    int n = (cur == null) ? 0 : cur.size();
    if (position < 0 || position >= n) return;
    exportSessionViewModel.removeAt(position);
    announce(getString(R.string.page_removed));
  }

  /**
   * Has the cleaned previews of {@code pages} made in the background if Enhanced is selected, so
   * that picking a page in the filmstrip shows it at once (no-op for pages that have one).
   */
  private void prepareCleanedPreviews(@androidx.annotation.Nullable List<CompletedScan> pages) {
    Context c = getContext();
    if (c == null || pages == null) return;
    for (CompletedScan page : pages) {
      de.schliweb.makeacopy.utils.image.CleanedPreviewCache.prepareAsync(
          c.getApplicationContext(), page);
    }
  }

  private void selectPage(int position) {
    List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
    if (cur == null || position < 0 || position >= cur.size()) return;
    CompletedScan sel = cur.get(position);
    if (sel == null) return;
    activeSessionPageIndex = position;
    loadPageIntoPreviewAsync(
        sel,
        bmp -> {
          exportViewModel.setDocumentBitmap(bmp);
          exportViewModel.setDocumentReady(true);
        });
  }

  private void movePage(int fromPosition, int toPosition) {
    activeSessionPageIndex = indexAfterMove(activeSessionPageIndex, fromPosition, toPosition);
    exportSessionViewModel.move(fromPosition, toPosition);
    // A11y: announce new position (1-based)
    announce(getString(R.string.page_moved_to_position, toPosition + 1));
  }

  /** Index of the item that was at {@code index} after moving {@code from} to {@code to}. */
  @VisibleForTesting
  static int indexAfterMove(int index, int from, int to) {
    if (index == from) return to;
    if (from < index && index <= to) return index - 1;
    if (to <= index && index < from) return index + 1;
    return index;
  }

  /** A11y announcement on the fragment's root view, if it is still attached. */
  private void announce(String message) {
    View v = getView();
    if (isAdded() && v != null) A11yUtils.announce(v, message);
  }

  /** Shows a confirm/cancel dialog; cancel just dismisses it. */
  private void showConfirmDialog(int titleRes, int messageRes, Runnable onConfirm) {
    androidx.appcompat.app.AlertDialog dialog =
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(titleRes))
            .setMessage(getString(messageRes))
            .setPositiveButton(R.string.confirm, (dialogInterface, which) -> onConfirm.run())
            .setNegativeButton(
                R.string.cancel, (dialogInterface, which) -> dialogInterface.dismiss())
            .create();
    dialog.setOnShowListener(
        dlg -> DialogUtils.improveAlertDialogButtonContrastForNight(dialog, requireContext()));
    dialog.show();
  }

  /** Observer for the session's page list: keeps filmstrip, preview and persistence in sync. */
  private void onPagesChanged(List<CompletedScan> pages) {
    prepareCleanedPreviews(pages);
    pagesAdapter.submitList(pages);
    int n = (pages == null) ? 0 : pages.size();
    // Show filmstrip only when there are actually more than one page
    binding.pagesContainer.setVisibility(n > 1 ? View.VISIBLE : View.GONE);
    // Trash icon is always visible; only enabled when there are multiple pages
    binding.buttonClearPages.setVisibility(View.VISIBLE);
    binding.buttonClearPages.setEnabled(n > 1);

    // If current preview points to a removed page, auto-select a remaining one
    if (!isPreviewPageStillPresent(pages) && pages != null && !pages.isEmpty()) {
      CompletedScan first = pages.get(0);
      if (first != null) {
        loadPageIntoPreviewAsync(
            first,
            bmp -> {
              activeSessionPageIndex = 0;
              exportViewModel.setDocumentBitmap(bmp);
              if (n <= 1) {
                try {
                  cropViewModel.setLastFreshPageBitmap(bmp);
                } catch (Throwable ignore) {
                  // Best-effort; failure is non-critical
                }
              }
              exportViewModel.setDocumentReady(true);
            });
      }
    }
    // Accessibility: Announce updated page count when it changes
    if (isAdded() && n != lastPagesCount) {
      lastPagesCount = n;
      announce(getString(R.string.pages_count_announcement, n));
    }
    // Do not toggle Include OCR checkbox visibility here; it remains hidden and
    // controlled by the dialog.
    // Refresh OCR badge overlay on the preview (mirrors filmstrip badge state).
    updatePreviewOcrBadge();
    // A page edited in a resumed document (no capture path in CameraViewModel) is only editable
    // through its persisted page.jpg, whose path arrives with this observer once the async
    // re-persist finished. Without this refresh the Edit overlay stays hidden after a Re-Edit.
    updateEditCropOverlayVisibility();
    // Session 3: keep the persistent DocumentSession snapshot in sync with the runtime
    // page list (ordered page ids) on every add/addAll/remove/move/update.
    syncDocumentSessionAsync(pages);
  }

  /**
   * Whether the bitmap shown in the preview still belongs to one of {@code pages}. For the fresh
   * multi-page preview (a derived bitmap) the page is matched by id and becomes the active page.
   */
  private boolean isPreviewPageStillPresent(List<CompletedScan> pages) {
    Bitmap curPreview = exportViewModel.getDocumentBitmap().getValue();
    if (curPreview == null || pages == null) return false;
    for (CompletedScan s : pages) {
      if (s != null && s.inMemoryBitmap() == curPreview) return true;
    }
    if (lastFreshMultipagePageId == null || curPreview != lastFreshMultipagePreviewBitmap) {
      return false;
    }
    for (int i = 0; i < pages.size(); i++) {
      CompletedScan s = pages.get(i);
      if (s != null && lastFreshMultipagePageId.equals(s.id())) {
        activeSessionPageIndex = i;
        return true;
      }
    }
    return false;
  }

  /** Initialize or update pages based on current state and pending add-page flag. */
  private void seedOrAppendCurrentPage(Context context) {
    Bitmap initBmp = cropViewModel.getImageBitmap().getValue();
    List<CompletedScan> currentPages = exportSessionViewModel.getPages().getValue();
    int curSize = (currentPages == null) ? 0 : currentPages.size();

    if (curSize == 0) {
      // First time opening Export in this session: seed with current cropped bitmap if available
      if (initBmp != null) {
        CompletedScan initial = newInMemoryPage(initBmp, currentUserRotation());
        // Align the session id used by Review autosave to this export session id
        alignReviewSessionId(initial);
        activeSessionPageIndex = 0;
        exportSessionViewModel.setInitial(initial);
        markFreshAndPersist(initial, initBmp);
      } else {
        exportSessionViewModel.setInitial(null);
        // Session 3: no in-memory state (e.g. fresh process) — try to restore the active
        // persisted DocumentSession so the document composition survives process death.
        restoreDocumentSessionAsync();
      }
    } else if (ExportPrefsHelper.isPendingAddPage(context)) {
      // User initiated adding another page and returned here after new capture/crop.
      // Avoid adding duplicates if the same bitmap reference is already present
      if (initBmp != null && !containsBitmap(currentPages, initBmp)) {
        CompletedScan added = newInMemoryPage(initBmp, currentUserRotation());
        // Keep SessionIds aligned to the last added page (so Review autosave per-page stays
        // consistent)
        alignReviewSessionId(added);
        activeSessionPageIndex = curSize;
        exportSessionViewModel.add(added);
        markFreshAndPersist(added, initBmp);
        // The earlier pages are on disk; with the new page in the scan flow their full bitmaps
        // are no longer needed.
        postToUiSafe(this::releasePersistedPageBitmaps);
      }
      // Clear the flag regardless to prevent re-adding on future opens
      ExportPrefsHelper.clearPendingAddPage(context);
    }
  }

  /**
   * Drops the full bitmap of every stored page that is neither the page in the scan flow nor the
   * one shown. Without this each scanned page kept its uncompressed image (about 40 MB for a 12 MP
   * page) for as long as the document was open. Such a page then behaves like one of a resumed
   * document: preview, filmstrip and export read page.jpg and thumb.jpg.
   */
  private void releasePersistedPageBitmaps() {
    if (exportSessionViewModel == null || exportViewModel == null || cropViewModel == null) return;
    List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
    if (cur == null) return;
    Bitmap inScanFlow = cropViewModel.getImageBitmap().getValue();
    Bitmap shown = exportViewModel.getDocumentBitmap().getValue();
    for (int i = 0; i < cur.size(); i++) {
      CompletedScan it = cur.get(i);
      if (PageBitmapRetention.canRelease(it, inScanFlow, shown)) {
        exportSessionViewModel.updateAt(i, it.withoutInMemoryBitmap());
      }
    }
  }

  private static boolean containsBitmap(List<CompletedScan> pages, Bitmap bitmap) {
    for (CompletedScan s : pages) {
      if (s != null && s.inMemoryBitmap() == bitmap) return true;
    }
    return false;
  }

  /** A not yet persisted page that only lives in memory (orientation mode "metadata"). */
  private static CompletedScan newInMemoryPage(Bitmap bmp, int rotationDeg) {
    return new CompletedScan(
        UUID.randomUUID().toString(),
        null,
        rotationDeg,
        null,
        null,
        null,
        System.currentTimeMillis(),
        bmp.getWidth(),
        bmp.getHeight(),
        bmp,
        1,
        "metadata");
  }

  /** The user rotation from CropViewModel, normalized to [0, 360). */
  private int currentUserRotation() {
    Integer deg = cropViewModel.getUserRotationDegrees().getValue();
    return deg != null ? ((deg % 360) + 360) % 360 : 0;
  }

  private void alignReviewSessionId(CompletedScan page) {
    if (!FeatureFlags.isOcrReviewEnabled() || !isAdded()) return;
    Context c = getContext();
    if (c != null) SessionIds.setCurrentScanId(c.getApplicationContext(), page.id());
  }

  /**
   * FR #72 V1.3: marks the bitmap as the "fresh" page (re-editable; its original capture is still
   * tracked by CameraViewModel). Older pages selected later via the filmstrip have a different
   * bitmap identity and therefore do not show the Edit overlay. Also persists the page so it
   * appears in the CompletedScans registry (Insert-Hook).
   */
  private void markFreshAndPersist(CompletedScan page, Bitmap bitmap) {
    try {
      cropViewModel.setLastFreshPageBitmap(bitmap);
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
    persistCompletedScanAsync(page);
  }

  /** Directly open the Completed Scans picker (no dialog). */
  private void openCompletedScansPicker() {
    ArrayList<String> already = new ArrayList<>();
    List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
    if (cur != null) {
      for (CompletedScan s : cur) {
        if (s != null && s.id() != null) already.add(s.id());
      }
    }
    Bundle args = new Bundle();
    args.putStringArrayList(
        de.schliweb.makeacopy.ui.export.picker.CompletedScansPickerFragment
            .ARG_ALREADY_SELECTED_IDS,
        already);
    try {
      Navigation.findNavController(requireView())
          .navigate(R.id.navigation_completed_scans_picker, args);
    } catch (IllegalArgumentException | IllegalStateException ignored) {
      // Best-effort; failure is non-critical
    }
  }

  /** Adds the pages chosen in CompletedScansPickerFragment, resolved from the registry. */
  private void addPickedScans(List<String> ids) {
    if (ids == null || ids.isEmpty()) return;
    Context ctx = getContext();
    if (ctx == null) return;
    Map<String, CompletedScan> byId = new HashMap<>();
    for (CompletedScan s :
        de.schliweb.makeacopy.data.CompletedScansRegistry.get(ctx).listAllOrderedByDateDesc()) {
      if (s != null && s.id() != null) byId.put(s.id(), s);
    }
    ArrayList<CompletedScan> picked = new ArrayList<>();
    for (String id : ids) {
      CompletedScan s = byId.get(id);
      if (s != null) picked.add(s);
    }
    if (picked.isEmpty()) return;
    // Sort by creation timestamp ascending to maintain chronological order when adding
    // multiple pages
    picked.sort(Comparator.comparingLong(CompletedScan::createdAt));
    exportSessionViewModel.addAll(picked);
    UIUtils.showToast(
        requireContext(),
        getString(R.string.added_pages_from_registry, picked.size()),
        Toast.LENGTH_SHORT);
  }

  private void confirmClearPages() {
    showConfirmDialog(
        R.string.confirm_clear_pages_title,
        R.string.confirm_clear_pages_message,
        () -> {
          // Reset to the previewed page itself: it keeps its id, files and OCR result. An
          // anonymous page built from the preview bitmap would neither own the in-memory OCR
          // state (see ocrStateBelongsTo) nor have a persisted OCR text, so the export would
          // lose the text.
          List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
          CompletedScan keep =
              (cur != null && activeSessionPageIndex >= 0 && activeSessionPageIndex < cur.size())
                  ? cur.get(activeSessionPageIndex)
                  : null;
          if (keep == null) {
            Bitmap bmp = exportViewModel.getDocumentBitmap().getValue();
            keep = bmp != null ? newInMemoryPage(bmp, 0) : null;
          }
          activeSessionPageIndex = keep != null ? 0 : -1;
          exportSessionViewModel.setInitial(keep);
        });
  }

  // ---------------------------------------------------------------------------------------------
  // Leaving Export
  // ---------------------------------------------------------------------------------------------

  private void onBackRequested() {
    // If multipage session is active (>1 pages), ask for confirmation to delete all pages
    List<CompletedScan> pages =
        exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
    int n = (pages == null) ? 0 : pages.size();
    if (n > 1) {
      showConfirmDialog(
          R.string.confirm_clear_multipage_title,
          R.string.confirm_clear_multipage_message,
          () -> {
            discardDocumentAndResetCaptureState();
            // Also clear pending add flag to avoid unintended re-adding on next open
            ExportPrefsHelper.clearPendingAddPage(requireContext());
            View fragmentView = getView();
            if (fragmentView != null) navigateToCamera(fragmentView);
          });
      return;
    }
    // Default behavior (single/zero page): clear session, reset and navigate back
    discardDocumentAndResetCaptureState();
    navigateToCamera(requireView());
  }

  /**
   * Session 3: leaving Export back to Camera discards the current document draft, including the
   * persisted DocumentSession snapshot (pages themselves follow the existing registry cleanup
   * policy).
   */
  private void discardDocumentAndResetCaptureState() {
    discardActiveDocumentSessionAsync();
    if (exportSessionViewModel != null) exportSessionViewModel.setInitial(null);
    resetCaptureState();
  }

  private void resetCaptureState() {
    cameraViewModel.setImageUri(null);
    cropViewModel.setImageCropped(false);
    cropViewModel.setImageBitmap(null);
    cropViewModel.setOriginalImageBitmap(null);
    cropViewModel.setImageLoaded(false);
  }

  private static void navigateToCamera(View navView) {
    NavOptions navOptions =
        new NavOptions.Builder().setPopUpTo(R.id.navigation_camera, true).build();
    Navigation.findNavController(navView).navigate(R.id.navigation_camera, null, navOptions);
  }

  // ---------------------------------------------------------------------------------------------
  // Export targets
  // ---------------------------------------------------------------------------------------------

  private void registerDocumentLaunchers() {
    createDocumentLauncher =
        registerForActivityResult(
            new CreateDocumentWithInitialUri("application/pdf"),
            uri -> {
              Log.d(TAG, "createDocumentLauncher: Document creation result received");
              if (uri == null) {
                Log.d(TAG, "createDocumentLauncher: User cancelled document creation");
                return;
              }
              lastExportedPdfName = selectExportTarget(rememberExportFolder(uri, ".pdf"));
              performExport();
            });

    createTxtDocumentLauncher =
        registerForActivityResult(
            new CreateDocumentWithInitialUri("text/plain"),
            uri -> {
              if (uri == null) {
                Log.d(TAG, "createTxtDocumentLauncher: User cancelled TXT document creation");
                return;
              }
              Uri safeUri = rememberExportFolder(uri, ".txt");
              String displayName = FileUtils.getDisplayNameFromUri(requireContext(), safeUri);
              Log.d(TAG, "createTxtDocumentLauncher: Display name from URI: " + displayName);
              exportOcrTextToTxt(safeUri);
            });

    createJpegDocumentLauncher =
        registerForActivityResult(
            new CreateDocumentWithInitialUri("image/jpeg"),
            uri -> {
              Log.d(TAG, "createJpegDocumentLauncher: JPEG creation result received");
              if (uri == null) {
                Log.d(TAG, "createJpegDocumentLauncher: User cancelled JPEG document creation");
                return;
              }
              selectExportTarget(rememberExportFolder(uri, ".jpg"));
              performJpegExport();
            });

    createZipDocumentLauncher =
        registerForActivityResult(
            new CreateDocumentWithInitialUri("application/zip"),
            uri -> {
              Log.d(TAG, "createZipDocumentLauncher: ZIP creation result received");
              if (uri == null) {
                Log.d(TAG, "createZipDocumentLauncher: User cancelled ZIP document creation");
                return;
              }
              selectExportTarget(rememberExportFolder(uri, ".zip"));
              performJpegZipExport();
            });
  }

  /**
   * Makes sure the created document has the given extension and remembers its folder (or the
   * document itself when the parent cannot be derived) as the start location of the next export.
   *
   * @return the document URI with the ensured extension
   */
  private Uri rememberExportFolder(Uri uri, String extension) {
    Uri safeUri = FileUtils.ensureExtension(requireContext(), uri, extension);
    Uri folderHint =
        de.schliweb.makeacopy.utils.infra.DocumentUriUtils.deriveParentDocumentUri(safeUri);
    ExportPrefsHelper.setLastExportUri(
        requireContext(), folderHint != null ? folderHint.toString() : safeUri.toString());
    return safeUri;
  }

  /** Sets the export target in the ViewModel and returns its display name. */
  private String selectExportTarget(Uri uri) {
    String displayName = FileUtils.getDisplayNameFromUri(requireContext(), uri);
    exportViewModel.setSelectedFileLocation(uri);
    exportViewModel.setSelectedFileLocationName(displayName);
    return displayName;
  }

  private void onExportClicked() {
    if (awaitRunningOcr(this::onExportClicked)) return;
    // Use last saved options directly to save a click
    Context ctx = requireContext();
    boolean exportAsJpeg = ExportPrefsHelper.isExportAsJpeg(ctx);

    // Update ViewModel to reflect the options used for this export
    exportViewModel.setIncludeOcr(ExportPrefsHelper.isIncludeOcr(ctx));
    exportViewModel.setConvertToGrayscale(ExportPrefsHelper.isGrayscaleFromPdfMode(ctx));
    exportViewModel.setExportFormat(exportAsJpeg ? "JPEG" : "PDF");

    // Inbox Mode: skip file picker and export directly to inbox directory
    if (FeatureFlags.isInboxModeEnabled() && ExportPrefsHelper.isInboxEnabled(ctx)) {
      String inboxUriStr = ExportPrefsHelper.getInboxUri(ctx);
      if (inboxUriStr == null) {
        UIUtils.showToast(ctx, getString(R.string.inbox_no_folder_selected), Toast.LENGTH_LONG);
        return;
      }
      if (startInboxExport(ctx, Uri.parse(inboxUriStr), exportAsJpeg)) return;
      // Permission lost or file creation failed → clear inbox and fall through to picker
      UIUtils.showToast(ctx, getString(R.string.inbox_permission_lost), Toast.LENGTH_LONG);
      ExportPrefsHelper.clearInbox(ctx);
    }

    // Proceed to file location selection based on format
    if (exportAsJpeg) {
      selectJpegFileLocation();
    } else {
      selectFileLocation();
    }
  }

  /**
   * Creates the target file in the inbox folder and starts the export.
   *
   * @return {@code false} if the folder permission is gone or the file could not be created
   */
  private boolean startInboxExport(Context ctx, Uri inboxTreeUri, boolean exportAsJpeg) {
    if (!InboxExporter.hasValidPermission(ctx, inboxTreeUri)) return false;
    String baseName =
        InboxExporter.buildInboxBaseName(ExportPrefsHelper.getInboxFilenameTemplate(ctx));
    // Several pages as JPEG go into one ZIP, as with the file picker. A .jpg target would stay
    // empty: the single-image export refuses more than one page.
    List<CompletedScan> pages =
        exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
    boolean asZip = exportAsJpeg && pages != null && pages.size() > 1;
    String mimeType = asZip ? "application/zip" : exportAsJpeg ? "image/jpeg" : "application/pdf";
    String extension = asZip ? ".zip" : exportAsJpeg ? ".jpg" : ".pdf";
    Uri fileUri = InboxExporter.createFileInInbox(ctx, inboxTreeUri, mimeType, baseName, extension);
    if (fileUri == null) return false;
    lastExportedPdfName = selectExportTarget(FileUtils.ensureExtension(ctx, fileUri, extension));
    inboxExportInProgress = true;
    if (asZip) {
      performJpegZipExport();
    } else if (exportAsJpeg) {
      performJpegExport();
    } else {
      performExport();
    }
    if (!Boolean.TRUE.equals(exportViewModel.isExporting().getValue())) {
      // The export refused to start (it has shown why). Without this the flag would send the TXT
      // of the next export to the inbox, and the empty target file would stay behind.
      inboxExportInProgress = false;
      try {
        android.provider.DocumentsContract.deleteDocument(ctx.getContentResolver(), fileUri);
      } catch (Exception e) {
        Log.w(TAG, "startInboxExport: could not remove the unused target file", e);
      }
    }
    return true;
  }

  /** Opens the export options dialog without starting export. */
  private void openExportOptions() {
    // The options dialog sends the export result on every confirm, also from the camera, OCR and
    // library screens, where nobody listens; the FragmentManager keeps it. Registering would
    // deliver that stale result at once and remove the listener, so this confirm got lost.
    getParentFragmentManager().clearFragmentResult(ExportOptionsPanel.REQUEST_KEY);
    getParentFragmentManager()
        .setFragmentResultListener(
            ExportOptionsPanel.REQUEST_KEY,
            getViewLifecycleOwner(),
            (requestKey, bundle) -> {
              // Update ViewModel with new choices for immediate feedback and re-render preview
              boolean exportAsJpegSel =
                  bundle.getBoolean(ExportOptionsPanel.BUNDLE_EXPORT_AS_JPEG, false);
              exportViewModel.setIncludeOcr(
                  bundle.getBoolean(ExportOptionsPanel.BUNDLE_INCLUDE_OCR, false));
              // Derive grayscale flag for ViewModel from pdf_bw_mode (GRAYSCALE selected)
              exportViewModel.setConvertToGrayscale(
                  "GRAYSCALE".equalsIgnoreCase(bundle.getString("pdf_bw_mode", null)));
              exportViewModel.setExportFormat(exportAsJpegSel ? "JPEG" : "PDF");
              // Re-render preview to reflect grayscale/BW selections immediately
              renderPreviewFromCurrent();
              prepareCleanedPreviews(exportSessionViewModel.getPages().getValue());
              // No export kickoff here
              getParentFragmentManager()
                  .clearFragmentResultListener(ExportOptionsPanel.REQUEST_KEY);
            });
    OptionsDialogFragment.show(getParentFragmentManager(), OptionsDialogFragment.Section.EXPORT);
  }

  private void markSinglePageBitmapFreshForReEdit(Bitmap bitmap) {
    if (bitmap == null || cropViewModel == null || exportSessionViewModel == null) return;
    try {
      List<CompletedScan> pages = exportSessionViewModel.getPages().getValue();
      int n = (pages == null) ? 0 : pages.size();
      if (n <= 1) {
        cropViewModel.setLastFreshPageBitmap(bitmap);
        lastFreshMultipagePreviewBitmap = null;
        lastFreshMultipagePageId = null;
        return;
      }

      // FR #72 V1.3: in multi-page mode only the last freshly scanned/imported page is
      // re-editable. Rotation and preview/filter rendering can replace that page's preview bitmap
      // with derived Bitmap instances, so keep the fresh marker moving along that exact preview
      // chain. Do not mark arbitrary filmstrip selections.
      Bitmap fresh = cropViewModel.getLastFreshPageBitmap();
      if (activeSessionPageIndex < 0 || activeSessionPageIndex >= n) return;
      CompletedScan activePage = pages.get(activeSessionPageIndex);
      Bitmap activePageBitmap = activePage != null ? activePage.inMemoryBitmap() : null;
      boolean activePageIsFresh =
          activePage != null
              && lastFreshMultipagePageId != null
              && lastFreshMultipagePageId.equals(activePage.id());
      if (activePageIsFresh
          && ((fresh != null && fresh == activePageBitmap)
              || (lastFreshMultipagePreviewBitmap != null
                  && fresh == lastFreshMultipagePreviewBitmap))) {
        cropViewModel.setLastFreshPageBitmap(bitmap);
        lastFreshMultipagePreviewBitmap = bitmap;
      }
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
  }

  /**
   * Checks and determines whether the document is ready for export. This method evaluates the
   * current state of the cropped bitmap and OCR text, updates the corresponding fields in the
   * exportViewModel, and sets the document ready status accordingly.
   *
   * <p>- Retrieves the cropped bitmap from the cropViewModel. If it exists, it sets the document
   * bitmap in the exportViewModel. - Extracts the OCR text from the current state. If available, it
   * updates the exportViewModel with the extracted OCR text. - Updates the document ready status in
   * the exportViewModel. The document is considered ready if the document bitmap is not null.
   */
  private void checkDocumentReady() {
    // Only consider the document ready if the image has been cropped (perspective-corrected)
    Boolean isCropped = cropViewModel.isImageCropped().getValue();
    Bitmap maybeBitmap = cropViewModel.getImageBitmap().getValue();

    if (Boolean.TRUE.equals(isCropped) && maybeBitmap != null) {
      Bitmap bmp = maybeBitmap;
      Integer v = cropViewModel.getUserRotationDegrees().getValue();
      int userDeg = v == null ? 0 : ((v % 360) + 360) % 360;

      // Re-Edit produces a fresh preview bitmap before returning to Export. Session/page observers
      // can briefly replace ExportViewModel's current bitmap with another instance, so the stable
      // signal is the explicit fresh Re-Edit marker plus its stored bitmap reference.
      Bitmap freshReEditBitmap = cropViewModel.getLastFreshPageBitmap();
      boolean keepFreshReEditBitmap =
          cropViewModel.isLastFreshPageBitmapFromReEdit() && freshReEditBitmap != null;

      if (keepFreshReEditBitmap) {
        bmp = freshReEditBitmap;
        Log.d(
            TAG,
            "[EXPORT_LOG] checkDocumentReady: keeping fresh Re-Edit bitmap as-is, user rotation="
                + userDeg
                + "°");
      } else if (userDeg != 0) {
        Log.d(
            TAG,
            "[EXPORT_LOG] checkDocumentReady: applying user rotation="
                + userDeg
                + "° to cropped bitmap before preview");
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.postRotate(userDeg);
        Bitmap rotated =
            android.graphics.Bitmap.createBitmap(
                bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
        if (rotated != null) bmp = rotated;
      } else {
        Log.d(
            TAG,
            "[EXPORT_LOG] checkDocumentReady: user rotation is 0°, using cropped bitmap as-is");
      }

      if (!keepFreshReEditBitmap) {
        try {
          cropViewModel.setLastFreshPageBitmap(bmp);
          List<CompletedScan> pages =
              exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
          int n = (pages == null) ? 0 : pages.size();
          if (n > 1 && activeSessionPageIndex == n - 1) {
            lastFreshMultipagePreviewBitmap = bmp;
            CompletedScan activePage =
                pages != null
                        && activeSessionPageIndex >= 0
                        && activeSessionPageIndex < pages.size()
                    ? pages.get(activeSessionPageIndex)
                    : null;
            lastFreshMultipagePageId = activePage != null ? activePage.id() : null;
          } else {
            lastFreshMultipagePreviewBitmap = null;
            lastFreshMultipagePageId = null;
          }
        } catch (Throwable ignore) {
          // Best-effort; failure is non-critical
        }
      }

      exportViewModel.setDocumentBitmap(bmp);
      exportViewModel.setDocumentReady(true);
    } else {
      // Prevent exporting the original, un-cropped image
      exportViewModel.setDocumentBitmap(null);
      exportViewModel.setDocumentReady(false);
    }

    // OCR text (if present) can still be shown/prepared independently
    String ocrText = getOcrTextFromState();
    if (ocrText != null) exportViewModel.setOcrText(ocrText);
  }

  /**
   * Initiates the export process for the current document. This method handles the generation of a
   * PDF with optional OCR content, allows customization options such as grayscale conversion, and
   * manages user-selected file locations.
   *
   * <p>If the required document bitmap is not available, it shows a warning message to the user and
   * cancels the export process. The method also supports the generation of plain text files
   * containing OCR data if enabled.
   *
   * <p>Upon successful export, the resulting file URI and metadata (such as display name) are
   * updated and made available for further actions like sharing. In case of export failure, an
   * error message is displayed, and necessary fields are cleared.
   *
   * <p>The export process runs on a background thread to avoid blocking the UI thread, and state
   * updates such as export status and generated file paths are synchronized with the UI thread.
   *
   * <p>Steps performed in this method include: - Fetching the current document and ensuring it is
   * ready for export. - Checking and applying user preferences for grayscale conversion and OCR
   * inclusion. - Creating a searchable PDF (or notifying the user of failure if the process fails).
   * - Optionally triggering subsequent TXT creation if OCR data is included in the export. -
   * Updating UI elements based on the success or failure of the export.
   *
   * <p>Error handling ensures that unexpected failures are logged, and user feedback is provided
   * through toast messages and UI updates.
   */
  private void performExport() {
    Log.d(TAG, "performExport: Starting export process");

    // Multipage handling: if >1 pages, compose PDF
    final List<CompletedScan> pages =
        exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
    final boolean isMulti = pages != null && pages.size() > 1;

    final Bitmap documentBitmap = exportViewModel.getDocumentBitmap().getValue();
    if (!isMulti && documentBitmap == null) {
      UIUtils.showToast(
          requireContext(), getString(R.string.no_document_to_export), Toast.LENGTH_SHORT);
      return;
    }

    final boolean includeOcr = Boolean.TRUE.equals(exportViewModel.isIncludeOcr().getValue());
    final boolean convertToGrayscale =
        Boolean.TRUE.equals(exportViewModel.isConvertToGrayscale().getValue());
    final Uri selectedLocation = exportViewModel.getSelectedFileLocation().getValue();

    // Single page: the in-memory OCR state only describes the page that last went through the
    // scan flow. After deleting that page the remaining one must use its own persisted result.
    final CompletedScan singlePage = isMulti ? null : singleSessionPage(pages);
    final boolean useOcrState = singlePage == null || ocrStateBelongsTo(singlePage);
    final String recognizedText =
        useOcrState ? getOcrTextFromState() : ExportTxtHelper.readPersistedPageText(singlePage);
    final List<RecognizedWord> recognizedWords =
        ensurePdfTextLayerWords(
            useOcrState ? resolveCurrentPageWords() : loadWordsForSessionPage(singlePage),
            recognizedText,
            exportViewModel.getDocumentBitmap().getValue());

    final java.util.function.Predicate<CompletedScan> ownsOcrState = ocrOwnershipSnapshot();

    final Context appContext = requireContext().getApplicationContext();
    exportViewModel.setTxtExportUri(null);
    // Disable Share at the start of export; it will be re-enabled only on success
    setShareButtonsEnabled(false);
    lastExportedDocumentUri = null;
    lastExportedPdfName = null;
    exportViewModel.setExporting(true);
    // A11y: announce export start (guarded)
    if (isAdded()) {
      View rv = getView();
      if (rv != null) {
        A11yUtils.announce(rv, getString(R.string.export_started));
      }
    }

    new Thread(
            () -> {
              try {
                final Uri finalUri =
                    createPdf(
                        appContext,
                        // A single page that only exists on disk goes the streaming way as well:
                        // the preview bitmap is a down-sampled copy of it.
                        isMulti || singlePageOnDisk(pages) != null ? pages : null,
                        documentBitmap,
                        recognizedWords,
                        ownsOcrState,
                        selectedLocation,
                        convertToGrayscale);
                if (finalUri == null)
                  FileUtils.deleteFailedExportTarget(appContext, selectedLocation);
                final int pageCountForIndex = isMulti ? pages.size() : 1;
                postToUiSafe(
                    () -> {
                      if (finalUri != null) {
                        onPdfExported(appContext, finalUri, isMulti, pageCountForIndex, includeOcr);
                      } else {
                        onPdfExportFailed(
                            appContext, getString(R.string.failed_to_export_document));
                      }
                    });
              } catch (Exception e) {
                Log.e(TAG, "Error during export", e);
                FileUtils.deleteFailedExportTarget(appContext, selectedLocation);
                postToUiSafe(
                    () ->
                        onPdfExportFailed(
                            appContext,
                            getString(R.string.error_during_export_with_reason, e.getMessage())));
              } finally {
                postToUiSafe(
                    () -> {
                      exportViewModel.setExporting(false);
                      exportViewModel.setExportProgress(0);
                      exportViewModel.setExportProgressMax(0);
                      maybeAutoNewScan();
                    });
              }
            })
        .start();
  }

  /**
   * PDF text layer words of the current page: prefers the edited OCR JSON when the OCR Review
   * feature is enabled, otherwise (or when there is none) the in-memory OCR words.
   *
   * @return the words, or {@code null} when there are none
   */
  private List<RecognizedWord> resolveCurrentPageWords() {
    List<RecognizedWord> words = null;
    if (FeatureFlags.isOcrReviewEnabled()) {
      // Try to find a scan id to resolve autosave path
      String candidateId = null;
      List<CompletedScan> pgs =
          exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
      if (pgs != null && !pgs.isEmpty() && pgs.get(0) != null) {
        candidateId = pgs.get(0).id();
      }
      Context ctxForIds = getContext();
      if ((candidateId == null || candidateId.trim().isEmpty()) && ctxForIds != null) {
        // Fall back to session id used by Review autosave
        candidateId = SessionIds.getOrCreateCurrentScanId(ctxForIds.getApplicationContext());
      }
      if (candidateId != null && !candidateId.trim().isEmpty() && ctxForIds != null) {
        File dir = new File(ctxForIds.getFilesDir(), "scans/" + candidateId);
        File ocrFile = new File(dir, "page.ocr.json");
        List<RecognizedWord> fromJson = OcrJsonWords.parseFile(ocrFile);
        if (fromJson != null && !fromJson.isEmpty()) {
          words = fromJson;
        }
      }
    }
    // fallback: current in-memory OCR words
    if (words == null) words = getOcrWordsFromState();
    return (words != null && words.isEmpty()) ? null : words;
  }

  /**
   * Writes the searchable PDF on the calling (background) thread.
   *
   * @param multiPages the session pages for a multi-page export, {@code null} for a single page
   * @param ownsOcrState which session page the in-memory OCR words belong to, see {@link
   *     #ocrOwnershipSnapshot()}
   * @return the URI of the written document, or {@code null} on failure
   */
  private Uri createPdf(
      Context appContext,
      List<CompletedScan> multiPages,
      Bitmap documentBitmap,
      List<RecognizedWord> recognizedWords,
      java.util.function.Predicate<CompletedScan> ownsOcrState,
      Uri selectedLocation,
      boolean convertToGrayscale) {
    // Resolve export settings from SharedPreferences via helper
    List<CompletedScan> pgsForPreset =
        exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
    int pageCount = (pgsForPreset == null) ? 0 : pgsForPreset.size();
    PdfQualityPreset preset = ExportPrefsHelper.resolvePreset(appContext, pageCount);
    boolean[] grayBw =
        ExportPrefsHelper.resolveGrayAndBwFlags(
            appContext, preset.forceGrayscale, convertToGrayscale);
    final boolean convertGrayEffective = grayBw[0];
    final boolean convertBwEffective = grayBw[1];
    final de.schliweb.makeacopy.utils.image.DocumentCleanupMode cleanupMode =
        ExportPrefsHelper.resolveCleanupMode(appContext);
    final PageFormat pageFormat = ExportPrefsHelper.resolvePageFormat(appContext);

    if (multiPages == null) {
      Log.d(TAG, "performExport: Creating PDF for single page session");
      // Single-page: documentBitmap is already oriented for preview; avoid
      // double-rotating here
      return PdfCreator.createSearchablePdf(
          appContext,
          documentBitmap,
          recognizedWords,
          selectedLocation,
          preset.jpegQuality,
          convertGrayEffective,
          convertBwEffective,
          preset.targetDpi,
          pageFormat,
          cleanupMode,
          MultiColumnOcrPrefs.isEnabled(appContext));
    }

    Log.d(TAG, "performExport: Creating PDF for multipage session (streaming)");
    // Streaming export: pages are loaded lazily one at a time via PageSource so
    // peak memory depends on a single page, not on the document page count.
    final SessionPageSource pageSource =
        new SessionPageSource(new ArrayList<>(multiPages), ownsOcrState, recognizedWords);
    final int totalPages = pageSource.getPageCount();
    postToUiSafe(
        () -> {
          exportViewModel.setExportProgressMax(totalPages);
          exportViewModel.setExportProgress(0);
        });
    return PdfCreator.createSearchablePdf(
        appContext,
        pageSource,
        selectedLocation,
        preset.jpegQuality,
        convertGrayEffective,
        convertBwEffective,
        preset.targetDpi,
        (pageIndex, total) ->
            postToUiSafe(
                () -> exportViewModel.setExportProgress(Math.max(0, Math.min(pageIndex, total)))),
        pageFormat,
        cleanupMode,
        MultiColumnOcrPrefs.isEnabled(appContext));
  }

  /** Hands the session pages to PdfCreator one at a time (streaming multi-page export). */
  private final class SessionPageSource implements PdfCreator.PageSource {
    private final List<CompletedScan> pageSnapshot;
    private final java.util.function.Predicate<CompletedScan> ownsOcrState;
    private final List<RecognizedWord> currentPageWords;

    // Tracks whether the bitmap handed out for the current page is owned by
    // this source (decoded/rotated here) or shared (session in-memory bitmap).
    // Only owned bitmaps are recycled in releasePage(). Per thread, because the
    // export prepares pages on several workers and releases each page on the
    // thread that loaded it.
    private final ThreadLocal<Boolean> currentPageOwned = ThreadLocal.withInitial(() -> false);

    SessionPageSource(
        List<CompletedScan> pageSnapshot,
        java.util.function.Predicate<CompletedScan> ownsOcrState,
        List<RecognizedWord> currentPageWords) {
      this.pageSnapshot = pageSnapshot;
      this.ownsOcrState = ownsOcrState;
      this.currentPageWords = currentPageWords;
    }

    @Override
    public int getPageCount() {
      return pageSnapshot.size();
    }

    @Override
    public Bitmap loadBitmap(int index) {
      CompletedScan s = pageSnapshot.get(index);
      currentPageOwned.set(false);
      if (s == null) return null;
      Bitmap pageBmp = s.inMemoryBitmap();
      boolean loadedFromFile = false;
      if (pageBmp == null) {
        String p = s.filePath();
        if (p != null) {
          // Decode full-res without implicit EXIF rotation; baked files are
          // visually upright
          pageBmp = ImageDecodeUtils.decodeFull(p);
          loadedFromFile = (pageBmp != null);
          currentPageOwned.set(loadedFromFile);
        }
      }
      if (pageBmp == null) return null;
      int deg = s.rotationDeg();
      String mode = s.orientationMode();
      boolean shouldRotate = RotationPolicy.shouldRotateForExport(loadedFromFile, mode, deg);
      if (shouldRotate) {
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.postRotate(((deg % 360) + 360) % 360);
        Bitmap rotated =
            android.graphics.Bitmap.createBitmap(
                pageBmp, 0, 0, pageBmp.getWidth(), pageBmp.getHeight(), m, true);
        if (rotated != pageBmp) {
          if (loadedFromFile && !pageBmp.isRecycled()) {
            pageBmp.recycle();
          }
          pageBmp = rotated;
          currentPageOwned.set(true);
        }
      }
      return pageBmp;
    }

    @Override
    public File storedJpeg(int index) {
      CompletedScan s = pageSnapshot.get(index);
      // Only when loadBitmap would decode this file unchanged: no in-memory page, no rotation
      if (s == null || s.inMemoryBitmap() != null || s.filePath() == null) return null;
      if (RotationPolicy.shouldRotateForExport(true, s.orientationMode(), s.rotationDeg())) {
        return null;
      }
      return new File(s.filePath());
    }

    @Override
    public List<RecognizedWord> loadWords(int index) {
      CompletedScan s = pageSnapshot.get(index);
      if (s == null) return null;
      List<RecognizedWord> pageWords = loadWordsForSessionPage(s);
      // In-memory OCR words only for the page they belong to (the freshly scanned one)
      if (pageWords == null
          && ownsOcrState.test(s)
          && currentPageWords != null
          && !currentPageWords.isEmpty()) {
        pageWords = currentPageWords;
      }
      return pageWords;
    }

    @Override
    public void releasePage(int index, Bitmap bitmap) {
      // Ownership contract: only recycle bitmaps this source created; the
      // session's in-memory bitmaps stay alive for the UI.
      if (currentPageOwned.get() && bitmap != null && !bitmap.isRecycled()) {
        bitmap.recycle();
      }
      currentPageOwned.set(false);
    }
  }

  private void onPdfExported(
      Context appContext, Uri exportedUri, boolean isMulti, int pageCount, boolean includeTxt) {
    lastExportedDocumentUri = exportedUri;
    // Persist SAF permission so the file stays readable after app restarts
    persistUriPermission(exportedUri);
    String displayName = FileUtils.getDisplayNameFromUri(requireContext(), exportedUri);
    lastExportedPdfName = displayName;
    setShareButtonsEnabled(true);

    String msg =
        getString(
            isMulti ? R.string.document_multipage_exported : R.string.document_exported,
            lastExportedPdfName);
    // Confirm the successful export with a short haptic tick
    HapticsUtils.vibrateOneShot(appContext, 30L);
    UIUtils.showToast(appContext, msg, Toast.LENGTH_LONG);
    View rv = getView();
    if (isAdded() && rv != null) {
      A11yUtils.announce(rv, msg);
    }

    // Index exported PDF into scan library (feature-guarded via service locator)
    indexScanLibraryAsync(displayName, pageCount, exportedUri);
    markDocumentExportedAsync();
    startTxtExport(includeTxt, inboxExportInProgress);
  }

  private void onPdfExportFailed(Context appContext, String message) {
    lastExportedDocumentUri = null;
    exportViewModel.setTxtExportUri(null);
    setShareButtonsEnabled(false);
    UIUtils.showToast(appContext, message, Toast.LENGTH_SHORT);
    View rv = getView();
    if (isAdded() && rv != null) {
      A11yUtils.announce(rv, message);
    }
  }

  /**
   * Loads the OCR words for a single session page from disk. Prefers the edited OCR JSON sidecar
   * (when the OCR Review feature is enabled), then falls back to the registry-backed words_json
   * payload. Returns {@code null} when no usable OCR words exist (image-only page).
   */
  private List<RecognizedWord> loadWordsForSessionPage(CompletedScan s) {
    if (s == null) return null;
    List<RecognizedWord> pageWords = null;
    if (FeatureFlags.isOcrReviewEnabled()) {
      // 1) Try our editable OCR JSON sidecar under filesDir/scans/<id>/page.ocr.json
      if (s.id() != null) {
        Context c = getContext();
        if (c != null) {
          File dir = new File(c.getFilesDir(), "scans/" + s.id());
          File ocrFile = new File(dir, "page.ocr.json");
          List<RecognizedWord> fromJson = OcrJsonWords.parseFile(ocrFile);
          if (fromJson != null && !fromJson.isEmpty()) pageWords = fromJson;
        }
      }
    }
    // 2) If not found (or feature disabled), try registry-backed words_json
    if (pageWords == null) {
      String fmt = s.ocrFormat();
      String path = s.ocrTextPath();
      if ("words_json".equalsIgnoreCase(fmt) && path != null) {
        File f = new File(path);
        if (f.exists() && f.isFile()) {
          try {
            pageWords = WordsJson.parseFile(f);
          } catch (Exception e) {
            // Broken OCR JSON on a single page must not abort the export (image-only fallback)
            Log.w(TAG, "Failed to parse OCR words for page " + s.id(), e);
            pageWords = null;
          }
          if (pageWords != null && pageWords.isEmpty()) pageWords = null;
        }
      }
    }
    return pageWords;
  }

  /**
   * Handles the selection of the file location and initiates the document creation process.
   *
   * <p>This method generates a default file name with the current timestamp in the format
   * "yyyyMMdd_HHmmss" combined with a "DOC_" prefix and a ".pdf" suffix. The generated file name is
   * passed to the document creation launcher, which prompts the user to select a location for
   * saving the file. The selected location can subsequently be used for exporting or saving the
   * generated PDF document.
   */
  private void selectFileLocation() {
    String defaultFileName = buildDefaultBaseName() + ".pdf";
    createDocumentLauncher.launch(defaultFileName);
  }

  /**
   * If the current export was triggered via Inbox Mode and auto-new-scan is enabled, navigates back
   * to the camera fragment to start a new scan immediately. Only after a successful export: after a
   * failed one the document stays on the Export screen with the error shown, instead of a "saved"
   * toast and a new scan.
   */
  private void maybeAutoNewScan() {
    if (!inboxExportInProgress) return;
    inboxExportInProgress = false;
    if (lastExportedDocumentUri == null) return;
    Context ctx = getContext();
    if (ctx == null) return;
    if (!ExportPrefsHelper.isInboxAutoNewScan(ctx)) return;
    if (!isAdded()) return;
    UIUtils.showToast(ctx, getString(R.string.inbox_saved), Toast.LENGTH_SHORT);
    cameraViewModel.setImageUri(null);
    cropViewModel.setImageCropped(false);
    cropViewModel.setImageBitmap(null);
    cropViewModel.setOriginalImageBitmap(null);
    cropViewModel.setImageLoaded(false);
    if (exportSessionViewModel != null) exportSessionViewModel.setInitial(null);
    // Like every other way back to the camera: the screens of the scan just saved leave the back
    // stack. Without popUpTo each automatic new scan left a camera and an export screen behind,
    // with their threads and bitmaps, and the app grew slower scan by scan.
    navigateToCamera(requireView());
  }

  // Centralized default base-name derivation used for PDF/JPEG/ZIP/TXT
  private String buildDefaultBaseName() {
    String timeStamp =
        java.time.LocalDateTime.now(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
    return "DOC_" + timeStamp;
  }

  // Strip a single trailing extension (case-insensitive), e.g. file.pdf -> file; file.name.zip ->
  // file.name
  private String stripOneExtension(String name) {
    if (name == null) return null;
    int idx = name.lastIndexOf('.');
    if (idx > 0 && idx < name.length() - 1) {
      return name.substring(0, idx);
    }
    return name;
  }

  // Persist read/write access for a SAF Uri so it remains accessible after app restarts
  private void persistUriPermission(@NonNull Uri uri) {
    try {
      // Persist both read and write in case user wants to overwrite later; providers may ignore
      // write
      requireContext()
          .getContentResolver()
          .takePersistableUriPermission(
              uri,
              android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                  | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
    } catch (SecurityException | IllegalArgumentException ignore) {
      // Some providers don't support persisting or the Uri is already persisted; ignore errors
    }
  }

  /** Launches SAF CreateDocument for JPEG export with default filename. */
  private void selectJpegFileLocation() {
    java.util.List<CompletedScan> pages =
        exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
    int n = (pages == null) ? 0 : pages.size();
    String base = buildDefaultBaseName();
    if (n > 1) {
      String defaultZipName = base + ".zip";
      createZipDocumentLauncher.launch(defaultZipName);
    } else {
      String defaultFileName = base + ".jpg";
      createJpegDocumentLauncher.launch(defaultFileName);
    }
  }

  /**
   * Performs JPEG export using the already perspective-corrected bitmap and JpegExporter. MVP: uses
   * default options (quality=85, original size, no enhancement).
   */
  private void performJpegExport() {
    performJpegExport(ExportPrefsHelper.resolveJpegMode(requireContext()));
  }

  /** Performs JPEG export using a chosen enhancement mode. */
  private void performJpegExport(JpegExportOptions.Mode chosenMode) {
    // If multiple pages, this call path shouldn't be used; ZIP path handles it
    java.util.List<CompletedScan> pagesCheck =
        exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
    if (pagesCheck != null && pagesCheck.size() > 1) {
      // Should have gone through ZIP flow
      UIUtils.showToast(
          requireContext(), getString(R.string.multipage_not_implemented), Toast.LENGTH_SHORT);
      return;
    }
    Log.d(TAG, "performJpegExport: Starting JPEG export process with mode=" + chosenMode);
    // v1 increment: if multiple pages are present, multi-image ZIP export is not implemented
    java.util.List<CompletedScan> pages =
        exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
    if (pages != null && pages.size() > 1) {
      UIUtils.showToast(
          requireContext(), getString(R.string.multipage_not_implemented), Toast.LENGTH_SHORT);
      return;
    }
    final Bitmap documentBitmap = exportViewModel.getDocumentBitmap().getValue();
    if (documentBitmap == null) {
      UIUtils.showToast(
          requireContext(), getString(R.string.no_document_to_export), Toast.LENGTH_SHORT);
      return;
    }
    // A page that only exists on disk is exported from its stored image: the preview bitmap is a
    // down-sampled copy of it.
    final CompletedScan pageOnDisk = singlePageOnDisk(pages);
    final Uri selectedLocation = exportViewModel.getSelectedFileLocation().getValue();
    if (selectedLocation == null) {
      UIUtils.showToast(
          requireContext(), getString(R.string.no_target_selected), Toast.LENGTH_SHORT);
      return;
    }
    final Context appContext = requireContext().getApplicationContext();
    final boolean includeOcr = Boolean.TRUE.equals(exportViewModel.isIncludeOcr().getValue());

    // Reset any previously generated TXT URI to avoid sharing stale OCR text
    exportViewModel.setTxtExportUri(null);
    // Disable Share at the start of export; it will be re-enabled only on success
    setShareButtonsEnabled(false);
    lastExportedDocumentUri = null;
    lastExportedPdfName = null;
    exportViewModel.setExporting(true);
    // A11y: announce export start (JPEG)
    if (isAdded()) {
      View rv = getView();
      if (rv != null) {
        A11yUtils.announce(rv, getString(R.string.export_started));
      }
    }
    new Thread(
            () -> {
              try {
                JpegExportOptions options =
                    new JpegExportOptions(); // defaults (quality=85, no resize)
                options.mode = (chosenMode != null) ? chosenMode : JpegExportOptions.Mode.NONE;
                options.forceGrayscaleJpeg = ExportPrefsHelper.isJpegOutputGrayscale(appContext);
                options.cleanupMode = ExportPrefsHelper.resolveCleanupMode(appContext);

                // For single-image JPEG, the preview bitmap is already oriented (rotated) for
                // display.
                // Align behavior with PDF export: do not apply rotation again to avoid
                // double-rotation.
                SessionPageSource fullPage =
                    pageOnDisk != null
                        ? new SessionPageSource(
                            java.util.Collections.singletonList(pageOnDisk), p -> false, null)
                        : null;
                Bitmap fullBitmap = fullPage != null ? fullPage.loadBitmap(0) : null;
                Uri exportUri;
                try {
                  exportUri =
                      JpegExporter.export(
                          appContext,
                          fullBitmap != null ? fullBitmap : documentBitmap,
                          options,
                          selectedLocation);
                } finally {
                  if (fullBitmap != null) fullPage.releasePage(0, fullBitmap);
                }
                if (exportUri == null)
                  FileUtils.deleteFailedExportTarget(appContext, selectedLocation);
                final Uri exportUriFinal = exportUri;
                postToUiSafe(
                    () -> {
                      if (exportUriFinal != null) {
                        lastExportedDocumentUri = exportUriFinal;
                        // Persist SAF permission so the file stays readable after app restarts
                        persistUriPermission(exportUriFinal);
                        String displayName =
                            FileUtils.getDisplayNameFromUri(
                                requireContext(), lastExportedDocumentUri);
                        lastExportedPdfName = displayName;
                        setShareButtonsEnabled(true);
                        UIUtils.showToast(
                            appContext,
                            getString(R.string.image_exported, displayName),
                            Toast.LENGTH_LONG);

                        // Begin: index exported scan in background (feature-guarded via service
                        // locator)
                        indexScanLibraryAsync(displayName, 1, exportUriFinal);
                        markDocumentExportedAsync();
                        // End: index
                        startTxtExport(includeOcr, inboxExportInProgress);
                      } else {
                        lastExportedDocumentUri = null;
                        setShareButtonsEnabled(false);
                        UIUtils.showToast(
                            appContext,
                            getString(R.string.failed_to_export_image),
                            Toast.LENGTH_SHORT);
                      }
                    });
              } catch (Exception e) {
                Log.e(TAG, "Error during JPEG export", e);
                FileUtils.deleteFailedExportTarget(appContext, selectedLocation);
                postToUiSafe(
                    () -> {
                      lastExportedDocumentUri = null;
                      setShareButtonsEnabled(false);
                      UIUtils.showToast(
                          appContext,
                          getString(R.string.error_during_jpeg_export_with_reason, e.getMessage()),
                          Toast.LENGTH_SHORT);
                    });
              } finally {
                postToUiSafe(
                    () -> {
                      exportViewModel.setExporting(false);
                      exportViewModel.setExportProgress(0);
                      exportViewModel.setExportProgressMax(0);
                      maybeAutoNewScan();
                    });
              }
            })
        .start();
  }

  /** Performs a multi-image ZIP export for JPEG when there are multiple pages. */
  private void performJpegZipExport() {
    JpegExportOptions.Mode mode = ExportPrefsHelper.resolveJpegMode(requireContext());

    final Uri selectedLocation = exportViewModel.getSelectedFileLocation().getValue();
    if (selectedLocation == null) {
      UIUtils.showToast(
          requireContext(), getString(R.string.no_target_selected), Toast.LENGTH_SHORT);
      return;
    }
    final List<CompletedScan> pages =
        exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
    if (pages == null || pages.size() <= 1) {
      UIUtils.showToast(
          requireContext(), getString(R.string.multipage_not_implemented), Toast.LENGTH_SHORT);
      return;
    }
    final Context appContext = requireContext().getApplicationContext();
    exportViewModel.setExporting(true);
    // A11y: announce export start (ZIP)
    if (isAdded()) {
      View rv = getView();
      if (rv != null) {
        A11yUtils.announce(rv, getString(R.string.export_started));
      }
    }
    exportViewModel.setTxtExportUri(null);
    // Disable Share at the start of export; it will be re-enabled only on success
    setShareButtonsEnabled(false);
    lastExportedDocumentUri = null;
    lastExportedPdfName = null;

    final JpegExportOptions.Mode finalMode = mode;
    new Thread(
            () -> {
              java.util.zip.ZipOutputStream zos = null;
              boolean failed = false;
              // Initialize progress for ZIP multi-image export
              final int totalPages = (pages == null) ? 0 : pages.size();
              postToUiSafe(
                  () -> {
                    exportViewModel.setExportProgressMax(totalPages);
                    exportViewModel.setExportProgress(0);
                  });
              try {
                JpegExportOptions options = new JpegExportOptions();
                options.mode = finalMode;
                options.forceGrayscaleJpeg = ExportPrefsHelper.isJpegOutputGrayscale(appContext);
                options.cleanupMode = ExportPrefsHelper.resolveCleanupMode(appContext);

                OutputStream os =
                    de.schliweb.makeacopy.utils.infra.FileUtils.openOutputStreamTruncating(
                        appContext.getContentResolver(), selectedLocation);
                if (os == null) throw new RuntimeException("Failed to open ZIP output stream");
                zos = new java.util.zip.ZipOutputStream(os);

                int idx = 1;
                for (CompletedScan s : pages) {
                  if (s == null) continue;
                  // Locale.ROOT: the entry names keep ASCII digits in every device language
                  String name = String.format(Locale.ROOT, "page_%03d.jpg", idx);
                  Bitmap pageBmp = s.inMemoryBitmap();
                  boolean loadedFromFile = false;
                  if (pageBmp == null) {
                    String p = s.filePath();
                    if (p != null) {
                      try {
                        // Decode full-res without implicit EXIF rotation; baked files are visually
                        // upright
                        pageBmp = ImageDecodeUtils.decodeFull(p);
                        loadedFromFile = (pageBmp != null);
                      } catch (Exception e) {
                        Log.w(TAG, "ZIP export: decodeFull failed for " + LogSafe.path(p), e);
                      }
                    }
                  }
                  if (pageBmp == null) {
                    // A page that cannot be loaded fails the export. An empty entry under a
                    // success message would only be noticed when the archive is opened.
                    throw new java.io.IOException("Page " + idx + " could not be loaded");
                  }
                  final Bitmap decoded = loadedFromFile ? pageBmp : null;
                  zos.putNextEntry(new java.util.zip.ZipEntry(name));
                  int deg = s.rotationDeg();
                  String orientationMode = s.orientationMode();
                  boolean shouldRotate =
                      RotationPolicy.shouldRotateForExport(loadedFromFile, orientationMode, deg);
                  if (shouldRotate) {
                    try {
                      android.graphics.Matrix m = new android.graphics.Matrix();
                      m.postRotate(((deg % 360) + 360) % 360);
                      Bitmap rotated =
                          android.graphics.Bitmap.createBitmap(
                              pageBmp, 0, 0, pageBmp.getWidth(), pageBmp.getHeight(), m, true);
                      if (rotated != pageBmp) pageBmp = rotated;
                    } catch (Exception e) {
                      Log.w(TAG, "ZIP export: rotation failed, keeping original", e);
                    }
                  }
                  boolean ok = JpegExporter.exportToStream(appContext, pageBmp, options, zos);
                  zos.closeEntry();
                  if (!ok) throw new RuntimeException("Failed to encode " + name);
                  // Recycle if this bitmap was not the session's in-memory reference
                  if (s.inMemoryBitmap() != pageBmp && pageBmp != null && !pageBmp.isRecycled()) {
                    pageBmp.recycle();
                  }
                  if (decoded != null && decoded != pageBmp && !decoded.isRecycled()) {
                    decoded.recycle();
                  }
                  // Update progress after each page
                  final int done = idx;
                  postToUiSafe(() -> exportViewModel.setExportProgress(done));
                  idx++;
                }
                zos.finish();
                zos.flush();

                Uri exportUri = selectedLocation;
                postToUiSafe(
                    () -> {
                      if (exportUri != null) {
                        lastExportedDocumentUri = exportUri;
                        // Persist SAF permission so the file stays readable after app restarts
                        persistUriPermission(exportUri);
                        String displayName =
                            FileUtils.getDisplayNameFromUri(requireContext(), exportUri);
                        lastExportedPdfName = displayName;
                        setShareButtonsEnabled(true);
                        UIUtils.showToast(
                            appContext,
                            getString(R.string.zip_exported, displayName),
                            Toast.LENGTH_LONG);

                        // Begin: index exported multi-page scan in background (feature-guarded via
                        // service locator)
                        indexScanLibraryAsync(displayName, totalPages, exportUri);
                        markDocumentExportedAsync();
                        // End: index
                        startTxtExport(
                            Boolean.TRUE.equals(exportViewModel.isIncludeOcr().getValue()),
                            inboxExportInProgress);
                      } else {
                        lastExportedDocumentUri = null;
                        setShareButtonsEnabled(false);
                        UIUtils.showToast(
                            appContext,
                            getString(R.string.failed_to_export_zip),
                            Toast.LENGTH_SHORT);
                      }
                    });
              } catch (Exception e) {
                Log.e(TAG, "Error during ZIP export", e);
                failed = true;
                postToUiSafe(
                    () -> {
                      lastExportedDocumentUri = null;
                      setShareButtonsEnabled(false);
                      UIUtils.showToast(
                          appContext,
                          getString(R.string.error_during_zip_export_with_reason, e.getMessage()),
                          Toast.LENGTH_SHORT);
                    });
              } finally {
                if (zos != null) {
                  try {
                    zos.close();
                  } catch (Exception ignore) {
                    // Best-effort; failure is non-critical
                  }
                }
                // After the stream is closed, so nothing is written to the removed file
                if (failed) FileUtils.deleteFailedExportTarget(appContext, selectedLocation);
                postToUiSafe(
                    () -> {
                      exportViewModel.setExporting(false);
                      exportViewModel.setExportProgress(0);
                      exportViewModel.setExportProgressMax(0);
                      maybeAutoNewScan();
                    });
              }
            })
        .start();
  }

  /**
   * Exports the TXT companion file after a successful document export — but only when there is a
   * real OCR result. With "Skip OCR" (or a failed/empty recognition) no TXT file is created, no
   * matter how "Include TXT" is set; otherwise the file picker would produce an empty file.
   */
  private void startTxtExport(boolean includeTxt, boolean inboxMode) {
    String ocrText =
        ExportTxtHelper.collectOcrText(
            exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null,
            getOcrTextFromState(),
            this::ocrStateBelongsTo);
    switch (ExportTxtHelper.decideTxtExport(includeTxt, inboxMode, ocrText)) {
      case INBOX:
        // Inbox Mode: export TXT directly to inbox without file picker
        exportTxtToInbox();
        break;
      case PICKER:
        // Normal mode: show file picker for TXT and defer the assignment snackbar until the TXT
        // has been saved
        deferAssignUntilTxt = true;
        launchTxtFileCreation();
        break;
      default:
        if (includeTxt) Log.d(TAG, "startTxtExport: no OCR result, skipping TXT export");
        break;
    }
  }

  /**
   * Launches the process to create a TXT file with a generated name based on the last exported PDF
   * name or a default timestamp.
   *
   * <p>- If the last exported PDF name (`lastExportedPdfName`) is `null`, a default file name is
   * generated using the current timestamp in the format "yyyyMMdd_HHmmss" with a "DOC_" prefix. -
   * If a valid PDF name exists, it is used as the base name, after removing the ".pdf" extension. -
   * In case of an exception during name processing, a fallback file name based on the timestamp is
   * used. - A ".txt" suffix is appended to the final base name, and the resulting file name is
   * provided to the `createTxtDocumentLauncher` to trigger the TXT file creation process.
   */
  private void launchTxtFileCreation() {
    String pdfName = lastExportedPdfName;
    if (pdfName == null) {
      pdfName = buildDefaultBaseName();
    } else {
      // Strip one extension (handles .pdf, .jpg, .jpeg, .zip, etc.)
      pdfName = stripOneExtension(pdfName);
    }
    String txtFileName = pdfName + ".txt";
    createTxtDocumentLauncher.launch(txtFileName);
  }

  /**
   * Exports the OCR text as a TXT file directly into the Inbox directory, bypassing the file
   * picker. Uses the same base name as the last exported PDF/JPEG with a {@code .txt} extension.
   */
  private void exportTxtToInbox() {
    Context ctx = getContext();
    if (ctx == null) return;
    String inboxUriStr = ExportPrefsHelper.getInboxUri(ctx);
    if (inboxUriStr == null) {
      Log.w(TAG, "exportTxtToInbox: no inbox URI configured");
      return;
    }
    Uri inboxTreeUri = Uri.parse(inboxUriStr);
    String baseName = lastExportedPdfName;
    if (baseName == null) {
      baseName = buildDefaultBaseName();
    } else {
      baseName = stripOneExtension(baseName);
    }
    Uri txtUri = InboxExporter.createFileInInbox(ctx, inboxTreeUri, "text/plain", baseName, ".txt");
    if (txtUri != null) {
      txtUri = FileUtils.ensureExtension(ctx, txtUri, ".txt");
      exportOcrTextToTxt(txtUri);
    } else {
      Log.w(TAG, "exportTxtToInbox: failed to create TXT file in inbox");
    }
  }

  /**
   * Exports the OCR text to a specified TXT file in the given URI. This method retrieves the OCR
   * text from the current state and writes it to the provided TXT file URI. If the OCR text is not
   * available or the output stream cannot be opened, it logs an error or displays a message to the
   * user. On successful export, the URI of the exported TXT file is saved, and a confirmation
   * message is shown to the user.
   *
   * @param txtUri The URI of the TXT file where the OCR text will be exported. If null, the method
   *     will exit without performing any actions.
   */
  private void exportOcrTextToTxt(Uri txtUri) {
    ExportTxtHelper.exportOcrTextToTxt(
        requireContext(),
        exportViewModel,
        exportSessionViewModel,
        txtUri,
        getOcrTextFromState(),
        this::ocrStateBelongsTo,
        () -> deferAssignUntilTxt = false);
  }

  // ===== Session 3: persistent DocumentSession wiring =====

  /**
   * Returns the currently active/previewed page, falling back to the single page when the session
   * has exactly one entry. Used by the edit entry points.
   */
  private CompletedScan getActivePageForEdit() {
    if (exportSessionViewModel == null) return null;
    List<CompletedScan> pages = exportSessionViewModel.getPages().getValue();
    if (pages == null || pages.isEmpty()) return null;
    int idx = activeSessionPageIndex;
    if (idx < 0 || idx >= pages.size()) idx = findActivePageIndex();
    if ((idx < 0 || idx >= pages.size()) && pages.size() == 1) idx = 0;
    if (idx < 0 || idx >= pages.size()) return null;
    return pages.get(idx);
  }

  /**
   * Opens the crop editor on the ORIGINAL (un-cropped) image of a page, with the trapezoid and
   * rotation of its last accepted crop restored. Feeds the same CropViewModel state as the fresh
   * page Re-Edit, so CropFragment handles both identically.
   *
   * @return {@code false} when no crop source was kept for the page (e.g. PDF import, pages
   *     persisted before crop sources existed); the caller then falls back
   */
  private boolean startOriginalPageEdit(View v, CompletedScan page) {
    if (page == null || page.id() == null) return false;
    Context ctx = getContext();
    if (ctx == null) return false;
    CropSourceStore.CropSource source = CropSourceStore.load(ctx, page.id());
    if (source == null) return false;
    Bitmap original = ImageLoader.decode(ctx, source.originalPath(), null);
    if (original == null) {
      Log.w(TAG, "startOriginalPageEdit: decode failed for " + LogSafe.path(source.originalPath()));
      return false;
    }
    // Start from the unrotated original; CropFragment re-applies the accepted rotation first and
    // then restores the corners, which live in the rotated coordinate space.
    cropViewModel.setUserRotationDegrees(0);
    cropViewModel.setLastAcceptedUserRotationDeg(source.userRotationDeg());
    cropViewModel.setLastAcceptedCornersOriginal(source.corners());
    cropViewModel.setLastAcceptedDewarp(source.dewarp());
    cropViewModel.setOriginalImageBitmap(original);
    cropViewModel.setImageCropped(false);
    cropViewModel.setImageBitmap(original);
    cropViewModel.setReEditFromOriginal(true);
    cropViewModel.setCameFromExport(true);
    cropViewModel.setReEditPageIndex(findActivePageIndex());
    cropViewModel.setReEditPageId(page.id());
    try {
      Navigation.findNavController(v).navigate(R.id.navigation_crop);
    } catch (Throwable t) {
      Log.w(TAG, "Original page edit navigation failed", t);
      cropViewModel.setCameFromExport(false);
      cropViewModel.setReEditPageIndex(-1);
      cropViewModel.setReEditPageId(null);
    }
    return true;
  }

  /**
   * Session 3: opens the existing single-page crop editor for a persisted page. The persisted
   * page.jpg is decoded as the editing source (the authoritative working copy — no re-render from
   * an original PDF), previous trapezoid state is cleared and the stable page id is recorded so the
   * editor return path updates the SAME page (no new page id).
   */
  private void startPersistedPageEdit(View v, CompletedScan page) {
    if (page == null || page.filePath() == null) return;
    Bitmap src = null;
    try {
      src = android.graphics.BitmapFactory.decodeFile(page.filePath());
    } catch (Throwable t) {
      Log.w(TAG, "startPersistedPageEdit: decode failed", t);
    }
    if (src == null) {
      UIUtils.showToast(
          requireContext(), getString(R.string.edit_crop_original_unavailable), Toast.LENGTH_SHORT);
      return;
    }
    // The persisted page is already baked (rotation 0) — reset editor state so CropFragment
    // starts from the stored image with default corner detection.
    cropViewModel.setUserRotationDegrees(0);
    cropViewModel.setLastAcceptedUserRotationDeg(0);
    cropViewModel.setLastAcceptedCornersOriginal(null);
    cropViewModel.setLastAcceptedDewarp(null);
    cropViewModel.setOriginalImageBitmap(src);
    cropViewModel.setImageCropped(false);
    cropViewModel.setImageBitmap(src);
    cropViewModel.setReEditFromOriginal(false);
    cropViewModel.setCameFromExport(true);
    cropViewModel.setReEditPageIndex(findActivePageIndex());
    cropViewModel.setReEditPageId(page.id());
    try {
      Navigation.findNavController(v).navigate(R.id.navigation_crop);
    } catch (Throwable t) {
      Log.w(TAG, "Persisted page edit navigation failed", t);
      cropViewModel.setCameFromExport(false);
      cropViewModel.setReEditPageIndex(-1);
      cropViewModel.setReEditPageId(null);
    }
  }

  /**
   * Session 3: persists the ordered page ids of the runtime session into the active
   * DocumentSession. The document id is generated eagerly on the main thread (race-free), so all
   * page sources (camera seed, PDF import, add page) funnel through this single sync point. Empty
   * lists are ignored here — explicit discards go through {@link
   * #discardActiveDocumentSessionAsync()}.
   */
  private void syncDocumentSessionAsync(List<CompletedScan> pages) {
    if (exportSessionViewModel == null) return;
    Context c = getContext();
    if (c == null) return;
    final Context app = c.getApplicationContext();
    final ArrayList<String> ids = new ArrayList<>();
    if (pages != null) {
      for (CompletedScan s : pages) {
        if (s != null && s.id() != null) ids.add(s.id());
      }
    }
    if (ids.isEmpty()) return;
    if (exportSessionViewModel.getDocumentId() == null) {
      exportSessionViewModel.setDocumentId(java.util.UUID.randomUUID().toString());
    }
    final String docId = exportSessionViewModel.getDocumentId();
    documentSessionExecutor.execute(
        () -> {
          try {
            de.schliweb.makeacopy.data.DocumentSessionRepository.get(app).upsertActive(docId, ids);
          } catch (Throwable t) {
            Log.w(TAG, "DocumentSession sync failed", t);
          }
        });
  }

  /**
   * Records the document as exported with its current pages, so the camera does not offer it as
   * unfinished after a restart. Runs on the session executor after any pending sync of the same
   * pages; changing the pages afterwards makes it unfinished again.
   */
  private void markDocumentExportedAsync() {
    Context c = getContext();
    if (c == null || exportSessionViewModel == null) return;
    final Context app = c.getApplicationContext();
    final String docId = exportSessionViewModel.getDocumentId();
    final List<CompletedScan> pages = exportSessionViewModel.getPages().getValue();
    if (docId == null || pages == null) return;
    final ArrayList<String> ids = new ArrayList<>();
    for (CompletedScan s : pages) {
      if (s != null && s.id() != null) ids.add(s.id());
    }
    documentSessionExecutor.execute(
        () -> {
          try {
            de.schliweb.makeacopy.data.DocumentSessionRepository.get(app).markExported(docId, ids);
          } catch (Throwable t) {
            Log.w(TAG, "DocumentSession markExported failed", t);
          }
        });
  }

  /**
   * Session 3: restores the active persisted DocumentSession into the runtime session (after
   * process death / app restart). Missing pages are skipped and the session is repaired by the
   * repository; the persisted page order is preserved. No in-memory bitmaps are required — the
   * preview loads lazily from the persisted files.
   */
  private void restoreDocumentSessionAsync() {
    Context c = getContext();
    if (c == null) return;
    final Context app = c.getApplicationContext();
    documentSessionExecutor.execute(
        () -> {
          try {
            de.schliweb.makeacopy.data.DocumentSessionRepository repo =
                de.schliweb.makeacopy.data.DocumentSessionRepository.get(app);
            de.schliweb.makeacopy.data.DocumentSession session = repo.getActiveSession();
            if (session == null) return;
            final List<CompletedScan> resolved =
                repo.resolveActivePages(de.schliweb.makeacopy.data.CompletedScansRegistry.get(app));
            if (resolved.isEmpty()) return;
            final String docId = session.documentId();
            postToUiSafe(
                () -> {
                  if (exportSessionViewModel == null) return;
                  List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
                  if (cur != null && !cur.isEmpty()) return; // runtime session took over meanwhile
                  exportSessionViewModel.setDocumentId(docId);
                  activeSessionPageIndex = 0;
                  exportSessionViewModel.addAll(resolved);
                  Log.i(
                      TAG,
                      "Restored DocumentSession " + docId + " with " + resolved.size() + " pages");
                  if (isAdded()) resumeInterruptedBackgroundOcr();
                });
          } catch (Throwable t) {
            Log.w(TAG, "DocumentSession restore failed", t);
          }
        });
  }

  /**
   * Session 3: explicit discard of the current document draft (user navigated back / cleared the
   * multipage session). Deletes the persisted DocumentSession; the underlying CompletedScans follow
   * the existing registry cleanup policy and are NOT deleted here.
   */
  private void discardActiveDocumentSessionAsync() {
    Context c = getContext();
    if (c == null) return;
    final Context app = c.getApplicationContext();
    final String docId =
        exportSessionViewModel != null ? exportSessionViewModel.getDocumentId() : null;
    if (exportSessionViewModel != null) exportSessionViewModel.setDocumentId(null);
    documentSessionExecutor.execute(
        () -> {
          try {
            de.schliweb.makeacopy.data.DocumentSessionRepository repo =
                de.schliweb.makeacopy.data.DocumentSessionRepository.get(app);
            if (docId != null) {
              repo.delete(docId);
            } else {
              repo.endActiveSession(true);
            }
          } catch (Throwable t) {
            Log.w(TAG, "DocumentSession discard failed", t);
          }
        });
  }

  // Insert-Hook implementation: persist a newly added CompletedScan to app storage and registry
  private void persistCompletedScanAsync(CompletedScan s) {
    if (s == null || s.id() == null || s.inMemoryBitmap() == null) return;
    final android.content.Context appContext = requireContext().getApplicationContext();
    final String id = s.id();
    // Respect user preference: Skip OCR (export only)
    // OCR in the background: the page comes without OCR as well and is read once it is on disk
    final boolean backgroundOcr = ExportPrefsHelper.isOcrInBackground(requireContext());
    boolean skipOcrPref = backgroundOcr || ExportPrefsHelper.isSkipOcr(requireContext());
    // Capture current in-memory OCR text/words at call time unless Skip OCR is enabled
    final String ocrTextAtCall = skipOcrPref ? null : getOcrTextFromState();
    final java.util.List<RecognizedWord> ocrWordsAtCall =
        skipOcrPref ? null : getOcrWordsFromState();
    final String backgroundOcrLanguage = backgroundOcr ? BackgroundOcr.language(appContext) : null;
    final de.schliweb.makeacopy.ui.export.session.ExportSessionViewModel sessionForOcr =
        exportSessionViewModel;
    final javax.inject.Provider<OCRHelper> helperForOcr = ocrHelperProvider;
    // Pending from now on, so an export started before the page is on disk waits as well
    if (backgroundOcr) sessionForOcr.requestBackgroundOcr(id);
    // Capture the crop source at call time as well: CameraViewModel/CropViewModel only describe
    // THIS page until the next capture. Only a page that went through the crop step has one.
    final android.graphics.PointF[] cornersAtCall =
        Boolean.TRUE.equals(cropViewModel.isImageCropped().getValue())
            ? cropViewModel.getLastAcceptedCornersOriginal().getValue()
            : null;
    final Integer acceptedRotation = cropViewModel.getLastAcceptedUserRotationDeg().getValue();
    final int rotationAtCall = acceptedRotation != null ? acceptedRotation : 0;
    final de.schliweb.makeacopy.utils.image.DewarpState dewarpAtCall =
        cornersAtCall != null ? cropViewModel.getLastAcceptedDewarp() : null;
    final String originalPathAtCall = capturedImagePath();
    final Uri originalUriAtCall = capturedImageUri();
    new Thread(
            () -> {
              try {
                // Keep the original first, while the capture file is guaranteed to still exist
                if (cornersAtCall != null) {
                  CropSourceStore.save(
                      appContext,
                      id,
                      originalPathAtCall,
                      originalUriAtCall,
                      cornersAtCall,
                      rotationAtCall,
                      dewarpAtCall);
                }
                // Persist scan (page.jpg, thumb.jpg, and optional OCR artifacts) and insert into
                // registry
                CompletedScan persisted =
                    ScanPersister.persist(appContext, s, ocrTextAtCall, ocrWordsAtCall);

                // Update current session item so the filmstrip badge reflects OCR immediately
                final String finalOcrPath = persisted.ocrTextPath();
                final String finalOcrFormat = persisted.ocrFormat();
                // The session belongs to the activity and outlives this screen. The update must
                // not be dropped when the user has already moved on ("Add page" right after the
                // scan): the page would stay without its file and OCR paths for good.
                mainHandler.post(
                    () -> {
                      List<CompletedScan> cur = sessionForOcr.getPages().getValue();
                      if (cur == null) return;
                      for (int i = 0; i < cur.size(); i++) {
                        CompletedScan it = cur.get(i);
                        if (it != null && id.equals(it.id())) {
                          CompletedScan updated =
                              new CompletedScan(
                                  it.id(),
                                  persisted.filePath(),
                                  it.rotationDeg(),
                                  finalOcrPath,
                                  finalOcrFormat,
                                  it.thumbPath() != null ? it.thumbPath() : persisted.thumbPath(),
                                  it.createdAt(),
                                  it.widthPx(),
                                  it.heightPx(),
                                  it.inMemoryBitmap(),
                                  persisted.schemaVersion(),
                                  persisted.orientationMode());
                          sessionForOcr.updateAt(i, updated);
                          break;
                        }
                      }
                      if (isAdded() && binding != null) {
                        releasePersistedPageBitmaps();
                      } else {
                        Log.d(
                            TAG, "persistCompletedScan: session updated after the screen was left");
                      }
                    });
                // After the session update above was posted, so the job's result arrives later.
                // Started from this thread: it must not depend on the screen still being shown.
                if (backgroundOcr) {
                  BackgroundOcr.start(
                      appContext, sessionForOcr, id, backgroundOcrLanguage, helperForOcr::get);
                }
              } catch (Exception e) {
                Log.w(TAG, "Persist scan failed", e);
                if (backgroundOcr) {
                  sessionForOcr.backgroundOcrDone(id);
                  postToUiSafe(() -> exportOcrWait.onJobFinished(id));
                }
              }
            })
        .start();
  }

  /**
   * Shares the last exported document along with an optional corresponding text (TXT) file if
   * available.
   *
   * <p>This method prepares an Intent to share the exported document, ensuring compatibility with
   * PDF and TXT file formats. If the last exported document URI is null, it displays a message
   * notifying the user to export a document before attempting to share.
   *
   * <p>Key functionality: - Validates the presence of a document to share. Displays a notification
   * if no document is available. - Retrieves the file name and optionally locates a corresponding
   * TXT file for sharing. - Configures the sharing intent based on the presence or absence of a TXT
   * file: - If a TXT file exists, prepares a multiple-file sharing intent including both the PDF
   * and TXT files. - If no TXT file exists, prepares a single-file sharing intent for the PDF file
   * only. - Handles file URIs consistently, using a file provider if necessary to ensure secure
   * content access. - Sets intent details such as the title, subject, shared text, and necessary
   * permissions. - Initiates a system UI to allow users to choose a sharing destination from
   * available apps.
   *
   * <p>Includes robust error handling to catch and log exceptions, displaying appropriate user
   * feedback when sharing fails.
   */
  private void runInlineOcrForPage(int position) {
    List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
    if (cur == null || position < 0 || position >= cur.size()) return;
    CompletedScan s = cur.get(position);
    if (s == null) return;
    // Enqueue background OCR job for this page id. UI will be updated when the job broadcasts
    // completion.
    UIUtils.showToast(
        requireContext(), getString(R.string.ocr_processing_started), Toast.LENGTH_SHORT);
    ocrJobsAwaitingResult.add(s.id());
    de.schliweb.makeacopy.jobs.OcrBackgroundJobs.enqueueReprocess(
        requireContext().getApplicationContext(),
        s.id(),
        resolveOcrLanguage(),
        () -> ocrHelperProvider.get());
  }

  /** SharedPreferences file shared with the OCR screen's language selection. */
  private static final String OCR_PREFS_NAME = "export_options";

  /** Preference key for the persisted OCR language spec (kept in sync with OCRFragment). */
  private static final String PREF_KEY_OCR_LANG = "ocr_language";

  /**
   * Resolves the OCR language used for inline/batch OCR: ViewModel state first, then the persisted
   * preference from the OCR screen, finally a sensible system-based default.
   */
  private String resolveOcrLanguage() {
    de.schliweb.makeacopy.ui.ocr.OCRViewModel.OcrUiState st = ocrViewModel.getState().getValue();
    Context ctx = requireContext();
    // The view model starts with "eng", which is no language group; only the OCR screen or the
    // picker here puts a real choice into it.
    return BackgroundOcr.offeredOrDefault(
        OCRUtils.withoutRetiredGroups(st != null ? st.language() : null),
        java.util.Arrays.asList(OcrModelManager.getAvailableLanguageCodes(ctx)),
        () -> BackgroundOcr.language(ctx));
  }

  /**
   * Persists the given OCR language spec (preference + ViewModel) so that subsequent inline/batch
   * OCR runs use it, then re-opens the OCR batch options for the given page.
   */
  private void applyOcrLanguage(String langSpec, int position) {
    if (langSpec == null || langSpec.trim().isEmpty()) return;
    ocrViewModel.setLanguage(langSpec);
    try {
      requireContext()
          .getSharedPreferences(OCR_PREFS_NAME, Context.MODE_PRIVATE)
          .edit()
          .putString(PREF_KEY_OCR_LANG, langSpec)
          .apply();
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
    showOcrBatchOptions(position);
  }

  /**
   * Lets the user change the OCR language directly from the export screen (multi-page sessions have
   * no other way to reach the OCR screen's language selection). Mirrors OCRFragment's single-choice
   * dialog.
   */
  private void showOcrLanguagePicker(int position) {
    final String[] codes = OcrModelManager.getAvailableLanguageCodes(requireContext());
    final String[] displayNames = new String[codes.length];
    for (int i = 0; i < codes.length; i++) {
      displayNames[i] = OCRUtils.codeToDisplayName(requireContext(), codes[i]);
    }
    final List<String> selected = new ArrayList<>();
    String current = resolveOcrLanguage();
    if (current != null) {
      for (String part : current.split("\\+", -1)) {
        String trimmed = part.trim();
        if (!trimmed.isEmpty() && !selected.contains(trimmed)) selected.add(trimmed);
      }
    }
    int checkedItem = -1;
    if (!selected.isEmpty()) {
      for (int i = 0; i < codes.length; i++) {
        if (codes[i].equals(selected.get(0))) {
          checkedItem = i;
          break;
        }
      }
    }
    new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.select_ocr_languages)
        .setSingleChoiceItems(
            displayNames,
            checkedItem,
            (dlg, which) -> {
              dlg.dismiss();
              applyOcrLanguage(codes[which], position);
            })
        .setNegativeButton(android.R.string.cancel, null)
        .show();
  }

  /**
   * Entry point for the per-page OCR badge. For single-page sessions this behaves like before
   * (inline OCR for the tapped page). For multi-page sessions the user can choose between OCR for
   * the current page, a page selection, all pages ("OCR all" skips pages that already have a
   * complete OCR result), or changing the OCR language used for these runs.
   */
  private void showOcrBatchOptions(int position) {
    List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
    if (cur == null || position < 0 || position >= cur.size()) return;
    if (ocrBatchController != null && ocrBatchController.isRunning()) {
      UIUtils.showToast(
          requireContext(), getString(R.string.ocr_batch_already_running), Toast.LENGTH_SHORT);
      return;
    }
    final boolean multi = cur.size() > 1;
    List<String> labels = new ArrayList<>();
    List<Runnable> actions = new ArrayList<>();
    labels.add(getString(R.string.ocr_batch_option_current));
    actions.add(() -> runInlineOcrForPage(position));
    if (multi) {
      labels.add(getString(R.string.ocr_batch_option_selected));
      actions.add(() -> showOcrPagePicker(position));
      labels.add(getString(R.string.ocr_batch_option_all));
      actions.add(this::startOcrAll);
    }
    labels.add(
        getString(
            R.string.ocr_batch_option_language,
            OCRUtils.codeToDisplayName(requireContext(), resolveOcrLanguage())));
    actions.add(() -> showOcrLanguagePicker(position));
    if (FeatureFlags.isOcrReviewEnabled() && hasReviewableOcr(cur.get(position))) {
      labels.add(getString(R.string.ocr_batch_option_review));
      actions.add(() -> openReviewForPage(position));
    }
    new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.ocr_batch_title)
        .setItems(labels.toArray(new String[0]), (dlg, which) -> actions.get(which).run())
        .setNegativeButton(android.R.string.cancel, null)
        .show();
  }

  /** Whether the page has OCR words that the Review screen can show (in memory or persisted). */
  private boolean hasReviewableOcr(CompletedScan page) {
    if (page == null || page.id() == null) return false;
    if (ocrStateBelongsTo(page)) {
      List<RecognizedWord> words = getOcrWordsFromState();
      if (words != null && !words.isEmpty()) return true;
    }
    if (page.ocrTextPath() == null) return false;
    File dir = PageOcrFiles.dir(requireContext(), page.id());
    return new File(dir, PageOcrFiles.WORDS_FILE).isFile()
        || new File(dir, PageOcrFiles.EDITED_FILE).isFile();
  }

  /**
   * Opens the OCR Review for a session page (#100, #102). A save there writes the page's persisted
   * OCR result, which the PDF text layer, the TXT export and the library read. The page that last
   * went through the scan flow is reviewed from the in-memory OCR state on the crop image, like
   * from the OCR screen; any other page from its persisted words on its own upright image.
   */
  private void openReviewForPage(int position) {
    List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
    if (cur == null || position < 0 || position >= cur.size()) return;
    final CompletedScan page = cur.get(position);
    if (page == null || page.id() == null) return;
    final de.schliweb.makeacopy.ui.ocr.review.OcrReviewViewModel rv =
        new ViewModelProvider(requireActivity())
            .get(de.schliweb.makeacopy.ui.ocr.review.OcrReviewViewModel.class);
    if (ocrStateBelongsTo(page)) {
      rv.setPage(page.id(), null, true);
      rv.setDoc(
          de.schliweb.makeacopy.ui.ocr.review.model.OcrDocMapper.fromState(
              ocrViewModel.getState().getValue()));
      navigateToReview();
      return;
    }
    new Thread(
            () -> {
              List<RecognizedWord> words = loadWordsForSessionPage(page);
              Bitmap image = de.schliweb.makeacopy.jobs.OcrBackgroundJobs.loadUprightBitmap(page);
              postToUiSafe(
                  () -> {
                    if (words == null || words.isEmpty() || image == null) {
                      UIUtils.showToast(
                          requireContext(),
                          getString(R.string.ocr_review_no_text),
                          Toast.LENGTH_SHORT);
                      return;
                    }
                    rv.setPage(page.id(), image, false);
                    rv.setDoc(
                        de.schliweb.makeacopy.ui.ocr.review.model.OcrDocMapper.fromWords(
                            words, image.getWidth(), image.getHeight()));
                    navigateToReview();
                  });
            })
        .start();
  }

  private void navigateToReview() {
    try {
      Navigation.findNavController(requireView()).navigate(R.id.navigation_review);
    } catch (IllegalArgumentException | IllegalStateException ignored) {
      // Best-effort; failure is non-critical
    }
  }

  /** Multi-choice page picker for "OCR selected pages" (reuses the picker UX pattern). */
  private void showOcrPagePicker(int preselectedPosition) {
    List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
    if (cur == null || cur.isEmpty()) return;
    final int n = cur.size();
    final String[] labels = new String[n];
    final boolean[] checked = new boolean[n];
    for (int i = 0; i < n; i++) {
      labels[i] = getString(R.string.page_n_of_m, i + 1, n);
      checked[i] = (i == preselectedPosition);
    }
    final List<CompletedScan> snapshot = new ArrayList<>(cur);
    new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.ocr_batch_select_pages)
        .setMultiChoiceItems(labels, checked, (dlg, which, isChecked) -> checked[which] = isChecked)
        .setPositiveButton(
            R.string.ocr_batch_title,
            (dlg, w) -> {
              List<String> ids = new ArrayList<>();
              for (int i = 0; i < n; i++) {
                CompletedScan s = snapshot.get(i);
                if (checked[i] && s != null && s.id() != null) ids.add(s.id());
              }
              if (!ids.isEmpty()) startOcrBatch(ids);
            })
        .setNegativeButton(android.R.string.cancel, null)
        .show();
  }

  /**
   * Starts "OCR all": processes every session page that does not yet have a complete OCR result.
   * Pages with {@code OCR_COMPLETE} status are skipped by design (re-OCR remains available via the
   * explicit per-page/selected actions).
   */
  private void startOcrAll() {
    List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
    if (cur == null || cur.isEmpty()) return;
    List<String> ids = new ArrayList<>();
    for (CompletedScan s : cur) {
      if (s == null || s.id() == null) continue;
      if (CompletedScan.STATUS_OCR_COMPLETE.equals(s.pageStatus())) {
        continue; // already has OCR → skip by default
      }
      ids.add(s.id());
    }
    if (ids.isEmpty()) {
      UIUtils.showToast(
          requireContext(), getString(R.string.ocr_batch_nothing_to_do), Toast.LENGTH_SHORT);
      return;
    }
    startOcrBatch(ids);
  }

  /** Starts a sequential OCR batch over the given stable page ids. */
  private void startOcrBatch(List<String> pageIds) {
    if (pageIds == null || pageIds.isEmpty()) return;
    if (ocrBatchController != null && ocrBatchController.isRunning()) {
      UIUtils.showToast(
          requireContext(), getString(R.string.ocr_batch_already_running), Toast.LENGTH_SHORT);
      return;
    }
    final Context appContext = requireContext().getApplicationContext();
    final String lang = resolveOcrLanguage();

    ocrBatchController =
        new de.schliweb.makeacopy.jobs.OcrBatchController(
            new de.schliweb.makeacopy.jobs.OcrBatchController.JobStarter() {
              @Override
              public void startOcr(String pageId) {
                ocrJobsAwaitingResult.add(pageId);
                de.schliweb.makeacopy.jobs.OcrBackgroundJobs.enqueueReprocess(
                    appContext, pageId, lang, () -> ocrHelperProvider.get());
              }

              @Override
              public void cancelOcr(String pageId) {
                de.schliweb.makeacopy.jobs.OcrBackgroundJobs.cancel(pageId);
              }
            },
            pageId -> {
              // Deleted pages are skipped: the batch works with stable ids, not positions.
              List<CompletedScan> pages = exportSessionViewModel.getPages().getValue();
              if (pages == null) return false;
              for (CompletedScan s : pages) {
                if (s != null && pageId.equals(s.id())) return true;
              }
              return false;
            },
            new de.schliweb.makeacopy.jobs.OcrBatchController.Listener() {
              @Override
              public void onPageStarted(String pageId, int pos, int total) {
                postToUiSafe(() -> updateOcrBatchProgress(pos, total));
              }

              @Override
              public void onPageFinished(String pageId, boolean success, int finished, int total) {
                if (!success) {
                  postToUiSafe(() -> markSessionPageOcrFailed(pageId));
                }
              }

              @Override
              public void onBatchFinished(
                  de.schliweb.makeacopy.jobs.OcrBatchController.Summary summary) {
                postToUiSafe(() -> onOcrBatchFinished(summary));
              }
            });
    showOcrBatchProgressDialog(pageIds.size());
    ocrBatchController.start(pageIds);
  }

  /** Reflects a persisted OCR failure in the in-memory session entry (badge/status). */
  private void markSessionPageOcrFailed(String pageId) {
    if (exportSessionViewModel == null || pageId == null) return;
    List<CompletedScan> cur = exportSessionViewModel.getPages().getValue();
    if (cur == null) return;
    for (int i = 0; i < cur.size(); i++) {
      CompletedScan it = cur.get(i);
      if (it != null && pageId.equals(it.id())) {
        exportSessionViewModel.updateAt(
            i,
            new CompletedScan(
                it.id(),
                it.filePath(),
                it.rotationDeg(),
                it.ocrTextPath(),
                it.ocrFormat(),
                it.thumbPath(),
                it.createdAt(),
                it.widthPx(),
                it.heightPx(),
                it.inMemoryBitmap(),
                it.schemaVersion(),
                it.orientationMode(),
                it.sourceType(),
                it.pdfPageIndex(),
                CompletedScan.STATUS_OCR_FAILED));
        break;
      }
    }
  }

  private void showOcrBatchProgressDialog(int total) {
    dismissOcrBatchProgressDialog();
    View v =
        LayoutInflater.from(requireContext())
            .inflate(R.layout.dialog_pdf_import_progress, null, false);
    android.widget.TextView title = v.findViewById(R.id.import_progress_title);
    title.setText(R.string.ocr_batch_running_title);
    ocrBatchProgressBar = v.findViewById(R.id.import_progress_bar);
    ocrBatchProgressBar.setMax(total);
    ocrBatchProgressBar.setProgress(0);
    ocrBatchProgressLabel = v.findViewById(R.id.import_progress_label);
    ocrBatchProgressLabel.setText(getString(R.string.page_n_of_m, 1, total));
    ocrBatchProgressDialog =
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setView(v)
            .setCancelable(false)
            .setNegativeButton(
                android.R.string.cancel,
                (dlg, w) -> {
                  if (ocrBatchController != null) ocrBatchController.cancel();
                })
            .create();
    ocrBatchProgressDialog.setOnShowListener(
        dlg ->
            DialogUtils.improveAlertDialogButtonContrastForNight(
                ocrBatchProgressDialog, requireContext()));
    ocrBatchProgressDialog.show();
  }

  private void updateOcrBatchProgress(int pos, int total) {
    if (ocrBatchProgressBar != null) {
      ocrBatchProgressBar.setMax(total);
      ocrBatchProgressBar.setProgress(Math.max(0, pos - 1));
    }
    if (ocrBatchProgressLabel != null) {
      ocrBatchProgressLabel.setText(getString(R.string.page_n_of_m, pos, total));
    }
  }

  private void dismissOcrBatchProgressDialog() {
    if (ocrBatchProgressDialog != null) {
      try {
        ocrBatchProgressDialog.dismiss();
      } catch (Throwable ignore) {
        // Best-effort; failure is non-critical
      }
      ocrBatchProgressDialog = null;
    }
    ocrBatchProgressBar = null;
    ocrBatchProgressLabel = null;
  }

  /** Shows the batch summary and offers "Retry failed" when applicable. */
  private void onOcrBatchFinished(de.schliweb.makeacopy.jobs.OcrBatchController.Summary summary) {
    dismissOcrBatchProgressDialog();
    if (!isAdded()) return;
    if (summary.cancelled) {
      UIUtils.showToast(
          requireContext(), getString(R.string.ocr_batch_cancelled), Toast.LENGTH_SHORT);
      return;
    }
    String msg = getString(R.string.ocr_batch_summary, summary.succeeded, summary.failed);
    if (summary.skipped > 0) {
      msg += "\n" + getString(R.string.ocr_batch_summary_skipped, summary.skipped);
    }
    com.google.android.material.dialog.MaterialAlertDialogBuilder b =
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.ocr_batch_finished_title)
            .setMessage(msg)
            .setPositiveButton(android.R.string.ok, null);
    if (summary.failed > 0) {
      b.setNeutralButton(
          R.string.ocr_batch_retry_failed,
          (dlg, w) -> {
            if (ocrBatchController != null) {
              List<String> failedIds = ocrBatchController.getLastFailedPageIds();
              if (!failedIds.isEmpty()) {
                showOcrBatchProgressDialog(failedIds.size());
                ocrBatchController.retryFailed();
              }
            }
          });
    }
    androidx.appcompat.app.AlertDialog dialog = b.create();
    dialog.setOnShowListener(
        dlg -> DialogUtils.improveAlertDialogButtonContrastForNight(dialog, requireContext()));
    dialog.show();
  }

  /**
   * Enables or disables the share buttons within the UI.
   *
   * @param enabled a boolean indicating whether the share buttons should be enabled (true) or
   *     disabled (false)
   */
  private void setShareButtonsEnabled(boolean enabled) {
    if (binding != null) {
      if (binding.buttonShareSmall != null) binding.buttonShareSmall.setEnabled(enabled);
    }
  }

  /**
   * Shares the last exported document using an appropriate sharing intent.
   *
   * <p>This method checks if there is a document available to share. If no document is found, a
   * message is displayed to the user indicating that they need to export a document first.
   *
   * <p>If a document exists, the method attempts to retrieve the file name and uses a helper class
   * to initiate the sharing process. It handles any exceptions that may occur during the sharing
   * operation by logging the error and showing a corresponding error message to the user.
   *
   * <p>Preconditions: - The method assumes that the `lastExportedDocumentUri` refers to the URI of
   * the last successfully exported document. - The `exportViewModel` is expected to provide the URI
   * for exporting the document in TXT format. - Helper utilities such as FileUtils and
   * ShareIntentHelper should be functional and imported.
   *
   * <p>Postconditions: - Either the sharing intent is successfully triggered, or the user is
   * notified of any errors or missing documents.
   *
   * <p>Error Handling: - Displays a toast message to the user if no document is available to share.
   * - Logs and displays a toast message for any exceptions encountered during the sharing process.
   */
  private void shareDocument() {
    if (lastExportedDocumentUri == null) {
      UIUtils.showToast(
          requireContext(),
          getString(R.string.no_document_to_share_export_first),
          Toast.LENGTH_SHORT);
      return;
    }
    try {
      String fileName = FileUtils.getDisplayNameFromUri(requireContext(), lastExportedDocumentUri);
      Uri txtUri = exportViewModel.getTxtExportUri().getValue();
      ShareIntentHelper.shareDocument(this, lastExportedDocumentUri, txtUri, fileName);
    } catch (android.content.ActivityNotFoundException e) {
      Log.w(TAG, "No activity found to handle share intent", e);
      UIUtils.showToast(
          requireContext(),
          getString(
              R.string.error_sharing_document_with_reason,
              getString(R.string.no_app_found_to_open_file)),
          Toast.LENGTH_SHORT);
    } catch (SecurityException e) {
      Log.e(TAG, "SecurityException during share", e);
      UIUtils.showToast(
          requireContext(),
          getString(R.string.error_sharing_document_with_reason, e.getMessage()),
          Toast.LENGTH_SHORT);
    } catch (IllegalArgumentException | IllegalStateException e) {
      Log.e(TAG, "Share failed due to illegal state/arg", e);
      UIUtils.showToast(
          requireContext(),
          getString(R.string.error_sharing_document_with_reason, e.getMessage()),
          Toast.LENGTH_SHORT);
    }
  }

  /**
   * Holds {@code then} back while OCR jobs run for pages of the document and shows a progress
   * dialog meanwhile; Cancel drops the export, the OCR goes on.
   *
   * @return {@code true} if {@code then} runs later, {@code false} if the caller can go on now
   */
  private boolean awaitRunningOcr(Runnable then) {
    List<String> runningIds = new ArrayList<>();
    List<CompletedScan> pages =
        exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
    if (pages != null) {
      for (CompletedScan p : pages) {
        String id = p != null ? p.id() : null;
        if (id == null) continue;
        if (ocrJobsAwaitingResult.contains(id)
            || exportSessionViewModel.isBackgroundOcrPending(id)
            || de.schliweb.makeacopy.jobs.OcrBackgroundJobs.isRunning(id)) {
          runningIds.add(id);
        }
      }
    }
    boolean wait =
        exportOcrWait.await(
            runningIds,
            () -> {
              dismissExportOcrWaitDialog();
              if (isAdded() && binding != null) then.run();
            });
    if (wait) showExportOcrWaitDialog();
    return wait;
  }

  private void showExportOcrWaitDialog() {
    dismissExportOcrWaitDialog();
    View v =
        LayoutInflater.from(requireContext())
            .inflate(R.layout.dialog_pdf_import_progress, null, false);
    android.widget.TextView title = v.findViewById(R.id.import_progress_title);
    title.setText(R.string.ocr_batch_running_title);
    com.google.android.material.progressindicator.LinearProgressIndicator bar =
        v.findViewById(R.id.import_progress_bar);
    bar.setIndeterminate(true);
    android.widget.TextView label = v.findViewById(R.id.import_progress_label);
    label.setText(R.string.ocr_processing_started);
    exportOcrWaitDialog =
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setView(v)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel, (dlg, w) -> exportOcrWait.cancel())
            .create();
    exportOcrWaitDialog.setOnShowListener(
        dlg ->
            DialogUtils.improveAlertDialogButtonContrastForNight(
                exportOcrWaitDialog, requireContext()));
    exportOcrWaitDialog.show();
  }

  private void dismissExportOcrWaitDialog() {
    if (exportOcrWaitDialog != null) {
      try {
        exportOcrWaitDialog.dismiss();
      } catch (Throwable ignore) {
        // Best-effort; failure is non-critical
      }
      exportOcrWaitDialog = null;
    }
  }

  /**
   * Catches up on OCR results broadcast while the screen was stopped (the receiver was not
   * registered): applies them to the session and lets a waiting export go on.
   */
  private void catchUpOnMissedOcrResults() {
    java.util.Iterator<String> it = ocrJobsAwaitingResult.iterator();
    while (it.hasNext()) {
      String id = it.next();
      if (de.schliweb.makeacopy.jobs.OcrBackgroundJobs.isRunning(id)) continue;
      it.remove();
      try {
        SessionOcrUpdater.applyOcrResultToSession(requireContext(), exportSessionViewModel, id);
      } catch (Exception e) {
        Log.w(TAG, "Failed to update session after OCR job", e);
      }
      if (sessionPageOcrComplete(id)) exportSessionViewModel.markOcrStateReplaced(id);
    }
    // Background OCR of scan-flow pages: a queued job the runner no longer knows has ended
    for (String id : exportSessionViewModel.backgroundOcrQueuedSnapshot()) {
      if (de.schliweb.makeacopy.jobs.OcrBackgroundJobs.isRunning(id)) continue;
      exportSessionViewModel.backgroundOcrDone(id);
      try {
        SessionOcrUpdater.applyOcrResultToSession(
            requireContext(), exportSessionViewModel, id, false);
      } catch (Exception e) {
        Log.w(TAG, "Failed to update session after background OCR", e);
      }
      if (sessionPageOcrComplete(id)) exportSessionViewModel.markOcrStateReplaced(id);
    }
    refreshExportOcrWait();
  }

  /** Lets a waiting export go on once none of its pages waits for OCR any more. */
  private void refreshExportOcrWait() {
    exportOcrWait.refresh(
        id ->
            ocrJobsAwaitingResult.contains(id)
                || exportSessionViewModel.isBackgroundOcrPending(id)
                || de.schliweb.makeacopy.jobs.OcrBackgroundJobs.isRunning(id));
  }

  private boolean sessionPageOcrComplete(String pageId) {
    List<CompletedScan> pages = exportSessionViewModel.getPages().getValue();
    if (pages == null) return false;
    for (CompletedScan p : pages) {
      if (p != null && pageId.equals(p.id())) {
        return CompletedScan.STATUS_OCR_COMPLETE.equals(p.pageStatus());
      }
    }
    return false;
  }

  @Override
  public void onStart() {
    super.onStart();
    if (!ocrReceiverRegistered) {
      android.content.Context app = requireContext().getApplicationContext();
      android.content.IntentFilter filter =
          new android.content.IntentFilter(
              de.schliweb.makeacopy.jobs.OcrBackgroundJobs.ACTION_OCR_UPDATED);
      int flags = androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED;
      try {
        androidx.core.content.ContextCompat.registerReceiver(app, ocrUpdateReceiver, filter, flags);
        ocrReceiverRegistered = true;
      } catch (IllegalArgumentException | SecurityException e) {
        Log.w(TAG, "Failed to register OCR update receiver", e);
      }
    }
    // A page whose background OCR ends without a job result (it could not be written) reports
    // through the session only. Always posted: whoever ended the wait applies the result to the
    // session first, and the export must not go on before that.
    exportSessionViewModel.setBackgroundOcrEndedListener(
        () ->
            mainHandler.post(
                () -> {
                  if (!isAdded() || binding == null) return;
                  refreshOcrBadges();
                  refreshExportOcrWait();
                }));
    catchUpOnMissedOcrResults();
    resumeInterruptedBackgroundOcr();
  }

  /**
   * Reads pages again whose background OCR never delivered because the process died mid-job (a
   * resumed document). Once per page and session.
   */
  private void resumeInterruptedBackgroundOcr() {
    android.content.Context app = requireContext().getApplicationContext();
    if (!ExportPrefsHelper.isOcrInBackground(app)) return;
    List<CompletedScan> pages = exportSessionViewModel.getPages().getValue();
    if (pages == null) return;
    boolean started = false;
    for (CompletedScan p : pages) {
      if (!BackgroundOcr.isInterrupted(p)) continue;
      String id = p.id();
      if (exportSessionViewModel.isBackgroundOcrPending(id)
          || de.schliweb.makeacopy.jobs.OcrBackgroundJobs.isRunning(id)
          || !exportSessionViewModel.claimBackgroundOcrResume(id)) {
        continue;
      }
      exportSessionViewModel.requestBackgroundOcr(id);
      BackgroundOcr.start(
          app, exportSessionViewModel, id, BackgroundOcr.language(app), ocrHelperProvider::get);
      started = true;
    }
    if (started) refreshOcrBadges();
  }

  @Override
  public void onStop() {
    exportSessionViewModel.setBackgroundOcrEndedListener(null);
    if (ocrReceiverRegistered) {
      android.content.Context app = requireContext().getApplicationContext();
      try {
        app.unregisterReceiver(ocrUpdateReceiver);
      } catch (IllegalArgumentException | SecurityException e) {
        Log.w(TAG, "Failed to unregister OCR update receiver", e);
      }
      ocrReceiverRegistered = false;
    }
    super.onStop();
  }

  @Override
  public void onDestroyView() {
    exportOcrWait.cancel();
    dismissExportOcrWaitDialog();
    previewRenderGeneration++;
    previewPageLoadGeneration++;
    super.onDestroyView();
    binding = null;
  }

  @Override
  public void onDestroy() {
    previewExecutor.shutdownNow();
    super.onDestroy();
  }

  /**
   * Retrieves the effective OCR text from the current state managed by the `ocrViewModel`.
   *
   * <p>This method returns the reviewed text if available, otherwise the original OCR text. This
   * ensures that any edits made in the Review screen are used for export.
   *
   * @return The effective OCR text (reviewed if available, otherwise original), or null if the
   *     state is unavailable.
   */
  private String getOcrTextFromState() {
    OCRViewModel.OcrUiState s = ocrViewModel.getState().getValue();
    return (s != null) ? s.getEffectiveText() : null;
  }

  /**
   * Retrieves the effective list of recognized words from the current OCR state.
   *
   * <p>This method returns the reviewed words if available, otherwise the original OCR words. This
   * ensures that any edits made in the Review screen are used for export.
   *
   * @return The effective list of recognized words (reviewed if available, otherwise original), or
   *     null if the state is unavailable.
   */
  private List<RecognizedWord> getOcrWordsFromState() {
    OCRViewModel.OcrUiState s = ocrViewModel.getState().getValue();
    return (s != null) ? s.getEffectiveWords() : null;
  }

  /**
   * Whether the in-memory OCR state ({@link OCRViewModel}) belongs to {@code page}. OCR runs on the
   * crop bitmap, and the page that last went through the scan flow was created from exactly that
   * bitmap instance. A page restored from disk, or the page left behind after deleting the freshly
   * scanned one, does not own the state and has to use its own persisted OCR result. Neither does a
   * page that an OCR job from the export screen has read again since: its files hold the newer
   * result.
   */
  private boolean ocrStateBelongsTo(CompletedScan page) {
    return ownsOcrState(
            page, cropViewModel != null ? cropViewModel.getImageBitmap().getValue() : null)
        && !isOcrStateReplaced(page);
  }

  private boolean isOcrStateReplaced(CompletedScan page) {
    return page != null
        && exportSessionViewModel != null
        && exportSessionViewModel.isOcrStateReplaced(page.id());
  }

  /**
   * The rule of {@link #ocrStateBelongsTo(CompletedScan)} with the crop bitmap resolved on the
   * calling (main) thread, for use by the background export.
   */
  private java.util.function.Predicate<CompletedScan> ocrOwnershipSnapshot() {
    final Bitmap crop = cropViewModel != null ? cropViewModel.getImageBitmap().getValue() : null;
    final java.util.Set<String> replaced = new java.util.HashSet<>();
    List<CompletedScan> pages =
        exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null;
    if (pages != null) {
      for (CompletedScan p : pages) if (isOcrStateReplaced(p)) replaced.add(p.id());
    }
    return page -> ownsOcrState(page, crop) && (page == null || !replaced.contains(page.id()));
  }

  private static boolean ownsOcrState(CompletedScan page, Bitmap cropBitmap) {
    Bitmap own = (page != null) ? page.inMemoryBitmap() : null;
    return own != null && own == cropBitmap;
  }

  /**
   * The only page of a single-page session when its full image exists only on disk (a resumed
   * document, a page from the finished scans, the page left after deleting the fresh one), else
   * {@code null}. The preview bitmap of such a page is down-sampled and must not be exported.
   */
  @VisibleForTesting
  static CompletedScan singlePageOnDisk(List<CompletedScan> pages) {
    CompletedScan s = singleSessionPage(pages);
    return (s != null && s.inMemoryBitmap() == null && s.filePath() != null) ? s : null;
  }

  /** The only page of a single-page session, {@code null} for none or more than one. */
  private static CompletedScan singleSessionPage(List<CompletedScan> pages) {
    return (pages != null && pages.size() == 1) ? pages.get(0) : null;
  }

  @VisibleForTesting
  static List<RecognizedWord> ensurePdfTextLayerWords(
      List<RecognizedWord> words, String text, Bitmap bitmap) {
    if (words != null && !words.isEmpty()) return words;
    if (bitmap == null || text == null || text.trim().isEmpty()) return words;

    List<String> lines = new ArrayList<>();
    for (String rawLine : text.replace('\r', '\n').split("\\n+", -1)) {
      String line = rawLine != null ? rawLine.trim() : "";
      if (!line.isEmpty()) lines.add(line);
    }
    if (lines.isEmpty()) return words;

    int width = Math.max(1, bitmap.getWidth());
    int height = Math.max(1, bitmap.getHeight());
    float marginX = width * 0.08f;
    float top = height * 0.10f;
    float usableHeight = height * 0.80f;
    float lineHeight = Math.max(24f, usableHeight / Math.max(lines.size(), 1));
    float boxHeight = Math.max(16f, lineHeight * 0.70f);
    List<RecognizedWord> fallback = new ArrayList<>(lines.size());
    for (int i = 0; i < lines.size(); i++) {
      float lineTop = Math.min(height - 1f, top + i * lineHeight);
      float lineBottom = Math.min(height, lineTop + boxHeight);
      fallback.add(
          new RecognizedWord(
              lines.get(i),
              new android.graphics.RectF(marginX, lineTop, width - marginX, lineBottom),
              0f));
    }
    Log.w(TAG, "Using OCR text fallback for PDF text layer, lines=" + fallback.size());
    return fallback;
  }

  private void indexScanLibraryAsync(String title, int pageCount, Uri exportUri) {
    ScanLibraryIndexer.indexAsync(
        requireContext().getApplicationContext(),
        scansRepository,
        title,
        pageCount,
        exportUri,
        ExportTxtHelper.collectOcrText(
            exportSessionViewModel != null ? exportSessionViewModel.getPages().getValue() : null,
            getOcrTextFromState(),
            this::ocrStateBelongsTo),
        buildDefaultBaseName());
  }
}
