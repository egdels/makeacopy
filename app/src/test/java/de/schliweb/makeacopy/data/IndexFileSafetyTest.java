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

import static org.junit.Assert.*;

import de.schliweb.makeacopy.ui.export.session.CompletedScan;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The page registry and the document store must not lose their index through a crash during a
 * write, a read error or a damaged file.
 */
public class IndexFileSafetyTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private File registryIndex;
  private File sessionIndex;
  private CompletedScansRegistry registry;
  private DocumentSessionRepository sessions;

  @Before
  public void setUp() throws Exception {
    registryIndex = new File(tmp.newFolder("registry"), "completed_scans.json");
    sessionIndex = new File(tmp.newFolder("documents"), "document_sessions.json");
    registry = new CompletedScansRegistry(registryIndex);
    sessions = new DocumentSessionRepository(sessionIndex);
  }

  private static CompletedScan scan(String id) {
    return new CompletedScan(
        id, "/tmp/" + id + "/page.jpg", 0, null, null, null, 1L, 100, 200, null, 2, "baked");
  }

  private static File sibling(File index, String suffix) {
    return new File(index.getParentFile(), index.getName() + suffix);
  }

  /** Makes the index exist but fail to read: a directory in its place. */
  private static void makeUnreadable(File index) throws IOException {
    Files.deleteIfExists(index.toPath());
    assertTrue(index.mkdir());
  }

  private void threeScans() throws IOException {
    for (String id : new String[] {"a", "b", "c"}) registry.insert(scan(id));
  }

  // ===== registry =====

  @Test
  public void registry_writeLeavesNoTemporaryFile() throws Exception {
    threeScans();
    assertTrue(registryIndex.exists());
    assertFalse(sibling(registryIndex, ".tmp").exists());
    assertEquals(3, registry.listAllOrderedByDateDesc().size());
  }

  @Test
  public void registry_onlyTemporaryFileLeft_isUsed() throws Exception {
    threeScans();
    // What an older version left when the process died between deleting and renaming.
    Files.move(registryIndex.toPath(), sibling(registryIndex, ".tmp").toPath());

    assertEquals(3, registry.listAllOrderedByDateDesc().size());
    registry.insert(scan("d"));
    assertEquals(4, registry.listAllOrderedByDateDesc().size());
  }

  @Test
  public void registry_unreadableIndex_isNotOverwritten() throws Exception {
    makeUnreadable(registryIndex);

    assertTrue(registry.listAllOrderedByDateDesc().isEmpty());
    assertFalse(registry.isTrustworthy());
    assertThrows(IOException.class, () -> registry.insert(scan("d")));
    assertThrows(IOException.class, () -> registry.insertOrReplace(scan("d")));
    assertThrows(IOException.class, () -> registry.remove("a"));
    assertTrue("the unreadable index must still be there", registryIndex.isDirectory());
  }

  @Test
  public void registry_damagedIndex_isKeptAside() throws Exception {
    threeScans();
    byte[] good = Files.readAllBytes(registryIndex.toPath());
    byte[] half = Arrays.copyOf(good, good.length / 2);
    Files.write(registryIndex.toPath(), half);

    assertTrue(registry.listAllOrderedByDateDesc().isEmpty());
    File corrupt = sibling(registryIndex, ".corrupt");
    assertArrayEquals(half, Files.readAllBytes(corrupt.toPath()));
    assertFalse("pages of the damaged index are unknown", registry.isTrustworthy());

    // The app keeps working with a fresh index.
    registry.insert(scan("d"));
    assertEquals(1, registry.listAllOrderedByDateDesc().size());
    assertFalse(registry.isTrustworthy());
  }

  @Test
  public void registry_damagedIndex_lastWrittenCopyWins() throws Exception {
    threeScans();
    byte[] good = Files.readAllBytes(registryIndex.toPath());
    Files.write(sibling(registryIndex, ".tmp").toPath(), good);
    Files.write(registryIndex.toPath(), Arrays.copyOf(good, good.length / 2));

    assertEquals(3, registry.listAllOrderedByDateDesc().size());
    assertTrue(registry.isTrustworthy());
  }

  @Test
  public void registry_healthyIndex_isTrustworthy() throws Exception {
    assertTrue("no index yet", registry.isTrustworthy());
    threeScans();
    assertTrue(registry.isTrustworthy());
  }

  // ===== document store =====

  @Test
  public void sessions_onlyTemporaryFileLeft_isUsed() throws Exception {
    DocumentSession s = sessions.createSession(Arrays.asList("a", "b"));
    Files.move(sessionIndex.toPath(), sibling(sessionIndex, ".tmp").toPath());

    DocumentSession active = sessions.getActiveSession();
    assertNotNull(active);
    assertEquals(s.documentId(), active.documentId());
    assertEquals(Arrays.asList("a", "b"), active.pageIds());
  }

  @Test
  public void sessions_unreadableIndex_isNotOverwritten() throws Exception {
    makeUnreadable(sessionIndex);

    assertNull(sessions.getActiveSession());
    assertFalse(sessions.isTrustworthy());
    sessions.createSession(Arrays.asList("x"));
    sessions.endActiveSession(true);
    assertTrue("the unreadable index must still be there", sessionIndex.isDirectory());
  }

  @Test
  public void sessions_damagedIndex_isKeptAside() throws Exception {
    sessions.createSession(Arrays.asList("a", "b"));
    byte[] good = Files.readAllBytes(sessionIndex.toPath());
    Files.write(sessionIndex.toPath(), Arrays.copyOf(good, good.length / 2));

    assertNull(sessions.getActiveSession());
    assertTrue(sibling(sessionIndex, ".corrupt").exists());
    assertFalse(sessions.isTrustworthy());
  }

  // ===== follow-up: no repair by an index that cannot be relied on =====

  @Test
  public void resolvePages_registryUnreadable_sessionKeepsItsPages() throws Exception {
    threeScans();
    DocumentSession s = sessions.createSession(Arrays.asList("a", "b", "c"));
    makeUnreadable(registryIndex);

    assertTrue(sessions.resolvePages(s, registry).isEmpty());
    assertEquals(Arrays.asList("a", "b", "c"), sessions.getActiveSession().pageIds());
  }

  @Test
  public void resolvePages_pageReallyGone_sessionIsRepaired() throws Exception {
    threeScans();
    DocumentSession s = sessions.createSession(Arrays.asList("a", "gone", "c"));

    assertEquals(2, sessions.resolvePages(s, registry).size());
    assertEquals(Arrays.asList("a", "c"), sessions.getActiveSession().pageIds());
  }
}
