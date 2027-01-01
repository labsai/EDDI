/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.apicalls.rest;

import ai.labs.eddi.connections.PersonalAccountAgents;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.apicalls.ApiCallsConfigurationValidator;
import ai.labs.eddi.engine.security.CallerTokenAuthorPolicy;
import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.apicalls.IRestApiCallsStore;
import ai.labs.eddi.configs.patch.ConfigJsonPatcher;
import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.model.BatchRequestBuildingInstruction;
import ai.labs.eddi.configs.apicalls.model.HttpPreRequest;
import ai.labs.eddi.configs.apicalls.model.ApiEndpointDiscoveryRequest;
import ai.labs.eddi.configs.rest.RestVersionInfo;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.engine.mcp.McpApiToolBuilder;
import ai.labs.eddi.engine.mcp.OpenApiSpecFetcher;
import ai.labs.eddi.modules.apicalls.impl.ApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.ApiCallVaultPlacementGuard;
import ai.labs.eddi.modules.apicalls.impl.RequestRedactor;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.secrets.sanitize.UriRedactor;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.configs.rest.RedactionMarkerGuard;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;

/**
 * @author ginccc
 */
@ApplicationScoped
@OrgBound
public class RestApiCallsStore implements IRestApiCallsStore {
    private static final Logger LOGGER = Logger.getLogger(RestApiCallsStore.class);

    private final IApiCallsStore httpCallsStore;
    private final IJsonSchemaCreator jsonSchemaCreator;
    private final RestVersionInfo<ApiCallsConfiguration> restVersionInfo;
    private final ResourceAccessGuard resourceAccessGuard;

    // Field-injected, like the other optional collaborators, so the direct
    // constructions in tests keep compiling.
    @Inject
    ConfigJsonPatcher jsonPatcher;

    // Fetches the spec at a discovery request's specUrl under the deployment's
    // eddi.security.ssrf-protection.enabled setting (every redirect hop checked,
    // body capped). Null outside CDI, where the protection-off fetcher is used.
    @Inject
    OpenApiSpecFetcher specFetcher;

    // Field-injected so the direct constructions in tests keep compiling; null
    // there, which skips the check.
    @Inject
    CallerTokenAuthorPolicy callerTokenAuthorPolicy;

    /**
     * Tells a saver without an author role that a personal-account connection this
     * document names needs an approved agent. Field-injected like the policy above;
     * null in tests built by hand, where nothing is said.
     */
    @Inject
    PersonalAccountAgents personalAccountAgents;

    /**
     * Refuses a {@code ${vault:…}} in a request body or path whose secret may not
     * be sent there. Field-injected like the policies above; null in tests built by
     * hand, where the check is skipped (the one at run time still applies).
     */
    @Inject
    ApiCallVaultPlacementGuard vaultPlacementGuard;

    private Response withSaveNotice(Response response, ApiCallsConfiguration saved) {
        return personalAccountAgents == null ? response : personalAccountAgents.withSaveNotice(response, saved);
    }

    private static final String KIND = "httpcalls";

    // Field-injected so the direct constructions in tests keep compiling; the
    // initializer is the property's own default.
    @ConfigProperty(name = ApiCallExecutor.BATCH_MAX_SIZE_CEILING_PROPERTY, defaultValue = "1000")
    int maxBatchSizeCeiling = ApiCallExecutor.MAX_BATCH_SIZE_CEILING;

    @Inject
    public RestApiCallsStore(IApiCallsStore httpCallsStore, IDocumentDescriptorStore documentDescriptorStore, IJsonSchemaCreator jsonSchemaCreator,
            ResourceAccessGuard resourceAccessGuard) {
        restVersionInfo = new RestVersionInfo<>(resourceURI, httpCallsStore, documentDescriptorStore, resourceAccessGuard);
        this.httpCallsStore = httpCallsStore;
        this.jsonSchemaCreator = jsonSchemaCreator;
        this.resourceAccessGuard = resourceAccessGuard;
    }

    @Override
    public Response readJsonSchema() {
        try {
            return Response.ok(jsonSchemaCreator.generateSchema(ApiCallsConfiguration.class)).build();
        } catch (Exception e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public List<DocumentDescriptor> readApiCallsDescriptors(String filter, Integer index, Integer limit) {
        return restVersionInfo.readDescriptors(filter, index, limit);
    }

    @Override
    public ApiCallsConfiguration readApiCalls(String id, Integer version) {
        ApiCallsConfiguration stored = restVersionInfo.read(id, version);
        // An administrator sees the document as stored, so a plaintext credential can
        // be found and moved into the vault; everyone else admitted here reads a copy
        // with literals redacted (M1 of the 2026-10-17 review) - see
        // ConfigSecretRedactor. ?version= reads go through the same path.
        // Literal Authorization/X-Api-Key headers, credential-named query values in
        // request.path and credential-shaped values in request.body are what this
        // catches here; httpCalls[].parameters are the tool's parameter
        // DESCRIPTIONS, keyed by names like "token", and are left alone.
        return resourceAccessGuard != null && resourceAccessGuard.isAdmin()
                ? stored
                : ConfigSecretRedactor.redact(stored, ApiCallsConfiguration.class, NOT_CONFIGURATION);
    }

    /**
     * Containers in an httpcalls document that hold descriptions rather than
     * configuration.
     */
    public static final Set<String> NOT_CONFIGURATION = Set.of("httpCalls[].parameters");

    /**
     * {@link #readApiCalls} without the read-redaction, for server-side work an
     * editor's request starts whose result never reaches the caller as this
     * document — upgrade and sync compare against it and write it back
     * ({@code StructuralMatcher}, {@code UpgradeExecutor}). Comparing against the
     * redacted copy would diff against the marker and then write it over the stored
     * credential. The same access check applies.
     */
    public ApiCallsConfiguration readUnredacted(String id, Integer version) {
        return restVersionInfo.read(id, version);
    }

    @Override
    public Response updateApiCalls(String id, Integer version, ApiCallsConfiguration httpCallsConfiguration) {
        requireMayAuthorCallerToken(httpCallsConfiguration);
        Response invalid = validateBatchLimits(httpCallsConfiguration);
        if (invalid != null) {
            return invalid;
        }
        return withSaveNotice(restVersionInfo.update(id, version, httpCallsConfiguration), httpCallsConfiguration);
    }

    /**
     * Writes back content this store already held, for a failed merge import's
     * rollback ({@code RestImportService}). Everything {@link #updateApiCalls}
     * checks applies except {@link #validateBatchLimits}: that content passed it
     * when it was saved, and an {@code eddi.httpcalls.batch.max-size-ceiling}
     * lowered since then must not stop the rollback from putting it back. Not part
     * of the REST interface, so no request reaches it; imported content goes
     * through {@link #updateApiCalls} and its ceiling.
     */
    public Response restoreApiCalls(String id, Integer version, ApiCallsConfiguration previous) {
        requireMayAuthorCallerToken(previous);
        return restVersionInfo.update(id, version, previous);
    }

    @Override
    public Response patchApiCalls(String id, Integer version, String jsonPatch) {
        // The same pre-write check updateApiCalls runs.
        AtomicReference<ApiCallsConfiguration> saved = new AtomicReference<>();
        Response response = restVersionInfo.patch(id, version, jsonPatch, ApiCallsConfiguration.class, jsonPatcher, NOT_CONFIGURATION, patched -> {
            requireMayAuthorCallerToken(patched);
            saved.set(patched);
            return validateBatchLimits(patched);
        });
        return withSaveNotice(response, saved.get());
    }

    @Override
    public Response createApiCalls(ApiCallsConfiguration httpCallsConfiguration) {
        requireMayAuthorCallerToken(httpCallsConfiguration);
        Response invalid = validateBatchLimits(httpCallsConfiguration);
        if (invalid != null) {
            return invalid;
        }
        return withSaveNotice(restVersionInfo.create(httpCallsConfiguration), httpCallsConfiguration);
    }

    /**
     * Refuses a {@code batchRequests.maxBatchSize} or a {@code forEach.maxItems}
     * above the deployment ceiling, and any problem
     * {@link ApiCallsConfigurationValidator#firstProblem} reports, and a vault
     * reference where its secret may not be sent
     * ({@link ApiCallVaultPlacementGuard#requireNone}, which throws its 400).
     * <p>
     * The executor would clamp it at run time, so the value the designer saved is
     * not the value that applies — and a batch between the two fails a turn with a
     * limit the designer never wrote down. Saying so at save time is the honest
     * place for that surprise.
     *
     * @return a 400 naming the call and the problem or the ceiling, or null when
     *         the configuration passes
     */
    private Response validateBatchLimits(ApiCallsConfiguration configuration) {
        if (configuration == null || configuration.getHttpCalls() == null) {
            return null;
        }
        String problem = ApiCallsConfigurationValidator.firstProblem(configuration);
        if (problem != null) {
            return badRequest(problem);
        }
        if (vaultPlacementGuard != null) {
            vaultPlacementGuard.requireNone(configuration);
        }
        for (ApiCall call : configuration.getHttpCalls()) {
            HttpPreRequest preRequest = call != null ? call.getPreRequest() : null;
            BatchRequestBuildingInstruction batch = preRequest != null ? preRequest.getBatchRequests() : null;
            Integer requested = batch != null ? batch.getMaxBatchSize() : null;
            if (requested != null && requested > maxBatchSizeCeiling) {
                return badRequest("http call '" + call.getName() + "': preRequest.batchRequests.maxBatchSize " + requested
                        + " exceeds this deployment's ceiling of " + maxBatchSizeCeiling + " (" + ApiCallExecutor.BATCH_MAX_SIZE_CEILING_PROPERTY
                        + "). Lower it, or ask an operator to raise the ceiling.");
            }
            Integer forEachItems = call != null && call.getForEach() != null ? call.getForEach().getMaxItems() : null;
            if (forEachItems != null && forEachItems > maxBatchSizeCeiling) {
                return badRequest("http call '" + call.getName() + "': forEach.maxItems " + forEachItems + " exceeds this deployment's ceiling of "
                        + maxBatchSizeCeiling + " (" + ApiCallExecutor.BATCH_MAX_SIZE_CEILING_PROPERTY
                        + "). Lower it, or ask an operator to raise the ceiling.");
            }
        }
        return null;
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
    public Response deleteApiCalls(String id, Integer version, Boolean permanent, Boolean force) {
        return restVersionInfo.delete(id, version, permanent, Boolean.TRUE.equals(force));
    }

    @Override
    public Response duplicateApiCalls(String id, Integer version) {
        restVersionInfo.validateParameters(id, version);
        ApiCallsConfiguration httpCallsConfiguration = restVersionInfo.read(id, version);
        // A duplicate is a create: a source saved under a higher ceiling (or before
        // the check existed) must not become a new resource the create path refuses.
        return createApiCalls(httpCallsConfiguration);
    }

    /**
     * Values accepted in {@code authHeaderRef} — every one of them a reference the
     * engine resolves at call time, never a credential at rest.
     * <p>
     * Exactly one reference, the whole value: {@code ${vault:partner-api}} passes,
     * {@code ${vault:x}sk-live-…} and {@code sk-live-…${vault:x}} do not. A prefix
     * check let a literal credential follow the reference and be copied, verbatim,
     * into every generated call's header — and from there into stored
     * configuration.
     */
    private static final Pattern AUTH_REFERENCE = Pattern.compile("\\$\\{(?:vault|eddivault|vars|caller):[^${}\\s]+}");

    @Override
    public Response discoverEndpoints(ApiEndpointDiscoveryRequest request) {
        if (request == null) {
            return badRequest("a request body with a 'specUrl' is required");
        }

        String authHeaderRef = trimToNull(request.authHeaderRef());
        if (authHeaderRef != null && !isReference(authHeaderRef)) {
            return badRequest(
                    "authHeaderRef must be exactly one ${vault:…}, ${eddivault:…}, ${vars:…} or ${caller:…} reference, with nothing before or after "
                            + "it — not a literal credential. "
                            + "Store the key with PUT /secretstore/secrets/{tenantId}/{keyName} and reference it here.");
        }

        return discover(request.specUrl(), request.apiBaseUrl(), authHeaderRef);
    }

    @Override
    public Response discoverEndpointsUnauthenticated(String specUrl, String apiBaseUrl, UriInfo uriInfo) {
        String strayCredential = findCredentialQueryParam(uriInfo);
        if (strayCredential != null) {
            return badRequest("'" + strayCredential + "' is no longer accepted as a query parameter — a credential in a URL is logged by every "
                    + "hop before EDDI sees it, and was previously echoed back inside every generated call. Use "
                    + "POST /apicallstore/apicalls/discover-endpoints with a vault reference in authHeaderRef instead.");
        }
        return discover(specUrl, apiBaseUrl, null);
    }

    /**
     * The caller's spec URL, safe to write to a log.
     * <p>
     * {@code LogSanitizer.sanitize} answers a different question — it stops a
     * forged log line — and leaves credential material alone, so
     * {@code https://user:token@host/spec.json} was logged with the token in it.
     * The URL is caller-supplied and reaches the log on every discovery attempt,
     * including the failures, where a URL carrying credentials is most likely.
     */
    private static String forLog(String url) {
        return sanitize(UriRedactor.redactUri(url));
    }

    /**
     * A URL as it appears INSIDE a longer message. Bounded on both sides by
     * characters no URI may contain, so the scan stays linear.
     */
    private static final Pattern EMBEDDED_URI = Pattern.compile("https?://[^\\s\"'`<>\\\\]{1,2048}");

    /**
     * A parser complaint the caller may read.
     * <p>
     * The text is worth returning — it names the part of the spec that failed,
     * which is the whole value of a 400 here — but a parser routinely quotes the
     * offending input back, and the input is a caller-supplied URL that may carry
     * credentials.
     * <p>
     * Two passes, because the two redactors answer different questions and each
     * misses what the other catches. {@code SecretRedactionFilter} matches
     * credential SHAPES, so it never sees an arbitrary password:
     * {@code https://user:hunter2@host} has nothing token-like in it and would have
     * gone back to the caller intact. {@code UriRedactor} knows a URI's grammar and
     * strips the userinfo and sensitive query parameters, but only from a whole URI
     * — hence the extraction. The shape pass still runs after, for credentials
     * quoted outside a URL.
     */
    private static String safeMessage(Exception failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return "The OpenAPI spec could not be parsed";
        }
        String withoutUriCredentials = EMBEDDED_URI.matcher(message)
                .replaceAll(match -> Matcher.quoteReplacement(UriRedactor.redactUri(match.group())));
        return SecretRedactionFilter.redact(withoutUriCredentials);
    }

    private Response discover(String specUrl, String apiBaseUrl, String authHeaderRef) {
        if (specUrl == null || specUrl.isBlank()) {
            return badRequest("specUrl is required");
        }
        try {
            LOGGER.infof("Discovering API endpoints from OpenAPI spec at '%s'", forLog(specUrl));

            String effectiveBaseUrl = trimToNull(apiBaseUrl);

            McpApiToolBuilder.ApiBuildResult result = McpApiToolBuilder.parseAndBuild(specUrl, null, effectiveBaseUrl, authHeaderRef, null,
                    specFetcher != null ? specFetcher : OpenApiSpecFetcher.permissive());

            if (result.configsByGroup().isEmpty()) {
                return Response.ok(Map.of("title", "API", "baseUrl", "", "endpointCount", 0, "groups", Map.of())).build();
            }

            // Extract title + baseUrl from result (avoid re-parsing the spec)
            String baseUrl = result.configsByGroup().values().iterator().next().getTargetServerUrl();

            var response = new LinkedHashMap<String, Object>();
            response.put("title", result.title() != null ? result.title() : "API");
            response.put("baseUrl", baseUrl != null ? baseUrl : "");
            response.put("endpointCount", result.endpointCount());
            response.put("groups", result.configsByGroup());
            if (!result.unusableEndpoints().isEmpty()) {
                response.put("unusableEndpoints", result.unusableEndpoints());
            }

            return Response.ok(response).build();
        } catch (IllegalArgumentException e) {
            LOGGER.warnf(e, "Failed to parse OpenAPI spec from '%s'", forLog(specUrl));
            return badRequest(safeMessage(e));
        } catch (Exception e) {
            LOGGER.errorf(e, "Unexpected error discovering endpoints from '%s'", forLog(specUrl));
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", "Failed to discover endpoints (" + e.getClass().getSimpleName() + ") — see server logs for details"))
                    .build();
        }
    }

    private static boolean isReference(String value) {
        return AUTH_REFERENCE.matcher(value).matches();
    }

    private static String trimToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    /** Names a credential-bearing query parameter if the caller sent one. */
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
        return httpCallsStore.getCurrentResourceId(id);
    }
}
