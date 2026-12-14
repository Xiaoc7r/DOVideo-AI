package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import org.springframework.stereotype.Service;

@Service
public class AnalysisStatusService {

  private final AgentCheckpointService checkpointService;
  private final AnalysisDispatchService dispatchService;

  public AnalysisStatusService(
      AgentCheckpointService checkpointService, AnalysisDispatchService dispatchService) {
    this.checkpointService = checkpointService;
    this.dispatchService = dispatchService;
  }

  public TaskStatus current(Long mediaId, String goal) {
    return current(mediaId, goal, AnalysisMode.GENERAL);
  }

  @org.springframework.transaction.annotation.Transactional(readOnly = true)
  public TaskStatus current(Long mediaId, String goal, AnalysisMode mode) {
    var latest = dispatchService.latest(mediaId, goal, mode);
    return read(mediaId, goal, mode, latest).withRun(latest == null ? null : latest.id());
  }

  private TaskStatus read(
      Long mediaId, String goal, AnalysisMode mode, AnalysisRuns.Latest latest) {
    if (latest != null && "FAILED".equals(latest.state())) {
      var stage = checkpointService.loadStage(mediaId, goal, mode);
      String message =
          stage == TaskStage.BUDGET_EXHAUSTED
              ? "Agent 已达到本次任务预算"
              : stage == TaskStage.DISPATCH_FAILED ? "任务投递失败或执行超时" : "分析任务失败，请稍后重试";
      return latest.revision()
          ? checkpointService.revisionFailure(mediaId, goal, mode, message)
          : TaskStatus.of(TaskStatus.State.FAILED, message);
    }

    // The last successful result is retained until the worker applies a revision.
    // It must not terminate the new revision's SSE stream while that revision is queued.
    boolean active;
    try {
      active =
          latest != null
              ? "ACTIVE".equals(latest.state())
              : dispatchService.isActive(mediaId, goal, mode);
    } catch (RuntimeException stateError) {
      // Keep completed results readable during cache outages without completing a pending revision.
      if (!checkpointService.isRevisionPending(mediaId, goal, mode)) {
        AgentState saved = checkpointService.loadResult(mediaId, goal, mode);
        if (saved != null && saved.result() != null) return TaskStatus.completed(saved);
      }
      throw stateError;
    }
    if (active && checkpointService.isRevisionPending(mediaId, goal, mode)) {
      return TaskStatus.of(TaskStatus.State.QUEUED, "修订任务已排队，等待按新计划执行");
    }
    AgentState result = checkpointService.loadResult(mediaId, goal, mode);
    if (result != null && result.result() != null) {
      return TaskStatus.completed(result);
    }

    TaskStage stage = checkpointService.loadStage(mediaId, goal, mode);
    if (active) {
      TaskStatus.State state =
          stage == null || stage == TaskStage.QUEUED
              ? TaskStatus.State.QUEUED
              : TaskStatus.State.PROCESSING;
      return TaskStatus.of(state, statusMessage(stage));
    }
    if (stage == TaskStage.DISPATCH_FAILED)
      return TaskStatus.of(TaskStatus.State.FAILED, "任务提交失败，请重试");
    if (stage == TaskStage.BUDGET_EXHAUSTED) {
      return failed(mediaId, goal, mode, "Agent 已达到本次任务预算，请调整目标后重试");
    }
    if (stage == TaskStage.FAILED || stage == TaskStage.DEAD_LETTERED) {
      return failed(mediaId, goal, mode, "分析失败，请稍后重试");
    }
    return TaskStatus.of(TaskStatus.State.NOT_STARTED, "尚未提交分析任务");
  }

  public TaskStage stage(Long mediaId, String goal) {
    return stage(mediaId, goal, AnalysisMode.GENERAL);
  }

  public TaskStage stage(Long mediaId, String goal, AnalysisMode mode) {
    return checkpointService.loadStage(mediaId, goal, mode);
  }

  private String statusMessage(TaskStage stage) {
    if (stage == null || stage == TaskStage.QUEUED) return "任务已排队";
    return switch (stage) {
      case VIDEO_CONTEXT, CONTEXT_COMPLETED -> "正在解析视频语音和关键画面";
      case CHUNKS_COMPLETED -> "正在检索与目标相关的视频证据";
      case PLAN_COMPLETED -> "Planner 已完成任务拆解";
      case EXECUTOR_STARTED, EXECUTOR_COMPLETED -> "Executor 正在生成结构化产物";
      case CRITIC_STARTED -> "Critic 正在核验结论和证据";
      case CRITIC_RETRY_REQUIRED, EVIDENCE_REFRESHED -> "正在根据 Critic 反馈补充证据";
      case RETRYING -> "任务执行异常，正在自动重试";
      default -> "正在分析视频";
    };
  }

  private TaskStatus failed(Long id, String goal, AnalysisMode mode, String message) {
    var previous = checkpointService.previous(id, goal, mode);
    return previous == null
        ? TaskStatus.of(TaskStatus.State.FAILED, message)
        : new TaskStatus(
            TaskStatus.State.FAILED, TaskStatus.completed(previous).result(), message + "，已保留上次报告");
  }

  @org.springframework.transaction.annotation.Transactional(readOnly = true)
  public com.example.server.dto.TaskEvent snapshot(Long id, String goal, AnalysisMode mode) {
    TaskStage before = stage(id, goal, mode);
    TaskStatus status = current(id, goal, mode);
    TaskStage after = stage(id, goal, mode);
    if (after != before) status = current(id, goal, mode);
    if (status.state() == TaskStatus.State.COMPLETED) after = TaskStage.COMPLETED;
    else if (status.state() == TaskStatus.State.QUEUED) after = TaskStage.QUEUED;
    else if (status.state() == TaskStatus.State.PROCESSING && after == TaskStage.COMPLETED)
      after = null;
    return com.example.server.dto.TaskEvent.of(status, after);
  }
}
