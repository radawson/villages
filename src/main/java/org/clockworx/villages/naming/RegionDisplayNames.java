package org.clockworx.villages.naming;

import java.util.Locale;
import java.util.Map;

/**
 * Turns a WorldGuard region id into a player-facing village name.
 *
 * <p>Servers usually store region ids as {@code westeros_docks}. The default
 * style splits on underscores and hyphens and title-cases each word, producing
 * {@code Westeros Docks}. An optional override map keyed by region id wins over
 * the automatic rendering so a server can keep {@code kings_landing} as
 * {@code King's Landing}.
 */
public final class RegionDisplayNames {

    /**
     * How to render a region id when no override is configured.
     */
    public enum Style {
        /** {@code westeros_docks} becomes {@code Westeros Docks}. */
        TITLE_CASE,
        /** Keep the region id unchanged. */
        RAW,
        /** {@code westeros_docks} becomes {@code westeros docks}. */
        LOWER;

        /**
         * Parses a config value, defaulting to {@link #TITLE_CASE}.
         *
         * @param raw config string
         * @return matching style
         */
        public static Style fromConfig(String raw) {
            if (raw == null || raw.isBlank()) {
                return TITLE_CASE;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT).replace('_', '-')) {
                case "raw", "id" -> RAW;
                case "lower", "lowercase" -> LOWER;
                default -> TITLE_CASE;
            };
        }
    }

    private RegionDisplayNames() {
    }

    /**
     * Formats a region id for display.
     *
     * @param regionId WorldGuard region id
     * @param style automatic rendering style
     * @param overrides optional region-id to display-name map; keys are matched case-insensitively
     * @return display name, or {@code null} when {@code regionId} is blank
     */
    public static String format(String regionId, Style style, Map<String, String> overrides) {
        if (regionId == null || regionId.isBlank()) {
            return null;
        }
        String override = lookupOverride(regionId, overrides);
        if (override != null) {
            return override;
        }
        Style resolvedStyle = style == null ? Style.TITLE_CASE : style;
        return switch (resolvedStyle) {
            case RAW -> regionId;
            case LOWER -> joinWords(regionId, false);
            case TITLE_CASE -> joinWords(regionId, true);
        };
    }

    /**
     * Looks up an explicit display name for a region id.
     *
     * @param regionId WorldGuard region id
     * @param overrides override map from config
     * @return trimmed override, or {@code null} when none is set
     */
    private static String lookupOverride(String regionId, Map<String, String> overrides) {
        if (overrides == null || overrides.isEmpty()) {
            return null;
        }
        String direct = overrides.get(regionId);
        if (direct != null && !direct.isBlank()) {
            return direct.trim();
        }
        for (Map.Entry<String, String> entry : overrides.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(regionId)
                    && entry.getValue() != null && !entry.getValue().isBlank()) {
                return entry.getValue().trim();
            }
        }
        return null;
    }

    /**
     * Splits a region id on underscores and hyphens and joins the words with spaces.
     *
     * @param regionId WorldGuard region id
     * @param titleCase whether each word should start with an uppercase letter
     * @return rendered name
     */
    private static String joinWords(String regionId, boolean titleCase) {
        String[] parts = regionId.split("[_\\-]+");
        StringBuilder rendered = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (rendered.length() > 0) {
                rendered.append(' ');
            }
            if (titleCase) {
                rendered.append(Character.toUpperCase(part.charAt(0)));
                if (part.length() > 1) {
                    rendered.append(part.substring(1).toLowerCase(Locale.ROOT));
                }
            } else {
                rendered.append(part.toLowerCase(Locale.ROOT));
            }
        }
        return rendered.length() == 0 ? regionId : rendered.toString();
    }
}
