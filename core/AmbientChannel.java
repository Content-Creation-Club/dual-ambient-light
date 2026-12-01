/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.display.ambient;

/** One sample-and-hold ALS stream. Timestamps are elapsed milliseconds, never dispatch times. */
final class AmbientChannel {
    private static final long NEVER = Long.MAX_VALUE;

    record Eval(float fast, float slow, boolean brightDue, boolean darkDue, long next) {}

    private final DualAmbientConfig config;
    private long[] time = new long[16];
    private float[] lux = new float[16];
    private int head, size;
    // Only a certified initial on-change cache can be measured before its accounting window.
    private long initialMeasurementMs = -1;
    private HysteresisModel.Thresholds thresholds;

    AmbientChannel(DualAmbientConfig config) {
        this.config = config;
    }

    void clear() {
        head = size = 0;
        initialMeasurementMs = -1;
        thresholds = null;
    }

    boolean hasSamples() { return size != 0; }
    float lastLux() { return size == 0 ? Float.NaN : lux[index(size - 1)]; }
    private int index(int offset) { return (head + offset) % time.length; }

    boolean add(long event, float value) {
        if (!Float.isFinite(value) || value < 0 || event < 0
                || (size != 0 && event < time[index(size - 1)])) return false;
        prune(event);
        if (size == time.length) {
            long[] times = new long[size * 2];
            float[] values = new float[size * 2];
            for (int i = 0; i < size; i++) {
                times[i] = time[index(i)];
                values[i] = lux[index(i)];
            }
            head = 0;
            time = times;
            lux = values;
        }
        int tail = index(size++);
        time[tail] = event;
        lux[tail] = value;
        return true;
    }

    boolean addInitialCache(long measured, long registered, float value) {
        if (size != 0 || measured < 0 || measured > registered || !add(registered, value)) {
            return false;
        }
        initialMeasurementMs = measured;
        return true;
    }

    // Keep the reading spanning the left edge, but keep its real timestamp for history readers.
    private void prune(long now) {
        long cutoff = now - config.retentionMs();
        while (size > 1 && time[index(1)] <= cutoff) {
            initialMeasurementMs = -1;
            head = index(1);
            size--;
        }
    }

    private int firstAt(long cutoff) {
        int first = 0;
        while (first + 1 < size && time[index(first + 1)] <= cutoff) first++;
        return first;
    }

    float[] values(long now) {
        int first = firstAt(now - config.longHorizonMs());
        float[] result = new float[size - first];
        for (int i = 0; i < result.length; i++) result[i] = lux[index(first + i)];
        return result;
    }

    long[] timestamps(long now) {
        int first = firstAt(now - config.longHorizonMs());
        long[] result = new long[size - first];
        for (int i = 0; i < result.length; i++) result[i] = time[index(first + i)];
        if (first == 0 && initialMeasurementMs >= 0) result[0] = initialMeasurementMs;
        return result;
    }

    float fast(long now) { return average(now, config.shortHorizonMs()); }
    float slow(long now) { return average(now, config.longHorizonMs()); }

    private double integral(long offset) {
        return offset * (offset * 0.5 + config.weightingInterceptMs());
    }

    // Integrate the same linear weight as ABC. The debounce history never lengthens this window.
    private float average(long now, int horizon) {
        if (!hasSamples()) return Float.NaN;
        long cutoff = now - horizon;
        int first = firstAt(cutoff);
        if (first == size - 1) return lastLux();
        double sum = 0, total = 0;
        double end = integral(config.predictionMs());
        for (int i = size - 1; i >= first; i--) {
            int at = index(i);
            double start = integral(Math.max(time[at], cutoff) - now);
            double weight = end - start;
            sum += lux[at] * weight;
            total += weight;
            end = start;
        }
        return total == 0 ? lastLux() : (float) (sum / total);
    }

    void anchor(float value) { thresholds = config.hysteresis().at(value); }
    HysteresisModel.Thresholds thresholds() { return thresholds; }

    // The debounce starts at the first *raw* sample strictly across the threshold.
    private long deadline(float threshold, boolean bright, long debounce) {
        long earliest = NEVER;
        for (int i = size - 1; i >= 0; i--) {
            int at = index(i);
            if (bright ? lux[at] <= threshold : lux[at] >= threshold) break;
            earliest = time[at];
        }
        return earliest == NEVER ? NEVER : earliest + debounce;
    }

    Eval evaluate(long now, int darkExtensionMs) {
        prune(now);
        float fast = fast(now), slow = slow(now);
        if (thresholds == null || !hasSamples()) return new Eval(fast, slow, false, false, NEVER);

        // Check both bright deadlines: the fast average can enter the regular band before
        // the small-change deadline, even when an on-change sensor sends no second event.
        float regular = thresholds.bright(), small = thresholds.small(), dark = thresholds.dark();
        long upper = deadline(regular, true, config.brightenMs());
        long middle = small == regular ? NEVER : deadline(small, true, config.smallBrightenMs());
        long lower = deadline(dark, false, (long) config.darkenMs() + darkExtensionMs);
        boolean smallBand = fast < regular && small < regular;
        boolean brightDue = smallBand ? middle <= now && fast >= small && slow >= small
                : upper <= now && fast >= regular && slow >= regular;
        boolean darkDue = lower <= now && fast <= dark;

        long next = Math.min(future(upper, now), Math.min(future(middle, now), future(lower, now)));
        boolean waitingForAverage = (!brightDue && (upper <= now || middle <= now))
                || (!darkDue && lower <= now);
        if (waitingForAverage) {
            long settled = time[index(size - 1)] + config.longHorizonMs();
            if (now < settled) next = Math.min(next, Math.min(settled, now + config.sampleRateMs()));
        }
        return new Eval(fast, slow, brightDue, darkDue, next);
    }

    private static long future(long deadline, long now) { return deadline > now ? deadline : NEVER; }
}
