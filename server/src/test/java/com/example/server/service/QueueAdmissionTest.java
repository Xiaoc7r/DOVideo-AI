package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.config.ThreadPoolConfig;
import com.example.server.dto.TaskStage;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;

class QueueAdmissionTest {
  @Test
  void invalidLimitsDoNotSilentlyDisableAdmission() {
    assertThrows(IllegalArgumentException.class, () -> new QueueAdmission.Limit(1, 2));
    assertThrows(IllegalArgumentException.class, () -> new QueueAdmission.Limit(1, 0));
    assertThrows(IllegalArgumentException.class, () -> new QueueAdmission.Limit(0, 0));
    assertThrows(
        IllegalArgumentException.class, () -> new ThreadPoolConfig().transcriptionExecutor(0));
  }

  @Test
  void busyTranscriberDoesNotRunQueuedCopiesOrBlockQuestions() throws Exception {
    var pools = new ThreadPoolConfig();
    var transcribe = pools.transcriptionExecutor(1);
    var interactive = pools.aiTaskExecutor();
    var hold = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    try {
      transcribe.submit(
          () -> {
            started.countDown();
            hold.await();
            return true;
          });
      assertTrue(started.await(3, TimeUnit.SECONDS));
      assertThrows(
          TaskRejectedException.class, () -> transcribe.execute(() -> fail("should not run")));
      assertEquals(0, transcribe.getQueueSize());
      assertEquals("ok", interactive.submit(() -> "ok").get(3, TimeUnit.SECONDS));
    } finally {
      hold.countDown();
      transcribe.shutdown();
      interactive.shutdown();
    }
  }

  @Test
  void lostNotificationDoesNotUndoAcceptedTranscription() {
    var gate = mock(QueueAdmission.class);
    when(gate.enqueueTranscription(8L)).thenReturn(true, false);
    var events = mock(TaskEventService.class);
    doThrow(new IllegalStateException())
        .when(events)
        .publishTranscription(eq(8L), any(), eq(TaskStage.QUEUED));
    var service =
        new TranscriptionTaskService(
            gate,
            null,
            null,
            null,
            null,
            null,
            null,
            mock(org.springframework.data.redis.core.StringRedisTemplate.class),
            events);
    assertTrue(service.queue(8L));
    assertFalse(service.queue(8L));
    verify(events).publishTranscription(eq(8L), any(), eq(TaskStage.QUEUED));
  }
}
