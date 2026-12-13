package com.example.server.service;

import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import java.util.Locale;
import org.springframework.stereotype.Service;

@Service
public class EvidenceVerificationService {

  public boolean timestampCovered(VideoContext context, AnalysisResult.Evidence evidence) {
    return context != null
        && evidence != null
        && context.segments().stream()
            .anyMatch(segment -> containsTimestamp(segment, evidence.timestampMs()));
  }

  public boolean supported(VideoContext context, AnalysisResult.Evidence evidence) {
    if (context == null || evidence == null || evidence.content().isBlank()) return false;
    String source = evidence.source().toUpperCase(Locale.ROOT);
    // Enforce the model-output contract, not a substring of an invented source.
    if (!source.equals("ASR") && !source.equals("OCR") && !source.equals("ASR+OCR")) return false;

    return context.segments().stream()
        .filter(s -> containsTimestamp(s, evidence.timestampMs()))
        .anyMatch(
            s -> {
              String text = evidence.content();
              boolean speech = textMatches(text, s.transcript());
              boolean visual = s.ocrTexts().stream().anyMatch(frame -> textMatches(text, frame));
              if (source.equals("ASR")) return speech;
              if (source.equals("OCR")) return visual;
              if (speech && visual) return true;
              String[] quotes = text.split(" / ", 2);
              return quotes.length == 2
                  && textMatches(quotes[0], s.transcript())
                  && s.ocrTexts().stream().anyMatch(frame -> textMatches(quotes[1], frame));
            });
  }

  public boolean supportsClaim(
      VideoContext context, String claim, AnalysisResult.Evidence evidence) {
    var verdict = check(context, claim, evidence);
    return verdict == Verdict.DIRECT || verdict == Verdict.UNVERIFIED;
  }

  enum Verdict {
    MISSING,
    CONTRADICTED,
    UNVERIFIED,
    MODEL_REVIEWED,
    DIRECT
  }

  Verdict check(VideoContext context, String claim, AnalysisResult.Evidence evidence) {
    String c = normalize(claim);
    if (evidence == null
        || c.isEmpty()
        || !c.equals(normalize(evidence.claim()))
        || !supported(context, evidence)) return Verdict.MISSING;
    var quote = normalize(evidence.content());
    if (c.equals(quote))
      return clipped(context, evidence, c) ? Verdict.CONTRADICTED : Verdict.DIRECT;
    if (contradicts(c, quote)) return Verdict.CONTRADICTED;
    // A linked quotation is not proof of a paraphrase.
    return Verdict.UNVERIFIED;
  }

  // A literal substring can still omit the negation immediately before it.
  private boolean clipped(VideoContext context, AnalysisResult.Evidence e, String claim) {
    return context.segments().stream()
        .filter(s -> containsTimestamp(s, e.timestampMs()))
        .flatMap(
            s ->
                switch (e.source().toUpperCase(Locale.ROOT)) {
                  case "ASR" -> java.util.stream.Stream.of(s.transcript());
                  case "OCR" -> s.ocrTexts().stream();
                  default ->
                      java.util.stream.Stream.concat(
                          java.util.stream.Stream.of(s.transcript()), s.ocrTexts().stream());
                })
        .map(this::normalize)
        .anyMatch(
            t ->
                t.contains("不" + claim)
                    || t.contains("未" + claim)
                    || t.contains("没有" + claim)
                    || t.contains("禁止" + claim));
  }

  private boolean containsTimestamp(VideoContext.VideoSegment segment, long timestampMs) {
    return timestampMs >= segment.startMs() && timestampMs < segment.endMs();
  }

  // Conservative contradiction guard. Textual matches alone cannot prove entailment.
  private static final java.util.regex.Pattern NUMBER =
      java.util.regex.Pattern.compile(
          "[+-]?\\d+(?:[.,]\\d+)*(?:%|[万亿]元?|元|倍|毫秒|秒|分钟|小时|年|个月|帧|gb|mb|hz|fps)?");

  private java.util.List<String> numbers(String text) {
    return NUMBER.matcher(text).results().map(java.util.regex.MatchResult::group).toList();
  }

  private boolean contradicts(String claim, String quote) {
    var values = numbers(claim);
    if (!values.isEmpty() && !numbers(quote).containsAll(values)) return true;
    if (values.size() > 1 && !values.equals(numbers(quote))) return true;
    if (claim.length() == quote.length()
        && java.util.Arrays.equals(
            claim.codePoints().sorted().toArray(), quote.codePoints().sorted().toArray()))
      return true;
    String polarity = "尚未|已经|并未|没有|未|已|不|没|无|禁止|允许|可能|一定|必须|可以|无需|需要";
    if (claim.replaceAll(polarity, "").equals(quote.replaceAll(polarity, ""))) return true;
    for (var pair : OPPOSITES) {
      int left = direction(pair, claim), right = direction(pair, quote);
      if (left * right < 0) return true;
    }
    return false;
  }

  private static int direction(java.util.regex.Pattern[] pair, String text) {
    return (pair[0].matcher(text).find() ? 1 : 0) - (pair[1].matcher(text).find() ? 1 : 0);
  }

  private static final java.util.List<java.util.regex.Pattern[]> OPPOSITES =
      java.util.stream.Stream.of(
              "增长|上涨|增加|提升|上升|提高|高于|放大|领先:减少|下降|降低|下跌|下滑|低于|缩小|落后",
              "延期|推迟:按期|提前",
              "关闭|暂停|取消:开启|开放|恢复|照常",
              "支持|赞成:反对",
              "盈利:亏损",
              "删除|移除:保留",
              "左侧:右侧",
              "免费:收费",
              "通过:拒绝",
              "成功:失败",
              "允许:禁止",
              "升序:降序")
          .map(
              s ->
                  java.util.Arrays.stream(s.split(":"))
                      .map(java.util.regex.Pattern::compile)
                      .toArray(java.util.regex.Pattern[]::new))
          .toList();

  private boolean textMatches(String evidence, String candidate) {
    String normalizedEvidence = normalize(evidence);
    String normalizedCandidate = normalize(candidate);
    return !normalizedEvidence.isEmpty()
        && !normalizedCandidate.isEmpty()
        && normalizedCandidate.contains(normalizedEvidence)
        && numbers(normalizedCandidate).containsAll(numbers(normalizedEvidence));
  }

  private String normalize(String value) {
    return value == null
        ? ""
        : java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT)
            .replace('−', '-')
            .replaceAll("[\\s，。！？、；：,!?;:]+", " ")
            .replace(" ", "");
  }

  Verdict assess(
      VideoContext context,
      String claim,
      AnalysisResult result,
      com.example.server.dto.AgentState.CriticResult critique) {
    var checks =
        critique == null
            ? java.util.List.<com.example.server.dto.AgentState.ClaimCheck>of()
            : critique.claimChecks().stream().filter(v -> claim.equals(v.claim())).toList();
    Verdict best = Verdict.MISSING;
    for (var citation : result.evidence()) {
      Verdict local = check(context, claim, citation);
      if (local == Verdict.MISSING) continue;
      if (local == Verdict.CONTRADICTED) return local;
      if (local == Verdict.DIRECT) best = local;
      else if (best == Verdict.MISSING) best = Verdict.UNVERIFIED;
    }
    if (best == Verdict.MISSING || checks.isEmpty()) return best;
    if (checks.size() != 1) return Verdict.UNVERIFIED;
    var review = checks.getFirst();
    if (review.timestampMs() == null
        || review.rationale() == null
        || review.rationale().isBlank()
        || result.evidence().stream()
            .noneMatch(
                e -> e.timestampMs() == review.timestampMs() && supportsClaim(context, claim, e)))
      return Verdict.UNVERIFIED;
    if ("CONTRADICTED".equals(review.verdict())) return Verdict.CONTRADICTED;
    if (!"ENTAILED".equals(review.verdict())) return Verdict.UNVERIFIED;
    return best == Verdict.DIRECT ? best : Verdict.MODEL_REVIEWED;
  }
}
