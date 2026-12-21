package com.example.server.service;

import java.util.List;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** One unique reservation per AI request. Redis I/O stays outside the MySQL admission lock. */
final class AiQuota {
  private static final int USER_REQUESTS_PER_MINUTE = 5;
  private static final int GLOBAL_REQUESTS_PER_MINUTE = 30;
  private static final DefaultRedisScript<Long> RESERVE =
      new DefaultRedisScript<>(
          """
    -- Count unexpired counters from the preceding version during an upgrade.
    for i=1,2 do
      local old=tonumber(redis.call('get',KEYS[i+2]) or '0')
      if old + redis.call('scard',KEYS[i]) >= tonumber(ARGV[i]) then return 0 end
    end
    for i=1,2 do
      local first=redis.call('scard',KEYS[i])==0
      redis.call('sadd',KEYS[i],ARGV[3])
      if first then redis.call('expire',KEYS[i],60) end
    end
    return 1
    """,
          Long.class);
  private static final DefaultRedisScript<Long> REFUND =
      new DefaultRedisScript<>(
          """
    -- SREM cannot refund another request, even after expiry or a repeated cancellation.
    return redis.call('srem',KEYS[1],ARGV[1]) + redis.call('srem',KEYS[2],ARGV[1])
    """,
          Long.class);

  private final StringRedisTemplate redis;

  AiQuota(StringRedisTemplate redis) {
    this.redis = redis;
  }

  record Ticket(List<String> keys, String id) {}

  Ticket reserve(Long userId) {
    String user = "limit:{ai}:user:" + userId, global = "limit:{ai}:global";
    var keys = List.of(user + ":tickets", global + ":tickets", user, global);
    String id = UUID.randomUUID().toString();
    var accepted =
        redis.execute(
            RESERVE,
            keys,
            String.valueOf(USER_REQUESTS_PER_MINUTE),
            String.valueOf(GLOBAL_REQUESTS_PER_MINUTE),
            id);
    return Long.valueOf(1).equals(accepted) ? new Ticket(keys.subList(0, 2), id) : null;
  }

  void refund(Ticket ticket) {
    if (ticket == null) return;
    try {
      redis.execute(REFUND, ticket.keys(), ticket.id());
    } catch (RuntimeException unavailable) {
      // Retain the original rejection. Both reservations expire without manual cleanup.
      OperationCounter.QUOTA_REFUND_ERRORS.increment();
      LoggerFactory.getLogger(AiQuota.class).warn("analysis_quota_refund_unavailable");
    }
  }
}
