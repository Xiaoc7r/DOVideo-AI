package com.example.server.dto;

import java.util.List;

/** 将视频中的语音和画面信息按时间轴整理成 Agent 可消费的统一上下文。 */
public record VideoContext(
    String source, String userGoal, List<VideoSegment> segments, Coverage coverage) {
  public enum Branch {
    COMPLETE,
    NO_STREAM,
    PARTIAL,
    RETRYABLE,
    REJECTED;

    public boolean missing() {
      return this == PARTIAL || this == RETRYABLE || this == REJECTED;
    }
  }

  public record Coverage(
      Branch asr,
      Branch ocr,
      List<Long> missingMinutes,
      List<Long> missedFramesMs,
      String version) {
    public Coverage {
      missingMinutes = missingMinutes == null ? List.of() : List.copyOf(missingMinutes);
      missedFramesMs = missedFramesMs == null ? List.of() : List.copyOf(missedFramesMs);
    }

    public boolean degraded() {
      return asr.missing() || ocr.missing();
    }

    public String warning() {
      if (!degraded()) return "";
      return "本次依据不完整，请核对原视频。"
          + (asr.missing()
              ? "语音识别缺失"
                  + (missingMinutes.isEmpty() ? "" : "（从第 0 分钟起计 " + missingMinutes + "）")
                  + "。"
              : "")
          + (ocr.missing() ? "画面识别缺失 " + missedFramesMs.size() + " 个已知时点。" : "");
    }
  }

  public VideoContext(String source, String goal, List<VideoSegment> segments) {
    this(
        source,
        goal,
        segments,
        new Coverage(Branch.COMPLETE, Branch.COMPLETE, null, null, "legacy"));
  }

  public VideoContext forGoal(String goal) {
    return new VideoContext(source, goal, segments, coverage);
  }

  public VideoContext {
    if (source == null || source.isBlank())
      throw new IllegalArgumentException("video source is required");
    userGoal = userGoal == null ? "" : userGoal.trim();
    segments = segments == null ? List.of() : List.copyOf(segments);
    if (coverage == null)
      coverage =
          new Coverage(
              segments.stream().anyMatch(s -> !s.transcript().isBlank())
                  ? Branch.COMPLETE
                  : Branch.RETRYABLE,
              segments.stream().anyMatch(s -> !s.ocrTexts().isEmpty())
                  ? Branch.COMPLETE
                  : Branch.RETRYABLE,
              null,
              null,
              "legacy");
  }

  public record VideoSegment(
      long startMs,
      long endMs,
      String transcript,
      List<String> ocrTexts,
      List<String> evidenceFrames) {
    public VideoSegment {
      if (startMs < 0 || endMs <= startMs)
        throw new IllegalArgumentException("invalid segment range");
      transcript = transcript == null ? "" : transcript.trim();
      ocrTexts = ocrTexts == null ? List.of() : List.copyOf(ocrTexts);
      evidenceFrames = evidenceFrames == null ? List.of() : List.copyOf(evidenceFrames);
    }
  }

  public String transcriptText() {
    return segments.stream()
        .map(VideoSegment::transcript)
        .filter(text -> !text.isBlank())
        .collect(java.util.stream.Collectors.joining("\n"));
  }
}
