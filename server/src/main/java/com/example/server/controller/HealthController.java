package com.example.server.controller;

import com.example.server.common.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

  @GetMapping("/health")
  public Result<String> health() {
    return Result.ok("UP");
  }

  private final org.springframework.jdbc.core.JdbcTemplate db;
  private final org.springframework.data.redis.core.StringRedisTemplate redis;
  private final io.minio.MinioClient minio;
  private final String bucket;

  private final org.apache.rocketmq.spring.core.RocketMQTemplate mq;
  private final String topic;

  public HealthController(
      org.apache.rocketmq.spring.core.RocketMQTemplate mq,
      @org.springframework.beans.factory.annotation.Value("${rocketmq.topic.video-analysis}")
          String topic,
      org.springframework.jdbc.core.JdbcTemplate db,
      org.springframework.data.redis.core.StringRedisTemplate redis,
      io.minio.MinioClient minio,
      @org.springframework.beans.factory.annotation.Value("${minio.bucketName}") String bucket) {
    this.mq = mq;
    this.topic = topic;
    this.db = db;
    this.redis = redis;
    this.minio = minio;
    this.bucket = bucket;
  }

  @GetMapping("/ready")
  public org.springframework.http.ResponseEntity<String> ready() {
    try {
      db.queryForObject("select 1", Integer.class);
      String pong =
          redis.execute((org.springframework.data.redis.core.RedisCallback<String>) c -> c.ping());
      if (!mq.getProducer().fetchPublishMessageQueues(topic).isEmpty()
          && "PONG".equals(pong)
          && minio.bucketExists(io.minio.BucketExistsArgs.builder().bucket(bucket).build()))
        return org.springframework.http.ResponseEntity.ok("READY");
    } catch (Exception ignored) {
      /* readiness intentionally omits dependency error details */
    }
    return org.springframework.http.ResponseEntity.status(503).body("UNAVAILABLE");
  }
}
