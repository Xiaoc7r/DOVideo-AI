package com.example.server.service;

import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public record QueuedAnalysisExpiry(
    AnalysisRuns runs,
    FailedAnalysisTaskService failures,
    AgentCheckpointService checkpoints,
    TaskEventService events) {
  @Scheduled(fixedDelay = 30000)
  public void expire() {
    for (var item : runs.expired()) {
      var msg = item.message();
      var mode = AnalysisMode.fromNullable(msg.getMode());
      String reason = item.attempts() == 0 ? "分析任务排队超时" : "分析任务已超时，执行租约已失效";
      try (var ignored = RunContext.bind(msg, 0)) {
        if (failures.recordAndFinish(
            msg,
            item.attempts(),
            new java.util.concurrent.TimeoutException(reason),
            true,
            () ->
                checkpoints.saveStage(
                    msg.getMediaId(), msg.getUserGoal(), mode, TaskStage.DISPATCH_FAILED))) {
          events.publishAnalysis(
              msg.getMediaId(),
              msg.getUserGoal(),
              mode,
              msg.isRevision()
                  ? checkpoints.revisionFailure(msg.getMediaId(), msg.getUserGoal(), mode, reason)
                  : TaskStatus.of(TaskStatus.State.FAILED, reason),
              TaskStage.DISPATCH_FAILED);
        }
      } catch (RuntimeException error) {
        org.slf4j.LoggerFactory.getLogger(getClass())
            .error("analysis_expiry_failed run={}", msg.getRunId(), error);
      }
    }
  }
}
