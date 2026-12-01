/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.display.ambient;

import static android.hardware.camera2.CameraMetadata.LENS_FACING_BACK;
import static android.hardware.camera2.CameraMetadata.LENS_FACING_EXTERNAL;
import static android.hardware.camera2.CameraMetadata.LENS_FACING_FRONT;

import com.android.server.display.AmbientLightPolicy.Environment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;

/** Loads only the selected display's product profile. Invalid overrides never fall through. */
final class DualAmbientConfigLoader {
    record Profile(DualAmbientConfig config, SensorSpec assist, TorchSpec torch, boolean stepEnabled) {}
    record SensorSpec(String stringType, String name, int fallbackType, int rateMs) {}
    record TorchSpec(boolean enabled, int lensFacing, Set<String> excludedIds,
            List<MetadataRule> excludedMetadata) {}
    record MetadataRule(String key, Set<Integer> values) {}

    static Profile load(Environment env) {
        return load(Path.of("/product/etc/displayconfig"), env);
    }

    static Profile load(Path dir, Environment env) {
        String base = "dual_ambient_light";
        Path file = dir.resolve(base + ".xml");
        String id = env.uniqueDisplayId();
        if (id != null && id.matches("[A-Za-z0-9:._-]+")) {
            Path panel = dir.resolve(base + "_" + id + ".xml");
            if (!Files.notExists(panel)) file = panel;
        }
        try (var input = Files.newInputStream(file)) {
            return read(input, env);
        } catch (IOException | SAXException | ParserConfigurationException | RuntimeException ex) {
            throw new IllegalArgumentException("Cannot load ambient profile " + file, ex);
        }
    }

    private static Profile read(InputStream input, Environment env)
            throws IOException, SAXException, ParserConfigurationException {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setExpandEntityReferences(false);
        var parser = factory.newDocumentBuilder();
        parser.setEntityResolver((publicId, systemId) -> {
            throw new SAXException("External entities are not allowed");
        });
        var document = parser.parse(input);
        Element root = document.getDocumentElement();
        if (document.getDoctype() != null || !"dualAmbientLight".equals(root.getTagName())
                || !"1".equals(root.getAttribute("version"))) {
            throw new IllegalArgumentException("Expected dualAmbientLight version 1");
        }
        attrs(root, "version");
        Map<String, Element> tags = children(root, "assistSensor", "filter", "hysteresis",
                "torchGuard", "stepDarkeningGuard");
        Element sensor = required(tags, "assistSensor");
        attrs(sensor, "stringType", "name", "fallbackType", "wakeUp", "rateMs");
        leaf(sensor);
        if (bool(sensor, "wakeUp", false)) throw new IllegalArgumentException("Wake-up assist sensor");
        int rate = integer(sensor, "rateMs", env.lightSensorRateMs());
        int fallback = integer(sensor, "fallbackType", -1);
        SensorSpec assist = new SensorSpec(optional(sensor, "stringType"), optional(sensor, "name"),
                fallback, rate);
        if (rate <= 0 || rate > Integer.MAX_VALUE / 1000
                || (fallback <= 0 && assist.stringType() == null && assist.name() == null)) {
            throw new IllegalArgumentException("Invalid assist descriptor or sample rate");
        }

        Element f = tags.get("filter");
        if (f != null) {
            attrs(f, "shortHorizonMs", "longHorizonMs", "bufferHorizonMs",
                    "weightingInterceptMs", "predictionTimeMs");
            leaf(f);
        }
        int slow = integer(f, "longHorizonMs", env.horizonLongMs());
        int brightMs = Math.toIntExact(env.brighteningDebounceMs());
        int darkMs = Math.toIntExact(env.darkeningDebounceMs());
        Element h = tags.get("hysteresis");
        HysteresisModel model = h == null ? HysteresisModel.delegated(
                env.defaultBrighteningThreshold()::at, env.defaultDarkeningThreshold()::at)
                : spline(h, env.hbmMinLux());
        Element t = required(tags, "torchGuard");
        TorchSpec torch = torch(t);
        Element s = tags.get("stepDarkeningGuard");
        if (s != null) {
            attrs(s, "enabled", "windowMs", "delayExtensionMs");
            leaf(s);
        }
        boolean step = s != null && bool(s, "enabled", true);
        int window = step ? positive(s, "windowMs") : 0;
        int extension = step ? positive(s, "delayExtensionMs") : 0;
        var config = new DualAmbientConfig(env.warmUpTimeMs(), env.lightSensorRateMs(),
                integer(f, "shortHorizonMs", env.horizonShortMs()), slow,
                integer(f, "bufferHorizonMs", slow), integer(f, "weightingInterceptMs", slow),
                integer(f, "predictionTimeMs", 100), brightMs,
                integer(h, "smallBrighteningDebounceMs", brightMs), darkMs, window, extension,
                torch.enabled() ? Integer.parseInt(attr(t, "cooldownMs")) : 0, model);
        return new Profile(config, assist, torch, step);
    }

    private static HysteresisModel spline(Element h, float hbm) {
        attrs(h, "mode", "bypassAboveLux", "noHbmFallbackLux", "smallBrighteningDebounceMs");
        if (!"spline".equals(attr(h, "mode"))) throw new IllegalArgumentException("Unknown hysteresis");
        String setting = optional(h, "bypassAboveLux");
        float bypass = Float.POSITIVE_INFINITY;
        if ("hbm".equals(setting)) {
            float fallback = nonnegative(attr(h, "noHbmFallbackLux"));
            bypass = Float.isNaN(hbm) ? fallback : hbm;
        } else if (setting != null) {
            bypass = nonnegative(setting);
        }
        var tags = children(h, "brightening", "smallBrightening", "darkening");
        var knots = new ArrayList<Float>();
        var upper = curve(required(tags, "brightening"), knots);
        var small = curve(required(tags, "smallBrightening"), knots);
        var dark = curve(required(tags, "darkening"), knots);
        var model = HysteresisModel.spline(upper, small, dark, bypass);
        // The ordering of piecewise-linear curves can be checked at the union of their knots.
        if (Float.isFinite(bypass)) knots.add(bypass);
        for (float lux : knots) model.at(lux);
        return model;
    }

    private static HysteresisModel.Curve curve(Element element, List<Float> knots) {
        attrs(element);
        leaf(element);
        String[] points = element.getTextContent().trim().split(",", -1);
        float[] x = new float[points.length], y = new float[points.length];
        for (int i = 0; i < points.length; i++) {
            String[] xy = points[i].split(":", -1);
            if (xy.length != 2) throw new IllegalArgumentException("Invalid lux pair: " + points[i]);
            x[i] = nonnegative(xy[0]); y[i] = nonnegative(xy[1]);
            knots.add(x[i]);
        }
        return new HysteresisModel.Curve(x, y);
    }

    private static TorchSpec torch(Element t) {
        attrs(t, "enabled", "lensFacing", "excludedCameraIds", "treatUnavailableAsTorch", "cooldownMs");
        if (!bool(t, "treatUnavailableAsTorch", true)) {
            throw new IllegalArgumentException("Unavailable cameras cannot certify clean assist");
        }
        int facing = switch (t.getAttribute("lensFacing")) {
            case "", "any" -> -1;
            case "back" -> LENS_FACING_BACK;
            case "front" -> LENS_FACING_FRONT;
            case "external" -> LENS_FACING_EXTERNAL;
            default -> throw new IllegalArgumentException("Unknown lensFacing");
        };
        String excluded = optional(t, "excludedCameraIds");
        Set<String> ids = excluded == null ? Set.of() : Set.of(excluded.split("\\s*,\\s*", -1));
        if (ids.contains("")) throw new IllegalArgumentException("Empty excluded camera ID");
        var rules = new ArrayList<MetadataRule>();
        var keys = new HashSet<String>();
        for (Element e : elements(t)) {
            if (!e.getTagName().equals("excludeMetadataInt")) throw unexpected(e);
            attrs(e, "key", "values");
            leaf(e);
            String key = attr(e, "key");
            if (!keys.add(key)) throw new IllegalArgumentException("Duplicate metadata key " + key);
            var values = new HashSet<Integer>();
            for (String v : attr(e, "values").split(",", -1)) values.add(Integer.parseInt(v.trim()));
            rules.add(new MetadataRule(key, Set.copyOf(values)));
        }
        return new TorchSpec(bool(t, "enabled", true), facing, ids, List.copyOf(rules));
    }

    private static List<Element> elements(Element parent) {
        var result = new ArrayList<Element>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e) result.add(e);
        }
        return result;
    }

    private static Map<String, Element> children(Element parent, String... allowed) {
        var names = Set.of(allowed);
        var result = new LinkedHashMap<String, Element>();
        for (Element e : elements(parent)) {
            if (!names.contains(e.getTagName()) || result.put(e.getTagName(), e) != null) {
                throw unexpected(e);
            }
        }
        return result;
    }

    private static void leaf(Element e) { children(e); }
    private static IllegalArgumentException unexpected(Element e) {
        return new IllegalArgumentException("Unexpected or duplicate <" + e.getTagName() + ">");
    }
    private static void attrs(Element e, String... allowed) {
        var names = Set.of(allowed);
        var attributes = e.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            String key = attributes.item(i).getNodeName();
            if (!names.contains(key)) throw new IllegalArgumentException(e.getTagName() + ": " + key);
        }
    }
    private static Element required(Map<String, Element> tags, String name) {
        if (!tags.containsKey(name)) throw new IllegalArgumentException("Missing <" + name + ">");
        return tags.get(name);
    }
    private static String optional(Element e, String key) {
        if (e == null || !e.hasAttribute(key)) return null;
        return attr(e, key);
    }
    private static String attr(Element e, String key) {
        String text = e.getAttribute(key).trim();
        if (text.isEmpty()) throw new IllegalArgumentException("Missing " + e.getTagName() + "@" + key);
        return text;
    }
    private static int integer(Element e, String key, int fallback) {
        String s = optional(e, key);
        return s == null ? fallback : Integer.parseInt(s);
    }
    private static int positive(Element e, String key) {
        int n = Integer.parseInt(attr(e, key));
        if (n <= 0) throw new IllegalArgumentException("Invalid " + key);
        return n;
    }
    private static float nonnegative(String s) {
        float n = Float.parseFloat(s.trim());
        if (!Float.isFinite(n) || n < 0) throw new IllegalArgumentException("Invalid lux " + s);
        return n;
    }
    private static boolean bool(Element e, String key, boolean fallback) {
        String s = optional(e, key);
        if (s == null) return fallback;
        return switch (s) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid " + key + "=" + s);
        };
    }
}
