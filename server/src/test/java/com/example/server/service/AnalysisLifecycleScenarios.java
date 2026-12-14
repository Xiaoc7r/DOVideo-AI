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
    var runs = tx(new AnalysisRuns(db, json, mq, "test"));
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
    var media =
        tx(new MediaService(clean, mapper, redis, store, json, cp, telemetry, vectors, contexts));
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
    cp.saveContext(
        6L,
        new VideoContext(
            "test", goal, List.of(new VideoContext.VideoSegment(0, 60000, "control", null, null))));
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
    runs.stop();
  }
}
