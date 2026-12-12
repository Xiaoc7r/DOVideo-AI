package com.example.server.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class VectorRepair {
  private final JdbcTemplate db;
  private final AgentCheckpointService checkpoints;
  private final QdrantVectorStore vectors;
  private final boolean enabled;

  public VectorRepair(
      JdbcTemplate db,
      AgentCheckpointService checkpoints,
      QdrantVectorStore vectors,
      @Value("${vector.qdrant.enabled:true}") boolean enabled) {
    this.db = db;
    this.checkpoints = checkpoints;
    this.vectors = vectors;
    this.enabled = enabled;
  }

  public void complete(Long id) {
    if (enabled)
      db.update(
          "DELETE FROM agent_checkpoints WHERE media_id=? AND checkpoint_key=?",
          id,
          checkpoints.pendingVectorKey());
  }

  @Scheduled(fixedDelay = 60000)
  public void retry() {
    if (!enabled) return;
    String key = checkpoints.pendingVectorKey();
    for (Long id :
        db.queryForList(
            "SELECT media_id FROM agent_checkpoints WHERE checkpoint_key=? AND updated_at<NOW(3)-INTERVAL 2 MINUTE ORDER BY updated_at LIMIT 8",
            Long.class,
            key)) {
      if (db.update(
              "UPDATE agent_checkpoints SET updated_at=NOW(3) WHERE media_id=? AND checkpoint_key=? AND updated_at<NOW(3)-INTERVAL 2 MINUTE",
              id,
              key)
          != 1) continue;
      try {
        var chunks = checkpoints.loadChunks(id);
        if (chunks != null && !chunks.isEmpty() && vectors.upsert(id, chunks) > 0) {
          if (db.queryForList("SELECT id FROM media_files WHERE id=?", Long.class, id).isEmpty())
            vectors.deleteMedia(id);
          complete(id);
        }
      } catch (RuntimeException e) {
        org.slf4j.LoggerFactory.getLogger(getClass())
            .warn("vector_repair_failed mediaId={}", id, e);
      }
    }
  }
}
