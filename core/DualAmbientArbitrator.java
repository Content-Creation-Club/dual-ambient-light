/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.display.ambient;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;

/** Single-threaded dual-channel estimator. All times are elapsed realtime in milliseconds. */
public final class DualAmbientArbitrator {
    public enum Source { INVALID, MAIN, ASSIST }
    public enum Torch { UNKNOWN, OFF, ON }

    /** Only the update flags authorize the host to commit lux or remap screen brightness. */
    public record Decision(Source source, float lux, boolean updateLux, boolean updateBrightness) {}
    public record Transition(long timeMs, Source source, float lux, String reason) {}

    private static final long NEVER = Long.MAX_VALUE;
    private static final Decision INVALID = new Decision(Source.INVALID, Float.NaN, false, false);
    private final DualAmbientConfig config;
    private Session current;
    private Torch torch = Torch.UNKNOWN;
    private long torchEventMs = -1;
    private boolean sawKnownTorch;
    private long assistFromMs = NEVER;

    public DualAmbientArbitrator(DualAmbientConfig config) {
        this.config = Objects.requireNonNull(config);
    }

    /** A session is also the token captured by listeners and timers. Starting replaces it. */
    public Session start(long now, long sensorEnableElapsedMs) {
        if (sensorEnableElapsedMs < 0 || sensorEnableElapsedMs > now) {
            throw new IllegalArgumentException("Invalid sensor enable time: " + sensorEnableElapsedMs);
        }
        if (current != null) current.stop();
        current = new Session(now, sensorEnableElapsedMs + config.warmUpMs());
        return current;
    }

    /** Earliest safe time to register assist. UNKNOWN and ON have no deadline. */
    public long assistAvailableFromMs() {
        return assistFromMs;
    }

    /** The camera guard outlives ALS sessions and reports changes even while ALS is stopped. */
    public Decision torch(long now, Torch state) {
        Objects.requireNonNull(state);
        long watermark = current == null ? torchEventMs : Math.max(torchEventMs, current.now);
        if (now < 0 || now < watermark) {
            if (state == Torch.OFF) return current == null ? INVALID : current.unchanged;
            // A delayed safety signal revokes assist at dispatch, without rewinding a session.
            now = Math.max(0, watermark);
        }
        torchEventMs = now;
        if (state != torch) {
            if (state == Torch.OFF) {
                // Only the first confirmation of a clean camera can start immediately.
                // Reopening after ON or a loss of visibility includes the full cooldown.
                assistFromMs = !sawKnownTorch ? now : now + config.torchCooldownMs() + 1L;
            } else {
                assistFromMs = NEVER;
            }
        }
        if (state != Torch.UNKNOWN) sawKnownTorch = true;
        torch = state;
        if (current == null) return INVALID;
        current.now = now;
        if (state != Torch.OFF) return current.revokeAssist();
        return current.unchanged;
    }

    public final class Session {
        private final long startMs;
        private final long warmUntil;
        private long now;
        private long stepUntil = -1;
        private long next = NEVER;
        private final AmbientChannel main = new AmbientChannel(config);
        private final AmbientChannel assist = new AmbientChannel(config);
        private Decision unchanged = INVALID;
        private int rejectedMain;
        private int rejectedAssist;
        private int contaminatedAssist;
        private final ArrayDeque<Transition> trace = new ArrayDeque<>();

        private Session(long startMs, long warmUntil) {
            this.startMs = this.now = startMs;
            this.warmUntil = warmUntil;
        }

        public void stop() {
            if (current != this) return;
            current = null;
            main.clear();
            assist.clear();
            unchanged = INVALID;
            next = NEVER;
        }

        public Source source() { return unchanged.source(); }
        public long nextEvaluationMs() { return next; }
        public float lastMainLux() { return main.lastLux(); }
        public float[] mainHistoryValues() { return main.values(now); }
        public long[] mainHistoryTimestamps() { return main.timestamps(now); }
        public HysteresisModel.Thresholds mainThresholds() { return main.thresholds(); }
        public HysteresisModel.Thresholds assistThresholds() { return assist.thresholds(); }
        public List<Transition> trace() { return List.copyOf(trace); }
        public int rejectedMainSamples() { return rejectedMain; }
        public int rejectedAssistSamples() { return rejectedAssist; }
        public int contaminatedAssistSamples() { return contaminatedAssist; }

        public Decision main(long now, long event, float lux) {
            if (!advance(now)) return unchanged;
            if (event < startMs || event > now || !main.add(event, lux)) {
                rejectedMain++;
                return unchanged;
            }
            return evaluate();
        }

        /** First current on-change sample delivered to a new physical MAIN registration. */
        public Decision currentMainCache(long now, long event, long registered, float lux) {
            if (!advance(now)) return unchanged;
            if (registered < 0 || registered > now || event > registered
                    || !main.addInitialCache(event, Math.max(startMs, registered), lux)) {
                rejectedMain++;
                return unchanged;
            }
            return evaluate();
        }

        public Decision assist(long now, long event, float lux) {
            return assistSample(now, event, event, lux);
        }

        /**
         * Initial on-change replay from a sensor the host knows was continuously active.
         * Test the real timestamp against contamination; only time since registration counts
         * toward the new listener's debounce. A cached sample never overwrites a live reading.
         */
        public Decision currentAssistCache(long now, long event, long registered, float lux) {
            if (!advance(now)) return unchanged;
            if (assist.hasSamples() || event > registered) {
                rejectedAssist++;
                return unchanged;
            }
            return assistSample(now, event, registered, lux);
        }

        private Decision assistSample(long now, long event, long accountedFrom, float lux) {
            if (!advance(now)) return unchanged;
            if (event < 0 || accountedFrom < startMs || accountedFrom > now) {
                rejectedAssist++;
                return unchanged;
            }
            if (torch != Torch.OFF || event < assistFromMs) {
                contaminatedAssist++;
                return unchanged;
            }
            if (!assist.add(accountedFrom, lux)) {
                rejectedAssist++;
                return unchanged;
            }
            return evaluate();
        }

        public Decision step(long now) {
            if (!advance(now)) return unchanged;
            stepUntil = now + config.stepWindowMs();
            return evaluate();
        }

        public Decision tick(long now) {
            if (!advance(now)) return unchanged;
            return evaluate();
        }

        private boolean advance(long at) {
            if (current != this || at < now) return false;
            now = at;
            return true;
        }

        private Decision revokeAssist() {
            assist.clear();
            if (source() != Source.ASSIST) return evaluate();
            if (!main.hasSamples() || now < warmUntil) {
                unchanged = INVALID;
                return evaluate();
            }
            float lux = main.fast(now);
            main.anchor(lux);
            schedule(main.evaluate(now, darkExtension()).next(), NEVER);
            return publish(Source.MAIN, lux, "assist-revoked");
        }

        private Decision evaluate() {
            if (now < warmUntil) {
                next = main.hasSamples() || assist.hasSamples() ? warmUntil : NEVER;
                return unchanged;
            }

            var a = assist.hasSamples() ? assist.evaluate(now, 0) : null;
            boolean firstAssist = a != null && assist.thresholds() == null;
            if (!main.hasSamples()) {
                // Rear can establish its own hysteresis before MAIN arrives, but cannot
                // publish the display's initial lux by itself.
                if (a != null && (firstAssist || a.brightDue() || a.darkDue())) {
                    assist.anchor(a.fast());
                    a = assist.evaluate(now, 0);
                }
                next = a == null ? NEVER : a.next();
                return unchanged;
            }

            int extension = darkExtension();
            var m = main.evaluate(now, extension);
            float mf = m.fast(), af = a == null ? Float.NaN : a.fast();
            Source winner = source();
            String reason = null;
            boolean mainAnchored = false, anchorAssist = firstAssist;
            if (winner == Source.INVALID) {
                winner = af > mf ? Source.ASSIST : Source.MAIN;
                if (winner == Source.ASSIST) anchorAssist = true;
                reason = "wake";
                main.anchor(mf);
                mainAnchored = true;
            } else {
                if (m.brightDue() || m.darkDue()) {
                    // Even when assist keeps ownership, MAIN advances its own thresholds.
                    main.anchor(mf);
                    mainAnchored = true;
                    if (a == null || mf >= af || (m.brightDue() && winner == Source.MAIN)) {
                        winner = Source.MAIN;
                        reason = m.brightDue() ? "main-bright" : "main-dark";
                    } else if (m.darkDue() && winner == Source.MAIN) {
                        winner = Source.ASSIST;
                        anchorAssist = true;
                        reason = "main-dark-handoff";
                    }
                }

                if (a != null && (firstAssist || a.brightDue() || a.darkDue())) {
                    if (winner == Source.MAIN) {
                        float threshold = main.thresholds().bright();
                        if (af > threshold && a.slow() > threshold) {
                            winner = Source.ASSIST;
                            reason = "assist-overtake";
                        }
                    } else if (af <= mf) {
                        winner = Source.MAIN;
                        if (!mainAnchored) main.anchor(mf);
                        mainAnchored = true;
                        reason = "main-regain";
                    } else if (reason == null) {
                        reason = "assist-transition";
                    }
                    anchorAssist = true;
                }
            }

            if (mainAnchored) m = main.evaluate(now, extension);
            if (anchorAssist) {
                assist.anchor(af);
                a = assist.evaluate(now, 0);
            }
            schedule(m.next(), a == null ? NEVER : a.next());
            return reason == null ? unchanged
                    : publish(winner, winner == Source.MAIN ? mf : af, reason);
        }

        private int darkExtension() {
            return now < stepUntil ? config.stepExtensionMs() : 0;
        }

        private void schedule(long mainNext, long assistNext) {
            next = Math.min(mainNext, assistNext);
            if (darkExtension() != 0 && main.lastLux() < main.thresholds().dark()) {
                next = Math.min(next, stepUntil);
            }
        }

        private Decision publish(Source winner, float lux, String reason) {
            if (trace.size() == 32) trace.removeFirst();
            trace.addLast(new Transition(now, winner, lux, reason));
            unchanged = new Decision(winner, lux, false, false);
            return new Decision(winner, lux, true, true);
        }
    }
}
