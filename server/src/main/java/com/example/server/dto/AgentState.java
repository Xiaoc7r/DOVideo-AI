package com.example.server.dto;

import java.util.List;

/** 受控 AgentLoop 的显式状态：目标、计划、当前产物、Critic 反馈和轮次。 */
public record AgentState(
    String goal,
    AgentPlan plan,
    AnalysisResult result,
    CriticResult critique,
    int round,
    VideoContext.Coverage coverage) {
  public AgentState(
      String goal, AgentPlan plan, AnalysisResult result, CriticResult critique, int round) {
    this(goal, plan, result, critique, round, null);
  }

  public AgentState using(VideoContext context) {
    return new AgentState(goal, plan, result, critique, round, context.coverage());
  }

  public boolean degraded() {
    return coverage != null && coverage.degraded();
  }

  public AgentState {
    if (goal == null || goal.isBlank())
      throw new IllegalArgumentException("agent goal is required");
    if (round < 0) throw new IllegalArgumentException("agent round cannot be negative");
    goal = goal.trim();
  }

  public record AgentPlan(String understoodGoal, List<String> tasks) {
    public AgentPlan {
      understoodGoal = understoodGoal == null ? "" : understoodGoal.trim();
      tasks = tasks == null ? List.of() : List.copyOf(tasks);
    }
  }

  public record ClaimCheck(String claim, Long timestampMs, String verdict, String rationale) {}

  public record CriticResult(
      boolean passed,
      List<String> feedback,
      List<String> missingRequirements,
      List<String> unsupportedClaims,
      List<Long> requiredTimestamps,
      List<ClaimCheck> claimChecks) {
    public CriticResult(
        boolean passed,
        List<String> feedback,
        List<String> missingRequirements,
        List<String> unsupportedClaims,
        List<Long> requiredTimestamps) {
      this(passed, feedback, missingRequirements, unsupportedClaims, requiredTimestamps, List.of());
    }

    public CriticResult {
      claimChecks = claimChecks == null ? List.of() : List.copyOf(claimChecks);
      feedback = feedback == null ? List.of() : List.copyOf(feedback);
      missingRequirements =
          missingRequirements == null ? List.of() : List.copyOf(missingRequirements);
      unsupportedClaims = unsupportedClaims == null ? List.of() : List.copyOf(unsupportedClaims);
      requiredTimestamps = requiredTimestamps == null ? List.of() : List.copyOf(requiredTimestamps);
    }
  }
}
