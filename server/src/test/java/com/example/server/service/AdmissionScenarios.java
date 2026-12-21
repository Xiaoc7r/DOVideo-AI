package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;

import com.example.server.common.ErrorCode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

final class AdmissionScenarios {
  static void exercise(JdbcTemplate db, TransactionTemplate tx) throws Exception {
    for (long id = 101; id <= 104; id++)
      db.update(
          "INSERT INTO media_files(id,user_id,filename,status,file_path) VALUES(?,?,'test.mp4','COMPLETED','fixture')",
          id,
          id == 102 ? 101 : id);
    var gate = new QueueAdmission(db, 4, 3, 2, 1, 2, 1);
    var runs = new AnalysisRuns(db, new ObjectMapper(), gate);
    assertThrows(IllegalStateException.class, () -> gate.analysis(101L));
    // 24 submissions, independent DB connections, two media IDs and the same owner.
    var start = new CountDownLatch(1);
    var results = new ArrayList<Future<Boolean>>();
    try (var pool = Executors.newFixedThreadPool(8)) {
      for (int i = 0; i < 24; i++) {
        int index = i;
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  try {
                    submit(tx, runs, 101L + index % 2, "burst-" + index);
                    return true;
                  } catch (BusinessException full) {
                    assertEquals(ErrorCode.USER_QUEUE_FULL, full.errorCode());
                    return false;
                  }
                }));
      }
      start.countDown();
      int accepted = 0;
      for (var result : results) if (result.get(20, TimeUnit.SECONDS)) accepted++;
      assertEquals(3, accepted);
    }
    submit(tx, runs, 103L, "burst-other");
    assertEquals(
        ErrorCode.QUEUE_FULL,
        assertThrows(BusinessException.class, () -> submit(tx, runs, 104L, "burst-full"))
            .errorCode());
    assertEquals(4, db.queryForObject("SELECT COUNT(*) FROM analysis_runs", Integer.class));
    assertNull(runs.latest("burst-full"));
    var snapshot = new ActiveTasks(db);
    var run = runs.currentId("burst-other");
    var queued = snapshot.forUser(103L).getFirst();
    assertEquals("QUEUED", queued.state());
    assertEquals("burst-other", queued.goal());
    assertEquals(run, queued.runId());
    assertEquals("GENERAL", queued.mode());
    assertEquals("ai", queued.type());
    assertTrue(snapshot.forUser(104L).isEmpty());
    assertEquals(1, tx.execute(status -> runs.begin("burst-other", run)).intValue());
    assertThrows(BusinessException.class, () -> submit(tx, runs, 104L, "burst-still-full"));
    assertEquals("PROCESSING", snapshot.forUser(103L).getFirst().state());
    runs.release(run, 1);
    assertEquals("RETRYING", snapshot.forUser(103L).getFirst().state());
    runs.finish(run);
    assertTrue(snapshot.forUser(103L).isEmpty());
    submit(tx, runs, 104L, "burst-recovered");

    // A saturated analysis queue has no effect on independent lanes.
    assertTrue(tx.execute(s -> gate.enqueueTranscription(101L)).booleanValue());
    assertFalse(tx.execute(s -> gate.enqueueTranscription(101L)).booleanValue());
    assertEquals(
        ErrorCode.USER_QUEUE_FULL,
        assertThrows(
                BusinessException.class, () -> tx.execute(s -> gate.enqueueTranscription(102L)))
            .errorCode());
    assertTrue(tx.execute(s -> gate.enqueueTranscription(103L)).booleanValue());
    assertEquals(
        ErrorCode.QUEUE_FULL,
        assertThrows(
                BusinessException.class, () -> tx.execute(s -> gate.enqueueTranscription(104L)))
            .errorCode());

    var mine = snapshot.forUser(101L);
    assertEquals(4, mine.size());
    assertEquals(
        1,
        mine.stream().filter(item -> item.type().equals("text") && item.runId() == null).count());
    assertTrue(mine.stream().allMatch(item -> item.id() == 101 || item.id() == 102));
    assertEquals(1, snapshot.forUser(104L).size());
    var imports =
        new LinkImports(
            gate,
            db,
            tx,
            null,
            null,
            null,
            command -> {
              throw new org.springframework.core.task.TaskRejectedException("full");
            });
    for (long user = 101; user <= 103; user++)
      db.update(
          "INSERT INTO users(id,username,nickname,password) VALUES(?,?,?,?)",
          user,
          "queue" + user,
          "fixture",
          "fixture");
    var url = "https://example.org/one";
    var first = imports.start(url, 101L);
    assertEquals(first, imports.start(url, 101L));
    assertEquals(
        ErrorCode.USER_QUEUE_FULL,
        assertThrows(BusinessException.class, () -> imports.start(url + "/two", 101L)).errorCode());
    imports.start(url, 102L);
    assertEquals(
        ErrorCode.QUEUE_FULL,
        assertThrows(BusinessException.class, () -> imports.start(url, 103L)).errorCode());
    db.update("UPDATE link_imports SET state='FAILED',fingerprint=NULL WHERE id=?", first.id());
    assertNotNull(imports.start(url, 103L));

    db.update("DELETE FROM link_imports WHERE user_id>=101");
    db.update("DELETE FROM analysis_runs WHERE media_id>=101");
    db.update("DELETE FROM analysis_latest WHERE media_id>=101");
    db.update("DELETE FROM transcription_jobs WHERE media_id>=101");
    db.update("DELETE FROM media_files WHERE id>=101");
    db.update("DELETE FROM users WHERE id>=101");
  }

  private static void submit(TransactionTemplate tx, AnalysisRuns runs, long media, String key) {
    var msg = new AnalysisTaskMsg(media, AnalysisTaskMsg.START_ANALYSIS, "fixture", key);
    tx.executeWithoutResult(status -> runs.create(key, msg, () -> {}, null));
  }
}
