package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.utils.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewRegressionTest {
  @Test
  void citationsPreserveNumbersDirectionSourcesAndFrameBoundaries() {
    var ver = new EvidenceVerificationService();
    var seg =
        new VideoContext.VideoSegment(
            0, 60000, "销售下降 1.5%，亏损 -50 元", List.of("幻灯片第一章", "要点"), List.of());
    var ctx = new VideoContext("test", "goal", List.of(seg));
    var e = new AnalysisResult.Evidence(500, "ASR", "销售下降 1.5%", "销售增长 25%");
    assertTrue(ver.supported(ctx, e));
    assertFalse(ver.supportsClaim(ctx, e.claim(), e));
    assertFalse(ver.supported(ctx, new AnalysisResult.Evidence(500, "ASR", "下降15%亏损50元", "x")));
    assertFalse(ver.supported(ctx, new AnalysisResult.Evidence(500, "ASR", "50元", "x")));
    assertFalse(ver.supported(ctx, new AnalysisResult.Evidence(500, "ASR+OCR", "销售下降", "x")));
    assertTrue(ver.supported(ctx, new AnalysisResult.Evidence(500, "ASR+OCR", "销售下降 / 第一章", "x")));
    assertFalse(ver.supported(ctx, new AnalysisResult.Evidence(500, "OCR", "第一章要点", "x")));
    assertFalse(ver.timestampCovered(ctx, new AnalysisResult.Evidence(60000, "ASR", "销售", "x")));
  }

  @Test
  void reservedPrefixesDoNotAliasOtherModes() {
    assertNotEquals(
        AnalysisTaskKeys.goalDigest("LEARNING␟课程", AnalysisMode.GENERAL),
        AnalysisTaskKeys.goalDigest("课程", AnalysisMode.LEARNING));
  }

  @Test
  void capAppliesToFirstSegment() {
    var context =
        new VideoContext(
            "x",
            "g",
            List.of(new VideoContext.VideoSegment(0, 1000, "a".repeat(34000), null, null)));
    var selected =
        new LongVideoContextService(mock(AgentTelemetry.class), null, null, null, null)
            .selectRelevant(context);
    assertTrue(selected.transcriptText().length() <= 24000);
    assertFalse(selected.transcriptText().isEmpty());
  }

  @Test
  void unrelatedSearchIsEmpty() {
    var ds = mock(DeepSeekUtils.class);
    var emb = mock(EmbeddingUtils.class);
    when(ds.planRetrieval(anyString()))
        .thenReturn(new VideoRetrievalIntent("quantum", List.of("quantum"), List.of()));
    var retrieval = new VideoEvidenceRetrievalService(ds, emb, null, mock(AgentTelemetry.class));
    var seg = new VideoContext.VideoSegment(0, 60000, "销售下降", List.of("第一章"), List.of());
    assertTrue(
        retrieval
            .search(
                null,
                "quantum",
                List.of(new VideoChunk(0, 300000, "intro", null, List.of(seg), null)))
            .isEmpty());
  }

  @Test
  void failedDispatchIsObservableByPolling() {
    var ck = mock(AgentCheckpointService.class);
    when(ck.loadStage(anyLong(), anyString(), any())).thenReturn(TaskStage.DISPATCH_FAILED);
    assertEquals(
        TaskStatus.State.FAILED,
        new AnalysisStatusService(ck, mock(AnalysisDispatchService.class))
            .current(1L, "g")
            .state());
  }

  @Test
  void resumeValidDraftAndEnforceFinalCriticBudget() {

    var ds = mock(DeepSeekUtils.class);
    var t = mock(AgentTelemetry.class);
    var cp = mock(AgentCheckpointService.class);
    var events = mock(TaskEventService.class);
    var context =
        new VideoContext(
            "test", "g", List.of(new VideoContext.VideoSegment(0, 1000, "evidence", null, null)));
    var plan = new AgentState.AgentPlan("g", List.of("summarize"));
    var res =
        new AnalysisResult(
            "draft",
            List.of("claim"),
            List.of(new AnalysisResult.Evidence(0, "ASR", "evidence", "claim")),
            null,
            null);
    var ok = new AgentState.CriticResult(true, null, null, null, null);
    var draft = new AgentState("g", plan, res, null, 1);
    var loop =
        new AgentLoopService(
            ds,
            new LongVideoContextService(t, null, null, null, null),
            cp,
            t,
            new EvidenceVerificationService(),
            events,
            2,
            20000,
            100,
            0);
    when(t.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(0, 0));
    when(cp.loadCriticState(1L, "g", AnalysisMode.GENERAL)).thenReturn(draft);
    when(ds.execute(any(), any(), any(), any())).thenReturn(res);
    when(ds.critique(any(), any(), any(), any())).thenReturn(ok);
    var done = loop.run(1L, context);

    assertTrue(done.critique().passed());
    assertEquals(1, done.round());
    verify(ds, never()).execute(any(), any(), any(), any());
    when(cp.loadPlan(2L, "g", AnalysisMode.GENERAL)).thenReturn(plan);
    when(ds.critique(any(), any(), any(), any()))
        .thenAnswer(
            i -> {
              when(t.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(101, 0));
              return ok;
            });
    assertThrows(AgentLoopService.BudgetExceededException.class, () -> loop.run(2L, context));
  }
}
