package com.example.server.service;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Record intent before the remote call. A crashed writer leaves a durable cleanup ticket. */
@Service
public class ArtifactWrites {
  private final JdbcTemplate db;

  public ArtifactWrites(JdbcTemplate db) {
    this.db = db;
  }

  @Transactional
  public String reserve(Long media, String path) {
    String ticket = UUID.randomUUID().toString();
    if (db.update(
            """
     INSERT INTO artifact_writes(id,media_id,path,due)
     SELECT ?,id,?,NOW(3)+INTERVAL 3 HOUR FROM media_files WHERE id=? FOR SHARE
     """,
            ticket,
            path,
            media)
        != 1) throw new java.util.NoSuchElementException("媒体已删除");
    return ticket;
  }

  public void settled(String ticket) {
    // A vector written before deletion is covered by media_cleanup. A late write must be swept
    // again.
    db.update(
        """
     DELETE w FROM artifact_writes w JOIN media_files m ON w.media_id=m.id
     WHERE w.id=? AND w.path IS NULL
     """,
        ticket);
    db.update(
        """
     UPDATE artifact_writes w LEFT JOIN media_files m ON w.media_id=m.id
     SET w.due=NOW(3) WHERE w.id=? AND m.id IS NULL
     """,
        ticket);
  }
}
