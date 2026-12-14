package com.example.server.service;

import com.example.server.entity.MediaFile;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.YtDlpUtils;
import java.io.File;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class MediaIngestService {

  private static final Logger log = LoggerFactory.getLogger(MediaIngestService.class);

  private final MinioUtils minioUtils;
  private final YtDlpUtils ytDlpUtils;
  private final MediaService mediaService;
  private final com.example.server.utils.MediaProcessRunner processes;

  public MediaIngestService(
      MinioUtils minioUtils,
      YtDlpUtils ytDlpUtils,
      MediaService mediaService,
      com.example.server.utils.MediaProcessRunner processes) {
    this.processes = processes;
    this.minioUtils = minioUtils;
    this.ytDlpUtils = ytDlpUtils;
    this.mediaService = mediaService;
  }

  public MediaFile ingestFile(MultipartFile file, Long userId) throws Exception {
    if (file == null || file.isEmpty()) throw new IllegalArgumentException("上传文件不能为空");

    String filename = mediaService.normalizeVideoFilename(file.getOriginalFilename());
    var temp =
        java.nio.file.Files.createTempFile(
            "media-direct-", filename.substring(filename.lastIndexOf('.')));
    try {
      file.transferTo(temp);
      processes.probe(temp.toString());
      String md5 = mediaService.calculateMd5(temp.toFile());
      return mediaService.saveUploadedMedia(
          filename, minioUtils.uploadLocalFile(temp.toFile(), filename), userId, md5);
    } finally {
      java.nio.file.Files.deleteIfExists(temp);
    }
  }

  public MediaFile ingestUrl(String url, Long userId) throws Exception {
    return download(
        url,
        (file, hash) ->
            mediaService.saveUploadedMedia(
                "WEB_" + file.getName(), minioUtils.uploadLocalFile(file), userId, hash));
  }

  @FunctionalInterface
  interface Sink {
    MediaFile save(File file, String hash) throws Exception;
  }

  MediaFile download(String url, Sink sink) throws Exception {
    if (url == null || url.isBlank()) throw new IllegalArgumentException("视频链接不能为空");

    File tempFile = null;
    try {
      tempFile = ytDlpUtils.downloadVideo(url);
      processes.probe(tempFile.toString());
      String md5 = mediaService.calculateMd5(tempFile);
      return sink.save(tempFile, md5);
    } finally {
      // 这份文件只是搬运工，进了 MinIO 就别继续占着本地磁盘了。
      if (tempFile != null && tempFile.exists() && !tempFile.delete()) {
        log.warn("temporary_video_cleanup_failed path={}", tempFile.getAbsolutePath());
      }
    }
  }
}
