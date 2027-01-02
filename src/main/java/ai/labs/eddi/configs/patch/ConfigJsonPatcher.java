/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.patch;

import ai.labs.eddi.configs.rest.StrictConfigurationParser;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.secrets.sanitize.CredentialDestinations;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonPatch;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Applies an RFC 6902 JSON Patch to a stored configuration document and hands
 * back the result as the same typed model a {@code PUT} would have produced.
 * <p>
 * <b>Why this exists.</b> A client that edits a configuration with a full
 * {@code PUT} has to send the whole document, and the document it read back
 * carries every credential <em>reference</em> ({@code ${vault:…}}) the
 * configuration holds. Sending those references back is not a no-op: an API
 * call made by an agent resolves references in its rendered request just before
 * it is sent, so an echoed reference would reach the store as the
 * <em>plaintext</em> secret — and {@code ConfigReferenceGuard} refuses the echo
 * in the first place, because a reference in a request body that the
 * configuration did not itself write is indistinguishable from one an attacker
 * smuggled through conversation data. A patch never needs to mention what it
 * does not change, so it never needs to carry a credential, and the guard can
 * stay exactly as strict as it is.
 * <p>
 * <b>Validation is the {@code PUT} validation.</b> The patched tree is
 * re-parsed with {@link StrictConfigurationParser} — the same strict parse the
 * {@code PUT} body interceptor applies — so an unknown field or a value of the
 * wrong shape is a 400 that names it, and nothing a {@code PUT} would refuse is
 * storable through here.
 * <p>
 * <b>Library.</b> {@code jakarta.json} ({@link Json#createPatch}); Parsson is
 * already on the classpath through {@code quarkus-rest}, so no dependency is
 * added. The patch body is parsed and bounded here rather than bound by a
 * JAX-RS reader, so a malformed body is always this class's 400.
 */
@ApplicationScoped
public class ConfigJsonPatcher {

    /** The media type of an RFC 6902 patch document. */
    public static final String JSON_PATCH_MEDIA_TYPE = "application/json-patch+json";

    /**
     * Upper bound on the patch body, in UTF-8 bytes: a patch is a diff, not a
     * document.
     */
    static final int MAX_PATCH_BYTES = 256 * 1024;

    /**
     * Reads a patch body once, only to refuse what two parsers could read
     * differently. The Manager's approval guard reads the same body with
     * {@code JSON.parse}, where the LAST of two equal keys wins; if this side ever
     * resolved a duplicate the other way, the guard would judge one patch and the
     * server would apply another. A body with a duplicate key at any depth, or with
     * anything after its first value, is refused instead of interpreted.
     */
    private static final ObjectMapper UNAMBIGUOUS = new ObjectMapper(new JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION))
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** Upper bound on the number of operations in one patch. */
    static final int MAX_OPERATIONS = 200;

    /**
     * Copies may grow the document to at most this many times its stored
     * {@linkplain #weight size}, plus {@link #MAX_GROWTH_BYTES}.
     */
    static final int MAX_GROWTH_FACTOR = 2;

    /** Head-room on top of {@link #MAX_GROWTH_FACTOR}, for small documents. */
    static final long MAX_GROWTH_BYTES = 4L * MAX_PATCH_BYTES;

    private final ObjectMapper mapper;
    private final StrictConfigurationParser parser;

    @Inject
    public ConfigJsonPatcher(ObjectMapper mapper, StrictConfigurationParser parser) {
        this.mapper = mapper;
        this.parser = parser;
    }

    /**
     * {@link #apply(Object, String, Class, boolean)} for a caller who may read
     * every credential the document holds (an administrator).
     */
    public <T> T apply(T current, String patchBody, Class<T> type) {
        return apply(current, patchBody, type, false);
    }

    /**
     * @param current
     *            the stored document the patch is applied to
     * @param patchBody
     *            the RFC 6902 patch, as JSON text
     * @param type
     *            the configuration model
     * @param protectCredentials
     *            {@code true} for a caller whose reads are redacted (anyone but an
     *            eddi-admin). The patch is then applied to a view in which every
     *            plaintext credential is replaced by an opaque token, and a token
     *            is turned back into its credential only where it still sits at the
     *            path it came from (array indexes aside). A {@code copy} or
     *            {@code move} that would carry a credential to any other field is
     *            refused, and a {@code test} probing one never sees the value.
     * @return the patched document, parsed strictly
     * @throws BadRequestException
     *             when the body is not a patch, an operation is unsupported or
     *             fails (a {@code test} that does not hold, a path that does not
     *             resolve), copies grow the result past {@link #MAX_GROWTH_FACTOR}
     *             times the stored document plus {@link #MAX_GROWTH_BYTES}, a
     *             protected credential would be relocated, or the patched document
     *             is not a valid {@code type}
     */
    public <T> T apply(T current, String patchBody, Class<T> type, boolean protectCredentials) {
        return apply(current, patchBody, type, protectCredentials, Set.of());
    }

    /**
     * {@link #apply(Object, String, Class, boolean)} for a store whose read
     * redaction skips some paths ({@code RestLlmStore.NOT_CONFIGURATION}, say).
     *
     * @param readSkippedPaths
     *            the paths the store's redacted read leaves as they are. Masking
     *            and the relocation check must use the read's own rules: judged by
     *            the generic ones, a credential moved under a skipped path counted
     *            as still hidden, and the store's read then returned it in plain
     *            text
     */
    public <T> T apply(T current, String patchBody, Class<T> type, boolean protectCredentials, Set<String> readSkippedPaths) {
        Set<String> skipped = readSkippedPaths == null ? Set.of() : readSkippedPaths;
        JsonArray operations = parseOperations(patchBody);
        CredentialMask mask = protectCredentials ? CredentialMask.of(mapper, current, type, skipped) : null;
        JsonStructure document = mask != null ? toJson(mask.masked()) : toJson(current);

        long budget = MAX_GROWTH_FACTOR * weight(document, Long.MAX_VALUE) + MAX_GROWTH_BYTES;
        JsonStructure patched = document;
        try {
            // One operation at a time so the size budget is checked after every copy:
            // JSON-P results share structure, so a handful of copies of a growing
            // container builds a document whose serialised size is exponential in the
            // operation count. A patch is atomic either way: any failure discards the
            // partially patched tree.
            for (JsonValue operation : operations) {
                JsonPatch single = Json.createPatch(Json.createArrayBuilder().add(operation).build());
                patched = single.apply(patched);
                if ("copy".equals(operation.asJsonObject().getString("op", null)) && weight(patched, budget) > budget) {
                    throw badRequest("The patch grows the document past what a diff can: copy operations may at most double it.");
                }
            }
        } catch (JsonException | IllegalArgumentException | ClassCastException | UnsupportedOperationException e) {
            throw badRequest("The patch could not be applied: " + e.getMessage());
        }
        if (!(patched instanceof JsonObject)) {
            throw badRequest("The patch must leave a JSON object, as the document is one.");
        }

        String json = patched.toString();
        List<String> shifted = new ArrayList<>();
        List<CredentialMask.Restored> restored = new ArrayList<>();
        if (mask != null) {
            json = mask.restore(json, shifted, restored);
        }
        T result;
        try {
            result = parser.parse(json, type);
        } catch (IOException e) {
            throw badRequest("The patched document is not a valid " + type.getSimpleName() + ": " + e.getMessage());
        }
        if (!shifted.isEmpty()) {
            requireNotRelocated(current, result, mask, restored);
            requireStillRedacted(result, type, shifted, skipped);
        }
        if (!restored.isEmpty()) {
            requireDestinationsUnchanged(current, result, type, skipped, mask, restored);
        }
        return result;
    }

    /**
     * A hidden credential the patch keeps must keep the destination it was stored
     * next to.
     * <p>
     * Masking stops a caller from reading or relocating a credential, but nothing
     * else stopped them changing the fields <em>around</em> it: an {@code add} of
     * {@code /tasks/0/parameters/baseUrl} beside a literal {@code apiKey}, or a new
     * {@code targetServerUrl} on an httpcalls config whose {@code Authorization}
     * header is a literal, kept the administrator's key and paired it with the
     * editor's endpoint — the next turn sent it there. So for every place a hidden
     * literal was put back, each enclosing object is compared with the object that
     * enclosed it in the stored document, by
     * {@link CredentialDestinations#changedDestinationField}, the rule agent
     * upgrade applies to the same situation. A vault reference is not hidden and so
     * is not checked: where its secret may go is decided by the vault entry's
     * {@code allowedHosts}.
     * <p>
     * The two documents are paired through the credential's token, not by index: an
     * {@code add} earlier in an array moves the credential to another index, and
     * comparing raw positions would compare it with a neighbour. A credential found
     * at a different depth, or under an ancestor of a different kind, cannot be
     * paired and is refused (fail closed).
     */
    private <T> void requireDestinationsUnchanged(T current, T result, Class<T> type, Set<String> readSkippedPaths, CredentialMask mask,
                                                  List<CredentialMask.Restored> restored) {
        JsonNode before = mapper.valueToTree(current);
        JsonNode after = withoutCredentialsOfThePatch(result, type, readSkippedPaths, restored);
        List<String> changed = new ArrayList<>();
        for (CredentialMask.Restored occurrence : restored) {
            CredentialMask.Hidden hidden = mask.hidden().get(occurrence.token());
            String field = changedDestinationAround(before, hidden.pointer(), after, occurrence.pointer());
            if (field == null) {
                field = changedCascadeDestination(before, hidden.pointer(), after, occurrence.pointer());
            }
            if (field != null) {
                changed.add(field + " (beside the credential at " + occurrence.pointer() + ")");
            }
        }
        if (!changed.isEmpty()) {
            throw badRequest("The patch changes where a stored credential is sent: " + String.join(", ", changed)
                    + ". Credentials are redacted for you, so you cannot point one at another endpoint, provider or host. "
                    + "Replace or remove the credential in the same patch, or ask an eddi-admin to make this change.");
        }
    }

    /**
     * The patched document as its destinations are compared: a text the patch wrote
     * with a plaintext credential in it is taken as
     * {@link CredentialDestinations#comparedWithoutCredential} gives it, so the
     * answer does not depend on the credential. The ones put back from the stored
     * document stay.
     */
    private <T> JsonNode withoutCredentialsOfThePatch(T result, Class<T> type, Set<String> readSkippedPaths,
                                                      List<CredentialMask.Restored> restored) {
        JsonNode plain = mapper.valueToTree(result);
        JsonNode redacted = mapper.valueToTree(ConfigSecretRedactor.redact(result, type, readSkippedPaths));
        Set<String> kept = restored.stream().map(CredentialMask.Restored::pointer).collect(Collectors.toSet());
        replaceCredentials(plain, redacted, "", kept);
        return plain;
    }

    private static void replaceCredentials(JsonNode plain, JsonNode redacted, String pointer, Set<String> kept) {
        if (plain instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                String childPointer = pointer + "/" + CredentialMask.escape(field.getKey());
                JsonNode shown = redacted.path(field.getKey());
                if (!field.getValue().isTextual()) {
                    replaceCredentials(field.getValue(), shown, childPointer, kept);
                } else if (!field.getValue().equals(shown) && !kept.contains(childPointer)) {
                    field.setValue(TextNode.valueOf(CredentialDestinations.comparedWithoutCredential(field.getValue().asText())));
                }
            }
        } else if (plain instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                String childPointer = pointer + "/" + i;
                JsonNode shown = redacted.path(i);
                if (!array.get(i).isTextual()) {
                    replaceCredentials(array.get(i), shown, childPointer, kept);
                } else if (!array.get(i).equals(shown) && !kept.contains(childPointer)) {
                    array.set(i, TextNode.valueOf(CredentialDestinations.comparedWithoutCredential(array.get(i).asText())));
                }
            }
        }
    }

    /**
     * The pointer of the destination field that differs between an enclosing object
     * of {@code fromPointer} in {@code before} and the matching enclosing object of
     * {@code toPointer} in {@code after}, or {@code null} when every one sends to
     * the same place. When the two cannot be paired, the credential's own pointer.
     */
    private static String changedDestinationAround(JsonNode before, String fromPointer, JsonNode after, String toPointer) {
        List<String> from = segments(fromPointer);
        List<String> to = segments(toPointer);
        if (from.size() != to.size()) {
            return toPointer;
        }
        // Nearest enclosing object first, up to the document root (depth 0).
        for (int depth = from.size() - 1; depth >= 0; depth--) {
            String beforePointer = join(from, depth);
            String afterPointer = join(to, depth);
            JsonNode beforeNode = before.at(beforePointer);
            JsonNode afterNode = after.at(afterPointer);
            if (beforeNode.isArray() && afterNode.isArray()) {
                continue;
            }
            if (!beforeNode.isObject() || !afterNode.isObject()) {
                return toPointer;
            }
            String key = CredentialDestinations.changedDestinationField(fieldsOf(afterNode), fieldsOf(beforeNode), (source, target) -> false);
            if (key != null) {
                return afterPointer + "/" + CredentialMask.escape(key);
            }
        }
        return null;
    }

    /** A credential in an LLM task's own parameters. */
    private static final Pattern TASK_PARAMETER = Pattern.compile("^/tasks/(\\d+)/parameters/([^/]+)$");

    /** A credential in the parameters of one of an LLM task's cascade steps. */
    private static final Pattern STEP_PARAMETER = Pattern.compile("^/tasks/(\\d+)/modelCascade/steps/(\\d+)/parameters/([^/]+)$");

    /**
     * The destination a hidden credential reaches through a sibling subtree that
     * {@link #changedDestinationAround} does not see: an LLM task's
     * {@code modelCascade} steps are built from the task's parameters with the
     * step's merged over them, and the task's type when a step names none. So a
     * credential in the task's parameters goes wherever any step points — a patch
     * adding a step with its own {@code baseUrl} or {@code type} re-pointed the
     * hidden key without touching one field around it — and a credential in a
     * step's parameters goes wherever the task's parameters point. Judged by
     * {@link CredentialDestinations}, on the merged model each step really builds.
     */
    private String changedCascadeDestination(JsonNode before, String fromPointer, JsonNode after, String toPointer) {
        Matcher fromTask = TASK_PARAMETER.matcher(fromPointer);
        Matcher toTask = TASK_PARAMETER.matcher(toPointer);
        if (fromTask.matches() && toTask.matches()) {
            Map<?, ?> beforeTask = asMap(before.at("/tasks/" + fromTask.group(1)));
            Map<?, ?> afterTask = asMap(after.at("/tasks/" + toTask.group(1)));
            String key = unescape(toTask.group(2));
            String step = CredentialDestinations.changedCascadeDestination(afterTask, beforeTask, Set.of(key), (source, target) -> false);
            return step == null ? null : "/tasks/" + toTask.group(1) + "/" + step;
        }
        Matcher fromStep = STEP_PARAMETER.matcher(fromPointer);
        Matcher toStep = STEP_PARAMETER.matcher(toPointer);
        if (fromStep.matches() && toStep.matches()) {
            Map<?, ?> beforeTask = asMap(before.at("/tasks/" + fromStep.group(1)));
            Map<?, ?> afterTask = asMap(after.at("/tasks/" + toStep.group(1)));
            Map<?, ?> beforeStep = asMap(before.at("/tasks/" + fromStep.group(1) + "/modelCascade/steps/" + fromStep.group(2)));
            Map<?, ?> afterStep = asMap(after.at("/tasks/" + toStep.group(1) + "/modelCascade/steps/" + toStep.group(2)));
            String field = CredentialDestinations.changedDestinationField(CredentialDestinations.cascadeStepModel(afterTask, afterStep),
                    CredentialDestinations.cascadeStepModel(beforeTask, beforeStep), (source, target) -> false);
            if (field == null) {
                return null;
            }
            // The step's own fields were compared by changedDestinationAround, so the
            // change is one the step inherits from its task.
            return "/tasks/" + toStep.group(1) + ("type".equals(field) ? "/type" : "/parameters/" + CredentialMask.escape(field));
        }
        return null;
    }

    private Map<?, ?> asMap(JsonNode node) {
        return node.isObject() ? mapper.convertValue(node, Map.class) : Map.of();
    }

    private static String unescape(String segment) {
        return segment.replace("~1", "/").replace("~0", "~");
    }

    /**
     * The direct fields of one object, without converting what lies below them: a
     * scalar as its Java value, a nested object or array as the node itself (only
     * compared, by structural equality, if it sits under a destination-named key).
     * Converting each ancestor whole repeated a walk of the entire document for
     * every restored credential.
     */
    private static Map<String, Object> fieldsOf(JsonNode object) {
        Map<String, Object> fields = new HashMap<>();
        for (Map.Entry<String, JsonNode> field : object.properties()) {
            JsonNode value = field.getValue();
            Object plain;
            if (value.isTextual()) {
                plain = value.asText();
            } else if (value.isNumber()) {
                plain = value.numberValue();
            } else if (value.isBoolean()) {
                plain = value.booleanValue();
            } else if (value.isNull() || value.isMissingNode()) {
                plain = null;
            } else {
                plain = value;
            }
            fields.put(field.getKey(), plain);
        }
        return fields;
    }

    /** The reference tokens of a JSON pointer, still escaped. */
    private static List<String> segments(String pointer) {
        List<String> segments = new ArrayList<>();
        if (pointer == null || pointer.isEmpty()) {
            return segments;
        }
        for (String segment : pointer.substring(1).split("/", -1)) {
            segments.add(segment);
        }
        return segments;
    }

    /** The pointer made of the first {@code count} segments. */
    private static String join(List<String> segments, int count) {
        StringBuilder pointer = new StringBuilder();
        for (int i = 0; i < count; i++) {
            pointer.append('/').append(segments.get(i));
        }
        return pointer.toString();
    }

    /**
     * A hidden credential may leave its path only because an array around it
     * shifted: every segment is the one it came from, except an index of an array.
     * <p>
     * That the redacted read hides the new place too is not enough. Other views
     * judge a name by other rules — a header copied to {@code queryParams/key} was
     * shown by the request record of the next turn — and a value the read redacts
     * only in part (a {@code Cookie} of several pairs copied to {@code X-Debug})
     * counted as hidden while the rest of it was readable.
     */
    private <T> void requireNotRelocated(T current, T result, CredentialMask mask, List<CredentialMask.Restored> restored) {
        JsonNode before = mapper.valueToTree(current);
        JsonNode after = mapper.valueToTree(result);
        List<String> relocated = new ArrayList<>();
        for (CredentialMask.Restored occurrence : restored) {
            if (!isSamePlace(before, mask.hidden().get(occurrence.token()).pointer(), after, occurrence.pointer())) {
                relocated.add(occurrence.pointer());
            }
        }
        if (!relocated.isEmpty()) {
            throw badRequest(relocationMessage(relocated));
        }
    }

    private static boolean isSamePlace(JsonNode before, String fromPointer, JsonNode after, String toPointer) {
        List<String> from = segments(fromPointer);
        List<String> to = segments(toPointer);
        if (from.size() != to.size()) {
            return false;
        }
        for (int i = 0; i < from.size(); i++) {
            // An index only where both sides hold an array: a map key may be a number.
            if (!from.get(i).equals(to.get(i)) && !(before.at(join(from, i)).isArray() && after.at(join(to, i)).isArray())) {
                return false;
            }
        }
        return true;
    }

    /**
     * A credential whose token ended up at another path — because an {@code add} or
     * {@code remove} earlier in an array shifted every index after it — is also
     * kept only where the redacted read still hides it. Anywhere else it would be
     * readable by the very caller it was hidden from, so the patch is refused.
     * Fails closed when the path no longer resolves after parsing.
     */
    private <T> void requireStillRedacted(T result, Class<T> type, List<String> pointers, Set<String> readSkippedPaths) {
        JsonNode plain = mapper.valueToTree(result);
        JsonNode redacted = mapper.valueToTree(ConfigSecretRedactor.redact(result, type, readSkippedPaths));
        List<String> exposed = new ArrayList<>();
        for (String pointer : pointers) {
            JsonNode value = plain.at(pointer);
            if (value.isMissingNode() || value.equals(redacted.at(pointer))) {
                exposed.add(pointer);
            }
        }
        if (!exposed.isEmpty()) {
            throw badRequest(relocationMessage(exposed));
        }
    }

    private static String relocationMessage(List<String> pointers) {
        return "The patch copies or moves a stored credential (to " + String.join(", ", pointers)
                + "). Credentials are redacted for you, so a patch may leave them in place, replace or remove them, "
                + "but not relocate them to another field.";
    }

    /**
     * The size of {@code value}: one per node plus the length of every string and
     * key, counted only until it passes {@code limit}, so a document whose shared
     * structure would be exponential to walk is rejected after linear work.
     */
    static long weight(JsonValue value, long limit) {
        long[] total = {0};
        accumulate(value, limit, total);
        return total[0];
    }

    private static void accumulate(JsonValue value, long limit, long[] total) {
        if (total[0] > limit) {
            return;
        }
        total[0]++;
        switch (value.getValueType()) {
            case OBJECT -> {
                for (Map.Entry<String, JsonValue> entry : value.asJsonObject().entrySet()) {
                    total[0] += entry.getKey().length();
                    accumulate(entry.getValue(), limit, total);
                    if (total[0] > limit) {
                        return;
                    }
                }
            }
            case ARRAY -> {
                for (JsonValue element : value.asJsonArray()) {
                    accumulate(element, limit, total);
                    if (total[0] > limit) {
                        return;
                    }
                }
            }
            case STRING -> total[0] += ((JsonString) value).getString().length();
            default -> {
                // numbers, booleans and null count as one node
            }
        }
    }

    private JsonArray parseOperations(String patchBody) {
        if (patchBody == null || patchBody.isBlank()) {
            throw badRequest("A JSON Patch body (an array of operations) is required.");
        }
        if (patchBody.getBytes(StandardCharsets.UTF_8).length > MAX_PATCH_BYTES) {
            throw badRequest("The patch is larger than " + MAX_PATCH_BYTES + " bytes. A patch is a diff: send only what changes.");
        }
        try {
            UNAMBIGUOUS.readTree(patchBody);
        } catch (JsonProcessingException e) {
            throw badRequest("The patch body is not unambiguous JSON (a duplicate key, text after the patch, or invalid syntax): "
                    + e.getOriginalMessage());
        }
        try (JsonReader reader = Json.createReader(new StringReader(patchBody))) {
            JsonStructure body = reader.read();
            if (!(body instanceof JsonArray operations)) {
                throw badRequest("A JSON Patch is an array of operations, e.g. [{\"op\":\"add\",\"path\":\"/a\",\"value\":1}].");
            }
            if (operations.size() > MAX_OPERATIONS) {
                throw badRequest("The patch has " + operations.size() + " operations; the limit is " + MAX_OPERATIONS + ".");
            }
            for (JsonValue operation : operations) {
                if (!(operation instanceof JsonObject object) || !object.containsKey("op") || !object.containsKey("path")) {
                    throw badRequest("Every patch operation must be an object with an 'op' and a 'path'.");
                }
            }
            return operations;
        } catch (JsonException e) {
            throw badRequest("The patch body is not valid JSON: " + e.getMessage());
        }
    }

    private JsonStructure toJson(Object document) {
        try (JsonReader reader = Json.createReader(new StringReader(mapper.writeValueAsString(document)))) {
            return reader.read();
        } catch (IOException e) {
            throw new IllegalStateException("The stored document could not be serialised for patching", e);
        }
    }

    /**
     * The stored document with every plaintext credential the caller cannot read
     * swapped for a random token, and what is needed to swap it back.
     * <p>
     * Which leaves are credentials is decided by {@link ConfigSecretRedactor}, the
     * same rules the redacted read applies, by comparing the document with its
     * redacted copy. Tokens carry {@link ConfigSecretRedactor#MARKER_PREFIX}, so
     * one left behind would also be refused by {@code RedactionMarkerGuard}; they
     * are random per request so a patch cannot forge one.
     */
    private record CredentialMask(JsonNode masked, Map<String, Hidden> hidden) {

        private record Hidden(String pointer, JsonNode value) {
        }

        /** One place a token was put back as its credential. */
        private record Restored(String token, String pointer) {
        }

        static <T> CredentialMask of(ObjectMapper mapper, T current, Class<T> type, Set<String> readSkippedPaths) {
            JsonNode original = mapper.valueToTree(current);
            JsonNode redacted = mapper.valueToTree(ConfigSecretRedactor.redact(current, type, readSkippedPaths));
            JsonNode working = original.deepCopy();
            Map<String, Hidden> hidden = new HashMap<>();
            String nonce = UUID.randomUUID().toString();
            mark(original, redacted, working, "", nonce, hidden);
            return new CredentialMask(working, hidden);
        }

        private static void mark(JsonNode original, JsonNode redacted, JsonNode working, String pointer, String nonce,
                                 Map<String, Hidden> hidden) {
            if (original instanceof ObjectNode object && redacted instanceof ObjectNode redactedObject
                    && working instanceof ObjectNode workingObject) {
                for (Map.Entry<String, JsonNode> field : object.properties()) {
                    String name = field.getKey();
                    String childPointer = pointer + "/" + escape(name);
                    JsonNode value = field.getValue();
                    if (value.isTextual() && !value.equals(redactedObject.get(name))) {
                        workingObject.put(name, token(nonce, hidden, childPointer, value));
                    } else {
                        mark(value, redactedObject.get(name), workingObject.get(name), childPointer, nonce, hidden);
                    }
                }
            } else if (original instanceof ArrayNode array && redacted instanceof ArrayNode redactedArray
                    && working instanceof ArrayNode workingArray) {
                for (int i = 0; i < array.size(); i++) {
                    String childPointer = pointer + "/" + i;
                    JsonNode value = array.get(i);
                    if (value.isTextual() && !value.equals(redactedArray.get(i))) {
                        workingArray.set(i, TextNode.valueOf(token(nonce, hidden, childPointer, value)));
                    } else {
                        mark(value, redactedArray.get(i), workingArray.get(i), childPointer, nonce, hidden);
                    }
                }
            }
        }

        private static String token(String nonce, Map<String, Hidden> hidden, String pointer, JsonNode value) {
            String token = ConfigSecretRedactor.MARKER_PREFIX + "credential " + nonce + "#" + hidden.size() + ">";
            hidden.put(token, new Hidden(pointer, value));
            return token;
        }

        private static String escape(String name) {
            return name.replace("~", "~0").replace("/", "~1");
        }

        /**
         * Puts each credential back wherever its token is a whole value. A token found
         * at a path other than the one it came from is reported in {@code shifted}, for
         * the caller to admit only where the result still redacts it; a token embedded
         * in a larger string is refused outright, as no redaction rule matches it
         * there.
         */
        String restore(String patchedJson, List<String> shifted, List<Restored> restored) {
            JsonNode tree;
            try {
                tree = PLAIN.readTree(patchedJson);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("The patched document could not be re-read", e);
            }
            List<String> relocated = new ArrayList<>();
            restore(tree, "", relocated, shifted, restored);
            if (!relocated.isEmpty()) {
                throw badRequest(relocationMessage(relocated));
            }
            try {
                return PLAIN.writeValueAsString(tree);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("The patched document could not be serialised", e);
            }
        }

        private void restore(JsonNode node, String pointer, List<String> relocated, List<String> shifted, List<Restored> restored) {
            if (node instanceof ObjectNode object) {
                for (Map.Entry<String, JsonNode> field : object.properties()) {
                    String childPointer = pointer + "/" + escape(field.getKey());
                    JsonNode replacement = restoredLeaf(field.getValue(), childPointer, relocated, shifted, restored);
                    if (replacement != null) {
                        field.setValue(replacement);
                    } else {
                        restore(field.getValue(), childPointer, relocated, shifted, restored);
                    }
                }
            } else if (node instanceof ArrayNode array) {
                for (int i = 0; i < array.size(); i++) {
                    String childPointer = pointer + "/" + i;
                    JsonNode replacement = restoredLeaf(array.get(i), childPointer, relocated, shifted, restored);
                    if (replacement != null) {
                        array.set(i, replacement);
                    } else {
                        restore(array.get(i), childPointer, relocated, shifted, restored);
                    }
                }
            }
        }

        private JsonNode restoredLeaf(JsonNode value, String pointer, List<String> relocated, List<String> shifted, List<Restored> restored) {
            if (!value.isTextual()) {
                return null;
            }
            String text = value.asText();
            Hidden original = hidden.get(text);
            if (original != null) {
                if (!original.pointer().equals(pointer)) {
                    shifted.add(pointer);
                }
                restored.add(new Restored(text, pointer));
                return original.value();
            }
            for (String token : hidden.keySet()) {
                if (text.contains(token)) {
                    relocated.add(pointer.isEmpty() ? "/" : pointer);
                    break;
                }
            }
            return null;
        }
    }

    /**
     * Re-reads the patched tree for {@link CredentialMask#restore}; plain JSON, no
     * model binding.
     */
    private static final ObjectMapper PLAIN = new ObjectMapper();

    private static BadRequestException badRequest(String message) {
        return new BadRequestException(Response.status(Response.Status.BAD_REQUEST).entity(message).type(MediaType.TEXT_PLAIN_TYPE).build());
    }
}
