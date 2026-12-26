package de.schliweb.makeacopy.ui.crop;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Corners that lie on the image edge must stay on it when they are shown. An earlier 1 % inset cut
 * a strip off every page that was confirmed unchanged.
 */
public class CropCornerClampTest {

  @Test
  public void cornerOnTheEdge_staysOnTheEdge() {
    assertEquals(0.0, TrapezoidSelectionView.clampToView(0.0, 1080), 0.0);
    assertEquals(1080.0, TrapezoidSelectionView.clampToView(1080.0, 1080), 0.0);
  }

  @Test
  public void roundingOutsideTheView_isPulledBackToTheEdge() {
    assertEquals(0.0, TrapezoidSelectionView.clampToView(-0.0004, 1080), 0.0);
    assertEquals(1080.0, TrapezoidSelectionView.clampToView(1080.0004, 1080), 0.0);
  }

  @Test
  public void cornerInside_isUnchanged() {
    assertEquals(321.5, TrapezoidSelectionView.clampToView(321.5, 1080), 0.0);
  }
}
