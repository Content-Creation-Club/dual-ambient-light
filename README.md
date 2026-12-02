# DualAmbientLight

Configurable primary/assist ambient light arbitration for AOSP-based Android ROMs without vendor Sensor HAL modifications.

## Overview

`DualAmbientLight` plugs into `AutomaticBrightnessController` via a thin `AmbientLightPolicy` seam in `frameworks/base` and runs inside `system_server` as a standalone `system_ext` library (`dual-ambient-light`).

- **Primary owns the fallback**: the host's primary `TYPE_LIGHT` sensor stays registered by `AutomaticBrightnessController`, feeds raw samples into the policy, and continues to own `BrightnessMappingStrategy`, `ShortTermModel`, `HighBrightnessModeController`, and `BrightnessTracker` history.
- **Hysteresis-gated assist takeover**: the assist sensor is filtered and anchored symmetrically with the primary channel and only takes over when waking brighter or overtaking primary brightening thresholds, preventing covered-rear false drops and jitter.
- **Fail-closed torch/camera suppression**: monitors flash availability on a dedicated `HandlerThread`, treats unknown/unavailable camera states as unsafe for assist, clears assist history on torch activation, and enforces post-torch cooldown across ALS sessions using sample acquisition timestamps.
- **Single-thread core**: channel filtering, hysteresis, and arbitration operate on `elapsedRealtime` milliseconds on the `AutomaticBrightnessController` handler thread with no vendor HAL dependencies.

## Scope & Assumptions

- Requires two independent sensors reporting comparable lux values: a primary `TYPE_LIGHT` sensor managed by `AutomaticBrightnessController` and a non-wakeup assist light sensor.
- Not a single-sensor under-display leakage compensator (such as `fusionlight`), and should not be layered on top of a Sensor HAL that already fuses front/rear lux into the primary light sensor.
- Currently loaded for the default internal display in `DisplayPowerController`; non-AOSP brightness/thermal/ramp features remain out of scope.

## Repository Layout

- `core/` — Pure Java channel ring buffer, weighted moving-average filter, piecewise-linear/delegated hysteresis models, and `DualAmbientArbitrator`.
- `android/` — System-server implementation (`DualAmbientLightPolicy`), XML loader (`DualAmbientConfigLoader`), and camera flash guard (`TorchCameraGuard`).
- `patches/` — Minimal `AmbientLightPolicy` integration patches for `frameworks/base`:
  - `frameworks-base-a17.patch` (AOSP 17 / AOSPA)
  - `frameworks-base-lineage-24.patch` (LineageOS 24.0, including `mAutoBrightnessOneShot` handling)
- `examples/` — Minimal AOSP-threshold config and full spline config examples.

## Integration

1. **Apply the framework patch** matching your ROM's `frameworks/base`:

   ```sh
   git -C frameworks/base apply /path/to/dual-ambient-light/patches/frameworks-base-a17.patch
   # or for LineageOS 24.0:
   git -C frameworks/base apply /path/to/dual-ambient-light/patches/frameworks-base-lineage-24.patch
   ```

2. **Include this repository** in your Android build tree (for example via local manifest) so Soong builds the `dual-ambient-light` `java_library`.

3. **Include the JAR and device XML** in your device makefile:

   ```makefile
   PRODUCT_PACKAGES += dual-ambient-light
   PRODUCT_SYSTEM_SERVER_JARS_EXTRA += system_ext:dual-ambient-light

   PRODUCT_COPY_FILES += \
       $(LOCAL_PATH)/configs/dual_ambient_light.xml:$(TARGET_COPY_OUT_PRODUCT)/etc/displayconfig/dual_ambient_light.xml
   ```

   For multi-panel or foldable configurations, you can install per-display files named `dual_ambient_light_<uniqueDisplayId>.xml`.

4. **Enable the policy via `frameworks/base` overlay** (`core/res/res/values/config.xml`):

   ```xml
   <string name="config_ambientLightPolicy" translatable="false">me.sandai.display.ambient.DualAmbientLightPolicy</string>
   ```

## Configuration

At policy initialization, `DualAmbientConfigLoader` checks `/product/etc/displayconfig/dual_ambient_light_<uniqueDisplayId>.xml` and falls back to `/product/etc/displayconfig/dual_ambient_light.xml`. Unknown elements/attributes or invalid curves fail fast and leave `AutomaticBrightnessController` on the native primary sensor path.

| Element | Required | Purpose |
|---|---|---|
| `<dualAmbientLight version="1">` | Yes | Root element (`version="1"`). |
| `<assistSensor>` | Yes | Non-wakeup (`wakeUp="false"`) assist selector via `stringType`, `name`, and/or numeric `fallbackType`, plus optional `rateMs` (defaults to host `config_autoBrightnessLightSensorRate`). |
| `<filter>` | No | `shortHorizonMs`, `longHorizonMs`, `bufferHorizonMs`, `weightingInterceptMs`, `predictionTimeMs`. History retention automatically expands to at least `max(bufferHorizonMs, longHorizonMs, maxDebounceMs)`. |
| `<hysteresis>` | No | **Omitting `<hysteresis>` reuses the host AOSP `HysteresisLevels` and debounce settings while still running this module's filtering and dual-channel arbitration.** Set `mode="spline"` with `<brightening>`, `<smallBrightening>`, `<darkening>` `x:y` curves, optional `smallBrighteningDebounceMs`, and `bypassAboveLux` (`"hbm"` with `noHbmFallbackLux`, or a lux value). |
| `<torchGuard>` | Yes | Flash suppression (`enabled`, `lensFacing`: `any`/`back`/`front`/`external`, `cooldownMs` when enabled, `treatUnavailableAsTorch="true"`, optional `excludedCameraIds`, and `<excludeMetadataInt key="..." values="..."/>`). |
| `<stepDarkeningGuard>` | No | Optional `Sensor.TYPE_STEP_DETECTOR` guard extending darkening debounce (`enabled`, `windowMs`, `delayExtensionMs`). |

See [`examples/dual_ambient_light_minimal.xml`](examples/dual_ambient_light_minimal.xml) and [`examples/dual_ambient_light_spline.xml`](examples/dual_ambient_light_spline.xml).

## Diagnostics

Inspect live arbitration state and the last completed session trace via:

```sh
adb shell dumpsys display
```

Under `Automatic Brightness Controller State:`, the `DualAmbientLight:` block reports `active`, current or `last session` `source`, `lux`, `rawMainLux`, `torch`, `assistAvailableFrom`, `assist`/`step` sensor status, next `deadline`, rejection/contamination counters, and recent arbitration transitions.

## License

[Apache-2.0](LICENSE)
