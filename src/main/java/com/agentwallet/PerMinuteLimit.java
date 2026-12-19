package com.agentwallet;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** At most {@code perMinute} calls per key in any 60-second window; 0 or less turns the limit off. */
final class PerMinuteLimit {

    private final int perMinute;
    private final Map<String, Deque<Long>> calls = new ConcurrentHashMap<>();

    PerMinuteLimit(int perMinute) {
        this.perMinute = perMinute;
    }

    /** Records a call for {@code key} at {@code nowMillis}; false (and not recorded) when the key is over its limit. */
    boolean allow(String key, long nowMillis) {
        if (perMinute <= 0) return true;
        long cutoff = nowMillis - 60_000;
        // ponytail: one entry per client address, pruned only past 10k entries; fine for a demo server
        if (calls.size() > 10_000) calls.values().removeIf(d -> { synchronized (d) { Long last = d.peekLast(); return last == null || last <= cutoff; } });
        Deque<Long> d = calls.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (d) {
            while (!d.isEmpty() && d.peekFirst() <= cutoff) d.pollFirst();
            if (d.size() >= perMinute) return false;
            d.addLast(nowMillis);
            return true;
        }
    }
}
