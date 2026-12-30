package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Extensible car accessories catalog, immutable user configuration snapshot, {@link SharedPreferences}
 * persistence, and 3D stage placement/illumination metadata for {@link CarStageView}.
 */
final class CarAccessories {
    static final String PREFS_NAME = "home";
    static final String PREFS_KEY = "car_accessories";
    static final String ID_HELLA_3000 = "hella_3000";
    private static final int SCHEMA_VERSION = 1;

    private CarAccessories() {}

    /** High-level grouping for Settings cards and stage attachment passes. */
    enum Category {
        AUX_LIGHTS("Aux Lights"),
        EXTERIOR("Exterior"),
        ROOF("Roof & Cargo"),
        RALLY("Rally & Motorsport");

        final String label;

        Category(String label) {
            this.label = label;
        }
    }

    /** Automotive mounting slots on the Peugeot 206 CC rig. */
    enum Mount {
        BUMPER_PAIR("bumper_pair", "Bumper", "chassis"),
        GRILLE_PAIR("grille_pair", "Grille", "chassis"),
        ROOF_BAR("roof_bar", "Roof", "chassis"),
        BONNET_POD("bonnet_pod", "Bonnet", "bonnet"),
        REAR_APRONS("rear_aprons", "Rear", "chassis");

        final String key;
        final String label;
        /** Default glTF node name in {@code car.glb} to parent this slot to. */
        final String defaultAnchorNode;

        Mount(String key, String label, String defaultAnchorNode) {
            this.key = key;
            this.label = label;
            this.defaultAnchorNode = defaultAnchorNode;
        }

        static Mount fromKey(String key, Mount fallback) {
            if (key == null || key.isEmpty()) return fallback;
            for (Mount m : values()) {
                if (m.key.equalsIgnoreCase(key) || m.name().equalsIgnoreCase(key)) return m;
            }
            return fallback;
        }
    }

    /** Trigger rule determining when an enabled lighting accessory illuminates on the 3D stage. */
    enum LightMode {
        WITH_HEADLIGHTS("headlights", "Headlights", "With car lights"),
        HIGH_BEAM("high_beam", "High beam", "High beam only"),
        ALWAYS_ON("always", "Always", "Always lit"),
        OFF("off", "Off", "Unlit");

        final String key;
        final String label;
        final String hint;

        LightMode(String key, String label, String hint) {
            this.key = key;
            this.label = label;
            this.hint = hint;
        }

        boolean shouldIlluminate(boolean headlightsOn, boolean highBeamOn) {
            switch (this) {
                case WITH_HEADLIGHTS:
                    return headlightsOn;
                case HIGH_BEAM:
                    return highBeamOn;
                case ALWAYS_ON:
                    return true;
                case OFF:
                default:
                    return false;
            }
        }

        static LightMode fromKey(String key, LightMode fallback) {
            if (key == null || key.isEmpty()) return fallback;
            for (LightMode m : values()) {
                if (m.key.equalsIgnoreCase(key) || m.name().equalsIgnoreCase(key)) return m;
            }
            return fallback;
        }
    }

    /**
     * Local 3D attachment transform relative to a target glTF node on the car rig.
     * Stage coordinates match {@link CarStageView}: meters, +X left, +Y up, +Z forward.
     */
    static final class Anchor {
        final String parentNode;
        final float x, y, z;
        final float pitchDeg, yawDeg, rollDeg;
        final float scale;

        Anchor(String parentNode, float x, float y, float z,
               float pitchDeg, float yawDeg, float rollDeg, float scale) {
            this.parentNode = (parentNode == null || parentNode.isEmpty()) ? "chassis" : parentNode;
            this.x = x;
            this.y = y;
            this.z = z;
            this.pitchDeg = pitchDeg;
            this.yawDeg = yawDeg;
            this.rollDeg = rollDeg;
            this.scale = scale > 0f ? scale : 1f;
        }

        static Anchor on(String parentNode, float x, float y, float z) {
            return new Anchor(parentNode, x, y, z, 0f, 0f, 0f, 1f);
        }

        /**
         * Writes a column-major 4x4 TRS matrix ({@code T * Ry(yaw) * Rx(pitch) * Rz(roll) * S})
         * ready for Filament's {@code TransformManager.setTransform} without depending on Android SDK stubs.
         */
        void toMatrix(float[] out, int offset) {
            if (out == null || offset < 0 || out.length < offset + 16) {
                throw new IllegalArgumentException("out array must hold 16 floats from offset");
            }
            double rx = Math.toRadians(pitchDeg);
            double ry = Math.toRadians(yawDeg);
            double rz = Math.toRadians(rollDeg);
            float cx = (float) Math.cos(rx), sx = (float) Math.sin(rx);
            float cy = (float) Math.cos(ry), sy = (float) Math.sin(ry);
            float cz = (float) Math.cos(rz), sz = (float) Math.sin(rz);
            float s = scale;

            // Column 0
            out[offset]     = (cy * cz + sy * sx * sz) * s;
            out[offset + 1] = (cx * sz) * s;
            out[offset + 2] = (-sy * cz + cy * sx * sz) * s;
            out[offset + 3] = 0f;

            // Column 1
            out[offset + 4] = (-cy * sz + sy * sx * cz) * s;
            out[offset + 5] = (cx * cz) * s;
            out[offset + 6] = (sy * sz + cy * sx * cz) * s;
            out[offset + 7] = 0f;

            // Column 2
            out[offset + 8]  = (sy * cx) * s;
            out[offset + 9]  = (-sx) * s;
            out[offset + 10] = (cy * cx) * s;
            out[offset + 11] = 0f;

            // Column 3 (translation)
            out[offset + 12] = x;
            out[offset + 13] = y;
            out[offset + 14] = z;
            out[offset + 15] = 1f;
        }
    }

    /** Emissive material and floor-pool beam parameters for auxiliary lighting accessories. */
    static final class BeamSpec {
        final String emissiveMaterial;
        final float colorR, colorG, colorB;
        final float intensity;
        final boolean castsGroundBeam;
        final float beamWidthM, beamLengthM, lateralHalfSpanM;

        BeamSpec(String emissiveMaterial, float colorR, float colorG, float colorB,
                 float intensity, boolean castsGroundBeam,
                 float beamWidthM, float beamLengthM, float lateralHalfSpanM) {
            this.emissiveMaterial = emissiveMaterial != null ? emissiveMaterial : "light_aux";
            this.colorR = colorR;
            this.colorG = colorG;
            this.colorB = colorB;
            this.intensity = intensity;
            this.castsGroundBeam = castsGroundBeam;
            this.beamWidthM = beamWidthM;
            this.beamLengthM = beamLengthM;
            this.lateralHalfSpanM = lateralHalfSpanM;
        }

        static BeamSpec warmHalogenPair(String emissiveMaterial, float intensity) {
            return new BeamSpec(emissiveMaterial, 1.0f, 0.95f, 0.86f, intensity, true, 1.65f, 3.5f, 0.24f);
        }
    }

    /** Metadata needed by {@link CarStageView} to load, parent, and illuminate an accessory mesh. */
    static final class StageHook {
        final String assetPath;
        final boolean modelReady;
        final Map<Mount, Anchor> mountAnchors;
        final BeamSpec beam;

        StageHook(String assetPath, boolean modelReady, Map<Mount, Anchor> mountAnchors, BeamSpec beam) {
            this.assetPath = assetPath != null ? assetPath : "";
            this.modelReady = modelReady;
            Map<Mount, Anchor> copy = new EnumMap<>(Mount.class);
            if (mountAnchors != null) copy.putAll(mountAnchors);
            this.mountAnchors = Collections.unmodifiableMap(copy);
            this.beam = beam;
        }

        Anchor anchorFor(Mount mount) {
            if (mount != null) {
                Anchor a = mountAnchors.get(mount);
                if (a != null) return a;
                return Anchor.on(mount.defaultAnchorNode, 0f, 0f, 0f);
            }
            if (!mountAnchors.isEmpty()) {
                return mountAnchors.values().iterator().next();
            }
            return Anchor.on("chassis", 0f, 0f, 0f);
        }
    }

    /** Immutable catalog entry describing one installable car accessory. */
    static final class Descriptor {
        final String id;
        final String name;
        final String spec;
        final String subtitle;
        final Category category;
        final Mount defaultMount;
        final List<Mount> supportedMounts;
        final LightMode defaultLightMode;
        final List<LightMode> uiLightModes;
        final boolean modelReady;
        final StageHook stageHook;

        private Descriptor(Builder b) {
            this.id = Objects.requireNonNull(b.id, "id");
            this.name = Objects.requireNonNull(b.name, "name");
            this.spec = b.spec != null ? b.spec : "";
            this.category = b.category != null ? b.category : Category.EXTERIOR;
            this.defaultMount = b.defaultMount != null ? b.defaultMount : Mount.BUMPER_PAIR;

            List<Mount> mounts = new ArrayList<>();
            if (b.supportedMounts.isEmpty()) {
                mounts.add(this.defaultMount);
            } else {
                for (Mount m : b.supportedMounts) {
                    if (m != null && !mounts.contains(m)) mounts.add(m);
                }
                if (!mounts.contains(this.defaultMount)) mounts.add(0, this.defaultMount);
            }
            this.supportedMounts = Collections.unmodifiableList(mounts);

            boolean lighting = this.category == Category.AUX_LIGHTS || b.beam != null;
            this.defaultLightMode = lighting
                    ? (b.defaultLightMode != null ? b.defaultLightMode : LightMode.WITH_HEADLIGHTS)
                    : LightMode.OFF;

            List<LightMode> modes = new ArrayList<>();
            if (lighting) {
                if (b.uiLightModes.isEmpty()) {
                    modes.add(LightMode.WITH_HEADLIGHTS);
                    modes.add(LightMode.ALWAYS_ON);
                    modes.add(LightMode.OFF);
                } else {
                    for (LightMode m : b.uiLightModes) {
                        if (m != null && !modes.contains(m)) modes.add(m);
                    }
                }
            }
            this.uiLightModes = Collections.unmodifiableList(modes);

            this.modelReady = b.modelReady;
            this.stageHook = new StageHook(b.assetPath, b.modelReady, b.mountAnchors, b.beam);
            this.subtitle = (b.subtitle != null && !b.subtitle.isEmpty())
                    ? b.subtitle
                    : subtitleFor(this.defaultMount);
        }

        String assetPath() {
            return stageHook.assetPath;
        }

        boolean isLighting() {
            return category == Category.AUX_LIGHTS || stageHook.beam != null;
        }

        boolean supportsMount(Mount mount) {
            return mount != null && supportedMounts.contains(mount);
        }

        /** Formats the spec line with the active mount slot (e.g. {@code "2× 222 mm halogen spotlights · Grille"}). */
        String subtitleFor(Mount mount) {
            Mount m = supportsMount(mount) ? mount : defaultMount;
            if (!spec.isEmpty()) {
                return spec + " \u00b7 " + m.label;
            }
            return subtitle != null ? subtitle : m.label;
        }

        static final class Builder {
            private final String id;
            private final String name;
            private String spec = "";
            private String subtitle;
            private Category category = Category.EXTERIOR;
            private String assetPath = "";
            private boolean modelReady;
            private Mount defaultMount = Mount.BUMPER_PAIR;
            private final List<Mount> supportedMounts = new ArrayList<>();
            private LightMode defaultLightMode = LightMode.WITH_HEADLIGHTS;
            private final List<LightMode> uiLightModes = new ArrayList<>();
            private final Map<Mount, Anchor> mountAnchors = new EnumMap<>(Mount.class);
            private BeamSpec beam;

            Builder(String id, String name) {
                this.id = id;
                this.name = name;
            }

            Builder spec(String spec) {
                this.spec = spec;
                return this;
            }

            Builder subtitle(String subtitle) {
                this.subtitle = subtitle;
                return this;
            }

            Builder category(Category category) {
                this.category = category;
                return this;
            }

            Builder asset(String assetPath, boolean modelReady) {
                this.assetPath = assetPath;
                this.modelReady = modelReady;
                return this;
            }

            Builder mounts(Mount defaultMount, Mount... supported) {
                this.defaultMount = defaultMount;
                this.supportedMounts.clear();
                if (defaultMount != null) this.supportedMounts.add(defaultMount);
                if (supported != null) this.supportedMounts.addAll(Arrays.asList(supported));
                return this;
            }

            Builder anchor(Mount mount, Anchor anchor) {
                if (mount != null && anchor != null) this.mountAnchors.put(mount, anchor);
                return this;
            }

            Builder lightMode(LightMode defaultMode, LightMode... uiModes) {
                this.defaultLightMode = defaultMode;
                this.uiLightModes.clear();
                if (uiModes != null) this.uiLightModes.addAll(Arrays.asList(uiModes));
                return this;
            }

            Builder beam(BeamSpec beam) {
                this.beam = beam;
                return this;
            }

            Descriptor build() {
                return new Descriptor(this);
            }
        }
    }

    /** Resolved placement of an enabled accessory ready for {@link CarStageView} consumption. */
    static final class Placement {
        final Descriptor descriptor;
        final Mount mount;
        final LightMode lightMode;
        final Anchor anchor;

        Placement(Descriptor descriptor, Mount mount, LightMode lightMode) {
            this.descriptor = descriptor;
            this.mount = mount;
            this.lightMode = lightMode;
            this.anchor = descriptor.stageHook.anchorFor(mount);
        }

        String id() {
            return descriptor.id;
        }

        StageHook stageHook() {
            return descriptor.stageHook;
        }

        boolean isModelReady() {
            return descriptor.modelReady && !descriptor.stageHook.assetPath.isEmpty();
        }

        boolean shouldIlluminate(boolean headlightsOn, boolean highBeamOn) {
            return descriptor.isLighting() && lightMode.shouldIlluminate(headlightsOn, highBeamOn);
        }
    }

    // -------------------------------------------------------------------------
    // Built-in Catalog Registry (adding a future accessory is one Builder entry)
    // -------------------------------------------------------------------------

    private static final List<Descriptor> CATALOG;
    private static final Map<String, Descriptor> BY_ID;

    static {
        List<Descriptor> list = new ArrayList<>();

        list.add(new Descriptor.Builder(ID_HELLA_3000, "Hella Rallye 3000")
                .category(Category.AUX_LIGHTS)
                .spec("2\u00d7 222 mm halogen spotlights")
                .subtitle("2\u00d7 222 mm halogen spotlights \u00b7 Bumper")
                .asset("model/acc_hella_3000.glb", false)
                .mounts(Mount.BUMPER_PAIR, Mount.BUMPER_PAIR, Mount.GRILLE_PAIR)
                .anchor(Mount.BUMPER_PAIR, Anchor.on("chassis", 0f, 0.44f, 1.94f))
                .anchor(Mount.GRILLE_PAIR, Anchor.on("chassis", 0f, 0.56f, 1.88f))
                .lightMode(LightMode.WITH_HEADLIGHTS,
                        LightMode.WITH_HEADLIGHTS, LightMode.ALWAYS_ON, LightMode.OFF)
                .beam(BeamSpec.warmHalogenPair("light_aux_hella", 7.5f))
                .build());

        CATALOG = Collections.unmodifiableList(list);
        Map<String, Descriptor> map = new LinkedHashMap<>(list.size());
        for (Descriptor d : list) {
            map.put(d.id, d);
        }
        BY_ID = Collections.unmodifiableMap(map);
    }

    /** Returns all registered accessories in display order. */
    static List<Descriptor> catalog() {
        return CATALOG;
    }

    /** Returns all registered accessories matching {@code category} in display order. */
    static List<Descriptor> byCategory(Category category) {
        if (category == null) return Collections.emptyList();
        List<Descriptor> out = new ArrayList<>();
        for (Descriptor d : CATALOG) {
            if (d.category == category) out.add(d);
        }
        return Collections.unmodifiableList(out);
    }

    /** Looks up a catalog descriptor by id, or {@code null} when unknown. */
    static Descriptor find(String id) {
        return id == null ? null : BY_ID.get(id);
    }

    // -------------------------------------------------------------------------
    // Immutable User Configuration Snapshot & Persistence
    // -------------------------------------------------------------------------

    private static final class ItemConfig {
        final boolean enabled;
        final Mount mount;
        final LightMode lightMode;

        ItemConfig(boolean enabled, Mount mount, LightMode lightMode) {
            this.enabled = enabled;
            this.mount = mount;
            this.lightMode = lightMode;
        }

        boolean isDefaultFor(Descriptor d) {
            return !enabled && mount == d.defaultMount && lightMode == d.defaultLightMode;
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof ItemConfig)) return false;
            ItemConfig c = (ItemConfig) o;
            return enabled == c.enabled && mount == c.mount && lightMode == c.lightMode;
        }

        @Override public int hashCode() {
            return Objects.hash(enabled, mount, lightMode);
        }
    }

    /** Immutable snapshot of all user accessory toggles, mounts, and illumination modes. */
    static final class State {
        static final State DEFAULT = new State(Collections.emptyMap());

        private final Map<String, ItemConfig> items;

        private State(Map<String, ItemConfig> raw) {
            if (raw == null || raw.isEmpty()) {
                this.items = Collections.emptyMap();
                return;
            }
            Map<String, ItemConfig> clean = new LinkedHashMap<>();
            for (Descriptor d : CATALOG) {
                ItemConfig cfg = raw.get(d.id);
                if (cfg != null && !cfg.isDefaultFor(d)) {
                    clean.put(d.id, cfg);
                }
            }
            this.items = clean.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(clean);
        }

        static State fromJson(String json) {
            return CarAccessories.fromJson(json);
        }

        boolean isEnabled(String id) {
            ItemConfig cfg = id == null ? null : items.get(id);
            return cfg != null && cfg.enabled;
        }

        int enabledCount() {
            int n = 0;
            for (Descriptor d : CATALOG) {
                if (isEnabled(d.id)) n++;
            }
            return n;
        }

        boolean hasAnyEnabled() {
            return enabledCount() > 0;
        }

        Mount mount(String id) {
            Descriptor d = find(id);
            if (d == null) return Mount.BUMPER_PAIR;
            ItemConfig cfg = items.get(id);
            return (cfg != null && d.supportsMount(cfg.mount)) ? cfg.mount : d.defaultMount;
        }

        LightMode lightMode(String id) {
            Descriptor d = find(id);
            if (d == null || !d.isLighting()) return LightMode.OFF;
            ItemConfig cfg = items.get(id);
            return (cfg != null && cfg.lightMode != null) ? cfg.lightMode : d.defaultLightMode;
        }

        State withEnabled(String id, boolean enabled) {
            Descriptor d = find(id);
            if (d == null) return this;
            if (isEnabled(id) == enabled) return this;
            return update(d, new ItemConfig(enabled, mount(id), lightMode(id)));
        }

        State withToggled(String id) {
            Descriptor d = find(id);
            if (d == null) return this;
            return withEnabled(id, !isEnabled(id));
        }

        State withMount(String id, Mount nextMount) {
            Descriptor d = find(id);
            if (d == null || !d.supportsMount(nextMount)) return this;
            if (mount(id) == nextMount) return this;
            return update(d, new ItemConfig(isEnabled(id), nextMount, lightMode(id)));
        }

        State withLightMode(String id, LightMode nextMode) {
            Descriptor d = find(id);
            if (d == null || !d.isLighting() || nextMode == null) return this;
            if (lightMode(id) == nextMode) return this;
            return update(d, new ItemConfig(isEnabled(id), mount(id), nextMode));
        }

        private State update(Descriptor d, ItemConfig nextCfg) {
            if (items.isEmpty() && nextCfg.isDefaultFor(d)) return DEFAULT;
            Map<String, ItemConfig> copy = new LinkedHashMap<>(items);
            if (nextCfg.isDefaultFor(d)) {
                copy.remove(d.id);
            } else {
                copy.put(d.id, nextCfg);
            }
            return copy.isEmpty() ? DEFAULT : new State(copy);
        }

        /** Enabled catalog descriptors in display order. */
        List<Descriptor> enabledAccessories() {
            if (items.isEmpty()) return Collections.emptyList();
            List<Descriptor> out = new ArrayList<>();
            for (Descriptor d : CATALOG) {
                if (isEnabled(d.id)) out.add(d);
            }
            return out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
        }

        /** Resolved 3D placements for all currently enabled accessories in catalog order. */
        List<Placement> enabledPlacements() {
            if (items.isEmpty()) return Collections.emptyList();
            List<Placement> out = new ArrayList<>();
            for (Descriptor d : CATALOG) {
                if (isEnabled(d.id)) {
                    out.add(new Placement(d, mount(d.id), lightMode(d.id)));
                }
            }
            return out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
        }

        /**
         * True when {@code id} is an enabled lighting accessory and its {@link LightMode} calls for
         * illumination given the vehicle's current dipped-beam and high-beam state.
         */
        boolean isLightAccessoryLit(String id, boolean headlightsOn, boolean highBeamOn) {
            Descriptor d = find(id);
            if (d == null || !d.isLighting() || !isEnabled(id)) return false;
            return lightMode(id).shouldIlluminate(headlightsOn, highBeamOn);
        }

        String toJson() {
            JsonObject root = new JsonObject();
            root.addProperty("v", SCHEMA_VERSION);
            JsonObject itemsObj = new JsonObject();
            for (Descriptor d : CATALOG) {
                ItemConfig cfg = items.get(d.id);
                if (cfg == null || cfg.isDefaultFor(d)) continue;
                JsonObject o = new JsonObject();
                o.addProperty("on", cfg.enabled);
                o.addProperty("mount", cfg.mount.key);
                if (d.isLighting()) {
                    o.addProperty("light", cfg.lightMode.key);
                }
                itemsObj.add(d.id, o);
            }
            root.add("items", itemsObj);
            return root.toString();
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof State)) return false;
            State s = (State) o;
            return items.equals(s.items);
        }

        @Override public int hashCode() {
            return items.hashCode();
        }

        @Override public String toString() {
            return toJson();
        }
    }

    /** Deserializes a {@link State} from JSON, falling back cleanly to {@link State#DEFAULT} on missing/corrupt input. */
    static State fromJson(String json) {
        if (json == null || json.trim().isEmpty()) return State.DEFAULT;
        try {
            JsonElement parsed = JsonParser.parseString(json);
            if (parsed == null || !parsed.isJsonObject()) return State.DEFAULT;
            JsonObject root = parsed.getAsJsonObject();
            JsonElement itemsEl = root.get("items");
            if (itemsEl == null || !itemsEl.isJsonObject()) return State.DEFAULT;
            JsonObject itemsObj = itemsEl.getAsJsonObject();
            if (itemsObj.size() == 0) return State.DEFAULT;

            Map<String, ItemConfig> map = new LinkedHashMap<>();
            for (Descriptor d : CATALOG) {
                JsonElement el = itemsObj.get(d.id);
                if (el == null || !el.isJsonObject()) continue;
                JsonObject o = el.getAsJsonObject();
                boolean enabled = optBoolean(o, "on", false);
                Mount mount = Mount.fromKey(optString(o, "mount", null), d.defaultMount);
                if (!d.supportsMount(mount)) mount = d.defaultMount;
                LightMode light = d.isLighting()
                        ? LightMode.fromKey(optString(o, "light", null), d.defaultLightMode)
                        : LightMode.OFF;
                ItemConfig cfg = new ItemConfig(enabled, mount, light);
                if (!cfg.isDefaultFor(d)) {
                    map.put(d.id, cfg);
                }
            }
            return map.isEmpty() ? State.DEFAULT : new State(map);
        } catch (RuntimeException ignored) {
            return State.DEFAULT;
        }
    }

    private static boolean optBoolean(JsonObject o, String key, boolean fallback) {
        JsonElement el = o.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) return fallback;
        return el.getAsBoolean();
    }

    private static String optString(JsonObject o, String key, String fallback) {
        JsonElement el = o.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) return fallback;
        return el.getAsString();
    }

    static State load(Context context) {
        if (context == null) return State.DEFAULT;
        return load(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE));
    }

    static State load(SharedPreferences prefs) {
        if (prefs == null) return State.DEFAULT;
        try {
            return fromJson(prefs.getString(PREFS_KEY, ""));
        } catch (RuntimeException ignored) {
            return State.DEFAULT;
        }
    }

    static void save(Context context, State state) {
        if (context == null) return;
        save(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), state);
    }

    static void save(SharedPreferences prefs, State state) {
        if (prefs == null) return;
        State clean = state != null ? state : State.DEFAULT;
        SharedPreferences.Editor ed = prefs.edit();
        if (ed != null) {
            ed.putString(PREFS_KEY, clean.toJson()).apply();
        }
    }
}
