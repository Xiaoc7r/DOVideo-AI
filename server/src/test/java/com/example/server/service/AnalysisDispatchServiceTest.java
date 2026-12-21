package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class AnalysisDispatchServiceTest {
  @Test
  void evenImmediateConsumerCompletionCannotBeFollowedByAQueuedEvent() {
    Fixture fixture = fixture();
    java.util.List<TaskStage> stages = new java.util.ArrayList<>();
    doAnswer(
            call -> {
              stages.add(call.getArgument(4));
              return null;
            })
        .when(fixture.events)
        .publishAnalysis(anyLong(), anyString(), any(), any(), any());
    doAnswer(
            call -> {
              fixture.events.publishAnalysis(
                  7L,
                  "goal",
                  AnalysisMode.GENERAL,
                  TaskStatus.completed("done"),
                  TaskStage.COMPLETED);
              return null;
            })
        .when(fixture.runs)
        .ready(any(AnalysisTaskMsg.class));
    assertEquals(
        AnalysisDispatchService.SubmissionResult.ACCEPTED,
        fixture.service.submit(media(), "goal", null));
    assertEquals(java.util.List.of(TaskStage.QUEUED, TaskStage.COMPLETED), stages);
  }

  @Test
  void failedTransactionIsVisibleAndDoesNotDispatch() {
    var fixture = fixture();
    doThrow(new IllegalStateException("DB failure"))
        .when(fixture.runs)
        .create(anyString(), any(), any(), isNull());
    assertEquals(
        AnalysisDispatchService.SubmissionResult.FAILED,
        fixture.service.submit(media(), "goal", null));
    verify(fixture.checkpoints)
        .saveStage(7L, "goal", AnalysisMode.GENERAL, TaskStage.DISPATCH_FAILED);
    verify(fixture.runs, never()).ready(any());
  }

  @Test
  void notificationFailureDoesNotPreventDispatch() {
    Fixture fixture = fixture();
    doThrow(new IllegalStateException("event transport unavailable"))
        .when(fixture.events)
        .publishAnalysis(anyLong(), anyString(), any(), any(), any());
    assertEquals(
        AnalysisDispatchService.SubmissionResult.ACCEPTED,
        fixture.service.submit(media(), "goal", null));
    verify(fixture.runs).ready(any(AnalysisTaskMsg.class));
  }

  @Test
  void fullQueueDoesNotReplaceExistingStageOrPublishFailure() {
    var f = fixture();
    var full =
        new com.example.server.exception.BusinessException(
            com.example.server.common.ErrorCode.QUEUE_FULL, "full");
    doThrow(full).when(f.runs).create(anyString(), any(), any(), isNull());
    assertSame(
        full,
        assertThrows(
            com.example.server.exception.BusinessException.class,
            () -> f.service.submit(media(), "goal", null)));
    verifyNoInteractions(f.events, f.checkpoints);
    verify(f.runs, never()).ready(any());
  }

  @Test
  void redisFeedbackFailureCannotUndoAnAcceptedRevision() {
    var f = fixture();
    var revision = mock(AgentFeedback.class);
    when(revision.normalized(AnalysisMode.REVIEW)).thenReturn(revision);
    doThrow(new IllegalStateException("redis offline")).when(f.checkpoints).saveFeedback(revision);
    assertEquals(
        AnalysisDispatchService.SubmissionResult.ACCEPTED,
        f.service.submit(media(), "goal", revision, AnalysisMode.REVIEW));
    var order = inOrder(f.runs, f.checkpoints);
    order.verify(f.runs).create(anyString(), any(), any(), isNull());
    order.verify(f.runs).ready(any());
    order.verify(f.checkpoints).saveFeedback(revision);
  }

  @Test
  void rolledBackRevisionDoesNotLeaveFeedbackOrPublishAReadyRow() {
    var f = fixture();
    doThrow(new IllegalStateException("rollback"))
        .when(f.runs)
        .create(anyString(), any(), any(), isNull());
    var revision = mock(AgentFeedback.class);
    assertEquals(
        AnalysisDispatchService.SubmissionResult.FAILED,
        f.service.submit(media(), "goal", revision));
    verify(f.checkpoints, never()).saveFeedback(any());
    verify(f.runs, never()).ready(any());
  }

  @Test
  void rejectedAdmissionRefundsOnlyItsOwnUserAndGlobalTicket() {
    for (RuntimeException rejection :
        java.util.List.of(
            new org.springframework.dao.DuplicateKeyException("duplicate"),
            new com.example.server.exception.BusinessException(
                com.example.server.common.ErrorCode.QUEUE_FULL, "full"))) {
      var f = fixture();
      doThrow(rejection).when(f.runs).create(anyString(), any(), any(), isNull());
      if (rejection instanceof org.springframework.dao.DuplicateKeyException)
        assertEquals(
            AnalysisDispatchService.SubmissionResult.DUPLICATE,
            f.service.submit(media(), "goal", null));
      else
        assertSame(
            rejection,
            assertThrows(
                com.example.server.exception.BusinessException.class,
                () -> f.service.submit(media(), "goal", null)));
      var tickets = org.mockito.ArgumentCaptor.forClass(Object[].class);
      var keys = org.mockito.ArgumentCaptor.forClass(java.util.List.class);
      verify(f.redis, times(2))
          .execute(
              any(org.springframework.data.redis.core.script.RedisScript.class),
              keys.capture(),
              tickets.capture());
      var calls = tickets.getAllValues();
      assertEquals(3, calls.getFirst().length);
      assertArrayEquals(new Object[] {calls.getFirst()[2]}, calls.getLast());
      assertEquals(
          java.util.List.of("limit:{ai}:user:1:tickets", "limit:{ai}:global:tickets"),
          keys.getValue());
    }
  }

  @Test
  void failedRefundDoesNotHideTheOriginalCapacityError() {
    var f = fixture();
    var full =
        new com.example.server.exception.BusinessException(
            com.example.server.common.ErrorCode.QUEUE_FULL, "full");
    doThrow(full).when(f.runs).create(anyString(), any(), any(), isNull());
    doReturn(1L)
        .doThrow(new IllegalStateException("redis offline"))
        .when(f.redis)
        .execute(
            any(org.springframework.data.redis.core.script.RedisScript.class),
            anyList(),
            any(Object[].class));
    assertSame(
        full,
        assertThrows(
            com.example.server.exception.BusinessException.class,
            () -> f.service.submit(media(), "goal", null)));
  }

  private Fixture fixture() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    doReturn(1L)
        .when(redis)
        .execute(
            any(org.springframework.data.redis.core.script.RedisScript.class),
            anyList(),
            any(Object[].class));
    var runs = mock(AnalysisRuns.class);
    var events = mock(TaskEventService.class);
    var checkpoints = mock(AgentCheckpointService.class);
    return new Fixture(
        new AnalysisDispatchService(
            mock(AiService.class), mock(MediaService.class), redis, runs, events, checkpoints),
        runs,
        events,
        checkpoints,
        redis);
  }

  private MediaFile media() {
    MediaFile media = new MediaFile();
    media.setId(7L);
    media.setUserId(1L);
    return media;
  }

  private record Fixture(
      AnalysisDispatchService service,
      AnalysisRuns runs,
      TaskEventService events,
      AgentCheckpointService checkpoints,
      StringRedisTemplate redis) {}

  @Test
  void identicalContentInDifferentMediaRecordsGetsIndependentTasksButSameMediaCannotOverlap() {
    var f = fixture();
    var dispatch = f.service;
    var active = new java.util.HashSet<String>();
    when(f.runs.active(anyString())).thenAnswer(c -> active.contains(c.getArgument(0)));
    doAnswer(
            c -> {
              active.add(c.getArgument(0));
              return null;
            })
        .when(f.runs)
        .create(anyString(), any(), any(), isNull());
    MediaFile first = new MediaFile();
    first.setId(7L);
    first.setUserId(1L);
    MediaFile second = new MediaFile();
    second.setId(8L);
    second.setUserId(2L);

    assertEquals(
        AnalysisDispatchService.SubmissionResult.ACCEPTED, dispatch.submit(first, "goal", null));
    assertFalse(dispatch.isActive(8L, "goal"));
    assertEquals(
        AnalysisDispatchService.SubmissionResult.ACCEPTED, dispatch.submit(second, "goal", null));
    assertEquals(
        AnalysisDispatchService.SubmissionResult.DUPLICATE, dispatch.submit(first, "goal", null));
    AgentFeedback revision = mock(AgentFeedback.class);
    assertEquals(
        AnalysisDispatchService.SubmissionResult.DUPLICATE,
        dispatch.submit(first, "goal", revision));
    assertTrue(dispatch.isActive(7L, "goal"));
    assertTrue(dispatch.isActive(8L, "goal"));
    verify(f.runs, times(2)).ready(any());
  }
}
