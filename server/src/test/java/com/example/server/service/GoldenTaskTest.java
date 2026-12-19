package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;

import com.example.server.dto.AnalysisResult;
import com.example.server.service.OfflineAgentEvaluationRunner.GoldenTask;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class GoldenTaskTest {
  @Test
  void extendedCasesRequireBoundEvidenceAndCheckEveryFactIndividually() throws Exception {
    try (var source = getClass().getResourceAsStream("/evaluation/extended-video-tasks.json")) {
      GoldenTask[] tasks = new ObjectMapper().readValue(source, GoldenTask[].class);
      assertEquals(12, tasks.length);
      for (var task : tasks) {
        var segment = task.context().segments().getLast();
        var claim =
            segment.transcript() == null || segment.transcript().isBlank()
                ? segment.ocrTexts().getFirst()
                : segment.transcript();
        var evidence =
            new AnalysisResult.Evidence(
                segment.startMs(),
                segment.transcript() == null || segment.transcript().isBlank() ? "OCR" : "ASR",
                claim,
                claim);
        var sections =
            new java.util.ArrayList<>(
                task.requiredSections().stream()
                    .map(k -> new AnalysisResult.Section(k, k, List.of(claim)))
                    .toList());
        var correct =
            new AnalysisResult(task.name(), List.of(claim), List.of(evidence), null, sections);
        assertTrue(task.matches(correct), task.name());
        var unrelated = new AnalysisResult.Evidence(segment.startMs(), "ASR", "旁白", "旁白");
        var late = new AnalysisResult.Evidence(task.evidenceEndMs(), "ASR", claim, claim);
        assertFalse(
            task.matches(
                new AnalysisResult("", List.of(claim), List.of(unrelated, late), null, sections)),
            task.name());
        var forbidden = task.forbiddenClaims().getFirst();
        sections.add(new AnalysisResult.Section("script", "", List.of(forbidden)));
        assertTrue(
            task.matches(new AnalysisResult("", List.of(claim), List.of(evidence), null, sections)),
            task.name());
        sections.add(new AnalysisResult.Section("facts", "", List.of("资料：" + forbidden)));
        assertFalse(
            task.matches(new AnalysisResult("", List.of(claim), List.of(evidence), null, sections)),
            task.name());
      }
    }
  }
}
