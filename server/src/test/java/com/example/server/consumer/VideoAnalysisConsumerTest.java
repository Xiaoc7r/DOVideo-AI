package com.example.server.consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.service.*;
import com.example.server.utils.AnalysisTaskKeys;
import java.util.List;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class VideoAnalysisConsumerTest {
  @Test
  void workerConcurrencyIsBoundedBeforeStartingTheBrokerConsumer() {
    org.apache.rocketmq.client.consumer.DefaultMQPushConsumer brokerConsumer =
        mock(org.apache.rocketmq.client.consumer.DefaultMQPushConsumer.class);
    consumer.prepareStart(brokerConsumer);
    verify(brokerConsumer).setConsumeThreadMin(2);
    verify(brokerConsumer).setConsumeThreadMax(2);
    verify(brokerConsumer).setPullBatchSize(2);
    verify(brokerConsumer).setPullThresholdForQueue(4);
  }

  private final AiService ai = mock(AiService.class);
  private final AnalysisRuns runs = mock(AnalysisRuns.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
  private final MediaService media = mock(MediaService.class);
  private final TaskEventService events = mock(TaskEventService.class);
  private final RocketMQTemplate mq = mock(RocketMQTemplate.class);
  private final RLock lock = mock(RLock.class);
  private final RedissonClient redisson = mock(RedissonClient.class);
  private final ValueOperations<String, String> values = mock(ValueOperations.class);
  private VideoAnalysisConsumer consumer;

  @BeforeEach
  void setUp() {
    when(redisson.getLock(anyString())).thenReturn(lock);
    when(lock.tryLock()).thenReturn(true);
    when(lock.isHeldByCurrentThread()).thenReturn(true);
    when(redis.opsForValue()).thenReturn(values);
    when(values.increment(anyString())).thenReturn(1L);
    consumer =
        new VideoAnalysisConsumer(
            runs, ai, redisson, redis, checkpoints, mq, failures, media, events, "dead-letter", 2);
  }

  @Test
  void mediaDeadlineFinishesRunWithoutRequestingRedelivery() {
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "media-7", "goal");
    msg.setRunId("run-7");
    when(runs.begin(anyString(), eq("run-7"))).thenReturn(1);
    when(media.exists(7L)).thenReturn(true);
    doThrow(new AgentExecutionBudget.DeadlineExceededException("expired"))
        .when(ai)
        .asyncAnalyze(7L, "goal", AnalysisMode.GENERAL);

    when(failures.recordAndFinish(
            eq(msg),
            eq(1L),
            isA(AgentExecutionBudget.DeadlineExceededException.class),
            eq(false),
            any(Runnable.class)))
        .thenAnswer(
            call -> {
              call.getArgument(4, Runnable.class).run();
              return true;
            });
    assertDoesNotThrow(() -> consumer.onMessage(msg));

    verify(checkpoints).saveStage(7L, "goal", AnalysisMode.GENERAL, TaskStage.BUDGET_EXHAUSTED);
    verify(failures)
        .recordAndFinish(
            eq(msg),
            eq(1L),
            isA(AgentExecutionBudget.DeadlineExceededException.class),
            eq(false),
            any(Runnable.class));
    verify(runs, never()).finish(anyString());
    verify(events)
        .publishAnalysis(
            eq(7L),
            eq("goal"),
            eq(AnalysisMode.GENERAL),
            argThat(status -> status.state() == TaskStatus.State.FAILED),
            eq(TaskStage.BUDGET_EXHAUSTED));
    verify(lock).unlock();
    verifyNoInteractions(mq);
  }

  @Test
  void distinctMediaWaitsForSharedContentThenReceivesItsOwnResult() throws Exception {
    String hash = "a".repeat(32);
    String digest = AnalysisTaskKeys.goalDigest("goal");
    RLock contentLock = mock(RLock.class);
    when(redisson.getLock(AnalysisTaskKeys.lock(hash, digest))).thenReturn(contentLock);
    when(contentLock.isHeldByCurrentThread()).thenReturn(true);
    when(media.exists(7L)).thenReturn(true);
    AgentState result =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("shared", List.of("done"), List.of(), List.of(), List.of()),
            null,
            1);
    when(contentLock.tryLock(30000, java.util.concurrent.TimeUnit.MILLISECONDS)).thenReturn(true);
    when(values.get(AnalysisTaskKeys.completed(hash, digest))).thenReturn("6");
    when(checkpoints.loadResult(7L, "goal", AnalysisMode.GENERAL)).thenReturn(result);
    consumer.onMessage(new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, hash, "goal"));
    var ordered = inOrder(contentLock, ai);
    ordered.verify(contentLock).tryLock(30000, java.util.concurrent.TimeUnit.MILLISECONDS);
    ordered.verify(ai).asyncAnalyze(7L, "goal", AnalysisMode.GENERAL);
    verify(ai, never()).reuseResult(anyLong(), anyLong(), any(), any());
    verify(values).increment(AnalysisTaskKeys.attempts("media-7", digest));
    verify(contentLock).unlock();
    verify(lock).unlock();
  }

  @Test
  void interruptionWhileWaitingRetainsTaskForRetryAndReleasesOnlyOwnedLocks() throws Exception {
    String hash = "a".repeat(32);
    RLock contentLock = mock(RLock.class);
    when(redisson.getLock(AnalysisTaskKeys.lock(hash, AnalysisTaskKeys.goalDigest("goal"))))
        .thenReturn(contentLock);
    when(media.exists(7L)).thenReturn(true);
    doThrow(new InterruptedException())
        .when(contentLock)
        .tryLock(30000, java.util.concurrent.TimeUnit.MILLISECONDS);
    try {
      assertThrows(
          IllegalStateException.class,
          () ->
              consumer.onMessage(
                  new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, hash, "goal")));
      assertTrue(Thread.currentThread().isInterrupted());
      verify(redis, never()).delete(anyCollection());
      verify(lock).unlock();
      verify(contentLock, never()).unlock();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void releasesWatchdogLockEvenWhenRedisCleanupFails() {
    when(redis.delete(anyCollection())).thenThrow(new IllegalStateException("Redis unavailable"));
    assertDoesNotThrow(
        () ->
            consumer.onMessage(
                new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "hash", "goal")));
    verify(lock).unlock();
  }

  @Test
  void completedRevisionRedeliveryPublishesSavedResultWithoutRerunning() {
    when(media.exists(7L)).thenReturn(true);
    AgentState result =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("result", List.of("done"), List.of(), List.of(), List.of()),
            null,
            1);
    when(checkpoints.loadResult(7L, "goal", AnalysisMode.GENERAL)).thenReturn(result);
    assertDoesNotThrow(
        () ->
            consumer.onMessage(
                new AnalysisTaskMsg(7L, AnalysisTaskMsg.REVISE_ANALYSIS, "hash", "goal")));
    verify(events)
        .publishAnalysis(
            eq(7L),
            eq("goal"),
            eq(AnalysisMode.GENERAL),
            argThat(status -> status.state() == TaskStatus.State.COMPLETED),
            eq(TaskStage.COMPLETED));
    verify(ai, never()).asyncAnalyze(anyLong(), anyString(), any());
    verifyNoInteractions(mq);
    verify(lock).unlock();
  }

  @Test
  void revisionWithoutMarkerOrResultStillRetriesInsteadOfReportingSuccess() {
    when(media.exists(7L)).thenReturn(true);
    assertThrows(
        IllegalStateException.class,
        () ->
            consumer.onMessage(
                new AnalysisTaskMsg(7L, AnalysisTaskMsg.REVISE_ANALYSIS, "hash", "goal")));
    verify(events, never())
        .publishAnalysis(
            anyLong(),
            anyString(),
            any(),
            argThat(status -> status.state() == TaskStatus.State.COMPLETED),
            any());
    verify(lock).unlock();
  }

  private final FailedAnalysisTaskService failures = mock(FailedAnalysisTaskService.class);

  @Test
  void retainsRunWhenFailureLedgerIsUnavailable() {
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "media-7", "goal");
    msg.setRunId("run");
    when(media.exists(7L)).thenReturn(true);
    when(runs.begin(anyString(), eq("run"))).thenReturn(3);
    when(failures.recordAndFinish(eq(msg), eq(3L), any(), eq(false), any()))
        .thenThrow(new IllegalStateException("ledger"));
    assertThrows(IllegalStateException.class, () -> consumer.onMessage(msg));
    verify(runs, never()).finish(anyString());
    verifyNoInteractions(mq);
    verify(lock).unlock();
  }

  @Test
  void staleRunDoesNotTouchMediaOrSpendBudget() {
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "media-7", "goal");
    msg.setRunId("prior");
    consumer.onMessage(msg);
    verifyNoInteractions(media, ai, events);
    verify(runs, never()).finish(anyString());
    verify(lock).unlock();
  }

  @Test
  void expiredAnalysisSkipsContentLockAndNeverRequeues() throws Exception {
    var hash = "b".repeat(32);
    var content = mock(RLock.class);
    when(redisson.getLock(AnalysisTaskKeys.lock(hash, AnalysisTaskKeys.goalDigest("goal"))))
        .thenReturn(content);
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, hash, "goal");
    msg.setRunId("expired");
    msg.setDeadlineEpochMs(1);
    when(media.exists(7L)).thenReturn(true);
    when(runs.begin(anyString(), eq("expired"))).thenReturn(1);
    assertDoesNotThrow(() -> consumer.onMessage(msg));
    verifyNoInteractions(content, ai, mq);
    verify(failures)
        .recordAndFinish(
            eq(msg),
            eq(1L),
            isA(AgentExecutionBudget.DeadlineExceededException.class),
            eq(false),
            any());
    verify(lock).unlock();
  }

  @Test
  void sharedContentDoesNotBlockOrConsumeDurableAttempt() throws Exception {
    var hash = "c".repeat(32);
    var content = mock(RLock.class);
    when(redisson.getLock(AnalysisTaskKeys.lock(hash, AnalysisTaskKeys.goalDigest("goal"))))
        .thenReturn(content);
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, hash, "goal");
    msg.setRunId("bounded");
    msg.setDeadlineEpochMs(System.currentTimeMillis() + 5000);
    assertDoesNotThrow(() -> consumer.onMessage(msg));
    verify(content).tryLock();
    verifyNoMoreInteractions(content);
    verify(runs).deferForContent(anyString(), eq("bounded"));
    verifyNoMoreInteractions(runs);
    verifyNoInteractions(ai, mq, media, failures);
    verify(lock).unlock();
  }

  @Test
  void legacySharedLockWaitStillRespectsDeadline() throws Exception {
    var hash = "c".repeat(32);
    var content = mock(RLock.class);
    when(redisson.getLock(AnalysisTaskKeys.lock(hash, AnalysisTaskKeys.goalDigest("goal"))))
        .thenReturn(content);
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, hash, "goal");
    when(media.exists(7L)).thenReturn(true);
    msg.setDeadlineEpochMs(System.currentTimeMillis() + 5000);
    assertDoesNotThrow(() -> consumer.onMessage(msg));
    verify(content)
        .tryLock(
            longThat(ms -> ms > 0 && ms <= 5000), eq(java.util.concurrent.TimeUnit.MILLISECONDS));
    verify(failures)
        .recordAndFinish(
            eq(msg),
            eq(1L),
            isA(AgentExecutionBudget.DeadlineExceededException.class),
            eq(false),
            any());
    verifyNoInteractions(ai, mq);
    verify(lock).unlock();
  }
}
