package com.example.server.service;

import com.example.server.dto.MediaSummary;
import com.example.server.entity.MediaFile;
import com.example.server.utils.AnalysisTaskKeys;
import com.example.server.utils.MinioUtils;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class LinkImports {
  public record Status(String id, String state, MediaSummary media) {}

  private record Job(long user, String source, int attempts) {}

  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final MediaIngestService ingest;
  private final MediaService media;
  private final MinioUtils objects;
  private final TaskExecutor pool;
  private final Set<String> submitted = ConcurrentHashMap.newKeySet();
  private final Map<String, String> active = new ConcurrentHashMap<>();
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LinkImports.class);

  public LinkImports(
      JdbcTemplate db,
      TransactionTemplate tx,
      MediaIngestService ingest,
      MediaService media,
      MinioUtils objects,
      @Qualifier("importExecutor") TaskExecutor pool) {
    this.db = db;
    this.tx = tx;
    this.ingest = ingest;
    this.media = media;
    this.objects = objects;
    this.pool = pool;
  }

  public Status start(String url, Long user) {
    if (url == null || url.isBlank() || url.length() > 4096)
      throw new IllegalArgumentException("请输入有效视频链接");
    String fingerprint = AnalysisTaskKeys.goalDigest(url.trim());
    String id =
        tx.execute(
            status -> {
              // Serialize submissions per user and bound the persistent backlog too.
              if (db.queryForList("SELECT id FROM users WHERE id=? FOR UPDATE", Long.class, user)
                  .isEmpty()) throw new NoSuchElementException("用户不存在");
              var queued =
                  db.queryForList(
                      "SELECT id,fingerprint FROM link_imports WHERE user_id=? AND state='QUEUED' FOR UPDATE",
                      user);
              for (var row : queued)
                if (fingerprint.equals(row.get("fingerprint"))) return row.get("id").toString();
              if (queued.size() >= 10)
                throw new com.example.server.exception.BusinessException(
                    com.example.server.common.ErrorCode.SERVICE_UNAVAILABLE, "导入队列已满");
              String key = UUID.randomUUID().toString();
              db.update(
                  "INSERT INTO link_imports(id,user_id,source,fingerprint,expires) VALUES(?,?,?,?,NOW(3)+INTERVAL 2 HOUR)",
                  key,
                  user,
                  url.trim(),
                  fingerprint);
              return key;
            });
    submit(id);
    return new Status(id, "QUEUED", null);
  }

  public Status get(Long user, String id) {
    var rows =
        db.queryForList(
            "SELECT state,media_id FROM link_imports WHERE user_id=? AND id=? AND expires>NOW(3)",
            user,
            id);
    if (rows.isEmpty()) throw new NoSuchElementException("导入任务不存在或已过期");
    var row = rows.getFirst();
    var mediaId = (Number) row.get("media_id");
    return new Status(
        id,
        (String) row.get("state"),
        mediaId == null
            ? null
            : MediaSummary.from(media.requireOwnedMetadata(mediaId.longValue(), user)));
  }

  @Scheduled(fixedDelay = 3000)
  public void recover() {
    db.update(
        """
     UPDATE link_imports SET state='FAILED',fingerprint=NULL,source=NULL,owner_token=NULL
     WHERE state='QUEUED' AND (created<NOW(3)-INTERVAL 50 MINUTE OR (attempts>=3 AND available<=NOW(3)))
     """);
    for (String id :
        db.queryForList(
            "SELECT id FROM link_imports WHERE state='QUEUED' AND available<=NOW(3) ORDER BY available LIMIT 16",
            String.class)) {
      if (!submit(id)) break;
    }
  }

  private boolean submit(String id) {
    if (!submitted.add(id)) return true;
    try {
      pool.execute(
          () -> {
            try {
              process(id);
            } finally {
              active.remove(id);
              submitted.remove(id);
            }
          });
      return true;
    } catch (TaskRejectedException full) {
      submitted.remove(id);
      return false;
    }
  }

  @Scheduled(fixedDelay = 20000)
  public void renew() {
    active.forEach(
        (id, token) ->
            db.update(
                "UPDATE link_imports SET available=NOW(3)+INTERVAL 2 MINUTE WHERE id=? AND owner_token=? AND available>NOW(3)",
                id,
                token));
  }

  private void process(String id) {
    String token = UUID.randomUUID().toString();
    if (db.update(
            """
      UPDATE link_imports SET owner_token=?,attempts=attempts+1,available=NOW(3)+INTERVAL 2 MINUTE
      WHERE id=? AND state='QUEUED' AND available<=NOW(3) AND attempts<3 AND created>=NOW(3)-INTERVAL 50 MINUTE
      """,
            token,
            id)
        != 1) return;
    active.put(id, token);
    var job =
        db.queryForObject(
            "SELECT user_id,source,attempts FROM link_imports WHERE id=? AND owner_token=?",
            (rs, i) -> new Job(rs.getLong(1), rs.getString(2), rs.getInt(3)),
            id,
            token);
    try {
      ingest.download(
          job.source(),
          (file, hash) -> {
            // Reserve the attempt-specific object before I/O, then commit media and receipt
            // together.
            db.update(
                "INSERT INTO import_uploads(token,due) VALUES(?,NOW(3)+INTERVAL 1 HOUR)", token);
            String path;
            try (var input = java.nio.file.Files.newInputStream(file.toPath())) {
              path = objects.uploadObject(name(token), input, file.length(), "video/mp4");
            }
            return tx.execute(status -> complete(id, token, job.user(), path, hash));
          });
    } catch (Exception error) {
      boolean stop = job.attempts() >= 3 || error instanceof IllegalArgumentException;
      db.update(
          stop
              ? "UPDATE link_imports SET state='FAILED',source=NULL,fingerprint=NULL,owner_token=NULL WHERE id=? AND owner_token=?"
              : "UPDATE link_imports SET owner_token=NULL,available=NOW(3)+INTERVAL 30 SECOND WHERE id=? AND owner_token=?",
          id,
          token);
      log.warn(
          "link_import_attempt_failed job={} attempt={} type={}",
          id,
          job.attempts(),
          error.getClass().getSimpleName());
    }
  }

  private MediaFile complete(String id, String token, long user, String path, String hash) {
    if (db.update(
            """
      UPDATE link_imports SET state='COMPLETED',fingerprint=NULL,source=NULL,owner_token=NULL
      WHERE id=? AND owner_token=? AND state='QUEUED' AND available>NOW(3)
      """,
            id,
            token)
        != 1) throw new IllegalStateException("导入执行权已失效");
    var saved = media.saveUploadedMedia("WEB_" + id + ".mp4", path, user, hash);
    db.update("UPDATE link_imports SET media_id=? WHERE id=?", saved.getId(), id);
    if (db.update("DELETE FROM import_uploads WHERE token=?", token) != 1)
      throw new IllegalStateException("导入对象已过期");
    return saved;
  }

  private String name(String token) {
    return "imports/" + token + ".mp4";
  }

  @Scheduled(fixedDelay = 60000)
  public void sweep() {
    db.update("DELETE FROM link_imports WHERE expires<=NOW(3) LIMIT 200");
    for (String token :
        db.queryForList(
            "SELECT token FROM import_uploads WHERE due<=NOW(3) ORDER BY due LIMIT 20",
            String.class)) {
      if (db.update(
              "UPDATE import_uploads SET due=NOW(3)+INTERVAL 5 MINUTE WHERE token=? AND due<=NOW(3)",
              token)
          != 1) continue;
      try {
        objects.removeObject(name(token));
        db.update("DELETE FROM import_uploads WHERE token=?", token);
      } catch (RuntimeException error) {
        log.warn("import_cleanup_deferred token={}", token);
      }
    }
  }
}
