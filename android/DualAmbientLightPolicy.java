/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.display.ambient;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Slog;

import com.android.server.display.AmbientLightPolicy;

import java.io.PrintWriter;
import java.util.List;
import java.util.Objects;

import me.sandai.display.ambient.DualAmbientArbitrator.Decision;
import me.sandai.display.ambient.DualAmbientArbitrator.Session;
import me.sandai.display.ambient.DualAmbientArbitrator.Source;
import me.sandai.display.ambient.DualAmbientArbitrator.Torch;
import me.sandai.display.ambient.DualAmbientArbitrator.Transition;
import me.sandai.display.ambient.DualAmbientConfigLoader.Profile;
import me.sandai.display.ambient.DualAmbientConfigLoader.SensorSpec;

/** Owns only the additional ALS inputs. The primary registration and brightness mapping stay in ABC. */
public final class DualAmbientLightPolicy implements AmbientLightPolicy {
    private static final String TAG = "DualAmbientLight";
    private static final long NEVER = Long.MAX_VALUE;
    private static final long NANOS_PER_MS = 1_000_000L;

    private final Handler handler;
    private final SensorManager sensors;
    private final Profile profile;
    private final DualAmbientArbitrator arb;
    private final TorchCameraGuard guard;
    private Callbacks callbacks;
    private Phase active;
    private Torch torch = Torch.UNKNOWN;
    private boolean disposed;
    private volatile DumpState snapshot;

    public DualAmbientLightPolicy(Context context, Handler handler, Environment env) {
        this.handler = handler;
        sensors = context.getSystemService(SensorManager.class);
        profile = DualAmbientConfigLoader.load(env);
        arb = new DualAmbientArbitrator(profile.config());
        guard = profile.torch().enabled()
                ? new TorchCameraGuard(context, handler, profile.torch(), this::onTorch) : null;
        snapshot = new DumpState(false, torch, arb.assistAvailableFromMs(), Source.INVALID,
                Float.NaN, Float.NaN, "off", "off", NEVER, 0, 0, 0, 0, List.of());
    }

    @Override
    public void setCallbacks(Callbacks callbacks) {
        this.callbacks = callbacks;
    }

    @Override
    public void start(long nowElapsedMs, long sensorEnableElapsedMs) {
        checkThread();
        if (disposed || active != null) throw new IllegalStateException("Invalid policy start");
        Objects.requireNonNull(callbacks, "Missing ambient callbacks");
        Phase phase = new Phase(arb.start(nowElapsedMs, sensorEnableElapsedMs));
        active = phase;
        try {
            if (guard != null) {
                try {
                    guard.start();
                } catch (RuntimeException e) {
                    Slog.w(TAG, "Camera monitor unavailable", e);
                    onTorch(Torch.UNKNOWN);
                }
            } else {
                onTorch(Torch.OFF);
            }
            if (active != phase) return;
            phase.startStep();
            phase.syncAssist();
            phase.schedule();
            snapshot();
        } catch (RuntimeException e) {
            if (active == phase) stop();
            throw e;
        }
    }

    @Override
    public void stop() {
        checkThread();
        Phase phase = active;
        if (phase == null) return;
        snapshot(); // Capture the final session before stop() clears its channels.
        active = null; // Invalidate before unregistering: already queued callbacks carry this phase.
        phase.session.stop();
        handler.removeCallbacks(phase);
        unregister(phase.assist);
        unregister(phase.step);
        snapshot();
    }

    @Override
    public void dispose() {
        if (disposed) return;
        stop();
        disposed = true;
        callbacks = null;
        if (guard != null) guard.close();
    }

    @Override
    public void onPrimarySample(long eventElapsedMs, float lux) {
        Phase phase = active;
        if (phase != null) {
            phase.apply(phase.session.main(SystemClock.elapsedRealtime(), eventElapsedMs, lux));
        }
    }

    @Override
    public void onCurrentPrimarySample(long eventElapsedMs, long registeredElapsedMs, float lux) {
        Phase phase = active;
        if (phase != null) {
            phase.apply(phase.session.currentMainCache(SystemClock.elapsedRealtime(),
                    eventElapsedMs, registeredElapsedMs, lux));
        }
    }

    // Delivered by the camera worker onto the ABC handler. Never use the worker's timestamp
    // as the core execution clock. Continue recording torch/cooldown changes between ALS sessions.
    private void onTorch(Torch state) {
        if (disposed) return;
        Phase phase = active;
        try {
            torch = state;
            Decision decision = arb.torch(SystemClock.elapsedRealtime(), state);
            if (phase == null) {
                snapshot();
            } else {
                phase.syncAssist();
                phase.apply(decision);
            }
        } catch (RuntimeException e) {
            if (phase != null) fail(phase, e);
            else throw e;
        }
    }

    @Override
    public float[] getPrimaryHistoryValues() {
        return active == null ? new float[0] : active.session.mainHistoryValues();
    }

    @Override
    public long[] getPrimaryHistoryTimestamps() {
        return active == null ? new long[0] : active.session.mainHistoryTimestamps();
    }

    @Override
    public float getLastPrimaryLux() {
        return active == null ? Float.NaN : active.session.lastMainLux();
    }

    private final class Phase implements Runnable {
        final Session session;
        Input assist, step;
        String assistStatus = "waiting for torch", stepStatus = "disabled";
        boolean triedAssist;
        long deadline = NEVER;
        int droppedInputs;
        float effective = Float.NaN;
        List<Transition> trace = List.of();

        Phase(Session session) { this.session = session; }

        void startStep() {
            if (!profile.stepEnabled()) return;
            try {
                Sensor sensor = sensors.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR);
                if (sensor != null) {
                    step = register(this, sensor, false, SensorManager.SENSOR_DELAY_NORMAL);
                }
                stepStatus = step == null ? "unavailable" : sensor.getName();
            } catch (RuntimeException e) {
                stepStatus = "unavailable";
                Slog.w(TAG, "Cannot subscribe to step detector", e);
            }
        }

        void syncAssist() {
            if (SystemClock.elapsedRealtime() < arb.assistAvailableFromMs()) {
                // A fresh listener after cooldown is a new registration even in the same session.
                Input old = assist;
                assist = null;
                unregister(old);
                triedAssist = false;
                assistStatus = torch == Torch.OFF ? "cooldown" : "waiting for torch";
            } else if (!triedAssist) {
                triedAssist = true;
                try {
                    SensorSpec spec = profile.assist();
                    Sensor sensor = findAssist(spec);
                    if (sensor != null) {
                        assist = register(this, sensor, true, Math.multiplyExact(spec.rateMs(), 1000));
                    }
                    assistStatus = assist == null ? "unavailable" : sensor.getName();
                } catch (RuntimeException e) {
                    assistStatus = "unavailable";
                    Slog.w(TAG, "Cannot subscribe to assist light sensor", e);
                }
            }
        }

        // Rear callbacks and the deadline both publish here; the primary channel is not registered here.
        void apply(Decision d) {
            schedule();
            boolean publish = d.updateLux() || d.updateBrightness();
            if (publish) {
                if (d.updateLux()) effective = d.lux();
                trace = session.trace();
            }
            snapshot();
            if (publish) {
                boolean main = d.source() == Source.MAIN;
                var thresholds = main ? session.mainThresholds() : session.assistThresholds();
                callbacks.onAmbientLux(main ? 1 : 2, d.lux(), d.updateLux(), d.updateBrightness(),
                        thresholds.bright(), thresholds.dark());
            }
        }

        void schedule() {
            long next = session.nextEvaluationMs();
            if (!triedAssist) next = Math.min(next, arb.assistAvailableFromMs());
            if (next == deadline) return;
            if (deadline != NEVER) handler.removeCallbacks(this);
            deadline = next;
            if (next != NEVER) {
                long delay = Math.max(0, next - SystemClock.elapsedRealtime());
                handler.postAtTime(this, SystemClock.uptimeMillis() + delay);
            }
        }

        @Override
        public void run() {
            if (active != this) return;
            deadline = NEVER;
            try {
                syncAssist();
                apply(session.tick(SystemClock.elapsedRealtime()));
            } catch (RuntimeException e) {
                fail(this, e);
            }
        }
    }

    private Sensor findAssist(SensorSpec spec) {
        Sensor fallback = null;
        for (Sensor sensor : sensors.getSensorList(Sensor.TYPE_ALL)) {
            if (sensor.isWakeUpSensor()) continue;
            if (specified(spec.name()) && !spec.name().equals(sensor.getName())) continue;
            if (specified(spec.stringType())) {
                if (spec.stringType().equals(sensor.getStringType())) return sensor;
            } else if (specified(spec.name()) && spec.fallbackType() <= 0) {
                return sensor;
            }
            if (fallback == null && spec.fallbackType() > 0
                    && sensor.getType() == spec.fallbackType()) fallback = sensor;
        }
        return fallback;
    }

    private static boolean specified(String value) { return value != null && !value.isEmpty(); }

    private Input register(Phase phase, Sensor sensor, boolean assist, int delayUs) {
        Input input = new Input(phase, sensor, assist);
        return sensors.registerListener(input, sensor, delayUs, handler) ? input : null;
    }

    private void unregister(Input input) {
        if (input == null) return;
        try {
            sensors.unregisterListener(input);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Cannot unregister " + input.sensor.getName(), e);
        }
    }

    /** Identity is the registration epoch; an old listener can never feed a new subscription. */
    private final class Input implements SensorEventListener {
        final Phase phase;
        final Sensor sensor;
        final boolean assist;
        final long registeredNanos = SystemClock.elapsedRealtimeNanos();
        long lastNanos = -1;

        Input(Phase phase, Sensor sensor, boolean assist) {
            this.phase = phase;
            this.sensor = sensor;
            this.assist = assist;
        }

        @Override
        public void onSensorChanged(SensorEvent event) {
            if (active != phase || this != (assist ? phase.assist : phase.step)) return;
            try {
                long time = event.timestamp;
                boolean cached = time < registeredNanos;
                if (event.sensor != sensor || event.values.length == 0
                        || !Float.isFinite(event.values[0]) || event.values[0] < 0
                        || time < 0 || time > SystemClock.elapsedRealtimeNanos() || time < lastNanos
                        || (cached && (!assist || lastNanos != -1
                                || sensor.getReportingMode() != Sensor.REPORTING_MODE_ON_CHANGE))) {
                    phase.droppedInputs++;
                    snapshot();
                    return;
                }
                lastNanos = time;
                long now = SystemClock.elapsedRealtime();
                if (!assist) {
                    if (event.values[0] > 0) phase.apply(phase.session.step(now));
                } else if (cached) {
                    // SensorService.enable() only replays an on-change value from the current
                    // hardware activation. Use its real time for torch checks, not for new dwell.
                    phase.apply(phase.session.currentAssistCache(now, time / NANOS_PER_MS,
                            registeredNanos / NANOS_PER_MS, event.values[0]));
                } else {
                    phase.apply(phase.session.assist(now, time / NANOS_PER_MS, event.values[0]));
                }
            } catch (RuntimeException e) {
                fail(phase, e);
            }
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    }

    private void fail(Phase phase, RuntimeException failure) {
        if (active != phase) return;
        Callbacks sink = callbacks;
        stop();
        sink.onFailure(failure);
    }

    private void checkThread() {
        if (Looper.myLooper() != handler.getLooper()) {
            throw new IllegalStateException("Dual ambient policy must run on the ABC handler");
        }
    }

    private record DumpState(boolean active, Torch torch, long assistAvailableFrom,
            Source source, float lux, float rawMainLux, String assist, String step, long deadline,
            int droppedInputs, int rejectedMain, int rejectedAssist, int contaminatedAssist,
            List<Transition> trace) {
        DumpState inactive(Torch currentTorch, long availableFrom) {
            return new DumpState(false, currentTorch, availableFrom, source, lux, rawMainLux,
                    "off", "off", NEVER, droppedInputs, rejectedMain, rejectedAssist,
                    contaminatedAssist, trace);
        }
    }

    private void snapshot() {
        Phase p = active;
        snapshot = p == null ? snapshot.inactive(torch, arb.assistAvailableFromMs())
                : new DumpState(true, torch, arb.assistAvailableFromMs(), p.session.source(),
                        p.effective, p.session.lastMainLux(), p.assistStatus, p.stepStatus,
                        p.deadline, p.droppedInputs, p.session.rejectedMainSamples(),
                        p.session.rejectedAssistSamples(), p.session.contaminatedAssistSamples(),
                        p.trace);
    }

    @Override
    public void dump(PrintWriter writer) {
        DumpState s = snapshot;
        writer.println("  DualAmbientLight: active=" + s.active()
                + (s.active() ? " source=" : " last session: source=") + s.source()
                + " lux=" + s.lux() + " rawMainLux=" + s.rawMainLux());
        writer.println("    torch=" + s.torch() + " assistAvailableFrom=" + s.assistAvailableFrom()
                + " assist=" + s.assist() + " step=" + s.step() + " deadline=" + s.deadline());
        writer.println("    droppedInputs=" + s.droppedInputs() + " rejectedMain=" + s.rejectedMain()
                + " rejectedAssist=" + s.rejectedAssist() + " contaminatedAssist="
                + s.contaminatedAssist());
        for (Transition entry : s.trace()) writer.println("    " + entry);
    }
}
