package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.mode.ModeRegistry;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;

class AiServicePersistenceTest {
  @Test
  void contextLockWaitRespectsDeadlineAndPropagatesExpiryToConsumer() throws Exception {
    var mapper = mock(MediaFileMapper.class);
    var file = new MediaFile();
    file.setId(7L);
    when(mapper.selectById(7L)).thenReturn(file);
    var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
    when(redis.opsForValue().get(anyString())).thenReturn(null);
    var redisson = mock(RedissonClient.class);
    var lock = mock(RLock.class);
    when(redisson.getLock(anyString())).thenReturn(lock);
    when(lock.tryLock(250, TimeUnit.MILLISECONDS)).thenReturn(true);
    when(lock.isHeldByCurrentThread()).thenReturn(true);
    var contexts = mock(VideoContextService.class);
    var service =
        new AiService(
            mapper,
            contexts,
            mock(LongVideoContextService.class),
            mock(AgentLoopService.class),
            mock(AgentCheckpointService.class),
            mock(AgentTelemetry.class),
            mock(MediaService.class),
            mock(TaskEventService.class),
            redisson,
            redis,
            mock(ModeRegistry.class),
            mock(DeepSeekUtils.class),
            new ObjectMapper());
    try (var budget = mockStatic(AgentExecutionBudget.class, CALLS_REAL_METHODS)) {
      budget
          .when(AgentExecutionBudget::remainingMillis)
          .thenReturn(250L)
          .thenThrow(new AgentExecutionBudget.DeadlineExceededException("expired"));
      assertThrows(
          AgentExecutionBudget.DeadlineExceededException.class,
          () -> service.asyncAnalyze(7L, "goal"));
    }
    verify(lock).tryLock(250, TimeUnit.MILLISECONDS);
    verify(lock).unlock();
    verifyNoInteractions(contexts);
  }

  @Test
  void deletedMediaCannotCreateFailureCheckpointsButStillReleasesItsTrace() {
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    AgentTelemetry telemetry = mock(AgentTelemetry.class);
    when(telemetry.start(7L, "goal", AnalysisMode.GENERAL)).thenReturn("trace");
    AiService service =
        new AiService(
            mock(MediaFileMapper.class),
            mock(VideoContextService.class),
            mock(LongVideoContextService.class),
            mock(AgentLoopService.class),
            checkpoints,
            telemetry,
            mock(MediaService.class),
            mock(TaskEventService.class),
            mock(RedissonClient.class),
            mock(StringRedisTemplate.class),
            mock(ModeRegistry.class),
            mock(DeepSeekUtils.class),
            new ObjectMapper());
    assertThrows(IllegalStateException.class, () -> service.asyncAnalyze(7L, "goal"));
    verifyNoInteractions(checkpoints);
    verify(telemetry).flush("trace");
    verify(telemetry).clear();
  }

  @Test
  void failedInitialDatabaseReadStillFlushesAndClearsTheBoundTrace() {
    MediaFileMapper mapper = mock(MediaFileMapper.class);
    when(mapper.selectById(7L)).thenThrow(new IllegalStateException("DB unavailable"));
    AgentTelemetry telemetry = mock(AgentTelemetry.class);
    when(telemetry.start(7L, "goal", AnalysisMode.GENERAL)).thenReturn("trace");
    AiService service =
        new AiService(
            mapper,
            mock(VideoContextService.class),
            mock(LongVideoContextService.class),
            mock(AgentLoopService.class),
            mock(AgentCheckpointService.class),
            telemetry,
            mock(MediaService.class),
            mock(TaskEventService.class),
            mock(RedissonClient.class),
            mock(StringRedisTemplate.class),
            mock(ModeRegistry.class),
            mock(DeepSeekUtils.class),
            new ObjectMapper());
    assertThrows(IllegalStateException.class, () -> service.asyncAnalyze(7L, "goal"));
    verify(telemetry).flush("trace");
    verify(telemetry).clear();
  }

  @Test
  void replayingOwnResultPreservesTheOriginalEvidenceFrameReferences() {
    MediaFileMapper mapper = mock(MediaFileMapper.class);
    MediaFile media = new MediaFile();
    media.setId(7L);
    media.setFilePath("source");
    when(mapper.selectById(7L)).thenReturn(media);
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    VideoContext context =
        new VideoContext(
            "source",
            "",
            List.of(
                new VideoContext.VideoSegment(
                    0, 1000, "transcript", List.of(), List.of("frames/original.jpg"))));
    when(checkpoints.loadContext(7L)).thenReturn(context);
    AiService service =
        new AiService(
            mapper,
            mock(VideoContextService.class),
            mock(LongVideoContextService.class),
            mock(AgentLoopService.class),
            checkpoints,
            mock(AgentTelemetry.class),
            mock(MediaService.class),
            mock(TaskEventService.class),
            mock(RedissonClient.class),
            mock(StringRedisTemplate.class),
            mock(ModeRegistry.class),
            mock(DeepSeekUtils.class),
            new ObjectMapper());
    AgentState result =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()),
            null,
            1);

    assertTrue(service.reuseResult(7L, 7L, result, AnalysisMode.GENERAL));
    verify(checkpoints, never()).saveContext(anyLong(), any(VideoContext.class));
    assertFalse(service.reuseResult(7L, 8L, result, AnalysisMode.GENERAL));
    when(checkpoints.loadContext(8L)).thenReturn(context);
    assertTrue(service.reuseResult(7L, 8L, result, AnalysisMode.GENERAL));
    verify(checkpoints, never()).saveContext(anyLong(), any(VideoContext.class));
    when(checkpoints.loadContext(7L)).thenReturn(null);
    assertTrue(service.reuseResult(7L, 8L, result, AnalysisMode.GENERAL));
    verify(checkpoints)
        .saveContext(
            eq(7L),
            argThat(
                reused ->
                    reused
                        .segments()
                        .getFirst()
                        .evidenceFrames()
                        .equals(List.of("source#timestampMs=0"))));
  }

  @Test
  void savesSummarySeparatelyAndOnlyFillsMissingTranscript() {
    MediaFileMapper mapper = mock(MediaFileMapper.class);
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    AgentLoopService loop = mock(AgentLoopService.class);
    MediaFile oldSnapshot = new MediaFile();
    oldSnapshot.setId(7L);
    oldSnapshot.setUserId(3L);
    oldSnapshot.setFilename("original.mp4");
    oldSnapshot.setTranscriptText("stale transcript");
    when(mapper.selectById(7L)).thenReturn(oldSnapshot);
    VideoContext context =
        new VideoContext(
            "source",
            "goal",
            List.of(
                new VideoContext.VideoSegment(
                    0, 1000, "context transcript", List.of(), List.of())));
    when(checkpoints.loadContext(7L)).thenReturn(context);
    AgentState result =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()),
            null,
            1);
    when(loop.run(eq(7L), any(VideoContext.class), any())).thenReturn(result);
    AiService service =
        new AiService(
            mapper,
            mock(VideoContextService.class),
            mock(LongVideoContextService.class),
            loop,
            checkpoints,
            mock(AgentTelemetry.class),
            mock(MediaService.class),
            mock(TaskEventService.class),
            mock(RedissonClient.class),
            mock(StringRedisTemplate.class),
            mock(ModeRegistry.class),
            mock(DeepSeekUtils.class),
            new ObjectMapper());

    service.asyncAnalyze(7L, "goal", AnalysisMode.GENERAL);

    ArgumentCaptor<MediaFile> summary = ArgumentCaptor.forClass(MediaFile.class);
    verify(mapper).updateById(summary.capture());
    assertEquals(result.result().toMarkdown(), summary.getValue().getAiSummary());
    assertNull(summary.getValue().getTranscriptText());
    assertNull(summary.getValue().getFilename());
    ArgumentCaptor<MediaFile> transcript = ArgumentCaptor.forClass(MediaFile.class);
    ArgumentCaptor<Wrapper<MediaFile>> condition = ArgumentCaptor.forClass(Wrapper.class);
    verify(mapper).update(transcript.capture(), condition.capture());
    assertTrue(transcript.getValue().getTranscriptText().contains("context transcript"));
    assertTrue(condition.getValue().getSqlSegment().contains("transcript_text IS NULL"));
    assertTrue(condition.getValue().getSqlSegment().contains("id ="));
  }
}
