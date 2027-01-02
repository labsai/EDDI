/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.mcpcalls.rest;

import ai.labs.eddi.configs.rest.StoredCredentials;
import ai.labs.eddi.connections.PersonalAccountAgents;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.IRestMcpCallsStore;
import ai.labs.eddi.configs.patch.ConfigJsonPatcher;
import ai.labs.eddi.engine.security.CallerTokenAuthorPolicy;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.mcpcalls.model.McpToolDiscoveryRequest;
import ai.labs.eddi.configs.rest.RestVersionInfo;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.modules.apicalls.impl.RequestRedactor;
import ai.labs.eddi.modules.llm.impl.McpToolProviderManager;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.McpServerConfig;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.sanitize.UriRedactor;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.configs.rest.RedactionMarkerGuard;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.internal.JsonSchemaElementUtils;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;

/**
 * REST implementation for MCP Calls configuration store.
 */
@ApplicationScoped
@OrgBound
public class RestMcpCallsStore implements IRestMcpCallsStore {

    private static final Logger LOGGER = Logger.getLogger(RestMcpCallsStore.class);

    /**
     * Tells a saver without an author role that a personal-account connection this
     * document names needs an approved agent. Field-injected so the constructors
     * keep their shape; null in tests built by hand, where nothing is said.
     */
    @Inject
    PersonalAccountAgents personalAccountAgents;

    private Response withSaveNotice(Response response, McpCallsConfiguration saved) {
        return personalAccountAgents == null ? response : personalAccountAgents.withSaveNotice(response, saved);
    }

    private final IMcpCallsStore mcpCallsStore;
    private final IJsonSchemaCreator jsonSchemaCreator;
    private final McpToolProviderManager mcpToolProviderManager;
    private final RestVersionInfo<McpCallsConfiguration> restVersionInfo;
    private final ResourceAccessGuard resourceAccessGuard;

    // Field-injected, like the other optional collaborators, so the direct
    // constructions in tests keep compiling.
    @Inject
    ConfigJsonPatcher jsonPatcher;

    // Field-injected so the direct constructions in tests keep compiling; null
    // there, which skips the check.
    @Inject
    CallerTokenAuthorPolicy callerTokenAuthorPolicy;

    private static final String KIND = "mcpcalls";

    @Inject
    public RestMcpCallsStore(IMcpCallsStore mcpCallsStore, IDocumentDescriptorStore documentDescriptorStore, IJsonSchemaCreator jsonSchemaCreator,
            McpToolProviderManager mcpToolProviderManager,
            ResourceAccessGuard resourceAccessGuard) {
        restVersionInfo = new RestVersionInfo<>(resourceURI, mcpCallsStore, documentDescriptorStore, resourceAccessGuard);
        this.mcpCallsStore = mcpCallsStore;
        this.jsonSchemaCreator = jsonSchemaCreator;
        this.mcpToolProviderManager = mcpToolProviderManager;
        this.resourceAccessGuard = resourceAccessGuard;
    }

    @Override
    public Response readJsonSchema() {
        try {
            return Response.ok(jsonSchemaCreator.generateSchema(McpCallsConfiguration.class)).build();
        } catch (Exception e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public List<DocumentDescriptor> readMcpCallsDescriptors(String filter, Integer index, Integer limit) {
        return restVersionInfo.readDescriptors(filter, index, limit);
    }

    @Override
    public McpCallsConfiguration readMcpCalls(String id, Integer version) {
        McpCallsConfiguration stored = restVersionInfo.read(id, version);
        // An administrator sees the document as stored, so a plaintext credential can
        // be found and moved into the vault; everyone else admitted here reads a copy
        // with literals redacted (M1 of the 2026-10-17 review) - see
        // ConfigSecretRedactor. ?version= reads go through the same path.
        return resourceAccessGuard != null && resourceAccessGuard.isAdmin()
                ? stored
                : ConfigSecretRedactor.redact(stored, McpCallsConfiguration.class);
    }

    /**
     * {@link #readMcpCalls} without the read-redaction, for server-side work an
     * editor's request starts whose result never reaches the caller as this
     * document — upgrade and sync compare against it and write it back
     * ({@code StructuralMatcher}, {@code UpgradeExecutor}). Comparing against the
     * redacted copy would diff against the marker and then write it over the stored
     * credential. The same access check applies.
     */
    public McpCallsConfiguration readUnredacted(String id, Integer version) {
        return restVersionInfo.read(id, version);
    }

    @Override
    public Response updateMcpCalls(String id, Integer version, McpCallsConfiguration mcpCallsConfiguration) {
        validateForWrite(mcpCallsConfiguration);
        return withSaveNotice(restVersionInfo.update(id, version, mcpCallsConfiguration), mcpCallsConfiguration);
    }

    @Override
    public Response patchMcpCalls(String id, Integer version, String jsonPatch) {
        AtomicReference<McpCallsConfiguration> saved = new AtomicReference<>();
        Response response = restVersionInfo.patch(id, version, jsonPatch, McpCallsConfiguration.class, jsonPatcher, patched -> {
            // The same pre-write check updateMcpCalls runs.
            validateForWrite(patched);
            saved.set(patched);
            return null;
        });
        return withSaveNotice(response, saved.get());
    }

    @Override
    public Response createMcpCalls(McpCallsConfiguration mcpCallsConfiguration) {
        validateForWrite(mcpCallsConfiguration);
        return withSaveNotice(restVersionInfo.create(mcpCallsConfiguration), mcpCallsConfiguration);
    }

    @Override
    public Response deleteMcpCalls(String id, Integer version, Boolean permanent, Boolean force) {
        return restVersionInfo.delete(id, version, permanent, Boolean.TRUE.equals(force));
    }

    @Override
    public Response duplicateMcpCalls(String id, Integer version) {
        restVersionInfo.validateParameters(id, version);
        // VIEW on the original does not carry the credentials stored in it.
        var copy = StoredCredentials.copyFor(resourceAccessGuard, id, restVersionInfo.read(id, version), McpCallsConfiguration.class);
        McpCallsConfiguration config = copy.document();
        // A copy is a new resource authored by whoever duplicates it.
        requireMayAuthorCallerToken(config);
        return copy.noted(withSaveNotice(restVersionInfo.create(config), config));
    }

    /**
     * Rejects a configuration the engine cannot honour, at the only boundary where
     * rejecting is safe.
     * <p>
     * {@code McpCallsTask.configure()} deliberately only logs a validation failure:
     * it runs at workflow load, where throwing would make an already-stored
     * configuration take down the whole workflow — configs already in MongoDB are
     * the one backward-compatibility contract that matters. That leniency is only
     * defensible if the strict check lives here, on the way in; otherwise an
     * unusable MCP server is accepted with 201 and fails much later, at connect
     * time, far from the person who typed the URL.
     * <p>
     * {@code duplicateMcpCalls} deliberately does <em>not</em> call this: it copies
     * an already-stored config, and refusing to duplicate a document the store is
     * happy to serve would be a new failure mode rather than a guard.
     */
    private void validateForWrite(McpCallsConfiguration mcpCallsConfiguration) {
        if (mcpCallsConfiguration == null) {
            // RestVersionInfo produces its own error for a missing body.
            return;
        }
        requireMayAuthorCallerToken(mcpCallsConfiguration);

        try {
            mcpCallsConfiguration.validate();
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage(), e);
        }
    }

    /**
     * Refuses {@code ${caller:token}} from a caller who may not author it — see
     * {@link CallerTokenAuthorPolicy}. Throws rather than returning a response; a
     * merge import fails on the refusal like on any other refused update.
     */
    private void requireMayAuthorCallerToken(Object configuration) {
        // A document read through the redacted view must not be stored with the
        // marker in place of the credential — see RedactionMarkerGuard.
        RedactionMarkerGuard.requireNone(configuration);
        if (callerTokenAuthorPolicy != null) {
            callerTokenAuthorPolicy.requireMayAuthor(configuration, KIND);
        }
    }

    @Override
    public Response discoverTools(McpToolDiscoveryRequest request, String apiKey) {
        if (request == null) {
            return badRequest("a request body with a 'url' is required");
        }
        // The probe connects to a URL the caller chose. Resolving a vault reference
        // here — directly, or through a global variable that holds one — sent the
        // secret's plaintext there: a probe runs for no agent,
        // and the destination list is the only other control, so any editor could
        // read any unrestricted secret (security review 2026-10-17, H1). A probe takes
        // the credential itself. A ${connection:…} is refused for the same reason: its
        // stored credential belongs to the agents that name the connection, and an
        // allowed origin does not make the editor one of them.
        if (SecretReference.isVaultReference(apiKey) || GlobalVariableResolver.containsReference(apiKey)
                || ConnectionResolver.containsReference(apiKey)) {
            return badRequest(
                    MCP_AUTHORIZATION_HEADER + " must carry the credential itself: a ${vault:…}, ${vars:…} or ${connection:…} reference is not "
                            + "resolved on a discovery probe, because the probe connects to whatever URL the request names. Save the MCP "
                            + "configuration with the reference instead; it is resolved, and checked against the secret's allowedHosts, when an "
                            + "agent uses it.");
        }
        return probe(request.url(), request.transport(), apiKey);
    }

    @Override
    public Response discoverToolsUnauthenticated(String url, String transport, UriInfo uriInfo) {
        String strayCredential = findCredentialQueryParam(uriInfo);
        if (strayCredential != null) {
            return badRequest("'" + strayCredential + "' is no longer accepted as a query parameter — a credential in a URL is logged by "
                    + "every hop before EDDI sees it. Use POST /mcpcallsstore/mcpcalls/discover-tools with the "
                    + MCP_AUTHORIZATION_HEADER + " header instead.");
        }
        return probe(url, transport, null);
    }

    /**
     * Names a credential-bearing query parameter if the caller sent one.
     * <p>
     * Checked against every parameter present rather than a fixed name, because a
     * client that has not migrated may have been passing any of the historical
     * spellings, and the point is to tell them once rather than to enumerate.
     */
    private static String findCredentialQueryParam(UriInfo uriInfo) {
        if (uriInfo == null) {
            return null;
        }
        for (String name : uriInfo.getQueryParameters().keySet()) {
            if (RequestRedactor.isSensitiveHeaderName(name)) {
                return name;
            }
        }
        return null;
    }

    private static Response badRequest(String message) {
        return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", message)).build();
    }

    /**
     * The caller's server URL, safe to write to a log.
     * <p>
     * {@code LogSanitizer.sanitize} answers a different question — it stops a
     * forged log line — and leaves credential material alone, so
     * {@code https://user:token@mcp.example.com/rpc} was logged with the token in
     * it. The URL is caller-supplied and reaches the log on every probe, including
     * the failures, where a URL carrying credentials is most likely.
     */
    private static String forLog(String url) {
        return sanitize(UriRedactor.redactUri(url));
    }

    /**
     * Connects to an MCP server and lists its tools.
     * <p>
     * The failure branch reports the exception TYPE and not its message. The
     * message from a failed outbound connection routinely contains the resolved
     * URL, and with a credential templated into it that URL is the credential;
     * handing it back to the HTTP caller turned a connection error into a
     * disclosure. The full throwable still reaches the log, which is where an
     * operator debugging a bad URL should be looking anyway. Same discipline as
     * {@code HttpCallToolsProvider}.
     */
    private Response probe(String url, String transport, String apiKey) {
        if (url == null || url.isBlank()) {
            return badRequest("url is required");
        }

        try {
            LOGGER.infof("Discovering tools from MCP server at '%s'", forLog(url));

            // Build a temporary McpServerConfig for probing
            McpServerConfig tempConfig = new McpServerConfig();
            tempConfig.setUrl(url);
            tempConfig.setTransport(transport != null && !transport.isBlank() ? transport : "http");
            tempConfig.setName("discovery-probe");
            if (apiKey != null && !apiKey.isBlank()) {
                tempConfig.setApiKey(apiKey);
            }

            // probeTools, not discoverTools: the URL is the caller's choice, so the
            // client is built for this call and closed after it rather than cached.
            // A probe from the configuration editor is not an agent: only a secret
            // granted to every agent may authenticate it. Otherwise any editor could
            // use a key granted to one agent against a server of their choosing.
            McpToolProviderManager.McpToolsResult result = mcpToolProviderManager.probeTools(List.of(tempConfig),
                    SecretAccess.withoutAgent("MCP discovery probe from the configuration editor"));

            // A configuration the manager refused outright (blocked address, bad
            // transport, malformed URL) contributes no tools and throws nothing, so it
            // used to come back as 200 {"tools":[],"count":0} — indistinguishable from
            // a server that genuinely exposes no tools. Say why instead.
            if (result.hasConfigurationErrors()) {
                String reason = result.failures().stream()
                        .filter(failure -> failure.kind() == McpToolProviderManager.McpFailureKind.INVALID_CONFIGURATION)
                        .map(McpToolProviderManager.McpServerFailure::message)
                        .findFirst()
                        .orElse("the MCP server configuration is invalid");
                return badRequest(reason);
            }

            // A listing that failed — refused, stopped at a bound, the circuit open, a
            // credential missing — is recorded as a failure, not thrown. Returning 200
            // with no tools made it indistinguishable from a server that has none.
            var failure = result.failures().stream().findFirst();
            if (failure.isPresent() && result.toolSpecs().isEmpty()) {
                return Response.status(Response.Status.BAD_GATEWAY)
                        .entity(Map.of("error",
                                "Failed to list tools from the MCP server (" + failure.get().kind() + ") — see server logs for details"))
                        .build();
            }

            // Convert to a simple JSON-serializable list of tool info
            List<Map<String, Object>> tools = new ArrayList<>();
            for (ToolSpecification spec : result.toolSpecs()) {
                Map<String, Object> toolInfo = new HashMap<>();
                toolInfo.put("name", spec.name());
                toolInfo.put("description", spec.description());
                if (spec.parameters() != null) {
                    // As a JSON-schema map: a JsonObjectSchema handed to Jackson serialises
                    // to {} (it has no bean getters), which lost every argument schema.
                    toolInfo.put("parameters", JsonSchemaElementUtils.toMap(spec.parameters()));
                }
                tools.add(toolInfo);
            }

            return Response.ok(Map.of("tools", tools, "count", tools.size())).build();

        } catch (Exception e) {
            LOGGER.warnf(e, "Failed to discover tools from MCP server at '%s'", forLog(url));
            return Response.status(Response.Status.BAD_GATEWAY)
                    .entity(Map.of("error", "Failed to connect to MCP server (" + e.getClass().getSimpleName() + ") — see server logs for details"))
                    .build();
        }
    }

    @Override
    public String getResourceURI() {
        return restVersionInfo.getResourceURI();
    }

    @Override
    public void requireCurrentVersionAccess(String id) {
        restVersionInfo.requireViewAccess(id);
    }

    @Override
    public IResourceStore.IResourceId getCurrentResourceId(String id) throws IResourceStore.ResourceNotFoundException {
        return mcpCallsStore.getCurrentResourceId(id);
    }
}
