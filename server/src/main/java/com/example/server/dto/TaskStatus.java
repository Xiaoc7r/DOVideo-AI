package com.example.server.dto;

public record TaskStatus(State state, String result, String message, String runId) {
  public TaskStatus(State state, String result, String message) {
    this(state, result, message, null);
  }

  public TaskStatus withRun(String id) {
    return new TaskStatus(state, result, message, id);
  }

  public enum State {
    NOT_STARTED,
    QUEUED,
    PROCESSING,
    COMPLETED,
    FAILED
  }

  public static TaskStatus of(State state, String message) {
    return new TaskStatus(state, null, message);
  }

  public static TaskStatus completed(String result) {
    return new TaskStatus(State.COMPLETED, result, "任务完成");
  }

  public static TaskStatus completed(AgentState agentState) {
    String markdown = agentState.result().toMarkdown();
    if (agentState.degraded())
      markdown = "> **分析范围提示** " + agentState.coverage().warning() + "\n\n" + markdown;
    if (agentState.critique() != null && agentState.critique().passed()) {
      return completed(markdown);
    }
    String warning = "分析已完成，但部分结论未通过 Critic 校验，请结合时间戳证据人工核验。";
    return new TaskStatus(State.COMPLETED, "> **结果提示：** " + warning + "\n\n" + markdown, warning);
  }
}
