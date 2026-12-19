package com.example.server.controller;

import com.example.server.common.Result;
import com.example.server.dto.MediaSummary;
import com.example.server.entity.MediaFile;
import com.example.server.service.AuthService;
import com.example.server.service.ChunkUploadService;
import com.example.server.service.LinkImports;
import com.example.server.service.MediaIngestService;
import com.example.server.service.MediaService;
import java.util.List;
import java.util.Set;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/media")
public class MediaController {

  private final ChunkUploadService chunkUploadService;
  private final MediaIngestService mediaIngestService;
  private final MediaService mediaService;

  private final LinkImports imports;

  public MediaController(
      LinkImports imports,
      ChunkUploadService chunkUploadService,
      MediaIngestService mediaIngestService,
      MediaService mediaService) {
    this.imports = imports;
    this.chunkUploadService = chunkUploadService;
    this.mediaIngestService = mediaIngestService;
    this.mediaService = mediaService;
  }

  // 说明：下列方法上的 throws 源于 service 层声明了受检异常（throws Exception/IOException）。
  // 受检异常必须在编译期被处理，而 @RestControllerAdvice 只在运行期兜底，故此处显式向上抛出，
  // 由全局异常处理器统一转成 Result。更彻底的做法是收敛 service 的受检异常签名（留待 service 批次）。
  @PostMapping("/init-upload")
  public Result<String> initUpload(
      @RequestParam String filename,
      @RequestParam(required = false) Long size,
      @RequestParam(required = false) String fingerprint,
      @RequestParam int totalChunks,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId)
      throws Exception {
    return Result.ok(
        chunkUploadService.initialize(filename, totalChunks, userId, size, fingerprint));
  }

  @DeleteMapping("/upload-session")
  public Result<Void> abandon(
      @RequestParam String uploadId, @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    chunkUploadService.abandon(uploadId, userId);
    return Result.ok();
  }

  @GetMapping("/upload-status")
  public Result<Set<Integer>> uploadStatus(
      @RequestParam String uploadId,
      @RequestParam(required = false) String fingerprint,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    chunkUploadService.verifyFile(uploadId, userId, fingerprint);
    return Result.ok(chunkUploadService.uploadedChunks(uploadId, userId));
  }

  @PostMapping("/upload-chunk")
  public Result<Void> uploadChunk(
      @RequestParam String uploadId,
      @RequestParam int chunkIndex,
      @RequestParam int totalChunks,
      @RequestParam("file") MultipartFile file,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId)
      throws Exception {
    chunkUploadService.uploadChunk(uploadId, chunkIndex, totalChunks, file, userId);
    return Result.ok();
  }

  @PostMapping("/complete-upload")
  public Result<MediaSummary> completeUpload(
      @RequestParam String uploadId, @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId)
      throws Exception {
    return Result.ok(MediaSummary.from(chunkUploadService.complete(uploadId, userId)));
  }

  @PostMapping("/upload")
  public Result<MediaSummary> upload(
      @RequestParam("file") MultipartFile file,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId)
      throws Exception {
    return Result.ok(MediaSummary.from(mediaIngestService.ingestFile(file, userId)));
  }

  @PostMapping("/upload-url")
  public Result<MediaSummary> uploadUrl(
      @RequestParam("url") String url, @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId)
      throws Exception {
    return Result.ok(MediaSummary.from(mediaIngestService.ingestUrl(url, userId)));
  }

  @GetMapping("/list")
  public Result<List<MediaSummary>> getList(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId,
      @RequestParam(required = false) Long before,
      @RequestParam(defaultValue = "24") int limit,
      @RequestParam(defaultValue = "") String query) {
    return Result.ok(
        mediaService.page(userId, before, limit, query).stream().map(MediaSummary::from).toList());
  }

  @GetMapping("/playback")
  public Result<String> playback(
      @RequestParam Long id, @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    MediaFile mediaFile = mediaService.requireOwnedMetadata(id, userId);
    return Result.ok(mediaService.readableSource(mediaFile.getFilePath()));
  }

  @DeleteMapping("/delete")
  public Result<Void> delete(
      @RequestParam("id") Long id, @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    mediaService.deleteOwnedMedia(id, userId);
    return Result.ok();
  }

  @PostMapping("/upload-url/jobs")
  @org.springframework.web.bind.annotation.ResponseStatus(
      org.springframework.http.HttpStatus.ACCEPTED)
  public Result<LinkImports.Status> startImport(
      @RequestParam String url, @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    return Result.ok(imports.start(url, user));
  }

  @GetMapping("/upload-url/jobs/{id}")
  public Result<LinkImports.Status> readImport(
      @org.springframework.web.bind.annotation.PathVariable String id,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user)
      throws Exception {
    return Result.ok(imports.get(user, id));
  }
}
