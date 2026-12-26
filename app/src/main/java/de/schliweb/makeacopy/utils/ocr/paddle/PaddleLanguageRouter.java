/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.utils.ocr.paddle;

import androidx.annotation.Nullable;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Utility class for handling language-to-model mappings and resolving recognition models for the
 * Paddle OCR framework. This class is non-instantiable and provides static methods and data
 * structures for determining the appropriate recognition model and asset base name based on
 * language specifications.
 */
final class PaddleLanguageRouter {

  /**
   * A mapping of model keys to their corresponding asset base names. Each entry associates a model
   * key with the base name of the corresponding asset without file extensions or suffixes (e.g.,
   * {@code .ort}, {@code _dict.txt}).
   *
   * <p>This map is used internally for resolving assets based on model keys during language
   * processing operations.
   *
   * <p>Immutable and statically initialized for consistent access across the application.
   */
  static final Map<String, String> ASSET_BASENAME;

  /**
   * Immutable list of keys representing supported language model identifiers. Each key in this list
   * corresponds to a specific language or script supported by the Paddle OCR framework.
   *
   * <p>The keys include: - "latin": Latin-based scripts, English among them - "eslav": East Slavic
   * languages - "cyrillic": General Cyrillic-based scripts - "arabic": Arabic script -
   * "devanagari": Devanagari script - "th": Thai language - "el": Greek language - "zh": Chinese
   * language
   *
   * <p>There is no English model: PaddleOCR's {@code en} recogniser reads English no better than
   * the Latin one and loses the accents of the other Latin-script languages.
   *
   * <p>This list is unmodifiable to ensure thread-safety and to prevent accidental modifications.
   */
  static final List<String> MODEL_KEYS =
      Collections.unmodifiableList(
          Arrays.asList("latin", "eslav", "cyrillic", "arabic", "devanagari", "th", "el", "zh"));

  /**
   * A mapping between language specification codes (e.g., "eng", "deu+eng") and associated model
   * keys used to retrieve language-specific models.
   *
   * <p>This map is used internally to resolve the appropriate model for a given language spec. If a
   * mapping does not exist for a given language spec, fallback handling is applied elsewhere in the
   * application.
   */
  private static final Map<String, String> LANG_TO_MODEL;

  static {
    Map<String, String> base = new HashMap<>();
    base.put("latin", "latin_PP-OCRv5_mobile_rec");
    base.put("eslav", "eslav_PP-OCRv5_mobile_rec");
    base.put("cyrillic", "cyrillic_PP-OCRv5_mobile_rec");
    base.put("arabic", "arabic_PP-OCRv5_mobile_rec");
    base.put("devanagari", "devanagari_PP-OCRv5_mobile_rec");
    base.put("th", "th_PP-OCRv5_mobile_rec");
    base.put("el", "el_PP-OCRv5_mobile_rec");
    base.put("zh", "PP-OCRv5_mobile_rec");
    base.put(PaddleLanguageRouter.V6_MODEL_KEY, "PP-OCRv6_small_rec");
    ASSET_BASENAME = Collections.unmodifiableMap(base);

    Map<String, String> m = new HashMap<>();

    for (String modelKey : MODEL_KEYS) {
      m.put(modelKey, modelKey);
    }

    // English reads with the Latin model; "en" was a model key of its own up to 4.10.0 and may
    // still be a saved selection.
    m.put("eng", "latin");
    m.put("en", "latin");

    // latin
    for (String c :
        new String[] {
          "deu", "ger", "fra", "fre", "spa", "ita", "por", "nld", "dut", "dan", "swe", "nor", "fin",
          "ces", "cze", "pol", "hun", "ron", "rum", "tur", "hrv", "slv", "slo", "slk", "cat", "eus",
          "baq", "glg", "lit", "lav", "est", "isl", "ice", "gle", "cym", "wel", "mlt", "afr", "ind",
          "msa", "swa", "tgl", "vie", "lat", "de", "fr", "es", "it", "pt", "nl"
        }) {
      m.put(c, "latin");
    }

    // eslav (Default für rus)
    m.put("rus", "eslav");
    m.put("ru", "eslav");
    m.put("ukr", "eslav");
    m.put("uk", "eslav");
    m.put("bel", "eslav");

    // cyrillic (allgemein)
    m.put("bul", "cyrillic");
    m.put("mkd", "cyrillic");
    m.put("mac", "cyrillic");
    m.put("srp", "cyrillic"); // serbisch (kyrillisch); latein-Variante via "srp_latn"→latin
    m.put("srp_latn", "latin");
    m.put("kaz", "cyrillic");
    m.put("kir", "cyrillic");
    m.put("mon", "cyrillic");

    // arabic
    m.put("ara", "arabic");
    m.put("ar", "arabic");
    m.put("fas", "arabic");
    m.put("per", "arabic");
    m.put("fa", "arabic");
    m.put("urd", "arabic");
    m.put("ur", "arabic");
    m.put("pus", "arabic");

    // devanagari
    m.put("hin", "devanagari");
    m.put("hi", "devanagari");
    m.put("mar", "devanagari");
    m.put("nep", "devanagari");
    m.put("san", "devanagari");

    // th
    m.put("tha", "th");
    m.put("th", "th");

    // el
    m.put("ell", "el");
    m.put("gre", "el");
    m.put("el", "el");

    // zh (generic / multilingual / chinesisch)
    m.put("chi_sim", "zh");
    m.put("chi_tra", "zh");
    m.put("zh", "zh");
    m.put("zh_cn", "zh");
    m.put("zh_tw", "zh");
    m.put("jpn", "zh");
    m.put("ja", "zh");
    // No "kor"/"ko": the dictionaries of the bundled models hold next to no Hangul.

    LANG_TO_MODEL = Collections.unmodifiableMap(m);
  }

  private static final Pattern TOKEN_SPLITTER = Pattern.compile("[+,;]");

  private PaddleLanguageRouter() {
    // no instances
  }

  /**
   * Model key of PP-OCRv6 small's recogniser (Latin script, Chinese and Japanese in one model). It
   * is no language group: nothing routes to it and the language selection does not offer it. It
   * checks unsure lines on the pages of the groups {@link #readsWithV6} names, see {@link
   * PaddleOcrEngine}.
   */
  static final String V6_MODEL_KEY = "v6";

  /**
   * Whether PP-OCRv6 checks the unsure lines of pages of the group {@code modelKey}: the
   * Latin-script and the Chinese/Japanese group, the scripts v6 knows.
   */
  static boolean readsWithV6(@Nullable String modelKey) {
    return "latin".equals(modelKey) || BASE_MODEL_KEY.equals(modelKey);
  }

  /** Model key of PP-OCRv5's base recogniser (Chinese, English, Japanese and Latin script). */
  static final String BASE_MODEL_KEY = "zh";

  /**
   * Whether lines recognised with {@code modelKey} may be re-read with the base model when the
   * confidence is low. Only the Latin-script model qualifies: the base model does not cover
   * Cyrillic, Greek, Arabic, Devanagari or Thai, and for CJK it is the routed model already.
   */
  static boolean hasBaseModelFallback(@Nullable String modelKey) {
    return "latin".equals(modelKey);
  }

  /**
   * The model that reads the languages of {@code modelKey} among the bundled ones: the key itself,
   * or {@code null} if the edition does not ship it (the Light edition ships Latin alone).
   */
  @Nullable
  static String bundledModel(@Nullable String modelKey, Predicate<String> bundled) {
    if (modelKey == null) return null;
    return bundled.test(modelKey) ? modelKey : null;
  }

  /**
   * Resolves the recognition model key corresponding to the provided language specification. The
   * method processes the language specification string, splits it into tokens using delimiters, and
   * maps the tokens to model keys, if applicable. The resolved model key is determined based on a
   * predefined priority order.
   *
   * @param langSpec the language specification string, or {@code null}. The string may include
   *     multiple languages separated by ',', '+' or ';'.
   * @return the resolved model key as a {@code String}, or {@code null} if no matching model key is
   *     found.
   */
  @Nullable
  static String resolveRecModel(@Nullable String langSpec) {
    if (langSpec == null) return null;
    String s = langSpec.trim();
    if (s.isEmpty()) return null;
    s = s.toLowerCase(Locale.ROOT);

    // In Tesseract sind '+' Trennzeichen; wir akzeptieren zusätzlich ',' und ';'.
    String[] tokens = TOKEN_SPLITTER.split(s, -1);
    Set<String> hits = new LinkedHashSet<>();
    for (String tok : tokens) {
      String t = tok.trim();
      if (t.isEmpty()) continue;
      String key = LANG_TO_MODEL.get(t);
      if (key != null) {
        hits.add(key);
      }
    }
    if (hits.isEmpty()) return null;
    // Vorrangordnung wie in MODEL_KEYS dokumentiert.
    for (String mk : MODEL_KEYS) {
      if (hits.contains(mk)) return mk;
    }
    // Defensive — sollte nicht erreichbar sein, da hits ⊆ MODEL_KEYS.
    return hits.iterator().next();
  }

  /**
   * Retrieves the base name of an asset associated with the provided model key. The model key is
   * used to look up a predefined mapping of asset base names.
   *
   * @param modelKey the key representing the model, or {@code null} if no key is provided.
   * @return the base name of the asset as a {@code String}, or {@code null} if the model key is
   *     {@code null} or does not exist in the mapping.
   */
  @Nullable
  static String assetBaseName(@Nullable String modelKey) {
    if (modelKey == null) return null;
    return ASSET_BASENAME.get(modelKey);
  }
}
