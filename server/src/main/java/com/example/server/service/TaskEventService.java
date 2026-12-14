package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskEvent;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 后端阶段变化发布到这里，SSE 订阅者只关心事件，不反向依赖业务服务。 */
@Service
public class TaskEventService implements MessageListener {

  public static final String ANALYSIS = "analysis";
  public static final String TRANSCRIPTION = "transcription";
  public static final String REDIS_CHANNEL = "dovideo:task-events";

  private static final Logger log = LoggerFactory.getLogger(TaskEventService.class);
  private static final long STREAM_TIMEOUT_MS = 30 * 60 * 1000L;

  private final ConcurrentHashMap<String, CopyOnWriteArrayList<Subscription>> subscribers =
      new ConcurrentHashMap<>();
  private final StringRedisTemplate redisTemplate;
  private final ObjectMapper objectMapper;

  private AnalysisRuns runs;

  @org.springframework.beans.factory.annotation.Autowired
  void bindRuns(AnalysisRuns runs) {
    this.runs = runs;
  }

  private String subscribedRun(Long id, String type, String goal, AnalysisMode mode) {
    if (runs == null || !ANALYSIS.equals(type)) return null;
    var latest =
        runs.latest(
            AnalysisTaskKeys.active(
                AnalysisTaskKeys.mediaScope(id), AnalysisTaskKeys.goalDigest(goal, mode)));
    return latest == null ? null : latest.id();
  }

  private long nextSequence(String key) {
    try {
      String sequence = "task-event:sequence:" + key;
      var n = redisTemplate.opsForValue().increment(sequence);
      if (n != null && n == 1) redisTemplate.expire(sequence, java.time.Duration.ofDays(7));
      return n == null ? 0 : n;
    } catch (RuntimeException unavailable) {
      return 0;
    }
  }

  public TaskEventService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
    this.redisTemplate = redisTemplate;
    this.objectMapper = objectMapper;
  }

  public SseEmitter subscribe(
      Long mediaId, String type, String goal, TaskStatus initialStatus, TaskStage stage) {
    return subscribe(mediaId, type, goal, AnalysisMode.GENERAL, initialStatus, stage);
  }

  public SseEmitter subscribe(
      Long mediaId,
      String type,
      String goal,
      AnalysisMode mode,
      TaskStatus initialStatus,
      TaskStage stage) {
    return subscribe(mediaId, type, goal, mode, () -> TaskEvent.of(initialStatus, stage));
  }

  /** Register before querying state so completion during the query cannot fall into a gap. */
  public SseEmitter subscribe(
      Long mediaId, String type, String goal, AnalysisMode mode, Supplier<TaskEvent> initialEvent) {
    String key = key(mediaId, type, goal, mode);
    SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
    Subscription subscription = new Subscription(emitter, subscribedRun(mediaId, type, goal, mode));
    emitter.onCompletion(() -> remove(key, subscription));
    emitter.onTimeout(() -> remove(key, subscription));
    emitter.onError(error -> remove(key, subscription));
    // Registration and removal must use the same per-key map operation. Otherwise the last
    // disconnect can remove an empty list between computeIfAbsent and add, orphaning this stream.
    subscribers.compute(
        key,
        (ignored, emitters) -> {
          CopyOnWriteArrayList<Subscription> current =
              emitters == null ? new CopyOnWriteArrayList<>() : emitters;
          current.add(subscription);
          return current;
        });
    try {
      long seq = nextSequence(key);
      var initial = initialEvent.get();
      if (!java.util.Objects.equals(initial.runId(), subscription.runId))
        throw new com.example.server.exception.BusinessException(
            com.example.server.common.ErrorCode.CONFLICT, "分析任务已变更，请重新加载");
      send(key, subscription, initial.versioned(subscription.runId, seq), true);
    } catch (RuntimeException error) {
      remove(key, subscription);
      emitter.completeWithError(error);
      throw error;
    }
    return emitter;
  }

  public void publishAnalysis(Long mediaId, String goal, TaskStatus status, TaskStage stage) {
    publishAnalysis(mediaId, goal, AnalysisMode.GENERAL, status, stage);
  }

  public void publishAnalysis(
      Long mediaId, String goal, AnalysisMode mode, TaskStatus status, TaskStage stage) {
    String k = key(mediaId, ANALYSIS, goal, mode);
    publish(k, TaskEvent.of(status, stage).versioned(RunContext.idOrNull(), nextSequence(k)));
  }

  public void publishTranscription(Long mediaId, TaskStatus status, TaskStage stage) {
    String k = key(mediaId, TRANSCRIPTION, "", AnalysisMode.GENERAL);
    publish(k, TaskEvent.of(status, stage).versioned(null, nextSequence(k)));
  }

  private final String instance = java.util.UUID.randomUUID().toString();

  private void publish(String key, TaskEvent event) {
    publishLocal(key, event);
    try {
      String payload =
          objectMapper
              .createObjectNode()
              .put("key", key)
              .put("origin", instance)
              .set("event", objectMapper.valueToTree(event))
              .toString();
      redisTemplate.convertAndSend(REDIS_CHANNEL, payload);
    } catch (RuntimeException e) {
      log.warn("task_event_redis_publish_failed key={}", key, e);
    }
  }

  @Override
  public void onMessage(Message message, byte[] pattern) {
    try {
      JsonNode payload = objectMapper.readTree(message.getBody());
      if (instance.equals(payload.path("origin").asText())) return;
      publishLocal(
          payload.path("key").asText(),
          objectMapper.treeToValue(payload.path("event"), TaskEvent.class));
    } catch (Exception e) {
      log.warn("task_event_redis_message_invalid", e);
    }
  }

  private void publishLocal(String key, TaskEvent event) {
    List<Subscription> emitters = subscribers.get(key);
    if (emitters == null) return;
    emitters.forEach(
        subscription -> {
          if (!java.util.Objects.equals(subscription.runId, event.runId())) {
            OperationCounter.STALE_EVENTS.increment();
            return;
          }
          subscription.received = true;
          subscription.pending.accumulateAndGet(
              event,
              (previous, next) ->
                  previous != null
                          && (previous.terminal()
                              || next.sequence() > 0 && previous.sequence() > next.sequence())
                      ? previous
                      : next);
          flush(key, subscription);
        });
  }

  // A slow client retains at most one pending snapshot, with terminal state taking precedence.
  private void flush(String key, Subscription s) {
    if (!s.sending.compareAndSet(false, true)) return;
    Thread.startVirtualThread(
        () -> {
          try {
            TaskEvent next;
            while ((next = s.pending.getAndSet(null)) != null) send(key, s, next, false);
          } finally {
            s.sending.set(false);
            if (s.pending.get() != null) flush(key, s);
          }
        });
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 15000)
  public void heartbeat() {
    subscribers.forEach(
        (key, list) ->
            list.forEach(
                s -> {
                  if (!s.sending.compareAndSet(false, true)) return;
                  Thread.startVirtualThread(
                      () -> {
                        try {
                          synchronized (s) {
                            if (!s.closed) s.emitter.send(SseEmitter.event().comment("keep-alive"));
                          }
                        } catch (Exception e) {
                          remove(key, s);
                          s.emitter.completeWithError(e);
                        } finally {
                          s.sending.set(false);
                          if (s.pending.get() != null) flush(key, s);
                        }
                      });
                }));
  }

  private void send(String key, Subscription subscription, TaskEvent event, boolean initial) {
    synchronized (subscription) {
      if (subscription.closed || (initial && subscription.received)) return;
      if (event.sequence() > 0 && event.sequence() <= subscription.sequence) return;
      if (event.sequence() > 0) subscription.sequence = event.sequence();
      if (!initial) subscription.received = true;
      try {
        subscription.emitter.send(
            SseEmitter.event()
                .id(Long.toString(subscription.sequence))
                .name("task-status")
                .data(event));
        if (event.terminal()) {
          remove(key, subscription);
          subscription.emitter.complete();
        }
      } catch (IOException | RuntimeException e) {
        remove(key, subscription);
        subscription.emitter.completeWithError(e);
        log.debug("task_event_stream_closed key={}", key);
      }
    }
  }

  private void remove(String key, Subscription subscription) {
    synchronized (subscription) {
      subscription.closed = true;
      subscribers.computeIfPresent(
          key,
          (ignored, emitters) -> {
            emitters.remove(subscription);
            return emitters.isEmpty() ? null : emitters;
          });
    }
  }

  private static final class Subscription {
    private final SseEmitter emitter;
    private volatile boolean received;
    private long sequence;
    private final java.util.concurrent.atomic.AtomicBoolean sending =
        new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicReference<TaskEvent> pending =
        new java.util.concurrent.atomic.AtomicReference<>();
    private boolean closed;

    private final String runId;

    private Subscription(SseEmitter emitter, String runId) {
      this.runId = runId;
      this.emitter = emitter;
    }
  }

  private String key(Long mediaId, String type, String goal, AnalysisMode mode) {
    String suffix = ANALYSIS.equals(type) ? AnalysisTaskKeys.goalDigest(goal, mode) : "default";
    return type + ":" + mediaId + ":" + suffix;
  }
}
