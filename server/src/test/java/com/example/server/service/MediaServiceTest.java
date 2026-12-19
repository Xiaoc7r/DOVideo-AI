package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.MinioUtils;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class MediaServiceTest {
  @Test
  void metadataLookupExcludesLargeTextAndStillEnforcesOwnership() {
    MediaFileMapper mapper = mock(MediaFileMapper.class);
    MediaService service =
        new MediaService(
            mock(MediaCleanup.class),
            mapper,
            mock(StringRedisTemplate.class),
            mock(MinioUtils.class),
            mock(AgentCheckpointService.class),
            mock(AgentTelemetry.class),
            mock(QdrantVectorStore.class),
            mock(VideoContextService.class));
    MediaFile owned = new MediaFile();
    owned.setId(42L);
    owned.setUserId(7L);
    when(mapper.selectOne(any()))
        .thenAnswer(
            call -> {
              com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<MediaFile> query =
                  call.getArgument(0);
              assertFalse(query.getSqlSelect().contains("transcript_text"));
              assertFalse(query.getSqlSelect().contains("ai_summary"));
              assertTrue(query.getSqlSelect().contains("user_id"));
              for (String column :
                  java.util.List.of(
                      "id",
                      "filename",
                      "file_path",
                      "status",
                      "content_hash",
                      "cover_url",
                      "upload_time")) assertTrue(query.getSqlSelect().contains(column), column);
              return owned;
            });
    assertSame(owned, service.requireOwnedMetadata(42L, 7L));
    assertThrows(SecurityException.class, () -> service.requireOwnedMetadata(42L, 8L));
    doReturn(null).when(mapper).selectOne(any());
    assertThrows(
        java.util.NoSuchElementException.class, () -> service.requireOwnedMetadata(42L, 7L));
    verify(mapper, never()).selectById(anyLong());
  }

  @Test
  void deletionStillCleansRuntimeArtifactsAfterIndependentFailures() {
    MediaFileMapper mapper = mock(MediaFileMapper.class);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    AgentTelemetry telemetry = mock(AgentTelemetry.class);
    QdrantVectorStore vectors = mock(QdrantVectorStore.class);
    VideoContextService contexts = mock(VideoContextService.class);
    MediaService service =
        new MediaService(
            mock(MediaCleanup.class),
            mapper,
            redis,
            mock(MinioUtils.class),
            checkpoints,
            telemetry,
            vectors,
            contexts);
    MediaFile media = new MediaFile();
    media.setId(42L);
    media.setUserId(7L);
    when(mapper.selectOne(any())).thenReturn(media);
    when(redis.delete(anyCollection())).thenThrow(new IllegalStateException("Redis unavailable"));
    doThrow(new IllegalStateException("frame cleanup failed"))
        .when(contexts)
        .deleteEvidenceFrames(null);
    doThrow(new IllegalStateException("telemetry unavailable")).when(telemetry).deleteTask(42L);

    when(mapper.deleteById(42L)).thenReturn(1);
    org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
    try {
      assertDoesNotThrow(() -> service.deleteOwnedMedia(42L, 7L));
      org.springframework.transaction.support.TransactionSynchronizationManager
          .getSynchronizations()
          .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
    } finally {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .clearSynchronization();
    }

    verify(mapper).deleteById(42L);
    verify(mapper, never()).selectById(anyLong());
    verify(checkpoints).deleteMedia(42L);
    verify(vectors).deleteMedia(42L);
    verify(redis).delete(anyCollection());
    verify(redis, never()).opsForValue();
  }

  @Test
  void pageUsesBoundedKeysetQueriesAndNeverCachesStaleRows() {
    var mapper = mock(MediaFileMapper.class);
    var redis = mock(StringRedisTemplate.class);
    var service =
        new MediaService(
            mock(MediaCleanup.class),
            mapper,
            redis,
            mock(MinioUtils.class),
            mock(AgentCheckpointService.class),
            mock(AgentTelemetry.class),
            mock(QdrantVectorStore.class),
            mock(VideoContextService.class));
    MediaFile row = new MediaFile();
    row.setId(17L);
    when(mapper.selectList(any()))
        .thenAnswer(
            call -> {
              com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<MediaFile> query =
                  call.getArgument(0);
              String where = query.getSqlSegment();
              assertTrue(where.contains("user_id =") && where.contains("id <"));
              assertTrue(where.contains("ORDER BY id DESC") && where.endsWith("LIMIT 24"));
              assertFalse(query.getSqlSelect().contains("transcript_text"));
              assertFalse(query.getSqlSelect().contains("ai_summary"));
              assertTrue(
                  query
                      .getSqlSelect()
                      .startsWith("/*+ INDEX(media_files idx_media_user_cursor) */ id,"));
              assertFalse(where.contains("50%_"));
              assertTrue(query.getParamNameValuePairs().containsValue("50%_"));
              assertTrue(query.getParamNameValuePairs().containsValue(7L));
              assertTrue(query.getParamNameValuePairs().containsValue(20L));
              return List.of(row);
            })
        .thenReturn(List.of());
    assertEquals(List.of(row), service.page(7L, 20L, 24, " 50%_ "));
    assertTrue(service.page(7L, 20L, 24, " 50%_ ").isEmpty());
    verifyNoInteractions(redis);
  }

  @Test
  void invalidPagingDoesNotReachTheDatabase() {
    var mapper = mock(MediaFileMapper.class);
    var service = new MediaService(null, mapper, null, null, null, null, null, null);
    assertThrows(IllegalArgumentException.class, () -> service.page(7L, null, 0, ""));
    assertThrows(IllegalArgumentException.class, () -> service.page(7L, null, 101, ""));
    assertThrows(IllegalArgumentException.class, () -> service.page(7L, null, 24, "x".repeat(256)));
    assertThrows(IllegalArgumentException.class, () -> service.page(7L, null, 24, null));
    verifyNoInteractions(mapper);
  }
}
