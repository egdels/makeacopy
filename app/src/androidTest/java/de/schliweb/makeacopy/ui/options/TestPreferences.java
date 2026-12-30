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

import android.content.Context;
import android.content.SharedPreferences;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Real preference files under names of their own, removed after the test. The commits of one file
 * can be held up or made to fail.
 */
final class TestPreferences {

  private final Context context;
  private final String prefix = "test_" + UUID.randomUUID() + "_";
  private final Set<String> opened = ConcurrentHashMap.newKeySet();
  private volatile String gatedFile;
  private volatile BooleanSupplier gate = () -> true;

  TestPreferences(Context context) {
    this.context = context;
  }

  SharedPreferences open(String name) {
    opened.add(name);
    SharedPreferences real = context.getSharedPreferences(prefix + name, Context.MODE_PRIVATE);
    return proxy(
        SharedPreferences.class,
        (proxy, method, args) -> {
          Object result = invoke(real, method, args);
          return method.getName().equals("edit")
              ? editor(name, (SharedPreferences.Editor) result)
              : result;
        });
  }

  /**
   * Runs {@code gate} before each commit of {@code file}, on the committing thread. The commit
   * fails, without a write, if it returns {@code false}.
   */
  void onCommit(String file, BooleanSupplier gate) {
    this.gate = gate;
    gatedFile = file;
  }

  void delete() {
    for (String name : opened) context.deleteSharedPreferences(prefix + name);
  }

  private SharedPreferences.Editor editor(String name, SharedPreferences.Editor real) {
    return proxy(
        SharedPreferences.Editor.class,
        (proxy, method, args) -> {
          if (method.getName().equals("commit") && name.equals(gatedFile) && !gate.getAsBoolean()) {
            return false;
          }
          Object result = invoke(real, method, args);
          return result == real ? proxy : result;
        });
  }

  private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args)
      throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  private static <T> T proxy(Class<T> type, InvocationHandler handler) {
    return type.cast(
        Proxy.newProxyInstance(
            TestPreferences.class.getClassLoader(), new Class<?>[] {type}, handler));
  }
}
