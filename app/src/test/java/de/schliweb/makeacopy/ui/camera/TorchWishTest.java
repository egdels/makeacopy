package de.schliweb.makeacopy.ui.camera;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The flashlight wish across pages, returns to the app and documents. */
public class TorchWishTest {

  private static final long MIN = 60_000L;

  @Test
  public void lampStaysOnForTheNextPagesOfTheDocument() {
    TorchWish wish = new TorchWish();
    assertFalse(wish.onCameraReady(false, 0));
    wish.set(true, 1_000);
    assertTrue("page 2", wish.onCameraReady(true, 30_000));
    assertTrue("page 3", wish.onCameraReady(true, 60_000));
  }

  @Test
  public void retakingTheFirstPageKeepsTheLamp() {
    TorchWish wish = new TorchWish();
    wish.onCameraReady(false, 0);
    wish.set(true, 1_000);
    assertTrue(wish.onCameraReady(false, 20_000));
  }

  @Test
  public void switchingOffEndsTheWish() {
    TorchWish wish = new TorchWish();
    wish.set(true, 0);
    wish.set(false, 1_000);
    assertFalse(wish.onCameraReady(true, 2_000));
    assertFalse(wish.onCameraReopened(3_000));
  }

  @Test
  public void aNewDocumentStartsWithoutLamp() {
    TorchWish wish = new TorchWish();
    wish.set(true, 0);
    assertTrue(wish.onCameraReady(true, 10_000));
    assertFalse("document finished, next one", wish.onCameraReady(false, 20_000));
    assertFalse("and its second page", wish.onCameraReady(true, 30_000));
  }

  @Test
  public void returningToTheAppRestoresTheLamp() {
    TorchWish wish = new TorchWish();
    wish.set(true, 0);
    assertTrue(wish.onCameraReopened(5_000));
  }

  @Test
  public void wishExpiresAfterALongBreak() {
    TorchWish wish = new TorchWish();
    wish.set(true, 0);
    assertTrue(wish.onCameraReopened(TorchWish.MAX_AGE_MS));
    assertFalse(wish.onCameraReopened(2 * TorchWish.MAX_AGE_MS + 1));
    assertFalse(wish.isWanted());
  }

  @Test
  public void promptComesAtMostOncePerMinuteAcrossPages() {
    TorchWish wish = new TorchWish();
    assertTrue(wish.mayPrompt(0));
    wish.promptShown(0);
    assertFalse("next page, ten seconds later", wish.mayPrompt(10_000));
    assertTrue(wish.mayPrompt(TorchWish.MIN_TIME_BETWEEN_PROMPTS_MS));
  }

  @Test
  public void declinedPromptStaysAwayForTheDocument() {
    TorchWish wish = new TorchWish();
    wish.onCameraReady(false, 0);
    wish.promptShown(0);
    wish.promptDeclined();
    wish.onCameraReady(true, 2 * MIN);
    assertFalse(wish.mayPrompt(3 * MIN));
    wish.onCameraReady(false, 4 * MIN);
    assertTrue("new document may ask again", wish.mayPrompt(5 * MIN));
  }
}
