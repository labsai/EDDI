/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rest;

import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.exception.ErrorResponses;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Refuses to store a configuration that carries {@link ConfigSecretRedactor}'s
 * marker.
 * <p>
 * A non-administrator reads LLM, MCP-calls, channel, RAG, httpcalls, agent,
 * group, parser and workflow documents with their plaintext credentials
 * replaced by the marker. An editor who opens such a document in the Manager
 * and saves it unchanged would otherwise replace the administrator's key with
 * the marker — silently, until the next deploy fails at the provider. A loud
 * 400 at save time is the right outcome: the credential has to be re-entered,
 * or replaced by a {@code ${vault:…}} reference.
 * <p>
 * Applied to administrators too. An administrator reads the document as stored,
 * so the only way one can send the marker is by copying an editor's view — and
 * storing it would be the same corruption.
 * <p>
 * Throws rather than returning a response, like
 * {@code CallerTokenAuthorPolicy}: the import's direct create bypasses the REST
 * stores and has no response to return, and runs this check too
 * ({@link #requireNoneIfRedactedType}).
 */
public final class RedactionMarkerGuard {

    private RedactionMarkerGuard() {
    }

    /**
     * The document types whose REST reads replace a credential with the marker.
     * Only a document of one of these types can carry the marker because it came
     * back through the redacted view; in any other type — a prompt, an output set —
     * the same text is content, and refusing it would fail an import over a
     * sentence that merely mentions the marker.
     */
    private static final Set<Class<?>> REDACTED_DOCUMENT_TYPES = Set.of(LlmConfiguration.class, McpCallsConfiguration.class,
            ChannelIntegrationConfiguration.class, RagConfiguration.class, ApiCallsConfiguration.class, AgentConfiguration.class,
            AgentGroupConfiguration.class, ParserConfiguration.class, WorkflowConfiguration.class);

    /**
     * Whether {@code document} is of a type whose REST reads produce the marker.
     */
    public static boolean isRedactedDocumentType(Object document) {
        return document != null && REDACTED_DOCUMENT_TYPES.contains(document.getClass());
    }

    /**
     * {@link #requireNone} for the import and upgrade paths, which create every
     * resource type through one method: only a document of a
     * {@linkplain #isRedactedDocumentType redacted type} is checked. The stores
     * themselves call {@link #requireNone}, since each one knows its type.
     */
    public static void requireNoneIfRedactedType(Object document) {
        if (isRedactedDocumentType(document)) {
            requireNone(document);
        }
    }

    /**
     * @throws BadRequestException
     *             with a JSON body naming every field that carries the marker
     */
    public static void requireNone(Object document) {
        List<String> fields = ConfigSecretRedactor.markerPaths(document);
        if (fields.isEmpty()) {
            return;
        }
        String message = "The document contains the redaction marker ('" + ConfigSecretRedactor.MARKER_PREFIX + "…') at "
                + String.join(", ", fields) + ". It was read through a redacted view, which never shows a plaintext credential; "
                + "saving it would replace the stored credential with the marker. Re-enter the credential, or replace it with a "
                + "${vault:…} reference, before saving.";
        Map<String, Object> body = new LinkedHashMap<>(ErrorResponses.body(ErrorResponses.BAD_REQUEST, message));
        body.put("fields", fields);
        throw new BadRequestException(message,
                Response.status(Response.Status.BAD_REQUEST).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build());
    }
}
