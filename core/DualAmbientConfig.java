/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.display.ambient;

import java.util.Objects;

/** Resolved display configuration. All durations are in milliseconds; thresholds are in lux. */
public record DualAmbientConfig(int warmUpMs, int sampleRateMs, int shortHorizonMs,
        int longHorizonMs, int bufferHorizonMs, int weightingInterceptMs, int predictionMs,
        int brightenMs, int smallBrightenMs, int darkenMs, int stepWindowMs,
        int stepExtensionMs, int torchCooldownMs, HysteresisModel hysteresis) {
    public DualAmbientConfig {
        Objects.requireNonNull(hysteresis, "hysteresis");
        if (warmUpMs < 0 || sampleRateMs <= 0 || shortHorizonMs <= 0
                || longHorizonMs < shortHorizonMs || bufferHorizonMs <= 0
                || weightingInterceptMs < longHorizonMs || predictionMs < 0) {
            throw new IllegalArgumentException("Invalid sample rate, warm-up, or filter window");
        }
        if (brightenMs < 0 || smallBrightenMs < 0 || darkenMs < 0
                || stepWindowMs < 0 || stepExtensionMs < 0 || torchCooldownMs < 0) {
            throw new IllegalArgumentException("Negative debounce or guard duration");
        }
    }

    public long retentionMs() {
        return Math.max(Math.max(bufferHorizonMs, longHorizonMs),
                Math.max(Math.max(brightenMs, smallBrightenMs), (long) darkenMs + stepExtensionMs));
    }
}
