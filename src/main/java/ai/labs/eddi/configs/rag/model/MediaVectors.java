/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Which vectors a media segment is stored with — {@code multimodal.vectors}.
 *
 * <p>
 * Either one value for every modality ({@code "BOTH"}) or a map with an
 * optional {@code default} and one entry per modality ({@code {"default":
 * "BOTH", "image": "MEDIA"}}). Absent means {@link Mode#BOTH} for everything:
 * the product decision (plan §0, D1) is two vectors per media segment unless
 * the designer opts out.
 */
public final class MediaVectors {

    /** The vectors of one media segment. */
    public enum Mode {
        /**
         * The native media embedding and the companion text embedded as text: two store
         * entries per segment, one {@code mediaSegmentId}. The default.
         */
        BOTH,
        /** The native media embedding only. */
        MEDIA,
        /** The companion text only — the text path. */
        CAPTION;

        /** Whether this mode stores a native media vector. */
        public boolean nativeVector() {
            return this != CAPTION;
        }

        /** Whether this mode needs the companion text embedded as a vector. */
        public boolean textVector() {
            return this != MEDIA;
        }

        static Mode parse(Object value, String where) {
            if (value == null) {
                return null;
            }
            try {
                return valueOf(value.toString().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "multimodal.vectors" + where + " must be BOTH, MEDIA or CAPTION, was '" + value + "'", e);
            }
        }
    }

    private static final String DEFAULT_KEY = "default";

    private final Mode defaultMode;
    private final Map<MediaModality, Mode> perModality;

    private MediaVectors(Mode defaultMode, Map<MediaModality, Mode> perModality) {
        this.defaultMode = defaultMode;
        this.perModality = perModality;
    }

    /** {@link Mode#BOTH} for every modality. */
    public static MediaVectors defaults() {
        return new MediaVectors(Mode.BOTH, new EnumMap<>(MediaModality.class));
    }

    /** One mode for every modality. */
    public static MediaVectors of(Mode mode) {
        return new MediaVectors(mode, new EnumMap<>(MediaModality.class));
    }

    /**
     * As written in JSON: a string, or a map of modality (or "default") to mode.
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static MediaVectors fromJson(Object value) {
        if (value == null) {
            return defaults();
        }
        if (value instanceof Map<?, ?> map) {
            Mode fallback = Mode.BOTH;
            Map<MediaModality, Mode> modes = new EnumMap<>(MediaModality.class);
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey()).trim();
                if (DEFAULT_KEY.equalsIgnoreCase(key)) {
                    Mode parsed = Mode.parse(entry.getValue(), ".default");
                    fallback = parsed == null ? Mode.BOTH : parsed;
                    continue;
                }
                Mode parsed = Mode.parse(entry.getValue(), "." + key);
                if (parsed != null) {
                    modes.put(MediaModality.fromId(key), parsed);
                }
            }
            return new MediaVectors(fallback, modes);
        }
        Mode parsed = Mode.parse(value, "");
        return of(parsed == null ? Mode.BOTH : parsed);
    }

    /** Written back in the shape it was read in: a string when nothing differs. */
    @JsonValue
    public Object toJson() {
        if (perModality.isEmpty()) {
            return defaultMode.name();
        }
        Map<String, String> json = new LinkedHashMap<>();
        json.put(DEFAULT_KEY, defaultMode.name());
        perModality.forEach((modality, mode) -> json.put(modality.id(), mode.name()));
        return json;
    }

    /** What the designer asked for, before the model's capabilities are applied. */
    public Mode configured(MediaModality modality) {
        return perModality.getOrDefault(modality, defaultMode);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof MediaVectors that && defaultMode == that.defaultMode
                && perModality.equals(that.perModality);
    }

    @Override
    public int hashCode() {
        return defaultMode.hashCode() * 31 + perModality.hashCode();
    }

    @Override
    public String toString() {
        return String.valueOf(toJson());
    }
}
