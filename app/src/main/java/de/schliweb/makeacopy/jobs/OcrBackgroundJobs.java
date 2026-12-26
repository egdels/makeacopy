/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.jobs;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.util.Log;
import de.schliweb.makeacopy.data.CompletedScansRegistry;
import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import de.schliweb.makeacopy.utils.image.ImageDecodeUtils;
import de.schliweb.makeacopy.utils.ocr.OCRHelper;
import de.schliweb.makeacopy.utils.ocr.OCRUtils;
import de.schliweb.makeacopy.utils.ocr.OcrRecognitionPipeline;
import de.schliweb.makeacopy.utils.ocr.PageOcrFiles;
import de.schliweb.makeacopy.utils.ocr.RecognizedWord;
import java.io.File;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import lombok.experimental.UtilityClass;

/**
 * Minimal background OCR job runner without external dependencies. Ensures only one OCR job per
 * page id runs at a time. After success/failure, broadcasts ACTION_OCR_UPDATED with extras.
 *
 * <p>Recognition itself (adaptive preprocessing, optional auto-rotation with best-result selection
 * and early-exit, optional layout analysis with a full-page fallback) is shared with {@code
 * OCRFragment.performOCR()} via {@link OcrRecognitionPipeline}. Language resolution, Best/Fast
 * model detection and page-segmentation mode (PSM) tuning mirror the foreground pipeline. UI- and
 * ViewModel-only steps (toasts, navigation, transform pushes) are intentionally omitted.
 */
@UtilityClass
public final class OcrBackgroundJobs {
  private static final String TAG = "OcrBackgroundJobs";

  public static final String ACTION_OCR_UPDATED = "de.schliweb.makeacopy.ACTION_OCR_UPDATED";
  public static final String EXTRA_PAGE_ID = "page_id";
  public static final String EXTRA_SUCCESS = "success";

  // SharedPreferences keys mirrored from OCRFragment so background jobs honor the same user
  // preferences as the foreground OCR. Keep names in sync with OCRFragment.
  private static final String PREFS_NAME = "export_options";
  private static final String BUNDLE_OCR_AUTO_ROTATE_APPLY_EXPORT = "ocr_auto_rotate_apply_export";

  private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
  private static final Set<String> running = Collections.synchronizedSet(new HashSet<>());
  private static final Set<String> cancelled = Collections.synchronizedSet(new HashSet<>());

  // Pages whose image is being replaced while a job for the old image is in flight (see
  // supersede). Both guarded by the monitor of "running".
  private static final Set<String> superseded = new HashSet<>();
  private static final java.util.Map<String, Runnable> rerun = new java.util.HashMap<>();

  // Held while a job checks for cancellation and writes its result, so that after supersede()
  // returned no result for the old image can appear any more
  private static final Object PERSIST_LOCK = new Object();

  /** Whether an OCR job for {@code pageId} is queued or running. */
  public static boolean isRunning(String pageId) {
    return pageId != null && running.contains(pageId);
  }

  /**
   * Requests cancellation of a currently running background OCR job for the given page id. The job
   * checks the cancellation flag at well-defined points (before init, between rotation attempts)
   * and aborts as soon as possible. If no job is running for {@code pageId}, this is a no-op.
   */
  public static void cancel(String pageId) {
    if (pageId == null) return;
    cancelled.add(pageId);
  }

  /**
   * The image of {@code pageId} is about to be replaced (the crop was edited again): a job still
   * queued or running for the old image must neither deliver its result nor report an end. It is
   * cancelled, and once this method returned it writes nothing any more. A job requested for the
   * page afterwards ({@link #enqueueReprocess}) runs when the old one has wound down. Call it
   * before the new image is written, not on the main thread. No-op without a job in flight.
   */
  public static void supersede(String pageId) {
    if (pageId == null) return;
    synchronized (PERSIST_LOCK) {
      synchronized (running) {
        if (!running.contains(pageId)) return;
        superseded.add(pageId);
        cancelled.add(pageId);
      }
    }
  }

  /**
   * Enqueues a background reprocessing task for Optical Character Recognition (OCR) on a scanned
   * page. The method will attempt to generate and store OCR results including text and recognized
   * words for the specified page.
   *
   * @param ctx The application context used for accessing system resources.
   * @param pageId The unique identifier of the scanned page to be reprocessed.
   * @param languageOpt Optional language code for OCR processing (e.g., "eng" for English). If null
   *     or empty, a default language will be used.
   * @param ocrHelperSupplier Supplier for OCRHelper instances (DI-friendly). Must not be {@code
   *     null}.
   */
  public static void enqueueReprocess(
      Context ctx,
      String pageId,
      String languageOpt,
      java.util.function.Supplier<OCRHelper> ocrHelperSupplier) {
    if (ctx == null || pageId == null) return;
    final Context app = ctx.getApplicationContext();
    synchronized (running) {
      if (running.contains(pageId)) {
        if (superseded.contains(pageId)) {
          // The job in flight reads the old image: this one follows as soon as it has ended
          rerun.put(pageId, () -> runJob(app, pageId, languageOpt, ocrHelperSupplier));
          Log.d(TAG, "Job for the replaced image follows for pageId=" + pageId);
        } else {
          Log.d(TAG, "Job already running for pageId=" + pageId);
        }
        return;
      }
      running.add(pageId);
      superseded.remove(pageId);
    }
    cancelled.remove(pageId);
    EXEC.execute(() -> runJob(app, pageId, languageOpt, ocrHelperSupplier));
  }

  /** Runs one OCR job on the executor thread and broadcasts the outcome. */
  private static void runJob(
      Context app,
      String pageId,
      String languageOpt,
      java.util.function.Supplier<OCRHelper> ocrHelperSupplier) {
    boolean success = false;
    OCRHelper helper = null;
    try {
      CompletedScansRegistry reg = CompletedScansRegistry.get(app);
      CompletedScan s = findScan(reg, pageId);
      if (s == null) throw new RuntimeException("Entry not found in registry: " + pageId);
      Bitmap bmp = loadUprightBitmap(s);
      if (bmp == null) throw new RuntimeException("No bitmap available for OCR");

      if (cancelled.contains(pageId)) {
        throw new OcrRecognitionPipeline.CancelledException("Cancelled before OCR init");
      }

      helper = ocrHelperSupplier.get();
      configureHelper(app, helper, languageOpt);

      OcrRecognitionPipeline.Options prefs = readJobPrefs(app);

      // Note: unlike OCRFragment we do not apply user rotation here, the bitmap is already upright
      // after the legacy-metadata rotation step.
      OcrRecognitionPipeline.Attempt best =
          OcrRecognitionPipeline.recognizeBestRotation(
                  helper, bmp, prefs, () -> cancelled.contains(pageId))
              .best();
      synchronized (PERSIST_LOCK) {
        // Cancelled while reading: the page was removed or its image replaced (supersede), and
        // this result, with the registry entry from the job's start, would overwrite the new state
        if (cancelled.contains(pageId)) {
          throw new OcrRecognitionPipeline.CancelledException("Cancelled before saving the result");
        }
        persistResult(app, reg, s, best != null ? best.result() : null);
      }
      success = true;
    } catch (OcrRecognitionPipeline.CancelledException c) {
      // Cancelled jobs end without success and without persisting OCR_FAILED.
      Log.w(TAG, c.getMessage() + " for pageId=" + pageId);
    } catch (Throwable t) {
      Log.e(TAG, "Background OCR failed", t);
      // Persist OCR_FAILED so the failure survives process death and stays visible in the UI.
      markPageOcrFailed(app, pageId);
    } finally {
      Runnable next;
      boolean silent;
      synchronized (running) {
        // A superseded job ends without a word: whoever replaced the image reports for the page
        silent = superseded.remove(pageId);
        next = rerun.remove(pageId);
        cancelled.remove(pageId);
        if (next == null) running.remove(pageId);
      }
      if (next != null) {
        EXEC.execute(next);
      } else if (!silent) {
        broadcastUpdated(app, pageId, success);
      }
    }
  }

  private static CompletedScan findScan(CompletedScansRegistry reg, String pageId) {
    for (CompletedScan it : reg.listAllOrderedByDateDesc()) {
      if (it != null && pageId.equals(it.id())) return it;
    }
    return null;
  }

  /**
   * Decodes the page image (falling back to the thumbnail) and makes sure the text is upright. The
   * persisted OCR words of the page are in the coordinates of this bitmap.
   */
  public static Bitmap loadUprightBitmap(CompletedScan s) {
    Bitmap bmp = null;
    if (s.filePath() != null) bmp = ImageDecodeUtils.decodeFull(s.filePath());
    if (bmp == null && s.thumbPath() != null) bmp = ImageDecodeUtils.decodeFull(s.thumbPath());
    // For rare legacy metadata entries: apply rotation before OCR so text is upright
    if (bmp != null && "metadata".equalsIgnoreCase(s.orientationMode())) {
      try {
        Bitmap rotated = OcrRecognitionPipeline.rotateBitmap(bmp, s.rotationDeg());
        if (rotated != null) bmp = rotated;
      } catch (Throwable ignore) {
        // Best-effort; failure is non-critical
      }
    }
    return bmp;
  }

  /** Applies the language and the detection quality option (mirrors OCRFragment). */
  private static void configureHelper(Context app, OCRHelper helper, String languageOpt) {
    // "Best OCR quality" (default on) applies to every OCR run, not only to the OCR screen;
    // without it the job detected at the lower resolution and found fewer small lines.
    boolean bestOcr = true;
    try {
      bestOcr =
          app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
              .getBoolean(de.schliweb.makeacopy.ui.ocr.OCRFragment.BUNDLE_PADDLE_BEST_OCR, true);
    } catch (Throwable ignore) {
      // keep the default
    }
    helper.setPaddleHighQualityDetectionEnabled(bestOcr);
    Log.d(TAG, "configureHelper: best OCR quality=" + bestOcr);
    // Determine effective language: use provided, else map from system locale
    String effLang = OCRUtils.resolveEffectiveLanguage(languageOpt);
    try {
      if (effLang != null && !effLang.trim().isEmpty()) {
        helper.setLanguage(effLang);
      }
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
  }

  private static OcrRecognitionPipeline.Options readJobPrefs(Context app) {
    try {
      SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
      return new OcrRecognitionPipeline.Options(
          sp.getBoolean(BUNDLE_OCR_AUTO_ROTATE_APPLY_EXPORT, false));
    } catch (Throwable ignore) {
      return new OcrRecognitionPipeline.Options(false);
    }
  }

  /**
   * Writes text.txt / words.json (dropping earlier Review edits) and points the registry entry at
   * the new OCR artifact.
   */
  private static void persistResult(
      Context app, CompletedScansRegistry reg, CompletedScan s, OCRHelper.OcrResultWords bestResult)
      throws java.io.IOException {
    String text = (bestResult != null && bestResult.text != null) ? bestResult.text : "";
    List<RecognizedWord> words = (bestResult != null) ? bestResult.words : null;

    File wordsFile = PageOcrFiles.write(app, s.id(), text, words);

    // Update registry to prefer words_json. Preserve multi-page metadata
    // (sourceType/pdfPageIndex) and mark the page as OCR_COMPLETE.
    CompletedScan updated =
        s.withOcr(wordsFile.getAbsolutePath(), "words_json", CompletedScan.STATUS_OCR_COMPLETE);
    try {
      reg.remove(s.id());
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
    try {
      reg.insert(updated);
    } catch (Throwable e) {
      Log.w(TAG, "Failed to insert updated OCR entry", e);
    }
  }

  /** Notifies the UI (if alive). */
  private static void broadcastUpdated(Context app, String pageId, boolean success) {
    Intent intent = new Intent(ACTION_OCR_UPDATED);
    intent.putExtra(EXTRA_PAGE_ID, pageId);
    intent.putExtra(EXTRA_SUCCESS, success);
    try {
      intent.setPackage(app.getPackageName()); // keep broadcast within app
      app.sendBroadcast(intent);
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
  }

  /**
   * Best-effort registry update that marks a page as {@link CompletedScan#STATUS_OCR_FAILED} while
   * preserving all other persisted fields. No-op when the page no longer exists.
   */
  private static void markPageOcrFailed(Context app, String pageId) {
    try {
      CompletedScansRegistry reg = CompletedScansRegistry.get(app);
      CompletedScan s = findScan(reg, pageId);
      if (s == null) return;
      CompletedScan failed =
          s.withOcr(s.ocrTextPath(), s.ocrFormat(), CompletedScan.STATUS_OCR_FAILED);
      reg.remove(s.id());
      reg.insert(failed);
    } catch (Throwable t) {
      Log.w(TAG, "Failed to persist OCR_FAILED status for pageId=" + pageId, t);
    }
  }
}
