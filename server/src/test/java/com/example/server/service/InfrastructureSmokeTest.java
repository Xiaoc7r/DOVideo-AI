package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.config.LegacySchemaPreflight;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.utils.MediaProcessRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class InfrastructureSmokeTest {
  @Test
  @EnabledIfEnvironmentVariable(named = "DOVIDEO_MEDIA_IT", matches = "1")
  void realVideoDurationAndStreamDetection(@TempDir Path temp) throws Exception {
    var tools = new MediaProcessRunner(1, 1, "");
    String output = temp.resolve("short.mp4").toString();
    tools.ffmpeg(
        List.of(
            "-y", "-f", "lavfi", "-i", "color=c=black:s=160x90:r=10:d=2", "-c:v", "mpeg4", output),
        null,
        Duration.ofSeconds(30));
    var meta = tools.probe(output);
    assertEquals(2000L, meta.durationMs());
    assertFalse(meta.hasAudio());
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "DOVIDEO_MEDIA_IT", matches = "1")
  void realFfmpegPreservesDeadlineAndReleasesProcessSlot() throws Exception {
    var runner = new MediaProcessRunner(1, 1, "");
    try (var budget = AgentExecutionBudget.open(400)) {
      assertThrows(
          AgentExecutionBudget.DeadlineExceededException.class,
          () ->
              runner.ffmpeg(
                  List.of(
                      "-v",
                      "error",
                      "-re",
                      "-f",
                      "lavfi",
                      "-i",
                      "color=c=black:s=160x90:r=10:d=6",
                      "-f",
                      "null",
                      "-"),
                  null,
                  Duration.ofSeconds(10)));
    }
    runner.ffmpeg(
        List.of(
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=c=black:s=160x90:r=10:d=1",
            "-f",
            "null",
            "-"),
        null,
        Duration.ofSeconds(5));
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "DOVIDEO_IT_PORT", matches = "[0-9]+")
  void freshMigrationsThenIdempotentDeliveryAndLegacyColumns() throws Exception {
    String url =
        "jdbc:mysql://127.0.0.1:"
            + System.getenv("DOVIDEO_IT_PORT")
            + "/dovideo_ci?allowPublicKeyRetrieval=true&useSSL=false";
    var ds =
        new DriverManagerDataSource(
            url,
            System.getenv().getOrDefault("DOVIDEO_IT_USER", "root"),
            System.getenv().getOrDefault("DOVIDEO_IT_PASSWORD", ""));
    var db = new JdbcTemplate(ds);
    assertEquals(
        0,
        db.queryForObject(
            "select count(*) from information_schema.tables where table_schema=database()",
            Integer.class),
        "requires an empty disposable dovideo_ci");
    var fly = Flyway.configure().dataSource(ds).callbacks(new LegacySchemaPreflight()).load();
    assertTrue(fly.migrate().migrationsExecuted >= 11);
    assertEquals(
        java.util.List.of("user_id", "id"),
        db.queryForList(
            """
        SELECT column_name FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='media_files'
        AND index_name='idx_media_user_cursor' ORDER BY seq_in_index
        """,
            String.class));
    assertEquals(0, fly.migrate().migrationsExecuted);
    db.update(
        "INSERT INTO media_files(id,user_id,filename,status,file_path) VALUES(7,1,'test.mp4','COMPLETED','fixture')");
    var mq = mock(RocketMQTemplate.class);
    var runs =
        new AnalysisRuns(db, new ObjectMapper(), new QueueAdmission(db, 128, 16, 64, 4, 64, 10));
    var relay = new AnalysisRelay(db, new ObjectMapper(), mq, "analysis", 8);
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "hash", "中文摘要");
    var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.executeWithoutResult(
                s ->
                    runs.create(
                        "test",
                        msg,
                        () -> {
                          throw new IllegalStateException("stage failed");
                        },
                        null)));
    assertFalse(runs.active("test"));
    tx.executeWithoutResult(s -> runs.create("test", msg, () -> {}, null));
    assertTrue(runs.active("test"));
    doThrow(new IllegalStateException("ambiguous ack"))
        .doNothing()
        .when(mq)
        .convertAndSend(eq("analysis"), any(AnalysisTaskMsg.class));
    relay.tick();
    verifyNoInteractions(mq);
    runs.ready(msg);
    verifyNoInteractions(mq);
    relay.tick();
    assertEquals(1, db.queryForObject("SELECT delivery_seq FROM analysis_runs", Integer.class));
    db.update("UPDATE analysis_runs SET next_send=NOW(3)");
    // Another instance picks up an ambiguous acknowledgement with the original run ID.
    new AnalysisRelay(db, new ObjectMapper(), mq, "analysis", 8).tick();
    verify(mq, times(2))
        .convertAndSend(
            eq("analysis"),
            org.mockito.ArgumentMatchers.<AnalysisTaskMsg>argThat(
                m -> msg.getRunId().equals(m.getRunId()) && "中文摘要".equals(m.getUserGoal())));
    assertEquals(1, runs.begin("test", msg.getRunId()));
    runs.finish(msg.getRunId());
    String old = msg.getRunId();
    tx.executeWithoutResult(s -> runs.create("test", msg, () -> {}, null));
    assertEquals(0, runs.begin("test", old));
    runs.finish(old);
    assertTrue(runs.active("test"));
    assertTrue(runs.expiredUnclaimed().isEmpty());
    db.update("UPDATE analysis_runs SET message=JSON_SET(message,'$.deadlineEpochMs',1)");
    var expired = runs.expiredUnclaimed().getFirst();
    assertEquals(msg.getRunId(), expired.getRunId());
    runs.ready(expired);
    new AnalysisRelay(db, new ObjectMapper(), mq, "analysis", 8).tick();
    verifyNoMoreInteractions(mq);
    var mapper = mock(com.example.server.mapper.FailedAnalysisTaskMapper.class);
    var failures = new FailedAnalysisTaskService(mapper, runs, null);
    var fault = new IllegalStateException("failure");
    doThrow(fault)
        .doReturn(1)
        .when(mapper)
        .insert(any(com.example.server.entity.FailedAnalysisTask.class));
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.executeWithoutResult(
                s -> failures.recordAndFinish(expired, 0, fault, true, () -> {})));
    assertTrue(runs.active("test"));
    assertEquals(1, runs.begin("test", msg.getRunId()));
    assertFalse(
        failures.recordAndFinish(expired, 0, fault, true, () -> fail("claimed while expiring")));
    tx.executeWithoutResult(
        s -> assertTrue(failures.recordAndFinish(msg, 1, fault, false, () -> {})));
    assertFalse(runs.active("test"));
    assertFalse(failures.recordAndFinish(msg, 1, fault, false, () -> fail("duplicate")));
    RelayScenarios.exercise(db, tx, runs);
    AdmissionScenarios.exercise(db, tx);
    new AnalysisLifecycleScenarios().exercise(ds);
    db.execute(
        "ALTER TABLE media_files DROP INDEX idx_media_content_hash,DROP COLUMN content_hash");
    db.execute("ALTER TABLE failed_analysis_tasks DROP COLUMN mode");
    assertEquals(0, fly.migrate().migrationsExecuted);
    db.queryForList("select content_hash from media_files");
    db.queryForList("select mode from failed_analysis_tasks");
    db.execute(
        "ALTER TABLE failed_analysis_tasks MODIFY mode VARCHAR(32) NOT NULL DEFAULT 'OTHER'");
    try (var connection = ds.getConnection()) {
      assertThrows(IllegalStateException.class, () -> LegacySchemaPreflight.prepare(connection));
    }
  }
}
