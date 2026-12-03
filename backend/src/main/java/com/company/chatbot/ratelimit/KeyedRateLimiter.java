package com.company.chatbot.ratelimit;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory Bucket4j token buckets, one per key (user id, IP address, e-mail, or a single "global" key):
 * {@code capacity} requests per {@code period}, refilled in full at the end of each period.
 * <p>
 * Storage is bounded: at most {@code maxKeys} buckets. A bucket idle for a whole period is full again, so dropping it
 * loses nothing; idle buckets are evicted periodically and whenever the map is full. If the map is still full (more
 * than {@code maxKeys} distinct keys active within one period, e.g. a flood from many addresses), a NEW key is refused
 * (fail closed) until space frees up; keys already tracked are unaffected. The global limit still applies.
 */
public final class KeyedRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(KeyedRateLimiter.class);

    /** remaining = tokens left after this request; retryAfterSeconds = 0 when allowed. */
    public record Decision(boolean allowed, long remaining, long retryAfterSeconds, long limit) { }

    private static final class Entry {
        final Bucket bucket;
        volatile long lastSeen;

        Entry(Bucket bucket) {
            this.bucket = bucket;
        }
    }

    private final String name;
    private final long capacity;
    private final Duration period;
    private final int maxKeys;
    private final Map<String, Entry> buckets = new ConcurrentHashMap<>();
    private volatile long lastFullWarning;

    /** @param capacity requests per period; 0 or less disables this limiter */
    public KeyedRateLimiter(String name, long capacity, Duration period, int maxKeys) {
        this.name = name;
        this.capacity = capacity;
        this.period = period;
        this.maxKeys = Math.max(1, maxKeys);
    }

    public boolean enabled() {
        return capacity > 0;
    }

    public long limit() {
        return capacity;
    }

    public Decision tryConsume(String key) {
        if (!enabled()) {
            return new Decision(true, Long.MAX_VALUE, 0, capacity);
        }
        Entry entry = buckets.get(key);
        if (entry == null) {
            if (buckets.size() >= maxKeys) {
                evictIdle();
            }
            if (buckets.size() >= maxKeys) {
                warnFull();
                return new Decision(false, 0, Math.max(1, period.toSeconds()), capacity);
            }
            entry = buckets.computeIfAbsent(key, k -> new Entry(newBucket()));
        }
        entry.lastSeen = System.nanoTime();
        ConsumptionProbe probe = entry.bucket.tryConsumeAndReturnRemaining(1);
        long retry = probe.isConsumed() ? 0 : Math.max(1, (probe.getNanosToWaitForRefill() + 999_999_999L) / 1_000_000_000L);
        return new Decision(probe.isConsumed(), probe.getRemainingTokens(), retry, capacity);
    }

    /** Gives back the token of a request that a later limiter rejected (so only admitted requests count). */
    public void refund(String key) {
        Entry entry = buckets.get(key);
        if (entry != null) {
            entry.bucket.addTokens(1);
        }
    }

    /** Drops buckets that were idle for a whole period (they are full again). */
    public void evictIdle() {
        long cutoff = System.nanoTime() - period.toNanos();
        buckets.entrySet().removeIf(e -> e.getValue().lastSeen - cutoff < 0);
    }

    public int trackedKeys() {
        return buckets.size();
    }

    public void reset() {
        buckets.clear();
    }

    private Bucket newBucket() {
        return Bucket.builder()
                .addLimit(Bandwidth.builder().capacity(capacity).refillIntervally(capacity, period).build())
                .build();
    }

    private void warnFull() {
        long now = System.nanoTime();
        if (now - lastFullWarning > Duration.ofMinutes(1).toNanos()) {
            lastFullWarning = now;
            log.warn("Rate limiter '{}' tracks {} keys (the maximum); new keys are refused until idle keys expire", name, maxKeys);
        }
    }
}
