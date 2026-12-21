package com.example.server.controller;

import com.example.server.service.OperationCounter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name = "ops.metrics.enabled", havingValue = "true")
public class MetricsController {
  private final byte[] expected;
  private final JdbcTemplate db;

  public MetricsController(JdbcTemplate db, @Value("${ops.metrics.token:}") String token) {
    if (token.isBlank() || token.length() < 24)
      throw new IllegalArgumentException(
          "Metrics require a dedicated token with at least 24 characters");
    expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    this.db = db;
  }

  @GetMapping(value = "/ops/metrics", produces = "text/plain;version=0.0.4;charset=UTF-8")
  public ResponseEntity<String> metrics(
      @RequestHeader(name = "Authorization", defaultValue = "") String authorization) {
    if (!MessageDigest.isEqual(expected, authorization.getBytes(StandardCharsets.UTF_8)))
      return ResponseEntity.status(401).build();
    var output = new StringBuilder();
    for (var counter : OperationCounter.values()) counter.appendTo(output);
    db.query(
        """
      SELECT COUNT(*), COALESCE(GREATEST(0,TIMESTAMPDIFF(SECOND,MIN(created_at),NOW())),0),
      (SELECT COUNT(*) FROM failed_analysis_tasks WHERE status='FAILED') FROM analysis_runs
      """,
        (org.springframework.jdbc.core.RowCallbackHandler)
            rs -> {
              gauge(output, "active_runs", rs.getLong(1));
              gauge(output, "oldest_run_seconds", rs.getLong(2));
              gauge(output, "unresolved_failures", rs.getLong(3));
            });
    db.query(
        """
     SELECT (SELECT COUNT(*) FROM analysis_runs WHERE lease_until<=NOW(3)),
     (SELECT COUNT(*) FROM artifact_writes WHERE due<=NOW(3)),
     (SELECT COUNT(*) FROM link_imports WHERE state='QUEUED' AND created<NOW(3)-INTERVAL 35 MINUTE),
     (SELECT COUNT(*) FROM media_cleanup WHERE attempts>=3)
    """,
        (org.springframework.jdbc.core.RowCallbackHandler)
            rs -> {
              gauge(output, "expired_leases", rs.getLong(1));
              gauge(output, "overdue_artifacts", rs.getLong(2));
              gauge(output, "stalled_imports", rs.getLong(3));
              gauge(output, "cleanup_retries", rs.getLong(4));
            });
    db.query(
        """
      SELECT COUNT(*),COALESCE(GREATEST(0,TIMESTAMPDIFF(SECOND,MIN(created_at),NOW())),0),
        (SELECT COUNT(*) FROM transcription_jobs),
        (SELECT COUNT(*) FROM link_imports WHERE state='QUEUED')
      FROM analysis_runs WHERE attempts=0
      """,
        (org.springframework.jdbc.core.RowCallbackHandler)
            rs -> {
              gauge(output, "awaiting_consumer", rs.getLong(1));
              gauge(output, "oldest_wait_seconds", rs.getLong(2));
              gauge(output, "pending_transcriptions", rs.getLong(3));
              gauge(output, "pending_imports", rs.getLong(4));
            });
    if (orphanCount >= 0) gauge(output, "orphan_checkpoints", orphanCount);
    gauge(output, "last_audit_seconds", lastAudit);
    return ResponseEntity.ok().header("Cache-Control", "no-store").body(output.toString());
  }

  private static void gauge(StringBuilder out, String name, long value) {
    out.append("# TYPE dovideo_")
        .append(name)
        .append(" gauge\ndovideo_")
        .append(name)
        .append(' ')
        .append(value)
        .append('\n');
  }

  private volatile long orphanCount = -1;
  private volatile long lastAudit;

  // Do not rescan the checkpoint table for every scrape.
  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 900000)
  public void audit() {
    orphanCount =
        db.queryForObject(
            """
       SELECT /*+ MAX_EXECUTION_TIME(5000) */ COUNT(*) FROM agent_checkpoints c
       LEFT JOIN media_files m ON m.id=c.media_id LEFT JOIN media_cleanup q ON q.media_id=c.media_id
       WHERE m.id IS NULL AND q.media_id IS NULL
       """,
            Long.class);
    lastAudit = java.time.Instant.now().getEpochSecond();
  }
}
