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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import de.schliweb.makeacopy.utils.export.PdfQualityPreset;
import org.junit.Test;

/**
 * Confirming the options dialog must not switch off the automatic PDF quality (High for one page,
 * Standard for several) unless the user picks a preset.
 */
public class PdfPresetStoreDecisionTest {

  @Test
  public void nothingStored_selectionUntouched_staysAutomatic() {
    assertNull(
        ExportOptionsPanel.presetToStore(false, PdfQualityPreset.HIGH, PdfQualityPreset.HIGH));
    assertNull(
        ExportOptionsPanel.presetToStore(
            false, PdfQualityPreset.STANDARD, PdfQualityPreset.STANDARD));
  }

  @Test
  public void nothingStored_userPicksAnother_isStored() {
    assertEquals(
        "STANDARD",
        ExportOptionsPanel.presetToStore(false, PdfQualityPreset.HIGH, PdfQualityPreset.STANDARD));
  }

  @Test
  public void storedChoice_isKeptOnConfirm() {
    assertEquals(
        "HIGH",
        ExportOptionsPanel.presetToStore(true, PdfQualityPreset.HIGH, PdfQualityPreset.HIGH));
    assertEquals(
        "STANDARD",
        ExportOptionsPanel.presetToStore(true, PdfQualityPreset.HIGH, PdfQualityPreset.STANDARD));
  }
}
