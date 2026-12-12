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
  @EnabledIfEnvironmentVariable(named = "DOVIDEO_IT_PORT", matches = "[0-9]+")
  void freshMigrationsThenIdempotentDeliveryAndLegacyColumns() throws Exception {
    String url =
        "jdbc:mysql://127.0.0.1:"
            + System.getenv("DOVIDEO_IT_PORT")
            + "/dovideo_ci?allowPublicKeyRetrieval=true&useSSL=false";
    var ds =
        new DriverManagerDataSource(
            url, "root", System.getenv().getOrDefault("DOVIDEO_IT_PASSWORD", ""));
    var db = new JdbcTemplate(ds);
    assertEquals(
        0,
        db.queryForObject(
            "select count(*) from information_schema.tables where table_schema=database()",
            Integer.class),
        "requires an empty disposable dovideo_ci");
    var fly = Flyway.configure().dataSource(ds).callbacks(new LegacySchemaPreflight()).load();
    assertTrue(fly.migrate().migrationsExecuted >= 6);
    assertEquals(0, fly.migrate().migrationsExecuted);
    db.update(
        "INSERT INTO media_files(id,user_id,filename,status,file_path) VALUES(7,1,'test.mp4','COMPLETED','fixture')");
    var mq = mock(RocketMQTemplate.class);
    var runs = new AnalysisRuns(db, new ObjectMapper(), mq, "analysis");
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
    runs.dispatch(msg);
    db.update("UPDATE analysis_runs SET next_send=NOW(3)");
    runs.retry();
    verify(mq, times(2))
        .convertAndSend(
            eq("analysis"),
            org.mockito.ArgumentMatchers.<AnalysisTaskMsg>argThat(
                m -> msg.getRunId().equals(m.getRunId()) && "中文摘要".equals(m.getUserGoal())));
    assertEquals(1, runs.begin("test", msg.getRunId()));
    runs.finish(msg.getRunId());
    String old = msg.getRunId();
    runs.create("test", msg, () -> {}, null);
    assertEquals(0, runs.begin("test", old));
    runs.finish(old);
    assertTrue(runs.active("test"));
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
