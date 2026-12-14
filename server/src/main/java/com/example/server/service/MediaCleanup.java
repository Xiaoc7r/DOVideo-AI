package com.example.server.service;

import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class MediaCleanup {
  private final JdbcTemplate db;
  private final MinioUtils objects;
  private final QdrantVectorStore vectors;
  private final ObjectMapper json;

  public MediaCleanup(
      JdbcTemplate db, MinioUtils objects, QdrantVectorStore vectors, ObjectMapper json) {
    this.db = db;
    this.objects = objects;
    this.vectors = vectors;
    this.json = json;
  }

  public void enqueue(Long id, String source, com.example.server.dto.VideoContext context) {
    var paths = new java.util.LinkedHashSet<String>();
    if (source != null && source.startsWith("http")) paths.add(source);
    if (context != null)
      context.segments().stream()
          .flatMap(s -> s.evidenceFrames().stream())
          .filter(f -> objects.isManagedFile(f, "evidence-frames"))
          .forEach(paths::add);
    try {
      db.update(
          "INSERT INTO media_cleanup(media_id,paths) VALUES(?,?)",
          id,
          json.writeValueAsString(paths));
      db.update("DELETE FROM analysis_runs WHERE media_id=?", id);
      db.update("DELETE FROM analysis_latest WHERE media_id=?", id);
      db.update("DELETE FROM agent_checkpoints WHERE media_id=?", id);
      db.update("DELETE FROM link_imports WHERE media_id=?", id);
      db.update("DELETE FROM transcription_jobs WHERE media_id=?", id);
      db.update("DELETE FROM failed_analysis_tasks WHERE media_id=?", id);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  @Scheduled(fixedDelay = 30000)
  public void retry() {
    for (Long id :
        db.queryForList(
            "SELECT media_id FROM media_cleanup WHERE next_attempt<=NOW(3) ORDER BY next_attempt LIMIT 20",
            Long.class)) {
      if (db.update(
              "UPDATE media_cleanup SET attempts=attempts+1,next_attempt=NOW(3)+INTERVAL 5 MINUTE WHERE media_id=? AND next_attempt<=NOW(3)",
              id)
          != 1) continue;
      try {
        String paths =
            db.queryForObject("SELECT paths FROM media_cleanup WHERE media_id=?", String.class, id);
        for (String path : json.readValue(paths, String[].class)) objects.removeFile(path);
        vectors.deleteMedia(id);
        db.update("DELETE FROM media_cleanup WHERE media_id=?", id);
      } catch (Exception e) {
        org.slf4j.LoggerFactory.getLogger(getClass())
            .warn("media_cleanup_deferred mediaId={}", id, e);
      }
    }
  }

  @Scheduled(fixedDelay = 30000)
  public void sweepWrites() {
    for (var row :
        db.queryForList(
            "SELECT id,media_id,path FROM artifact_writes WHERE due<=NOW(3) ORDER BY due LIMIT 100")) {
      String ticket = (String) row.get("id");
      Long media = ((Number) row.get("media_id")).longValue();
      String path = (String) row.get("path");
      if (db.update(
              "UPDATE artifact_writes SET due=NOW(3)+INTERVAL 5 MINUTE WHERE id=? AND due<=NOW(3)",
              ticket)
          != 1) continue;
      try {
        boolean deleted =
            db.queryForList("SELECT id FROM media_files WHERE id=?", Long.class, media).isEmpty();
        if (path == null) {
          if (deleted) vectors.deleteMedia(media);
        } else if (objects.isManagedFile(path, "evidence-frames")
            && (deleted
                || db.queryForList(
                        "SELECT 1 FROM agent_checkpoints WHERE media_id=? AND checkpoint_key='media:context' AND LOCATE(?,payload)>0",
                        Integer.class,
                        media,
                        path)
                    .isEmpty())) {
          objects.removeFile(path);
        }
        db.update("DELETE FROM artifact_writes WHERE id=?", ticket);
      } catch (RuntimeException e) {
        org.slf4j.LoggerFactory.getLogger(getClass())
            .warn("artifact_cleanup_deferred id={}", ticket, e);
      }
    }
  }
}
