/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.display.ambient;

import java.util.Arrays;
import java.util.Objects;

/** Absolute lux thresholds for a channel's last accepted estimate. */
@FunctionalInterface
public interface HysteresisModel {
    record Thresholds(float bright, float small, float dark) {
        public Thresholds {
            if (!Float.isFinite(bright) || !Float.isFinite(small) || !Float.isFinite(dark)
                    || small < 0 || bright < small || dark < 0) {
                throw new IllegalArgumentException("Invalid lux thresholds");
            }
        }
    }

    Thresholds at(float lux);

    @FunctionalInterface
    interface Threshold {
        float at(float lux);
    }

    /** The host supplies its display's native thresholds; there is no small-brightening band. */
    static HysteresisModel delegated(Threshold bright, Threshold dark) {
        Objects.requireNonNull(bright);
        Objects.requireNonNull(dark);
        return lux -> {
            float upper = bright.at(lux);
            return new Thresholds(upper, upper, dark.at(lux));
        };
    }

    /** Above the configured bypass, a one-lux increment replaces both brightening curves. */
    static HysteresisModel spline(Curve bright, Curve small, Curve dark, float bypassAboveLux) {
        Objects.requireNonNull(bright);
        Objects.requireNonNull(small);
        Objects.requireNonNull(dark);
        if (!(bypassAboveLux >= 0)) throw new IllegalArgumentException("Invalid bypass lux");
        return lux -> lux > bypassAboveLux
                ? new Thresholds(lux + 1, lux + 1, dark.at(lux))
                : new Thresholds(bright.at(lux), small.at(lux), dark.at(lux));
    }

    /** Piecewise linear interpolation; outside the measured range use the nearest endpoint. */
    final class Curve implements Threshold {
        private final float[] x;
        private final float[] y;

        public Curve(float[] x, float[] y) {
            this.x = x.clone();
            this.y = y.clone();
            if (x.length < 2 || x.length != y.length) {
                throw new IllegalArgumentException("A curve needs at least two pairs");
            }
            for (int i = 0; i < x.length; i++) {
                if (!Float.isFinite(this.x[i]) || !Float.isFinite(this.y[i])
                        || this.x[i] < 0 || this.y[i] < 0 || (i > 0 && this.x[i] <= this.x[i - 1])) {
                    throw new IllegalArgumentException("Invalid curve point " + i
                            + ": x=" + this.x[i] + ", y=" + this.y[i]);
                }
            }
        }

        @Override
        public float at(float lux) {
            if (Float.isNaN(lux)) return Float.NaN;
            if (lux <= x[0]) return y[0];
            if (lux >= x[x.length - 1]) return y[y.length - 1];
            int i = Arrays.binarySearch(x, lux);
            if (i >= 0) return y[i];
            i = -i - 2;
            return y[i] + (lux - x[i]) / (x[i + 1] - x[i]) * (y[i + 1] - y[i]);
        }
    }
}
