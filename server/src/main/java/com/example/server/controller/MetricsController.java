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
}
