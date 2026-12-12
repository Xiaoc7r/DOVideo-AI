package com.example.server.service;

import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class AgentEvaluationService {

  private final AgentCheckpointService checkpointService;
  private final EvidenceVerificationService evidenceVerificationService;

  public AgentEvaluationService(
      AgentCheckpointService checkpointService,
      EvidenceVerificationService evidenceVerificationService) {
    this.checkpointService = checkpointService;
    this.evidenceVerificationService = evidenceVerificationService;
  }

  public Map<String, Object> evaluate(Long mediaId, String goal) {
    return evaluate(mediaId, goal, AnalysisMode.GENERAL);
  }

  public Map<String, Object> evaluate(Long mediaId, String goal, AnalysisMode mode) {
    AnalysisMode resolvedMode = mode == null ? AnalysisMode.GENERAL : mode;
    VideoContext context = checkpointService.loadContext(mediaId);
    AgentState state = checkpointService.loadResult(mediaId, goal, resolvedMode);
    if (state == null) state = checkpointService.loadCriticState(mediaId, goal, resolvedMode);

    List<AgentFeedback> feedback =
        checkpointService.loadFeedback(mediaId).stream()
            .filter(item -> goal.equals(item.goal()) || goal.equals(item.correctedGoal()))
            .filter(item -> AnalysisMode.fromNullable(item.mode()) == resolvedMode)
            .toList();

    Map<String, Object> metrics = new LinkedHashMap<>(evaluate(context, state));
    AgentFeedback last =
        feedback.stream().filter(f -> f.rating() != null).reduce((a, b) -> b).orElse(null);
    metrics.put(
        "structuredValid",
        AgentLoopService.isResultValid(
            state == null ? null : state.result(),
            new com.example.server.service.mode.ModeRegistry().of(resolvedMode)));
    metrics.put("userAcceptanceRate", last == null ? null : (last.rating() > 0 ? 1.0 : 0.0));
    metrics.put("ratingSamples", last == null ? 0 : 1);
    metrics.put("feedbackSamples", feedback.size());
    return metrics;
  }

  public Map<String, Object> evaluate(VideoContext context, AgentState state) {
    AnalysisResult result = state == null ? null : state.result();
    Map<String, Object> metrics = new LinkedHashMap<>();
    metrics.put("structuredValid", AgentLoopService.isResultValid(result, null));
    metrics.put(
        "criticStatus",
        state == null || state.critique() == null
            ? "PENDING"
            : state.critique().passed() ? "PASSED" : "NEEDS_REVIEW");
    metrics.put("citationMatchRate", evidenceSupportRate(context, result));
    metrics.put("timestampCoverageRate", timestampCoverageRate(context, result));
    metrics.put("evidenceSupportRate", evidenceSupportRate(context, result));
    var binding = claimEvidenceSupportRate(context, result);
    metrics.put("claimEvidenceSupportRate", binding);
    metrics.put("claimBindingRate", binding);
    metrics.put(
        "semanticStatus",
        binding < 1
            ? "MISSING_OR_CONTRADICTED"
            : state == null || state.critique() == null
                ? "UNVERIFIED"
                : state.critique().passed() ? "MODEL_REVIEWED" : "NEEDS_REVIEW");
    metrics.put(
        "criticPassed", state != null && state.critique() != null && state.critique().passed());
    return metrics;
  }

  private double evidenceSupportRate(VideoContext context, AnalysisResult result) {
    if (context == null
        || result == null
        || result.evidence() == null
        || result.evidence().isEmpty()) return 0;
    long supported =
        result.evidence().stream()
            .filter(evidence -> evidenceVerificationService.supported(context, evidence))
            .count();
    return (double) supported / result.evidence().size();
  }

  private double timestampCoverageRate(VideoContext context, AnalysisResult result) {
    if (context == null || result == null || result.evidence().isEmpty()) return 0;
    long covered =
        result.evidence().stream()
            .filter(evidence -> evidenceVerificationService.timestampCovered(context, evidence))
            .count();
    return (double) covered / result.evidence().size();
  }

  private double claimEvidenceSupportRate(VideoContext context, AnalysisResult result) {
    if (context == null || result == null || result.conclusions().isEmpty()) return 0;
    long supported =
        result.conclusions().stream()
            .filter(
                claim ->
                    result.evidence().stream()
                        .anyMatch(
                            evidence ->
                                evidenceVerificationService.supportsClaim(
                                    context, claim, evidence)))
            .count();
    return (double) supported / result.conclusions().size();
  }
}
