package com.example.server.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class MediaService {

  private static final Logger log = LoggerFactory.getLogger(MediaService.class);

  private final MediaFileMapper mediaFileMapper;
  private final StringRedisTemplate redisTemplate;
  private final MinioUtils minioUtils;
  private final ObjectMapper objectMapper;
  private final AgentCheckpointService checkpointService;
  private final AgentTelemetry telemetry;
  private final QdrantVectorStore vectorStore;
  private final VideoContextService videoContextService;

  private static final String MEDIA_MD5_KEY_PREFIX = "media:md5:";
  private static final Set<String> VIDEO_SUFFIXES =
      Set.of(".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v");

  private final MediaCleanup cleanup;

  public MediaService(
      MediaCleanup cleanup,
      MediaFileMapper mediaFileMapper,
      StringRedisTemplate redisTemplate,
      MinioUtils minioUtils,
      ObjectMapper objectMapper,
      AgentCheckpointService checkpointService,
      AgentTelemetry telemetry,
      QdrantVectorStore vectorStore,
      VideoContextService videoContextService) {
    this.cleanup = cleanup;
    this.mediaFileMapper = mediaFileMapper;
    this.redisTemplate = redisTemplate;
    this.minioUtils = minioUtils;
    this.objectMapper = objectMapper;
    this.checkpointService = checkpointService;
    this.telemetry = telemetry;
    this.vectorStore = vectorStore;
    this.videoContextService = videoContextService;
  }

  public String calculateMd5(MultipartFile file) throws IOException {
    try (InputStream inputStream = file.getInputStream()) {
      return calculateMd5(inputStream);
    }
  }

  public String calculateMd5(File file) throws IOException {
    try (InputStream inputStream = Files.newInputStream(file.toPath())) {
      return calculateMd5(inputStream);
    }
  }

  public void rememberContentHash(Long mediaId, String md5) {
    if (mediaId == null || md5 == null || md5.isBlank()) return;
    try {
      redisTemplate.opsForValue().set(MEDIA_MD5_KEY_PREFIX + mediaId, md5);
    } catch (RuntimeException e) {
      log.warn("media_hash_cache_write_failed mediaId={}", mediaId, e);
    }
  }

  public MediaFile saveUploadedMedia(String filename, String fileUrl, Long userId, String md5) {
    MediaFile mediaFile = new MediaFile();
    mediaFile.setFilename(normalizeVideoFilename(filename));
    mediaFile.setFilePath(fileUrl);
    mediaFile.setStatus("COMPLETED");
    mediaFile.setUploadTime(LocalDateTime.now());
    mediaFile.setUserId(userId);
    mediaFile.setContentHash(md5);
    try {
      mediaFileMapper.insert(mediaFile);
      rememberContentHash(mediaFile.getId(), md5);
      invalidateUserList(userId);
      return mediaFile;
    } catch (RuntimeException e) {
      removeUploadedObject(fileUrl, e);
      throw e;
    }
  }

  public List<MediaFile> listByUser(Long userId) {
    String cacheKey = null;
    try {
      cacheKey = currentListCacheKey(userId);
      String cached = cacheKey == null ? null : redisTemplate.opsForValue().get(cacheKey);
      if (cached != null) {
        return objectMapper.readValue(cached, new TypeReference<List<MediaFile>>() {});
      }
    } catch (Exception e) {
      log.warn("media_list_cache_read_failed userId={}", userId, e);
    }

    QueryWrapper<MediaFile> query = new QueryWrapper<>();
    List<MediaFile> mediaFiles =
        mediaFileMapper.selectList(
            query
                .select("id", "filename", "status", "cover_url", "upload_time")
                .eq("user_id", userId)
                .orderByDesc("id"));
    try {
      // Keep the generation captured before the DB query. A concurrent mutation
      // moves future readers to a new key even if this old query finishes later.
      if (cacheKey != null)
        redisTemplate
            .opsForValue()
            .set(cacheKey, objectMapper.writeValueAsString(mediaFiles), 30, TimeUnit.MINUTES);
    } catch (Exception e) {
      log.warn("media_list_cache_write_failed userId={}", userId, e);
    }
    return mediaFiles;
  }

  public String contentHash(Long mediaId) {
    try {
      String cached = redisTemplate.opsForValue().get(MEDIA_MD5_KEY_PREFIX + mediaId);
      if (cached != null && !cached.isBlank()) return cached;
    } catch (RuntimeException e) {
      log.warn("media_hash_cache_read_failed mediaId={}", mediaId, e);
    }

    MediaFile mediaFile =
        mediaFileMapper.selectOne(
            new QueryWrapper<MediaFile>().select("content_hash").eq("id", mediaId));
    String persisted = mediaFile == null ? null : mediaFile.getContentHash();
    rememberContentHash(mediaId, persisted);
    return persisted;
  }

  @org.springframework.transaction.annotation.Transactional
  public void deleteOwnedMedia(Long mediaId, Long userId) {
    MediaFile mediaFile = requireOwnedMetadata(mediaId, userId);
    if (mediaFileMapper.deleteById(mediaId) != 1) return;
    cleanup.enqueue(mediaId, mediaFile.getFilePath(), checkpointService.loadContext(mediaId));
    org.springframework.transaction.support.TransactionSynchronizationManager
        .registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization() {
              @Override
              public void afterCommit() {
                purgeRuntimeArtifacts(mediaId);
                invalidateUserList(userId);
              }
            });
  }

  public boolean exists(Long mediaId) {
    return mediaId != null
        && mediaFileMapper.exists(new QueryWrapper<MediaFile>().eq("id", mediaId));
  }

  public void purgeRuntimeArtifacts(Long mediaId) {
    VideoContext context = null;
    try {
      context = checkpointService.loadContext(mediaId);
    } catch (RuntimeException e) {
      log.warn("media_evidence_manifest_read_failed mediaId={}", mediaId, e);
    }
    VideoContext evidenceContext = context;
    cleanupArtifact(
        mediaId,
        "evidence_frames",
        () -> videoContextService.deleteEvidenceFrames(evidenceContext));
    cleanupArtifact(
        mediaId,
        "redis",
        () ->
            redisTemplate.delete(
                List.of(
                    MEDIA_MD5_KEY_PREFIX + mediaId,
                    "transcription:active:" + mediaId,
                    "transcription:state:" + mediaId,
                    "transcription:state:" + mediaId + ":partial")));
    cleanupArtifact(mediaId, "checkpoints", () -> checkpointService.deleteMedia(mediaId));
    cleanupArtifact(mediaId, "telemetry", () -> telemetry.deleteTask(mediaId));
    cleanupArtifact(mediaId, "vectors", () -> vectorStore.deleteMedia(mediaId));
  }

  private void cleanupArtifact(Long mediaId, String artifact, Runnable cleanup) {
    try {
      cleanup.run();
    } catch (RuntimeException e) {
      log.warn("media_runtime_cleanup_failed mediaId={} artifact={}", mediaId, artifact, e);
    }
  }

  public void invalidateUserList(Long userId) {
    if (userId == null) return;
    try {
      String generationKey = userListKey(userId) + ":generation";
      String previous = redisTemplate.opsForValue().get(generationKey);
      redisTemplate.opsForValue().set(generationKey, UUID.randomUUID().toString());
      if (previous != null) redisTemplate.delete(userListKey(userId) + ":" + previous);
    } catch (RuntimeException e) {
      log.warn("media_list_cache_invalidation_failed userId={}", userId, e);
    }
  }

  public String readableSource(String source) {
    return minioUtils.readableSource(source);
  }

  public String normalizeVideoFilename(String filename) {
    if (filename == null || filename.isBlank()) {
      throw new IllegalArgumentException("视频文件名不能为空");
    }
    String normalized = filename.replace('\\', '/');
    normalized = normalized.substring(normalized.lastIndexOf('/') + 1).trim();
    if (normalized.isBlank() || normalized.length() > 255) {
      throw new IllegalArgumentException("视频文件名无效或过长");
    }
    String suffix = fileSuffix(normalized).toLowerCase(java.util.Locale.ROOT);
    if (!VIDEO_SUFFIXES.contains(suffix)) {
      throw new IllegalArgumentException("仅支持 MP4、MOV、MKV、AVI、WEBM 和 M4V 视频");
    }
    return normalized;
  }

  public MediaFile requireOwnedMedia(Long mediaId, Long userId) {
    return checkOwner(mediaFileMapper.selectById(mediaId), userId);
  }

  // Keep playback and upload receipts independent of the two potentially large text fields.
  public MediaFile requireOwnedMetadata(Long mediaId, Long userId) {
    return checkOwner(
        mediaFileMapper.selectOne(
            new QueryWrapper<MediaFile>()
                .select(
                    "id",
                    "user_id",
                    "filename",
                    "file_path",
                    "content_hash",
                    "status",
                    "cover_url",
                    "upload_time")
                .eq("id", mediaId)),
        userId);
  }

  private MediaFile checkOwner(MediaFile mediaFile, Long userId) {
    if (mediaFile == null) throw new NoSuchElementException("文件不存在");
    if (!Objects.equals(mediaFile.getUserId(), userId)) {
      throw new SecurityException("无权访问该文件");
    }
    return mediaFile;
  }

  private String calculateMd5(InputStream inputStream) throws IOException {
    MessageDigest digest = md5Digest();
    byte[] buffer = new byte[8192];
    int read;
    while ((read = inputStream.read(buffer)) != -1) {
      digest.update(buffer, 0, read);
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private MessageDigest md5Digest() {
    try {
      return MessageDigest.getInstance("MD5");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("MD5 is not available", e);
    }
  }

  private String userListKey(Long userId) {
    return "media:list:v3:user:" + userId;
  }

  private String currentListCacheKey(Long userId) {
    String generationKey = userListKey(userId) + ":generation";
    String generation = redisTemplate.opsForValue().get(generationKey);
    if (generation == null) {
      String fresh = UUID.randomUUID().toString();
      generation =
          Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(generationKey, fresh))
              ? fresh
              : redisTemplate.opsForValue().get(generationKey);
    }
    return generation == null ? null : userListKey(userId) + ":" + generation;
  }

  private String fileSuffix(String filename) {
    int dot = filename.lastIndexOf('.');
    return dot >= 0 ? filename.substring(dot) : "";
  }

  private void removeUploadedObject(String fileUrl, RuntimeException originalError) {
    try {
      minioUtils.removeFile(fileUrl);
    } catch (RuntimeException cleanupError) {
      originalError.addSuppressed(cleanupError);
      log.warn("uploaded_object_rollback_failed path={}", fileUrl, cleanupError);
    }
  }

  public List<MediaFile> page(Long userId, Long before, int limit, String query) {
    if (limit < 1 || limit > 100 || query.length() > 255)
      throw new IllegalArgumentException("分页参数无效");
    return mediaFileMapper.selectList(
        new QueryWrapper<MediaFile>()
            .select("id", "filename", "status", "cover_url", "upload_time")
            .eq("user_id", userId)
            .lt(before != null, "id", before)
            .apply(!query.isBlank(), "LOCATE({0},filename)>0", query.trim())
            .orderByDesc("id")
            .last("LIMIT " + limit));
  }
}
