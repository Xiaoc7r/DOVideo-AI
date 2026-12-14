package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.config.ThreadPoolConfig;
import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.*;
import com.example.server.service.mode.*;
import com.example.server.utils.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.redisson.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.*;

class ContextRecoveryTest {
  @org.junit.jupiter.api.Test
  @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
      named = "DOVIDEO_MEDIA_IT",
      matches = "1")
  void repairedSpeechReusesSuccessfulFrames() throws Exception {
    var video = Files.createTempFile("p0-asr-", ".mp4");
    var pools = new ThreadPoolConfig();
    var asrPool = pools.asrExecutor();
    var ocrPool = pools.ocrExecutor();
    var runner = new MediaProcessRunner(2, 1, "");
    try {
      runner.ffmpeg(
          List.of(
              "-y",
              "-f",
              "lavfi",
              "-i",
              "color=c=black:s=200x140:r=4:d=3",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=440:duration=3",
              "-c:v",
              "mpeg4",
              "-c:a",
              "aac",
              video.toString()),
          null,
          Duration.ofSeconds(20));
      var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
      var store = mock(MinioUtils.class);
      var media = mock(MediaService.class);
      var events = mock(TaskEventService.class);
      var t = mock(AgentTelemetry.class);
      var provider = mock(AliyunAsrUtils.class);
      var ocr = mock(OcrUtils.class);
      var online = new AtomicBoolean(false);
      var calls = new AtomicInteger();
      when(provider.audioToText(anyString()))
          .thenAnswer(
              a -> {
                calls.incrementAndGet();
                if (!online.get()) throw new IllegalStateException("Simulated ASR outage");
                return "恢复后的模拟语音";
              });
      when(ocr.recognize(any())).thenReturn("演示标题");
      when(store.uploadLocalFile(any(), any(), any())).thenReturn("http://fixture/frame");
      when(store.readableSource(anyString())).thenReturn(video.toString());
      var asr = new SegmentedTranscriptionService(redis, "test", provider, t, runner);
      var contexts =
          new VideoContextService(
              asr, ocr, store, asrPool, ocrPool, t, new MediaWorkspaceBudget(64, 5), runner);
      var mapper = mock(MediaFileMapper.class);
      var file = new MediaFile();
      file.setId(4L);
      file.setUserId(1L);
      file.setFilePath(video.toString());
      when(mapper.selectById(4L)).thenReturn(file);
      var locks = mock(RedissonClient.class);
      var lock = mock(RLock.class);
      when(locks.getLock(anyString())).thenReturn(lock);
      when(lock.tryLock(anyLong(), any(java.util.concurrent.TimeUnit.class))).thenReturn(true);
      var cp = mock(AgentCheckpointService.class);
      var context = new AtomicReference<VideoContext>();
      doAnswer(
              i -> {
                context.set(i.getArgument(1));
                return null;
              })
          .when(cp)
          .saveContext(eq(4L), any());
      when(cp.loadContext(4L)).thenAnswer(i -> context.get());
      var loop = mock(AgentLoopService.class);
      when(loop.run(eq(4L), any(), any()))
          .thenAnswer(
              i -> {
                VideoContext c = i.getArgument(1);
                return new AgentState(
                    c.userGoal(),
                    null,
                    new AnalysisResult("sample", List.of("title"), null, null, null),
                    null,
                    1);
              });
      var ai =
          new AiService(
              mapper,
              contexts,
              null,
              loop,
              cp,
              t,
              media,
              events,
              locks,
              redis,
              new ModeRegistry(),
              null,
              new ObjectMapper());
      ai.asyncAnalyze(4L, "初次分析");
      assertEquals(VideoContext.Branch.RETRYABLE, context.get().coverage().asr());
      var version = context.get().coverage().version();
      online.set(true);
      ai.asyncAnalyze(4L, "新的目标");
      assertFalse(context.get().coverage().degraded());
      assertNotEquals(version, context.get().coverage().version());
      assertEquals("恢复后的模拟语音", context.get().transcriptText());
      assertEquals(List.of("演示标题"), context.get().segments().getFirst().ocrTexts());
      ai.asyncAnalyze(4L, "再次分析");
      verify(ocr, times(1)).recognize(any());
      assertEquals(2, calls.get());
      when(ocr.recognize(any())).thenThrow(new IllegalStateException("ocr")).thenReturn("新标题");
      var partial = contexts.build(video.toString(), "画面", null);
      assertEquals(VideoContext.Branch.RETRYABLE, partial.coverage().ocr());
      assertFalse(contexts.recover(video.toString(), "画面", null, partial).coverage().degraded());
      assertEquals(3, calls.get());
      runner.ffmpeg(
          List.of(
              "-y",
              "-f",
              "lavfi",
              "-i",
              "color=c=red:s=200x140:r=4:d=2",
              "-c:v",
              "mpeg4",
              video.toString()),
          null,
          Duration.ofSeconds(15));
      var silent = contexts.build(video.toString(), "无声视频", null);
      assertEquals(VideoContext.Branch.NO_STREAM, silent.coverage().asr());
      assertFalse(silent.coverage().degraded());
      assertEquals(3, calls.get());
    } finally {
      asrPool.shutdown();
      ocrPool.shutdown();
      runner.close();
      Files.deleteIfExists(video);
    }
  }
}
