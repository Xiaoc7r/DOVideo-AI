package com.example.server.service;

import com.example.server.dto.AnalysisTaskMsg;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** One outstanding run per media and goal. Rows survive an ambiguous broker acknowledgement. */
@Service
public class AnalysisRuns {
  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final RocketMQTemplate mq;
  private final String topic;

  @Value("${analysis.total-timeout-ms:4500000}")
  private long totalTimeoutMs = 4500000;

  public AnalysisRuns(
      JdbcTemplate db,
      ObjectMapper json,
      RocketMQTemplate mq,
      @Value("${rocketmq.topic.video-analysis:video-analysis-topic}") String topic) {
    this.db = db;
    this.json = json;
    this.mq = mq;
    this.topic = topic;
  }

  @Transactional
  public void create(String key, AnalysisTaskMsg msg, Runnable stage, Long replayId) {
    if (db.queryForList(
            "SELECT id FROM media_files WHERE id=? FOR SHARE", Long.class, msg.getMediaId())
        .isEmpty()) throw new IllegalArgumentException("媒体已删除");
    msg.setTraceparent(com.example.server.config.TraceScope.current());
    msg.setDeadlineEpochMs(System.currentTimeMillis() + totalTimeoutMs);
    msg.setRunId(java.util.UUID.randomUUID().toString());
    try {
      db.update(
          "INSERT INTO analysis_runs(task_key,run_id,media_id,message,next_send) VALUES(?,?,?,?,NOW(3)+INTERVAL 30 SECOND)",
          key,
          msg.getRunId(),
          msg.getMediaId(),
          json.writeValueAsString(msg));
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalArgumentException("无法序列化任务", e);
    }
    db.update(
        """
      INSERT INTO analysis_latest(task_key,media_id,run_id,state,revision) VALUES(?,?,?,'ACTIVE',?)
      ON DUPLICATE KEY UPDATE run_id=VALUES(run_id),state='ACTIVE',revision=VALUES(revision),tokens=0,cost=0
      """,
        key,
        msg.getMediaId(),
        msg.getRunId(),
        msg.isRevision());
    if (replayId != null
        && db.update(
                "UPDATE failed_analysis_tasks SET status='REQUEUED' WHERE id=? AND status='FAILED'",
                replayId)
            != 1) throw new IllegalArgumentException("该任务已重放");
    stage.run();
  }

  public boolean active(String key) {
    return !db.queryForList("SELECT 1 FROM analysis_runs WHERE task_key=?", Integer.class, key)
        .isEmpty();
  }

  @Transactional
  public int begin(String key, String id) {
    if (db.update(
            "UPDATE analysis_runs SET attempts=attempts+1,lease_until=NOW(3)+INTERVAL 90 SECOND,next_send=NOW(3)+INTERVAL 90 SECOND WHERE task_key=? AND run_id=? AND (lease_until IS NULL OR lease_until<=NOW(3))",
            key,
            id)
        == 0) return 0;
    return db.queryForObject(
        "SELECT attempts FROM analysis_runs WHERE run_id=?", Integer.class, id);
  }

  @Transactional
  public void finish(String id) {
    var c = RunContext.current();
    int attempt = c == null ? 0 : c.attempt();
    if (db.update(
            "DELETE FROM analysis_runs WHERE run_id=? AND (?=0 OR (attempts=? AND lease_until>NOW(3)))",
            id,
            attempt,
            attempt)
        == 1) db.update("UPDATE analysis_latest SET state='COMPLETED' WHERE run_id=?", id);
  }

  public record Latest(String id, String state, boolean revision) {}

  public Latest latest(String key) {
    return db.query(
        "SELECT run_id,state,revision FROM analysis_latest WHERE task_key=?",
        rs -> rs.next() ? new Latest(rs.getString(1), rs.getString(2), rs.getBoolean(3)) : null,
        key);
  }

  private final java.util.concurrent.ScheduledExecutorService beats =
      java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("analysis-heartbeat").factory());

  @jakarta.annotation.PreDestroy
  public void stop() {
    beats.shutdownNow();
  }

  public Runnable heartbeat(String id, int attempt) {
    var future =
        beats.scheduleWithFixedDelay(
            () -> {
              try {
                renew(id, attempt);
              } catch (RuntimeException e) {
                LoggerFactory.getLogger(getClass()).warn("analysis_heartbeat_failed run={}", id, e);
              }
            },
            20,
            20,
            java.util.concurrent.TimeUnit.SECONDS);
    return () -> future.cancel(false);
  }

  boolean renew(String id, int attempt) {
    return db.update(
            """
      UPDATE analysis_runs SET lease_until=NOW(3)+INTERVAL 90 SECOND,next_send=NOW(3)+INTERVAL 90 SECOND
      WHERE run_id=? AND attempts=? AND lease_until>NOW(3)
      AND CAST(message->>'$.deadlineEpochMs' AS UNSIGNED)>?
      """,
            id,
            attempt,
            System.currentTimeMillis())
        == 1;
  }

  public void release(String id, int attempt) {
    db.update(
        "UPDATE analysis_runs SET lease_until=NULL,next_send=NOW(3)+INTERVAL 30 SECOND WHERE run_id=? AND attempts=?",
        id,
        attempt);
  }

  public AgentTelemetry.BudgetUsage usage(RunContext run) {
    return db.queryForObject(
        "SELECT tokens,cost FROM analysis_latest WHERE run_id=?",
        (rs, i) -> new AgentTelemetry.BudgetUsage(rs.getLong(1), rs.getDouble(2)),
        run.id());
  }

  public void charge(RunContext run, long tokens, double cost) {
    if (db.update(
            """
      UPDATE analysis_latest l JOIN analysis_runs r ON l.run_id=r.run_id
      SET l.tokens=l.tokens+?,l.cost=l.cost+? WHERE r.run_id=? AND r.attempts=? AND r.lease_until>NOW(3)
      """,
            tokens,
            cost,
            run.id(),
            run.attempt())
        != 1) throw new IllegalStateException("分析运行已失效");
  }

  public void dispatch(AnalysisTaskMsg msg) {
    if (msg.getDeadlineEpochMs() > 0
        && msg.getDeadlineEpochMs() <= System.currentTimeMillis()
        && !db.queryForList(
                "SELECT 1 FROM analysis_runs WHERE run_id=? AND attempts=0",
                Integer.class,
                msg.getRunId())
            .isEmpty()) return;
    try {
      mq.convertAndSend(topic, msg);
      db.update(
          "UPDATE analysis_runs SET next_send=NOW(3)+INTERVAL 5 MINUTE WHERE run_id=? AND attempts=0",
          msg.getRunId());
    } catch (RuntimeException e) {
      OperationCounter.DISPATCH_ERRORS.increment();
      LoggerFactory.getLogger(getClass())
          .warn("analysis_delivery_pending run={}", msg.getRunId(), e);
    }
  }

  @Scheduled(fixedDelay = 15000)
  public void retry() {
    for (var row :
        db.queryForList(
            "SELECT run_id,CAST(message AS CHAR CHARACTER SET utf8mb4) AS payload FROM analysis_runs WHERE next_send <= NOW(3) AND (lease_until IS NULL OR lease_until<=NOW(3)) ORDER BY next_send LIMIT 10")) {
      String id = row.get("run_id").toString();
      if (db.update(
              "UPDATE analysis_runs SET next_send=NOW(3)+INTERVAL 1 MINUTE WHERE run_id=? AND next_send<=NOW(3) AND (lease_until IS NULL OR lease_until<=NOW(3))",
              id)
          != 1) continue;
      try {
        dispatch(json.readValue(row.get("payload").toString(), AnalysisTaskMsg.class));
      } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
        LoggerFactory.getLogger(getClass()).error("analysis_message_invalid run={}", id, e);
      }
    }
  }

  public String currentId(String key) {
    return db.query(
        "SELECT run_id FROM analysis_runs WHERE task_key=?",
        rs -> rs.next() ? rs.getString(1) : null,
        key);
  }

  boolean fail(AnalysisTaskMsg msg, long attempt, boolean expiry, Runnable write) {
    if (db.queryForList(
            "SELECT id FROM media_files WHERE id=? FOR SHARE", Long.class, msg.getMediaId())
        .isEmpty()) return false;
    var id = msg.getRunId();
    if (id != null) {
      String gate =
          expiry
              ? " AND (lease_until IS NULL OR lease_until<=NOW(3)) AND CAST(message->>'$.deadlineEpochMs' AS UNSIGNED)<=?"
              : " AND lease_until>NOW(3)";
      if (db.queryForList(
              "SELECT 1 FROM analysis_runs WHERE run_id=? AND media_id=? AND attempts=?"
                  + gate
                  + " FOR UPDATE",
              Integer.class,
              expiry
                  ? new Object[] {id, msg.getMediaId(), attempt, System.currentTimeMillis()}
                  : new Object[] {id, msg.getMediaId(), attempt})
          .isEmpty()) return false;
    }
    write.run();
    if (id != null) {
      db.update("DELETE FROM analysis_runs WHERE run_id=?", id);
      db.update("UPDATE analysis_latest SET state='FAILED' WHERE run_id=?", id);
    }
    return true;
  }

  public record Expired(AnalysisTaskMsg message, int attempts) {}

  public java.util.List<Expired> expired() {
    return db.query(
        """
       SELECT CAST(message AS CHAR CHARACTER SET utf8mb4),attempts FROM analysis_runs
       WHERE (lease_until IS NULL OR lease_until<=NOW(3))
       AND CAST(message->>'$.deadlineEpochMs' AS UNSIGNED) BETWEEN 1 AND ?
       ORDER BY next_send LIMIT 20
       """,
        (rs, i) -> {
          try {
            return new Expired(
                json.readValue(rs.getString(1), AnalysisTaskMsg.class), rs.getInt(2));
          } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new java.sql.SQLException("Malformed queued run", e);
          }
        },
        System.currentTimeMillis());
  }

  public java.util.List<AnalysisTaskMsg> expiredUnclaimed() {
    return expired().stream().filter(e -> e.attempts() == 0).map(Expired::message).toList();
  }
}
