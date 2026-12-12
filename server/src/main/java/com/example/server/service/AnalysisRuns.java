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
            "UPDATE analysis_runs SET attempts=attempts+1,next_send=NOW(3)+INTERVAL 5 MINUTE WHERE task_key=? AND run_id=?",
            key,
            id)
        == 0) return 0;
    return db.queryForObject(
        "SELECT attempts FROM analysis_runs WHERE run_id=?", Integer.class, id);
  }

  public void finish(String id) {
    db.update("DELETE FROM analysis_runs WHERE run_id=?", id);
  }

  public void dispatch(AnalysisTaskMsg msg) {
    try {
      mq.convertAndSend(topic, msg);
      db.update(
          "UPDATE analysis_runs SET next_send=NOW(3)+INTERVAL 5 MINUTE WHERE run_id=? AND attempts=0",
          msg.getRunId());
    } catch (RuntimeException e) {
      LoggerFactory.getLogger(getClass())
          .warn("analysis_delivery_pending run={}", msg.getRunId(), e);
    }
  }

  @Scheduled(fixedDelay = 15000)
  public void retry() {
    for (var row :
        db.queryForList(
            "SELECT run_id,CAST(message AS CHAR CHARACTER SET utf8mb4) AS payload FROM analysis_runs WHERE next_send <= NOW(3) ORDER BY next_send LIMIT 10")) {
      String id = row.get("run_id").toString();
      if (db.update(
              "UPDATE analysis_runs SET next_send=NOW(3)+INTERVAL 1 MINUTE WHERE run_id=? AND next_send<=NOW(3)",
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
}
