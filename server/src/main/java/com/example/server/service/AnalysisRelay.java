package com.example.server.service;

import com.example.server.dto.AnalysisTaskMsg;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Durable outbox relay. No request thread, DB transaction or consumer lease waits for a broker ACK.
 */
@Service
public class AnalysisRelay {
  private static final org.slf4j.Logger log = LoggerFactory.getLogger(AnalysisRelay.class);
  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final RocketMQTemplate mq;
  private final String topic;
  private final int batch;
  private final Backoff backoff = new Backoff();

  public AnalysisRelay(
      JdbcTemplate db,
      ObjectMapper json,
      RocketMQTemplate mq,
      @Value("${rocketmq.topic.video-analysis:video-analysis-topic}") String topic,
      @Value("${analysis.relay-batch:8}") int batch) {
    if (batch < 1 || batch > 64) throw new IllegalArgumentException("relay batch must be 1..64");
    this.db = db;
    this.json = json;
    this.mq = mq;
    this.topic = topic;
    this.batch = batch;
  }

  private record Delivery(String id, long sequence, int attempts, String payload) {}

  // Fixed delay prevents overlapping drains on this instance. Competing instances claim by CAS.
  @Scheduled(fixedDelay = 500)
  public void tick() {
    if (backoff.paused(System.nanoTime())) return;
    var due =
        db.query(
            """
      SELECT run_id,delivery_seq,attempts,CAST(message AS CHAR CHARACTER SET utf8mb4)
      FROM analysis_runs WHERE next_send<=NOW(3) AND (lease_until IS NULL OR lease_until<=NOW(3))
      ORDER BY next_send,run_id LIMIT ?
      """,
            (rs, i) -> new Delivery(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getString(4)),
            batch);
    for (var row : due) {
      if (!claim(row)) continue;
      AnalysisTaskMsg msg;
      try {
        msg = json.readValue(row.payload(), AnalysisTaskMsg.class);
        if (msg == null || !row.id().equals(msg.getRunId())) throw new IllegalArgumentException();
      } catch (JsonProcessingException | IllegalArgumentException invalid) {
        OperationCounter.DISPATCH_INVALID.increment();
        log.error("analysis_message_invalid run={}", row.id());
        continue;
      }
      if (msg.getDeadlineEpochMs() > 0 && msg.getDeadlineEpochMs() <= System.currentTimeMillis())
        continue;
      try {
        mq.convertAndSend(topic, msg);
      } catch (RuntimeException unavailable) {
        OperationCounter.DISPATCH_ERRORS.increment();
        int seconds = backoff.failed(System.nanoTime());
        log.warn(
            "analysis_delivery_pending run={} retrySeconds={}", row.id(), seconds, unavailable);
        defer(row, seconds);
        break; // Stop the entire batch on failure. No reservations for unvisited rows.
      }
      OperationCounter.DISPATCH_SENT.increment();
      backoff.success();
      defer(row, 300);
    }
  }

  private boolean claim(Delivery row) {
    return db.update(
            """
      UPDATE analysis_runs SET next_send=NOW(3)+INTERVAL 45 SECOND,delivery_seq=delivery_seq+1
      WHERE run_id=? AND delivery_seq=? AND attempts=? AND next_send<=NOW(3)
      AND (lease_until IS NULL OR lease_until<=NOW(3))
      """,
            row.id(),
            row.sequence(),
            row.attempts())
        == 1;
  }

  private void defer(Delivery row, int seconds) {
    // An ACK can race a newer delivery, a consumer starting or releasing, and media deletion.
    db.update(
        """
      UPDATE analysis_runs SET next_send=TIMESTAMPADD(SECOND,?,NOW(3))
      WHERE run_id=? AND delivery_seq=? AND attempts=? AND (lease_until IS NULL OR lease_until<=NOW(3))
      """,
        seconds,
        row.id(),
        row.sequence() + 1,
        row.attempts());
  }

  static final class Backoff {
    private int failures;
    private long resume;

    boolean paused(long now) {
      return failures > 0 && now - resume < 0;
    }

    int failed(long now) {
      failures = Math.min(failures + 1, 6);
      int seconds = Math.min(60, (2 << (failures - 1)) + ThreadLocalRandom.current().nextInt(3));
      resume = now + TimeUnit.SECONDS.toNanos(seconds);
      return seconds;
    }

    void success() {
      failures = 0;
    }
  }
}
