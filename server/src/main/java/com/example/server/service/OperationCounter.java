package com.example.server.service;

import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

public enum OperationCounter {
  DEGRADED_CONTEXTS,
  CONTEXT_REPAIRS,
  STALE_EVENTS,
  QUOTA_REFUND_ERRORS,
  ANALYSIS_REJECTIONS,
  TRANSCRIPTION_REJECTIONS,
  IMPORT_REJECTIONS,
  TRANSCRIPTION_DEFERRALS,
  IMPORT_DEFERRALS,
  REVISION_FEEDBACK_ERRORS,
  DISPATCH_ERRORS,
  DISPATCH_DEFERRALS,
  CONTENT_DEFERRALS,
  DISPATCH_SENT,
  DISPATCH_INVALID,
  RETRIES,
  DEAD_COPY_ERRORS,
  STAGE_ERRORS,
  MODEL_CALLS,
  MODEL_TOKENS,
  MODEL_EMPTY_RESPONSES,
  MODEL_MISSING_USAGE,
  MODEL_UNCONFIRMED_TIMEOUTS,
  MODEL_CHARGE_FAILURES,
  MEDIA_REJECTIONS,
  BUDGET_REJECTIONS;
  private final LongAdder count = new LongAdder();

  public void add(long value) {
    count.add(value);
  }

  public void increment() {
    count.increment();
  }

  public void appendTo(StringBuilder output) {
    String metric = "dovideo_" + name().toLowerCase(Locale.ROOT) + "_total";
    output
        .append("# TYPE ")
        .append(metric)
        .append(" counter\n")
        .append(metric)
        .append(" ")
        .append(count.sum())
        .append("\n");
  }
}
