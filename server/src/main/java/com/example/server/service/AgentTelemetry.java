package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class AgentTelemetry {
  private final AnalysisRuns runs;

  private static final Logger log = LoggerFactory.getLogger(AgentTelemetry.class);
  private static final int MAX_TRACES = 500;
  private static final Duration TRACE_TTL = Duration.ofDays(7);

  private final Map<String, TraceData> running = new ConcurrentHashMap<>();
  private final Map<String, TraceData> traces = new ConcurrentHashMap<>();
  private final Map<String, String> latestTraceByTask = new ConcurrentHashMap<>();
  private final ThreadLocal<String> currentTrace = new ThreadLocal<>();
  private final StringRedisTemplate redisTemplate;
  private final ObjectMapper objectMapper;

  public AgentTelemetry(
      StringRedisTemplate redisTemplate, ObjectMapper objectMapper, AnalysisRuns runs) {
    this.runs = runs;
    this.redisTemplate = redisTemplate;
    this.objectMapper = objectMapper;
  }

  public String start(Long taskId, String goal) {
    return start(taskId, goal, AnalysisMode.GENERAL);
  }

  public String start(Long taskId, String goal, AnalysisMode mode) {
    String goalDigest = AnalysisTaskKeys.goalDigest(goal, mode);
    String taskKey = taskKey(taskId, goalDigest);
    if (traces.size() >= MAX_TRACES) {
      traces.values().stream()
          .min(Comparator.comparing(trace -> trace.startedAt))
          .ifPresent(
              trace -> {
                traces.remove(trace.traceId);
                latestTraceByTask.remove(trace.taskKey, trace.traceId);
              });
    }
    String traceId = UUID.randomUUID().toString();
    var data = new TraceData(traceId, taskId, goalDigest, taskKey);
    var run = RunContext.current();
    if (run != null && run.attempt() > 0) {
      var usage = runs.usage(run);
      data.increment("budgetTokens", usage.estimatedTokens());
      data.estimatedCost.add(usage.estimatedCost());
    }
    traces.put(traceId, data);
    running.put(traceId, data);
    latestTraceByTask.put(taskKey, traceId);
    currentTrace.set(traceId);
    persist(data, true);
    log.info("agent_trace traceId={} taskId={} stage=START status=SUCCESS", traceId, taskId);
    return traceId;
  }

  private TraceData find(String id) {
    return running.getOrDefault(id, traces.get(id));
  }

  public void bind(String traceId) {
    currentTrace.set(traceId);
  }

  public void clear() {
    if (currentTrace.get() != null) running.remove(currentTrace.get());
    currentTrace.remove();
  }

  public void flush(String traceId) {
    TraceData trace = find(traceId);
    if (trace != null) persist(trace, false);
  }

  public void stage(String traceId, String stage, long startedNanos, boolean success) {
    TraceData trace = find(traceId);
    if (trace == null) return;
    long durationMs = (System.nanoTime() - startedNanos) / 1_000_000;
    trace.stageDurations.merge(stage, durationMs, Long::sum);
    trace.increment(stage + "Calls", 1);
    if (!success) OperationCounter.STAGE_ERRORS.increment();
    if (!success) trace.increment("failedStages", 1);
    log.info(
        "agent_trace traceId={} taskId={} stage={} durationMs={} status={}",
        traceId,
        trace.taskId,
        stage,
        durationMs,
        success ? "SUCCESS" : "FAILED");
    persist(trace, false);
  }

  public void increment(String traceId, String metric, long amount) {
    if (traceId == null) return;
    TraceData trace = find(traceId);
    if (trace != null) trace.increment(metric, amount);
  }

  public void incrementCurrent(String metric, long amount) {
    String traceId = currentTrace.get();
    if (traceId != null) increment(traceId, metric, amount);
  }

  public void valueCurrent(String metric, double value) {
    String traceId = currentTrace.get();
    TraceData trace = traceId == null ? null : find(traceId);
    if (trace != null) trace.values.put(metric, value);
  }

  public void failCurrentStage(String stage, long startedNanos) {
    String traceId = currentTrace.get();
    if (traceId != null) stage(traceId, stage, startedNanos, false);
  }

  public BudgetUsage modelCall(
      String stage,
      String prompt,
      String response,
      double inputPricePerMillion,
      double outputPricePerMillion,
      long startedNanos,
      dev.langchain4j.model.output.TokenUsage usage) {
    long estimatedIn = estimateTokens(prompt), estimatedOut = estimateTokens(response);
    boolean reported =
        usage != null
            && usage.inputTokenCount() != null
            && usage.inputTokenCount() >= 0
            && usage.outputTokenCount() != null
            && usage.outputTokenCount() >= 0
            && ((long) usage.inputTokenCount() + usage.outputTokenCount()) > 0;
    long inputTokens = reported ? usage.inputTokenCount() : estimatedIn;
    long outputTokens = reported ? usage.outputTokenCount() : estimatedOut;
    boolean empty = response == null || response.isBlank();
    if (empty) OperationCounter.MODEL_EMPTY_RESPONSES.increment();
    if (!reported) OperationCounter.MODEL_MISSING_USAGE.increment();
    OperationCounter.MODEL_CALLS.increment();
    OperationCounter.MODEL_TOKENS.add(inputTokens + outputTokens);
    String traceId = currentTrace.get();
    TraceData trace = traceId == null ? null : find(traceId);
    double cost =
        (inputTokens * inputPricePerMillion + outputTokens * outputPricePerMillion) / 1_000_000D;
    var run = RunContext.current();
    if (run != null && run.attempt() > 0) {
      try {
        runs.charge(run, inputTokens + outputTokens, cost);
      } catch (RuntimeException unavailable) {
        OperationCounter.MODEL_CHARGE_FAILURES.increment();
        throw new AgentLoopService.BudgetExceededException("用量无法入账，停止追加模型调用", unavailable);
      }
    }
    var charge = new BudgetUsage(inputTokens + outputTokens, cost);
    if (trace == null) return charge;
    trace.increment("budgetTokens", inputTokens + outputTokens);
    if (reported) {
      trace.increment("inputTokensReported", inputTokens);
      trace.increment("outputTokensReported", outputTokens);
    } else trace.increment("usageFallbackCalls", 1);

    trace.increment("modelCalls", 1);
    trace.increment("inputTokensEstimated", estimatedIn);
    trace.increment("outputTokensEstimated", estimatedOut);
    trace.estimatedCost.add(cost);
    if (empty) {
      trace.increment("emptyModelResponses", 1);
    } else {
      stage(traceId, stage, startedNanos, true);
    }
    return charge;
  }

  public BudgetUsage currentUsage() {
    String traceId = currentTrace.get();
    TraceData trace = traceId == null ? null : find(traceId);
    if (trace != null)
      return new BudgetUsage(trace.counterValue("budgetTokens"), trace.estimatedCost.sum());
    var run = RunContext.current();
    return run != null && run.attempt() > 0 ? runs.usage(run) : new BudgetUsage(0, 0);
  }

  public record BudgetUsage(long estimatedTokens, double estimatedCost) {
    public BudgetUsage plus(BudgetUsage charge) {
      return new BudgetUsage(
          estimatedTokens + charge.estimatedTokens, estimatedCost + charge.estimatedCost);
    }

    public int outputLimit(
        String prompt, long tokenBudget, double costBudget, double inputPrice, double outputPrice) {
      long estimate = estimateTokens(prompt);
      long available = tokenBudget - estimatedTokens - estimate;
      if (costBudget > 0) {
        double remaining = (costBudget - estimatedCost) * 1_000_000D - estimate * inputPrice;
        available = Math.min(available, (long) Math.floor(remaining / outputPrice));
      }
      if (available < 1) {
        OperationCounter.BUDGET_REJECTIONS.increment();
        throw new AgentLoopService.BudgetExceededException("模型请求预计超出剩余 Token 或成本预算");
      }
      return (int) Math.min(8192, available);
    }
  }

  public Map<String, Object> latest(Long taskId, String goal) {
    return latest(taskId, goal, AnalysisMode.GENERAL);
  }

  public Map<String, Object> latest(Long taskId, String goal, AnalysisMode mode) {
    String goalDigest = AnalysisTaskKeys.goalDigest(goal, mode);
    String taskKey = taskKey(taskId, goalDigest);
    String traceId = latestTraceByTask.get(taskKey);
    TraceData trace = traceId == null ? null : find(traceId);
    try {
      traceId = redisTemplate.opsForValue().get(latestTraceKey(taskId, goalDigest));
      if (traceId == null && trace != null) return trace.snapshot();
      String snapshot = traceId == null ? null : redisTemplate.opsForValue().get(traceKey(traceId));
      return snapshot == null
          ? Map.of()
          : objectMapper.readValue(snapshot, new TypeReference<Map<String, Object>>() {});
    } catch (Exception e) {
      log.warn("agent_trace_read_failed taskId={}", taskId, e);
      return Map.of();
    }
  }

  public void deleteTask(Long taskId) {
    String prefix = taskId + ":";
    Set<String> traceIds = new HashSet<>();
    latestTraceByTask
        .entrySet()
        .removeIf(
            entry -> {
              if (!entry.getKey().startsWith(prefix)) return false;
              traceIds.add(entry.getValue());
              return true;
            });
    try {
      Set<String> latestKeys = redisTemplate.opsForSet().members(traceIndexKey(taskId));
      String ids = traceIndexKey(taskId) + ":ids";
      Set<String> all = redisTemplate.opsForSet().members(ids);
      if (all != null) traceIds.addAll(all);
      redisTemplate.delete(ids);
      if (latestKeys != null) {
        for (String latestKey : latestKeys) {
          String traceId = redisTemplate.opsForValue().get(latestKey);
          if (traceId != null) traceIds.add(traceId);
        }
        redisTemplate.delete(latestKeys);
      }
      traceIds.forEach(traceId -> redisTemplate.delete(traceKey(traceId)));
      redisTemplate.delete(traceIndexKey(taskId));
    } catch (RuntimeException e) {
      log.warn("agent_trace_cleanup_failed taskId={}", taskId, e);
    }
    traces.values().removeIf(t -> t.taskId.equals(taskId));
    running.values().removeIf(t -> t.taskId.equals(taskId));
  }

  private void persist(TraceData trace, boolean started) {
    synchronized (trace) {
      try {
        redisTemplate
            .opsForValue()
            .set(
                traceKey(trace.traceId),
                objectMapper.writeValueAsString(trace.snapshot()),
                TRACE_TTL);
        String ids = traceIndexKey(trace.taskId) + ":ids";
        redisTemplate.opsForSet().add(ids, trace.traceId);
        redisTemplate.expire(ids, TRACE_TTL);
        String latestKey = latestTraceKey(trace.taskId, trace.goalDigest);
        // A late flush from an older attempt must not advance the latest pointer.
        if (started) redisTemplate.opsForValue().set(latestKey, trace.traceId, TRACE_TTL);
        redisTemplate.opsForSet().add(traceIndexKey(trace.taskId), latestKey);
        redisTemplate.expire(traceIndexKey(trace.taskId), TRACE_TTL);
      } catch (Exception e) {
        log.warn("agent_trace_persist_failed traceId={} taskId={}", trace.traceId, trace.taskId, e);
      }
    }
  }

  private String traceKey(String traceId) {
    return "agent:trace:" + traceId;
  }

  private String latestTraceKey(Long taskId, String goalDigest) {
    return "agent:trace:task:" + taskId + ":" + goalDigest;
  }

  private String traceIndexKey(Long taskId) {
    return "agent:trace:task:" + taskId + ":goals";
  }

  private String taskKey(Long taskId, String goalDigest) {
    return taskId + ":" + goalDigest;
  }

  private static long estimateTokens(String text) {
    if (text == null || text.isEmpty()) return 0;
    long ascii = 0, nonAscii = 0;
    for (int offset = 0; offset < text.length(); ) {
      int cp = text.codePointAt(offset);
      if (cp <= 127) ascii++;
      else nonAscii++;
      offset += Character.charCount(cp);
    }
    return nonAscii + (ascii + 3) / 4;
  }

  private static class TraceData {
    private final java.util.concurrent.atomic.AtomicLong sequence =
        new java.util.concurrent.atomic.AtomicLong();
    private final String traceId;
    private final Long taskId;
    private final String goalDigest;
    private final String taskKey;
    private final String distributedTraceId = com.example.server.config.TraceScope.traceId();
    private final Instant startedAt = Instant.now();
    private final Map<String, Long> stageDurations = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> counters = new ConcurrentHashMap<>();
    private final Map<String, Double> values = new ConcurrentHashMap<>();
    private final DoubleAdder estimatedCost = new DoubleAdder();

    private TraceData(String traceId, Long taskId, String goalDigest, String taskKey) {
      this.traceId = traceId;
      this.taskId = taskId;
      this.goalDigest = goalDigest;
      this.taskKey = taskKey;
    }

    private void increment(String metric, long amount) {
      counters.computeIfAbsent(metric, key -> new LongAdder()).add(amount);
    }

    private long counterValue(String metric) {
      LongAdder value = counters.get(metric);
      return value == null ? 0 : value.sum();
    }

    private Map<String, Object> snapshot() {
      Map<String, Long> counterSnapshot = new LinkedHashMap<>();
      counters.forEach((key, value) -> counterSnapshot.put(key, value.sum()));
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("traceId", traceId);
      if (distributedTraceId != null) result.put("distributedTraceId", distributedTraceId);
      result.put("sequence", sequence.incrementAndGet());
      result.put("taskId", taskId);
      result.put("goalDigest", goalDigest);
      result.put("startedAt", startedAt);
      result.put("stageDurationMs", new LinkedHashMap<>(stageDurations));
      result.put("counters", counterSnapshot);
      result.put("values", new LinkedHashMap<>(values));
      result.put("estimatedCost", estimatedCost.sum());
      return result;
    }
  }
}
