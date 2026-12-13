package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;

import com.example.server.dto.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class ClaimCorpusTest {
  static List<OfflineAgentEvaluationRunner.Pair> pairs() throws Exception {
    return OfflineAgentEvaluationRunner.pairs();
  }

  @Test
  void distinctTasksAcrossModes() throws Exception {
    var rows = pairs();
    assertTrue(rows.size() >= 100);
    assertEquals(rows.size(), rows.stream().map(r -> r.task().name()).distinct().count());
    assertEquals(rows.size(), rows.stream().map(r -> r.quote()).distinct().count());
    for (var mode : AnalysisMode.values())
      assertTrue(rows.stream().filter(r -> mode.name().equals(r.mode())).count() >= 25);
  }

  @ParameterizedTest
  @MethodSource("pairs")
  void separatesQuoteFromCounterfactual(OfflineAgentEvaluationRunner.Pair row) {
    var eval = new AgentEvaluationService(null, new EvidenceVerificationService());
    var task = row.task();
    assertTrue(row.quote().contains(row.keyword()));
    for (String claim : List.of(row.quote(), row.unsupported())) {
      boolean valid = claim.equals(row.quote());
      var citation = new AnalysisResult.Evidence(5000, row.source(), row.quote(), claim);
      var result =
          new AnalysisResult("title", List.of(claim), List.of(citation), List.of(), List.of());
      var state =
          new AgentState(
              "goal", null, result, new AgentState.CriticResult(true, null, null, null, null), 1);
      var metrics = eval.evaluate(task.context(), state);
      assertEquals(1d, metrics.get("citationMatchRate"));
      assertEquals(valid ? 1d : 0d, metrics.get("claimEvidenceSupportRate"));
      assertEquals(valid, task.matches(result));
      // A blanket positive Critic must not validate an unsupported paraphrase.
      var loop =
          new AgentLoopService(
              null, null, null, null, new EvidenceVerificationService(), null, 1, 20000, 10000, 0);
      assertEquals(
          valid, loop.enforceEvidenceBounds(task.context(), result, state.critique()).passed());
      if (List.of("项目进度", "签署状态", "接待人", "办公时间", "销量", "库存", "授权", "预算", "接送方向", "配音", "定价")
              .contains(row.topic())
          && !valid) assertEquals("CONTRADICTED", metrics.get("semanticStatus"));
    }
  }

  @Test
  void rejectsClippedNegation() {
    var context =
        new VideoContext(
            "test", "goal", List.of(new VideoContext.VideoSegment(0, 1, "不支持退款", null, null)));
    assertFalse(
        new EvidenceVerificationService()
            .supportsClaim(context, "支持退款", new AnalysisResult.Evidence(0, "ASR", "支持退款", "支持退款")));
  }

  @Test
  void verifiesGroundedParaphrasesAndRejectsMissingOrAmbiguousReviews() throws Exception {
    var context =
        new VideoContext(
            "fixture",
            "goal",
            List.of(new VideoContext.VideoSegment(0, 2000, "预算保持不变", null, null)));
    var evidence = new AnalysisResult.Evidence(500, "ASR", "预算保持不变", "经费没有调整");
    var result =
        new AnalysisResult("title", List.of(evidence.claim()), List.of(evidence), null, null);
    var verifier = new EvidenceVerificationService();
    var good = new AgentState.ClaimCheck(evidence.claim(), 500L, "ENTAILED", "经费与预算均未变化");
    var legacy =
        new com.fasterxml.jackson.databind.ObjectMapper()
            .readValue("{\"passed\":true}", AgentState.CriticResult.class);
    assertEquals(
        EvidenceVerificationService.Verdict.UNVERIFIED,
        verifier.assess(context, evidence.claim(), result, legacy));
    for (var checks :
        List.of(
            List.of(good),
            List.of(good, good),
            List.of(new AgentState.ClaimCheck(evidence.claim(), 501L, "ENTAILED", "不同时刻")),
            List.of(new AgentState.ClaimCheck(evidence.claim(), 500L, "ENTAILED", "")),
            List.of(new AgentState.ClaimCheck(evidence.claim(), 500L, "UNKNOWN", "不明")))) {
      var review = new AgentState.CriticResult(true, null, null, null, null, checks);
      assertEquals(
          checks.equals(List.of(good))
              ? EvidenceVerificationService.Verdict.MODEL_REVIEWED
              : EvidenceVerificationService.Verdict.UNVERIFIED,
          verifier.assess(context, evidence.claim(), result, review));
    }
  }

  @Test
  void falseModelEndorsementCannotOverrideRuleConflict() {
    var context =
        new VideoContext(
            "fixture",
            "goal",
            List.of(new VideoContext.VideoSegment(0, 2000, "项目决定延期发布", null, null)));
    var claim = "项目决定按期发布";
    var result =
        new AnalysisResult(
            "title",
            List.of(claim),
            List.of(new AnalysisResult.Evidence(500, "ASR", "项目决定延期发布", claim)),
            null,
            null);
    var review =
        new AgentState.CriticResult(
            true,
            null,
            null,
            null,
            null,
            List.of(new AgentState.ClaimCheck(claim, 500L, "ENTAILED", "模型误判")));
    assertEquals(
        EvidenceVerificationService.Verdict.CONTRADICTED,
        new EvidenceVerificationService().assess(context, claim, result, review));
  }
}
