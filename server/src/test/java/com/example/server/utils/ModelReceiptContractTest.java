package com.example.server.utils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.VideoContext;
import com.example.server.service.AgentTelemetry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class ModelReceiptContractTest {
  @Test
  void sdkPreservesUsageOnBlankContentAndRecomputesTheRetryLimit() throws Exception {
    var requests = new CopyOnWriteArrayList<Integer>();
    var json = new ObjectMapper().findAndRegisterModules();
    var telemetry =
        new AgentTelemetry(mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS), json, null);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var executor = new ThreadPoolTaskExecutor();
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          try (exchange) {
            requests.add(json.readTree(exchange.getRequestBody()).path("max_tokens").asInt());
            String body =
                requests.size() == 1
                    ? "   "
                    : "{\"understoodGoal\":\"example\",\"tasks\":[\"verify\"]}";
            byte[] payload =
                json.writeValueAsBytes(
                    Map.of(
                        "id",
                        "test",
                        "object",
                        "chat.completion",
                        "created",
                        1,
                        "model",
                        "fixture",
                        "usage",
                        Map.of("prompt_tokens", 80, "completion_tokens", 40, "total_tokens", 120),
                        "choices",
                        List.of(
                            Map.of(
                                "index",
                                0,
                                "finish_reason",
                                "stop",
                                "message",
                                Map.of("role", "assistant", "content", body)))));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
          }
        });
    server.start();
    executor.initialize();
    try {
      telemetry.start(7L, "goal");
      var service =
          new DeepSeekUtils(
              "fixture",
              "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
              "fixture",
              10,
              1,
              1,
              0,
              4096,
              telemetry,
              json,
              executor);
      var ctx =
          new VideoContext(
              "fixture",
              "goal",
              List.of(new VideoContext.VideoSegment(0, 5000, "example", List.of(), List.of())));
      assertEquals(List.of("verify"), service.plan(ctx).tasks());
      assertEquals(2, requests.size());
      assertEquals(240, telemetry.currentUsage().estimatedTokens());
      assertEquals(120, requests.getFirst() - requests.getLast());
    } finally {
      server.stop(0);
      executor.shutdown();
      telemetry.clear();
    }
  }
}
