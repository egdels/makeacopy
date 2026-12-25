/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package de.schliweb.makeacopy.framing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.PointF;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * FramingEngine and A11yStateMachine together, fed with corner points as the live detector delivers
 * them, without a hand-made FramingResult. Up to 4.11.2 the engine's quality never rose above 0.545
 * and READY (0.80) was out of reach; tests that fed the state machine a ready-made quality of 0.9
 * did not notice.
 *
 * <p>Geometry: a portrait analysis bitmap of 540 × 720 (long edge {@code
 * ImageOps.DETECTION_MAX_EDGE}), model height 0.70 × 720 = 504. Offsets are given as dxNorm = 2 ×
 * offset / image width, the unit the engine uses. Frames are 180 ms apart, the analyzer's throttle.
 */
public class FramingReadyIntegrationTest {

  private static final int W = 540;
  private static final int H = 720;
  private static final float MODEL_H = 0.70f * H;
  private static final long FRAME_MS = 180L;

  /** Tolerances at READY_QGEOM_MIN 0.55: each deviation up to 1 / 0.55 - 1 = 0.818 of its band. */
  private static final float DEV_MAX = 1f / A11yStateMachine.READY_QGEOM_MIN - 1f;

  private static final float DX_MAX = 0.12f * DEV_MAX; // 0.0982
  private static final float TILT_MAX = 0.10f * DEV_MAX; // 0.0818
  private static final float SCALE_MIN = 1f - 0.15f * DEV_MAX; // 0.8773
  private static final float SCALE_MAX = 1f + 0.20f * DEV_MAX; // 1.1636

  // In JVM tests android.graphics.PointF(x, y) is a stub that sets nothing; set the fields.
  private static PointF pt(float x, float y) {
    PointF p = new PointF();
    p.x = x;
    p.y = y;
    return p;
  }

  /**
   * An upright A4 page: height = scale × model height, centre moved by dxNorm, top edge (1 + k/2)
   * and bottom edge (1 - k/2) times the width, so the engine's vertical tilt is k.
   */
  static PointF[] page(float scale, float dxNorm, float keystone) {
    float h = scale * MODEL_H;
    float w = h / (float) Math.sqrt(2);
    float cx = W / 2f + dxNorm * W / 2f;
    float cy = H / 2f;
    float wt = w * (1 + keystone / 2f);
    float wb = w * (1 - keystone / 2f);
    return new PointF[] {
      pt(cx - wt / 2, cy - h / 2), pt(cx + wt / 2, cy - h / 2),
      pt(cx + wb / 2, cy + h / 2), pt(cx - wb / 2, cy + h / 2)
    };
  }

  static FramingResult evaluate(PointF[] quad) {
    return new FramingEngine().evaluate(new FramingEngine.Input(W, H, quad, null));
  }

  /** Feeds frames 1..n and records each event with the frame it came in. */
  static final class Run {
    final A11yStateMachine sm = new A11yStateMachine();
    final List<A11yStateMachine.Event> events = new ArrayList<>();
    final List<Integer> frames = new ArrayList<>();
    final List<A11yStateMachine.State> statesAtEvent = new ArrayList<>();
    int frame = 0;

    Run feed(PointF[] quad, int n) {
      for (int i = 0; i < n; i++) {
        frame++;
        final int f = frame;
        sm.onFrame(
            quad,
            W,
            H,
            evaluate(quad),
            0f,
            10_000L + f * FRAME_MS,
            (e, s) -> {
              events.add(e);
              frames.add(f);
              statesAtEvent.add(s);
            });
      }
      return this;
    }

    int count(A11yStateMachine.Event e) {
      int c = 0;
      for (A11yStateMachine.Event x : events) if (x == e) c++;
      return c;
    }

    int firstFrameOf(A11yStateMachine.Event e) {
      int i = events.indexOf(e);
      return i < 0 ? -1 : frames.get(i);
    }
  }

  // ---- FramingEngine quality ----

  @Test
  public void quality_isOneForTheIdealPage() {
    FramingResult r = evaluate(page(1f, 0f, 0f));
    assertEquals(1f, r.quality, 1e-4f);
    assertEquals(GuidanceHint.OK, r.hint);
  }

  @Test
  public void quality_isOneHalfAtTheEdgeOfTheOkBand() {
    assertEquals(0.5f, evaluate(page(1.20f, 0f, 0f)).quality, 1e-3f);
    assertEquals(0.5f, evaluate(page(0.85f, 0f, 0f)).quality, 1e-3f);
    assertEquals(0.5f, evaluate(page(1f, 0.12f, 0f)).quality, 1e-3f);
    assertEquals(0.5f, evaluate(page(1f, 0f, 0.10f)).quality, 1e-3f);
  }

  @Test
  public void quality_fallsMonotonicallyAwayFromTheIdealSize() {
    float prev = evaluate(page(1f, 0f, 0f)).quality;
    for (float s = 1.01f; s <= 1.30f; s += 0.01f) {
      float q = evaluate(page(s, 0f, 0f)).quality;
      assertTrue("larger at " + s, q <= prev + 1e-6f);
      prev = q;
    }
    prev = evaluate(page(1f, 0f, 0f)).quality;
    for (float s = 0.99f; s >= 0.70f; s -= 0.01f) {
      float q = evaluate(page(s, 0f, 0f)).quality;
      assertTrue("larger at " + s, q <= prev + 1e-6f);
      prev = q;
    }
  }

  @Test
  public void qualityAtTheReadyThreshold_alwaysComesWithHintOk() {
    for (float s = 0.70f; s <= 1.30f; s += 0.02f) {
      for (float dx = -0.2f; dx <= 0.2f; dx += 0.02f) {
        for (float k = 0f; k <= 0.2f; k += 0.02f) {
          FramingResult r = evaluate(page(s, dx, k));
          if (r.quality >= A11yStateMachine.READY_QGEOM_MIN) {
            assertEquals("s=" + s + " dx=" + dx + " k=" + k, GuidanceHint.OK, r.hint);
          }
        }
      }
    }
  }

  // ---- Engine and state machine together ----

  @Test
  public void idealPage_reachesReadyInFrame8() {
    Run run = new Run().feed(page(1f, 0f, 0f), 40);
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    assertEquals(1, run.count(A11yStateMachine.Event.READY_ENTER));
    assertEquals(A11yStateMachine.MIN_STABLE_FRAMES_READY, run.firstFrameOf(A11yStateMachine.Event.READY_ENTER));
  }

  @Test
  public void slightlyOffPage_reachesReady() {
    // scale 1.03, dxNorm 0.02, tilt 0.02: quality about 0.86
    Run run = new Run().feed(page(1.03f, 0.02f, 0.02f), 40);
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    assertEquals(1, run.count(A11yStateMachine.Event.READY_ENTER));
  }

  @Test
  public void justInsideTheTolerance_reachesReady() {
    float m = 0.003f;
    PointF[][] inside = {
      page(1f, DX_MAX - m, 0f),
      page(1f, -(DX_MAX - m), 0f),
      page(1f, 0f, TILT_MAX - m),
      page(SCALE_MIN + m, 0f, 0f),
      page(SCALE_MAX - m, 0f, 0f)
    };
    for (PointF[] q : inside) {
      Run run = new Run().feed(q, 40);
      assertEquals("q=" + evaluate(q).quality, 1, run.count(A11yStateMachine.Event.READY_ENTER));
    }
  }

  @Test
  public void justOutsideTheTolerance_staysAligning() {
    float m = 0.003f;
    PointF[][] outside = {
      page(1f, DX_MAX + m, 0f),
      page(1f, -(DX_MAX + m), 0f),
      page(1f, 0f, TILT_MAX + m),
      page(SCALE_MIN - m, 0f, 0f),
      page(SCALE_MAX + m, 0f, 0f)
    };
    for (PointF[] q : outside) {
      Run run = new Run().feed(q, 40);
      assertEquals("q=" + evaluate(q).quality, 0, run.count(A11yStateMachine.Event.READY_ENTER));
      assertEquals(A11yStateMachine.State.DOC_ALIGNING, run.sm.getState());
    }
  }

  @Test
  public void clearlyOutside_neverReady_andGetsCorrections() {
    // scale 1.30, dxNorm 0.20, tilt 0.15: the tilt hint wins
    Run run = new Run().feed(page(1.30f, 0.20f, 0.15f), 40);
    assertEquals(0, run.count(A11yStateMachine.Event.READY_ENTER));
    assertTrue(run.count(A11yStateMachine.Event.TILT_FORWARD) > 0);
  }

  @Test
  public void ready_isLeftAfterThreeBadFramesOnly() {
    Run run = new Run().feed(page(1f, 0f, 0f), 12);
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    PointF[] bad = page(1.30f, 0.20f, 0.15f);
    run.feed(bad, A11yStateMachine.K_READY_EXIT - 1);
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    run.feed(bad, 1);
    assertFalse(run.sm.getState() == A11yStateMachine.State.READY);
  }

  // ---- What is said in READY ----

  @Test
  public void noOkInReady_over60Frames() {
    Run run = new Run().feed(page(1f, 0f, 0f), 60);
    assertEquals(1, run.count(A11yStateMachine.Event.READY_ENTER));
    for (int i = 0; i < run.events.size(); i++) {
      if (run.events.get(i) == A11yStateMachine.Event.OK) {
        assertEquals(
            "OK in frame " + run.frames.get(i),
            A11yStateMachine.State.DOC_ALIGNING,
            run.statesAtEvent.get(i));
        assertTrue(run.frames.get(i) < A11yStateMachine.MIN_STABLE_FRAMES_READY);
      }
    }
  }

  @Test
  public void noOkInReady_whileTheQualityVariesInsideTheTolerance() {
    Run run = new Run().feed(page(1f, 0f, 0f), 10);
    for (int i = 0; i < 50; i++) {
      float dx = (i % 5) * 0.02f; // 0 … 0.08, all inside the tolerance
      run.feed(page(1f + (i % 3) * 0.04f, dx, (i % 4) * 0.02f), 1);
    }
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    assertEquals(1, run.count(A11yStateMachine.Event.READY_ENTER));
    for (int i = 0; i < run.events.size(); i++) {
      if (run.statesAtEvent.get(i) == A11yStateMachine.State.READY) {
        assertFalse(
            "OK in READY in frame " + run.frames.get(i),
            run.events.get(i) == A11yStateMachine.Event.OK);
      }
    }
  }

  @Test
  public void correctionsStillComeInReady() {
    // READY in frame 8; wait past the rate limit, then two frames clearly tilted: still READY
    // (K_READY_EXIT is 3), and the tilt hint is spoken.
    Run run = new Run().feed(page(1f, 0f, 0f), 20);
    run.feed(page(1f, 0f, 0.15f), A11yStateMachine.K_READY_EXIT - 1);
    int last = run.events.size() - 1;
    assertEquals(A11yStateMachine.Event.TILT_FORWARD, run.events.get(last));
    assertEquals(A11yStateMachine.State.READY, run.statesAtEvent.get(last));
  }

  @Test
  public void readyAgain_onlyAfterEightGoodFrames() {
    // Worst case: three frames past the edge of the OK band (leaves READY), eight just inside the
    // entry tolerance, repeated.
    PointF[] in = page(1f, DX_MAX - 0.003f, 0f);
    PointF[] out = page(1f, 0.13f, 0f);
    Run run = new Run();
    for (int c = 0; c < 10; c++) {
      run.feed(out, A11yStateMachine.K_READY_EXIT);
      run.feed(in, A11yStateMachine.MIN_STABLE_FRAMES_READY);
    }
    int prev = -1000;
    for (int i = 0; i < run.events.size(); i++) {
      if (run.events.get(i) != A11yStateMachine.Event.READY_ENTER) continue;
      int f = run.frames.get(i);
      assertTrue(
          "READY_ENTER in frames " + prev + " and " + f,
          f - prev >= A11yStateMachine.K_READY_EXIT + A11yStateMachine.MIN_STABLE_FRAMES_READY);
      prev = f;
    }
  }

  // ---- Leaving READY: only past the edge of the OK band (READY_QGEOM_EXIT) ----

  @Test
  public void betweenExitAndEntry_afterReady_staysReadyAndSilent() {
    // dxNorm 0.11: quality 0.522, between READY_QGEOM_EXIT and READY_QGEOM_MIN, hint still OK
    Run run = new Run().feed(page(1f, 0f, 0f), 10);
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    int before = run.events.size();
    run.feed(page(1f, 0.11f, 0f), 60);
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    assertEquals("events after READY: " + run.events.subList(before, run.events.size()),
        before, run.events.size());
  }

  @Test
  public void pastTheEdgeOfTheOkBand_leavesReadyAfterThreeFrames_withAMoveHintAndNoOk() {
    // dxNorm 0.13: quality 0.48, hint MOVE_RIGHT
    Run run = new Run().feed(page(1f, 0f, 0f), 15);
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    PointF[] out = page(1f, 0.13f, 0f);
    run.feed(out, A11yStateMachine.K_READY_EXIT - 1);
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    run.feed(out, 1);
    assertEquals(A11yStateMachine.State.DOC_ALIGNING, run.sm.getState());
    int exitFrame = run.frame;
    run.feed(out, 40);
    boolean moveAfterExit = false;
    for (int i = 0; i < run.events.size(); i++) {
      if (run.frames.get(i) <= A11yStateMachine.MIN_STABLE_FRAMES_READY) continue;
      assertFalse("OK in frame " + run.frames.get(i), run.events.get(i) == A11yStateMachine.Event.OK);
      if (run.frames.get(i) >= exitFrame && run.events.get(i) == A11yStateMachine.Event.MOVE_RIGHT) {
        moveAfterExit = true;
      }
    }
    assertTrue("no MOVE_RIGHT after leaving READY: " + run.events, moveAfterExit);
  }

  @Test
  public void betweenExitAndEntry_fromTheStart_neverReady() {
    Run run = new Run().feed(page(1f, 0.11f, 0f), 60);
    assertEquals(0, run.count(A11yStateMachine.Event.READY_ENTER));
    assertEquals(A11yStateMachine.State.DOC_ALIGNING, run.sm.getState());
  }

  // ---- No "aligned" right before "ready" ----

  @Test
  public void backToTheMiddle_noOkBeforeReady_evenWhenAJitterFramePostponesReady() {
    // Emulator run s567-en-1: back in the middle after a correction, the rate limit after
    // HOLD_STILL ran out before the eight stable frames for READY, and "Document aligned" (with its
    // own vibration) came 190 ms before "ready to capture". A single jitter frame postpones READY
    // the same way here.
    PointF[] mid = page(1f, 0f, 0f);
    PointF[] out = page(1f, 0.14f, 0f);
    Run run = new Run().feed(mid, 12).feed(out, 15);
    int back = run.frame;
    run.feed(mid, 3).feed(out, 1).feed(mid, 20);
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    for (int i = 0; i < run.events.size(); i++) {
      assertFalse(
          "OK in frame " + run.frames.get(i) + ": " + run.events,
          run.frames.get(i) > back && run.events.get(i) == A11yStateMachine.Event.OK);
    }
    assertEquals(2, run.count(A11yStateMachine.Event.READY_ENTER));
  }

  @Test
  public void alignedButBelowTheReadyThreshold_stillGetsOk() {
    // dxNorm 0.11 (quality 0.52): hint OK, READY never comes, so "Document aligned" is the only
    // positive feedback and still comes, not more often than OK_REPEAT_MS.
    Run run = new Run().feed(page(1f, 0.11f, 0f), 60);
    int oks = run.count(A11yStateMachine.Event.OK);
    assertTrue("OK events: " + run.events, oks >= 1);
    long spanMs = 60 * FRAME_MS;
    assertTrue("OK events: " + oks, oks <= spanMs / A11yStateMachine.OK_REPEAT_MS + 1);
  }

  // ---- Losing the document ----

  @Test
  public void pageGoneAfterReady_docLostOnceAfterSixFrames() {
    Run run = new Run().feed(page(1f, 0f, 0f), 20);
    int gone = run.frame;
    run.feed(null, 60);
    assertEquals(1, run.count(A11yStateMachine.Event.DOC_LOST));
    assertEquals(gone + A11yStateMachine.K_DOC_LOST, run.firstFrameOf(A11yStateMachine.Event.DOC_LOST));
    assertEquals(A11yStateMachine.State.NO_DOC, run.sm.getState());
  }

  @Test
  public void pageGoneWhileAligning_docLostOnce() {
    Run run = new Run().feed(page(1f, 0.3f, 0f), 20);
    assertEquals(0, run.count(A11yStateMachine.Event.READY_ENTER));
    run.feed(null, 30);
    assertEquals(1, run.count(A11yStateMachine.Event.DOC_LOST));
  }

  @Test
  public void shortDropout_noDocLost_andReadyStays() {
    Run run = new Run().feed(page(1f, 0f, 0f), 20);
    run.feed(null, A11yStateMachine.K_READY_EXIT - 1).feed(page(1f, 0f, 0f), 20);
    assertEquals(A11yStateMachine.State.READY, run.sm.getState());
    run.feed(null, A11yStateMachine.K_DOC_LOST - 1).feed(page(1f, 0f, 0f), 20);
    assertEquals(0, run.count(A11yStateMachine.Event.DOC_LOST));
  }

  @Test
  public void noDocumentFromTheStart_orAFlashOfOne_noDocLost() {
    assertEquals(0, new Run().feed(null, 60).count(A11yStateMachine.Event.DOC_LOST));
    // two frames: DOC_UNSTABLE only, never aligned
    Run flash = new Run().feed(page(1f, 0f, 0f), A11yStateMachine.K_DOC_ENTER).feed(null, 60);
    assertEquals(0, flash.count(A11yStateMachine.Event.DOC_LOST));
  }

  @Test
  public void docLost_againAfterTheDocumentCameBack() {
    Run run = new Run();
    for (int c = 0; c < 3; c++) {
      run.feed(page(1f, 0f, 0f), 15).feed(null, 15);
    }
    assertEquals(3, run.count(A11yStateMachine.Event.DOC_LOST));
    assertEquals(3, run.count(A11yStateMachine.Event.READY_ENTER));
  }
}
