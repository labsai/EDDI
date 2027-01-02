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
     * @param credentialsDropped
     *            whether a literal credential was left out of it
     */
    public record Copy<T>(T document, boolean credentialsDropped) {

        /** {@code response} saying that credentials were left out, when they were. */
        public Response noted(Response response) {
            return credentialsDropped ? withDroppedNotice(response) : response;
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
            return new Copy<>(stored, false);
        }
        return new Copy<>(withoutLiterals(stored, type), true);
    }

    /**
     * {@code stored} as its redacted read shows it, with the credential fields
     * empty where that read shows the marker.
     */
    static <T> T withoutLiterals(T stored, Class<T> type) {
        Set<String> labels = labelsIn(stored);
        JsonNode tree = MAPPER.valueToTree(ConfigSecretRedactor.redact(stored, type, labels));
        rewriteStrings(tree, "", (_, value) -> emptyMarkers(value));
        // A URL or body keeps its readable part, and what is left is judged again: a
        // value that still reads as a credential without the marker is emptied whole.
        // A JSON body usually is: an empty password in it still reads as one.
        Set<String> left = Set.copyOf(ConfigSecretRedactor.plaintextSecretPaths(tree, labels));
        if (!left.isEmpty()) {
            rewriteStrings(tree, "", (path, value) -> left.contains(path) ? "" : value);
        }
        try {
            return MAPPER.treeToValue(tree, type);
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
     * {@code response} with {@link #CREDENTIALS_DROPPED} added to its warning
     * codes, and the sentence in the body where it has none of its own.
     */
    public static Response withDroppedNotice(Response response) {
        if (response == null || response.getStatus() >= 300 || saysDropped(response)) {
            return response;
        }
        String codes = response.getHeaderString(WARNINGS_HEADER);
        Response.ResponseBuilder answered = Response.fromResponse(response).header(WARNINGS_HEADER, null).header(WARNINGS_HEADER,
                codes == null || codes.isBlank() ? CREDENTIALS_DROPPED : codes + "," + CREDENTIALS_DROPPED);
        if (!response.hasEntity()) {
            answered.type(MediaType.APPLICATION_JSON_TYPE).entity(Map.of("warnings", List.of(DROPPED_MESSAGE)));
        }
        return answered.build();
    }

    /**
     * Whether a duplicate answered that it left credentials out, for a deep copy
     * that passes it on.
     */
    public static boolean saysDropped(Response response) {
        String codes = response == null ? null : response.getHeaderString(WARNINGS_HEADER);
        return codes != null && List.of(codes.split(",")).contains(CREDENTIALS_DROPPED);
    }
}
