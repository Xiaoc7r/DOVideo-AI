package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.service.mode.ModeRegistry;
import com.example.server.utils.DeepSeekUtils;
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
    var profile = new ModeRegistry().of(AnalysisMode.fromRequest(task.mode()));
    var sections =
        profile.requiredSectionKeys().stream()
            .map(key -> new AnalysisResult.Section(key, key, List.of(row.quote())))
            .toList();
    var model = mock(DeepSeekUtils.class);
    var telemetry = mock(AgentTelemetry.class);
    when(telemetry.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(0, 0));
    when(model.plan(any(), any()))
        .thenReturn(new AgentState.AgentPlan(row.topic(), List.of(row.topic())));
    when(model.critique(any(), any(), any(), any()))
        .thenReturn(new AgentState.CriticResult(true, null, null, null, null));
    var loop =
        new AgentLoopService(
            model,
            new LongVideoContextService(telemetry, null, null, null, null),
            null,
            telemetry,
            new EvidenceVerificationService(),
            null,
            2,
            20000,
            10000,
            0);
    var correct =
        new AnalysisResult(
            row.topic(),
            List.of(row.quote()),
            List.of(new AnalysisResult.Evidence(5000, row.source(), row.quote(), row.quote())),
            List.of(),
            sections);

    for (String claim : List.of(row.quote(), row.unsupported())) {
      boolean valid = claim.equals(row.quote());
      var citation = new AnalysisResult.Evidence(5000, row.source(), row.quote(), claim);
      var result =
          new AnalysisResult("title", List.of(claim), List.of(citation), List.of(), sections);
      var state =
          new AgentState(
              "goal", null, result, new AgentState.CriticResult(true, null, null, null, null), 1);
      var metrics = eval.evaluate(task.context(), state);
      assertEquals(1d, metrics.get("citationMatchRate"));
      assertEquals(valid ? 1d : 0d, metrics.get("claimEvidenceSupportRate"));
      assertEquals(valid, task.matches(result));
      // A blanket positive Critic cannot certify an unsupported paraphrase.
      when(model.execute(any(), any(), any(), any())).thenReturn(result, correct);
      var outcome = loop.run(null, task.context(), profile);
      assertEquals(valid ? 1 : 2, outcome.round());
      assertTrue(outcome.critique().passed());
      assertEquals(List.of(row.quote()), outcome.result().conclusions());
      assertTrue(task.matches(outcome.result()));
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

  @Test
  void retrievalCannotTurnClippedNegationIntoProof() {
    var source =
        new VideoContext(
            "test", "goal", List.of(new VideoContext.VideoSegment(0, 60000, "不支持退款", null, null)));
    var fragment =
        new VideoContext(
            "test", "goal", List.of(new VideoContext.VideoSegment(0, 60000, "支持退款", null, null)));
    var retrieval = mock(LongVideoContextService.class);
    when(retrieval.selectRelevant(null, source)).thenReturn(fragment);
    var model = mock(DeepSeekUtils.class);
    var telemetry = mock(AgentTelemetry.class);
    when(telemetry.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(0, 0));
    when(model.plan(any(), any())).thenReturn(new AgentState.AgentPlan("goal", List.of("分析退款")));
    when(model.critique(any(), any(), any(), any()))
        .thenReturn(new AgentState.CriticResult(true, null, null, null, null));
    var draft =
        new AnalysisResult(
            "退款规则",
            List.of("支持退款"),
            List.of(new AnalysisResult.Evidence(0, "ASR", "支持退款", "支持退款")),
            List.of(),
            List.of());
    when(model.execute(any(), any(), any(), any())).thenReturn(draft);
    var loop =
        new AgentLoopService(
            model,
            retrieval,
            null,
            telemetry,
            new EvidenceVerificationService(),
            null,
            1,
            20000,
            10000,
            0);
    assertFalse(loop.run(source).critique().passed());
  }
}
