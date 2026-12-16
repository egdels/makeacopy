/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.ocr.review;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import dagger.hilt.android.AndroidEntryPoint;
import de.schliweb.makeacopy.BuildConfig;
import de.schliweb.makeacopy.R;
import de.schliweb.makeacopy.data.CompletedScansRegistry;
import de.schliweb.makeacopy.ui.crop.CropViewModel;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import de.schliweb.makeacopy.ui.ocr.review.model.OcrDoc;
import de.schliweb.makeacopy.ui.ocr.review.model.OcrDocReadingOrder;
import de.schliweb.makeacopy.ui.ocr.review.model.OcrDocUtils;
import de.schliweb.makeacopy.ui.ocr.review.model.OcrTextEdit;
import de.schliweb.makeacopy.ui.ocr.review.view.MinimapView;
import de.schliweb.makeacopy.ui.ocr.review.view.OcrOverlayView;
import de.schliweb.makeacopy.ui.ocr.review.view.OcrTextLayerView;
import de.schliweb.makeacopy.utils.image.BitmapUtils;
import de.schliweb.makeacopy.utils.ocr.OCRHelper;
import de.schliweb.makeacopy.utils.ocr.OCRPostProcessor;
import de.schliweb.makeacopy.utils.ocr.OCRUtils;
import de.schliweb.makeacopy.utils.ocr.OcrModelManager;
import de.schliweb.makeacopy.utils.ocr.PageOcrFiles;
import de.schliweb.makeacopy.utils.ocr.RecognizedWord;
import de.schliweb.makeacopy.utils.ui.DialogUtils;
import de.schliweb.makeacopy.utils.ui.UIUtils;
import javax.inject.Inject;
import javax.inject.Provider;

/**
 * OcrReviewFragment is a subclass of Fragment that provides functionality for reviewing and editing
 * OCR (Optical Character Recognition) results. It handles user interactions, scale adjustments, and
 * autosave operations for OCR documents. The fragment supports features such as inline editing,
 * word operations (e.g., delete, merge, split), and language configuration.
 */
@AndroidEntryPoint
public class OcrReviewFragment extends Fragment {

  @Inject Provider<OCRHelper> ocrHelperProvider;

  private boolean minimapVisible = true;

  private boolean initialFitApplied = false;

  private static final String TAG = "OcrReview";

  // Holds current minimap thumbnail to allow recycling on replacement
  @Nullable private Bitmap minimapBitmap;

  private void dbgWarn(String msg, Throwable t) {
    if (BuildConfig.DEBUG) Log.w(TAG, msg, t);
  }

  /** Centralized scale/UI application to keep overlay, text layer and zoom chip in sync. */
  private void applyScale(float s) {
    if (overlay != null) overlay.setUserScale(s);
    if (textLayer != null) textLayer.setUserScale(s);
    updateLayoutZoomChip(s);
  }

  /**
   * Converts a given raw value into density-independent pixels (dp) based on the display metrics of
   * the device.
   *
   * @param v The raw value to be converted, typically provided in pixels.
   * @return The value converted to density-independent pixels (dp).
   */
  private float dp(float v) {
    return v * getResources().getDisplayMetrics().density;
  }

  /**
   * Loads and sets a small thumbnail bitmap into the minimap from the CropViewModel. Decodes with
   * downsampling to limit memory. Applies user rotation if set.
   */
  private void updateMinimapThumbnail(@NonNull MinimapView minimap) {
    try {
      if (getContext() == null) return;
      try {
        Bitmap bm = sourceBitmap();
        if (bm != null && !bm.isRecycled()) {
          int rotDeg = sourceRotation();
          Bitmap rotatedBm = (rotDeg != 0) ? rotateBitmap(bm, rotDeg) : bm;
          int w0 = rotatedBm.getWidth();
          int h0 = rotatedBm.getHeight();
          if (w0 > 0 && h0 > 0) {
            int maxDim0 = 512;
            int long0 = Math.max(w0, h0);
            float scale0 = long0 > maxDim0 ? (maxDim0 / (float) long0) : 1f;
            int tw = Math.max(1, Math.round(w0 * scale0));
            int th = Math.max(1, Math.round(h0 * scale0));
            Bitmap tiny = Bitmap.createScaledBitmap(rotatedBm, tw, th, true);
            // Recycle intermediate rotated bitmap if it was created
            if (rotDeg != 0 && rotatedBm != bm && !rotatedBm.isRecycled()) {
              try {
                rotatedBm.recycle();
              } catch (Throwable ignore3) {
                // Best-effort; failure is non-critical
              }
            }
            if (tiny != null) {
              Bitmap prev = minimapBitmap;
              minimapBitmap = tiny;
              minimap.setThumbnail(tiny);
              if (prev != null && prev != tiny && !prev.isRecycled()) {
                try {
                  prev.recycle();
                } catch (Throwable ignore2) {
                  // Best-effort; failure is non-critical
                }
              }
            }
          }
        }
      } catch (Throwable ignore2) {
        // Best-effort; failure is non-critical
      }
    } catch (Throwable t) {
      dbgWarn("Loading minimap thumbnail failed", t);
    }
  }

  /**
   * The image under review: the session page's own image when one was handed over, otherwise the
   * in-memory crop bitmap of the scan flow. Word boxes are in its coordinates.
   */
  @Nullable
  private Bitmap sourceBitmap() {
    Bitmap page = viewModel.getPageBitmap();
    if (page != null) return page;
    CropViewModel cvm = new ViewModelProvider(requireActivity()).get(CropViewModel.class);
    return cvm.getImageBitmap().getValue();
  }

  /** The user rotation to show {@link #sourceBitmap()} with; a session page is stored upright. */
  private int sourceRotation() {
    if (viewModel.getPageBitmap() != null) return 0;
    CropViewModel cvm = new ViewModelProvider(requireActivity()).get(CropViewModel.class);
    Integer userRotDeg = cvm.getUserRotationDegrees().getValue();
    return (userRotDeg != null) ? userRotDeg : 0;
  }

  /**
   * Computes the user scale factor required to achieve a "fit to screen" effect with padding,
   * clamped to a range of [0.5 .. 4.0].
   *
   * @param container The container view used for calculating the available dimensions. If null, a
   *     default scale of 1.0 is returned.
   * @param pageW The width of the content (e.g., page or image) to fit within the container, in
   *     pixels. Must be positive.
   * @param pageH The height of the content (e.g., page or image) to fit within the container, in
   *     pixels. Must be positive.
   * @param padPx The padding, in pixels, to be applied around the content when fitting to the
   *     container.
   * @return The computed scale factor in the range [0.5 .. 4.0]. Returns 1.0 if the input
   *     dimensions are invalid or the container is null.
   */
  // Computes the userScale that achieves a real "fit to screen" with padding, clamped to [0.5 ..
  // 4.0].
  private float computeFitScale(View container, int pageW, int pageH, float padPx) {
    if (container == null) return 1f;
    int cw = container.getWidth();
    int ch = container.getHeight();
    if (cw <= 0 || ch <= 0 || pageW <= 0 || pageH <= 0) return 1f;
    float vw =
        cw; // actual drawing area used by overlay/text layer (no extra padding considered here)
    float vh = ch;
    float sxPad = (vw - 2f * padPx) / pageW;
    float syPad = (vh - 2f * padPx) / pageH;
    float effAbs = Math.min(sxPad, syPad);
    // Base fit used by overlay/text layers (without padding)
    float sxBase = vw / (float) pageW;
    float syBase = vh / (float) pageH;
    float base = Math.min(sxBase, syBase);
    if (base <= 0f) return 1f;
    float user = effAbs / base; // convert absolute scale to userScale multiplier
    if (user < 0.5f) user = 0.5f;
    if (user > 4f) user = 4f;
    return user;
  }

  /**
   * Centers the viewport by resetting user offsets to (0,0), which corresponds to centered content
   * because userOffset is interpreted as a delta from base centering in our views.
   *
   * @param overlay The overlay view whose user offsets will be reset to center the viewport. If
   *     null, no operation is performed.
   */
  // Centers the viewport by resetting user offsets to (0,0), which corresponds to centered content
  // because userOffset is interpreted as a delta from base centering in our views.
  private void centerViewport(de.schliweb.makeacopy.ui.ocr.review.view.OcrOverlayView overlay) {
    if (overlay != null) overlay.setUserOffset(0f, 0f);
  }

  /**
   * Centers the viewport by resetting the user offsets of the provided text layer to (0, 0). This
   * corresponds to centering the content because the offsets are interpreted as a delta from the
   * base centering in the view.
   *
   * @param textLayer The text layer view whose user offsets will be reset to center the viewport.
   *     If null, no operation is performed.
   */
  private void centerViewport(de.schliweb.makeacopy.ui.ocr.review.view.OcrTextLayerView textLayer) {
    if (textLayer != null) textLayer.setUserOffset(0f, 0f);
  }

  private static final String STATE_MODE = "ocr_mode";
  private static final String STATE_SCALE = "ocr_scale";
  private static final String STATE_OFF_X = "ocr_off_x";
  private static final String STATE_OFF_Y = "ocr_off_y";
  private static final String STATE_MINIMAP_VISIBLE = "ocr_minimap_visible";
  private OcrReviewViewModel viewModel;
  // Editor write-back debounce handler (promoted to field for lifecycle cleanup)
  private final android.os.Handler editorHandler =
      new android.os.Handler(android.os.Looper.getMainLooper());
  // Toolbar chips (action view) bound lazily via toolbar.post
  private android.widget.TextView chipWords;
  private android.widget.TextView chipLow;
  private android.widget.TextView chipLang;

  // View references bound in onCreateView and released in onDestroyView
  @Nullable private OcrOverlayView overlay;
  @Nullable private OcrTextLayerView textLayer;
  @Nullable private OcrOverlayView documentOcrOverlay;
  @Nullable private android.widget.ImageView documentImage;
  @Nullable private com.google.android.material.chip.Chip chipZoom;
  @Nullable private com.google.android.material.chip.Chip chipZoomDocument;
  @Nullable private EditText textModeEditor;
  @Nullable private View overlayContainer;
  @Nullable private View textModeContainer;

  /** Soft input mode of the window before this screen asked for "resize". */
  @Nullable private Integer previousSoftInputMode;

  @Nullable private View documentModeContainer;
  @Nullable private View minimapCard;
  // Only set when the minimap card placeholder exists
  @Nullable private MinimapView minimap;

  // True while the editor text is replaced programmatically (suppresses the write-back)
  private boolean updatingEditor;
  // True while the editor's own text is written to the document: the editor is the source then
  // and must not be replaced by the rebuilt document text (that would move the cursor)
  private boolean applyingEditorText;
  // The document as it was when the editor text was last taken from it. The editor text is always
  // written onto a copy of this one, so the result depends only on the text, not on where the
  // user paused while typing.
  @Nullable private OcrDoc editorBaseDoc;
  // Guard flag to prevent infinite recursion between overlay and documentOcrOverlay viewport
  // listeners
  private boolean syncingViewport;
  private final Runnable applyEditorRunnable = this::applyEditorTextToDoc;

  /**
   * Inflates the view for the fragment, binds its views and wires the toolbar, minimap, mode
   * switch, text editor, viewport synchronisation and zoom chips.
   */
  @Nullable
  @Override
  public View onCreateView(
      @NonNull LayoutInflater inflater,
      @Nullable ViewGroup container,
      @Nullable Bundle savedInstanceState) {
    View root = inflater.inflate(R.layout.fragment_ocr_review, container, false);
    viewModel = new ViewModelProvider(requireActivity()).get(OcrReviewViewModel.class);
    updatingEditor = false;
    applyingEditorText = false;
    syncingViewport = false;
    bindViews(root);

    // Top App Bar (chips live inside its action view)
    MaterialToolbar toolbar = root.findViewById(R.id.top_app_bar);
    setupBackNavigation(toolbar);
    setupMinimap(root);
    bindStatusChips(toolbar);
    viewModel.getDoc().observe(getViewLifecycleOwner(), this::onDocChanged);
    setupBottomButtons(root);
    setupKeyboardInsets(root);
    setupModeSwitch(root);
    setupTextEditorWriteBack();
    setupViewportSync();
    setupZoomChips();
    scheduleInitialFit();
    return root;
  }

  private void bindViews(View root) {
    overlay = root.findViewById(R.id.ocr_overlay);
    // The text layer below draws the words (fitted, RTL and vertical CJK aware); the overlay on
    // top only adds boxes.
    textLayer = root.findViewById(R.id.ocr_text_layer);
    overlayContainer = root.findViewById(R.id.overlay_container);
    textModeContainer = root.findViewById(R.id.text_mode_container);
    textModeEditor = root.findViewById(R.id.text_mode_editor);
    chipZoom = root.findViewById(R.id.chip_zoom);
    // Document mode views
    documentModeContainer = root.findViewById(R.id.document_mode_container);
    documentImage = root.findViewById(R.id.document_image);
    documentOcrOverlay = root.findViewById(R.id.document_ocr_overlay);
    chipZoomDocument = root.findViewById(R.id.chip_zoom_document);
  }

  /** Routes the toolbar X and system back (gesture/hardware button) through the discard dialog. */
  private void setupBackNavigation(@Nullable MaterialToolbar toolbar) {
    if (toolbar != null) {
      // Use handleBackAction() to show discard dialog if there are unsaved changes
      toolbar.setNavigationOnClickListener(v -> handleBackAction());
    }
    androidx.activity.OnBackPressedCallback backCallback =
        new androidx.activity.OnBackPressedCallback(true) {
          @Override
          public void handleOnBackPressed() {
            handleBackAction();
          }
        };
    requireActivity()
        .getOnBackPressedDispatcher()
        .addCallback(getViewLifecycleOwner(), backCallback);
  }

  /**
   * Keeps the text editor above the keyboard. The window draws edge to edge, so nothing resizes on
   * its own: the editor gets the keyboard height as bottom padding, minus the bottom bar that
   * already sits between the editor and the lower screen edge.
   */
  @SuppressWarnings("deprecation") // still the only way to get keyboard insets on Android 10
  private void setupKeyboardInsets(View root) {
    View editorContainer = textModeContainer;
    if (editorContainer == null) return;
    android.view.Window window = requireActivity().getWindow();
    previousSoftInputMode = window.getAttributes().softInputMode;
    // Without "resize" the window pans instead, and below Android 11 reports no keyboard insets
    window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    View buttonContainer = root.findViewById(R.id.button_container);
    androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(
        editorContainer,
        (v, insets) -> {
          int keyboard = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom;
          int bar = buttonContainer != null ? buttonContainer.getHeight() : 0;
          int bottom = keyboardOverlap(keyboard, bar);
          if (v.getPaddingBottom() != bottom) {
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), bottom);
          }
          return insets;
        });
  }

  /**
   * Height by which a keyboard covers a view that ends {@code spaceBelow} above the screen edge.
   */
  static int keyboardOverlap(int keyboardHeight, int spaceBelow) {
    return Math.max(0, keyboardHeight - spaceBelow);
  }

  /** Bottom Button Container (BACK/SAVE) wiring. */
  private void setupBottomButtons(View root) {
    View buttonContainer = root.findViewById(R.id.button_container);
    // Pad button container for system navigation bar (like other fragments)
    if (buttonContainer != null) {
      UIUtils.applyBottomBarInsets(buttonContainer);
      androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(
          buttonContainer,
          (v, insets) -> {
            UIUtils.applyBottomBarInsets(buttonContainer);
            return insets;
          });
    }
    android.widget.Button buttonBack = root.findViewById(R.id.button_back);
    if (buttonBack != null) buttonBack.setOnClickListener(v -> handleBackAction());
    android.widget.Button buttonSave = root.findViewById(R.id.button_save);
    if (buttonSave != null) buttonSave.setOnClickListener(v -> handleSaveAction());
  }

  // ---------------------------------------------------------------------------------------------
  // Minimap
  // ---------------------------------------------------------------------------------------------

  /** Creates the minimap inside its card placeholder; without the card there is no minimap. */
  private void setupMinimap(View root) {
    minimapCard = root.findViewById(R.id.minimap_placeholder);
    minimap = null;
    if (!(minimapCard instanceof ViewGroup)) return;
    ViewGroup card = (ViewGroup) minimapCard;

    MinimapView view = new MinimapView(requireContext());
    // Ensure proper size inside card
    view.setLayoutParams(
        new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    try {
      view.setContentDescription(getString(R.string.cd_minimap));
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
    card.setClickable(true);
    // MaterialCardView is a FrameLayout subclass
    if (card instanceof android.widget.FrameLayout) card.addView(view);
    // Apply current visibility state
    card.setVisibility(minimapVisible ? View.VISIBLE : View.GONE);
    // Try to load thumbnail preview for minimap
    updateMinimapThumbnail(view);
    // Navigation from minimap back to overlay/text layer
    view.setOnNavigateListener(
        new MinimapView.OnNavigateListener() {
          @Override
          public void onCenterRequested(float contentCenterX, float contentCenterY) {
            centerOnContentPoint(contentCenterX, contentCenterY);
          }

          @Override
          public void onToggleZoomRequested() {
            toggleFitZoom();
          }
        });
    minimap = view;
  }

  /** Pans overlay and text layer so that the given page coordinate sits in the viewport center. */
  private void centerOnContentPoint(float contentCenterX, float contentCenterY) {
    if (overlay == null) return;
    OcrDoc d = currentDoc();
    if (d == null || d.imageSize == null) return;
    int vw = overlay.getWidth();
    int vh = overlay.getHeight();
    if (vw <= 0 || vh <= 0) return;
    float baseFit =
        Math.min(
            vw / Math.max(1f, (float) d.imageSize.w), vh / Math.max(1f, (float) d.imageSize.h));
    float eff = baseFit * overlay.getUserScale();
    float baseOffsetX = (vw - d.imageSize.w * eff) * 0.5f;
    float baseOffsetY = (vh - d.imageSize.h * eff) * 0.5f;
    float userOffsetX = (vw * 0.5f) - (baseOffsetX + contentCenterX * eff);
    float userOffsetY = (vh * 0.5f) - (baseOffsetY + contentCenterY * eff);
    overlay.setUserOffset(userOffsetX, userOffsetY);
    if (textLayer != null) textLayer.setUserOffset(userOffsetX, userOffsetY);
  }

  /** Toggle: if currently around FIT, go to 100%; else go to FIT. */
  private void toggleFitZoom() {
    float target = 1.0f;
    Float fit = fitScale(overlay);
    if (fit != null) {
      float cur = overlay != null ? overlay.getUserScale() : 1f;
      target = (Math.abs(cur - fit) < 0.05f) ? 1.0f : fit;
    }
    applyScale(target);
    if (Math.abs(target - 1.0f) > 0.01f) {
      centerViewport(overlay);
      centerViewport(textLayer);
    }
  }

  private void toggleMinimapVisibility() {
    minimapVisible = !minimapVisible;
    setVisible(minimapCard, minimapVisible);
  }

  /** Feeds page size, thumbnail, simplified OCR boxes and the confidence heatmap to the minimap. */
  private void updateMinimap(@NonNull MinimapView minimap, @NonNull OcrDoc doc) {
    minimap.setPageSize(doc.imageSize.w, doc.imageSize.h);
    // Refresh thumbnail preview if available on disk
    updateMinimapThumbnail(minimap);
    // Provide simplified OCR boxes for optional minimap layer
    if (doc.words != null) {
      java.util.ArrayList<int[]> boxes = new java.util.ArrayList<>(doc.words.size());
      for (OcrDoc.Word w : doc.words) {
        if (w == null || w.b == null || w.b.length < 4) continue;
        boxes.add(new int[] {w.b[0], w.b[1], w.b[2], w.b[3]});
      }
      minimap.setOcrBoxes(boxes);
    } else {
      minimap.setOcrBoxes(null);
    }
    // Provide confidence heatmap (binned) based on word confidences
    try {
      int cols = 32, rows = 32;
      minimap.setHeatmap(
          cols,
          rows,
          MinimapHeatmap.lowConfidenceRatios(
              doc.words, doc.imageSize.w, doc.imageSize.h, cols, rows));
    } catch (Throwable t) {
      dbgWarn("Updating minimap heatmap failed", t);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Document updates
  // ---------------------------------------------------------------------------------------------

  /** Bind toolbar action view chips reliably using post(). */
  private void bindStatusChips(@Nullable MaterialToolbar toolbar) {
    if (toolbar == null) return;
    toolbar.post(
        () -> {
          try {
            android.view.Menu menu = toolbar.getMenu();
            android.view.MenuItem miStats =
                (menu != null) ? menu.findItem(R.id.action_status_chips) : null;
            View statsView = miStats != null ? miStats.getActionView() : null;
            this.chipWords = statsView != null ? statsView.findViewById(R.id.chip_words) : null;
            this.chipLow = statsView != null ? statsView.findViewById(R.id.chip_low) : null;
            this.chipLang = statsView != null ? statsView.findViewById(R.id.chip_lang) : null;
            // Initial fill using current document, if available
            updateStatusChips(currentDoc());
          } catch (Throwable t) {
            dbgWarn("Binding toolbar status chips failed", t);
          }
        });
  }

  @Nullable
  private OcrDoc currentDoc() {
    try {
      return viewModel.getDoc().getValue();
    } catch (Throwable t) {
      dbgWarn("Getting current doc failed", t);
      return null;
    }
  }

  private void onDocChanged(@Nullable OcrDoc doc) {
    if (doc != null && doc.imageSize != null && minimap != null) {
      try {
        updateMinimap(minimap, doc);
      } catch (Throwable t) {
        dbgWarn("Updating minimap page size/boxes failed", t);
      }
    }
    // Update status chips via single helper to keep logic DRY
    updateStatusChips(doc);
    if (overlay != null) overlay.setDoc(doc);
    if (textLayer != null) textLayer.setDoc(doc);
    syncEditorFromDoc(doc);
  }

  /** Replaces the Text Mode editor content with the document text without triggering write-back. */
  private void syncEditorFromDoc(@Nullable OcrDoc doc) {
    if (textModeEditor == null) return;
    // The change came from the editor itself: what the user typed stays as it is. The rebuilt
    // text differs from it as soon as spacing or the number of words differs, and replacing it
    // would throw the cursor to the end in the middle of typing.
    if (applyingEditorText) return;
    try {
      editorBaseDoc = doc == null ? null : OcrDocUtils.deepCopy(doc);
      String text = buildFullText(doc);
      // Avoid resetting cursor if text is identical
      String current = textModeEditor.getText() == null ? "" : textModeEditor.getText().toString();
      if (!text.equals(current)) {
        // Keep the cursor where it was (e.g. undo/redo while typing); first fill goes to the end
        int cursor = current.isEmpty() ? text.length() : textModeEditor.getSelectionStart();
        updatingEditor = true;
        textModeEditor.setText(text);
        int length = textModeEditor.getText().length();
        textModeEditor.setSelection(cursor < 0 ? length : Math.min(cursor, length));
      }
    } catch (Throwable t) {
      dbgWarn("Syncing TextMode editor from doc failed", t);
    } finally {
      updatingEditor = false;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Mode switch (Layout / Text / Document)
  // ---------------------------------------------------------------------------------------------

  private void setupModeSwitch(View root) {
    MaterialButtonToggleGroup segmented = root.findViewById(R.id.segmented_group);
    if (segmented == null) return;
    segmented.addOnButtonCheckedListener(
        (group, checkedId, isChecked) -> {
          if (isChecked) onModeChecked(checkedId); // react only when a button becomes checked
        });
    // initialize depending on current checked
    try {
      int checked = segmented.getCheckedButtonId();
      MaterialButton segLayout = root.findViewById(R.id.seg_layout);
      if (checked == View.NO_ID && segLayout != null && segLayout.isChecked()) {
        checked = R.id.seg_layout;
      }
      onModeChecked(checked);
    } catch (Throwable t) {
      dbgWarn("Initializing segmented control failed", t);
    }
  }

  private void onModeChecked(int checkedId) {
    boolean showLayout = checkedId == R.id.seg_layout;
    boolean showText = checkedId == R.id.seg_text;
    boolean showDocument = checkedId == R.id.seg_document;

    // Update container visibility for all three modes
    setVisible(overlayContainer, showLayout);
    setVisible(textModeContainer, showText);
    setVisible(documentModeContainer, showDocument);

    if (!showText && textModeEditor != null) {
      // The keyboard belongs to the editor; left open it would cover the bottom bar
      textModeEditor.clearFocus();
      androidx.core.view.WindowInsetsControllerCompat controller =
          androidx.core.view.WindowCompat.getInsetsController(
              requireActivity().getWindow(), textModeEditor);
      controller.hide(androidx.core.view.WindowInsetsCompat.Type.ime());
    }
    if (showLayout) syncLayoutFromDocumentOverlay();
    if (showText && textModeEditor != null) {
      // Sync text editor with current document when switching to text mode
      syncEditorFromDoc(currentDoc());
      textModeEditor.requestFocus();
    }
    if (showDocument) {
      try {
        showDocumentMode();
      } catch (Throwable t) {
        dbgWarn("Loading document image failed", t);
      }
    }
  }

  private static void setVisible(@Nullable View view, boolean visible) {
    if (view != null) view.setVisibility(visible ? View.VISIBLE : View.GONE);
  }

  /** Sync zoom and position from Document overlay to Layout overlay when switching back. */
  private void syncLayoutFromDocumentOverlay() {
    if (overlay == null || documentOcrOverlay == null) return;
    float scale = documentOcrOverlay.getUserScale();
    float ox = documentOcrOverlay.getUserOffsetX();
    float oy = documentOcrOverlay.getUserOffsetY();
    overlay.setUserScale(scale);
    overlay.setUserOffset(ox, oy);
    if (textLayer != null) {
      textLayer.setUserScale(scale);
      textLayer.setUserOffset(ox, oy);
    }
    setZoomChipText(chipZoom, overlay.getUserScale());
  }

  /** Loads and displays the original document image with the OCR overlay (boxes only). */
  private void showDocumentMode() {
    Bitmap bmp = sourceBitmap();
    if (bmp != null && !bmp.isRecycled() && documentImage != null) {
      int rotDeg = sourceRotation();
      // A canvas refuses bitmaps above ~100 MB (RecordingCanvas.throwIfCannotDraw). Scaling keeps
      // the aspect ratio, and updateDocumentImageMatrix fits by it, so the boxes stay in place.
      Bitmap shown = BitmapUtils.ensureDisplaySafe(bmp);
      documentImage.setImageBitmap((rotDeg != 0) ? rotateBitmap(shown, rotDeg) : shown);
    }
    if (documentOcrOverlay == null) return;
    // Sync OCR overlay with document
    documentOcrOverlay.setDoc(currentDoc());
    documentOcrOverlay.setOnWordTapListener(this::showInlineEditDialog);
    documentOcrOverlay.setOnWordLongPressListener(this::showContextMenu);
    // Sync zoom and position from Layout overlay to Document overlay
    if (overlay != null) {
      documentOcrOverlay.setUserScale(overlay.getUserScale());
      documentOcrOverlay.setUserOffset(overlay.getUserOffsetX(), overlay.getUserOffsetY());
    }
    // Update document image matrix to match the overlay transformation.
    // Use post() to ensure the view has been laid out
    final android.widget.ImageView image = documentImage;
    final OcrOverlayView docOverlay = documentOcrOverlay;
    if (image != null) image.post(() -> updateDocumentImageMatrix(image, docOverlay));
    setZoomChipText(chipZoomDocument, documentOcrOverlay.getUserScale());
  }

  // ---------------------------------------------------------------------------------------------
  // Text Mode editor write-back
  // ---------------------------------------------------------------------------------------------

  /** Text Mode editor write-back (macro-edit) with debounce to avoid undo bloat. */
  private void setupTextEditorWriteBack() {
    if (textModeEditor == null) return;
    textModeEditor.addTextChangedListener(
        new android.text.TextWatcher() {
          @Override
          public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

          @Override
          public void onTextChanged(CharSequence s, int start, int before, int count) {}

          @Override
          public void afterTextChanged(android.text.Editable s) {
            if (updatingEditor) return;
            if (textModeContainer != null && textModeContainer.getVisibility() != View.VISIBLE)
              return;
            editorHandler.removeCallbacks(applyEditorRunnable);
            editorHandler.postDelayed(applyEditorRunnable, 250);
          }
        });
  }

  /**
   * Writes the editor text onto the document words: changed, added, removed, split and joined words
   * are found by comparing the text with the words in the order the text shows them (see {@link
   * OcrTextEdit}), so the words the user did not touch stay as they are.
   */
  private void applyEditorTextToDoc() {
    try {
      if (textModeEditor == null || editorBaseDoc == null) return;
      OcrDoc doc = OcrDocUtils.deepCopy(editorBaseDoc);
      if (doc.words == null || doc.words.isEmpty()) return;
      String src = textModeEditor.getText() == null ? "" : textModeEditor.getText().toString();

      // The pieces of the text as buildFullText shows it, with the document words behind them
      java.util.IdentityHashMap<RecognizedWord, OcrDoc.Word> source =
          new java.util.IdentityHashMap<>();
      java.util.List<RecognizedWord> recognized = new java.util.ArrayList<>();
      for (OcrDoc.Word word : doc.words) {
        RecognizedWord rw = toRecognizedWord(word);
        if (rw == null) continue;
        recognized.add(rw);
        source.put(rw, word);
      }
      OCRPostProcessor.TextPieces textPieces =
          OCRPostProcessor.textPieces(
              recognized,
              de.schliweb.makeacopy.utils.ocr.MultiColumnOcrPrefs.isEnabled(getContext()));
      java.util.List<java.util.List<OcrDoc.Word>> pieces = new java.util.ArrayList<>();
      java.util.List<String> pieceTexts = new java.util.ArrayList<>();
      for (java.util.List<RecognizedWord> piece : textPieces.pieces) {
        String pieceText = OCRPostProcessor.TextPieces.textOf(piece).trim();
        if (pieceText.isEmpty()) continue; // not in the text, so the text cannot change it
        java.util.List<OcrDoc.Word> members = new java.util.ArrayList<>(piece.size());
        for (RecognizedWord rw : piece) members.add(source.get(rw));
        pieces.add(members);
        pieceTexts.add(pieceText);
      }

      OcrTextEdit.apply(
          doc,
          pieces,
          pieceTexts,
          OcrTextEdit.Tokens.of(src, textPieces.vertical),
          textPieces.vertical);
      viewModel.markModified();
      applyingEditorText = true;
      viewModel.setDoc(doc);
      propagateAndAutosave();
    } catch (Throwable t) {
      dbgWarn("Applying editor changes failed", t);
    } finally {
      applyingEditorText = false;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Viewport synchronisation between Layout overlay, text layer, Document overlay and minimap
  // ---------------------------------------------------------------------------------------------

  private void setupViewportSync() {
    if (overlay != null) {
      overlay.setOnWordTapListener(this::showInlineEditDialog);
      overlay.setOnWordLongPressListener(this::showContextMenu);
      overlay.setOnViewportChangedListener(this::onLayoutViewportChanged);
    }
    if (documentOcrOverlay != null) {
      documentOcrOverlay.setOnViewportChangedListener(this::onDocumentViewportChanged);
    }
  }

  /** User panned/zoomed in Layout mode: sync minimap, text layer, Document overlay and chips. */
  private void onLayoutViewportChanged(float scale, float ox, float oy) {
    // Guard against infinite recursion with documentOcrOverlay
    if (syncingViewport) return;
    syncingViewport = true;
    try {
      // Update minimap viewport too (throttled via postOnAnimation)
      final OcrOverlayView source = overlay;
      final MinimapView map = minimap;
      if (map != null && source != null) {
        source.postOnAnimation(
            () -> {
              try {
                map.setViewport(scale, ox, oy, source.getWidth(), source.getHeight());
              } catch (Throwable t) {
                dbgWarn("Updating minimap viewport failed", t);
              }
            });
      }
      if (textLayer != null) {
        textLayer.setUserScale(scale);
        textLayer.setUserOffset(ox, oy);
      }
      if (documentOcrOverlay != null) {
        documentOcrOverlay.setUserScale(scale);
        documentOcrOverlay.setUserOffset(ox, oy);
      }
      updateLayoutZoomChip(scale);
      setZoomChipText(chipZoomDocument, scale);
    } finally {
      syncingViewport = false;
    }
  }

  /** User panned/zoomed in Document mode: sync back to Layout overlay, text layer and chips. */
  private void onDocumentViewportChanged(float scale, float ox, float oy) {
    // Guard against infinite recursion with overlay
    if (syncingViewport) return;
    syncingViewport = true;
    try {
      if (overlay != null) {
        overlay.setUserScale(scale);
        overlay.setUserOffset(ox, oy);
      }
      if (textLayer != null) {
        textLayer.setUserScale(scale);
        textLayer.setUserOffset(ox, oy);
      }
      // Update document image matrix to match the overlay transformation
      updateDocumentImageMatrix(documentImage, documentOcrOverlay);
      setZoomChipText(chipZoom, scale);
      setZoomChipText(chipZoomDocument, scale);
    } finally {
      syncingViewport = false;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Zoom
  // ---------------------------------------------------------------------------------------------

  private static final int ZOOM_ID_100 = 1;
  private static final int ZOOM_ID_200 = 2;
  private static final int ZOOM_ID_300 = 3;
  private static final int ZOOM_ID_400 = 4;
  private static final int ZOOM_ID_FIT = 5;
  private static final int ZOOM_ID_TOGGLE_MINIMAP = 6;

  /** Zoom chips: show popover with zoom levels and Fit actions. */
  private void setupZoomChips() {
    if (chipZoom != null) {
      chipZoom.setOnClickListener(
          v -> {
            androidx.appcompat.widget.PopupMenu pm = newZoomMenu(v);
            // Use simple English label if string resources are unavailable
            pm.getMenu()
                .add(
                    0, ZOOM_ID_TOGGLE_MINIMAP, 5, minimapVisible ? "Hide minimap" : "Show minimap");
            pm.setOnMenuItemClickListener(
                item -> {
                  applyLayoutZoom(item.getItemId());
                  return true;
                });
            pm.show();
          });
    }
    if (chipZoomDocument != null) {
      chipZoomDocument.setOnClickListener(
          v -> {
            androidx.appcompat.widget.PopupMenu pm = newZoomMenu(v);
            pm.setOnMenuItemClickListener(
                item -> {
                  applyDocumentZoom(item.getItemId());
                  return true;
                });
            pm.show();
          });
    }
  }

  private androidx.appcompat.widget.PopupMenu newZoomMenu(View anchor) {
    androidx.appcompat.widget.PopupMenu pm =
        new androidx.appcompat.widget.PopupMenu(requireContext(), anchor);
    android.view.Menu m = pm.getMenu();
    m.add(0, ZOOM_ID_100, 0, getString(R.string.zoom_100));
    m.add(0, ZOOM_ID_200, 1, getString(R.string.zoom_200));
    m.add(0, ZOOM_ID_300, 2, getString(R.string.zoom_300));
    m.add(0, ZOOM_ID_400, 3, getString(R.string.zoom_400));
    m.add(0, ZOOM_ID_FIT, 4, getString(R.string.zoom_fit));
    return pm;
  }

  /** Target user scale for a zoom menu item; anything that is not a zoom level resolves to 100%. */
  private float zoomTargetFor(int itemId, @Nullable View fitContainer) {
    return switch (itemId) {
      case ZOOM_ID_200 -> 2.0f;
      case ZOOM_ID_300 -> 3.0f;
      case ZOOM_ID_400 -> 4.0f;
      case ZOOM_ID_FIT -> {
        Float fit = fitScale(fitContainer);
        yield fit != null ? fit : 1.0f;
      }
      default -> 1.0f;
    };
  }

  /**
   * Real fit-to-screen user scale for the current document with small padding, or {@code null} when
   * there is no document yet.
   */
  @Nullable
  private Float fitScale(@Nullable View container) {
    OcrDoc d = currentDoc();
    if (d == null || d.imageSize == null) return null;
    return computeFitScale(container, d.imageSize.w, d.imageSize.h, dp(12f));
  }

  private void applyLayoutZoom(int itemId) {
    // Apply scale consistently across views and UI. Note: the minimap toggle also lands here and
    // resets the zoom to 100% (behavior kept as is).
    applyScale(zoomTargetFor(itemId, overlay));
    // Center viewport on FIT only
    if (itemId == ZOOM_ID_FIT) {
      centerViewport(overlay);
      centerViewport(textLayer);
    }
    if (itemId == ZOOM_ID_TOGGLE_MINIMAP) toggleMinimapVisibility();
  }

  private void applyDocumentZoom(int itemId) {
    float target = zoomTargetFor(itemId, documentOcrOverlay);
    boolean fit = itemId == ZOOM_ID_FIT; // center viewport on FIT only
    if (documentOcrOverlay != null) {
      documentOcrOverlay.setUserScale(target);
      if (fit) documentOcrOverlay.setUserOffset(0f, 0f);
      // Update document image matrix to match
      updateDocumentImageMatrix(documentImage, documentOcrOverlay);
    }
    setZoomChipText(chipZoomDocument, target);

    // Sync to layout overlay and text layer for consistency when switching modes
    if (overlay != null) {
      overlay.setUserScale(target);
      if (fit) overlay.setUserOffset(0f, 0f);
    }
    if (textLayer != null) {
      textLayer.setUserScale(target);
      if (fit) textLayer.setUserOffset(0f, 0f);
    }
    setZoomChipText(chipZoom, target);
  }

  private void setZoomChipText(@Nullable com.google.android.material.chip.Chip chip, float scale) {
    if (chip == null) return;
    try {
      chip.setText(Math.round(scale * 100f) + "%");
    } catch (Throwable t) {
      dbgWarn("Updating zoom chip text failed", t);
    }
  }

  private void updateLayoutZoomChip(float scale) {
    if (chipZoom == null) return;
    setZoomChipText(chipZoom, scale);
    try {
      chipZoom.setContentDescription(getString(R.string.cd_zoom_chip_open_menu));
    } catch (Throwable t) {
      dbgWarn("Updating zoom chip contentDescription failed", t);
    }
  }

  /** One-time initial Fit after layout so start state sits perfectly. */
  private void scheduleInitialFit() {
    if (overlay == null) return;
    overlay.post(
        () -> {
          if (initialFitApplied || overlay == null) return;
          Float target = fitScale(overlay);
          if (target == null) return;
          applyScale(target);
          centerViewport(overlay);
          centerViewport(textLayer);
          try {
            if (minimap != null)
              minimap.setViewport(
                  overlay.getUserScale(),
                  overlay.getUserOffsetX(),
                  overlay.getUserOffsetY(),
                  overlay.getWidth(),
                  overlay.getHeight());
          } catch (Throwable t) {
            dbgWarn("Minimap initial viewport failed", t);
          }
          initialFitApplied = true;
        });
  }

  /**
   * Displays an inline edit dialog for modifying the properties of the given word. The dialog
   * includes a text input field for editing the word, dictionary-based suggestions, and save/cancel
   * buttons.
   *
   * @param word the word object to be edited. Contains the current text and edit state to be
   *     updated by this dialog.
   */
  private void showInlineEditDialog(OcrDoc.Word word) {
    if (getContext() == null) return;

    // Bottom Sheet im M3-Look (über dein Overlay)
    final BottomSheetDialog sheet =
        new BottomSheetDialog(requireContext(), R.style.ThemeOverlay_MakeACopy_BottomSheet);

    // Layout (vertikal)
    android.widget.LinearLayout root = new android.widget.LinearLayout(requireContext());
    root.setOrientation(android.widget.LinearLayout.VERTICAL);
    int pad = (int) (16 * getResources().getDisplayMetrics().density);
    root.setPadding(pad, pad, pad, pad);

    // Title (unified options bottom sheet pattern, see DialogUtils.createOptionsBottomSheet)
    android.widget.TextView titleView = new android.widget.TextView(requireContext());
    titleView.setText(R.string.edit_word_title);
    titleView.setTextAppearance(
        com.google.android.material.R.style.TextAppearance_Material3_TitleLarge);
    titleView.setPadding(0, 0, 0, (int) (8 * getResources().getDisplayMetrics().density));
    androidx.core.view.ViewCompat.setAccessibilityHeading(titleView, true);
    root.addView(titleView);

    // TextInput
    final com.google.android.material.textfield.TextInputLayout til =
        new com.google.android.material.textfield.TextInputLayout(requireContext());
    til.setHint(getString(R.string.edit_word_title));
    til.setBoxBackgroundMode(
        com.google.android.material.textfield.TextInputLayout.BOX_BACKGROUND_OUTLINE);
    til.setCounterEnabled(true);
    til.setCounterMaxLength(64);

    final com.google.android.material.textfield.TextInputEditText input =
        new com.google.android.material.textfield.TextInputEditText(requireContext());
    input.setText(word.t == null ? "" : word.t);
    if (input.getText() != null) input.setSelection(input.getText().length());
    input.setSingleLine(false);
    input.setMinLines(1);
    input.setMaxLines(4);
    input.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
    input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);

    til.addView(
        input,
        new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    root.addView(
        til,
        new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    // Actions row
    android.widget.LinearLayout actions = new android.widget.LinearLayout(requireContext());
    actions.setOrientation(android.widget.LinearLayout.HORIZONTAL);
    actions.setGravity(android.view.Gravity.END);

    android.widget.Space spacer = new android.widget.Space(requireContext());
    actions.addView(spacer, new android.widget.LinearLayout.LayoutParams(0, 0, 1f));

    // Unified button styles: Cancel outlined, Save filled (matching
    // DialogUtils.createOptionsBottomSheet)
    MaterialButton btnCancel =
        new MaterialButton(
            requireContext(), null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
    btnCancel.setText(getString(R.string.cancel));
    btnCancel.setOnClickListener(v -> sheet.dismiss());

    MaterialButton btnSave = new MaterialButton(requireContext());
    btnSave.setText(R.string.btn_save);
    btnSave.setOnClickListener(
        v -> {
          String newText = input.getText() == null ? null : input.getText().toString().trim();
          if (newText == null || newText.isEmpty()) {
            til.setError(getString(R.string.error_empty_input));
            return;
          }
          til.setError(null);
          viewModel.markModified();
          word.t = newText;
          word.e = true;
          // Re-set the document to trigger LiveData observers and refresh the overlay
          OcrDoc doc = viewModel.getDocValue();
          if (doc != null) {
            viewModel.setDoc(doc);
          }
          propagateAndAutosave();
          sheet.dismiss();
        });

    // Add buttons with spacing between them
    actions.addView(btnCancel);
    android.widget.LinearLayout.LayoutParams saveLp =
        new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    saveLp.setMarginStart((int) (8 * getResources().getDisplayMetrics().density));
    actions.addView(btnSave, saveLp);

    android.widget.LinearLayout.LayoutParams actionsLp =
        new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    actionsLp.topMargin = (int) (8 * getResources().getDisplayMetrics().density);
    root.addView(actions, actionsLp);

    sheet.setContentView(root);
    sheet.show();

    input.setOnEditorActionListener(
        (v, actionId, event) -> {
          if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
            btnSave.performClick();
            return true;
          }
          return false;
        });
  }

  /**
   * Displays a context menu for the specified word, allowing the user to perform various actions,
   * such as editing, merging, splitting, deleting, changing case, or modifying the language.
   *
   * @param word the {@link OcrDoc.Word} instance for which the context menu is displayed
   */
  private void showContextMenu(OcrDoc.Word word) {
    if (getContext() == null) return;
    String[] items =
        new String[] {
          getString(R.string.cm_edit),
          getString(R.string.cm_merge_next),
          getString(R.string.cm_split),
          getString(R.string.cm_delete),
          getString(R.string.cm_case),
          getString(R.string.cm_lang)
        };
    AlertDialog dialog =
        new MaterialAlertDialogBuilder(requireContext())
            .setItems(
                items,
                (d, which) -> {
                  switch (which) {
                    case 0 -> showInlineEditDialog(word);
                    case 1 -> {
                      viewModel.markModified();
                      mergeWithNext(word);
                    }
                    case 2 -> {
                      viewModel.markModified();
                      splitWordMid(word);
                    }
                    case 3 -> {
                      viewModel.markModified();
                      deleteWord(word);
                    }
                    case 4 -> showCaseMenu(word);
                    case 5 -> showLanguageDialog(word);
                  }
                })
            .create();
    dialog.setOnShowListener(
        d -> DialogUtils.improveAlertDialogButtonContrastForNight(dialog, requireContext()));
    dialog.show();
  }

  /**
   * Displays a menu to change the case of the given word. The menu provides options to convert the
   * text to uppercase, lowercase, or title case. Changes are applied directly to the word and
   * propagated, with an autosave triggered.
   *
   * @param word the word object whose text is to be modified. It contains the current text and
   *     other properties.
   */
  private void showCaseMenu(OcrDoc.Word word) {
    String[] items =
        new String[] {
          getString(R.string.case_upper),
          getString(R.string.case_lower),
          getString(R.string.case_title)
        };
    AlertDialog dialog =
        new MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.cm_case)
            .setItems(
                items,
                (d, which) -> {
                  String t = word.t == null ? "" : word.t;
                  viewModel.markModified();
                  switch (which) {
                    case 0 -> word.t = t.toUpperCase(java.util.Locale.getDefault());
                    case 1 -> word.t = t.toLowerCase(java.util.Locale.getDefault());
                    case 2 -> word.t = toTitleCase(t);
                  }
                  word.e = true;
                  propagateAndAutosave();
                })
            .create();
    dialog.setOnShowListener(
        d -> DialogUtils.improveAlertDialogButtonContrastForNight(dialog, requireContext()));
    dialog.show();
  }

  /**
   * Displays a dialog to allow the user to select the language property of the given word from a
   * list of available OCR languages. Includes an option to re-run OCR for this word with the
   * selected language.
   *
   * @param word the {@link OcrDoc.Word} object whose language property will be edited
   */
  private void showLanguageDialog(OcrDoc.Word word) {
    if (getContext() == null) return;

    // Get available languages
    String[] codes = getAvailableLanguageCodes();
    String[] displayNames = mapCodesToDisplayNames(codes);

    // Find current selection index
    int currentIndex = -1;
    if (word.lang != null && !word.lang.isEmpty()) {
      for (int i = 0; i < codes.length; i++) {
        if (codes[i].equals(word.lang)) {
          currentIndex = i;
          break;
        }
      }
    }

    final int[] selectedIndex = {currentIndex};

    // Bottom Sheet im M3-Look (unified options bottom sheet pattern, see
    // DialogUtils.createOptionsBottomSheet)
    final BottomSheetDialog sheet =
        new BottomSheetDialog(requireContext(), R.style.ThemeOverlay_MakeACopy_BottomSheet);

    float density = getResources().getDisplayMetrics().density;
    android.widget.LinearLayout root = new android.widget.LinearLayout(requireContext());
    root.setOrientation(android.widget.LinearLayout.VERTICAL);
    int pad = (int) (16 * density);
    root.setPadding(pad, pad, pad, pad);

    // Title
    android.widget.TextView titleView = new android.widget.TextView(requireContext());
    titleView.setText(R.string.dialog_language_title);
    titleView.setTextAppearance(
        com.google.android.material.R.style.TextAppearance_Material3_TitleLarge);
    titleView.setPadding(0, 0, 0, (int) (8 * density));
    androidx.core.view.ViewCompat.setAccessibilityHeading(titleView, true);
    root.addView(titleView);

    // Single-choice language list (RadioGroup inside a ScrollView)
    android.widget.RadioGroup radioGroup = new android.widget.RadioGroup(requireContext());
    radioGroup.setOrientation(android.widget.LinearLayout.VERTICAL);
    for (int i = 0; i < displayNames.length; i++) {
      com.google.android.material.radiobutton.MaterialRadioButton rb =
          new com.google.android.material.radiobutton.MaterialRadioButton(requireContext());
      rb.setId(i);
      rb.setText(displayNames[i]);
      rb.setMinHeight((int) (48 * density));
      radioGroup.addView(rb);
    }
    if (currentIndex >= 0) radioGroup.check(currentIndex);
    radioGroup.setOnCheckedChangeListener((group, checkedId) -> selectedIndex[0] = checkedId);

    android.widget.ScrollView scroll = new android.widget.ScrollView(requireContext());
    scroll.addView(
        radioGroup,
        new android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    android.widget.LinearLayout.LayoutParams scrollLp =
        new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    root.addView(scroll, scrollLp);

    // Cap the list height so the action row stays visible with long language lists
    final int maxListHeight = (int) (getResources().getDisplayMetrics().heightPixels * 0.5f);
    scroll.post(
        () -> {
          if (scroll.getHeight() > maxListHeight) {
            scroll.getLayoutParams().height = maxListHeight;
            scroll.requestLayout();
          }
        });

    // Actions: Re-OCR on its own full-width row (three buttons side by side would not fit on
    // narrow screens), Cancel + Save right-aligned below
    android.widget.LinearLayout actions = new android.widget.LinearLayout(requireContext());
    actions.setOrientation(android.widget.LinearLayout.HORIZONTAL);
    actions.setGravity(android.view.Gravity.END);

    android.widget.Space spacer = new android.widget.Space(requireContext());
    actions.addView(spacer, new android.widget.LinearLayout.LayoutParams(0, 0, 1f));

    MaterialButton btnCancel =
        new MaterialButton(
            requireContext(), null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
    btnCancel.setText(getString(R.string.cancel));
    btnCancel.setOnClickListener(v -> sheet.dismiss());

    MaterialButton btnReOcr =
        new MaterialButton(
            requireContext(), null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
    btnReOcr.setText(R.string.btn_reocr);
    btnReOcr.setOnClickListener(
        v -> {
          if (selectedIndex[0] < 0 || selectedIndex[0] >= codes.length) {
            UIUtils.showToast(
                requireContext(),
                getString(R.string.reocr_no_language),
                android.widget.Toast.LENGTH_SHORT);
            return;
          }
          String newLang = codes[selectedIndex[0]];
          // Save the language first
          viewModel.markModified();
          word.lang = newLang;
          word.e = true;

          // Update status chips
          OcrDoc currentDoc = viewModel.getDoc().getValue();
          updateStatusChips(currentDoc);

          // Run Re-OCR for this word
          reOcrWord(word, newLang);
          sheet.dismiss();
        });

    MaterialButton btnSave = new MaterialButton(requireContext());
    btnSave.setText(R.string.btn_save);
    btnSave.setOnClickListener(
        v -> {
          viewModel.markModified();
          if (selectedIndex[0] >= 0 && selectedIndex[0] < codes.length) {
            word.lang = codes[selectedIndex[0]];
          } else {
            word.lang = null;
          }
          word.e = true;

          // Update status chips immediately to reflect the language change
          OcrDoc currentDoc = viewModel.getDoc().getValue();
          updateStatusChips(currentDoc);

          propagateAndAutosave();
          sheet.dismiss();
        });

    actions.addView(btnCancel);
    android.widget.LinearLayout.LayoutParams saveLp =
        new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    saveLp.setMarginStart((int) (8 * density));
    actions.addView(btnSave, saveLp);

    android.widget.LinearLayout.LayoutParams reOcrLp =
        new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    reOcrLp.topMargin = (int) (12 * density);
    root.addView(btnReOcr, reOcrLp);

    android.widget.LinearLayout.LayoutParams actionsLp =
        new android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    actionsLp.topMargin = (int) (8 * density);
    root.addView(actions, actionsLp);

    sheet.setContentView(root);
    sheet.show();
  }

  /**
   * Gets available OCR language codes.
   *
   * @return array of language codes (e.g., "eng", "deu", "fas")
   */
  private String[] getAvailableLanguageCodes() {
    return OcrModelManager.getAvailableLanguageCodes(requireContext());
  }

  /**
   * Maps language codes to display names.
   *
   * @param codes array of language codes
   * @return array of display names
   */
  private String[] mapCodesToDisplayNames(String[] codes) {
    String[] out = new String[codes.length];
    for (int i = 0; i < codes.length; i++) {
      out[i] = OCRUtils.codeToBaseDisplayName(codes[i]);
    }
    return out;
  }

  /**
   * Re-runs OCR for a single word using the specified language. Extracts the word's bounding box
   * region from the original image and performs OCR.
   *
   * @param word the word to re-OCR
   * @param newLang the language code to use for OCR (e.g., "eng", "deu", "fas")
   */
  private void reOcrWord(OcrDoc.Word word, String newLang) {
    if (getContext() == null || word == null || word.b == null || word.b.length < 4) {
      UIUtils.showToast(
          requireContext(), getString(R.string.reocr_failed), android.widget.Toast.LENGTH_SHORT);
      return;
    }

    // Show processing indicator
    UIUtils.showToast(
        requireContext(), getString(R.string.reocr_processing), android.widget.Toast.LENGTH_SHORT);

    // Get the original image the word boxes refer to
    android.graphics.Bitmap sourceBitmap = null;
    try {
      sourceBitmap = sourceBitmap();
    } catch (Throwable t) {
      dbgWarn("Failed to get source bitmap for re-OCR", t);
    }

    if (sourceBitmap == null || sourceBitmap.isRecycled()) {
      UIUtils.showToast(
          requireContext(), getString(R.string.reocr_failed), android.widget.Toast.LENGTH_SHORT);
      return;
    }

    // Extract word region with some padding for better OCR results
    int x = Math.max(0, word.b[0] - 5);
    int y = Math.max(0, word.b[1] - 5);
    int w = Math.min(word.b[2] + 10, sourceBitmap.getWidth() - x);
    int h = Math.min(word.b[3] + 10, sourceBitmap.getHeight() - y);

    if (w <= 0 || h <= 0) {
      UIUtils.showToast(
          requireContext(), getString(R.string.reocr_failed), android.widget.Toast.LENGTH_SHORT);
      return;
    }

    final android.graphics.Bitmap wordBitmap;
    try {
      wordBitmap = android.graphics.Bitmap.createBitmap(sourceBitmap, x, y, w, h);
    } catch (Throwable t) {
      dbgWarn("Failed to extract word bitmap", t);
      UIUtils.showToast(
          requireContext(), getString(R.string.reocr_failed), android.widget.Toast.LENGTH_SHORT);
      return;
    }

    // Run OCR on background thread
    new Thread(
            () -> {
              String newText = null;
              Float newConfidence = null;
              try {
                OCRHelper ocrHelper = ocrHelperProvider.get();
                ocrHelper.setLanguage(newLang);
                de.schliweb.makeacopy.utils.ocr.OCRHelper.OcrResultWords result =
                    ocrHelper.runOcrWithWords(wordBitmap);
                if (result != null && result.text != null) {
                  newText = result.text.trim();
                  // Extract confidence: prefer word-level confidence, fallback to mean confidence
                  if (result.words != null && !result.words.isEmpty()) {
                    // Use confidence from first recognized word (most relevant for single-word
                    // OCR)
                    float wordConf = result.words.get(0).getConfidence();
                    // Normalize: word confidences are 0-100, we need 0-1
                    newConfidence = (wordConf > 1.0f) ? (wordConf / 100f) : wordConf;
                  } else if (result.meanConfidence != null) {
                    // Fallback to mean confidence (0-100 -> 0-1)
                    newConfidence = result.meanConfidence / 100f;
                  }
                }
                ocrHelper.shutdown();
              } catch (Throwable t) {
                Log.w(TAG, "Re-OCR failed", t);
              } finally {
                try {
                  if (wordBitmap != null && !wordBitmap.isRecycled()) {
                    wordBitmap.recycle();
                  }
                } catch (Throwable ignore) {
                  // Best-effort; failure is non-critical
                }
              }

              final String finalText = newText;
              final Float finalConfidence = newConfidence;
              if (getActivity() != null) {
                getActivity()
                    .runOnUiThread(
                        () -> {
                          if (finalText != null && !finalText.isEmpty()) {
                            // Update the word with new OCR result
                            viewModel.markModified();
                            word.t = finalText;
                            word.e = true;

                            // Update confidence if available (for color-coded display)
                            if (finalConfidence != null) {
                              word.c =
                                  Math.max(0f, Math.min(1f, finalConfidence)); // clamp to [0,1]
                            }

                            // Refresh the document view to update color-coded confidence display
                            OcrDoc doc = viewModel.getDocValue();
                            if (doc != null) {
                              viewModel.setDoc(doc);
                            }
                            propagateAndAutosave();

                            UIUtils.showToast(
                                requireContext(),
                                getString(R.string.reocr_success, finalText),
                                android.widget.Toast.LENGTH_SHORT);
                          } else {
                            UIUtils.showToast(
                                requireContext(),
                                getString(R.string.reocr_failed),
                                android.widget.Toast.LENGTH_SHORT);
                          }
                        });
              }
            })
        .start();
  }

  /**
   * Merges the given word with the succeeding word in the OCR document, updating text, bounding
   * box, and confidence score while maintaining document structure.
   *
   * <p>Adjusts the current word's text by concatenating it with the succeeding word's text. Updates
   * the bounding box and recalculates confidence using area-based weighting. Removes the succeeding
   * word from the document after merging.
   *
   * @param word The word object to be merged with its immediately succeeding word in the OCR
   *     document.
   */
  private void mergeWithNext(OcrDoc.Word word) {
    OcrDoc doc = viewModel.getDoc().getValue();
    if (doc == null || doc.words == null) return;
    int idx = indexOfWord(doc, word.id);
    if (idx < 0 || idx + 1 >= doc.words.size()) return;
    OcrDoc.Word next = doc.words.get(idx + 1);
    if (next == null) return;
    String t1 = word.t == null ? "" : word.t.trim();
    String t2 = next.t == null ? "" : next.t.trim();
    word.t = (t1.isEmpty() || t2.isEmpty()) ? (t1 + t2) : (t1 + " " + t2);
    // union bbox
    int x1 = Math.min(word.b[0], next.b[0]);
    int y1 = Math.min(word.b[1], next.b[1]);
    int r1 = Math.max(word.b[0] + word.b[2], next.b[0] + next.b[2]);
    int b1 = Math.max(word.b[1] + word.b[3], next.b[1] + next.b[3]);
    word.b[0] = x1;
    word.b[1] = y1;
    word.b[2] = Math.max(0, r1 - x1);
    word.b[3] = Math.max(0, b1 - y1);
    // area-weighted confidence based on bbox areas
    try {
      float a1 = Math.max(0f, word.b[2]) * Math.max(0f, word.b[3]);
      float a2 = Math.max(0f, next.b[2]) * Math.max(0f, next.b[3]);
      float denom = Math.max(1f, a1 + a2);
      word.c = ((word.c * a1) + (next.c * a2)) / denom;
    } catch (Throwable ignore) {
      // fallback to simple average if any issue occurs
      word.c = (word.c + next.c) * 0.5f;
    }
    word.e = true;
    // remove next
    doc.words.remove(idx + 1);
    viewModel.setDoc(doc);
    propagateAndAutosave();
  }

  /**
   * Checks if a text string contains predominantly RTL (Right-to-Left) characters. Used to
   * determine text direction for proper word splitting in RTL languages like Persian and Arabic.
   *
   * @param text the text to check
   * @return true if the text contains predominantly RTL characters, false otherwise
   */
  private boolean isRtlText(String text) {
    if (text == null || text.isEmpty()) return false;

    int rtlCount = 0;
    int ltrCount = 0;

    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      byte directionality = Character.getDirectionality(cp);

      if (directionality == Character.DIRECTIONALITY_RIGHT_TO_LEFT
          || directionality == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
          || directionality == Character.DIRECTIONALITY_RIGHT_TO_LEFT_EMBEDDING
          || directionality == Character.DIRECTIONALITY_RIGHT_TO_LEFT_OVERRIDE) {
        rtlCount++;
      } else if (directionality == Character.DIRECTIONALITY_LEFT_TO_RIGHT
          || directionality == Character.DIRECTIONALITY_LEFT_TO_RIGHT_EMBEDDING
          || directionality == Character.DIRECTIONALITY_LEFT_TO_RIGHT_OVERRIDE) {
        ltrCount++;
      }

      i += Character.charCount(cp);
    }

    return rtlCount > ltrCount;
  }

  /**
   * Splits a given word at its approximate midpoint or nearest whitespace, creating two separate
   * words while adjusting their bounding boxes proportionally based on content distribution. For
   * LTR text: first part goes to left box, second part to right box. For RTL text: first part goes
   * to right box, second part to left box (because RTL reads right-to-left).
   *
   * @param word the word to be split. Its bounding box, text, and related data will be updated to
   *     reflect the split, and a new word object will be created and added to the document
   *     immediately after the original word.
   */
  private void splitWordMid(OcrDoc.Word word) {
    OcrDoc doc = viewModel.getDoc().getValue();
    if (doc == null || doc.words == null) return;
    int idx = indexOfWord(doc, word.id);
    if (idx < 0) return;
    String t = word.t == null ? "" : word.t;
    if (t.length() < 2) return; // nothing to split
    int mid = t.length() / 2;
    // try to split at nearest space to mid
    int leftSpace = t.lastIndexOf(' ', mid);
    int rightSpace = t.indexOf(' ', mid);
    int splitAt = (leftSpace >= 1) ? leftSpace : (rightSpace > 0 ? rightSpace : mid);
    String a = t.substring(0, splitAt).trim();
    String b = t.substring(splitAt).trim();
    if (a.isEmpty() || b.isEmpty()) return;

    // bbox split by x mid, proportionally by code point counts for robustness with multi-codepoint
    // chars
    int x = word.b[0];
    int y = word.b[1];
    int w = word.b[2];
    int h = word.b[3];
    int lenA = a.codePointCount(0, a.length());
    int lenB = b.codePointCount(0, b.length());
    int totalLen = Math.max(1, lenA + lenB);
    int w1 = Math.max(1, Math.round(w * (lenA / (float) totalLen)));
    int w2 = Math.max(1, w - w1);

    boolean isRtl = isRtlText(t);

    // For RTL: first part (a) goes to RIGHT box, second part (b) goes to LEFT box
    // For LTR: first part (a) goes to LEFT box, second part (b) goes to RIGHT box
    // The word order in doc.words stays the same (a first, b second) for correct text concatenation
    if (isRtl) {
      // RTL: original word gets RIGHT box with first part, new word gets LEFT box with second part
      word.t = a;
      word.b[0] = x + w2; // move to right side
      word.b[2] = w1;
      word.e = true;
      OcrDoc.Word nw = new OcrDoc.Word();
      nw.id = nextId(doc);
      nw.t = b;
      nw.b = new int[] {x, y, w2, h}; // left side
      nw.c = word.c;
      nw.e = true;
      nw.l = word.l;
      nw.k = word.k;
      nw.lang = word.lang;
      doc.words.add(idx + 1, nw);
    } else {
      // LTR: original word gets LEFT box with first part, new word gets RIGHT box with second part
      word.t = a;
      word.b[2] = w1;
      word.e = true;
      OcrDoc.Word nw = new OcrDoc.Word();
      nw.id = nextId(doc);
      nw.t = b;
      nw.b = new int[] {x + w1, y, w2, h};
      nw.c = word.c;
      nw.e = true;
      nw.l = word.l;
      nw.k = word.k;
      nw.lang = word.lang;
      doc.words.add(idx + 1, nw);
    }
    viewModel.setDoc(doc);
    propagateAndAutosave();
  }

  /**
   * Deletes the specified word from the OCR document if it exists.
   *
   * @param word the word to be deleted from the OCR document
   */
  private void deleteWord(OcrDoc.Word word) {
    OcrDoc doc = viewModel.getDoc().getValue();
    if (doc == null || doc.words == null) return;
    int idx = indexOfWord(doc, word.id);
    if (idx < 0) return;
    doc.words.remove(idx);
    viewModel.setDoc(doc);
    propagateAndAutosave();
  }

  /**
   * Finds the index of a word in the given OcrDoc that matches the specified ID.
   *
   * @param doc the OcrDoc object containing a list of words
   * @param id the ID of the word to search for
   * @return the index of the word with the specified ID, or -1 if the word is not found
   */
  private int indexOfWord(OcrDoc doc, int id) {
    for (int i = 0; i < doc.words.size(); i++) {
      if (doc.words.get(i) != null && doc.words.get(i).id == id) return i;
    }
    return -1;
  }

  /**
   * Calculates the next available ID for a word in the given document by determining the maximum
   * existing ID and incrementing it by one.
   *
   * @param doc the OcrDoc instance containing a list of words for which the next ID is calculated
   * @return the next available ID as an integer
   */
  private int nextId(OcrDoc doc) {
    int max = 0;
    for (OcrDoc.Word w : doc.words) if (w != null) max = Math.max(max, w.id);
    return max + 1;
  }

  /**
   * Converts the given string to title case, where the first letter of each word is capitalized and
   * the remaining letters are in lowercase. Words are considered to be substrings separated by
   * whitespace.
   *
   * @param s the input string to be converted to title case, may be null or empty
   * @return the converted string in title case; returns an empty string if the input is null or
   *     empty
   */
  private String toTitleCase(String s) {
    if (s == null || s.isEmpty()) return "";
    String[] parts = s.toLowerCase(java.util.Locale.getDefault()).split("\\s+", -1);
    StringBuilder sb = new StringBuilder();
    for (String p : parts) {
      if (p.isEmpty()) continue;
      sb.append(Character.toUpperCase(p.charAt(0)))
          .append(p.length() > 1 ? p.substring(1) : "")
          .append(' ');
    }
    return sb.toString().trim();
  }

  /**
   * Notifies the ViewModel that the document has been modified. This triggers dirty tracking and UI
   * updates.
   */
  private void propagateAndAutosave() {
    OcrDoc current = viewModel.getDoc().getValue();
    if (current != null) {
      viewModel.markModified();
    }
  }

  /**
   * Updates the document image matrix to match the overlay's transformation. This ensures the
   * background image zooms and pans together with the OCR overlay.
   *
   * @param imageView the ImageView displaying the document image
   * @param overlayView the OcrOverlayView whose transformation should be applied
   */
  private void updateDocumentImageMatrix(
      @Nullable android.widget.ImageView imageView, @Nullable OcrOverlayView overlayView) {
    if (imageView == null || overlayView == null) return;
    android.graphics.drawable.Drawable drawable = imageView.getDrawable();
    if (drawable == null) return;

    int imgW = drawable.getIntrinsicWidth();
    int imgH = drawable.getIntrinsicHeight();
    int vw = imageView.getWidth();
    int vh = imageView.getHeight();

    if (imgW <= 0 || imgH <= 0 || vw <= 0 || vh <= 0) return;

    // Get the overlay's transformation parameters
    float userScale = overlayView.getUserScale();
    float userOffsetX = overlayView.getUserOffsetX();
    float userOffsetY = overlayView.getUserOffsetY();

    // Calculate the same transformation as OcrOverlayView.computeTransform()
    float sx = vw / (float) imgW;
    float sy = vh / (float) imgH;
    float base = Math.min(sx, sy);
    float eff = base * Math.max(0.5f, Math.min(4.0f, userScale)); // clamp to [0.5, 4.0]
    float contentW = imgW * eff;
    float contentH = imgH * eff;
    float baseOffsetX = (vw - contentW) * 0.5f;
    float baseOffsetY = (vh - contentH) * 0.5f;
    float offsetX = baseOffsetX + userOffsetX;
    float offsetY = baseOffsetY + userOffsetY;

    // Apply the transformation to the ImageView
    android.graphics.Matrix matrix = new android.graphics.Matrix();
    matrix.setScale(eff, eff);
    matrix.postTranslate(offsetX, offsetY);
    imageView.setImageMatrix(matrix);
  }

  /**
   * Updates the status chips to display information derived from the provided OcrDoc object. This
   * method handles the total count of words, the percentage of low-confidence words, and the most
   * frequent language detected in the OCR document. The chips are updated dynamically with this
   * information.
   *
   * @param doc the OcrDoc object containing OCR results, including words and their related
   *     information. Can be null. If null or if the document does not contain words, the chips will
   *     display default or placeholder values.
   */
  private void updateStatusChips(@Nullable OcrDoc doc) {
    try {
      int total = (doc != null && doc.words != null) ? doc.words.size() : 0;
      int low = 0;
      java.util.HashMap<String, Integer> langCount = new java.util.HashMap<>();
      if (doc != null && doc.words != null) {
        for (OcrDoc.Word w : doc.words) {
          if (w != null) {
            if (w.c <= 0.60f) low++;
            if (w.lang != null && !w.lang.trim().isEmpty()) {
              String key = w.lang.trim();
              langCount.put(key, 1 + (langCount.containsKey(key) ? langCount.get(key) : 0));
            }
          }
        }
      }
      if (chipWords != null)
        try {
          chipWords.setText(getString(R.string.words_count_suffix_format, total));
        } catch (Throwable ignore) {
          // Best-effort; failure is non-critical
        }
      if (chipLow != null)
        try {
          int pct = (total > 0) ? Math.round((low * 100f) / total) : 0;
          String txt =
              (total > 0)
                  ? getString(R.string.low_percent_format, pct)
                  : getString(R.string.low_placeholder);
          chipLow.setText(txt);
        } catch (Throwable ignore) {
          // Best-effort; failure is non-critical
        }
      if (chipLang != null) {
        String bestLang = null;
        int best = 0;
        for (java.util.Map.Entry<String, Integer> e : langCount.entrySet()) {
          if (e.getValue() > best) {
            best = e.getValue();
            bestLang = e.getKey();
          }
        }
        if (bestLang == null) bestLang = "—";
        try {
          chipLang.setText(bestLang.toUpperCase(java.util.Locale.ROOT));
        } catch (Throwable ignore) {
          // Best-effort; failure is non-critical
        }
      }
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
  }

  /**
   * Constructs a full text representation from the provided OCR document by processing its lines
   * and words. If lines are available, it prioritizes their order; otherwise, it concatenates words
   * in their current order. Handles null or empty inputs gracefully.
   *
   * @param doc the OCR document containing lines and words. Can be null.
   * @return the constructed full text representation as a String. Returns an empty string if the
   *     input is null or if the content cannot be processed.
   */
  private String buildFullText(@Nullable OcrDoc doc) {
    if (doc == null) return "";
    java.util.List<RecognizedWord> words = toRecognizedWords(doc);
    String text =
        OCRPostProcessor.wordsToText(
            words, de.schliweb.makeacopy.utils.ocr.MultiColumnOcrPrefs.isEnabled(getContext()));
    if (text != null && !text.isEmpty()) return text;

    StringBuilder sb = new StringBuilder();
    try {
      boolean first = true;
      for (OcrDoc.Word w : OcrDocReadingOrder.sortedWordsForReading(doc)) {
        String t = w.t == null ? "" : w.t.trim();
        if (t.isEmpty()) continue;
        if (!first) sb.append(' ');
        sb.append(t);
        first = false;
      }
      return sb.toString();
    } catch (Throwable ignore) {
      return sb.toString();
    }
  }

  /** The word as the text reconstruction sees it, or {@code null} if it has no box. */
  @Nullable
  private static RecognizedWord toRecognizedWord(@Nullable OcrDoc.Word word) {
    if (word == null || word.b == null || word.b.length < 4) return null;
    android.graphics.RectF box =
        new android.graphics.RectF(
            word.b[0], word.b[1], word.b[0] + word.b[2], word.b[1] + word.b[3]);
    RecognizedWord rw = new RecognizedWord(word.t != null ? word.t : "", box, word.c, word.lang);
    rw.setBlockId(word.k);
    rw.setLineId(word.l);
    return rw;
  }

  private java.util.List<RecognizedWord> toRecognizedWords(@Nullable OcrDoc doc) {
    java.util.List<RecognizedWord> reviewedWords = new java.util.ArrayList<>();
    if (doc == null || doc.words == null) return reviewedWords;
    for (OcrDoc.Word word : doc.words) {
      RecognizedWord rw = toRecognizedWord(word);
      if (rw != null) {
        reviewedWords.add(rw);
      }
    }
    return reviewedWords;
  }

  /**
   * Handles the BACK button action. If there are unsaved changes, shows a confirmation dialog.
   * Otherwise, navigates back immediately.
   */
  private void handleBackAction() {
    if (viewModel.hasUnsavedChanges()) {
      // Show discard confirmation dialog
      AlertDialog dialog =
          new MaterialAlertDialogBuilder(requireContext())
              .setTitle(R.string.title_discard_changes)
              .setMessage(R.string.msg_discard_changes)
              .setPositiveButton(
                  R.string.btn_discard,
                  (dlg, which) -> {
                    viewModel.resetToOriginal();
                    navigateBack();
                  })
              .setNegativeButton(R.string.cancel, null)
              .create();
      dialog.setOnShowListener(
          d -> DialogUtils.improveAlertDialogButtonContrastForNight(dialog, requireContext()));
      dialog.show();
    } else {
      navigateBack();
    }
  }

  /** Navigates back using NavController to avoid infinite recursion with OnBackPressedCallback. */
  private void navigateBack() {
    try {
      androidx.navigation.NavController nav =
          androidx.navigation.Navigation.findNavController(requireView());
      if (!nav.popBackStack()) {
        // If popBackStack returns false, we're at the start destination
        requireActivity().finish();
      }
    } catch (Throwable t) {
      dbgWarn("navigateBack failed", t);
      try {
        requireActivity().finish();
      } catch (Throwable ignore) {
        // Best-effort; failure is non-critical
      }
    }
  }

  /**
   * Handles the SAVE button action. Validates and normalizes the document, then applies the review
   * result to the reviewed session page and/or the OCRViewModel and navigates back.
   */
  private void handleSaveAction() {
    // A text edit still waiting for its write-back belongs to what is saved
    if (editorHandler.hasCallbacks(applyEditorRunnable)) {
      editorHandler.removeCallbacks(applyEditorRunnable);
      applyEditorTextToDoc();
    }
    OcrDoc doc = viewModel.getDocValue();
    if (doc == null) {
      navigateBack();
      return;
    }

    // Normalize: trim word texts and remove empty words
    if (doc.words != null) {
      java.util.Iterator<OcrDoc.Word> it = doc.words.iterator();
      while (it.hasNext()) {
        OcrDoc.Word w = it.next();
        if (w != null && w.t != null) {
          w.t = w.t.trim();
          if (w.t.isEmpty()) {
            it.remove();
          }
        }
      }
    }

    java.util.List<RecognizedWord> reviewedWords = toRecognizedWords(doc);
    String reviewedText =
        OCRPostProcessor.wordsToText(
            reviewedWords,
            de.schliweb.makeacopy.utils.ocr.MultiColumnOcrPrefs.isEnabled(getContext()));
    if (reviewedText == null || reviewedText.isEmpty()) reviewedText = buildFullText(doc);

    // A session page of the export screen: its persisted result is what the export reads
    String pageId = viewModel.getPageId();
    if (pageId != null && !savePageResult(pageId, reviewedText, reviewedWords)) {
      UIUtils.showToast(
          requireContext(),
          getString(R.string.ocr_review_save_failed),
          android.widget.Toast.LENGTH_SHORT);
      return;
    }

    // Apply to OCRViewModel when the in-memory OCR state is the one under review
    if (pageId == null || viewModel.isPageOwnsOcrState()) {
      try {
        de.schliweb.makeacopy.ui.ocr.OCRViewModel ocrViewModel =
            new ViewModelProvider(requireActivity())
                .get(de.schliweb.makeacopy.ui.ocr.OCRViewModel.class);
        ocrViewModel.applyReviewResult(reviewedText, reviewedWords);
      } catch (Throwable t) {
        dbgWarn("Failed to apply review result to OCRViewModel", t);
      }
    }

    // Mark as saved and navigate back
    viewModel.markSaved();
    navigateBack();
  }

  /**
   * Writes the reviewed words and text as the persisted OCR result of a session page and points its
   * registry entry at them, so the PDF text layer, the TXT export and the library use the edits.
   *
   * @return whether the result was written
   */
  private boolean savePageResult(String pageId, String text, java.util.List<RecognizedWord> words) {
    Context app = requireContext().getApplicationContext();
    try {
      java.io.File wordsFile = PageOcrFiles.write(app, pageId, text, words);
      CompletedScansRegistry reg = CompletedScansRegistry.get(app);
      CompletedScan entry = reg.findById(pageId);
      if (entry != null) {
        reg.insertOrReplace(
            entry.withOcr(
                wordsFile.getAbsolutePath(), "words_json", CompletedScan.STATUS_OCR_COMPLETE));
      }
      return true;
    } catch (java.io.IOException e) {
      dbgWarn("Failed to save the reviewed page " + pageId, e);
      return false;
    }
  }

  @Override
  public void onDestroy() {
    super.onDestroy();
    // Leaving Review for good: drop the page and its image (kept across configuration changes)
    if (isRemoving() && viewModel != null) viewModel.clearPage();
  }

  /**
   * Called when the fragment's view is destroyed.
   *
   * <p>This method is part of the fragment lifecycle and is invoked to allow cleanup of resources
   * tied to the fragment's UI, such as removing callbacks and references from handlers and other UI
   * components.
   *
   * <p>- Removes pending callbacks from the editorHandler to prevent memory leaks or undesired
   * behavior after the view is destroyed. - Releases references to toolbar chips to avoid leaking
   * UI components tied to the action view.
   *
   * <p>Always calls the superclass implementation to ensure proper cleanup in the fragment's
   * lifecycle.
   */
  @Override
  public void onDestroyView() {
    super.onDestroyView();
    editorHandler.removeCallbacksAndMessages(null);
    if (previousSoftInputMode != null && getActivity() != null) {
      getActivity().getWindow().setSoftInputMode(previousSoftInputMode);
    }
    previousSoftInputMode = null;
    // Release toolbar chip references to avoid leaking the action view
    chipWords = null;
    chipLow = null;
    chipLang = null;
    overlay = null;
    textLayer = null;
    documentOcrOverlay = null;
    documentImage = null;
    chipZoom = null;
    chipZoomDocument = null;
    textModeEditor = null;
    overlayContainer = null;
    textModeContainer = null;
    documentModeContainer = null;
    minimapCard = null;
    minimap = null;
    // Recycle minimap bitmap to free memory
    try {
      if (minimapBitmap != null && !minimapBitmap.isRecycled()) {
        minimapBitmap.recycle();
      }
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
    minimapBitmap = null;
  }

  /** This lifecycle method is called when the activity is paused. */
  @Override
  public void onPause() {
    super.onPause();
  }

  /**
   * Saves the current instance state of the activity to the provided {@link Bundle}. This method is
   * used to persist the state of UI elements and variables so they can be restored when the
   * activity is recreated.
   *
   * @param outState The {@link Bundle} in which to place the activity's state data. This Bundle is
   *     passed to the {@code onCreate} method if the process is killed and restarted.
   */
  @Override
  public void onSaveInstanceState(@NonNull Bundle outState) {
    super.onSaveInstanceState(outState);
    View root = getView();
    if (root == null) return;
    com.google.android.material.button.MaterialButtonToggleGroup segmented =
        root.findViewById(R.id.segmented_group);
    de.schliweb.makeacopy.ui.ocr.review.view.OcrOverlayView overlay =
        root.findViewById(R.id.ocr_overlay);
    int mode = 0; // 0 = layout, 1 = text
    if (segmented != null) {
      int checked = segmented.getCheckedButtonId();
      mode = (checked == R.id.seg_text) ? 1 : 0;
    }
    outState.putInt(STATE_MODE, mode);
    if (overlay != null) {
      outState.putFloat(STATE_SCALE, overlay.getUserScale());
      outState.putFloat(STATE_OFF_X, overlay.getUserOffsetX());
      outState.putFloat(STATE_OFF_Y, overlay.getUserOffsetY());
    }
    outState.putBoolean(STATE_MINIMAP_VISIBLE, minimapVisible);
  }

  /**
   * This method is called immediately after the view has been created and binds any UI components
   * to their respective views, restoring their states if applicable. It ensures that UI elements
   * are in their appropriate states, like segmented buttons, overlays, and zoom functionality. It
   * also handles restoring scale, offsets, and visibility of certain components from the saved
   * instance state.
   *
   * @param view The root view associated with the fragment, used to find UI components within the
   *     layout.
   * @param savedInstanceState A Bundle object containing the saved state of the fragment, which is
   *     used to restore UI state, such as scale, offsets, visibility settings, and mode selections.
   */
  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);
    if (savedInstanceState == null) return;
    try {
      com.google.android.material.button.MaterialButtonToggleGroup segmented =
          view.findViewById(R.id.segmented_group);
      int mode = savedInstanceState.getInt(STATE_MODE, 0);
      if (segmented != null) {
        segmented.check(mode == 1 ? R.id.seg_text : R.id.seg_layout);
      }

      float s = savedInstanceState.getFloat(STATE_SCALE, Float.NaN);
      float ox = savedInstanceState.getFloat(STATE_OFF_X, 0f);
      float oy = savedInstanceState.getFloat(STATE_OFF_Y, 0f);
      minimapVisible = savedInstanceState.getBoolean(STATE_MINIMAP_VISIBLE, true);
      // Apply minimap visibility to placeholder if present
      setVisible(minimapCard, minimapVisible);
      if (!Float.isNaN(s)) {
        // Prevent the one-time auto-fit from overriding restored state
        initialFitApplied = true;
        // Apply scale consistently
        applyScale(s);
        // Restore pan offsets
        if (overlay != null) overlay.setUserOffset(ox, oy);
        if (textLayer != null) textLayer.setUserOffset(ox, oy);
      }
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
  }

  /**
   * Rotates the given Bitmap by the specified degree in a clockwise direction. If the degrees are a
   * multiple of 360, the original Bitmap is returned unchanged.
   *
   * @param src The Bitmap to be rotated. Must not be null.
   * @param degreesCW The number of degrees to rotate the Bitmap clockwise. Values outside the range
   *     [0, 360) will be normalized.
   * @return A new rotated Bitmap object, or the original Bitmap if no rotation is applied.
   */
  private static Bitmap rotateBitmap(Bitmap src, int degreesCW) {
    int deg = ((degreesCW % 360) + 360) % 360;
    if (deg == 0) return src;
    Matrix m = new Matrix();
    m.postRotate(deg);
    return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
  }
}
