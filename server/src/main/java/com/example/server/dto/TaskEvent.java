package com.example.server.dto;

public record TaskEvent(
    TaskStatus.State state,
    String result,
    String message,
    TaskStage stage,
    String runId,
    long sequence) {
  public TaskEvent(TaskStatus.State state, String result, String message, TaskStage stage) {
    this(state, result, message, stage, null, 0);
  }

  public TaskEvent versioned(String run, long version) {
    return new TaskEvent(state, result, message, stage, run, version);
  }

  public static TaskEvent of(TaskStatus status, TaskStage stage) {
    return new TaskEvent(
        status.state(), status.result(), status.message(), stage, status.runId(), 0);
  }

  public boolean terminal() {
    return state == TaskStatus.State.COMPLETED || state == TaskStatus.State.FAILED;
  }
}
