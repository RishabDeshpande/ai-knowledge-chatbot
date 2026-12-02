package com.company.chatbot.ratelimit;

import com.company.chatbot.config.RateLimitProperties;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Bucket4j token bucket per user/IP: {@code requests-per-minute} requests, refilled every minute. */
@Service
public class RateLimitService {

    public record Result(boolean allowed, long remaining, long retryAfterSeconds, int limit) { }

    private record Entry(Bucket bucket, long[] lastSeen) { }

    private final RateLimitProperties properties;
    private final Map<String, Entry> buckets = new ConcurrentHashMap<>();

    public RateLimitService(RateLimitProperties properties) {
        this.properties = properties;
    }

    public Result tryConsume(String key) {
        int limit = properties.getRequestsPerMinute();
        if (!properties.isEnabled() || limit <= 0) {
            return new Result(true, Long.MAX_VALUE, 0, limit);
        }
        Entry entry = buckets.computeIfAbsent(key, k -> new Entry(newBucket(limit), new long[1]));
        entry.lastSeen()[0] = System.currentTimeMillis();
        ConsumptionProbe probe = entry.bucket().tryConsumeAndReturnRemaining(1);
        long retry = probe.isConsumed() ? 0 : Math.max(1, Duration.ofNanos(probe.getNanosToWaitForRefill()).toSeconds() + 1);
        return new Result(probe.isConsumed(), probe.getRemainingTokens(), retry, limit);
    }

    private static Bucket newBucket(int limit) {
        return Bucket.builder()
                .addLimit(Bandwidth.builder().capacity(limit).refillIntervally(limit, Duration.ofMinutes(1)).build())
                .build();
    }

    /** Forget buckets that were idle for 10 minutes (they would be full again anyway). */
    @Scheduled(fixedDelay = 300_000)
    public void evictIdle() {
        long cutoff = System.currentTimeMillis() - Duration.ofMinutes(10).toMillis();
        buckets.entrySet().removeIf(e -> e.getValue().lastSeen()[0] < cutoff);
    }

    /** Test hook. */
    public void reset() {
        buckets.clear();
    }
}
