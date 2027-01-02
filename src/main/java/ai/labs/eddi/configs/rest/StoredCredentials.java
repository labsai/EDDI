/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rest;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.rest.RestAgentStore;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.rest.RestApiCallsStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.rest.RestAgentGroupStore;
import ai.labs.eddi.configs.llm.rest.RestLlmStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Which stored configurations hold a credential as a literal, and what a copy
 * of one looks like for somebody the credential does not belong to.
 * <p>
 * <b>The rule:</b> a stored literal credential stays with the people who may
 * {@code EDIT} the configuration that stores it. {@code VIEW} gives the
 * redacted read, and nothing that uses the literal: a duplicate made with
 * {@code VIEW} comes without it ({@link #copyFor}), and a reference to the
 * configuration is refused
 * ({@link ai.labs.eddi.engine.security.spaces.StoredCredentialGuard}).
 * <p>
 * "A literal credential" is exactly what {@link ConfigSecretRedactor} hides
 * from a reader who is not an administrator. A {@code ${vault:…}},
 * {@code ${connection:…}}, {@code ${vars:…}} or {@code ${caller:…}} reference
 * is none: who may use what it names is decided by the secret's grant, the
 * connection's sharing and the space's membership.
 */
public final class StoredCredentials {

    /** Response header carrying the codes of what a write left out or warns of. */
    public static final String WARNINGS_HEADER = "X-Eddi-Warnings";

    /** The code of {@link #DROPPED_MESSAGE} in {@link #WARNINGS_HEADER}. */
    public static final String CREDENTIALS_DROPPED = "CREDENTIALS_DROPPED";

    static final String DROPPED_MESSAGE = "The original stores a credential in plain text and you may not edit it, so the copy was made "
            + "without it. Enter a credential of your own, best as a ${vault:…} reference, before using the copy.";

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    private StoredCredentials() {
    }

    /**
     * Whether {@code document} holds a literal credential. Always false for a type
     * whose reads are not redacted: nothing in it is hidden from a reader.
     */
    public static boolean holdsLiteral(Object document) {
        return !literalPaths(document).isEmpty();
    }

    private static List<String> literalPaths(Object document) {
        return RedactionMarkerGuard.isRedactedDocumentType(document)
                ? ConfigSecretRedactor.plaintextSecretPaths(document, labelsIn(document))
                : List.of();
    }

    /**
     * The paths each store's own redacted read skips because they hold labels, not
     * configuration.
     */
    private static Set<String> labelsIn(Object document) {
        return switch (document) {
            case LlmConfiguration _ -> RestLlmStore.NOT_CONFIGURATION;
            case ApiCallsConfiguration _ -> RestApiCallsStore.NOT_CONFIGURATION;
            case AgentConfiguration _ -> RestAgentStore.NOT_CONFIGURATION;
            case AgentGroupConfiguration _ -> RestAgentGroupStore.NOT_CONFIGURATION;
            default -> Set.of();
        };
    }

    /**
     * What a duplicate is made from.
     *
     * @param document
     *            the document to store as the copy
     * @param notices
     *            what to tell the caller when a literal credential was left out of
     *            it; empty when none was
     */
    public record Copy<T>(T document, List<String> notices) {

        public boolean credentialsDropped() {
            return !notices.isEmpty();
        }

        /** {@code response} saying that credentials were left out, when they were. */
        public Response noted(Response response) {
            return withDroppedNotice(response, notices);
        }
    }

    /**
     * The document a duplicate of {@code stored} is made from: {@code stored}
     * itself for a caller who may edit it (always without workspace enforcement,
     * and for an administrator), otherwise a copy whose literal credentials are
     * empty.
     *
     * @param id
     *            the resource {@code stored} is a version of
     * @param stored
     *            the document as stored, never changed here
     * @throws jakarta.ws.rs.BadRequestException
     *             when the stored document carries the redaction marker
     */
    public static <T> Copy<T> copyFor(ResourceAccessGuard guard, String id, T stored, Class<T> type) {
        // Before anything is emptied: a marker somebody stored is corruption to
        // report, not a credential to leave out.
        RedactionMarkerGuard.requireNone(stored);
        if (guard == null || !holdsLiteral(stored) || guard.hasAccess(id, AccessLevel.EDIT)) {
            return new Copy<>(stored, List.of());
        }
        return withoutLiterals(stored, type);
    }

    /**
     * {@code stored} as its redacted read shows it, with the credential fields
     * empty where that read shows the marker.
     */
    private static <T> Copy<T> withoutLiterals(T stored, Class<T> type) {
        Set<String> labels = labelsIn(stored);
        JsonNode tree = MAPPER.valueToTree(ConfigSecretRedactor.redact(stored, type, labels));
        rewriteStrings(tree, "", (_, value) -> emptyMarkers(value));
        // A URL or body keeps its readable part, and what is left is judged again: a
        // value that still reads as a credential without the marker is emptied whole.
        // That happens to a URL or body whose credential leaves its prefix behind
        // ("Bearer ", "sk-"); one that held {"password": "…"} survives with the field
        // empty.
        Set<String> left = Set.copyOf(ConfigSecretRedactor.plaintextSecretPaths(tree, labels));
        if (!left.isEmpty()) {
            rewriteStrings(tree, "", (path, value) -> left.contains(path) ? "" : value);
        }
        String notice = left.isEmpty()
                ? DROPPED_MESSAGE
                : DROPPED_MESSAGE + " The credential could not be taken out of the text at " + String.join(", ", left.stream().sorted().toList())
                        + ", so that text is empty in the copy and has to be written again.";
        try {
            return new Copy<>(MAPPER.treeToValue(tree, type), List.of(notice));
        } catch (JsonProcessingException e) {
            // Without the cause: a parse error quotes the document.
            throw new IllegalStateException("Could not build a copy of the " + type.getSimpleName() + " without its credentials");
        }
    }

    private static String emptyMarkers(String value) {
        if (!value.contains(ConfigSecretRedactor.MARKER_PREFIX)) {
            return value;
        }
        String emptied = value.replace(ConfigSecretRedactor.REDACTED, "").replace(ConfigSecretRedactor.IN_STRING_REDACTED, "");
        return emptied.contains(ConfigSecretRedactor.MARKER_PREFIX) ? "" : emptied;
    }

    /** Rewrites every string in place; paths as {@link ConfigSecretRedactor}'s. */
    private static void rewriteStrings(JsonNode node, String path, BiFunction<String, String, String> rewrite) {
        if (node instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                String child = path.isEmpty() ? field.getKey() : path + "." + field.getKey();
                if (field.getValue().isTextual()) {
                    field.setValue(new TextNode(rewrite.apply(child, field.getValue().asText())));
                } else {
                    rewriteStrings(field.getValue(), child, rewrite);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                String child = path + "[" + i + "]";
                if (array.get(i).isTextual()) {
                    array.set(i, new TextNode(rewrite.apply(child, array.get(i).asText())));
                } else {
                    rewriteStrings(array.get(i), child, rewrite);
                }
            }
        }
    }

    /**
     * {@code response} with {@link #CREDENTIALS_DROPPED} added to its warning codes
     * and {@code notices} to the body's {@code warnings} array, the shape an import
     * answers with. A body that is only the created resource's URI becomes
     * {@code {"resourceUri": …, "warnings": […]}}, as there; any other body that is
     * not an object is left alone, and then only the header says it.
     *
     * @param notices
     *            from {@link Copy#notices()} or {@link #noticesOf}; with none the
     *            response is returned as it is
     */
    public static Response withDroppedNotice(Response response, Collection<String> notices) {
        if (response == null || response.getStatus() >= 300 || notices.isEmpty() || saysDropped(response)) {
            return response;
        }
        String codes = response.getHeaderString(WARNINGS_HEADER);
        Response.ResponseBuilder answered = Response.fromResponse(response).header(WARNINGS_HEADER, null).header(WARNINGS_HEADER,
                codes == null || codes.isBlank() ? CREDENTIALS_DROPPED : codes + "," + CREDENTIALS_DROPPED);
        Map<String, Object> body = extendableBody(response);
        if (body != null) {
            List<Object> warnings = new ArrayList<>(body.get("warnings") instanceof List<?> present ? present : List.of());
            warnings.addAll(notices);
            body.put("warnings", warnings);
            answered.type(MediaType.APPLICATION_JSON_TYPE).entity(body);
        }
        return answered.build();
    }

    /** The body to add warnings to, or null for one that cannot carry them. */
    private static Map<String, Object> extendableBody(Response response) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!response.hasEntity()) {
            return body;
        }
        Object entity = response.getEntity();
        if (entity instanceof Map<?, ?> fields) {
            fields.forEach((name, value) -> body.put(String.valueOf(name), value));
            return body;
        }
        if (response.getLocation() != null && response.getLocation().toString().equals(entity)) {
            body.put("resourceUri", entity);
            return body;
        }
        return null;
    }

    /**
     * What a duplicate said it left out, for a deep copy to pass on; empty when it
     * left out nothing.
     */
    public static List<String> noticesOf(Response response) {
        if (!saysDropped(response)) {
            return List.of();
        }
        List<String> notices = new ArrayList<>();
        if (response.getEntity() instanceof Map<?, ?> body && body.get("warnings") instanceof List<?> warnings) {
            warnings.stream().map(String::valueOf).filter(warning -> warning.startsWith(DROPPED_MESSAGE)).forEach(notices::add);
        }
        return notices.isEmpty() ? List.of(DROPPED_MESSAGE) : notices;
    }

    private static boolean saysDropped(Response response) {
        String codes = response == null ? null : response.getHeaderString(WARNINGS_HEADER);
        return codes != null && List.of(codes.split(",")).contains(CREDENTIALS_DROPPED);
    }
}
