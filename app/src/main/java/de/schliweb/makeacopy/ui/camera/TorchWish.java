/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.ui.camera;

/**
 * What the user wants from the flashlight while a document is being scanned.
 *
 * <p>The camera screen is rebuilt for every page and the camera closes whenever the app is left, so
 * the lamp itself goes out each time. This object lives in the activity-wide {@link
 * CameraViewModel} and remembers the wish, so the lamp can be switched on again. The wish ends with
 * the document, when the user switches the lamp off, or after {@link #MAX_AGE_MS} without a camera
 * screen.
 *
 * <p>It also keeps the low-light prompt from returning on every page: at most one prompt per {@link
 * #MIN_TIME_BETWEEN_PROMPTS_MS}, and none again for a document once it was declined.
 *
 * <p>All times are milliseconds of a monotonic clock.
 */
final class TorchWish {

  static final long MAX_AGE_MS = 15 * 60_000L;
  static final long MIN_TIME_BETWEEN_PROMPTS_MS = 60_000L;

  private boolean wanted;
  private long lastUsedAt;
  private boolean documentSeen;
  private boolean promptDeclined;
  private boolean promptShownOnce;
  private long lastPromptAt;

  /** The user switched the lamp on or off. */
  void set(boolean on, long now) {
    wanted = on;
    lastUsedAt = now;
  }

  /**
   * A camera screen is ready to scan.
   *
   * @param documentOpen whether the document already has a page
   * @return whether the lamp should be switched on
   */
  boolean onCameraReady(boolean documentOpen, long now) {
    if (documentOpen) {
      documentSeen = true;
    } else if (documentSeen) {
      // The document that had pages is gone: a new one starts without lamp and may ask again
      documentSeen = false;
      wanted = false;
      promptDeclined = false;
    }
    if (wanted && now - lastUsedAt > MAX_AGE_MS) wanted = false;
    if (wanted) lastUsedAt = now;
    return wanted;
  }

  /** The camera was reopened on the same screen, for example after returning to the app. */
  boolean onCameraReopened(long now) {
    if (wanted && now - lastUsedAt > MAX_AGE_MS) wanted = false;
    if (wanted) lastUsedAt = now;
    return wanted;
  }

  boolean isWanted() {
    return wanted;
  }

  boolean mayPrompt(long now) {
    if (promptDeclined) return false;
    return !promptShownOnce || now - lastPromptAt >= MIN_TIME_BETWEEN_PROMPTS_MS;
  }

  void promptShown(long now) {
    promptShownOnce = true;
    lastPromptAt = now;
  }

  /** The user answered the prompt with "no" for this document. */
  void promptDeclined() {
    promptDeclined = true;
  }
}
