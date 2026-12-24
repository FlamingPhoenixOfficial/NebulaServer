package nebulaserver.network;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Converts generated registry JSON into the client sync format used by
 * Minecraft 26.4.1. The network codecs use FLOAT and array NBT tags for some
 * fields and omit server-only fields from several registries.
 */
final class RegistrySyncData {
    private static final String BIOME = "minecraft:worldgen/biome";
    private static final String DIMENSION_TYPE = "minecraft:dimension_type";
    private static final String TIMELINE = "minecraft:timeline";

    private static final Set<String> BIOME_ATTRIBUTES = Set.of(
            "minecraft:audio/ambient_sounds",
            "minecraft:audio/background_music",
            "minecraft:audio/music_volume",
            "minecraft:visual/ambient_particles",
            "minecraft:visual/fog_color",
            "minecraft:visual/sky_color",
            "minecraft:visual/water_fog_color",
            "minecraft:visual/water_fog_end_distance"
    );

    private static final Set<String> DIMENSION_ATTRIBUTES = Set.of(
            "minecraft:audio/ambient_sounds",
            "minecraft:audio/background_music",
            "minecraft:gameplay/fast_lava",
            "minecraft:gameplay/piglins_zombify",
            "minecraft:gameplay/sky_light_level",
            "minecraft:gameplay/water_evaporates",
            "minecraft:visual/ambient_light_color",
            "minecraft:visual/cloud_color",
            "minecraft:visual/cloud_height",
            "minecraft:visual/default_dripstone_particle",
            "minecraft:visual/fog_color",
            "minecraft:visual/fog_end_distance",
            "minecraft:visual/fog_start_distance",
            "minecraft:visual/has_sky_occluder",
            "minecraft:visual/sky_color",
            "minecraft:visual/sky_light_color",
            "minecraft:visual/sky_light_factor"
    );

    private static final Set<String> TIMELINE_TRACKS = Set.of(
            "minecraft:audio/firefly_bush_sounds",
            "minecraft:gameplay/creaking_active",
            "minecraft:gameplay/sky_light_level",
            "minecraft:visual/cloud_color",
            "minecraft:visual/fog_color",
            "minecraft:visual/moon_angle",
            "minecraft:visual/moon_phase",
            "minecraft:visual/sky_color",
            "minecraft:visual/sky_light_color",
            "minecraft:visual/sky_light_factor",
            "minecraft:visual/star_angle",
            "minecraft:visual/star_brightness",
            "minecraft:visual/sun_angle",
            "minecraft:visual/sunrise_sunset_color"
    );

    private static final Set<String> VARIANT_REGISTRIES = Set.of(
            "minecraft:wolf_variant",
            "minecraft:pig_variant",
            "minecraft:frog_variant",
            "minecraft:cat_variant",
            "minecraft:cow_variant",
            "minecraft:chicken_variant",
            "minecraft:zombie_nautilus_variant"
    );

    private static final Map<String, Map<String, Kind>> RULES = createRules();

    private RegistrySyncData() {
    }

    static Object transform(String registry, Object value) throws IOException {
        return transform(registry, value, "");
    }

    private static Object transform(String registry, Object value, String path) throws IOException {
        Kind kind = RULES.getOrDefault(registry, Map.of()).get(path);
        if (kind != null) {
            if (kind == Kind.FLOAT && value instanceof BigDecimal decimal) {
                return Float.valueOf(decimal.floatValue());
            }
            if (kind == Kind.LONG && value instanceof BigDecimal decimal) {
                return Long.valueOf(decimal.longValueExact());
            }
            if (kind == Kind.INT_ARRAY && value instanceof List<?> list) {
                int[] result = new int[list.size()];
                for (int index = 0; index < list.size(); index++) {
                    if (!(list.get(index) instanceof BigDecimal decimal)) {
                        throw new IOException("Expected integers in registry array at " + path);
                    }
                    result[index] = decimal.intValueExact();
                }
                return result;
            }
        }

        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IOException("Registry JSON object keys must be strings");
                }
                if (skip(registry, path, key)) {
                    continue;
                }
                String childPath = path.isEmpty() ? normalize(key) : path + "/" + normalize(key);
                result.put(key, transform(registry, entry.getValue(), childPath));
            }
            if (registry.equals(TIMELINE) && path.isEmpty()
                    && result.get("tracks") instanceof Map<?, ?> tracks && tracks.isEmpty()) {
                result.remove("tracks");
            }
            return result;
        }
        if (value instanceof List<?> list) {
            String childPath = path.isEmpty() ? "[]" : path + "/[]";
            List<Object> result = new ArrayList<>(list.size());
            for (Object item : list) {
                result.add(transform(registry, item, childPath));
            }
            return result;
        }
        return value;
    }

    private static boolean skip(String registry, String path, String key) {
        if (path.isEmpty()) {
            if (registry.equals(BIOME) && (key.equals("carvers") || key.equals("features"))) {
                return true;
            }
            if (VARIANT_REGISTRIES.contains(registry) && key.equals("spawn_conditions")) {
                return true;
            }
        }
        if (path.equals("attributes")) {
            if (registry.equals(BIOME)) {
                return !BIOME_ATTRIBUTES.contains(key);
            }
            if (registry.equals(DIMENSION_TYPE)) {
                return !DIMENSION_ATTRIBUTES.contains(key);
            }
        }
        if (registry.equals(TIMELINE) && path.equals("tracks")) {
            return !TIMELINE_TRACKS.contains(key);
        }
        return false;
    }

    private static String normalize(String key) {
        return key.contains(":") ? "*" : key;
    }

    private static Map<String, Map<String, Kind>> createRules() {
        Map<String, Map<String, Kind>> rules = new HashMap<>();

        add(rules, BIOME, Kind.FLOAT,
                "temperature",
                "downfall",
                "attributes/*",
                "attributes/*/argument",
                "attributes/*/argument/[]/probability");

        add(rules, "minecraft:sulfur_cube_archetype", Kind.FLOAT,
                "contact_damage/amount",
                "knockback_modifiers/horizontal_power",
                "knockback_modifiers/vertical_power",
                "location_based_effects/[]/effect/height",
                "location_based_effects/[]/effect/radius",
                "sound_settings/push_sound_cooldown",
                "sound_settings/push_sound_impulse_threshold");
        add(rules, "minecraft:sulfur_cube_archetype", Kind.INT_ARRAY,
                "location_based_effects/[]/effect/offset",
                "location_based_effects/[]/effect/predicate/predicates/[]/offset");

        add(rules, DIMENSION_TYPE, Kind.FLOAT, "ambient_light", "attributes/*");
        add(rules, "minecraft:damage_type", Kind.FLOAT, "exhaustion");

        add(rules, "minecraft:enchantment", Kind.FLOAT,
                "effects/*/[]/amount/added",
                "effects/*/[]/amount/base",
                "effects/*/[]/amount/denominator/base",
                "effects/*/[]/amount/denominator/per_level_above_first",
                "effects/*/[]/amount/numerator/base",
                "effects/*/[]/amount/numerator/per_level_above_first",
                "effects/*/[]/amount/per_level_above_first",
                "effects/*/[]/effect/amount",
                "effects/*/[]/effect/chance/denominator/base",
                "effects/*/[]/effect/chance/denominator/per_level_above_first",
                "effects/*/[]/effect/chance/numerator/base",
                "effects/*/[]/effect/chance/numerator/per_level_above_first",
                "effects/*/[]/effect/duration",
                "effects/*/[]/effect/duration/base",
                "effects/*/[]/effect/duration/per_level_above_first",
                "effects/*/[]/effect/effects/[]/amount",
                "effects/*/[]/effect/effects/[]/amount/base",
                "effects/*/[]/effect/effects/[]/amount/per_level_above_first",
                "effects/*/[]/effect/effects/[]/magnitude/base",
                "effects/*/[]/effect/effects/[]/magnitude/per_level_above_first",
                "effects/*/[]/effect/effects/[]/max_damage",
                "effects/*/[]/effect/effects/[]/min_damage",
                "effects/*/[]/effect/effects/[]/pitch",
                "effects/*/[]/effect/effects/[]/volume",
                "effects/*/[]/effect/factor",
                "effects/*/[]/effect/height",
                "effects/*/[]/effect/horizontal_velocity/movement_scale",
                "effects/*/[]/effect/knockback_multiplier/fallback/base",
                "effects/*/[]/effect/knockback_multiplier/fallback/per_level_above_first",
                "effects/*/[]/effect/knockback_multiplier/values/[]",
                "effects/*/[]/effect/max_amplifier",
                "effects/*/[]/effect/max_duration/base",
                "effects/*/[]/effect/max_duration/per_level_above_first",
                "effects/*/[]/effect/min_amplifier",
                "effects/*/[]/effect/min_duration",
                "effects/*/[]/effect/pitch/max_exclusive",
                "effects/*/[]/effect/pitch/min_inclusive",
                "effects/*/[]/effect/radius",
                "effects/*/[]/effect/radius/max",
                "effects/*/[]/effect/radius/min",
                "effects/*/[]/effect/radius/value/base",
                "effects/*/[]/effect/radius/value/per_level_above_first",
                "effects/*/[]/effect/speed",
                "effects/*/[]/effect/value",
                "effects/*/[]/effect/value/base",
                "effects/*/[]/effect/value/per_level_above_first",
                "effects/*/[]/effect/vertical_position/offset",
                "effects/*/[]/effect/vertical_velocity/base",
                "effects/*/[]/effect/volume",
                "effects/*/[]/requirements/chance/amount/base",
                "effects/*/[]/requirements/chance/amount/per_level_above_first",
                "effects/*/[]/requirements/terms/[]/chance",
                "effects/*/[]/requirements/terms/[]/chance/amount",
                "effects/*/value/base",
                "effects/*/value/per_level_above_first");
        add(rules, "minecraft:enchantment", Kind.INT_ARRAY,
                "effects/*/[]/effect/offset",
                "effects/*/[]/effect/predicate/predicates/[]/offset");

        add(rules, "minecraft:jukebox_song", Kind.FLOAT, "length_in_seconds");
        add(rules, "minecraft:instrument", Kind.FLOAT, "range", "use_duration");
        add(rules, TIMELINE, Kind.FLOAT,
                "tracks/*/keyframes/[]/value",
                "tracks/*/ease/cubic_bezier/[]");

        add(rules, "minecraft:block_transformer", Kind.INT_ARRAY,
                "[]/block_state_provider/rules/[]/if_true/predicates/[]/offset");
        add(rules, "minecraft:worldgen/block_state_provider", Kind.FLOAT,
                "high_chance", "scale", "slow_scale", "threshold");
        add(rules, "minecraft:worldgen/block_state_provider", Kind.LONG, "seed");

        add(rules, "minecraft:block_sound_set", Kind.FLOAT, "pitch", "volume");
        add(rules, "minecraft:dispense_behavior", Kind.FLOAT,
                "[]/power",
                "[]/sound/pitch",
                "[]/sound/pitch/max",
                "[]/sound/pitch/max_exclusive",
                "[]/sound/pitch/min",
                "[]/sound/pitch/min_inclusive",
                "[]/sound/pitch/plateau",
                "[]/sound/volume",
                "[]/uncertainty");
        return rules;
    }

    private static void add(Map<String, Map<String, Kind>> rules, String registry, Kind kind,
                            String... paths) {
        Map<String, Kind> registryRules = rules.computeIfAbsent(registry, ignored -> new HashMap<>());
        for (String path : paths) {
            if (registryRules.put(path, kind) != null) {
                throw new IllegalStateException("Duplicate registry sync rule: " + registry + " " + path);
            }
        }
    }

    private enum Kind {
        FLOAT,
        LONG,
        INT_ARRAY
    }
}
