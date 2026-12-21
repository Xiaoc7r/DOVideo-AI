package com.example.server.config;

import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@EnableAsync
public class ThreadPoolConfig {

  @Bean("importExecutor")
  public ThreadPoolTaskExecutor importExecutor() {
    // Both durable queues already live in MySQL. Never park stale copies in a second queue.
    return executor("url-import-", 2, 2, 0);
  }

  @Bean("transcriptionExecutor")
  public ThreadPoolTaskExecutor transcriptionExecutor(
      @org.springframework.beans.factory.annotation.Value("${workload.transcription.workers:2}")
          int workers) {
    if (workers < 1 || workers > 32)
      throw new IllegalArgumentException("transcription workers must be 1..32");
    return executor("transcription-", workers, workers, 0);
  }

  @Bean("aiTaskExecutor")
  public ThreadPoolTaskExecutor aiTaskExecutor() {
    return executor("AI-Thread-", 4, 8, 8);
  }

  @Bean("asrExecutor")
  public ThreadPoolTaskExecutor asrExecutor() {
    return executor("ASR-Thread-", 4, 8, 50);
  }

  @Bean("ocrExecutor")
  public ThreadPoolTaskExecutor ocrExecutor() {
    int cores = Math.min(8, Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
    return executor("OCR-Thread-", cores, cores, 20);
  }

  @Bean("modelCallExecutor")
  public ThreadPoolTaskExecutor modelCallExecutor() {
    return executor("LLM-Thread-", 4, 8, 20);
  }

  private ThreadPoolTaskExecutor executor(
      String prefix, int coreSize, int maxSize, int queueCapacity) {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    executor.setTaskDecorator(
        task -> com.example.server.service.RunContext.wrap(TraceScope.wrap(task)));
    executor.setCorePoolSize(coreSize);
    executor.setMaxPoolSize(maxSize);
    executor.setQueueCapacity(queueCapacity);
    executor.setThreadNamePrefix(prefix);
    executor.setAllowCoreThreadTimeOut(true);
    executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
    executor.setWaitForTasksToCompleteOnShutdown(true);
    executor.setAwaitTerminationSeconds(30);
    executor.initialize();
    return executor;
  }
}
