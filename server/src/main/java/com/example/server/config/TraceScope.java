package com.example.server.config;

import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** W3C trace context. External trace IDs never serve as task keys or authorization. */
public final class TraceScope implements AutoCloseable {
  private static final Pattern VALID =
      Pattern.compile("00-(?!0{32}-)[a-f0-9]{32}-(?!0{16}-)[a-f0-9]{16}-[a-f0-9]{2}");
  private static final String KEY = "traceparent";
  private final String previous = current();
  private final String operation;
  private final long started = System.nanoTime();
  private final String parentId;

  public TraceScope(String parent, String operation) {
    this.operation = operation;
    boolean valid = parent != null && VALID.matcher(parent).matches();
    String trace = valid ? parent.substring(3, 35) : randomId();
    parentId = valid ? parent.substring(36, 52) : "root";
    MDC.put(
        KEY,
        "00-" + trace + "-" + randomId().substring(0, 16) + (valid ? parent.substring(52) : "-01"));
  }

  private static String randomId() {
    return UUID.randomUUID().toString().replace("-", "");
  }

  public static String current() {
    return MDC.get(KEY);
  }

  public static String traceId() {
    String parent = current();
    return parent == null ? null : parent.substring(3, 35);
  }

  public static Runnable wrap(Runnable action) {
    String parent = current();
    if (parent == null) return action;
    return () -> {
      try (var span = new TraceScope(parent, "executor")) {
        action.run();
      }
    };
  }

  @Override
  public void close() {
    try {
      LoggerFactory.getLogger(TraceScope.class)
          .info(
              "span operation={} traceparent={} parentSpanId={} durationMs={}",
              operation,
              current(),
              parentId,
              (System.nanoTime() - started) / 1000000);
    } finally {
      if (previous == null) MDC.remove(KEY);
      else MDC.put(KEY, previous);
    }
  }
}
