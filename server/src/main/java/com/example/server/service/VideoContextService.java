package com.example.server.service;

import com.example.server.dto.TranscriptSegment;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoContext.Branch;
import com.example.server.utils.MediaProcessRunner;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

@Service
public class VideoContextService {

  private static final Logger log = LoggerFactory.getLogger(VideoContextService.class);
  private static final String EVIDENCE_OBJECT_PREFIX = "evidence-frames";
  private static final long SEGMENT_MS = 60_000L;
  private static final long FALLBACK_FRAME_INTERVAL_MS = 30_000L;
  private static final Pattern PTS_TIME = Pattern.compile("pts_time:([0-9.]+)");

  private final SegmentedTranscriptionService transcriptionService;
  private final OcrUtils ocrUtils;
  private final MinioUtils minioUtils;
  private final ThreadPoolTaskExecutor asrExecutor;
  private final ThreadPoolTaskExecutor ocrExecutor;
  private final AgentTelemetry telemetry;
  private final MediaWorkspaceBudget workspace;
  private final MediaProcessRunner processes;

  public VideoContextService(
      SegmentedTranscriptionService transcriptionService,
      OcrUtils ocrUtils,
      MinioUtils minioUtils,
      @Qualifier("asrExecutor") ThreadPoolTaskExecutor asrExecutor,
      @Qualifier("ocrExecutor") ThreadPoolTaskExecutor ocrExecutor,
      AgentTelemetry telemetry,
      MediaWorkspaceBudget workspace,
      MediaProcessRunner processes) {
    this.workspace = workspace;
    this.transcriptionService = transcriptionService;
    this.ocrUtils = ocrUtils;
    this.minioUtils = minioUtils;
    this.asrExecutor = asrExecutor;
    this.ocrExecutor = ocrExecutor;
    this.telemetry = telemetry;
    this.processes = processes;
  }

  public VideoContext build(String videoPath, String userGoal) {
    return build(videoPath, userGoal, null);
  }

  public VideoContext build(String videoPath, String userGoal, String traceId) {
    return recover(videoPath, userGoal, traceId, null);
  }

  public VideoContext recover(
      String videoPath, String userGoal, String traceId, VideoContext previous) {
    var missedFrames = new java.util.concurrent.CopyOnWriteArrayList<Long>();
    String readableVideoPath = minioUtils.readableSource(videoPath);
    Path workDir =
        Path.of(System.getProperty("java.io.tmpdir"), "video-context-" + UUID.randomUUID());
    List<String> uploadedEvidenceFrames = new CopyOnWriteArrayList<>();
    CountDownLatch branchesFinished = new CountDownLatch(2);
    boolean cleanupWorkDir = true;
    MediaWorkspaceBudget.Lease lease = null;
    try {
      var metadata = processes.probe(readableVideoPath);
      long durationMs = metadata.durationMs();
      boolean reuseAudio = previous != null && !previous.coverage().asr().missing();
      boolean reuseFrames = previous != null && !previous.coverage().ocr().missing();
      lease =
          workspace.acquire(durationMs, Files.getFileStore(workDir.getParent()).getUsableSpace());
      int frameLimit = lease.frames();
      telemetry.increment(traceId, "frameBudget", frameLimit);
      Files.createDirectories(workDir);
      Files.createFile(workDir.resolve(".dovideo-context"));
      // 提交前读取预算，避免到期异常绕过两个已提交分支的取消和清理。
      long remainingMillis = AgentExecutionBudget.remainingMillis();
      long branchLimitMillis = TimeUnit.MINUTES.toMillis(60);
      long deadline =
          System.nanoTime()
              + TimeUnit.MILLISECONDS.toNanos(Math.min(branchLimitMillis, remainingMillis));
      // 两条分支各跑各的，单路挂掉还能带着另一半信息继续往下走。
      Future<BranchResult<TranscriptSegment>> transcriptFuture =
          submitBranch(
              asrExecutor,
              branchesFinished,
              () ->
                  !metadata.hasAudio()
                      ? List.of()
                      : reuseAudio
                          ? previous.segments().stream()
                              .filter(s -> !s.transcript().isBlank())
                              .map(
                                  s ->
                                      new TranscriptSegment(s.startMs(), s.endMs(), s.transcript()))
                              .toList()
                          : transcriptionService.transcribe(
                              readableVideoPath, workDir.resolve("audio"), traceId));
      Future<BranchResult<FramePart>> frameFuture =
          submitBranch(
              ocrExecutor,
              branchesFinished,
              () ->
                  reuseFrames
                      ? retainedFrames(previous)
                      : extractKeyFrames(
                          missedFrames,
                          readableVideoPath,
                          workDir.resolve("frames"),
                          traceId,
                          uploadedEvidenceFrames,
                          durationMs,
                          frameLimit));
      try {
        BranchResult<TranscriptSegment> transcriptResult = awaitBranch(transcriptFuture, deadline);
        BranchResult<FramePart> frameResult = awaitBranch(frameFuture, deadline);
        return finishContext(
            metadata.hasAudio(),
            missedFrames,
            videoPath,
            userGoal,
            traceId,
            transcriptResult,
            frameResult,
            uploadedEvidenceFrames,
            durationMs);
      } catch (TimeoutException e) {
        cleanupWorkDir = cancelBranches(branchesFinished, transcriptFuture, frameFuture);
        if (remainingMillis <= branchLimitMillis)
          throw new AgentExecutionBudget.DeadlineExceededException("视频上下文构建已耗尽任务时长预算");
        throw new IllegalStateException("VideoContext 分支处理超过总时间预算", e);
      } catch (InterruptedException e) {
        cleanupWorkDir = cancelBranches(branchesFinished, transcriptFuture, frameFuture);
        Thread.currentThread().interrupt();
        throw new IllegalStateException("VideoContext 构建被中断", e);
      } catch (ExecutionException e) {
        cleanupWorkDir = cancelBranches(branchesFinished, transcriptFuture, frameFuture);
        throw new IllegalStateException("VideoContext 分支执行失败", e.getCause());
      }
    } catch (Exception e) {
      deleteEvidenceFrames(uploadedEvidenceFrames);
      if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline) throw deadline;
      throw new IllegalStateException("VideoContext 构建失败", e);
    } finally {
      var reservation = lease;
      if (cleanupWorkDir) {
        try {
          deleteDirectory(workDir);
        } finally {
          if (reservation != null) reservation.close();
        }
      } else {
        Thread.startVirtualThread(
            () -> {
              try {
                branchesFinished.await();
                deleteEvidenceFrames(uploadedEvidenceFrames);
                deleteDirectory(workDir);
              } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
              } finally {
                if (reservation != null) reservation.close();
              }
            });
      }
    }
  }

  public void deleteEvidenceFrames(VideoContext context) {
    if (context == null) return;
    deleteEvidenceFrames(
        context.segments().stream()
            .flatMap(segment -> segment.evidenceFrames().stream())
            .distinct()
            .toList());
  }

  private void deleteEvidenceFrames(List<String> frames) {
    frames.stream()
        .filter(frame -> minioUtils.isManagedFile(frame, EVIDENCE_OBJECT_PREFIX))
        .distinct()
        .forEach(
            frame -> {
              try {
                minioUtils.removeFile(frame);
              } catch (RuntimeException e) {
                log.warn("evidence_frame_cleanup_failed frame={}", frame, e);
              }
            });
  }

  private List<FramePart> retainedFrames(VideoContext previous) {
    var out = new ArrayList<FramePart>();
    for (var s : previous.segments()) {
      for (int i = 0; i < s.ocrTexts().size(); i++) {
        String path =
            i < s.evidenceFrames().size()
                ? s.evidenceFrames().get(i)
                : "#timestampMs=" + s.startMs();
        out.add(new FramePart(s.startMs(), s.ocrTexts().get(i), path));
      }
    }
    return out;
  }

  private VideoContext finishContext(
      boolean hasAudio,
      List<Long> missedFrames,
      String videoPath,
      String userGoal,
      String traceId,
      BranchResult<TranscriptSegment> transcriptResult,
      BranchResult<FramePart> frameResult,
      List<String> uploadedEvidenceFrames,
      long durationMs) {
    List<Long> missing = List.of();
    if (transcriptResult.error()
        instanceof SegmentedTranscriptionService.IncompleteTranscript partial) {
      missing = partial.missing();
      transcriptResult = BranchResult.success(partial.recognized());
    }
    if (transcriptResult.failed() && frameResult.failed()) {
      IllegalStateException failure =
          new IllegalStateException("ASR 和 OCR 分支均失败", transcriptResult.error());
      failure.addSuppressed(frameResult.error());
      throw failure;
    }
    if (transcriptResult.failed()) {
      telemetry.increment(traceId, "asrBranchFailures", 1);
      log.warn("video_context_asr_branch_failed", transcriptResult.error());
    }
    if (frameResult.failed()) {
      telemetry.increment(traceId, "ocrBranchFailures", 1);
      log.warn("video_context_ocr_branch_failed", frameResult.error());
      deleteEvidenceFrames(uploadedEvidenceFrames);
      uploadedEvidenceFrames.clear();
    }
    List<VideoContext.VideoSegment> segments =
        merge(transcriptResult.items(), frameResult.items(), durationMs);
    if (segments.stream().noneMatch(s -> !s.transcript().isBlank() || !s.ocrTexts().isEmpty()))
      throw new IllegalStateException("视频未解析出有效语音或画面文字");
    var asr =
        !hasAudio
            ? Branch.NO_STREAM
            : !missing.isEmpty()
                ? Branch.PARTIAL
                : transcriptResult.error() instanceof IllegalArgumentException
                    ? Branch.REJECTED
                    : transcriptResult.failed() ? Branch.RETRYABLE : Branch.COMPLETE;
    var ocr =
        frameResult.failed()
            ? Branch.RETRYABLE
            : missedFrames.isEmpty() ? Branch.COMPLETE : Branch.PARTIAL;
    var coverage =
        new VideoContext.Coverage(asr, ocr, missing, missedFrames, UUID.randomUUID().toString());
    if (coverage.degraded()) OperationCounter.DEGRADED_CONTEXTS.increment();
    return new VideoContext(videoPath, userGoal, segments, coverage);
  }

  private <T> Future<BranchResult<T>> submitBranch(
      ThreadPoolTaskExecutor executor,
      CountDownLatch branchesFinished,
      ThrowingSupplier<List<T>> work) {
    BranchTask<BranchResult<T>> task =
        new BranchTask<>(
            () -> {
              try {
                return BranchResult.success(work.get());
              } catch (Exception e) {
                return BranchResult.failure(e);
              }
            },
            branchesFinished);
    try {
      executor.execute(task);
      return task;
    } catch (RuntimeException e) {
      task.cancel(false);
      return CompletableFuture.completedFuture(BranchResult.failure(e));
    }
  }

  // A cancelled queued Future never runs its callable's finally block.
  static final class BranchTask<T> extends FutureTask<T> {
    private final AtomicBoolean claimed = new AtomicBoolean();
    private final CountDownLatch finished;

    BranchTask(Callable<T> work, CountDownLatch finished) {
      super(work);
      this.finished = finished;
    }

    @Override
    public void run() {
      if (!claimed.compareAndSet(false, true)) return;
      try {
        super.run();
      } finally {
        finished.countDown();
      }
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      boolean cancelled = super.cancel(mayInterruptIfRunning);
      if (cancelled && claimed.compareAndSet(false, true)) finished.countDown();
      return cancelled;
    }
  }

  private <T> BranchResult<T> awaitBranch(Future<BranchResult<T>> future, long deadlineNanos)
      throws InterruptedException, ExecutionException, TimeoutException {
    long remainingNanos = deadlineNanos - System.nanoTime();
    if (remainingNanos <= 0) throw new TimeoutException("VideoContext 总时间预算已耗尽");
    return future.get(remainingNanos, TimeUnit.NANOSECONDS);
  }

  private boolean cancelBranches(CountDownLatch branchesFinished, Future<?>... futures) {
    for (Future<?> future : futures) {
      if (future != null && !future.isDone()) future.cancel(true);
    }
    try {
      return branchesFinished.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private List<FramePart> extractKeyFrames(
      List<Long> missedFrames,
      String videoPath,
      Path frameDir,
      String traceId,
      List<String> uploadedEvidenceFrames,
      long durationMs,
      int frameLimit)
      throws Exception {
    Files.createDirectories(frameDir);
    List<Long> timestamps = new ArrayList<>();
    // Spread the bounded frame budget across the entire video, including high-cut footage.
    long minimumIntervalMs = Math.max(1, Math.ceilDiv(durationMs, frameLimit));
    String spacing = java.math.BigDecimal.valueOf(minimumIntervalMs, 3).toPlainString();
    String periodic =
        java.math.BigDecimal.valueOf(Math.max(FALLBACK_FRAME_INTERVAL_MS, minimumIntervalMs), 3)
            .toPlainString();
    runCommand(
        List.of(
            "-y",
            "-i",
            videoPath,
            "-vf",
            "select=eq(n\\,0)+gt(scene\\,0.35)*gte(t-prev_selected_t\\,"
                + spacing
                + ")+gte(t-prev_selected_t\\,"
                + periodic
                + "),scale=w=min(1920\\,iw):h=min(1080\\,ih):force_original_aspect_ratio=decrease,showinfo",
            // 用 -fps_mode 而非 -vsync：后者自 ffmpeg 5.0 起弃用、8.0 起移除，
            // 在 ffmpeg 9 上会直接报 "Unrecognized option 'vsync'" 导致抽帧失败。
            "-fps_mode",
            "vfr",
            "-frames:v",
            Integer.toString(frameLimit),
            frameDir.resolve("frame_%06d.jpg").toString()),
        timestamps);

    List<Path> frameFiles;
    try (var paths = Files.list(frameDir)) {
      frameFiles = paths.filter(Files::isRegularFile).sorted().toList();
    }

    List<FramePart> result = new ArrayList<>();
    Long previousHash = null;
    int failedFrames = 0;
    for (int i = 0; i < frameFiles.size(); i++) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException("OCR interrupted");
      long imageHash = differenceHash(frameFiles.get(i).toFile());
      if (previousHash != null && Long.bitCount(previousHash ^ imageHash) <= 5) {
        continue;
      }

      long timestampMs = i < timestamps.size() ? timestamps.get(i) : -1L;
      if (timestampMs < 0) {
        telemetry.increment(traceId, "estimatedFrameTimestamps", 1);
        timestampMs = estimateTimestamp(timestamps, i, durationMs);
      }
      String ocrText;
      try {
        telemetry.increment(traceId, "ocrCalls", 1);
        ocrText = ocrUtils.recognize(frameFiles.get(i).toFile());
        if (!ocrText.isBlank()) previousHash = imageHash;
      } catch (RuntimeException e) {
        missedFrames.add(timestampMs);
        failedFrames++;
        telemetry.increment(traceId, "ocrFrameFailures", 1);
        log.warn(
            "ocr_frame_failed frame={} timestampMs={}",
            frameFiles.get(i).getFileName(),
            timestampMs,
            e);
        continue;
      }
      if (ocrText.isBlank()) continue;
      String frameUrl;
      try {
        frameUrl =
            minioUtils.uploadLocalFile(
                frameFiles.get(i).toFile(),
                frameFiles.get(i).getFileName().toString(),
                EVIDENCE_OBJECT_PREFIX);
        uploadedEvidenceFrames.add(frameUrl);
      } catch (Exception e) {
        telemetry.increment(traceId, "frameUploadFailures", 1);
        log.warn(
            "evidence_frame_upload_failed frame={} timestampMs={}",
            frameFiles.get(i).getFileName(),
            timestampMs,
            e);
        frameUrl = "#timestampMs=" + timestampMs;
      }
      result.add(new FramePart(timestampMs, ocrText, frameUrl));
    }
    if (result.isEmpty() && failedFrames > 0) {
      throw new IllegalStateException("所有 OCR 关键帧均处理失败");
    }
    return result;
  }

  private List<VideoContext.VideoSegment> merge(
      List<TranscriptSegment> transcripts, List<FramePart> frames, long durationMs) {
    Map<Long, SegmentBuilder> windows = new TreeMap<>();
    for (TranscriptSegment transcript : transcripts) {
      long windowStart = windowStart(transcript.startMs());
      windows.computeIfAbsent(windowStart, SegmentBuilder::new).transcripts.add(transcript.text());
    }
    for (FramePart frame : frames) {
      long windowStart = windowStart(frame.timestampMs());
      SegmentBuilder segment = windows.computeIfAbsent(windowStart, SegmentBuilder::new);
      if (frame.ocrText() != null && !frame.ocrText().isBlank()) {
        segment.ocrTexts.add(frame.ocrText());
      }
      segment.evidenceFrames.add(frame.frameName());
    }
    return windows.values().stream()
        .filter(s -> s.startMs < durationMs)
        .map(s -> s.build(durationMs))
        .toList();
  }

  private long windowStart(long timestampMs) {
    return timestampMs / SEGMENT_MS * SEGMENT_MS;
  }

  private long differenceHash(File imageFile) throws Exception {
    BufferedImage source = ImageIO.read(imageFile);
    if (source == null) return 0;
    BufferedImage scaled = new BufferedImage(9, 8, BufferedImage.TYPE_BYTE_GRAY);
    Graphics2D graphics = scaled.createGraphics();
    try {
      graphics.drawImage(source, 0, 0, 9, 8, null);
    } finally {
      graphics.dispose();
    }

    long hash = 0;
    for (int y = 0; y < 8; y++) {
      for (int x = 0; x < 8; x++) {
        hash <<= 1;
        if (scaled.getRGB(x, y) > scaled.getRGB(x + 1, y)) hash |= 1;
      }
    }
    return hash;
  }

  private void runCommand(List<String> command, List<Long> timestamps) throws Exception {
    Path logPath = Files.createTempFile("dovideo-ffmpeg-", ".log");
    try {
      processes.ffmpeg(command, logPath, Duration.ofMinutes(15));
      if (timestamps != null) {
        try (Stream<String> lines = Files.lines(logPath)) {
          lines.forEach(line -> appendTimestamp(line, timestamps));
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw e;
    } finally {
      MediaProcessRunner.deleteTemporaryOutput(logPath);
    }
  }

  private void appendTimestamp(String line, List<Long> timestamps) {
    if (!line.contains("showinfo")) return;
    Matcher matcher = PTS_TIME.matcher(line);
    if (matcher.find()) {
      var number = Pattern.compile("\\bn:\\s*(\\d+)").matcher(line);
      if (number.find()) {
        int n = Integer.parseInt(number.group(1));
        if (n >= 5000) return;
        while (timestamps.size() <= n) timestamps.add(-1L);
        timestamps.set(n, (long) (Double.parseDouble(matcher.group(1)) * 1000));
      }
    }
  }

  private void deleteDirectory(Path directory) {
    if (!Files.exists(directory)) return;
    try (var paths = Files.walk(directory)) {
      paths
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception e) {
                  log.warn("temporary_file_cleanup_failed path={}", path, e);
                }
              });
    } catch (Exception e) {
      log.warn("temporary_directory_cleanup_failed path={}", directory, e);
    }
  }

  private record FramePart(long timestampMs, String ocrText, String frameName) {}

  private record BranchResult<T>(List<T> items, Exception error) {
    private static <T> BranchResult<T> success(List<T> items) {
      return new BranchResult<>(items, null);
    }

    private static <T> BranchResult<T> failure(Exception error) {
      return new BranchResult<>(List.of(), error);
    }

    private boolean failed() {
      return error != null;
    }
  }

  @FunctionalInterface
  private interface ThrowingSupplier<T> {
    T get() throws Exception;
  }

  private static class SegmentBuilder {
    private final long startMs;
    private final List<String> transcripts = new ArrayList<>();
    private final List<String> ocrTexts = new ArrayList<>();
    private final List<String> evidenceFrames = new ArrayList<>();

    private SegmentBuilder(long startMs) {
      this.startMs = startMs;
    }

    private VideoContext.VideoSegment build(long durationMs) {
      return new VideoContext.VideoSegment(
          startMs,
          Math.min(durationMs, startMs + SEGMENT_MS),
          String.join("\n", transcripts),
          ocrTexts,
          evidenceFrames);
    }
  }

  static long estimateTimestamp(List<Long> times, int i, long durationMs) {
    int left = Math.min(i - 1, times.size() - 1);
    while (left >= 0 && times.get(left) < 0) left--;
    int right = i + 1;
    while (right < times.size() && times.get(right) < 0) right++;
    long start = left < 0 ? 0 : times.get(left);
    long time =
        right < times.size()
            ? start
                + (times.get(right) - start) * (i - Math.max(0, left)) / (right - Math.max(0, left))
            : start + (i - Math.max(0, left)) * FALLBACK_FRAME_INTERVAL_MS;
    return Math.max(0, Math.min(durationMs - 1, time));
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 21600000)
  public void cleanAbandonedContexts() {
    Path root = Path.of(System.getProperty("java.io.tmpdir"));
    try (var entries = Files.newDirectoryStream(root, "video-context-*")) {
      for (var dir : entries) {
        if (!dir.getFileName().toString().matches("video-context-[0-9a-f-]{36}")
            || !Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
        var marker = dir.resolve(".dovideo-context");
        if (Files.isRegularFile(marker, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            && Files.getLastModifiedTime(marker)
                .toInstant()
                .isBefore(java.time.Instant.now().minus(Duration.ofDays(2)))) deleteDirectory(dir);
      }
    } catch (java.io.IOException error) {
      log.warn("temporary_context_scan_failed", error);
    }
  }
}
