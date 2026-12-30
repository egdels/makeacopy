/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.settings;

import androidx.annotation.NonNull;
import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The rules for profile names: not blank, and no two alike when case is ignored. */
public final class ProfileNames {

  private static final Pattern NUMBERED = Pattern.compile("(.+) \\(\\d+\\)");

  private ProfileNames() {}

  /** Whether one of {@code names} is the same as {@code name}, ignoring case and outer spaces. */
  public static boolean isTaken(@NonNull String name, @NonNull Collection<String> names) {
    String trimmed = name.trim();
    return names.stream().anyMatch(trimmed::equalsIgnoreCase);
  }

  /**
   * {@code name} if it is not taken, else the first free one of "name (2)", "name (3)" and so on. A
   * number that {@code name} already has is replaced.
   */
  @NonNull
  public static String free(@NonNull String name, @NonNull Collection<String> names) {
    if (!isTaken(name, names)) return name;
    Matcher numbered = NUMBERED.matcher(name);
    String base = numbered.matches() ? numbered.group(1) : name;
    int number = 2;
    while (isTaken(base + " (" + number + ")", names)) number++;
    return base + " (" + number + ")";
  }

  /**
   * {@code name} as it is stored.
   *
   * @throws IllegalArgumentException if it is blank or taken
   */
  @NonNull
  static String require(@NonNull String name, @NonNull Collection<String> names) {
    String trimmed = name.trim();
    if (trimmed.isEmpty()) throw new IllegalArgumentException("A profile needs a name");
    if (isTaken(trimmed, names)) throw new IllegalArgumentException("This name is taken");
    return trimmed;
  }
}
