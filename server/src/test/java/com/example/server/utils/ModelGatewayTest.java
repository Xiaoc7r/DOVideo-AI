package com.example.server.utils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class ModelGatewayTest {
  private final ChatModel model = mock(ChatModel.class);
  private final AnalysisRuns runs = mock(AnalysisRuns.class);
  private final AgentTelemetry telemetry =
      new AgentTelemetry(
          mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS),
          new ObjectMapper().findAndRegisterModules(),
          runs);
  private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
  private final ModelGateway.Policy policy = new ModelGateway.Policy(20, 100, 0, 2, 4);
  private final ModelGateway gateway = new ModelGateway(model, executor, telemetry, policy);

  @BeforeEach
  void setup() {
    executor.initialize();
    telemetry.start(7L, "test");
  }

  @AfterEach
  void close() {
    telemetry.clear();
    executor.shutdown();
  }

  private ChatResponse receipt(String text, int input, int output) {
    ChatResponse reply = mock(ChatResponse.class);
    AiMessage message = mock(AiMessage.class);
    when(message.text()).thenReturn(text);
    when(reply.aiMessage()).thenReturn(message);
    when(reply.tokenUsage()).thenReturn(new TokenUsage(input, output));
    return reply;
  }

  private AiMessage call(boolean tools) {
    return gateway.complete(
        "TEST",
        "abcd",
        List.of(UserMessage.from("abcd")),
        tools
            ? List.of(ToolSpecification.builder().name("lookup").description("test").build())
            : List.of());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void emptyBillableAttemptReducesNextLimitAndChargesExactlyOnce(boolean tools) {
    var empty = receipt(" ", 20, 5);
    var success = receipt("answer", 10, 2);
    when(model.chat(any(ChatRequest.class))).thenReturn(empty, success);
    var msg = new AnalysisTaskMsg(7L, "TEST", "abc", "goal");
    msg.setRunId("run-7");
    try (var ignored = RunContext.bind(msg, 2)) {
      assertEquals("answer", call(tools).text());
      var requests = ArgumentCaptor.forClass(ChatRequest.class);
      verify(model, times(2)).chat(requests.capture());
      assertEquals(
          List.of(99, 74),
          requests.getAllValues().stream().map(r -> r.parameters().maxOutputTokens()).toList());
      assertEquals(37, telemetry.currentUsage().estimatedTokens());
      assertEquals(0.000088, telemetry.currentUsage().estimatedCost(), 1e-12);
      verify(runs).charge(eq(RunContext.current()), eq(25L), eq(0.000060));
      verify(runs).charge(eq(RunContext.current()), eq(12L), eq(0.000028));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void emptyReplyCanExhaustBudgetBeforeSecondAttempt(boolean withTrace) {
    if (!withTrace) telemetry.clear();
    var reply = receipt(null, 99, 0);
    when(model.chat(any(ChatRequest.class))).thenReturn(reply);
    assertThrows(AgentLoopService.BudgetExceededException.class, () -> call(false));
    verify(model).chat(any(ChatRequest.class));
    if (withTrace) assertEquals(99, telemetry.currentUsage().estimatedTokens());
  }

  @Test
  void failClosedWhenLeaseExpiresDuringProviderCall() {
    var reply = receipt("ok", 20, 2);
    when(model.chat(any(ChatRequest.class))).thenReturn(reply);
    var msg = new AnalysisTaskMsg(7L, "TEST", "abc", "goal");
    msg.setRunId("run-7");
    doThrow(new IllegalStateException("lost lease"))
        .when(runs)
        .charge(any(), anyLong(), anyDouble());
    try (var ignored = RunContext.bind(msg, 3)) {
      assertThrows(AgentLoopService.BudgetExceededException.class, () -> call(true));
      verify(model).chat(any(ChatRequest.class));
    }
  }

  @Test
  void nonRetriableFailureDoesNotCreateTokenUsage() {
    when(model.chat(any(ChatRequest.class))).thenThrow(new IllegalArgumentException("bad request"));
    assertThrows(IllegalArgumentException.class, () -> call(false));
    verify(model).chat(any(ChatRequest.class));
    assertEquals(0, telemetry.currentUsage().estimatedTokens());
  }

  @Test
  void deadlineCancelsTheProviderFutureWithoutInventingAReceipt() throws Exception {
    var pool = mock(ThreadPoolTaskExecutor.class);
    var future = mock(CompletableFuture.class);
    when(future.get(anyLong(), eq(TimeUnit.MILLISECONDS))).thenThrow(new TimeoutException());
    when(pool.submit(any(Callable.class))).thenReturn(future);
    var limited = new ModelGateway(model, pool, telemetry, policy);
    try (var ignored = AgentExecutionBudget.open(5000)) {
      assertThrows(
          AgentExecutionBudget.DeadlineExceededException.class,
          () -> limited.complete("DEADLINE", "abcd", List.of(UserMessage.from("abcd")), List.of()));
      verify(future).cancel(true);
      verify(pool).submit(any(Callable.class));
      assertEquals(0, telemetry.currentUsage().estimatedTokens());
    }
  }

  @Test
  void invalidPolicyRejectedBeforeProviderIsCreated() {
    assertThrows(IllegalArgumentException.class, () -> new ModelGateway.Policy(0, 100, 0, 2, 4));
    assertThrows(IllegalArgumentException.class, () -> new ModelGateway.Policy(20, 0, 0, 2, 4));
    assertThrows(IllegalArgumentException.class, () -> new ModelGateway.Policy(20, 100, 1, 0, 4));
    assertThrows(
        IllegalArgumentException.class, () -> new ModelGateway.Policy(20, 100, 1, Double.NaN, 4));
    assertThrows(IllegalArgumentException.class, () -> new ModelGateway.Policy(20, 100, 1, 2, -1));
  }
}
