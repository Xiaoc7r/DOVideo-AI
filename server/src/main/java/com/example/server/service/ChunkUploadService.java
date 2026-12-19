package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.utils.MinioUtils;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class ChunkUploadService {

  private static final Logger log = LoggerFactory.getLogger(ChunkUploadService.class);
  private static final String UPLOAD_KEY_PREFIX = "upload:chunked:";
  private static final long MAX_CHUNK_BYTES = 5L * 1024 * 1024;
  private static final int MAX_TOTAL_CHUNKS = 410;
  private static final String CHUNK_OBJECT_PREFIX = "chunk-uploads/";

  private final StringRedisTemplate redisTemplate;
  private final RedissonClient redissonClient;
  private final MinioUtils minioUtils;
  private final MediaService mediaService;
  private final UploadLedger ledger;
  private final com.example.server.utils.MediaProcessRunner processes;

  public ChunkUploadService(
      StringRedisTemplate redisTemplate,
      RedissonClient redissonClient,
      MinioUtils minioUtils,
      MediaService mediaService,
      UploadLedger ledger,
      com.example.server.utils.MediaProcessRunner processes) {
    this.ledger = ledger;
    this.processes = processes;
    this.redisTemplate = redisTemplate;
    this.redissonClient = redissonClient;
    this.minioUtils = minioUtils;
    this.mediaService = mediaService;
  }

  public String initialize(
      String filename, int totalChunks, Long userId, Long size, String fingerprint)
      throws IOException {
    String normalizedFilename = mediaService.normalizeVideoFilename(filename);
    if (totalChunks <= 0 || totalChunks > MAX_TOTAL_CHUNKS) {
      throw new IllegalArgumentException("totalChunks must be between 1 and " + MAX_TOTAL_CHUNKS);
    }
    if (userId == null) throw new SecurityException("missing authenticated user");

    String uploadId = UUID.randomUUID().toString();
    Map<String, String> metadata = new HashMap<>();
    if (size != null) {
      if (size < 1
          || size > 2147483648L
          || (size + MAX_CHUNK_BYTES - 1) / MAX_CHUNK_BYTES != totalChunks
          || fingerprint == null
          || !fingerprint.matches("[a-f0-9]{64}"))
        throw new IllegalArgumentException("上传大小或内容指纹无效");
      metadata.put("size", size.toString());
      metadata.put("fingerprint", fingerprint);
    }
    ledger.begin(uploadId, userId, totalChunks);
    metadata.put("filename", normalizedFilename);
    metadata.put("totalChunks", String.valueOf(totalChunks));
    metadata.put("userId", String.valueOf(userId));
    redisTemplate.opsForHash().putAll(uploadKey(uploadId), metadata);
    redisTemplate.expire(uploadKey(uploadId), 1, TimeUnit.DAYS);
    return uploadId;
  }

  public Set<Integer> uploadedChunks(String uploadId, Long userId) {
    requireUpload(uploadId, userId);
    Set<String> members = redisTemplate.opsForSet().members(partsKey(uploadId));
    Set<Integer> result = new TreeSet<>();
    if (members != null) {
      for (String member : members) result.add(Integer.parseInt(member));
    }
    return result;
  }

  public void uploadChunk(
      String uploadId, int chunkIndex, int totalChunks, MultipartFile chunk, Long userId)
      throws Exception {
    if (chunk == null || chunk.isEmpty()) throw new IllegalArgumentException("chunk is empty");
    if (chunk.getSize() > MAX_CHUNK_BYTES) {
      throw new IllegalArgumentException("chunk size cannot exceed 5MB");
    }

    Map<Object, Object> metadata = requireUpload(uploadId, userId);
    int expectedChunks = Integer.parseInt(String.valueOf(metadata.get("totalChunks")));
    if (totalChunks != expectedChunks || chunkIndex < 0 || chunkIndex >= expectedChunks) {
      throw new IllegalArgumentException("invalid chunk index or totalChunks");
    }
    // A response can be lost after merging. Late chunk retries must not recreate
    // temporary objects for an upload that already has its final media record.
    if (completedUpload(uploadId, userId) != null) return;

    RLock uploadLock = redissonClient.getReadWriteLock("lock:upload:state:" + uploadId).readLock();
    boolean acquired = false;
    try {
      acquired = uploadLock.tryLock(30, TimeUnit.SECONDS);
      if (!acquired) throw new BusinessException(ErrorCode.CONFLICT, "该上传任务正在合并中，请稍后重试");
      // Completion may have won while this request waited for the shared state lock.
      if (completedUpload(uploadId, userId) != null) return;
      metadata = requireUpload(uploadId, userId);
      if (metadata.containsKey("size")) {
        long expected =
            Math.min(
                MAX_CHUNK_BYTES,
                Long.parseLong(metadata.get("size").toString()) - MAX_CHUNK_BYTES * chunkIndex);
        if (chunk.getSize() != expected) throw new IllegalArgumentException("分片长度不符");
      }
      String digest =
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(chunk.getBytes()));
      String field = "sha:" + chunkIndex;
      if (Boolean.FALSE.equals(
              redisTemplate.opsForHash().putIfAbsent(uploadKey(uploadId), field, digest))
          && !digest.equals(redisTemplate.opsForHash().get(uploadKey(uploadId), field)))
        throw new BusinessException(ErrorCode.CONFLICT, "分片内容冲突，请重建上传");
      redisTemplate.expire(uploadKey(uploadId), 1, TimeUnit.DAYS);
      try (InputStream inputStream = chunk.getInputStream()) {
        minioUtils.uploadObject(
            chunkObjectName(uploadId, chunkIndex),
            inputStream,
            chunk.getSize(),
            "application/octet-stream");
      }
      redisTemplate.opsForSet().add(partsKey(uploadId), String.valueOf(chunkIndex));
      redisTemplate.expire(uploadKey(uploadId), 1, TimeUnit.DAYS);
      redisTemplate.expire(partsKey(uploadId), 1, TimeUnit.DAYS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw e;
    } finally {
      if (acquired && uploadLock.isHeldByCurrentThread()) uploadLock.unlock();
    }
  }

  public MediaFile complete(String uploadId, Long userId) throws Exception {
    validateUploadId(uploadId);
    RLock mergeLock = redissonClient.getReadWriteLock("lock:upload:state:" + uploadId).writeLock();
    // 这两种情况是客户端可重试的“状态冲突”，不是服务端故障：用 BusinessException 标成 409，
    // 避免和本类中真正的内部错误（如 md5Digest 的 IllegalStateException）混在一起被兜底成 500。
    if (!mergeLock.tryLock()) {
      throw new BusinessException(ErrorCode.CONFLICT, "该上传任务正在合并中，请稍后重试");
    }

    try {
      MediaFile completed = completedUpload(uploadId, userId);
      if (completed != null) return completed;

      Map<Object, Object> metadata = requireUpload(uploadId, userId);
      String filename = String.valueOf(metadata.get("filename"));
      int totalChunks = Integer.parseInt(String.valueOf(metadata.get("totalChunks")));
      Set<Integer> uploadedChunks = uploadedChunks(uploadId, userId);
      if (uploadedChunks.size() != totalChunks) {
        throw new BusinessException(
            ErrorCode.CONFLICT, "分片尚未全部上传完成（已传 " + uploadedChunks.size() + "/" + totalChunks + "）");
      }

      Path mergedFile = Files.createTempFile("dovideo-merged-", fileSuffix(filename));
      MessageDigest digest = md5Digest();
      MessageDigest manifest = MessageDigest.getInstance("SHA-256");
      try {
        try (OutputStream fileOutput = Files.newOutputStream(mergedFile);
            DigestOutputStream digestOutput = new DigestOutputStream(fileOutput, digest);
            BufferedOutputStream output = new BufferedOutputStream(digestOutput)) {
          for (int i = 0; i < totalChunks; i++) {
            var part = MessageDigest.getInstance("SHA-256");
            minioUtils.copyObjectTo(
                chunkObjectName(uploadId, i), new DigestOutputStream(output, part));
            manifest.update(part.digest());
          }
        }

        if (Files.size(mergedFile) > 2147483648L
            || metadata.containsKey("size")
                && (Files.size(mergedFile) != Long.parseLong(metadata.get("size").toString())
                    || !HexFormat.of()
                        .formatHex(manifest.digest())
                        .equals(metadata.get("fingerprint"))))
          throw new BusinessException(ErrorCode.CONFLICT, "文件校验不一致，请重新上传");
        processes.probe(mergedFile.toString());
        String fileUrl = minioUtils.uploadLocalFile(mergedFile.toFile(), filename);
        MediaFile mediaFile =
            ledger.finish(
                uploadId,
                totalChunks,
                filename,
                fileUrl,
                userId,
                HexFormat.of().formatHex(digest.digest()));
        try {
          redisTemplate
              .opsForValue()
              .set(completedKey(uploadId), String.valueOf(mediaFile.getId()), 25, TimeUnit.HOURS);
          redisTemplate.expire(uploadKey(uploadId), 1, TimeUnit.DAYS);
          redisTemplate.expire(partsKey(uploadId), 1, TimeUnit.DAYS);
        } catch (RuntimeException error) {
          log.warn("upload_receipt_cache_unavailable id={}", uploadId, error);
        }
        return mediaFile;
      } finally {
        Files.deleteIfExists(mergedFile);
      }
    } finally {
      if (mergeLock.isHeldByCurrentThread()) mergeLock.unlock();
    }
  }

  private MediaFile completedUpload(String uploadId, Long userId) {
    Long id = ledger.completed(uploadId, userId);
    if (id == null) {
      String cached = redisTemplate.opsForValue().get(completedKey(uploadId));
      if (cached == null) return null;
      try {
        id = Long.valueOf(cached);
      } catch (NumberFormatException e) {
        redisTemplate.delete(completedKey(uploadId));
        return null;
      }
    }
    try {
      return mediaService.requireOwnedMetadata(id, userId);
    } catch (java.util.NoSuchElementException e) {
      throw new BusinessException(ErrorCode.UPLOAD_EXPIRED, "原文件已删除，请重新选择");
    }
  }

  public void abandon(String uploadId, Long user) {
    validateUploadId(uploadId);
    var lock = redissonClient.getReadWriteLock("lock:upload:state:" + uploadId).writeLock();
    if (!lock.tryLock()) throw new BusinessException(ErrorCode.CONFLICT, "上传正在进行");
    try {
      requireUpload(uploadId, user);
      redisTemplate.delete(java.util.List.of(uploadKey(uploadId), partsKey(uploadId)));
      ledger.abandon(uploadId, user);
    } finally {
      lock.unlock();
    }
  }

  public void verifyFile(String id, Long user, String fingerprint) {
    if (fingerprint == null) return;
    if (!fingerprint.equals(requireUpload(id, user).get("fingerprint")))
      throw new BusinessException(ErrorCode.UPLOAD_EXPIRED, "无法确认文件一致，请重新上传");
    completedUpload(id, user);
  }

  private Map<Object, Object> requireUpload(String uploadId, Long userId) {
    validateUploadId(uploadId);
    Map<Object, Object> metadata = redisTemplate.opsForHash().entries(uploadKey(uploadId));
    if (metadata.isEmpty()) {
      throw new BusinessException(ErrorCode.UPLOAD_EXPIRED, "上传已过期");
    }
    if (!Objects.equals(String.valueOf(userId), String.valueOf(metadata.get("userId")))) {
      throw new SecurityException("无权访问该上传任务");
    }
    return metadata;
  }

  private void validateUploadId(String uploadId) {
    try {
      UUID.fromString(uploadId);
    } catch (Exception e) {
      throw new IllegalArgumentException("invalid uploadId");
    }
  }

  private MessageDigest md5Digest() {
    try {
      return MessageDigest.getInstance("MD5");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("MD5 is not available", e);
    }
  }

  private String uploadKey(String uploadId) {
    return UPLOAD_KEY_PREFIX + uploadId;
  }

  private String partsKey(String uploadId) {
    return uploadKey(uploadId) + ":parts";
  }

  private String completedKey(String uploadId) {
    return uploadKey(uploadId) + ":completed";
  }

  private String chunkObjectName(String uploadId, int chunkIndex) {
    validateUploadId(uploadId);
    return CHUNK_OBJECT_PREFIX + uploadId + "/part-" + chunkIndex;
  }

  private String fileSuffix(String filename) {
    int dot = filename.lastIndexOf('.');
    return dot >= 0 ? filename.substring(dot) : "";
  }
}
