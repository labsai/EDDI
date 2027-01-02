/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The TDM Reservation Protocol's two forms that apply to a feed: the response
 * header and {@code /.well-known/tdmrep.json}. (The third, an HTML meta tag,
 * only exists in pages.)
 *
 * <p>
 * Per the W3C Community Group report: the first rule in file order whose
 * {@code location} matches the path is the one used; matching is a
 * case-sensitive prefix match with {@code *} and a trailing {@code $}, after
 * percent-encoded unreserved characters are decoded.
 */
final class TdmRep {

    private static final int MAX_RULES = 1000;
    private static final int MAX_PATTERN_CHARS = 2048;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private TdmRep() {
    }

    /** One entry of the file, its pattern already normalised. */
    record Rule(String location, TdmReservation reservation) {
    }

    /** The value of a header or property; anything but 0 and 1 is unset. */
    static TdmReservation value(String raw) {
        String text = raw == null ? "" : raw.strip();
        return switch (text) {
            case "1" -> TdmReservation.RESERVED;
            case "0" -> TdmReservation.NOT_RESERVED;
            default -> TdmReservation.UNKNOWN;
        };
    }

    /** The rules of a tdmrep.json; empty when it is not one. */
    static List<Rule> parse(byte[] json) {
        if (json == null || json.length == 0) {
            return List.of();
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !root.isArray()) {
                return List.of();
            }
            List<Rule> rules = new ArrayList<>();
            for (JsonNode node : root) {
                JsonNode location = node.get("location");
                if (location == null || !location.isTextual() || location.textValue().isEmpty()
                        || location.textValue().length() > MAX_PATTERN_CHARS) {
                    continue;
                }
                JsonNode reservation = node.get("tdm-reservation");
                rules.add(new Rule(normalise(location.textValue(), true),
                        reservation == null || !reservation.isValueNode() ? TdmReservation.UNKNOWN : value(reservation.asText())));
                if (rules.size() >= MAX_RULES) {
                    break;
                }
            }
            return List.copyOf(rules);
        } catch (IOException e) {
            return List.of();
        }
    }

    /** What the rules say about a URL path. */
    static TdmReservation lookup(List<Rule> rules, String rawPath) {
        String path = normalise(rawPath == null || rawPath.isEmpty() ? "/" : rawPath, false);
        for (Rule rule : rules) {
            if (matches(rule.location(), path)) {
                return rule.reservation();
            }
        }
        return TdmReservation.UNKNOWN;
    }

    /**
     * Brings a path and a pattern to one spelling: unreserved characters decoded,
     * other escapes in upper case, non-ASCII encoded. In a path a literal {@code *}
     * or {@code $} is encoded, since a pattern can only name it so.
     */
    private static String normalise(String value, boolean pattern) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xff;
            if (b == '%' && i + 2 < bytes.length && Character.digit(bytes[i + 1], 16) >= 0 && Character.digit(bytes[i + 2], 16) >= 0) {
                int decoded = Character.digit(bytes[i + 1], 16) * 16 + Character.digit(bytes[i + 2], 16);
                if (isUnreserved(decoded)) {
                    out.append((char) decoded);
                } else {
                    encode(out, decoded);
                }
                i += 2;
            } else if (b <= 0x20 || b >= 0x7f
                    || (b == '*' && !pattern)
                    || (b == '$' && !(pattern && i == bytes.length - 1))) {
                encode(out, b);
            } else {
                out.append((char) b);
            }
        }
        return out.toString();
    }

    private static boolean isUnreserved(int b) {
        return (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') || b == '-' || b == '.' || b == '_'
                || b == '~';
    }

    private static void encode(StringBuilder out, int b) {
        out.append('%').append(HEX[b >> 4]).append(HEX[b & 0xf]);
    }

    /** A greedy segment walk: the patterns are a third party's, so no regex. */
    private static boolean matches(String pattern, String path) {
        boolean anchored = pattern.endsWith("$");
        String[] parts = (anchored ? pattern.substring(0, pattern.length() - 1) : pattern).split("\\*", -1);
        if (!path.startsWith(parts[0])) {
            return false;
        }
        int cursor = parts[0].length();
        if (parts.length == 1) {
            return !anchored || cursor == path.length();
        }
        for (int i = 1; i < parts.length - 1; i++) {
            int found = path.indexOf(parts[i], cursor);
            if (found < 0) {
                return false;
            }
            cursor = found + parts[i].length();
        }
        String last = parts[parts.length - 1];
        if (anchored) {
            return path.length() - last.length() >= cursor && path.endsWith(last);
        }
        return path.indexOf(last, cursor) >= 0;
    }
}
