package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AnalysisRelayTest {
  @Test
  void pausesGrowAndAreBoundedWithoutSleepingOnTheScheduler() {
    var delay = new AnalysisRelay.Backoff();
    long now = Long.MAX_VALUE - 1;
    assertFalse(delay.paused(now));
    for (int min : new int[] {2, 4, 8, 16, 32, 60, 60}) {
      int seconds = delay.failed(now);
      assertTrue(seconds >= min && seconds <= Math.min(60, min + 2));
      now += TimeUnit.SECONDS.toNanos(seconds);
      assertTrue(delay.paused(now - 1));
      assertFalse(delay.paused(now));
    }
    delay.success();
    assertTrue(delay.failed(now) <= 4);
  }

  @Test
  void boundsBatches() {
    for (int batch : new int[] {0, 65})
      assertThrows(
          IllegalArgumentException.class, () -> new AnalysisRelay(null, null, null, "test", batch));
  }

  @Test
  void watchdogSurvivesFailedWakeup() {
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var runs = new AnalysisRuns(db, null, null);
    var msg = new com.example.server.dto.AnalysisTaskMsg();
    msg.setRunId("retained");
    doThrow(new IllegalStateException("db offline")).when(db).update(anyString(), eq("retained"));
    assertDoesNotThrow(() -> runs.ready(msg));
    verify(db).update(contains("delivery_seq=0"), eq("retained"));
  }
}
