package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Durable, cluster-wide admission. Running jobs count towards both limits. */
@Service
public class QueueAdmission {
  record Limit(int total, int perUser) {
    Limit {
      if (total < 1 || perUser < 1 || perUser > total)
        throw new IllegalArgumentException("Expected 1 <= user queue limit <= global queue limit");
    }
  }

  private final JdbcTemplate db;
  private final Limit analysis, transcription, imports;

  public QueueAdmission(
      JdbcTemplate db,
      @Value("${workload.analysis.total:128}") int analysisTotal,
      @Value("${workload.analysis.user:6}") int analysisUser,
      @Value("${workload.transcription.total:64}") int transcriptionTotal,
      @Value("${workload.transcription.user:4}") int transcriptionUser,
      @Value("${workload.imports.total:64}") int importTotal,
      @Value("${workload.imports.user:10}") int importUser) {
    this.db = db;
    analysis = new Limit(analysisTotal, analysisUser);
    transcription = new Limit(transcriptionTotal, transcriptionUser);
    imports = new Limit(importTotal, importUser);
  }

  // Always take locking reads before the first consistent read (including on REPEATABLE READ).
  // Writers wait only for the short INSERT transaction; completion/deletion need no gate.
  private void lock(String lane) {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Queue admission requires a transaction");
    db.queryForObject(
        "SELECT lane FROM queue_admission WHERE lane=? FOR UPDATE", String.class, lane);
  }

  private long owner(Long mediaId) {
    var user =
        db.queryForList(
            "SELECT user_id FROM media_files WHERE id=? FOR SHARE", Long.class, mediaId);
    if (user.isEmpty()) throw new java.util.NoSuchElementException("媒体已删除");
    return user.getFirst();
  }

  void analysis(Long mediaId) {
    long user = owner(mediaId);
    lock("analysis");
    check(
        analysis,
        "分析",
        OperationCounter.ANALYSIS_REJECTIONS,
        "SELECT COUNT(*),COUNT(IF(m.user_id=?,1,NULL)) FROM analysis_runs j JOIN media_files m ON m.id=j.media_id",
        user);
  }

  @Transactional
  public boolean enqueueTranscription(Long mediaId) {
    long user = owner(mediaId);
    lock("transcription");
    if (!db.queryForList(
            "SELECT 1 FROM transcription_jobs WHERE media_id=?", Integer.class, mediaId)
        .isEmpty()) return false;
    check(
        transcription,
        "转写",
        OperationCounter.TRANSCRIPTION_REJECTIONS,
        "SELECT COUNT(*),COUNT(IF(m.user_id=?,1,NULL)) FROM transcription_jobs j JOIN media_files m ON m.id=j.media_id",
        user);
    db.update("INSERT INTO transcription_jobs(media_id) VALUES(?)", mediaId);
    return true;
  }

  String existingImportOrAdmit(long user, String fingerprint) {
    lock("imports");
    var existing =
        db.queryForList(
            "SELECT id FROM link_imports WHERE user_id=? AND fingerprint=? AND state='QUEUED' FOR UPDATE",
            String.class,
            user,
            fingerprint);
    if (!existing.isEmpty()) return existing.getFirst();
    check(
        imports,
        "链接导入",
        OperationCounter.IMPORT_REJECTIONS,
        "SELECT COUNT(*),COUNT(IF(user_id=?,1,NULL)) FROM link_imports WHERE state='QUEUED'",
        user);
    return null;
  }

  private void check(Limit limit, String name, OperationCounter rejected, String sql, long user) {
    db.query(
        sql,
        (org.springframework.jdbc.core.RowCallbackHandler)
            rs -> {
              if (rs.getLong(2) >= limit.perUser()) {
                rejected.increment();
                throw new BusinessException(
                    ErrorCode.USER_QUEUE_FULL,
                    "你已有 " + limit.perUser() + " 个" + name + "任务，请等其中一个完成后再提交");
              }
              if (rs.getLong(1) >= limit.total()) {
                rejected.increment();
                throw new BusinessException(ErrorCode.QUEUE_FULL, name + "队列已满，请稍后再试");
              }
            },
        user);
  }
}
