/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.hitl.tools.ToolApprovalPatterns;
import ai.labs.eddi.modules.llm.model.ToolContextConfig.ResultDigest;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Reduces one stored tool result (or its call's arguments) to a short,
 * single-line, deterministic digest for the cross-turn tool context
 * ({@link ToolContextBuilder}).
 * <p>
 * A JSON result keeps its scalar fields; an array keeps its first
 * {@code maxArrayItems} items, each projected to the {@code itemFields} globs
 * (ids, names, titles, counts — what a later turn needs to refer back), and
 * says how many it dropped ({@code "+N more"}); strings, nesting and the whole
 * digest are capped, each cut marked. An http tool's envelope
 * ({@code {"httpCode":…,"body":"<json text>"}}) is unwrapped, so the body is
 * reduced as JSON rather than cut as one long string. Anything that is not JSON
 * — and a result the stored trace already truncated in the middle is not — is
 * cut at its head with its whitespace collapsed.
 * <p>
 * The output is always one line: JSON serialization escapes line breaks, and a
 * non-JSON head has them collapsed, so a result can never start a line of its
 * own in the block (and forge an entry). Redaction markers the trace carries
 * ({@code <REDACTED>}, {@code ${vault:REDACTED}}) are never cut in half.
 * <p>
 * Pure and stateless: the same input gives the same bytes.
 */
final class ToolResultDigester {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** Larger results are not parsed; they are cut at their head. */
    static final int MAX_PARSED_CHARS = 1_000_000;

    /** Marker of a cut string value. */
    static final String ELLIPSIS = "…";

    private static final List<String> REDACTION_MARKERS = List.of(SecretScrubber.REDACTED, SecretRedactionFilter.REDACTED);

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    /**
     * Line terminators {@code \s} does not match and JSON does not escape: LINE
     * SEPARATOR, PARAGRAPH SEPARATOR and NEXT LINE. A model may treat them as line
     * breaks, so they could start a forged entry. Numeric constants, not literals
     * (the formatter decodes unicode escapes in source).
     */
    private static final char LINE_SEPARATOR = (char) 0x2028;
    private static final char PARAGRAPH_SEPARATOR = (char) 0x2029;
    private static final char NEXT_LINE = (char) 0x85;

    private ToolResultDigester() {
    }

    /** The digest of one result. Null or blank input gives an empty string. */
    static String digestResult(String raw, ResultDigest cfg) {
        JsonNode parsed = parse(raw);
        if (parsed == null) {
            return headOf(raw, cfg.resolvedMaxChars());
        }
        JsonNode reduced = reduce(unwrapBody(parsed), 0, false, cfg, true);
        return cap(write(reduced), cfg.resolvedMaxChars());
    }

    /**
     * The digest of a call's arguments: every field kept (ids are what a later turn
     * reuses), with strings, arrays, nesting and the length capped as for a result.
     */
    static String digestArguments(String raw, ResultDigest cfg) {
        JsonNode parsed = parse(raw);
        if (parsed == null) {
            return headOf(raw, cfg.resolvedMaxChars());
        }
        return cap(write(reduce(parsed, 0, false, cfg, false)), cfg.resolvedMaxChars());
    }

    /**
     * A failed call's HTTP status alone, e.g. {@code 403}, or null — for a call
     * whose result must not be shown ({@code argumentsOnly}, or flagged by a
     * guardrail): an error body can carry the same data as a success body.
     */
    static String failureStatus(String raw) {
        JsonNode parsed = parse(raw);
        if (parsed != null && parsed.get("httpCode") instanceof JsonNode httpCode && httpCode.isIntegralNumber()) {
            return Integer.toString(httpCode.asInt());
        }
        return null;
    }

    /**
     * A failed call's short reason, e.g. {@code 400 "Invalid request"}: the HTTP
     * status when the result carries one, and the first {@code message} (else
     * {@code error}) text found in it. Null when neither is there.
     */
    static String failureReason(String raw, ResultDigest cfg) {
        JsonNode parsed = parse(raw);
        if (parsed == null) {
            return null;
        }
        String code = null;
        JsonNode httpCode = parsed.get("httpCode");
        if (httpCode != null && httpCode.isIntegralNumber()) {
            code = Integer.toString(httpCode.asInt());
        }
        JsonNode root = unwrapBody(parsed);
        String message = firstText(root, "message", 0, cfg);
        if (message == null) {
            message = firstText(root, "error", 0, cfg);
        }
        if (code == null && message == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (code != null) {
            sb.append(code);
        }
        if (message != null) {
            String quoted = write(TextNode.valueOf(capString(collapse(message), cfg.resolvedMaxStringChars())));
            sb.append(sb.isEmpty() ? "" : " ").append(quoted);
        }
        return sb.toString();
    }

    private static String firstText(JsonNode node, String field, int depth, ResultDigest cfg) {
        if (node == null || depth > 6) {
            return null;
        }
        if (node.isObject()) {
            // A field the designer dropped is neither read nor searched below, so the
            // reason cannot carry what dropFields keeps out of the digest.
            if (!matchesAny(field, cfg.resolvedDropFields())) {
                JsonNode value = node.get(field);
                if (value != null && value.isTextual() && !value.asText().isBlank()) {
                    return value.asText();
                }
            }
            for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext();) {
                Map.Entry<String, JsonNode> child = it.next();
                if (matchesAny(child.getKey(), cfg.resolvedDropFields())) {
                    continue;
                }
                String found = firstText(child.getValue(), field, depth + 1, cfg);
                if (found != null) {
                    return found;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                String found = firstText(element, field, depth + 1, cfg);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static JsonNode parse(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.strip();
        if (text.isEmpty() || text.length() > MAX_PARSED_CHARS || (text.charAt(0) != '{' && text.charAt(0) != '[')) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(text);
            return node != null && node.isContainerNode() ? node : null;
        } catch (Exception notJson) {
            return null;
        }
    }

    /**
     * An http tool result keeps the response body as text when it was not parsed
     * (an error body, typically); a body that is itself JSON is reduced as JSON.
     */
    private static JsonNode unwrapBody(JsonNode node) {
        if (node.isObject() && node.get("body") instanceof TextNode body) {
            JsonNode inner = parse(body.asText());
            if (inner != null) {
                ObjectNode copy = ((ObjectNode) node).deepCopy();
                copy.set("body", inner);
                return copy;
            }
        }
        return node;
    }

    private static JsonNode reduce(JsonNode node, int depth, boolean inItem, ResultDigest cfg, boolean project) {
        if (node.isObject()) {
            ObjectNode out = NODES.objectNode();
            for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext();) {
                Map.Entry<String, JsonNode> field = it.next();
                String name = field.getKey();
                JsonNode value = field.getValue();
                if (project && matchesAny(name, cfg.resolvedDropFields())) {
                    continue;
                }
                if (value.isContainerNode()) {
                    if (depth + 1 > cfg.resolvedMaxDepth()) {
                        out.put(name, ELLIPSIS);
                    } else {
                        out.set(name, reduce(value, depth + 1, inItem, cfg, project));
                    }
                } else if (!project || !inItem || matchesAny(name, cfg.resolvedItemFields())) {
                    out.set(name, scalar(value, cfg));
                }
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = NODES.arrayNode();
            int limit = cfg.resolvedMaxArrayItems();
            int kept = 0;
            for (JsonNode element : node) {
                if (kept == limit) {
                    break;
                }
                kept++;
                if (element.isContainerNode()) {
                    out.add(depth + 1 > cfg.resolvedMaxDepth() ? TextNode.valueOf(ELLIPSIS) : reduce(element, depth + 1, true, cfg, project));
                } else {
                    out.add(scalar(element, cfg));
                }
            }
            if (node.size() > kept) {
                out.add("+" + (node.size() - kept) + " more");
            }
            return out;
        }
        return scalar(node, cfg);
    }

    private static JsonNode scalar(JsonNode value, ResultDigest cfg) {
        if (value.isTextual()) {
            String text = value.asText();
            String capped = capString(text, cfg.resolvedMaxStringChars());
            return capped.equals(text) ? value : TextNode.valueOf(capped);
        }
        return value;
    }

    private static boolean matchesAny(String name, List<String> globs) {
        for (String glob : globs) {
            if (ToolApprovalPatterns.matches(glob, name)) {
                return true;
            }
        }
        return false;
    }

    private static String write(JsonNode node) {
        try {
            return oneLine(MAPPER.writeValueAsString(node));
        } catch (Exception e) {
            return String.valueOf(node);
        }
    }

    /** Non-JSON text: whitespace collapsed to single spaces, cut at its head. */
    static String headOf(String raw, int maxChars) {
        if (raw == null) {
            return "";
        }
        return cap(collapse(raw), maxChars);
    }

    static String collapse(String text) {
        return WHITESPACE.matcher(oneLine(text)).replaceAll(" ").strip();
    }

    /** The text with the line terminators {@code \s} misses replaced by a space. */
    static String oneLine(String text) {
        if (text == null || (text.indexOf(LINE_SEPARATOR) < 0 && text.indexOf(PARAGRAPH_SEPARATOR) < 0 && text.indexOf(NEXT_LINE) < 0)) {
            return text;
        }
        return text.replace(LINE_SEPARATOR, ' ').replace(PARAGRAPH_SEPARATOR, ' ').replace(NEXT_LINE, ' ');
    }

    /** A string value cut to {@code max} characters, marked with an ellipsis. */
    static String capString(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int cut = safeCut(text, Math.max(0, max - ELLIPSIS.length()));
        return text.substring(0, cut) + ELLIPSIS;
    }

    /** The whole digest cut to {@code max} characters, saying how much was cut. */
    static String cap(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int cut = safeCut(text, max);
        return text.substring(0, cut) + "…(+" + (text.length() - cut) + " chars)";
    }

    /**
     * A cut position at or before {@code max} that splits neither a surrogate pair
     * nor a redaction marker (a half marker would read as a value).
     */
    static int safeCut(String text, int max) {
        int cut = Math.min(max, text.length());
        for (String marker : REDACTION_MARKERS) {
            int from = text.lastIndexOf(marker, cut - 1);
            if (from >= 0 && from + marker.length() > cut) {
                cut = from;
            }
        }
        if (cut > 0 && cut < text.length() && Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return cut;
    }
}
