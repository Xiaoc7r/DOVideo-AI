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
    return evidence != null
        && !normalize(claim).isEmpty()
        && normalize(claim).equals(normalize(evidence.claim()))
        && supported(context, evidence)
        && !contradicts(claim, evidence.content());
  }

  private boolean containsTimestamp(VideoContext.VideoSegment segment, long timestampMs) {
    return timestampMs >= segment.startMs() && timestampMs < segment.endMs();
  }

  // Conservative contradiction guard. Textual matches alone cannot prove entailment.
  private static final java.util.regex.Pattern NUMBER =
      java.util.regex.Pattern.compile("[+-]?\\d+(?:[.,]\\d+)*(?:%|万|亿|元|倍|秒|分钟|小时)?");

  private java.util.List<String> numbers(String text) {
    return NUMBER.matcher(text).results().map(java.util.regex.MatchResult::group).toList();
  }

  private boolean contradicts(String claim, String quote) {
    var a = numbers(claim);
    var b = numbers(quote);
    if (!a.isEmpty() && !b.containsAll(a)) return true;
    if (claim.replaceAll("不|没|无", "").equals(quote.replaceAll("不|没|无", "")) && !claim.equals(quote))
      return true;
    String up = ".*(增长|上涨|增加|提升|上升|提高).*", down = ".*(减少|下降|降低|下跌|下滑).*";
    return claim.matches(up) && quote.matches(down) || claim.matches(down) && quote.matches(up);
  }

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
}
