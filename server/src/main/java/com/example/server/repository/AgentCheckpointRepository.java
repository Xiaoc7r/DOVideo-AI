package com.example.server.repository;

import com.example.server.dto.TaskStage;
import com.example.server.mapper.AgentCheckpointMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** MySQL 保存恢复真源，Redis 只承担热数据读取。 */
@Repository
public class AgentCheckpointRepository {

  private static final Logger log = LoggerFactory.getLogger(AgentCheckpointRepository.class);
  private static final Duration CACHE_TTL = Duration.ofDays(7);

  private final StringRedisTemplate redisTemplate;
  private final ObjectMapper objectMapper;
  private final AgentCheckpointMapper checkpointMapper;

  public AgentCheckpointRepository(
      StringRedisTemplate redisTemplate,
      ObjectMapper objectMapper,
      AgentCheckpointMapper checkpointMapper) {
    this.redisTemplate = redisTemplate;
    this.objectMapper = objectMapper;
    this.checkpointMapper = checkpointMapper;
  }

  public <T> T read(
      Long mediaId, String checkpointName, String redisKey, String field, Class<T> type) {
    return read(
        mediaId, checkpointName, redisKey, field, value -> objectMapper.readValue(value, type));
  }

  public <T> T read(
      Long mediaId, String checkpointName, String redisKey, String field, TypeReference<T> type) {
    return read(
        mediaId, checkpointName, redisKey, field, value -> objectMapper.readValue(value, type));
  }

  public TaskStage readStage(Long mediaId, String checkpointName, String redisKey) {
    try {
      Object cached =
          databaseOnly(checkpointName) ? null : redisTemplate.opsForHash().get(redisKey, "stage");
      if (cached != null) {
        TaskStage stage = TaskStage.from(cached.toString());
        if (stage != null) return stage;
        redisTemplate.opsForHash().delete(redisKey, "stage");
      }
    } catch (RuntimeException e) {
      log.warn("agent_checkpoint_stage_cache_read_failed mediaId={}", mediaId, e);
    }
    String persisted = checkpointMapper.findStage(mediaId, checkpointName);
    if (persisted != null && !databaseOnly(checkpointName)) cacheStage(redisKey, persisted);
    return TaskStage.from(persisted);
  }

  @Transactional
  public void write(
      Long mediaId,
      String checkpointName,
      String stageCheckpointName,
      String redisKey,
      String field,
      TaskStage stage,
      Object value) {
    try {
      String payload = objectMapper.writeValueAsString(value);
      requireWriter(mediaId);
      // 数据库是恢复真源，缓存失效只影响速度，不影响用户继续任务。
      checkpointMapper.upsert(mediaId, checkpointName, stage.name(), payload);
      checkpointMapper.upsert(mediaId, stageCheckpointName, stage.name(), null);
      if (!databaseOnly(checkpointName))
        afterCommit(() -> cacheField(redisKey, field, payload, stage.name()));
    } catch (Exception e) {
      throw new IllegalStateException("保存 Agent Checkpoint 失败", e);
    }
  }

  @Transactional
  public void writeStandalone(
      Long mediaId,
      String checkpointName,
      String redisKey,
      String field,
      TaskStage stage,
      Object value) {
    try {
      String payload = objectMapper.writeValueAsString(value);
      requireWriter(mediaId);
      checkpointMapper.upsert(mediaId, checkpointName, stage.name(), payload);
      if (!databaseOnly(checkpointName))
        afterCommit(() -> cacheField(redisKey, field, payload, stage.name()));
    } catch (Exception e) {
      throw new IllegalStateException("保存 Agent Checkpoint 失败", e);
    }
  }

  @Transactional
  public void writeStage(Long mediaId, String checkpointName, String redisKey, TaskStage stage) {
    requireWriter(mediaId);
    checkpointMapper.upsert(mediaId, checkpointName, stage.name(), null);
    if (!databaseOnly(checkpointName)) afterCommit(() -> cacheStage(redisKey, stage.name()));
  }

  @Transactional
  public void deleteByPrefix(Long mediaId, String checkpointPrefix) {
    requireWriter(mediaId);
    checkpointMapper.deleteByPrefix(mediaId, checkpointPrefix);
  }

  @Transactional
  public void delete(Long mediaId, String checkpointName, String redisKey) {
    requireWriter(mediaId);
    checkpointMapper.delete(mediaId, checkpointName);
    afterCommit(
        () -> {
          try {
            redisTemplate.delete(redisKey);
          } catch (RuntimeException e) {
            log.warn("agent_checkpoint_cache_delete_failed key={}", redisKey, e);
          }
        });
  }

  public void deleteByMediaId(Long mediaId) {
    checkpointMapper.deleteByMediaId(mediaId);
  }

  private <T> T read(
      Long mediaId, String checkpointName, String redisKey, String field, JsonReader<T> reader) {
    try {
      Object cached =
          databaseOnly(checkpointName) ? null : redisTemplate.opsForHash().get(redisKey, field);
      if (cached != null) return reader.read(cached.toString());
    } catch (Exception e) {
      log.warn("agent_checkpoint_cache_read_failed key={} field={}", redisKey, field, e);
      evictField(redisKey, field, e);
    }
    try {
      String payload = checkpointMapper.findPayload(mediaId, checkpointName);
      if (payload == null) return null;
      T value = reader.read(payload);
      // A plan/result row records when that particular value was written, not the
      // current workflow stage. Rehydrating an older field must not rewind progress.
      if (!databaseOnly(checkpointName)) cacheField(redisKey, field, payload, null);
      return value;
    } catch (Exception e) {
      throw new IllegalStateException("读取 Agent Checkpoint 失败: " + checkpointName, e);
    }
  }

  private void cacheField(String key, String field, String payload, String stage) {
    try {
      redisTemplate
          .opsForHash()
          .putAll(
              key, stage == null ? Map.of(field, payload) : Map.of(field, payload, "stage", stage));
      redisTemplate.expire(key, CACHE_TTL);
    } catch (RuntimeException e) {
      log.warn("agent_checkpoint_cache_write_failed key={} field={}", key, field, e);
      evictFields(key, e, field, "stage");
    }
  }

  private void cacheStage(String key, String stage) {
    try {
      redisTemplate.opsForHash().put(key, "stage", stage);
      redisTemplate.expire(key, CACHE_TTL);
    } catch (RuntimeException e) {
      log.warn("agent_checkpoint_stage_cache_write_failed key={}", key, e);
      evictFields(key, e, "stage");
    }
  }

  private void evictField(String key, String field, Exception originalError) {
    evictFields(key, originalError, field);
  }

  private void evictFields(String key, Exception originalError, String... fields) {
    try {
      redisTemplate.opsForHash().delete(key, (Object[]) fields);
    } catch (RuntimeException cleanupError) {
      originalError.addSuppressed(cleanupError);
    }
  }

  private void afterCommit(Runnable action) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      action.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            action.run();
          }
        });
  }

  @FunctionalInterface
  private interface JsonReader<T> {
    T read(String value) throws Exception;
  }

  // Mutable goal snapshots require read-after-commit consistency. Immutable media stays cached.
  private boolean databaseOnly(String key) {
    return key.startsWith("media:")
        || key.startsWith("vector:")
        || key.startsWith("goal:")
        || key.startsWith("revision:")
        || key.startsWith("previous:");
  }

  private void requireWriter(Long mediaId) {
    var run = com.example.server.service.RunContext.current();
    if (!mediaId.equals(checkpointMapper.lockMedia(mediaId))
        || (run != null
            && run.attempt() > 0
            && !run.id().equals(checkpointMapper.lockDelivery(mediaId, run.id(), run.attempt()))))
      throw new java.util.NoSuchElementException("媒体已删除或分析执行权已失效");
  }

  @Transactional
  public void retireFrames(Long mediaId, java.util.Set<String> paths) {
    if (paths.isEmpty()) return;
    requireWriter(mediaId);
    paths.forEach(path -> checkpointMapper.retireFrame(mediaId, path));
  }
}
