/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.data;

import android.util.Log;
import androidx.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Reads and replaces a small JSON index file so that a crash or a read error never costs the index.
 *
 * <ul>
 *   <li>A write goes to {@code <name>.tmp} and replaces the index with one atomic rename. The index
 *       is never deleted first, so at every moment either the old or the new index exists.
 *   <li>A read error ({@link IOException}) is reported to the caller, who must not write an empty
 *       index over a file that merely could not be read.
 *   <li>A damaged index (it reads, but does not parse) is replaced by the leftover {@code .tmp} of
 *       the last write when that one parses; otherwise it is kept as {@code <name>.corrupt}.
 * </ul>
 */
final class IndexFileStore {

  private IndexFileStore() {}

  /** Turns the file content into the index object; returns null or throws when it is unusable. */
  interface Parser<T> {
    @Nullable
    T parse(String json);
  }

  /**
   * Loads the index.
   *
   * @return the parsed index, or null when there is none (no file, or a damaged one that has been
   *     set aside)
   * @throws IOException when the index exists but cannot be read; nothing is known about its
   *     content then
   */
  @Nullable
  static <T> T load(File index, Parser<T> parser, String tag) throws IOException {
    File tmp = tmpOf(index);
    if (index.exists()) {
      T parsed = tryParse(readAll(index), parser);
      if (parsed != null) return parsed;
      T fromTmp = tmp.exists() ? tryParse(readQuietly(tmp), parser) : null;
      if (fromTmp != null) {
        Log.w(tag, "load: index damaged, using the last written copy");
        return fromTmp;
      }
      Log.e(tag, "load: index damaged, kept as " + corruptOf(index).getName());
      quarantine(index);
      return null;
    }
    if (tmp.exists()) {
      // An older version deleted the index before renaming; a process death in between left only
      // the complete temporary file.
      T fromTmp = tryParse(readQuietly(tmp), parser);
      if (fromTmp != null) Log.w(tag, "load: index missing, using the last written copy");
      return fromTmp;
    }
    return null;
  }

  /** Replaces the index with the given content in one atomic step. */
  static void write(File index, String json) throws IOException {
    File dir = index.getParentFile();
    if (dir != null && !dir.exists()) {
      //noinspection ResultOfMethodCallIgnored
      dir.mkdirs();
    }
    File tmp = tmpOf(index);
    try (FileOutputStream fos = new FileOutputStream(tmp)) {
      fos.write(json.getBytes(StandardCharsets.UTF_8));
      fos.flush();
      try {
        fos.getFD().sync();
      } catch (IOException ignore) {
        // Best-effort; the rename below is what keeps the index consistent
      }
    }
    try {
      Files.move(
          tmp.toPath(),
          index.toPath(),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(tmp.toPath(), index.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }
  }

  /** True when a damaged index was set aside; its entries are unknown to the current index. */
  static boolean hasQuarantined(File index) {
    return corruptOf(index).exists();
  }

  private static void quarantine(File index) {
    try {
      Files.move(index.toPath(), corruptOf(index).toPath(), StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      // Leave it in place; it will be found damaged again
    }
  }

  private static File tmpOf(File index) {
    return new File(index.getParentFile(), index.getName() + ".tmp");
  }

  private static File corruptOf(File index) {
    return new File(index.getParentFile(), index.getName() + ".corrupt");
  }

  @Nullable
  private static <T> T tryParse(@Nullable String json, Parser<T> parser) {
    if (json == null) return null;
    try {
      return parser.parse(json);
    } catch (RuntimeException e) {
      return null;
    }
  }

  @Nullable
  private static String readQuietly(File f) {
    try {
      return readAll(f);
    } catch (IOException e) {
      return null;
    }
  }

  private static String readAll(File f) throws IOException {
    try (FileInputStream fis = new FileInputStream(f)) {
      byte[] buffer = new byte[8192];
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      int read;
      while ((read = fis.read(buffer)) != -1) baos.write(buffer, 0, read);
      return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }
  }
}
