package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;

import com.example.server.dto.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

class EvidenceBoundaryTest {
  private final EvidenceVerificationService verifier = new EvidenceVerificationService();
  private final long t = 1000L;

  @ParameterizedTest(name = "{index} {0} {1}")
  @CsvFileSource(resources = "/evaluation/boundary-pairs.tsv", numLinesToSkip = 1, delimiter = '\t')
  void rejectsClippedOrRewrittenClaimsEvenWithPositiveCritic(
      String category, String source, String text, String wrong) {
    boolean asr = source.equals("ASR");
    boolean shifted = category.equals("时段");
    var segment =
        new VideoContext.VideoSegment(
            0, 3000, asr ? text : "", asr ? List.of() : List.of(text), null);
    var other =
        new VideoContext.VideoSegment(
            3000, 6000, asr ? wrong : "", asr ? List.of() : List.of(wrong), null);
    var ctx =
        new VideoContext("sample", "goal", shifted ? List.of(segment, other) : List.of(segment));
    assertEquals(EvidenceVerificationService.Verdict.DIRECT, review(ctx, source, text));
    var verdict = review(ctx, source, wrong);
    assertNotEquals(EvidenceVerificationService.Verdict.DIRECT, verdict);
    assertNotEquals(EvidenceVerificationService.Verdict.MODEL_REVIEWED, verdict);
    if (shifted)
      assertTrue(verifier.supported(ctx, new AnalysisResult.Evidence(3000, source, wrong, wrong)));
  }

  private EvidenceVerificationService.Verdict review(
      VideoContext ctx, String source, String claim) {
    var citation = new AnalysisResult.Evidence(t, source, claim, claim);
    var result = new AnalysisResult("title", List.of(claim), List.of(citation), null, null);
    var check = new AgentState.ClaimCheck(claim, t, "ENTAILED", "模型误判");
    return verifier.assess(
        ctx,
        claim,
        result,
        new AgentState.CriticResult(true, null, null, null, null, List.of(check)));
  }

  @Test
  void sectionFactsRequireTheirOwnCitations() {
    var context =
        new VideoContext(
            "sample", "goal", List.of(new VideoContext.VideoSegment(0, 3000, "尚未获批", null, null)));
    var citation = new AnalysisResult.Evidence(t, "ASR", "尚未获批", "尚未获批");
    var result =
        new AnalysisResult(
            "title",
            List.of("尚未获批"),
            List.of(citation),
            null,
            List.of(
                new AnalysisResult.Section("keypoints", "重点", List.of("已批准上线")),
                new AnalysisResult.Section("titles", "标题", List.of("备选提案"))));
    var metrics =
        new AgentEvaluationService(null, verifier)
            .evaluate(context, new AgentState("goal", null, result, null, 1));
    assertEquals(2, metrics.get("factualItemCount"));
    assertEquals(1, metrics.get("missingClaims"));
    assertEquals(0.5, metrics.get("claimEvidenceSupportRate"));
    assertEquals(4, verifier.locate(context, citation).getFirst().endOffset());
  }
}
