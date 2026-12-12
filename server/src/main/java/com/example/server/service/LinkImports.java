package com.example.server.service;

import com.example.server.dto.MediaSummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class LinkImports {
  public record Status(String id, String state, MediaSummary media) {}

  private final MediaIngestService ingest;
  private final StringRedisTemplate redis;
  private final ObjectMapper json;
  private final TaskExecutor pool;
  private static final Duration TTL = Duration.ofHours(2);

  public LinkImports(
      MediaIngestService ingest,
      StringRedisTemplate redis,
      ObjectMapper json,
      @Qualifier("importExecutor") TaskExecutor pool) {
    this.ingest = ingest;
    this.redis = redis;
    this.json = json;
    this.pool = pool;
  }

  private String key(Long user, String id) {
    return "import:" + user + ":" + id;
  }

  public Status start(String url, Long user) {
    if (url == null || url.isBlank() || url.length() > 4096)
      throw new IllegalArgumentException("请输入有效视频链接");
    String id = java.util.UUID.randomUUID().toString();
    String key = key(user, id);
    var pending = new Status(id, "QUEUED", null);
    persist(key, pending);
    try {
      pool.execute(
          () -> {
            try {
              var media = MediaSummary.from(ingest.ingestUrl(url, user));
              persist(key, new Status(id, "COMPLETED", media));
            } catch (Exception e) {
              org.slf4j.LoggerFactory.getLogger(getClass())
                  .warn("link_import_failed job={}", id, e);
              persist(key, new Status(id, "FAILED", null));
            }
          });
    } catch (org.springframework.core.task.TaskRejectedException busy) {
      redis.delete(key);
      throw new com.example.server.exception.BusinessException(
          com.example.server.common.ErrorCode.SERVICE_UNAVAILABLE, "导入队列已满");
    }
    return pending;
  }

  public Status get(Long user, String id) throws Exception {
    String data = redis.opsForValue().get(key(user, id));
    if (data == null) throw new java.util.NoSuchElementException("导入任务不存在或已过期");
    return json.readValue(data, Status.class);
  }

  private void persist(String key, Status s) {
    try {
      redis.opsForValue().set(key, json.writeValueAsString(s), TTL);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalArgumentException(e);
    }
  }
}
