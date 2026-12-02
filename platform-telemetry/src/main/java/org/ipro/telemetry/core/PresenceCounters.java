package org.ipro.telemetry.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Accessed only under the owning login monitor. */
final class PresenceCounters {
    private static final int MINUTES = 15;
    private static final int MAX_OCCURRENCES = 1024;
    private static final long MINUTE_NANOS = TimeUnit.MINUTES.toNanos(1);
    private final Bucket[] buckets = new Bucket[MINUTES];
    private final Set<String> occurrences = new HashSet<>();
    private long lastMinute = Long.MIN_VALUE;

    void slow(long now) {
        bucket(now).slow++;
    }

    void error(long now, String occurrence) {
        Bucket bucket = bucket(now);
        if (occurrences.contains(occurrence)) return;
        if (occurrences.size() == MAX_OCCURRENCES) {
            bucket.limited = true;
            return;
        }
        occurrences.add(occurrence);
        bucket.errors.add(occurrence);
    }

    LocalPresenceRegistry.Counters snapshot(long now) {
        advance(now);
        long slow = 0;
        boolean limited = false;
        for (Bucket bucket : buckets) {
            if (bucket == null) continue;
            slow += bucket.slow;
            limited |= bucket.limited;
        }
        return new LocalPresenceRegistry.Counters(slow, (long) occurrences.size(), limited);
    }

    private Bucket bucket(long now) {
        long minute = advance(now);
        int slot = Math.floorMod(minute, MINUTES);
        if (buckets[slot] == null) buckets[slot] = new Bucket(minute);
        return buckets[slot];
    }

    private long advance(long now) {
        long minute = Math.floorDiv(now, MINUTE_NANOS);
        if (minute != lastMinute) {
            for (int i = 0; i < buckets.length; i++) {
                Bucket bucket = buckets[i];
                if (bucket != null && minute - bucket.minute >= MINUTES) {
                    bucket.errors.forEach(occurrences::remove);
                    buckets[i] = null;
                }
            }
            lastMinute = minute;
        }
        return minute;
    }

    private static final class Bucket {
        private final long minute;
        private final List<String> errors = new ArrayList<>();
        private long slow;
        private boolean limited;

        private Bucket(long minute) {
            this.minute = minute;
        }
    }
}
