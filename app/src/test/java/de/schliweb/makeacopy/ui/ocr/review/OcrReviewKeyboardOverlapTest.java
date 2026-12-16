package de.schliweb.makeacopy.ui.ocr.review;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Bottom padding the text editor gets while the keyboard is open. */
public class OcrReviewKeyboardOverlapTest {

  @Test
  public void keyboardHigherThanTheBottomBar_coversTheDifference() {
    assertEquals(630, OcrReviewFragment.keyboardOverlap(883, 253));
  }

  @Test
  public void noKeyboard_leavesTheEditorAlone() {
    assertEquals(0, OcrReviewFragment.keyboardOverlap(0, 253));
  }

  @Test
  public void keyboardLowerThanTheBottomBar_coversNothing() {
    assertEquals(0, OcrReviewFragment.keyboardOverlap(120, 253));
  }
}
