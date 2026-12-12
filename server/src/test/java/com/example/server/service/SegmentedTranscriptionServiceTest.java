package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.utils.AliyunAsrUtils;
import com.example.server.utils.MediaProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SegmentedTranscriptionServiceTest {
  @TempDir Path directory;

  @Test
  void numericFileOrderAndOriginalIndexesPreserveLongAndSparseAudioTimelines() throws Exception {
    for (String file :
        List.of("audio_1000.mp3", "audio_099.mp3", "audio_100.mp3", "audio_101.mp3", "notes.txt")) {
      Files.writeString(directory.resolve(file), "audio");
    }
    AliyunAsrUtils asr = mock(AliyunAsrUtils.class);
    when(asr.audioToText(anyString()))
        .thenAnswer(call -> Path.of(call.getArgument(0, String.class)).getFileName().toString());
    var service =
        new SegmentedTranscriptionService(
            mock(org.springframework.data.redis.core.StringRedisTemplate.class),
            "test",
            asr,
            mock(AgentTelemetry.class),
            mock(MediaProcessRunner.class));
    var result = service.transcribe("source", directory, null);
    assertEquals(
        List.of(99 * 60_000L, 100 * 60_000L, 101 * 60_000L, 1000 * 60_000L),
        result.stream().map(part -> part.startMs()).toList());
    assertEquals(
        List.of("audio_099.mp3", "audio_100.mp3", "audio_101.mp3", "audio_1000.mp3"),
        result.stream().map(part -> part.text()).toList());
    verify(asr, times(4)).audioToText(anyString());
  }

  @Test
  void retryOnlyRecognizesMissingAudio() throws Exception {
    Files.writeString(directory.resolve("audio_000.mp3"), "audio 0");
    Files.writeString(directory.resolve("audio_001.mp3"), "audio 1");
    var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
    org.springframework.data.redis.core.HashOperations<String, Object, Object> hashes =
        mock(org.springframework.data.redis.core.HashOperations.class);
    when(redis.opsForHash()).thenReturn(hashes);
    java.util.Map<Object, Object> cache = new java.util.HashMap<>();
    doAnswer(
            c -> {
              cache.put(c.getArgument(1), c.getArgument(2));
              return null;
            })
        .when(hashes)
        .put(any(), any(), any());
    when(hashes.get(any(), any())).thenAnswer(c -> cache.get(c.getArgument(1)));
    var asr = mock(AliyunAsrUtils.class);
    when(asr.audioToText(endsWith("000.mp3"))).thenReturn("第一分钟");
    when(asr.audioToText(endsWith("001.mp3")))
        .thenThrow(new IllegalStateException("retry"))
        .thenReturn("第二分钟");
    var svc =
        new SegmentedTranscriptionService(
            redis, "test", asr, mock(AgentTelemetry.class), mock(MediaProcessRunner.class));
    var partial =
        assertThrows(
            SegmentedTranscriptionService.IncompleteTranscript.class,
            () -> svc.transcribe("video?signature=1", directory, null));
    assertEquals(List.of(1L), partial.missing());
    assertEquals(2, svc.transcribe("video?signature=2", directory, null).size());
    verify(asr, times(1)).audioToText(endsWith("000.mp3"));
    verify(asr, times(2)).audioToText(endsWith("001.mp3"));
    verify(redis).delete(anyString());
  }

  @Test
  void twoSecondTailHasAnExactGap() throws Exception {
    Files.writeString(directory.resolve("audio_000.mp3"), "audio 0");
    Files.writeString(directory.resolve("audio_001.mp3"), "audio 1");
    var asr = mock(AliyunAsrUtils.class);
    when(asr.audioToText(endsWith("000.mp3"))).thenReturn("第一分钟");
    when(asr.audioToText(endsWith("001.mp3"))).thenThrow(new IllegalStateException("offline"));
    var svc =
        new SegmentedTranscriptionService(
            mock(org.springframework.data.redis.core.StringRedisTemplate.class),
            "test",
            asr,
            mock(AgentTelemetry.class),
            mock(MediaProcessRunner.class));
    var error =
        assertThrows(
            SegmentedTranscriptionService.IncompleteTranscript.class,
            () -> svc.transcribe("video", directory, null));
    assertTrue(error.display(62000).contains("60–62 秒"));
    assertTrue(error.display(62000).contains("第一分钟"));
  }
}
