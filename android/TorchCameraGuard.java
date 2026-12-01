/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.display.ambient;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Slog;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import me.sandai.display.ambient.DualAmbientArbitrator.Torch;
import me.sandai.display.ambient.DualAmbientConfigLoader.MetadataRule;
import me.sandai.display.ambient.DualAmbientConfigLoader.TorchSpec;

/** Joins the initial and subsequent flash states; CameraService never runs on the display handler. */
final class TorchCameraGuard {
    private static final String TAG = "DualAmbientLight";
    private static final long CALLBACK_TIMEOUT_MS = 2000;

    private final Context context;
    private final Handler display;
    private final TorchSpec spec;
    private final Consumer<Torch> listener;

    // start/close belong to the display handler; camera state below belongs to the worker.
    private HandlerThread thread;
    private Handler worker;
    private volatile boolean closed;
    private Watch active;
    private boolean retryOnStart = true;
    private Torch reported = Torch.UNKNOWN;
    private volatile long publication;

    TorchCameraGuard(Context context, Handler display, TorchSpec spec, Consumer<Torch> listener) {
        this.context = context;
        this.display = display;
        this.spec = spec;
        this.listener = listener;
    }

    /** Safe to call on every ALS start. A healthy registration spans all sessions. */
    void start() {
        if (closed) return;
        if (thread == null) {
            thread = new HandlerThread("AmbientLightCamera");
            thread.start();
            worker = new Handler(thread.getLooper());
        }
        worker.post(() -> {
            if (!closed && retryOnStart) {
                retryOnStart = false;
                subscribe(true);
            }
        });
    }

    void close() {
        closed = true;
        if (worker == null) return;
        worker.post(() -> {
            detach();
            thread.quitSafely();
        });
    }

    private void subscribe(boolean mayRetry) {
        if (closed) return;
        report(Torch.UNKNOWN);
        detach();
        try {
            CameraManager cameras = context.getSystemService(CameraManager.class);
            if (cameras == null) throw new IllegalStateException("CameraManager unavailable");
            Watch watch = new Watch(cameras, mayRetry);
            String[] ids = cameras.getCameraIdList();
            watch.inventoryKnown = ids.length != 0;
            for (String id : ids) watch.classify(id);
            // Set the identity before registration: only this callback may update the aggregate.
            active = watch;
            cameras.registerTorchCallback(watch, worker);
            worker.postDelayed(watch, CALLBACK_TIMEOUT_MS);
        } catch (CameraAccessException | RuntimeException e) {
            detach();
            Slog.w(TAG, "Cannot monitor camera flash", e);
            if (mayRetry) worker.postDelayed(() -> subscribe(false), CALLBACK_TIMEOUT_MS);
            else retryOnStart = true;
        }
    }

    private void detach() {
        Watch old = active;
        active = null;
        if (old == null) return;
        worker.removeCallbacks(old);
        try {
            old.cameras.unregisterTorchCallback(old);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Cannot unregister torch callback", e);
        }
    }

    private void report(Torch state) {
        if (reported == state || closed) return;
        reported = state;
        long sequence = ++publication;
        display.post(() -> {
            // Preserve every pollution edge (including across sessions). An obsolete OFF
            // must not transiently reopen the assist channel while the display queue drains.
            if (!closed && (state != Torch.OFF || sequence == publication)) listener.accept(state);
        });
    }

    private final class Watch extends CameraManager.TorchCallback implements Runnable {
        private final CameraManager cameras;
        private final boolean mayRetry;
        private final Set<String> ignored = new HashSet<>();
        // A null value means we still lack the first callback. UNKNOWN is an explicit unavailable.
        private final Map<String, Torch> states = new HashMap<>();
        private boolean inventoryKnown;

        Watch(CameraManager cameras, boolean mayRetry) {
            this.cameras = cameras;
            this.mayRetry = mayRetry;
        }

        private void classify(String id) {
            if (spec.excludedIds().contains(id)) {
                ignored.add(id);
                return;
            }
            try {
                CameraCharacteristics info = cameras.getCameraCharacteristics(id);
                Boolean flash = info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = info.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.FALSE.equals(flash)
                        || (spec.lensFacing() != -1 && facing != null && facing != spec.lensFacing())
                        || excludedByRole(info)) {
                    ignored.add(id);
                    return;
                }
            } catch (CameraAccessException | RuntimeException e) {
                // We could not prove exclusion. This ID must also confirm OFF.
                Slog.w(TAG, "Cannot classify camera " + id + "; awaiting its torch state", e);
            }
            states.put(id, null);
        }

        private boolean excludedByRole(CameraCharacteristics info) {
            for (MetadataRule rule : spec.excludedMetadata()) {
                Integer[] roles;
                try {
                    roles = info.get(new CameraCharacteristics.Key<>(rule.key(), Integer[].class));
                } catch (IllegalArgumentException unsupportedTag) {
                    continue;
                }
                if (roles == null) continue;
                for (Integer role : roles) {
                    if (role != null && rule.values().contains(role)) return true;
                }
                return false; // Rules are ordered alternatives, not a union of tags.
            }
            return false;
        }

        @Override public void onTorchModeChanged(String id, boolean enabled) {
            changed(id, enabled ? Torch.ON : Torch.OFF);
        }

        @Override public void onTorchModeUnavailable(String id) {
            changed(id, Torch.UNKNOWN);
        }

        private void changed(String id, Torch state) {
            if (closed || active != this || ignored.contains(id) || spec.excludedIds().contains(id)) {
                return;
            }
            if (!states.containsKey(id)) {
                // A camera can appear after getCameraIdList(). Do not ignore an unknown flash ID.
                if (state != Torch.OFF && reported == Torch.OFF) report(Torch.UNKNOWN);
                classify(id);
            }
            if (!ignored.contains(id)) states.put(id, state);
            boolean pending = !inventoryKnown || states.isEmpty() || states.containsValue(null);
            if (!pending) {
                worker.removeCallbacks(this);
                retryOnStart = false;
            }
            report(states.containsValue(Torch.ON) ? Torch.ON
                    : pending || states.containsValue(Torch.UNKNOWN) ? Torch.UNKNOWN : Torch.OFF);
        }

        @Override public void run() {
            if (closed || active != this) return;
            // A flash that never reported does not become OFF on a timeout. After one
            // fresh subscription, keep listening for late callbacks; retry on the next wake.
            Slog.w(TAG, "Incomplete initial torch states: " + states);
            if (mayRetry) subscribe(false);
            else retryOnStart = true;
        }
    }
}
