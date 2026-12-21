package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.example.server.consumer.VideoAnalysisConsumer;
import com.example.server.dto.*;
import com.example.server.mapper.*;
import com.example.server.service.mode.*;
import com.example.server.utils.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.mybatis.spring.SqlSessionTemplate;
import org.redisson.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

final class AnalysisLifecycleScenarios {
  JdbcTemplate db;
  DataSourceTransactionManager tm;
  final String goal = "原目标";
  final AnalysisMode mode = AnalysisMode.GENERAL;

  @SuppressWarnings("unchecked")
  <T> T tx(T service) {
    var f = new ProxyFactory(service);
    f.setProxyTargetClass(true);
    var advice = new TransactionInterceptor();
    advice.setTransactionManager(tm);
    advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
    advice.afterPropertiesSet();
    f.addAdvice(advice);
    return (T) f.getProxy();
  }

  int count(String table, long media) {
    return db.queryForObject(
        "SELECT COUNT(*) FROM "
            + table
            + " WHERE "
            + (table.equals("media_files") ? "id" : "media_id")
            + "=?",
        Integer.class,
        media);
  }

  void assertDeleted(long id) {
    for (String table :
        List.of(
            "media_files",
            "analysis_runs",
            "analysis_latest",
            "failed_analysis_tasks",
            "agent_checkpoints",
            "media_cleanup")) assertEquals(0, count(table, id), table);
  }

  String key(long id) {
    return AnalysisTaskKeys.active(
        AnalysisTaskKeys.mediaScope(id), AnalysisTaskKeys.goalDigest(goal, mode));
  }

  AnalysisTaskMsg start(long id, boolean revision, AnalysisRuns runs, AgentCheckpointService cp) {
    db.update(
        "INSERT INTO media_files(id,user_id,filename,status,file_path)"
            + " VALUES(?,1,'test.mp4','COMPLETED',?)",
        id,
        "fixture" + id);
    if (revision)
      cp.saveResult(
          id,
          new AgentState(
              goal,
              null,
              new AnalysisResult("OLD", List.of("上次报告"), List.of(), null, null),
              new AgentState.CriticResult(true, null, null, null, null),
              1));
    var msg =
        new AnalysisTaskMsg(
            id,
            revision ? AnalysisTaskMsg.REVISE_ANALYSIS : AnalysisTaskMsg.START_ANALYSIS,
            "media-" + id,
            goal);
    runs.create(
        key(id),
        msg,
        () -> {
          if (revision) cp.stageRevision(id, goal, new AgentState.AgentPlan("新计划", List.of("修订")));
          cp.saveStage(id, goal, mode, TaskStage.QUEUED);
        },
        null);
    return msg;
  }

  void expire(long id, QueuedAnalysisExpiry expiry) {
    db.update(
        "UPDATE analysis_runs SET next_send=NOW(3), message=JSON_SET(message,'$.deadlineEpochMs',1)"
            + " WHERE media_id=?",
        id);
    expiry.expire();
  }

  void exercise(javax.sql.DataSource ds) throws Exception {
    db = new JdbcTemplate(ds);
    tm = new DataSourceTransactionManager(ds);
    var bean = new MybatisSqlSessionFactoryBean();
    bean.setDataSource(ds);
    var cfg = new MybatisConfiguration();
    cfg.setMapUnderscoreToCamelCase(true);
    cfg.addMapper(MediaFileMapper.class);
    cfg.addMapper(AgentCheckpointMapper.class);
    cfg.addMapper(FailedAnalysisTaskMapper.class);
    bean.setConfiguration(cfg);
    var s = new SqlSessionTemplate(bean.getObject());
    var mapper = s.getMapper(MediaFileMapper.class);
    var json = new ObjectMapper();
    var mq = mock(RocketMQTemplate.class);
    var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
    when(redis.opsForSet().members(anyString())).thenReturn(Set.of());
    var events = mock(TaskEventService.class);
    var cp =
        tx(
            new AgentCheckpointService(
                redis,
                json,
                tx(
                    new com.example.server.repository.AgentCheckpointRepository(
                        redis, json, s.getMapper(AgentCheckpointMapper.class)))));
    var runs = tx(new AnalysisRuns(db, json, new QueueAdmission(db, 128, 16, 64, 4, 64, 10)));
    var failures =
        tx(
            new FailedAnalysisTaskService(
                s.getMapper(FailedAnalysisTaskMapper.class), runs, events));
    var expiry = new QueuedAnalysisExpiry(runs, failures, cp, events);
    var status =
        new AnalysisStatusService(
            cp, new AnalysisDispatchService(null, null, redis, runs, events, cp));
    var store = mock(MinioUtils.class);
    var vectors = mock(QdrantVectorStore.class);
    var contexts = mock(VideoContextService.class);
    var telemetry = mock(AgentTelemetry.class);
    var clean = new MediaCleanup(db, store, vectors, json);
    var media = tx(new MediaService(clean, mapper, redis, store, cp, telemetry, vectors, contexts));
    var locks = mock(RedissonClient.class);
    var lock = mock(RLock.class);
    when(locks.getLock(anyString())).thenReturn(lock);
    when(lock.tryLock()).thenReturn(true);
    when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);
    var agent = mock(AgentLoopService.class);
    var ai =
        new AiService(
            mapper,
            contexts,
            null,
            agent,
            cp,
            telemetry,
            media,
            events,
            locks,
            redis,
            new ModeRegistry(),
            null,
            json);
    var consumer =
        new VideoAnalysisConsumer(
            runs, ai, locks, redis, cp, mq, failures, media, events, "dead", 2);
    start(6L, false, runs, cp);
    runs.finish(runs.currentId(key(6L)));
    when(store.isManagedFile(anyString(), eq("evidence-frames"))).thenReturn(true);
    var retired = "http://fixture/evidence-frames/retired";
    var retained = "http://fixture/evidence-frames/retained";
    cp.saveContext(
        6L,
        new VideoContext(
            "test",
            goal,
            List.of(
                new VideoContext.VideoSegment(
                    0, 60000, "partial", null, List.of(retired, retained)))));
    cp.saveContext(
        6L,
        new VideoContext(
            "test",
            goal,
            List.of(new VideoContext.VideoSegment(0, 60000, "control", null, List.of(retained)))));
    clean.sweepWrites();
    verify(store).removeFile(retired);
    verify(store, never()).removeFile(retained);
    assertEquals(0, count("artifact_writes", 6L));
    media.deleteOwnedMedia(6L, 1L);
    clean.retry();
    assertDeleted(6L);
    start(3L, false, runs, cp);
    media.deleteOwnedMedia(3L, 1L);
    clean.retry();
    assertDeleted(3L);
    expire(3L, expiry);
    assertDeleted(3L);
    var msg = start(4L, false, runs, cp);
    when(contexts.build(eq("fixture4"), eq(goal), any()))
        .thenAnswer(
            i -> {
              media.deleteOwnedMedia(4L, 1L);
              clean.retry();
              assertDeleted(4L);
              return new VideoContext(
                  "fixture4",
                  goal,
                  List.of(
                      new VideoContext.VideoSegment(
                          0,
                          60000,
                          "private sample transcript",
                          null,
                          List.of("http://fixture/evidence-frames/one"))));
            });
    when(agent.run(eq(4L), any(), any()))
        .thenThrow(new IllegalStateException("simulated model failure"));
    consumer.onMessage(msg);
    consumer.onMessage(msg);
    verifyNoInteractions(agent);
    clean.retry();
    assertDeleted(4L);
    var claimed = start(5L, false, runs, cp);
    assertEquals(1, runs.begin(key(5L), claimed.getRunId()));
    var old = new RunContext(5L, claimed.getRunId(), 1);
    assertTrue(runs.renew(old.id(), 1));
    assertEquals(0, runs.begin(key(5L), old.id()));
    runs.charge(old, 70, 0.125);
    db.update("UPDATE analysis_runs SET lease_until=NOW(3)-INTERVAL 1 SECOND WHERE media_id=5");
    try (var expired = RunContext.bind(claimed, 1)) {
      runs.finish(old.id());
      assertTrue(runs.active(key(5L)));
      assertThrows(java.util.NoSuchElementException.class, () -> cp.cancelStagedRevision(5L, goal));
    }
    assertEquals(2, runs.begin(key(5L), old.id()));
    assertEquals(70, runs.usage(new RunContext(5L, old.id(), 2)).estimatedTokens());
    assertEquals(0.125, runs.usage(old).estimatedCost());
    assertThrows(IllegalStateException.class, () -> runs.charge(old, 1, 0));
    try (var ignored = RunContext.bind(claimed, 1)) {
      assertThrows(
          java.util.NoSuchElementException.class,
          () -> cp.saveStage(5L, goal, TaskStage.CONSUMING));
      runs.finish(old.id());
    }
    assertTrue(runs.active(key(5L)));
    expire(5L, expiry);
    assertTrue(runs.active(key(5L)));
    db.update("UPDATE analysis_runs SET lease_until=NOW(3)-INTERVAL 1 SECOND WHERE media_id=5");
    expiry.expire();
    assertFalse(runs.active(key(5L)));
    assertEquals(1, count("failed_analysis_tasks", 5L));

    var writes = tx(new ArtifactWrites(db));
    var a = writes.reserve(5L, "http://fixture/evidence-frames/test");
    var b = writes.reserve(5L, null);
    media.deleteOwnedMedia(5L, 1L);
    clean.retry();
    writes.settled(a);
    writes.settled(b);
    doThrow(new IllegalStateException("offline"))
        .doNothing()
        .when(store)
        .removeFile("http://fixture/evidence-frames/test");
    clean.sweepWrites();
    assertEquals(1, count("artifact_writes", 5L));
    db.update("UPDATE artifact_writes SET due=NOW(3)");
    clean.sweepWrites();
    verify(store, times(2)).removeFile("http://fixture/evidence-frames/test");
    verify(vectors, atLeast(2)).deleteMedia(5L);
    assertEquals(0, count("artifact_writes", 5L));
    assertDeleted(5L);
    for (long id : List.of(1L, 2L)) {
      var message = start(id, id == 2, runs, cp);
      assertEquals(TaskStatus.State.QUEUED, status.current(id, goal).state());
      expire(id, expiry);
      var snapshot = status.snapshot(id, goal, mode);
      assertEquals(message.getRunId(), snapshot.runId());
      assertEquals(TaskStatus.State.FAILED, snapshot.state());
      assertEquals(TaskStage.DISPATCH_FAILED, snapshot.stage());
      if (id == 2) {
        assertTrue(snapshot.result().contains("OLD"));
        assertTrue(snapshot.message().contains("上次"));
      }
    }
    var prev = start(8L, false, runs, cp);
    var next = new AnalysisTaskMsg(8L, AnalysisTaskMsg.START_ANALYSIS, "media-8", goal);
    var sender = new TaskEventService(redis, json);
    org.springframework.test.util.ReflectionTestUtils.setField(sender, "runs", runs);
    var sent = new java.util.concurrent.atomic.AtomicReference<String>();
    doAnswer(
            i -> {
              sent.set(i.getArgument(1));
              return 1L;
            })
        .when(redis)
        .convertAndSend(eq(TaskEventService.REDIS_CHANNEL), anyString());
    // Pause between committing the first failure and publishing its event.
    doAnswer(
            i -> {
              runs.create(
                  key(8L), next, () -> cp.saveStage(8L, goal, mode, TaskStage.QUEUED), null);
              sender.publishAnalysis(8L, goal, mode, i.getArgument(3), i.getArgument(4));
              return null;
            })
        .when(events)
        .publishAnalysis(eq(8L), eq(goal), eq(mode), any(), eq(TaskStage.DISPATCH_FAILED));
    expire(8L, new QueuedAnalysisExpiry(runs, failures, cp, events));
    var event = json.readTree(sent.get()).path("event");
    assertEquals(TaskStatus.State.QUEUED, status.current(8L, goal).state());
    assertEquals(prev.getRunId(), event.path("runId").asText());
    assertNotEquals(next.getRunId(), event.path("runId").asText());
    exerciseImports(media, store);
    runs.stop();
  }

  private void exerciseImports(MediaService media, MinioUtils store) throws Exception {
    db.update("INSERT INTO users(id,username,nickname,password) VALUES(1,'test','test','fixture')");
    var tx = new org.springframework.transaction.support.TransactionTemplate(tm);
    var ingest = mock(MediaIngestService.class);
    var paused = new java.util.ArrayDeque<Runnable>();
    var first =
        new LinkImports(
            new QueueAdmission(db, 128, 16, 64, 4, 64, 10),
            db,
            tx,
            ingest,
            media,
            store,
            paused::add);
    var url = "https://example.org/sample";
    String id = first.start(url, 1L).id();
    assertEquals(id, first.start(url, 1L).id());
    assertEquals(1, paused.size());
    assertThrows(NoSuchElementException.class, () -> first.get(2L, id));
    db.update(
        "UPDATE link_imports SET owner_token='lost',attempts=1,available=NOW(3)-INTERVAL 1 SECOND WHERE id=?",
        id);
    var restarted =
        new LinkImports(
            new QueueAdmission(db, 128, 16, 64, 4, 64, 10),
            db,
            tx,
            ingest,
            media,
            store,
            Runnable::run);
    var file = java.nio.file.Files.createTempFile("import-case-", ".mp4");
    try {
      when(ingest.download(eq(url), any()))
          .thenAnswer(
              i -> ((MediaIngestService.Sink) i.getArgument(1)).save(file.toFile(), "hash"));
      when(store.uploadObject(anyString(), any(), anyLong(), anyString()))
          .thenAnswer(i -> "http://fixture/" + i.getArgument(0));
      restarted.recover();
      paused.remove().run();
      var result = restarted.get(1L, id);
      assertEquals("COMPLETED", result.state());
      assertNotNull(result.media());
      verify(ingest, times(1)).download(eq(url), any());
      assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM import_uploads", Integer.class));
      assertEquals(
          0,
          db.queryForObject(
              "SELECT COUNT(*) FROM link_imports WHERE source IS NOT NULL", Integer.class));
      media.deleteOwnedMedia(result.media().id(), 1L);
      assertThrows(NoSuchElementException.class, () -> restarted.get(1L, id));
      db.update("INSERT INTO import_uploads VALUES('lost',NOW(3))");
      restarted.sweep();
      verify(store).removeObject("imports/lost.mp4");
      doThrow(new IllegalArgumentException("invalid")).when(ingest).download(eq(url), any());
      var invalid = restarted.start(url, 1L);
      assertEquals("FAILED", restarted.get(1L, invalid.id()).state());
    } finally {
      java.nio.file.Files.deleteIfExists(file);
    }
  }
}
