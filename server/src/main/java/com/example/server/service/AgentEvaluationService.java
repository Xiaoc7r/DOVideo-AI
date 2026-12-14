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
    if (state != null && state.coverage() != null) {
      metrics.put("coverage", state.coverage());
      metrics.put(
          "supersededContext",
          context != null
              && !java.util.Objects.equals(
                  context.coverage().version(), state.coverage().version()));
    }
    metrics.put("citationMatchRate", evidenceSupportRate(context, result));
    metrics.put("timestampCoverageRate", timestampCoverageRate(context, result));
    metrics.put("evidenceSupportRate", metrics.get("citationMatchRate"));
    var counts =
        new java.util.EnumMap<EvidenceVerificationService.Verdict, Integer>(
            EvidenceVerificationService.Verdict.class);
    int total = result == null ? 0 : result.facts().size();
    metrics.put("factualItemCount", total);
    if (result != null)
      metrics.put(
          "citationSpans",
          result.evidence().stream()
              .map(e -> evidenceVerificationService.locate(context, e))
              .toList());
    if (result != null)
      for (String claim : result.facts()) {
        var verdict = evidenceVerificationService.assess(context, claim, result, state.critique());
        counts.merge(verdict, 1, Integer::sum);
      }
    int direct = counts.getOrDefault(EvidenceVerificationService.Verdict.DIRECT, 0);
    int reviewed = counts.getOrDefault(EvidenceVerificationService.Verdict.MODEL_REVIEWED, 0);
    metrics.put("modelReviewedClaims", reviewed);
    int unknown = counts.getOrDefault(EvidenceVerificationService.Verdict.UNVERIFIED, 0);
    int conflicts = counts.getOrDefault(EvidenceVerificationService.Verdict.CONTRADICTED, 0);
    metrics.put(
        "claimBindingRate", total == 0 ? 0d : (double) (direct + unknown + reviewed) / total);
    metrics.put("claimEvidenceSupportRate", total == 0 ? 0d : (double) direct / total);
    metrics.put("contradictedClaims", conflicts);
    metrics.put("unverifiedClaims", unknown);
    metrics.put("missingClaims", total - direct - unknown - reviewed - conflicts);
    metrics.put(
        "semanticStatus",
        conflicts > 0
            ? "CONTRADICTED"
            : total == 0 || direct + unknown + reviewed < total
                ? "MISSING"
                : unknown > 0 ? "UNVERIFIED" : reviewed > 0 ? "MODEL_REVIEWED" : "DIRECT_QUOTE");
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
}
