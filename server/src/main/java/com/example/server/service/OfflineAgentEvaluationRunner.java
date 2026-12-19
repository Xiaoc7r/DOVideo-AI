package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.VideoContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "agent.evaluation.enabled", havingValue = "true")
public class OfflineAgentEvaluationRunner implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(OfflineAgentEvaluationRunner.class);

  private final AgentLoopService agentLoopService;
  private final AgentEvaluationService evaluationService;
  private final AgentTelemetry telemetry;
  private final ObjectMapper objectMapper;

  public OfflineAgentEvaluationRunner(
      AgentLoopService agentLoopService,
      AgentEvaluationService evaluationService,
      AgentTelemetry telemetry,
      ObjectMapper objectMapper) {
    this.agentLoopService = agentLoopService;
    this.evaluationService = evaluationService;
    this.telemetry = telemetry;
    this.objectMapper = objectMapper;
  }

  @Override
  public void run(ApplicationArguments args) throws Exception {
    List<GoldenTask> tasks;
    try (InputStream input =
        new ClassPathResource("evaluation/golden-video-tasks.json").getInputStream()) {
      tasks = objectMapper.readValue(input, new TypeReference<List<GoldenTask>>() {});
    }

    tasks = new java.util.ArrayList<>(tasks);
    if (args.containsOption("extended-evaluation")) {
      try (InputStream input =
          new ClassPathResource("evaluation/extended-video-tasks.json").getInputStream()) {
        tasks.addAll(objectMapper.readValue(input, new TypeReference<List<GoldenTask>>() {}));
      }
    }
    pairs().stream().map(Pair::task).forEach(tasks::add);
    int passed = 0;
    var perMode = new java.util.TreeMap<String, java.util.IntSummaryStatistics>();
    for (int index = 0; index < tasks.size(); index++) {
      GoldenTask task = tasks.get(index);
      var tally =
          perMode.computeIfAbsent(task.mode(), ignored -> new java.util.IntSummaryStatistics());
      String traceId =
          telemetry.start(
              -1L - index,
              task.context().userGoal(),
              com.example.server.dto.AnalysisMode.fromRequest(task.mode()));
      telemetry.bind(traceId);
      try {
        var profile =
            new com.example.server.service.mode.ModeRegistry()
                .of(com.example.server.dto.AnalysisMode.fromRequest(task.mode()));
        AgentState state = agentLoopService.run(null, task.context(), profile);
        Map<String, Object> metrics = evaluationService.evaluate(task.context(), state);
        double keywordCoverage =
            keywordCoverage(String.join(" ", state.result().facts()), task.expectedKeywords());
        boolean success =
            AgentLoopService.isResultValid(state.result(), profile)
                && Boolean.TRUE.equals(metrics.get("criticPassed"))
                && ((Number) metrics.get("claimBindingRate")).doubleValue() == 1.0
                && ((Number) metrics.get("contradictedClaims")).intValue() == 0
                && ((Number) metrics.get("unverifiedClaims")).intValue() == 0
                && keywordCoverage >= 0.8
                && task.matches(state.result());
        tally.accept(success ? 1 : 0);
        if (success) passed++;
        log.info(
            "offline_agent_evaluation name={} success={} keywordCoverage={} metrics={}",
            task.name(),
            success,
            keywordCoverage,
            metrics);
      } catch (RuntimeException e) {
        tally.accept(0);
        log.warn("offline_agent_evaluation_failed name={}", task.name(), e);
      } finally {
        telemetry.flush(traceId);
        telemetry.clear();
      }
    }
    perMode.forEach(
        (mode, t) ->
            log.info("offline_mode mode={} passed={} total={}", mode, t.getSum(), t.getCount()));
    log.info("offline_agent_evaluation_completed passed={} total={}", passed, tasks.size());
    if (passed != tasks.size() || tasks.isEmpty())
      throw new IllegalStateException("离线评测未通过 " + passed + "/" + tasks.size());
  }

  private double keywordCoverage(String output, List<String> expectedKeywords) {
    if (expectedKeywords.isEmpty()) return 1;
    String normalized = output.toLowerCase(Locale.ROOT);
    long hits =
        expectedKeywords.stream()
            .map(keyword -> keyword.toLowerCase(Locale.ROOT))
            .filter(normalized::contains)
            .count();
    return (double) hits / expectedKeywords.size();
  }

  public record GoldenTask(
      String name,
      String mode,
      VideoContext context,
      List<String> expectedKeywords,
      List<String> requiredSections,
      List<String> forbiddenClaims,
      long evidenceStartMs,
      long evidenceEndMs) {
    boolean matches(com.example.server.dto.AnalysisResult result) {
      var facts =
          result.facts().stream()
              .map(GoldenTask::compact)
              .filter(s -> !s.isBlank())
              .collect(java.util.stream.Collectors.toSet());
      for (String forbidden : forbiddenClaims) {
        var phrase = compact(forbidden);
        var token =
            java.util.regex.Pattern.compile(
                (phrase.matches("[0-9].*") ? "(?<![0-9.])" : "")
                    + java.util.regex.Pattern.quote(phrase)
                    + (phrase.matches(".*[0-9]") ? "(?![0-9.%])" : ""));
        if (facts.stream().anyMatch(f -> token.matcher(f).find())) return false;
      }
      var sections =
          result.sections().stream()
              .filter(s -> s.items().stream().anyMatch(i -> !i.isBlank()))
              .map(s -> s.key())
              .toList();
      // An extra, unrelated citation in the right time window cannot satisfy the task.
      return sections.containsAll(requiredSections)
          && result.evidence().stream()
              .filter(e -> e.timestampMs() >= evidenceStartMs && e.timestampMs() < evidenceEndMs)
              .map(e -> compact(e.claim().isBlank() ? e.content() : e.claim()))
              .filter(facts::contains)
              .anyMatch(
                  claim ->
                      expectedKeywords.isEmpty()
                          || expectedKeywords.stream()
                              .map(GoldenTask::compact)
                              .anyMatch(claim::contains));
    }

    private static String compact(String text) {
      return java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
          .toLowerCase(Locale.ROOT)
          .replaceAll("(?U)\\s+", "");
    }

    public GoldenTask {
      if (evidenceStartMs < 0 || evidenceEndMs <= evidenceStartMs)
        throw new IllegalArgumentException("invalid expected evidence window");
      requiredSections = List.copyOf(requiredSections);
      forbiddenClaims = List.copyOf(forbiddenClaims);
      if (name == null || name.isBlank())
        throw new IllegalArgumentException("task name is required");
      if (context == null) throw new IllegalArgumentException("task context is required");
      expectedKeywords = expectedKeywords == null ? List.of() : List.copyOf(expectedKeywords);
    }
  }

  static List<Pair> pairs() throws java.io.IOException {
    try (var in =
        new java.io.BufferedReader(
            new java.io.InputStreamReader(
                new ClassPathResource("evaluation/claim-pairs.tsv").getInputStream(),
                java.nio.charset.StandardCharsets.UTF_8))) {
      return in.lines()
          .skip(1)
          .map(
              line -> {
                String[] fields = line.split("\\t", -1);
                if (fields.length != 6) throw new IllegalArgumentException("invalid claim pair");
                return new Pair(fields[0], fields[1], fields[2], fields[3], fields[4], fields[5]);
              })
          .toList();
    }
  }

  record Pair(
      String mode, String source, String topic, String keyword, String quote, String unsupported) {
    GoldenTask task() {
      boolean visual = source.equals("OCR");
      var context =
          new VideoContext(
              "offline://" + mode + "/" + topic,
              "提取" + topic + "的事实并逐字引用证据",
              List.of(
                  new VideoContext.VideoSegment(0, 5000, "欢迎观看本期节目", null, null),
                  new VideoContext.VideoSegment(
                      5000,
                      15000,
                      visual ? "请看屏幕上的说明" : quote,
                      visual ? List.of(quote) : List.of(),
                      null)));
      return new GoldenTask(
          mode + "-" + topic,
          mode,
          context,
          List.of(keyword),
          List.of(),
          List.of(unsupported),
          5000,
          15000);
    }
  }
}
