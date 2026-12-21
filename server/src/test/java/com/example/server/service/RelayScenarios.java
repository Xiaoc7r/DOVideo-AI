package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.AnalysisTaskMsg;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.concurrent.*;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

final class RelayScenarios {
  static void exercise(JdbcTemplate db, TransactionTemplate tx, AnalysisRuns runs)
      throws Exception {
    var mq = mock(RocketMQTemplate.class);
    var one = new AnalysisRelay(db, new ObjectMapper(), mq, "relay", 3);
    var two = new AnalysisRelay(db, new ObjectMapper(), mq, "relay", 3);
    for (int i = 0; i < 12; i++) {
      var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "hash", "goal" + i);
      tx.executeWithoutResult(status -> runs.create(msg.getUserGoal(), msg, () -> {}, null));
      runs.ready(msg);
    }
    // Only the failed send is reserved. Other due rows stay available for another instance.
    doThrow(new IllegalStateException("broker offline"))
        .when(mq)
        .convertAndSend(eq("relay"), any(AnalysisTaskMsg.class));
    one.tick();
    one.tick();
    verify(mq, times(1)).convertAndSend(eq("relay"), any(AnalysisTaskMsg.class));
    assertEquals(
        11,
        db.queryForObject(
            "SELECT COUNT(*) FROM analysis_runs WHERE delivery_seq=0", Integer.class));
    reset(mq);
    db.update("UPDATE analysis_runs SET next_send=NOW(3)");
    var seen = ConcurrentHashMap.<String>newKeySet();
    var first = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    doAnswer(
            call -> {
              AnalysisTaskMsg msg = call.getArgument(1);
              assertTrue(seen.add(msg.getRunId()));
              if (seen.size() == 1) {
                first.countDown();
                assertTrue(resume.await(10, TimeUnit.SECONDS));
                // Worker already completed its attempt before the send returned. Don't replace its
                // retry.
                int attempt = tx.execute(status -> runs.begin(msg.getUserGoal(), msg.getRunId()));
                assertEquals(1, attempt);
                runs.release(msg.getRunId(), attempt);
              }
              return null;
            })
        .when(mq)
        .convertAndSend(eq("relay"), any(AnalysisTaskMsg.class));
    var restarted = new AnalysisRelay(db, new ObjectMapper(), mq, "relay", 3);
    try (var executor = Executors.newSingleThreadExecutor()) {
      var stalled = executor.submit(two::tick);
      try {
        assertTrue(first.await(5, TimeUnit.SECONDS));
        restarted.tick();
        assertEquals(4, seen.size());
      } finally {
        resume.countDown();
      }
      stalled.get(15, TimeUnit.SECONDS);
    }
    assertEquals(
        1,
        db.queryForObject(
            "SELECT COUNT(*) FROM analysis_runs WHERE attempts=1 AND next_send<=NOW(3)+INTERVAL 30 SECOND",
            Integer.class));
    for (int i = 0; i < 4; i++) restarted.tick();
    assertEquals(12, seen.size());
    assertEquals(
        0,
        db.queryForObject(
            "SELECT COUNT(*) FROM analysis_runs WHERE next_send<=NOW(3)", Integer.class));
    var key =
        db.queryForObject(
            "SELECT task_key FROM analysis_runs WHERE attempts=0 LIMIT 1", String.class);
    var id = runs.currentId(key);
    var deadline =
        db.queryForObject(
            "SELECT message->>'$.deadlineEpochMs' FROM analysis_runs WHERE run_id=?",
            Long.class,
            id);
    runs.deferForContent(key, id);
    assertEquals(
        1,
        db.queryForObject(
            """
        SELECT COUNT(*) FROM analysis_runs WHERE run_id=? AND attempts=0 AND lease_until IS NULL
        AND next_send BETWEEN NOW(3) AND NOW(3)+INTERVAL 16 SECOND AND message->>'$.deadlineEpochMs'=?
        """,
            Integer.class,
            id,
            deadline));
    tx.executeWithoutResult(txStatus -> assertEquals(1, runs.begin(key, id)));
    runs.deferForContent(key, id);
    assertEquals(
        1,
        db.queryForObject(
            "SELECT COUNT(*) FROM analysis_runs WHERE run_id=? AND next_send>NOW(3)+INTERVAL 60 SECOND AND attempts=1",
            Integer.class,
            id));
    db.update("DELETE FROM analysis_runs WHERE task_key LIKE 'goal%'");
    db.update("DELETE FROM analysis_latest WHERE task_key LIKE 'goal%'");
  }
}
