package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class CarAccessoriesTest {
    private static final float EPS = 1e-4f;

    @Test public void catalogContainsHellaRallye3000WithExpectedDefaultsAndStageHook() {
        List<CarAccessories.Descriptor> all = CarAccessories.catalog();
        assertFalse(all.isEmpty());

        CarAccessories.Descriptor hella = CarAccessories.find(CarAccessories.ID_HELLA_3000);
        assertNotNull(hella);
        assertEquals("hella_3000", hella.id);
        assertEquals("Hella Rallye 3000", hella.name);
        assertEquals(CarAccessories.Category.AUX_LIGHTS, hella.category);
        assertTrue(hella.isLighting());
        assertFalse(hella.modelReady);
        assertEquals("model/acc_hella_3000.glb", hella.assetPath());
        assertEquals(CarAccessories.Mount.BUMPER_PAIR, hella.defaultMount);
        assertEquals(
                Arrays.asList(CarAccessories.Mount.BUMPER_PAIR, CarAccessories.Mount.GRILLE_PAIR),
                hella.supportedMounts);
        assertEquals(CarAccessories.LightMode.WITH_HEADLIGHTS, hella.defaultLightMode);
        assertEquals(
                Arrays.asList(
                        CarAccessories.LightMode.WITH_HEADLIGHTS,
                        CarAccessories.LightMode.ALWAYS_ON,
                        CarAccessories.LightMode.OFF),
                hella.uiLightModes);
        assertEquals("2\u00d7 222 mm halogen spotlights \u00b7 Bumper", hella.subtitle);
        assertEquals("2\u00d7 222 mm halogen spotlights \u00b7 Grille",
                hella.subtitleFor(CarAccessories.Mount.GRILLE_PAIR));

        List<CarAccessories.Descriptor> auxLights =
                CarAccessories.byCategory(CarAccessories.Category.AUX_LIGHTS);
        assertTrue(auxLights.contains(hella));
        assertTrue(CarAccessories.byCategory(null).isEmpty());
        assertNull(CarAccessories.find(null));
        assertNull(CarAccessories.find("nonexistent_accessory"));

        // Verify 3D StageHook anchor transforms and halogen beam spec
        CarAccessories.StageHook hook = hella.stageHook;
        assertNotNull(hook);
        assertFalse(hook.modelReady);
        assertNotNull(hook.beam);
        assertEquals("light_aux_hella", hook.beam.emissiveMaterial);
        assertTrue(hook.beam.castsGroundBeam);
        assertTrue(hook.beam.intensity > 0f);

        CarAccessories.Anchor bumper = hook.anchorFor(CarAccessories.Mount.BUMPER_PAIR);
        CarAccessories.Anchor grille = hook.anchorFor(CarAccessories.Mount.GRILLE_PAIR);
        assertEquals("chassis", bumper.parentNode);
        assertEquals("chassis", grille.parentNode);
        assertTrue(grille.y > bumper.y);

        float[] mat = new float[16];
        bumper.toMatrix(mat, 0);
        assertEquals(1f, mat[0], EPS);
        assertEquals(1f, mat[5], EPS);
        assertEquals(1f, mat[10], EPS);
        assertEquals(bumper.x, mat[12], EPS);
        assertEquals(bumper.y, mat[13], EPS);
        assertEquals(bumper.z, mat[14], EPS);
        assertEquals(1f, mat[15], EPS);
    }

    @Test public void descriptorBuilderSupportsNonLightingExteriorAccessories() {
        CarAccessories.Descriptor flaps = new CarAccessories.Descriptor.Builder("rally_flaps", "Rally Mudflaps")
                .category(CarAccessories.Category.RALLY)
                .spec("4\u00d7 Polyurethane flaps")
                .asset("model/acc_rally_flaps.glb", false)
                .mounts(CarAccessories.Mount.REAR_APRONS)
                .build();

        assertFalse(flaps.isLighting());
        assertEquals(CarAccessories.LightMode.OFF, flaps.defaultLightMode);
        assertTrue(flaps.uiLightModes.isEmpty());
        assertEquals("4\u00d7 Polyurethane flaps \u00b7 Rear", flaps.subtitle);
    }

    @Test public void stateIsImmutableAndCanonicalizesDefaults() {
        CarAccessories.State def = CarAccessories.State.DEFAULT;
        assertFalse(def.isEnabled(CarAccessories.ID_HELLA_3000));
        assertEquals(0, def.enabledCount());
        assertFalse(def.hasAnyEnabled());
        assertEquals(CarAccessories.Mount.BUMPER_PAIR, def.mount(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.LightMode.WITH_HEADLIGHTS, def.lightMode(CarAccessories.ID_HELLA_3000));
        assertTrue(def.enabledAccessories().isEmpty());
        assertTrue(def.enabledPlacements().isEmpty());

        // Enabling produces a distinct snapshot without mutating DEFAULT
        CarAccessories.State s1 = def.withEnabled(CarAccessories.ID_HELLA_3000, true);
        assertFalse(def.isEnabled(CarAccessories.ID_HELLA_3000));
        assertTrue(s1.isEnabled(CarAccessories.ID_HELLA_3000));
        assertEquals(1, s1.enabledCount());
        assertTrue(s1.hasAnyEnabled());
        assertNotEquals(def, s1);

        // Changing mount and light mode preserves immutability
        CarAccessories.State s2 = s1
                .withMount(CarAccessories.ID_HELLA_3000, CarAccessories.Mount.GRILLE_PAIR)
                .withLightMode(CarAccessories.ID_HELLA_3000, CarAccessories.LightMode.ALWAYS_ON);
        assertEquals(CarAccessories.Mount.BUMPER_PAIR, s1.mount(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.LightMode.WITH_HEADLIGHTS, s1.lightMode(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.Mount.GRILLE_PAIR, s2.mount(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.LightMode.ALWAYS_ON, s2.lightMode(CarAccessories.ID_HELLA_3000));

        // Resolved stage placement reflects active mount & light mode
        List<CarAccessories.Placement> placements = s2.enabledPlacements();
        assertEquals(1, placements.size());
        CarAccessories.Placement p = placements.get(0);
        assertEquals(CarAccessories.ID_HELLA_3000, p.id());
        assertEquals(CarAccessories.Mount.GRILLE_PAIR, p.mount);
        assertEquals(CarAccessories.LightMode.ALWAYS_ON, p.lightMode);
        assertFalse(p.isModelReady());

        // Disabling while keeping non-default mount/mode remembers those sub-options
        CarAccessories.State s3 = s2.withToggled(CarAccessories.ID_HELLA_3000);
        assertFalse(s3.isEnabled(CarAccessories.ID_HELLA_3000));
        assertEquals(0, s3.enabledCount());
        assertEquals(CarAccessories.Mount.GRILLE_PAIR, s3.mount(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.LightMode.ALWAYS_ON, s3.lightMode(CarAccessories.ID_HELLA_3000));

        // Restoring mount and light mode back to defaults canonicalizes back to State.DEFAULT
        CarAccessories.State s4 = s3
                .withMount(CarAccessories.ID_HELLA_3000, CarAccessories.Mount.BUMPER_PAIR)
                .withLightMode(CarAccessories.ID_HELLA_3000, CarAccessories.LightMode.WITH_HEADLIGHTS);
        assertEquals(def, s4);
        assertEquals(def.hashCode(), s4.hashCode());
    }

    @Test public void stateIgnoresUnknownIdsNullsAndUnsupportedMounts() {
        CarAccessories.State s = CarAccessories.State.DEFAULT.withEnabled(CarAccessories.ID_HELLA_3000, true);
        assertSame(s, s.withEnabled("unknown_id", true));
        assertSame(s, s.withEnabled(null, true));
        assertSame(s, s.withToggled("unknown_id"));
        assertSame(s, s.withEnabled(CarAccessories.ID_HELLA_3000, true));
        assertSame(s, s.withMount(CarAccessories.ID_HELLA_3000, null));
        assertSame(s, s.withMount(CarAccessories.ID_HELLA_3000, CarAccessories.Mount.REAR_APRONS));
        assertSame(s, s.withMount("unknown_id", CarAccessories.Mount.BUMPER_PAIR));
        assertSame(s, s.withLightMode(CarAccessories.ID_HELLA_3000, null));
        assertSame(s, s.withLightMode("unknown_id", CarAccessories.LightMode.ALWAYS_ON));
    }

    @Test public void isLightAccessoryLitEvaluatesAllTriggerModesCorrectly() {
        String id = CarAccessories.ID_HELLA_3000;

        // Disabled accessory never illuminates, even in ALWAYS_ON mode
        CarAccessories.State disabledAlways = CarAccessories.State.DEFAULT
                .withLightMode(id, CarAccessories.LightMode.ALWAYS_ON);
        assertFalse(disabledAlways.isLightAccessoryLit(id, false, false));
        assertFalse(disabledAlways.isLightAccessoryLit(id, true, false));
        assertFalse(disabledAlways.isLightAccessoryLit(id, false, true));
        assertFalse(disabledAlways.isLightAccessoryLit(id, true, true));

        // Unknown accessory never illuminates
        assertFalse(disabledAlways.isLightAccessoryLit("unknown", true, true));
        assertFalse(disabledAlways.isLightAccessoryLit(null, true, true));

        // WITH_HEADLIGHTS
        CarAccessories.State withHeadlights = CarAccessories.State.DEFAULT
                .withEnabled(id, true)
                .withLightMode(id, CarAccessories.LightMode.WITH_HEADLIGHTS);
        assertFalse(withHeadlights.isLightAccessoryLit(id, false, false));
        assertTrue(withHeadlights.isLightAccessoryLit(id, true, false));
        assertFalse(withHeadlights.isLightAccessoryLit(id, false, true));
        assertTrue(withHeadlights.isLightAccessoryLit(id, true, true));

        // HIGH_BEAM
        CarAccessories.State highBeam = withHeadlights
                .withLightMode(id, CarAccessories.LightMode.HIGH_BEAM);
        assertFalse(highBeam.isLightAccessoryLit(id, false, false));
        assertFalse(highBeam.isLightAccessoryLit(id, true, false));
        assertTrue(highBeam.isLightAccessoryLit(id, false, true));
        assertTrue(highBeam.isLightAccessoryLit(id, true, true));

        // ALWAYS_ON
        CarAccessories.State alwaysOn = withHeadlights
                .withLightMode(id, CarAccessories.LightMode.ALWAYS_ON);
        assertTrue(alwaysOn.isLightAccessoryLit(id, false, false));
        assertTrue(alwaysOn.isLightAccessoryLit(id, true, false));
        assertTrue(alwaysOn.isLightAccessoryLit(id, false, true));
        assertTrue(alwaysOn.isLightAccessoryLit(id, true, true));

        // OFF
        CarAccessories.State off = withHeadlights
                .withLightMode(id, CarAccessories.LightMode.OFF);
        assertFalse(off.isLightAccessoryLit(id, false, false));
        assertFalse(off.isLightAccessoryLit(id, true, false));
        assertFalse(off.isLightAccessoryLit(id, false, true));
        assertFalse(off.isLightAccessoryLit(id, true, true));
    }

    @Test public void jsonRoundTripPreservesEnabledMountAndLightMode() {
        assertEquals(CarAccessories.State.DEFAULT,
                CarAccessories.fromJson(CarAccessories.State.DEFAULT.toJson()));

        CarAccessories.State configured = CarAccessories.State.DEFAULT
                .withEnabled(CarAccessories.ID_HELLA_3000, true)
                .withMount(CarAccessories.ID_HELLA_3000, CarAccessories.Mount.GRILLE_PAIR)
                .withLightMode(CarAccessories.ID_HELLA_3000, CarAccessories.LightMode.HIGH_BEAM);

        String json = configured.toJson();
        CarAccessories.State restored = CarAccessories.State.fromJson(json);
        assertEquals(configured, restored);
        assertEquals(configured.hashCode(), restored.hashCode());
        assertTrue(restored.isEnabled(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.Mount.GRILLE_PAIR, restored.mount(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.LightMode.HIGH_BEAM, restored.lightMode(CarAccessories.ID_HELLA_3000));

        // Disabled state with saved non-default mount/mode also round-trips cleanly
        CarAccessories.State savedWhileOff = configured.withEnabled(CarAccessories.ID_HELLA_3000, false);
        CarAccessories.State restoredOff = CarAccessories.fromJson(savedWhileOff.toJson());
        assertEquals(savedWhileOff, restoredOff);
        assertFalse(restoredOff.isEnabled(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.Mount.GRILLE_PAIR, restoredOff.mount(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.LightMode.HIGH_BEAM, restoredOff.lightMode(CarAccessories.ID_HELLA_3000));
    }

    @Test public void fromJsonFallsBackGracefullyOnCorruptOrUnknownPayloads() {
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.fromJson(null));
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.fromJson(""));
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.fromJson("   "));
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.fromJson("{not valid json"));
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.fromJson("[]"));
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.fromJson("42"));
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.fromJson("null"));
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.fromJson("{}"));
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.fromJson("{\"v\":1,\"items\":[]}"));
        assertEquals(CarAccessories.State.DEFAULT,
                CarAccessories.fromJson("{\"v\":1,\"items\":{\"hella_3000\":\"bad\"}}"));

        // Invalid enum keys and wrong primitive types fall back to descriptor defaults; unknown IDs are ignored
        String partialBad = "{\"v\":1,\"items\":{"
                + "\"hella_3000\":{\"on\":true,\"mount\":\"rear_aprons\",\"light\":\"strobe_party\"},"
                + "\"retired_future_item\":{\"on\":true,\"mount\":\"roof_bar\"}"
                + "}}";
        CarAccessories.State parsed = CarAccessories.fromJson(partialBad);
        assertTrue(parsed.isEnabled(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.Mount.BUMPER_PAIR, parsed.mount(CarAccessories.ID_HELLA_3000));
        assertEquals(CarAccessories.LightMode.WITH_HEADLIGHTS, parsed.lightMode(CarAccessories.ID_HELLA_3000));
        assertEquals(1, parsed.enabledCount());
    }

    @Test public void sharedPreferencesLoadAndSaveRoundTripAndHandleNulls() {
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.load((Context) null));
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.load((SharedPreferences) null));
        CarAccessories.save((Context) null, CarAccessories.State.DEFAULT);
        CarAccessories.save((SharedPreferences) null, CarAccessories.State.DEFAULT);

        Map<String, Object> backing = new HashMap<>();
        Context ctx = fakePrefsContext(backing);

        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.load(ctx));

        CarAccessories.State custom = CarAccessories.State.DEFAULT
                .withEnabled(CarAccessories.ID_HELLA_3000, true)
                .withMount(CarAccessories.ID_HELLA_3000, CarAccessories.Mount.GRILLE_PAIR)
                .withLightMode(CarAccessories.ID_HELLA_3000, CarAccessories.LightMode.ALWAYS_ON);
        CarAccessories.save(ctx, custom);

        assertTrue(backing.get(CarAccessories.PREFS_KEY) instanceof String);
        assertEquals(custom, CarAccessories.load(ctx));

        // Corrupting the backing store value falls back safely to DEFAULT
        backing.put(CarAccessories.PREFS_KEY, "{{corrupt");
        assertEquals(CarAccessories.State.DEFAULT, CarAccessories.load(ctx));
    }

    private static Context fakePrefsContext(Map<String, Object> store) {
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "putInt":
                        case "putBoolean":
                        case "putString":
                        case "putLong":
                        case "putFloat":
                            store.put((String) args[0], args[1]);
                            return proxy;
                        case "remove":
                            store.remove((String) args[0]);
                            return proxy;
                        case "clear":
                            store.clear();
                            return proxy;
                        case "commit":
                            return true;
                        case "apply":
                            return null;
                        default:
                            return proxy;
                    }
                });
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getString": {
                            Object v = store.get(args[0]);
                            return v instanceof String ? v : args[1];
                        }
                        case "contains":
                            return store.containsKey(args[0]);
                        case "edit":
                            return editor;
                        default:
                            return null;
                    }
                });
        return new ContextWrapper(null) {
            @Override public Context getApplicationContext() {
                return this;
            }

            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                assertEquals(CarAccessories.PREFS_NAME, name);
                return prefs;
            }
        };
    }
}
