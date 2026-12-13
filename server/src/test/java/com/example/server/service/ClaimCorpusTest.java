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
}
