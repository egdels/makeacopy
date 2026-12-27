package de.schliweb.makeacopy.utils.export;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A page image that could not be written must not stay behind as if it were a page, and must not
 * destroy the image a re-edited page already has.
 */
public class ScanPersisterWriteTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void successfulWrite_keepsTheFile() throws Exception {
    File page = new File(tmp.getRoot(), "page.jpg");
    ScanPersister.writeOrKeepOld(
        page,
        out -> {
          out.write(new byte[] {1, 2, 3});
          return true;
        });
    assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(page.toPath()));
  }

  @Test
  public void encoderReportsFailure_removesTheFileAndThrows() {
    File page = new File(tmp.getRoot(), "page.jpg");
    assertThrows(
        IOException.class,
        () ->
            ScanPersister.writeOrKeepOld(
                page,
                out -> {
                  out.write(new byte[] {1});
                  return false;
                }));
    assertFalse(page.exists());
  }

  @Test
  public void writeFails_removesTheFileAndKeepsTheCause() {
    File page = new File(tmp.getRoot(), "page.jpg");
    IOException e =
        assertThrows(
            IOException.class,
            () ->
                ScanPersister.writeOrKeepOld(
                    page,
                    out -> {
                      out.write(new byte[] {1});
                      throw new IOException("No space left on device");
                    }));
    assertTrue(e.getMessage().contains("No space left"));
    assertFalse(page.exists());
  }

  @Test
  public void failedRewrite_keepsThePreviousImage() throws Exception {
    File page = new File(tmp.getRoot(), "page.jpg");
    Files.write(page.toPath(), new byte[] {9, 9, 9, 9});
    assertThrows(
        IOException.class,
        () ->
            ScanPersister.writeOrKeepOld(
                page,
                out -> {
                  out.write(new byte[] {1});
                  return false;
                }));
    assertArrayEquals(new byte[] {9, 9, 9, 9}, Files.readAllBytes(page.toPath()));
    assertFalse(new File(tmp.getRoot(), "page.jpg.tmp").exists());
  }

  @Test
  public void successfulRewrite_replacesThePreviousImage() throws Exception {
    File page = new File(tmp.getRoot(), "page.jpg");
    Files.write(page.toPath(), new byte[] {9, 9, 9, 9});
    ScanPersister.writeOrKeepOld(
        page,
        out -> {
          out.write(new byte[] {1, 2});
          return true;
        });
    assertArrayEquals(new byte[] {1, 2}, Files.readAllBytes(page.toPath()));
    assertFalse(new File(tmp.getRoot(), "page.jpg.tmp").exists());
  }
}
