package com.example.server.utils;

import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.OperationCounter;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.NonRetriableException;
import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** Single retry, deadline and usage boundary for ordinary and tool-enabled model calls. */
final class ModelGateway {
  private static final int MAX_MODEL_ATTEMPTS = 3;
  private static final int MAX_CAUSE_DEPTH = 8;

  record Policy(
      long timeoutSeconds,
      long maxTokens,
      double maxCost,
      double inputPricePerMillion,
      double outputPricePerMillion) {
    Policy {
      if (timeoutSeconds < 1) {
        throw new IllegalArgumentException("模型超时时间必须大于 0");
      }
      if (!Double.isFinite(maxCost)
          || maxCost < 0
          || maxTokens < 1
          || !Double.isFinite(inputPricePerMillion)
          || !Double.isFinite(outputPricePerMillion)) throw new IllegalArgumentException("无效预算或单价");
      if (inputPricePerMillion < 0 || outputPricePerMillion < 0) {
        throw new IllegalArgumentException("模型 Token 单价不能为负数");
      }
      if (maxCost > 0 && (inputPricePerMillion == 0 || outputPricePerMillion == 0)) {
        throw new IllegalArgumentException("启用 Agent 成本预算时必须配置输入和输出 Token 单价");
      }
    }
  }

  private final ChatModel chatModel;
  private final ThreadPoolTaskExecutor modelCallExecutor;
  private final AgentTelemetry telemetry;
  private final Policy policy;
  private final long modelTimeoutMs;

  ModelGateway(
      ChatModel chatModel,
      ThreadPoolTaskExecutor executor,
      AgentTelemetry telemetry,
      Policy policy) {
    this.chatModel = chatModel;
    this.modelCallExecutor = executor;
    this.telemetry = telemetry;
    this.policy = policy;
    this.modelTimeoutMs = TimeUnit.SECONDS.toMillis(policy.timeoutSeconds());
  }

  AiMessage complete(
      String stage, String prompt, List<ChatMessage> messages, List<ToolSpecification> tools) {
    // Calls outside an Agent trace (such as automatic routing) still share one retry budget.
    var usage = telemetry.currentUsage();
    for (int attempt = 0; ; attempt++) {
      long started = System.nanoTime();
      try {
        // An earlier empty reply may still have cost tokens. Recompute even for tool retries.
        int limit =
            usage.outputLimit(
                prompt,
                policy.maxTokens(),
                policy.maxCost(),
                policy.inputPricePerMillion(),
                policy.outputPricePerMillion());
        var builder = ChatRequest.builder().maxOutputTokens(limit).messages(messages);
        if (!tools.isEmpty()) builder.toolSpecifications(tools);
        ChatResponse reply = invokeModel(builder.build());
        if (reply == null) throw new RetriableException("模型没有返回响应");
        AiMessage message = reply.aiMessage();
        String output = billableText(message, !tools.isEmpty());
        // A provider receipt belongs to this attempt, even if the body needs to be retried.
        var charge =
            telemetry.modelCall(
                stage,
                prompt,
                output,
                policy.inputPricePerMillion(),
                policy.outputPricePerMillion(),
                started,
                reply.tokenUsage());
        if (output == null || output.isBlank()) {
          usage = usage.plus(charge);
          throw new RetriableException("模型返回空响应");
        }
        return message;
      } catch (RuntimeException error) {
        AgentExecutionBudget.propagateCancellation(error);
        telemetry.incrementCurrent("modelCallFailures", 1);
        if (!isRetriableModelFailure(error)) {
          telemetry.failCurrentStage(stage, started);
          throw new IllegalArgumentException("模型请求不可重试", error);
        }
        if (attempt + 1 == MAX_MODEL_ATTEMPTS) {
          telemetry.failCurrentStage(stage, started);
          throw new IllegalStateException("模型调用达到最大重试次数", error);
        }
        waitBeforeRetry(attempt);
      }
    }
  }

  private static String billableText(AiMessage message, boolean toolsAllowed) {
    if (message == null) return "";
    if (!toolsAllowed || !message.hasToolExecutionRequests()) return message.text();
    return message.toolExecutionRequests().stream()
        .map(tool -> tool.name() + ":" + tool.arguments())
        .collect(Collectors.joining("\n"));
  }

  private ChatResponse invokeModel(ChatRequest request) {
    long remainingBudgetMs = AgentExecutionBudget.remainingMillis();
    long timeoutMs = Math.min(modelTimeoutMs, remainingBudgetMs);
    Future<ChatResponse> future;
    try {
      future = modelCallExecutor.submit(() -> chatModel.chat(request));
    } catch (RejectedExecutionException e) {
      throw new RetriableException("模型调用线程池繁忙", e);
    }
    try {
      return future.get(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      OperationCounter.MODEL_UNCONFIRMED_TIMEOUTS.increment();
      telemetry.incrementCurrent("modelTimeoutsWithoutReceipt", 1);
      if (remainingBudgetMs <= modelTimeoutMs) {
        throw new AgentExecutionBudget.DeadlineExceededException("模型调用超过 Agent 剩余时间预算");
      }
      throw new RetriableException("模型调用超时", e);
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new IllegalStateException("模型调用被中断", e);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException runtimeException) throw runtimeException;
      throw new IllegalStateException("模型调用失败", cause);
    }
  }

  private boolean isRetriableModelFailure(Throwable error) {
    Throwable current = error;
    for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (current instanceof NonRetriableException) return false;
      if (current instanceof RetriableException) return true;
      if (current instanceof HttpException httpException) {
        int status = httpException.statusCode();
        return status == 408 || status == 429 || status >= 500;
      }
      if (current.getCause() == current) break;
      current = current.getCause();
    }
    return false;
  }

  private void waitBeforeRetry(int attempt) {
    try {
      long wait = 1000L << attempt;
      if (AgentExecutionBudget.remainingMillis() <= wait)
        throw new AgentExecutionBudget.DeadlineExceededException("剩余时间不足以重试");
      Thread.sleep(wait);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("模型重试被中断", e);
    }
  }
}
