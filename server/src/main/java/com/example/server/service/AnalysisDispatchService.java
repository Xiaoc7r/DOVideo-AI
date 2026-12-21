package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.utils.AnalysisTaskKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class AnalysisDispatchService {

  private static final Logger log = LoggerFactory.getLogger(AnalysisDispatchService.class);
  private static final int USER_REQUESTS_PER_MINUTE = 5;
  private static final int GLOBAL_REQUESTS_PER_MINUTE = 30;

  private final AiService aiService;
  private final MediaService mediaService;
  private final StringRedisTemplate redisTemplate;
  private final AnalysisRuns runs;
  private final TaskEventService taskEventService;
  private final AgentCheckpointService checkpoints;

  public AnalysisDispatchService(
      AiService aiService,
      MediaService mediaService,
      StringRedisTemplate redisTemplate,
      AnalysisRuns runs,
      TaskEventService taskEventService,
      AgentCheckpointService checkpoints) {
    this.aiService = aiService;
    this.mediaService = mediaService;
    this.redisTemplate = redisTemplate;
    this.runs = runs;
    this.taskEventService = taskEventService;
    this.checkpoints = checkpoints;
  }

  public SubmissionResult submit(MediaFile file, String goal, AgentFeedback revision) {
    return submit(file, goal, revision, AnalysisMode.GENERAL);
  }

  public SubmissionResult submit(
      MediaFile file, String goal, AgentFeedback revision, AnalysisMode mode) {
    return submitTracked(file, goal, revision, mode).result();
  }

  public AnalysisRuns.Latest latest(Long media, String goal, AnalysisMode mode) {
    return runs.latest(
        AnalysisTaskKeys.active(
            AnalysisTaskKeys.mediaScope(media), AnalysisTaskKeys.goalDigest(goal, mode)));
  }

  public record Submission(SubmissionResult result, String runId) {}

  public Submission submitTracked(
      MediaFile file, String goal, AgentFeedback revision, AnalysisMode mode) {
    return schedule(file, goal, revision, mode, false);
  }

  public Submission refresh(MediaFile file, String goal, AnalysisMode mode) {
    return schedule(file, goal, null, mode, true);
  }

  private Submission schedule(
      MediaFile file, String goal, AgentFeedback revision, AnalysisMode mode, boolean refresh) {
    var resolved = mode == null ? AnalysisMode.GENERAL : mode;
    Long id = file.getId();
    String key =
        AnalysisTaskKeys.active(
            AnalysisTaskKeys.mediaScope(id), AnalysisTaskKeys.goalDigest(goal, resolved));
    var msg =
        new AnalysisTaskMsg(
            id,
            revision == null && !refresh
                ? AnalysisTaskMsg.START_ANALYSIS
                : AnalysisTaskMsg.REVISE_ANALYSIS,
            revision == null && !refresh ? contentHash(id) : "media-" + id,
            goal,
            resolved.name());
    try {
      if (isActive(id, goal, resolved)) return new Submission(SubmissionResult.DUPLICATE, null);
      if (!tryAcquireQuota(file.getUserId()))
        return new Submission(SubmissionResult.RATE_LIMITED, null);
      runs.create(
          key,
          msg,
          () -> {
            if (refresh)
              checkpoints.stageRevision(
                  id, goal, resolved, checkpoints.loadPlan(id, goal, resolved));
            if (revision != null) aiService.stageRevision(revision, resolved);
            checkpoints.saveStage(id, goal, resolved, TaskStage.QUEUED);
          },
          null);
    } catch (BusinessException rejected) {
      // Capacity rejections never replace the last successful checkpoint or emit a failed run.
      throw rejected;
    } catch (org.springframework.dao.DuplicateKeyException duplicate) {
      return new Submission(SubmissionResult.DUPLICATE, null);
    } catch (RuntimeException e) {
      log.error("analysis_dispatch_failed mediaId={}", id, e);
      try {
        checkpoints.saveStage(id, goal, resolved, TaskStage.DISPATCH_FAILED);
      } catch (RuntimeException failure) {
        log.warn("dispatch_failure_write_failed", failure);
      }
      publishStatus(
          id, goal, resolved, TaskStatus.State.FAILED, "分析任务提交失败，请稍后重试", TaskStage.DISPATCH_FAILED);
      return new Submission(SubmissionResult.FAILED, null);
    }
    try (var scope = RunContext.bind(msg, 0)) {
      publishStatus(id, goal, resolved, TaskStatus.State.QUEUED, "任务已进入异步分析队列", TaskStage.QUEUED);
    }
    runs.ready(msg);
    // The durable revision is authoritative. Sampling feedback must neither hold the
    // admission lock nor turn a committed job into a client-visible submission failure.
    if (revision != null) {
      try {
        checkpoints.saveFeedback(revision.normalized(resolved));
      } catch (RuntimeException unavailable) {
        OperationCounter.REVISION_FEEDBACK_ERRORS.increment();
        log.warn("revision_feedback_unavailable mediaId={} run={}", id, msg.getRunId());
      }
    }
    return new Submission(SubmissionResult.ACCEPTED, msg.getRunId());
  }

  private void publishStatus(
      Long mediaId,
      String goal,
      AnalysisMode mode,
      TaskStatus.State state,
      String message,
      TaskStage stage) {
    try {
      taskEventService.publishAnalysis(mediaId, goal, mode, TaskStatus.of(state, message), stage);
    } catch (RuntimeException eventError) {
      log.warn("analysis_dispatch_event_failed mediaId={} stage={}", mediaId, stage, eventError);
    }
  }

  public boolean isActive(Long mediaId, String goal) {
    return isActive(mediaId, goal, AnalysisMode.GENERAL);
  }

  public boolean isActive(Long mediaId, String goal, AnalysisMode mode) {
    String goalDigest = AnalysisTaskKeys.goalDigest(goal, mode);
    return runs.active(AnalysisTaskKeys.active(AnalysisTaskKeys.mediaScope(mediaId), goalDigest))
        || Boolean.TRUE.equals(
            redisTemplate.hasKey(
                AnalysisTaskKeys.active(AnalysisTaskKeys.mediaScope(mediaId), goalDigest)));
  }

  /** 追问和证据检索同样会触发模型调用，统一复用分析配额，避免绕过成本护栏。 */
  public void requireAiQuota(Long userId) {
    try {
      if (!tryAcquireQuota(userId)) {
        throw new BusinessException(ErrorCode.RATE_LIMITED, "AI 请求过于频繁，请稍后再试");
      }
    } catch (BusinessException e) {
      throw e;
    } catch (RuntimeException e) {
      log.warn("ai_rate_limiter_unavailable userId={}", userId, e);
      throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "AI 服务限流器暂不可用，请稍后再试");
    }
  }

  private boolean tryAcquireQuota(Long userId) {
    // Check both counters before charging either. The common hash tag keeps both keys on one shard.
    var script =
        new org.springframework.data.redis.core.script.DefaultRedisScript<Long>(
            """
 local function used(k) return tonumber(redis.call('get',k) or '0') end
 if used(KEYS[1])>=tonumber(ARGV[1]) or used(KEYS[2])>=tonumber(ARGV[2]) then return 0 end
 for _,k in ipairs(KEYS) do if redis.call('incr',k)==1 then redis.call('expire',k,60) end end
 return 1
 """,
            Long.class);
    return Long.valueOf(1)
        .equals(
            redisTemplate.execute(
                script,
                java.util.List.of("limit:{ai}:user:" + userId, "limit:{ai}:global"),
                String.valueOf(USER_REQUESTS_PER_MINUTE),
                String.valueOf(GLOBAL_REQUESTS_PER_MINUTE)));
  }

  private String contentHash(Long mediaId) {
    return AnalysisTaskKeys.normalizeContentHash(mediaId, mediaService.contentHash(mediaId));
  }

  public enum SubmissionResult {
    ACCEPTED,
    RATE_LIMITED,
    DUPLICATE,
    FAILED
  }
}
