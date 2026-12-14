package com.example.server.service;

import com.example.server.dto.AnalysisTaskMsg;

/** Immutable delivery identity. Never infer the publisher from the currently active row. */
public record RunContext(Long mediaId, String id, int attempt) {
  private static final ThreadLocal<RunContext> CURRENT = new ThreadLocal<>();

  public static RunContext current() {
    return CURRENT.get();
  }

  public static String idOrNull() {
    var c = current();
    return c == null ? null : c.id;
  }

  public static Scope bind(AnalysisTaskMsg msg, int attempt) {
    return bind(
        msg == null || msg.getRunId() == null
            ? null
            : new RunContext(msg.getMediaId(), msg.getRunId(), attempt));
  }

  private static Scope bind(RunContext value) {
    var previous = current();
    set(value);
    return () -> set(previous);
  }

  private static void set(RunContext value) {
    if (value == null) CURRENT.remove();
    else CURRENT.set(value);
  }

  public static Runnable wrap(Runnable work) {
    var c = current();
    return () -> {
      try (var ignored = bind(c)) {
        work.run();
      }
    };
  }

  public interface Scope extends AutoCloseable {
    void close();
  }
}
