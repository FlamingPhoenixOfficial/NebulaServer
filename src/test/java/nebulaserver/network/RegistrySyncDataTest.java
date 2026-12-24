package nebulaserver.network;

import nebulaserver.json.Json;
import nebulaserver.nbt.NbtCodec;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public final class RegistrySyncDataTest {
    private RegistrySyncDataTest() {
    }

    public static void run() throws IOException {
        testBiomeSync();
        testDimensionSync();
        testVariantSync();
        testTimelineSync();
        testTypeTransformations();
    }

    private static void testBiomeSync() throws IOException {
        Map<String, Object> root = decode(RegistrySyncData.transform("minecraft:worldgen/biome", Json.parse("""
                {
                  "temperature": 0.8,
                  "downfall": 0.4,
                  "carvers": [],
                  "features": [],
                  "attributes": {
                    "minecraft:audio/music_volume": 0.5,
                    "minecraft:visual/sky_color": "#78a7ff",
                    "minecraft:visual/ambient_particles": {"argument": [{"probability": 0.25}]},
                    "minecraft:visual/water_fog_end_distance": {"argument": 64.0},
                    "minecraft:gameplay/natural_mob_spawns": {}
                  }
                }
                """)));
        if (root.containsKey("carvers") || root.containsKey("features")) {
            throw new AssertionError("Biome server-only lists were not removed");
        }
        assertFloat(root.get("temperature"), 0.8f);
        assertFloat(root.get("downfall"), 0.4f);
        Map<String, Object> attributes = map(root.get("attributes"));
        if (!attributes.keySet().equals(java.util.Set.of(
                "minecraft:audio/music_volume",
                "minecraft:visual/sky_color",
                "minecraft:visual/ambient_particles",
                "minecraft:visual/water_fog_end_distance"))) {
            throw new AssertionError("Biome attributes were not filtered: " + attributes.keySet());
        }
        assertFloat(attributes.get("minecraft:audio/music_volume"), 0.5f);
        Map<String, Object> particles = map(attributes.get("minecraft:visual/ambient_particles"));
        List<Object> arguments = list(particles.get("argument"));
        assertFloat(map(arguments.get(0)).get("probability"), 0.25f);
        Map<String, Object> waterFog = map(attributes.get("minecraft:visual/water_fog_end_distance"));
        assertFloat(waterFog.get("argument"), 64.0f);
    }

    private static void testDimensionSync() throws IOException {
        Map<String, Object> root = decode(RegistrySyncData.transform("minecraft:dimension_type", Json.parse("""
                {
                  "ambient_light": 0.0,
                  "attributes": {
                    "minecraft:visual/cloud_height": 192.0,
                    "minecraft:visual/sky_color": "#78a7ff",
                    "minecraft:gameplay/bed_rule": {"can_sleep": "always"}
                  }
                }
                """)));
        assertFloat(root.get("ambient_light"), 0.0f);
        Map<String, Object> attributes = map(root.get("attributes"));
        if (!attributes.keySet().equals(java.util.Set.of(
                "minecraft:visual/cloud_height", "minecraft:visual/sky_color"))) {
            throw new AssertionError("Dimension attributes were not filtered: " + attributes.keySet());
        }
        assertFloat(attributes.get("minecraft:visual/cloud_height"), 192.0f);
    }

    private static void testVariantSync() throws IOException {
        Map<String, Object> root = decode(RegistrySyncData.transform("minecraft:wolf_variant",
                Json.parse("{\"spawn_conditions\":[],\"asset_id\":\"minecraft:ashen\",\"priority\":1}")));
        if (root.containsKey("spawn_conditions")) {
            throw new AssertionError("Variant spawn conditions were not removed");
        }
        if (!"minecraft:ashen".equals(root.get("asset_id"))) {
            throw new AssertionError("Variant fields were changed unexpectedly");
        }
    }

    private static void testTimelineSync() throws IOException {
        Map<String, Object> root = decode(RegistrySyncData.transform("minecraft:timeline", Json.parse("""
                {
                  "tracks": {
                    "minecraft:visual/star_brightness": {
                      "keyframes": [{"ticks": 0, "value": 0.5}],
                      "ease": {"type": "cubic_bezier", "cubic_bezier": [0.1, 0.2, 0.3, 0.4]}
                    },
                    "minecraft:gameplay/bees_stay_in_hive": {"keyframes": []}
                  }
                }
                """)));
        Map<String, Object> tracks = map(root.get("tracks"));
        if (!tracks.keySet().equals(java.util.Set.of("minecraft:visual/star_brightness"))) {
            throw new AssertionError("Timeline tracks were not filtered: " + tracks.keySet());
        }
        Map<String, Object> track = map(tracks.get("minecraft:visual/star_brightness"));
        assertFloat(map(list(track.get("keyframes")).get(0)).get("value"), 0.5f);
        List<Object> bezier = list(map(track.get("ease")).get("cubic_bezier"));
        for (int index = 0; index < bezier.size(); index++) {
            float expected = new float[] {0.1f, 0.2f, 0.3f, 0.4f}[index];
            assertFloat(bezier.get(index), expected);
        }

        Map<String, Object> empty = decode(RegistrySyncData.transform("minecraft:timeline",
                Json.parse("{\"tracks\":{\"minecraft:gameplay/bees_stay_in_hive\":{}}}")));
        if (empty.containsKey("tracks")) {
            throw new AssertionError("Empty timeline tracks were not removed");
        }
    }

    private static void testTypeTransformations() throws IOException {
        Map<String, Object> provider = decode(RegistrySyncData.transform(
                "minecraft:worldgen/block_state_provider",
                Json.parse("{\"type\":\"minecraft:weighted_list\",\"seed\":12345678901,\"scale\":2.0}")));
        if (!(provider.get("seed") instanceof Long seed) || seed != 12_345_678_901L) {
            throw new AssertionError("Block state provider seed was not encoded as LONG");
        }
        assertFloat(provider.get("scale"), 2.0f);

        Map<String, Object> enchantment = decode(RegistrySyncData.transform("minecraft:enchantment",
                Json.parse("""
                        {
                          "effects": {
                            "minecraft:damage": [{"effect": {"value": {"base": 1.0, "per_level_above_first": 0.5}}}],
                            "minecraft:location_changed": [{"effect": {"offset": [1, 2, 3]}}]
                          }
                        }
                        """)));
        Map<String, Object> effects = map(enchantment.get("effects"));
        Map<String, Object> damage = map(list(effects.get("minecraft:damage")).get(0));
        Map<String, Object> value = map(map(damage.get("effect")).get("value"));
        assertFloat(value.get("base"), 1.0f);
        assertFloat(value.get("per_level_above_first"), 0.5f);
        Map<String, Object> moved = map(list(effects.get("minecraft:location_changed")).get(0));
        Object offset = map(moved.get("effect")).get("offset");
        if (!(offset instanceof int[] ints) || !Arrays.equals(ints, new int[] {1, 2, 3})) {
            throw new AssertionError("Enchantment predicate offset was not encoded as INT_ARRAY");
        }

        List<Object> transformer = list(RegistrySyncData.transform("minecraft:block_transformer",
                Json.parse("[{\"block_state_provider\":{\"rules\":[{\"if_true\":{\"predicates\":[{\"offset\":[4,5,6]}]}}]}}]")));
        Map<String, Object> rule = map(list(map(map(transformer.get(0)).get("block_state_provider")).get("rules")).get(0));
        Object ruleOffset = map(list(map(rule.get("if_true")).get("predicates")).get(0)).get("offset");
        if (!(ruleOffset instanceof int[] ruleInts) || !Arrays.equals(ruleInts, new int[] {4, 5, 6})) {
            throw new AssertionError("Block transformer offset was not encoded as INT_ARRAY");
        }

        Object arrays = NbtCodec.readAnonymous(NbtCodec.writeAnonymous(Map.of(
                "ints", new int[] {1, 2}, "longs", new long[] {3, 4})));
        if (!(arrays instanceof Map<?, ?> decoded) || !(decoded.get("ints") instanceof int[] arrayInts)
                || !Arrays.equals(arrayInts, new int[] {1, 2})
                || !(decoded.get("longs") instanceof long[] arrayLongs)
                || !Arrays.equals(arrayLongs, new long[] {3, 4})) {
            throw new AssertionError("NBT array types did not round-trip");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> decode(Object transformed) throws IOException {
        return (Map<String, Object>) NbtCodec.readAnonymous(NbtCodec.writeAnonymous(transformed));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?>)) {
            throw new AssertionError("Expected compound, got " + value);
        }
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        if (!(value instanceof List<?>)) {
            throw new AssertionError("Expected list, got " + value);
        }
        return (List<Object>) value;
    }

    private static void assertFloat(Object value, float expected) {
        if (!(value instanceof Float actual) || actual != expected) {
            throw new AssertionError("Expected FLOAT " + expected + ", got " + value);
        }
    }
}
