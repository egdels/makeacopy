/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.utils.infra;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Log;
import androidx.annotation.NonNull;
import lombok.experimental.UtilityClass;

/**
 * A utility class providing functionality to interact with files and URIs, including methods for
 * extracting display names from URIs. This class is designed to accommodate different schemes such
 * as "content" and "file", and provides fallback mechanisms for unrecognized schemes.
 *
 * <p>This class is not intended to be instantiated.
 */
@UtilityClass
public class FileUtils {
  private static final String TAG = "FileUtils";

  /**
   * Extracts and returns the display name from the given URI. Handles URIs with content and file
   * schemes, and falls back to returning the URI string if the display name cannot be determined.
   *
   * @param context The application context used to access resources and content providers.
   * @param uri The URI from which to extract the display name.
   * @return The extracted display name, or the URI string if the display name cannot be determined.
   */
  public static String getDisplayNameFromUri(Context context, Uri uri) {
    if (uri == null) {
      Log.d(TAG, "getDisplayNameFromUri: URI is null");
      return null;
    }

    Log.d(TAG, "getDisplayNameFromUri: Input URI: " + uri);
    Log.d(TAG, "getDisplayNameFromUri: URI scheme: " + uri.getScheme());

    String result = null;

    // For content scheme URIs, try to query the content provider for the display name
    if (ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
      Log.d(TAG, "getDisplayNameFromUri: Processing content:// URI");
      try {
        // Try to get the display name from the OpenableColumns
        Cursor cursor =
            context
                .getContentResolver()
                .query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null);

        if (cursor != null && cursor.moveToFirst()) {
          int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
          if (nameIndex != -1) {
            String displayName = cursor.getString(nameIndex);
            Log.d(TAG, "getDisplayNameFromUri: Found display name from cursor: " + displayName);
            cursor.close();
            result = displayName;
          } else {
            Log.d(TAG, "getDisplayNameFromUri: DISPLAY_NAME column not found in cursor");
            cursor.close();
          }
        } else {
          Log.d(TAG, "getDisplayNameFromUri: Cursor is null or empty");
          if (cursor != null) cursor.close();
        }

        // If we couldn't get the display name, try to get it from the last path segment
        if (result == null) {
          String lastPathSegment = uri.getLastPathSegment();
          Log.d(TAG, "getDisplayNameFromUri: Last path segment: " + lastPathSegment);
          if (lastPathSegment != null) {
            result = lastPathSegment;
            Log.d(TAG, "getDisplayNameFromUri: Using last path segment as filename: " + result);
          }
        }
      } catch (Exception e) {
        Log.e(TAG, "Error getting display name from content URI", e);
      }
    }
    // For file scheme URIs, extract the filename from the path
    else if (ContentResolver.SCHEME_FILE.equals(uri.getScheme())) {
      Log.d(TAG, "getDisplayNameFromUri: Processing file:// URI");
      String path = uri.getPath();
      Log.d(TAG, "getDisplayNameFromUri: File path: " + path);
      if (path != null) {
        int lastSlashIndex = path.lastIndexOf('/');
        if (lastSlashIndex != -1 && lastSlashIndex < path.length() - 1) {
          result = path.substring(lastSlashIndex + 1);
          Log.d(TAG, "getDisplayNameFromUri: Extracted filename from path: " + result);
        } else {
          Log.d(TAG, "getDisplayNameFromUri: Could not extract filename from path");
        }
      }
    } else {
      Log.d(TAG, "getDisplayNameFromUri: Unknown URI scheme: " + uri.getScheme());
    }

    // If all else fails, return the URI string
    if (result == null) {
      result = uri.toString();
      Log.d(TAG, "getDisplayNameFromUri: Falling back to URI string: " + result);
    }

    Log.d(TAG, "getDisplayNameFromUri: Final result: " + result);
    return result;
  }

  /**
   * Checks if a URI is readable without actually reading its content. This is a lightweight check
   * that attempts to open the URI for reading and immediately closes it.
   *
   * @param context The application context used to access the content resolver.
   * @param uri The URI to check for readability.
   * @return true if the URI can be opened for reading, false otherwise.
   */
  public static boolean isUriReadable(Context context, Uri uri) {
    if (context == null || uri == null) return false;
    try {
      ContentResolver cr = context.getContentResolver();
      try (android.os.ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "r")) {
        if (pfd != null) return true;
      } catch (Throwable ignore) {
        // fallback to stream
        try (java.io.InputStream is = cr.openInputStream(uri)) {
          return is != null;
        }
      }
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
    return false;
  }

  /**
   * Checks if a URI string is readable without actually reading its content. This is a lightweight
   * check that attempts to open the URI for reading and immediately closes it.
   *
   * @param context The application context used to access the content resolver.
   * @param uriString The URI string to check for readability.
   * @return true if the URI can be opened for reading, false otherwise.
   */
  public static boolean isUriReadable(Context context, String uriString) {
    if (context == null || uriString == null || uriString.isEmpty()) return false;
    try {
      Uri uri = Uri.parse(uriString);
      return isUriReadable(context, uri);
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
    return false;
  }

  /**
   * Extracts the first URI string from a simple JSON array representation. This is a lightweight
   * parser for arrays like ["content://..."] or ["file://..."] without requiring a full JSON
   * library dependency.
   *
   * @param json The JSON string to parse, expected to be a JSON array containing URI strings.
   * @return The first URI string found in the array, or null if none is found or if the input is
   *     invalid.
   */
  public static String firstUriFromJson(String json) {
    if (json == null) return null;
    try {
      // Very small, dependency-free parser: find first quoted string in a JSON array
      int i = json.indexOf('"');
      while (i >= 0 && i + 1 < json.length()) {
        if (i > 0 && json.charAt(i - 1) == '\\') { // skip escaped quotes
          i = json.indexOf('"', i + 1);
          continue;
        }
        int j = json.indexOf('"', i + 1);
        while (j > i && json.charAt(j - 1) == '\\') {
          j = json.indexOf('"', j + 1);
        }
        if (j > i) {
          return json.substring(i + 1, j);
        } else {
          break;
        }
      }
    } catch (Throwable ignore) {
      // Best-effort; failure is non-critical
    }
    return null;
  }

  /**
   * Checks whether a given display name is missing the expected file extension (case-insensitive).
   *
   * @param displayName The current display name of the file.
   * @param expectedExtension The expected extension including the dot (e.g. {@code ".pdf"}).
   * @return {@code true} if the display name is non-null and does not end with the expected
   *     extension, {@code false} otherwise.
   */
  public static boolean needsExtension(String displayName, String expectedExtension) {
    if (displayName == null || expectedExtension == null) return false;
    return !displayName
        .toLowerCase(java.util.Locale.ROOT)
        .endsWith(expectedExtension.toLowerCase(java.util.Locale.ROOT));
  }

  /**
   * Ensures that a SAF document URI has the expected file extension. Some document providers (e.g.
   * Nextcloud) may strip the extension from the display name when creating a file via SAF. This
   * method checks the current display name and, if the expected extension is missing, attempts to
   * rename the document to include it.
   *
   * @param context The application context.
   * @param uri The URI of the document to check.
   * @param expectedExtension The expected extension including the dot (e.g. {@code ".pdf"}).
   * @return The (possibly updated) URI after renaming, or the original URI if no rename was needed
   *     or the rename failed.
   */
  @NonNull
  public static Uri ensureExtension(
      @NonNull Context context, @NonNull Uri uri, @NonNull String expectedExtension) {
    try {
      String displayName = getDisplayNameFromUri(context, uri);
      if (displayName != null && needsExtension(displayName, expectedExtension)) {
        Log.d(
            TAG,
            "ensureExtension: display name '"
                + displayName
                + "' missing extension '"
                + expectedExtension
                + "', attempting rename");
        String newName = displayName + expectedExtension;
        Uri renamed = DocumentsContract.renameDocument(context.getContentResolver(), uri, newName);
        if (renamed != null) {
          Log.d(TAG, "ensureExtension: renamed to " + renamed);
          return renamed;
        }
        Log.w(TAG, "ensureExtension: renameDocument returned null");
      }
    } catch (Throwable t) {
      Log.w(TAG, "ensureExtension: best-effort rename failed", t);
    }
    return uri;
  }

  /**
   * Removes the target of an export that failed, so no empty or half-written file with the chosen
   * name stays behind. Best effort: a target that cannot be deleted is left alone.
   *
   * @return {@code true} if the file was removed
   */
  public static boolean deleteFailedExportTarget(Context context, Uri target) {
    if (context == null || target == null) return false;
    try {
      boolean deleted = DocumentsContract.deleteDocument(context.getContentResolver(), target);
      Log.i(TAG, "deleteFailedExportTarget: removed=" + deleted);
      return deleted;
    } catch (Exception | LinkageError e) {
      Log.w(TAG, "deleteFailedExportTarget: could not remove the target", e);
      return false;
    }
  }

  /**
   * Opens the target for writing and discards what it held before.
   *
   * <p>Since Android 10 the plain mode {@code "w"} no longer truncates: when the user picks an
   * existing, longer file in the save dialog, the tail of the old file would stay behind the new
   * content and leave a damaged PDF, ZIP or text file. {@code "wt"} truncates; a provider that
   * refuses it gets {@code "w"} as before.
   *
   * @return the stream, or null when the provider returns none
   */
  public static java.io.OutputStream openOutputStreamTruncating(
      android.content.ContentResolver resolver, Uri uri) throws java.io.FileNotFoundException {
    try {
      return resolver.openOutputStream(uri, "wt");
    } catch (java.io.FileNotFoundException
        | IllegalArgumentException
        | UnsupportedOperationException e) {
      Log.w(TAG, "openOutputStreamTruncating: provider refused \"wt\", using \"w\"");
      return resolver.openOutputStream(uri, "w");
    }
  }
}
