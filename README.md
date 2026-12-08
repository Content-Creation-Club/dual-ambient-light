# DualAmbientLight

Dual-sensor auto-brightness for AOSP-based ROMs, without changing the Sensor HAL. Requires a primary light sensor and an independent non-wakeup assist sensor reporting comparable lux. Use an unfused primary stream.

## How it works

On the default internal display, the policy selects ambient lux during interactive, default-mode auto-brightness. Android still maps lux to brightness and receives primary-only sensor history. Assist can win at startup after the first primary sample, overtake the primary, or take over when the primary darkens. With the torch guard enabled, torch-on or unknown flash state blocks assist until it is safe to resume.

## Integration

Provided patches:

- [AOSP 17](patches/frameworks-base-a17.patch)
- [LineageOS 24.0](patches/frameworks-base-lineage-24.patch)

1. Add this repository to the Android source tree and apply the patch matching your `frameworks/base`.
2. Add the library and device profile to your product:

   ```makefile
   PRODUCT_PACKAGES += dual-ambient-light
   PRODUCT_SYSTEM_SERVER_JARS_EXTRA += system_ext:dual-ambient-light
   PRODUCT_COPY_FILES += \
       $(LOCAL_PATH)/configs/dual_ambient_light.xml:$(TARGET_COPY_OUT_PRODUCT)/etc/displayconfig/dual_ambient_light.xml
   ```

3. Set this framework resource in your device overlay:

   ```xml
   <string name="config_ambientLightPolicy" translatable="false">me.sandai.display.ambient.DualAmbientLightPolicy</string>
   ```

## Device profile

Start with the [minimal profile](examples/dual_ambient_light_minimal.xml). Replace the example sensor selector with your device's sensor.

The [full example](examples/dual_ambient_light_spline.xml) shows custom filter windows, absolute-lux threshold curves, camera exclusions, and step-triggered darkening delay.

- A profile requires `<assistSensor>` and `<torchGuard>`. With the guard enabled, specify `cooldownMs`.
- Omit `<hysteresis>` to reuse the host thresholds and debounce while keeping dual-sensor arbitration.
- The default internal display uses `dual_ambient_light_<uniqueDisplayId>.xml` if present, otherwise `dual_ambient_light.xml`. A missing or invalid selected profile leaves native auto-brightness active.

## Diagnostics

Run `adb shell dumpsys display`. Check `mAmbientPolicyActive`, `mAmbientPolicyFailure`, and the `DualAmbientLight:` block for the selected source, lux, torch state, and recent transitions (if absent, check `logcat` for `DisplayPowerController` load errors).

## License

[Apache-2.0](LICENSE)
