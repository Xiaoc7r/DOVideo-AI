package com.example.server.service.mode;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.utils.DeepSeekUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.redisson.api.*;

class ModeRouterTest {
  private final DeepSeekUtils model = mock(DeepSeekUtils.class);
  private final RedissonClient redis = mock(RedissonClient.class);
  private final ModeRouter router = new ModeRouter(model, redis);

  @ParameterizedTest
  @EnumSource(AnalysisMode.class)
  void concreteModeHasFallbackReason(AnalysisMode mode) {
    when(model.classifyMode("goal"))
        .thenReturn(new ModeClassification(mode.name().toLowerCase(java.util.Locale.ROOT), null));
    var actual = router.route("  goal  ");
    assertEquals(mode, actual.mode());
    assertFalse(actual.reason().isBlank());
  }

  @Test
  void nullInvalidOrUnavailableModelReturnsGeneral() {
    when(model.classifyMode("goal"))
        .thenReturn(null, new ModeClassification("AUTO", ""))
        .thenThrow(new IllegalStateException("busy"));
    for (int i = 0; i < 3; i++) assertEquals(AnalysisMode.GENERAL, router.route("goal").mode());
  }

  @Test
  void blankGoalsDoNotUseQuota() {
    assertEquals(AnalysisMode.GENERAL, router.route("  ", 1L).mode());
    assertEquals(AnalysisMode.GENERAL, router.route(null, 1L).mode());
    verifyNoInteractions(model, redis);
  }

  @Test
  void bothQuotasAreRequiredAndNoModelCallsWhenRedisIsDown() {
    var user = mock(RRateLimiter.class);
    var global = mock(RRateLimiter.class);
    when(redis.getRateLimiter("limit:ai:route:user:7")).thenReturn(user);
    when(redis.getRateLimiter("limit:ai:route:global")).thenReturn(global);
    when(user.tryAcquire())
        .thenReturn(false, true, true)
        .thenThrow(new IllegalStateException("offline"));
    when(global.tryAcquire()).thenReturn(false, true);
    assertEquals(AnalysisMode.GENERAL, router.route("goal", null).mode());
    assertEquals(AnalysisMode.GENERAL, router.route("goal", 7L).mode());
    verifyNoInteractions(global);
    assertEquals(AnalysisMode.GENERAL, router.route("goal", 7L).mode());
    verifyNoInteractions(model);
    when(model.classifyMode("goal")).thenReturn(new ModeClassification("LEARNING", "lesson"));
    assertEquals(AnalysisMode.LEARNING, router.route("goal", 7L).mode());
    assertEquals(AnalysisMode.GENERAL, router.route("goal", 7L).mode());
    verify(model).classifyMode("goal");
  }
}
