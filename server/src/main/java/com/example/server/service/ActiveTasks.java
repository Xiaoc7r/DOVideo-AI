package com.example.server.service;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** A single owner-scoped snapshot, independent of library pagination and local browser drafts. */
@Service
public class ActiveTasks {
  public record Item(
      long id,
      String filename,
      String type,
      String goal,
      String mode,
      String runId,
      String state) {}

  private final JdbcTemplate db;

  public ActiveTasks(JdbcTemplate db) {
    this.db = db;
  }

  public List<Item> forUser(long user) {
    return db.query(
        """
        SELECT m.id,m.filename,'ai' AS kind,r.message->>'$.userGoal' AS goal,
               COALESCE(NULLIF(r.message->>'$.mode','null'),'GENERAL') AS analysis_mode,
               r.run_id AS run_id,
               CASE WHEN r.lease_until>NOW(3) THEN 'PROCESSING'
                    WHEN r.attempts>0 THEN 'RETRYING' ELSE 'QUEUED' END AS state,
               r.created_at AS started
        FROM analysis_runs r JOIN media_files m ON m.id=r.media_id WHERE m.user_id=?
        UNION ALL
        SELECT m.id,m.filename,'text',NULL,NULL,NULL,'ACTIVE',t.created_at
        FROM transcription_jobs t JOIN media_files m ON m.id=t.media_id WHERE m.user_id=?
        ORDER BY started DESC,id DESC,run_id DESC
        """,
        (rs, i) ->
            new Item(
                rs.getLong("id"),
                rs.getString("filename"),
                rs.getString("kind"),
                rs.getString("goal"),
                rs.getString("analysis_mode"),
                rs.getString("run_id"),
                rs.getString("state")),
        user,
        user);
  }
}
