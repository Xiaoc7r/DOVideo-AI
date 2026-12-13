package com.example.server.utils;

import com.example.server.common.ErrorCode;
import com.example.server.exception.BusinessException;
import com.example.server.service.AgentExecutionBudget;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Owns native-process admission, deadlines and cleanup for media tools. */
@Component
public class MediaProcessRunner {
  private final Semaphore slots;
  private final String threads;
  private final String ffmpeg;
  private final String ffprobe;
  private final Set<Process> active = new HashSet<>();
  private volatile boolean closed;

  public MediaProcessRunner(
      @Value("${tool.media.max-processes:2}") int maxProcesses,
      @Value("${tool.media.threads:1}") int threads,
      @Value("${tool.ffmpeg.dir:}") String ffmpegDir) {
    if (maxProcesses < 1 || threads < 1) {
      throw new IllegalArgumentException("Media process and thread limits must be positive");
    }
    slots = new Semaphore(maxProcesses, true);
    this.threads = Integer.toString(threads);
    String executable =
        System.getProperty("os.name").startsWith("Windows") ? "ffmpeg.exe" : "ffmpeg";
    ffprobe =
        (ffmpegDir.isBlank() ? "" : ffmpegDir + java.io.File.separator)
            + executable.replace("ffmpeg", "ffprobe");
    ffmpeg = ffmpegDir.isBlank() ? executable : Path.of(ffmpegDir, executable).toString();
  }

  public void ffmpeg(List<String> arguments, Path logPath, Duration timeout)
      throws IOException, InterruptedException {
    List<String> command =
        new ArrayList<>(
            List.of(ffmpeg, "-nostdin", "-threads", threads, "-filter_threads", threads));
    command.addAll(arguments.subList(0, arguments.size() - 1));
    // FFmpeg has separate input-decoder and output-encoder thread options.
    command.addAll(List.of("-threads", threads, arguments.get(arguments.size() - 1)));
    ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
    Path output =
        logPath == null
            ? java.nio.file.Files.createTempFile("ffmpeg-diagnostic-", ".log")
            : logPath;
    try {
      builder.redirectOutput(ProcessBuilder.Redirect.to(output.toFile()));
      if (run(builder, timeout) != 0) {
        try (var file = new java.io.RandomAccessFile(output.toFile(), "r")) {
          byte[] tail = new byte[(int) Math.min(8192, file.length())];
          file.seek(file.length() - tail.length);
          file.readFully(tail);
          throw new IllegalStateException(
              failureReason(new String(tail, java.nio.charset.StandardCharsets.UTF_8)));
        }
      }
    } finally {
      if (logPath == null) deleteTemporaryOutput(output);
    }
  }

  public int run(ProcessBuilder builder, Duration timeout)
      throws IOException, InterruptedException {
    if (closed) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "媒体工具服务正在关闭");
    long taskLimit = TimeUnit.MILLISECONDS.toNanos(AgentExecutionBudget.remainingMillis());
    long limit = Math.min(timeout.toNanos(), taskLimit);
    long deadline = System.nanoTime() + limit;
    long admissionWait = Math.min(limit, TimeUnit.SECONDS.toNanos(30));
    if (!slots.tryAcquire(admissionWait, TimeUnit.NANOSECONDS)) {
      if (admissionWait == taskLimit)
        throw new AgentExecutionBudget.DeadlineExceededException("等待媒体工具时已耗尽任务预算");
      throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "媒体工具繁忙，请稍后重试");
    }
    Process process = null;
    try {
      builder.environment().put("OMP_THREAD_LIMIT", threads);
      synchronized (active) {
        if (closed) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "媒体工具服务正在关闭");
        if (deadline - System.nanoTime() <= 0) throw timeoutFailure(limit == taskLimit);
        process = builder.start();
        active.add(process);
      }
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0 || !process.waitFor(remaining, TimeUnit.NANOSECONDS)) {
        throw timeoutFailure(limit == taskLimit);
      }
      return process.exitValue();
    } finally {
      try {
        terminate(process);
      } finally {
        synchronized (active) {
          active.remove(process);
        }
        slots.release();
      }
    }
  }

  private static IllegalStateException timeoutFailure(boolean taskExpired) {
    return taskExpired
        ? new AgentExecutionBudget.DeadlineExceededException("媒体工具运行时已耗尽任务预算")
        : new IllegalStateException("媒体工具执行超时");
  }

  @PreDestroy
  public void close() {
    List<Process> processes;
    synchronized (active) {
      closed = true;
      processes = List.copyOf(active);
    }
    processes.forEach(this::terminate);
  }

  private void terminate(Process process) {
    if (process == null || !process.isAlive()) return;
    try (var descendants = process.descendants()) {
      descendants.forEach(ProcessHandle::destroyForcibly);
    }
    process.destroyForcibly();
    try {
      process.waitFor(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  public record Metadata(long durationMs, boolean hasAudio) {}

  public Metadata probe(String input) throws IOException, InterruptedException {
    Path path = java.nio.file.Files.createTempFile("dovideo-probe-", ".json");
    try {
      ProcessBuilder builder =
          new ProcessBuilder(
                  ffprobe,
                  "-v",
                  "error",
                  "-show_entries",
                  "format=duration:stream=codec_type",
                  "-of",
                  "json",
                  input)
              .redirectError(ProcessBuilder.Redirect.DISCARD)
              .redirectOutput(path.toFile());
      if (run(builder, Duration.ofSeconds(45)) != 0)
        throw new IllegalArgumentException("视频源损坏或无法读取");
      var data = com.alibaba.fastjson2.JSON.parseObject(java.nio.file.Files.readString(path));
      var streams = data.getJSONArray("streams");
      boolean audio = false, video = false;
      if (streams != null)
        for (int i = 0; i < streams.size(); i++) {
          String type = streams.getJSONObject(i).getString("codec_type");
          video |= "video".equals(type);
          audio |= "audio".equals(type);
        }
      if (!video) throw new IllegalArgumentException("文件没有视频轨");
      if (data.getJSONObject("format") == null) throw new IllegalArgumentException("视频时长不可用");
      double duration = data.getJSONObject("format").getDoubleValue("duration");
      if (!Double.isFinite(duration) || duration <= 0) throw new IllegalArgumentException("视频时长无效");
      return new Metadata(Math.max(1, Math.round(duration * 1000)), audio);
    } finally {
      deleteTemporaryOutput(path);
    }
  }

  /**
   * Windows may keep a redirected output handle briefly after process termination. A cleanup error
   * must not replace the execution failure or cause a second analysis.
   */
  public static void deleteTemporaryOutput(Path path) {
    boolean interrupted = Thread.interrupted();
    try {
      for (int attempt = 0; ; attempt++) {
        try {
          java.nio.file.Files.deleteIfExists(path);
          return;
        } catch (IOException failure) {
          if (attempt == 4) {
            org.slf4j.LoggerFactory.getLogger(MediaProcessRunner.class)
                .warn("media_temp_cleanup_failed file={}", path.getFileName(), failure);
            return;
          }
          try {
            Thread.sleep(10L << attempt);
          } catch (InterruptedException e) {
            interrupted = true;
          }
        }
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  static String failureReason(String tail) {
    String message = tail.toLowerCase(java.util.Locale.ROOT);
    if (message.contains("no space left")) return "媒体处理磁盘空间不足";
    if (message.contains("invalid data found") || message.contains("moov atom not found"))
      return "视频损坏或容器格式无效";
    if (message.contains("does not contain any stream") || message.contains("matches no streams"))
      return "源文件缺少所需的音视频轨道";
    if (message.contains("unknown encoder") || message.contains("decoder not found"))
      return "当前 FFmpeg 缺少所需的编解码器";
    return "FFmpeg 无法处理媒体，请检查源文件和编码";
  }
}
