/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.oas.models.servers.ServerVariable;
import io.swagger.v3.parser.ObjectMapperFactory;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import io.swagger.v3.parser.util.DeserializationUtils;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Parses an OpenAPI spec and generates EDDI-compatible ApiCallsConfiguration
 * resources, grouped by OpenAPI tag. Each tag becomes a separate
 * ApiCallsConfiguration with proper naming (e.g. "MyAPI - Users", "MyAPI -
 * Orders").
 *
 * <p>
 * This is a stateless utility used by {@link McpSetupTools#createApIAgent}
 * (through {@code AgentSetupService}), by {@code ApiAgentSyncService} and by
 * the endpoint discovery of {@code RestApiCallsStore}.
 * </p>
 *
 * @author ginccc
 */
public final class McpApiToolBuilder {

    private static final Logger LOGGER = Logger.getLogger(McpApiToolBuilder.class);
    private static final String DEFAULT_GROUP = "General";
    private static final int MAX_SUMMARY_ENDPOINTS = 30;
    private static final Pattern PATH_PARAM_PATTERN = Pattern.compile("\\{([^}]+)}");

    /**
     * The header {@code apiAuth} is sent in when the caller does not name one.
     */
    static final String DEFAULT_AUTH_HEADER = "Authorization";

    /**
     * RFC 9110 {@code field-name}: {@code 1*tchar}. Bounded, so a hostile value
     * cannot be used to smuggle a second header via CR/LF or to blow up the
     * request.
     */
    private static final Pattern HEADER_NAME_PATTERN = Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]{1,64}");

    private McpApiToolBuilder() {
        // utility class
    }

    /**
     * Result of building configs from an OpenAPI spec.
     *
     * @param title
     *            API title from the spec's info section
     * @param configsByGroup
     *            map of group/tag name → ApiCallsConfiguration
     * @param apiSummary
     *            human-readable summary of available endpoints for LLM context
     * @param endpointCount
     *            total number of endpoints processed
     * @param unmatchedEndpoints
     *            endpoint-filter entries that matched no operation in the spec and
     *            were therefore ignored — a typo'd path or method used to vanish
     *            without a trace
     * @param unusableEndpoints
     *            operations the filter selected that could NOT be turned into a
     *            working tool, each as {@code "METHOD /path: reason"}. They are
     *            absent from {@code configsByGroup}: a tool that cannot send a
     *            required input is worse than no tool, because the model reports
     *            "the tool has no field for that" and the admin cannot tell why
     */
    public record ApiBuildResult(String title, Map<String, ApiCallsConfiguration> configsByGroup, String apiSummary, int endpointCount,
            List<String> unmatchedEndpoints, List<String> unusableEndpoints) {

        public ApiBuildResult {
            unmatchedEndpoints = unmatchedEndpoints == null ? List.of() : List.copyOf(unmatchedEndpoints);
            unusableEndpoints = unusableEndpoints == null ? List.of() : List.copyOf(unusableEndpoints);
        }

        /** A result whose filter (if any) matched in full and nothing was unusable. */
        public ApiBuildResult(String title, Map<String, ApiCallsConfiguration> configsByGroup, String apiSummary, int endpointCount) {
            this(title, configsByGroup, apiSummary, endpointCount, List.of(), List.of());
        }
    }

    /**
     * Parse an OpenAPI spec and build grouped ApiCallsConfigurations.
     *
     * @param openApiSpec
     *            OpenAPI spec as JSON/YAML string or a URL
     * @param endpointFilter
     *            comma-separated filter (e.g. "GET /users,POST /orders"), null for
     *            all
     * @param apiBaseUrl
     *            override the spec's server URL, null to use spec's servers[0]
     * @param apiAuth
     *            authorization header value or vault ref, null for none
     * @return build result with grouped configs and API summary
     * @throws IllegalArgumentException
     *             if the spec cannot be parsed
     */
    public static ApiBuildResult parseAndBuild(String openApiSpec, String endpointFilter, String apiBaseUrl, String apiAuth) {
        return parseAndBuild(openApiSpec, endpointFilter, apiBaseUrl, apiAuth, null);
    }

    /**
     * Parse an OpenAPI spec and build grouped ApiCallsConfigurations, sending
     * {@code apiAuth} in a caller-named header.
     * <p>
     * The credential itself is not this class's problem — a
     * {@code ${connection:name}} reference already covers static keys, Basic and
     * OAuth, for a service account or per end user (see
     * {@code docs/connections.md}). What was missing is the header NAME. A
     * connection owns its header, and {@code ApiCallExecutor} refuses a generated
     * call whose header disagrees with the connection's, so a connection declaring
     * {@code x-api-key} could not be wired through this builder at all: every call
     * it generated named the header {@value #DEFAULT_AUTH_HEADER}, and the mismatch
     * failed the request rather than the setup. The spec could not close the gap
     * either, since header parameters are skipped (see {@link #buildApiCall}).
     *
     * @param openApiSpec
     *            OpenAPI spec as JSON/YAML string or a URL
     * @param endpointFilter
     *            comma-separated filter (e.g. "GET /users,POST /orders"), null for
     *            all
     * @param apiBaseUrl
     *            override the spec's server URL, null to use spec's servers[0]
     * @param apiAuth
     *            credential header value or vault ref, null for none
     * @param apiAuthHeader
     *            header {@code apiAuth} is sent in; null or blank means
     *            {@value #DEFAULT_AUTH_HEADER}
     * @return build result with grouped configs and API summary
     * @throws IllegalArgumentException
     *             if the spec cannot be parsed, or the header name is not a valid
     *             HTTP field-name
     */
    public static ApiBuildResult parseAndBuild(String openApiSpec, String endpointFilter, String apiBaseUrl, String apiAuth,
                                               String apiAuthHeader) {
        return parseAndBuild(openApiSpec, endpointFilter, apiBaseUrl, apiAuth, apiAuthHeader, OpenApiSpecFetcher.permissive());
    }

    /**
     * {@link #parseAndBuild(String, String, String, String, String)} fetching a
     * remote {@code openApiSpec} through {@code specFetcher} — the one every CDI
     * caller injects, so the fetch honours
     * {@code eddi.security.ssrf-protection.enabled}. The fetcher-less overloads
     * fetch with protection off and are for inline specs and tests.
     */
    public static ApiBuildResult parseAndBuild(String openApiSpec, String endpointFilter, String apiBaseUrl, String apiAuth,
                                               String apiAuthHeader, OpenApiSpecFetcher specFetcher) {
        String authHeader = resolveAuthHeader(apiAuthHeader);
        OpenAPI openAPI = parseSpec(openApiSpec, specFetcher);
        String baseUrl = resolveBaseUrl(openAPI, apiBaseUrl);
        Set<String> allowedEndpoints = parseEndpointFilter(endpointFilter);

        // Collect all operations grouped by tag
        Map<String, List<ApiCall>> callsByGroup = new LinkedHashMap<>();
        int endpointCount = 0;
        var summaryLines = new ArrayList<String>();
        var matchedFilters = new ArrayList<String>();
        var unusableEndpoints = new ArrayList<String>();
        // Tool names already handed out, to keep them unique — see uniqueToolName.
        var toolNames = new HashSet<String>();
        var renamedTools = new ArrayList<String>();
        // One node budget for every argument schema of this spec — see
        // OpenApiArgumentSchemas.MAX_SPEC_NODES.
        var schemaBudget = new OpenApiArgumentSchemas.SpecBudget();

        if (openAPI.getPaths() != null) {
            for (var pathEntry : openAPI.getPaths().entrySet()) {
                String path = pathEntry.getKey();
                PathItem pathItem = pathEntry.getValue();

                for (var methodEntry : getOperations(pathItem).entrySet()) {
                    String method = methodEntry.getKey();
                    Operation operation = methodEntry.getValue();

                    // Skip deprecated operations
                    if (Boolean.TRUE.equals(operation.getDeprecated())) {
                        LOGGER.debugf("Skipping deprecated operation: %s %s", method, path);
                        continue;
                    }

                    // Apply endpoint filter
                    if (!allowedEndpoints.isEmpty()) {
                        String filterKey = method.toUpperCase() + " " + path;
                        if (!allowedEndpoints.contains(filterKey)) {
                            continue;
                        }
                        matchedFilters.add(filterKey);
                    }

                    // Determine group (first tag, or "General")
                    String group = (operation.getTags() != null && !operation.getTags().isEmpty()) ? operation.getTags().get(0) : DEFAULT_GROUP;

                    // Refuse, and say so, rather than generate a tool that cannot send an
                    // input the operation requires. See findUnmappableInput.
                    String unmappable = findUnmappableInput(operation, pathItem, openAPI, apiAuth, authHeader);
                    if (unmappable != null) {
                        unusableEndpoints.add(method.toUpperCase() + " " + path + ": " + unmappable);
                        continue;
                    }

                    ApiCall httpCall = buildApiCall(method, path, pathItem, operation, apiAuth, authHeader, openAPI, schemaBudget);
                    String operationId = operation.getOperationId();
                    if (operationId != null && !operationId.isBlank() && !operationId.equals(httpCall.getName())) {
                        renamedTools.add(method.toUpperCase() + " " + path + ": " + operationIdForLog(operationId) + " -> " + httpCall.getName());
                    }
                    String uniqueName = uniqueToolName(httpCall.getName(), method, path, toolNames);
                    if (!uniqueName.equals(httpCall.getName())) {
                        renamedTools.add(method.toUpperCase() + " " + path + ": " + httpCall.getName() + " -> " + uniqueName);
                        httpCall.setName(uniqueName);
                        httpCall.setResponseObjectName(uniqueName + "_response");
                        if (httpCall.getResponseHeaderObjectName() != null) {
                            httpCall.setResponseHeaderObjectName(uniqueName + "_responseHeaders");
                        }
                    }
                    callsByGroup.computeIfAbsent(group, k -> new ArrayList<>()).add(httpCall);
                    endpointCount++;

                    String desc = operation.getSummary() != null ? operation.getSummary() : httpCall.getName();
                    summaryLines.add("- " + method.toUpperCase() + " " + path + ": " + desc);
                }
            }
        }

        if (schemaBudget.exhausted()) {
            LOGGER.warnf("The OpenAPI spec's argument schemas exceed %d nodes in total; the remaining ones accept any value",
                    OpenApiArgumentSchemas.MAX_SPEC_NODES);
        }
        if (!renamedTools.isEmpty()) {
            LOGGER.warnf("The OpenAPI spec has operationIds that repeat or are not valid function names (1-%d characters of "
                    + "[A-Za-z0-9_-]); these tools were renamed: %s", MAX_TOOL_NAME_CHARS, renamedTools);
        }
        List<String> unmatchedEndpoints = allowedEndpoints.stream().filter(filter -> !matchedFilters.contains(filter)).sorted().toList();
        if (!unusableEndpoints.isEmpty()) {
            LOGGER.warnf("Operations skipped because they require an input a generated tool cannot send: %s", unusableEndpoints);
        }
        if (endpointCount == 0) {
            throw new IllegalArgumentException(
                    "No valid endpoints found in the OpenAPI spec"
                            + (allowedEndpoints.isEmpty() ? "" : " matching the filter " + unmatchedEndpoints)
                            + (unusableEndpoints.isEmpty() ? "" : "; operations skipped as unusable: " + unusableEndpoints));
        }
        if (!unmatchedEndpoints.isEmpty()) {
            LOGGER.warnf("Endpoint filter entries matched no (non-deprecated) operation in the OpenAPI spec and were ignored: %s",
                    unmatchedEndpoints);
        }

        // Build ApiCallsConfiguration per group
        Map<String, ApiCallsConfiguration> configsByGroup = new LinkedHashMap<>();
        for (var entry : callsByGroup.entrySet()) {
            var config = new ApiCallsConfiguration();
            config.setTargetServerUrl(baseUrl);
            config.setHttpCalls(entry.getValue());
            config.setDescription(groupDescription(openAPI, entry.getKey()));
            configsByGroup.put(entry.getKey(), config);
        }

        var displayLines = summaryLines.size() <= MAX_SUMMARY_ENDPOINTS ? summaryLines : summaryLines.subList(0, MAX_SUMMARY_ENDPOINTS);
        String apiSummary = "Available API endpoints (" + endpointCount + " total, " + configsByGroup.size() + " groups):\n"
                + String.join("\n", displayLines);
        if (summaryLines.size() > MAX_SUMMARY_ENDPOINTS) {
            apiSummary += "\n... and " + (summaryLines.size() - MAX_SUMMARY_ENDPOINTS) + " more";
        }

        String title = (openAPI.getInfo() != null && openAPI.getInfo().getTitle() != null) ? openAPI.getInfo().getTitle() : "API";

        return new ApiBuildResult(title, configsByGroup, apiSummary, endpointCount, unmatchedEndpoints, unusableEndpoints);
    }

    /** Longest group description kept; a tag description can be a whole page. */
    static final int MAX_GROUP_DESCRIPTION_CHARS = 200;

    /**
     * The one-line summary of a tag group, for {@code discover_tools}: the tag
     * name, then the first line of the tag's description from the spec's top-level
     * {@code tags} list when it has one. Capped at
     * {@link #MAX_GROUP_DESCRIPTION_CHARS}.
     */
    static String groupDescription(OpenAPI openAPI, String group) {
        String summary = null;
        if (openAPI.getTags() != null) {
            for (var tag : openAPI.getTags()) {
                if (tag != null && group.equals(tag.getName()) && tag.getDescription() != null && !tag.getDescription().isBlank()) {
                    summary = tag.getDescription().strip().lines().findFirst().orElse("").strip();
                    break;
                }
            }
        }
        String description = summary == null || summary.isEmpty() ? group : group + ": " + summary;
        return description.length() > MAX_GROUP_DESCRIPTION_CHARS
                ? description.substring(0, MAX_GROUP_DESCRIPTION_CHARS - 1) + "…"
                : description;
    }

    /**
     * Parse an OpenAPI spec from a JSON/YAML string or URL.
     * <p>
     * <b>Security:</b> swagger-parser never touches the network. Before the parser
     * sees the document, {@link OpenApiRefBundler} fetches every document an
     * external {@code $ref} names — an absolute http(s) URL, or in a downloaded
     * spec a path relative to it, recursively, at most
     * {@value OpenApiRefBundler#MAX_REMOTE_DOCUMENTS} documents — through the same
     * {@link OpenApiSpecFetcher} as the spec itself, and inlines the referenced
     * nodes; a reference it cannot fetch under the deployment's target policy is
     * refused with the reason. The parser is then handed internal ({@code #/…})
     * references only. swagger-parser's own resolver used to fetch {@code $ref}s
     * with a client of its own: a deny-list that missed {@code 100.64.0.0/10}
     * (Alibaba metadata), Azure's {@code 168.63.129.16} and OCI's
     * {@code 192.0.0.192} and ignored {@code eddi.security.ssrf-protection.*}, a
     * second DNS lookup after its check, same-scheme redirects followed unchecked
     * and an unbounded body. As a backstop that does not depend on the bundler
     * knowing every reference-bearing field, the parser's own resolver runs with
     * {@code setSafelyResolveURL(true)} and a deny list of every host
     * ({@link #parseOptions()}), so it refuses any remote read rather than making
     * it.
     * <p>
     * When the input is a location (not inline content) it must be an
     * {@code http}/{@code https} URL via
     * {@link UrlValidationUtils#isValidHttpUrl(String)}, and the document is
     * fetched by {@link OpenApiSpecFetcher} rather than by swagger-parser's own
     * {@code readLocation}: the location and every redirect hop are checked by the
     * deployment's {@code OutboundTargetPolicy} (the metadata service refused
     * always, private hosts refused with
     * {@code eddi.security.ssrf-protection.enabled}), and the body is size-capped.
     * swagger-parser's {@code RemoteUrl} followed up to five redirects unchecked.
     * With protection off, private/internal hosts stay permitted so internal
     * OpenAPI specs remain discoverable (the calling REST/MCP surface is
     * {@code eddi-admin}/{@code eddi-editor} gated). The fetched text is parsed
     * with the URL it was finally read from as its base, so relative {@code $ref}s
     * resolve beside the fetched document.
     * <p>
     * For inline JSON/YAML content, {@code setSafelyResolveURL(true)} alone is not
     * enough: it guards only URL-format {@code $ref}s, while swagger-parser
     * classifies a ref starting with {@code /}, {@code .} or {@code file:} as a
     * RELATIVE ref and resolves it against the filesystem (base {@code null} → the
     * process CWD) without the checker — so an inline spec with
     * {@code $ref: "/etc/passwd"} could read a local file. Inline specs are
     * therefore scanned up front and any {@code $ref} that is neither an internal
     * fragment ({@code #/…}) nor an {@code http(s)} URL is rejected.
     */
    public static OpenAPI parseSpec(String specInput) {
        return parseSpec(specInput, OpenApiSpecFetcher.permissive());
    }

    /**
     * {@link #parseSpec(String)} fetching a remote location through
     * {@code specFetcher}.
     */
    public static OpenAPI parseSpec(String specInput, OpenApiSpecFetcher specFetcher) {
        var parseOptions = parseOptions();

        SwaggerParseResult result;
        if (looksLikeInlineSpec(specInput)) {
            result = parseInline(specInput, specFetcher, parseOptions);
        } else {
            result = parseRemote(specInput, specFetcher, parseOptions);
        }
        return requireOpenApi(result);
    }

    /**
     * The options every spec is parsed with. Resolution stays on for the internal
     * references the bundler leaves, and the parser's own resolver is held to a
     * block list of {@code *}: {@code PermittedUrlsChecker.verify} compares the
     * host against the deny list <em>before</em> any DNS lookup, and
     * {@code UrlPatternMatcher} widens {@code *} to {@code *:*}, which matches
     * every {@code host:port}. Both the 3.0 resolver ({@code ResolverCache}) and
     * the 3.1 dereferencer ({@code ReferenceVisitor}) build their checker from
     * these lists when {@code safelyResolveURL} is set, so a remote reference the
     * bundler missed is refused by the parser instead of fetched.
     */
    static ParseOptions parseOptions() {
        var parseOptions = new ParseOptions();
        parseOptions.setResolve(true);
        parseOptions.setSafelyResolveURL(true);
        parseOptions.setRemoteRefBlockList(List.of(BLOCK_EVERY_HOST));
        return parseOptions;
    }

    /** A deny-list pattern swagger-parser matches against every host and port. */
    static final String BLOCK_EVERY_HOST = "*";

    private static SwaggerParseResult parseInline(String specInput, OpenApiSpecFetcher specFetcher, ParseOptions parseOptions) {
        // Inline JSON or YAML content. The document itself needs no network/file
        // access; reject any external $ref that is not an http(s) URL, so a
        // filesystem-relative ref (which setSafelyResolveURL does not guard)
        // cannot read local files. Internal (#/…) and http(s) refs are allowed.
        rejectUnsafeInlineRefs(specInput);
        // Its http(s) refs are fetched by EDDI and inlined: the parser gets
        // internal references only, so it never opens a connection itself.
        String bundled = OpenApiRefBundler.bundle(specInput, null, specFetcher);
        return new OpenAPIV3Parser().readContents(bundled, null, parseOptions);
    }

    private static SwaggerParseResult parseRemote(String specInput, OpenApiSpecFetcher specFetcher, ParseOptions parseOptions) {
        // Remote location. Enforce an http(s) scheme so nothing can read local
        // files (file://), classpath/jar resources, or use other non-http
        // schemes; then fetch it ourselves, with every hop held to the
        // deployment's target policy and the body capped, and hand the text to
        // the parser with the location as its base.
        String location = specInput.trim();
        if (!UrlValidationUtils.isValidHttpUrl(location)) {
            throw new IllegalArgumentException("OpenAPI spec location must be an http or https URL");
        }
        // The base for relative $refs is the URL the document was finally read
        // from: after a redirect that differs from the location the editor gave.
        OpenApiSpecFetcher.FetchedSpec fetched = specFetcher.fetchSpec(location);
        // A downloaded document is the publisher's, not the editor's: a file: or
        // classpath: $ref in it would be read from the local filesystem by the
        // parser's 3.1 resolver. Relative refs stay (they resolve against the URL).
        rejectUnsafeRefs(fetched.content(), true);
        // Its external refs - absolute or relative to the fetched URL - are
        // fetched by EDDI and inlined, so the parser resolves nothing remotely.
        String bundled = OpenApiRefBundler.bundle(fetched.content(), fetched.location(), fetched.internal(), specFetcher);
        return new OpenAPIV3Parser().readContents(bundled, null, parseOptions, fetched.location());
    }

    private static OpenAPI requireOpenApi(SwaggerParseResult result) {
        if (result == null || result.getOpenAPI() == null) {
            String errors = result != null && result.getMessages() != null ? String.join("; ", result.getMessages()) : "unknown error";
            throw new IllegalArgumentException("Failed to parse OpenAPI spec: " + errors);
        }

        if (result.getMessages() != null && !result.getMessages().isEmpty()) {
            LOGGER.warnf("OpenAPI parse warnings: %s", result.getMessages());
        }

        return result.getOpenAPI();
    }

    /**
     * Heuristic: does the input look like an inline OpenAPI document (JSON/YAML
     * content) rather than a remote location? A JSON object, an OpenAPI/Swagger
     * marker, or any multi-line content is inline. A single-token string such as
     * {@code https://host/openapi.json} is treated as a remote location and
     * validated as a URL before fetching.
     */
    static boolean looksLikeInlineSpec(String specInput) {
        String trimmed = specInput.trim();
        return trimmed.startsWith("{") || trimmed.startsWith("openapi") || trimmed.startsWith("swagger") || trimmed.contains("\n");
    }

    /**
     * Matches a {@code $ref} value in JSON or YAML: {@code "$ref": "X"} /
     * {@code $ref: X}.
     */
    private static final Pattern REF_VALUE_PATTERN = Pattern.compile("[\"']?\\$ref[\"']?\\s*:\\s*[\"']?([^\"'\\s,}]+)");

    /**
     * Rejects any {@code $ref} in inline spec content that is neither an internal
     * fragment ({@code #/…}) nor an {@code http(s)} URL — i.e. a
     * filesystem-relative or {@code file:}/{@code classpath:} ref that
     * swagger-parser would resolve against the local filesystem without the
     * blocked-URL checker.
     * <p>
     * Two passes, both must pass. The raw-text scan is a cheap first gate; the
     * authoritative check walks the <em>decoded</em> tree, built the same way
     * {@link OpenAPIV3Parser#readContents} builds it, because JSON and YAML escape
     * sequences (a Unicode- or hex-escaped dollar sign in the key) hide a key from
     * any text scan while the parser still sees {@code $ref}. Content neither
     * deserializer accepts is refused rather than passed through unchecked.
     *
     * @throws IllegalArgumentException
     *             if an external, non-http(s) reference is present, or the content
     *             cannot be deserialized for inspection
     */
    static void rejectUnsafeInlineRefs(String specContent) {
        rejectUnsafeRefs(specContent, false);
    }

    /**
     * {@link #rejectUnsafeInlineRefs} for either kind of document. A
     * {@code downloaded} one has a base URL, against which a relative {@code $ref}
     * ({@code ./pet.yaml}, {@code /schemas/pet.json}) resolves to an http(s) URL,
     * so only a ref with an explicit scheme other than http(s) — or a UNC path — is
     * refused there; an inline document has no base, and its relative refs would be
     * read from the process working directory.
     */
    static void rejectUnsafeRefs(String specContent, boolean downloaded) {
        if (specContent == null) {
            return;
        }
        if (!downloaded) {
            // The cheap first gate for an editor's own document. Not for a downloaded
            // one: a description or YAML comment that merely mentions "$ref: file:..."
            // would refuse a valid spec, and the decoded tree below is the authority.
            Matcher matcher = REF_VALUE_PATTERN.matcher(specContent);
            while (matcher.find()) {
                checkRef(matcher.group(1), false);
            }
        }

        JsonNode root = deserializeLikeParser(specContent);
        if (downloaded) {
            // Over the document's structure, as OpenApiRefBundler reads it and as it
            // checks every node a $ref inlines: a "$ref" inside an example payload is
            // data, and refused the downloaded root while the same example passed in a
            // document the root referenced.
            OpenApiRefBundler.rejectUnsafeStructuralRefs(root);
            return;
        }
        Deque<JsonNode> pending = new ArrayDeque<>();
        if (root != null) {
            pending.push(root);
        }
        while (!pending.isEmpty()) {
            JsonNode node = pending.pop();
            // Every object, literal data included: an editor's own document gets the
            // strict walk.
            rejectUnsafeRefAt(node, false);
            if (node.isContainerNode()) {
                node.forEach(pending::push);
            }
        }
    }

    /**
     * Mirrors {@code OpenAPIV3Parser.readContents}: {@link DeserializationUtils}
     * first, then the plain JSON/YAML mapper it falls back to.
     */
    static JsonNode deserializeLikeParser(String specContent) {
        try {
            return DeserializationUtils.deserializeIntoTree(specContent, null, new ParseOptions(), new SwaggerParseResult());
        } catch (RuntimeException e) {
            try {
                var mapper = specContent.trim().startsWith("{") ? ObjectMapperFactory.createJson() : ObjectMapperFactory.createYaml();
                return mapper.readTree(specContent);
            } catch (IOException | RuntimeException fallbackError) {
                throw new IllegalArgumentException("Inline OpenAPI spec could not be parsed for $ref inspection", fallbackError);
            }
        }
    }

    private static final Pattern EXPLICIT_SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:");

    /**
     * The checks {@link #rejectUnsafeRefs} applies to one object: its {@code $ref}
     * and, in a downloaded document, its {@code $id} (an OpenAPI 3.1 schema
     * {@code $id} is the base its relative refs resolve against: under
     * {@code file:///etc/} a bare {@code secret.yaml} is a local file). For a
     * caller that walks only the document's structure, so a {@code $ref} inside an
     * example payload is left alone.
     */
    static void rejectUnsafeRefAt(JsonNode node, boolean downloaded) {
        if (node == null || !node.isObject()) {
            return;
        }
        JsonNode ref = node.get("$ref");
        if (ref != null && ref.isValueNode()) {
            checkRef(ref.asText(), downloaded);
        }
        JsonNode id = downloaded ? node.get("$id") : null;
        if (id != null && id.isTextual()) {
            checkSchemaId(id.asText());
        }
    }

    /**
     * Refuses a schema {@code $id} that would turn relative references into local
     * reads: {@code file:}, {@code jar:}, {@code classpath:}, a drive or UNC path.
     * Other schemes ({@code urn:}, http) cannot be read from the filesystem.
     */
    private static void checkSchemaId(String rawId) {
        String id = rawId.trim();
        String lower = id.toLowerCase(Locale.ROOT);
        boolean local = lower.startsWith("file:") || lower.startsWith("jar:") || lower.startsWith("classpath:") || id.startsWith("\\\\")
                || (id.length() > 1 && Character.isLetter(id.charAt(0)) && id.charAt(1) == ':' && !lower.startsWith("urn:"));
        if (local) {
            throw new IllegalArgumentException("Downloaded OpenAPI spec declares a schema $id '" + id
                    + "' that resolves its relative $refs against the local filesystem; refused.");
        }
    }

    private static void checkRef(String rawRef, boolean downloaded) {
        String ref = rawRef.trim();
        if (ref.isEmpty() || ref.startsWith("#")) {
            return; // internal fragment reference
        }
        String lower = ref.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return; // URL ref — fetched and inlined by OpenApiRefBundler
        }
        if (downloaded && !ref.startsWith("\\\\") && !EXPLICIT_SCHEME.matcher(ref).find()) {
            return; // relative to the document's URL
        }
        throw new IllegalArgumentException((downloaded ? "Downloaded" : "Inline") + " OpenAPI spec contains an external $ref '" + ref
                + "'. Only internal (#/...) or http(s) references are allowed; a filesystem or non-http reference is refused.");
    }

    /**
     * A tool name no earlier operation of this spec has taken.
     * <p>
     * A tool is named after its operationId, and OpenAPI requires those to be
     * unique — but specs repeat them anyway (EDDI's own once gave a group's lessons
     * and its outcomes both {@code list}). Every tool source registers its tools by
     * name, so the second of two equal names was DROPPED at assembly ("Tool name
     * collision") and the model never saw it, although the endpoint had been
     * granted and the admin was told it was. The first operation keeps the
     * operationId, so a spec without repeats generates exactly what it always did;
     * a repeat takes the method-and-path slug, then a numeric suffix.
     */
    static String uniqueToolName(String name, String method, String path, Set<String> taken) {
        String candidate = name;
        if (taken.contains(candidate)) {
            candidate = boundedToolName(generateSlug(method, path), method + " " + path);
        }
        String base = candidate;
        for (int suffix = 2; taken.contains(candidate); suffix++) {
            String tail = "_" + suffix;
            // the suffix must not push the name past what a provider accepts
            candidate = (base.length() + tail.length() > MAX_TOOL_NAME_CHARS ? base.substring(0, MAX_TOOL_NAME_CHARS - tail.length()) : base)
                    + tail;
        }
        taken.add(candidate);
        return candidate;
    }

    /**
     * Longest tool name. OpenAI, Anthropic and Gemini refuse a function name over
     * 64 characters, and one such name fails every model call of the agent, not
     * just the call to that tool.
     */
    static final int MAX_TOOL_NAME_CHARS = 64;

    /**
     * The tool name for an operationId: every character outside
     * {@code [A-Za-z0-9_-]} becomes {@code _}, a name that starts with neither a
     * letter nor an underscore gets a leading {@code _}, and a name over
     * {@link #MAX_TOOL_NAME_CHARS} is cut and given a hash of the whole id, so two
     * long ids that share a prefix stay apart. That is the common ground of the
     * providers' function-name rules: all of them accept that alphabet, and Gemini
     * also requires the first character to be a letter or an underscore
     * ({@code 3dSecure} becomes {@code _3dSecure}). OpenAPI sets no such limit, and
     * public specs use ids such as {@code repos/list-for-org} — taken verbatim, the
     * provider refused every request of the agent at conversation time, long after
     * the import reported success (o25~2-5). Null when nothing usable is left, so
     * the caller falls back to the method-and-path slug.
     */
    static String toolNameOf(String operationId) {
        if (operationId == null || operationId.isBlank()) {
            return null;
        }
        String cleaned = operationId.strip().replaceAll("[^A-Za-z0-9_-]", "_");
        if (cleaned.replace("_", "").isEmpty()) {
            return null;
        }
        char first = cleaned.charAt(0);
        if (first != '_' && !(first >= 'A' && first <= 'Z') && !(first >= 'a' && first <= 'z')) {
            // Before the bound, so the prefix counts towards the 64 characters.
            cleaned = "_" + cleaned;
        }
        return boundedToolName(cleaned, operationId);
    }

    /**
     * {@code name} if it fits {@link #MAX_TOOL_NAME_CHARS}; otherwise its start and
     * eight hex digits of the SHA-256 of {@code source}.
     */
    static String boundedToolName(String name, String source) {
        if (name.length() <= MAX_TOOL_NAME_CHARS) {
            return name;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8));
            String hash = HexFormat.of().formatHex(digest, 0, 4);
            return name.substring(0, MAX_TOOL_NAME_CHARS - hash.length() - 1) + "_" + hash;
        } catch (NoSuchAlgorithmException e) {
            // every Java runtime ships SHA-256
            throw new IllegalStateException(e);
        }
    }

    /**
     * An operationId for a log line: control characters removed, at most 100
     * characters.
     */
    private static String operationIdForLog(String operationId) {
        String printable = operationId.replaceAll("\\p{Cntrl}", "");
        return printable.length() > 100 ? printable.substring(0, 100) + "…" : printable;
    }

    /**
     * Build a single ApiCall from an OpenAPI operation.
     */
    private static ApiCall buildApiCall(String method, String path, PathItem pathItem, Operation operation, String apiAuth, String authHeader,
                                        OpenAPI openAPI, OpenApiArgumentSchemas.SpecBudget schemaBudget) {
        var httpCall = new ApiCall();

        // Name: operationId as a valid function name, or the generated slug
        String name = toolNameOf(operation.getOperationId());
        if (name == null) {
            name = boundedToolName(generateSlug(method, path), method + " " + path);
        }
        httpCall.setName(name);

        // Description for LLM agents
        String description = operation.getSummary();
        if (description == null || description.isBlank()) {
            description = operation.getDescription();
        }
        if (description != null && !description.isBlank()) {
            httpCall.setDescription(description);
        }

        // Action name — used by behavior rules to trigger this call
        String actionName = "api_" + generateSlug(method, path);
        httpCall.setActions(List.of(actionName));

        // Save response for post-processing
        httpCall.setSaveResponse(true);
        httpCall.setResponseObjectName(name + "_response");
        // Response headers, but only where the operation plausibly answers IN one.
        //
        // Without any, a whole class of REST API is unusable as a generated tool:
        // the "create" convention is 201 with an EMPTY body and the new resource's
        // id only in Location. EDDI's own POST /agents/{agentId}/start is exactly
        // that — Response.created(conversationUri).build() — so a model that
        // started a conversation received {"httpCode": 201} and had no way to learn
        // the id every following call needs. ApiCallExecutor populates the
        // "headers" key only when this name is set, and it is null by default,
        // which is why nothing generated here has ever seen a response header.
        //
        // Granting it to EVERY operation was the first version of this and it is
        // not worth the exposure. Response headers reach the tool result, the LLM
        // context and conversation memory (persisted), and nothing on that path
        // redacts them — RequestRedactor is request-only by construction and
        // SecretRedactionFilter runs on the display copy. Set-Cookie is the case
        // that matters: it is a session credential, and copying it into
        // prompt-injectable context is exactly what HttpOnly exists to prevent. A
        // plain GET that answers with a body has nothing to gain from it, so it does
        // not get it.
        if (returnsDataInHeaders(operation)) {
            httpCall.setResponseHeaderObjectName(name + "_responseHeaders");
        }

        // Build request
        var request = new Request();
        request.setMethod(method.toLowerCase());

        // Template variable names for this operation's parameters. A parameter name
        // comes from a third-party spec and is copied into a {...} placeholder, so it
        // must be reduced to a plain identifier first — see safeVariableName.
        // The SAME parameter set findUnmappableInput judges: path-item parameters and
        // component $refs included. Reading operation.getParameters() alone gave a
        // required query parameter declared at the path level (or via $ref) no field
        // on the tool, while the usability check had already waved the operation
        // through.
        List<Parameter> parameters = effectiveParameters(operation, pathItem, openAPI);
        Map<String, String> variableNames = variableNamesFor(parameters);

        // Convert path params to Qute templates: /{petId} → /{petId}
        String convertedPath = convertPathParams(path, variableNames);
        request.setPath(convertedPath);

        // Headers (auth if provided)
        var headers = new LinkedHashMap<String, String>();
        if (apiAuth != null && !apiAuth.isBlank()) {
            headers.put(authHeader, apiAuth);
        }
        request.setHeaders(headers);

        // Parameters (path + query)
        var paramDescriptions = new LinkedHashMap<String, String>();
        var queryParams = new LinkedHashMap<String, String>();
        // Tool parameters the model may leave out: query parameters the spec does not
        // mark required. Path parameters are always required, by OpenAPI's own rule.
        var optionalVariables = new LinkedHashSet<String>();
        // Path variables, which stay required even when an optional query parameter
        // of the same name shares their tool variable (variableNamesFor keys by name).
        var pathVariables = new LinkedHashSet<String>();
        var optionalQueryKeys = new ArrayList<String>();
        // The JSON Schema of the same parameters, for ApiCall.argumentSchema: typed
        // tool parameters, and a check of every call before the approval gate.
        var argumentProperties = new LinkedHashMap<String, Object>();

        for (Parameter param : parameters) {
            if (param == null || param.getName() == null) {
                continue;
            }
            String paramName = param.getName();
            String variableName = variableNames.getOrDefault(paramName, safeVariableName(paramName));
            String paramDesc = param.getDescription() != null ? param.getDescription() : paramName;
            // The description is the model's ONLY view of the value space —
            // the allowed values and the default are spelled out in it, because
            // without them the model guesses: observed with
            // `environment`, where a guessed value silently falls back to
            // production on the lenient server-side enum parse — a
            // test-drive that quietly exercises the wrong deployment.
            paramDesc = appendSchemaHints(paramDesc, param.getSchema());

            if ("query".equals(param.getIn())) {
                // Query params use Qute template for LLM-provided values
                // The query KEY stays the spec's name; only the placeholder (and so
                // the tool parameter the model fills) uses the safe variable name.
                queryParams.put(paramName, "{" + variableName + "}");
                paramDescriptions.put(variableName, paramDesc);
                argumentProperties.put(variableName, OpenApiArgumentSchemas.parameterSchema(param.getSchema(), openAPI, schemaBudget));
                if (!Boolean.TRUE.equals(param.getRequired())) {
                    optionalVariables.add(variableName);
                    optionalQueryKeys.add(paramName);
                }
            } else if ("path".equals(param.getIn())) {
                pathVariables.add(variableName);
                paramDescriptions.put(variableName, paramDesc);
                argumentProperties.put(variableName, OpenApiArgumentSchemas.parameterSchema(param.getSchema(), openAPI, schemaBudget));
            }
            // header/cookie params are skipped for now
        }
        optionalVariables.removeAll(pathVariables);
        request.setQueryParams(queryParams);
        if (!optionalQueryKeys.isEmpty()) {
            request.setOptionalQueryParams(optionalQueryKeys);
        }

        // Request body. Dispatch on the media type the operation consumes; a type
        // with no case here is refused up front by findUnmappableInput (when the
        // body is required), never silently dropped.
        BodyMapping bodyMapping = mapRequestBody(operation, openAPI);
        if (bodyMapping != null) {
            request.setContentType(bodyMapping.contentType());
            var body = bodyMapping.body();
            // The body template's variables must be declared as tool parameters,
            // or the model has no documented way to fill them: the tool schema is
            // built from getParameters() alone (HttpCallToolsProvider), and with
            // strict-rendering off an undeclared variable renders as empty. The
            // request would go out structurally valid and semantically empty.
            //
            // A path or query parameter of the same name wins — those are
            // structural — so the body variable is RENAMED rather than dropped.
            // Dropping it is the empty-body bug all over again, for a spec that
            // happens to name a parameter "requestBody".
            String bodyTemplate = body.template();
            for (var variable : body.variables().entrySet()) {
                String variableName = variable.getKey();
                if (paramDescriptions.containsKey(variableName)) {
                    String renamed = variableName;
                    while (paramDescriptions.containsKey(renamed) || body.variables().containsKey(renamed)) {
                        renamed = renamed + "Body";
                    }
                    bodyTemplate = bodyTemplate.replace("{" + variableName + "}", "{" + renamed + "}");
                    paramDescriptions.put(renamed, variable.getValue());
                    argumentProperties.put(renamed, bodyMapping.argumentSchema(openAPI, schemaBudget));
                } else {
                    paramDescriptions.put(variableName, variable.getValue());
                    argumentProperties.put(variableName, bodyMapping.argumentSchema(openAPI, schemaBudget));
                }
            }
            request.setBody(bodyTemplate);
        }

        httpCall.setRequest(request);

        // Set parameter descriptions for LLM tool use
        if (!paramDescriptions.isEmpty()) {
            httpCall.setParameters(paramDescriptions);
            // Required: every path parameter and body variable, and the query parameters
            // the spec marks required. An optional query parameter the model leaves out
            // renders empty and is then not sent at all (Request#getOptionalQueryParams),
            // so the server applies its own default — it used to be required too, and
            // the model had to invent a value for every filter and paging knob.
            // Requiredness INSIDE the body is the spec's own.
            var argumentSchema = new LinkedHashMap<String, Object>();
            argumentSchema.put("type", "object");
            argumentSchema.put("properties", argumentProperties);
            var required = new ArrayList<String>();
            for (String variable : paramDescriptions.keySet()) {
                if (!optionalVariables.contains(variable)) {
                    required.add(variable);
                }
            }
            argumentSchema.put("required", required);
            httpCall.setArgumentSchema(argumentSchema);
            httpCall.setUnknownFields(ApiCall.UNKNOWN_FIELDS_REJECT);
        }

        return httpCall;
    }

    /** Media type of a JSON request body. */
    static final String JSON_MEDIA_TYPE = "application/json";

    /** Media type of a plain-text request body. */
    static final String TEXT_MEDIA_TYPE = "text/plain";

    /**
     * A request body ready to be written into a call: the content type to send, and
     * the template plus the tool parameters that fill it.
     */
    private record BodyMapping(String contentType, BodyTemplate body, Schema<?> schema) {

        /**
         * The argument schema of the body variable: a string for a text body, the
         * resolved schema for a JSON one (untyped when the spec declares none).
         */
        Map<String, Object> argumentSchema(OpenAPI openAPI, OpenApiArgumentSchemas.SpecBudget schemaBudget) {
            if (TEXT_MEDIA_TYPE.equals(contentType)) {
                Map<String, Object> string = new LinkedHashMap<>();
                string.put("type", "string");
                return string;
            }
            return OpenApiArgumentSchemas.bodySchema(schema, openAPI, schemaBudget);
        }
    }

    /**
     * The request-body media types a generated tool can send. A new case here, and
     * in {@link #mapRequestBody}, is the whole change needed to support another
     * type; anything absent is reported by {@link #findUnmappableInput}. Plain JSON
     * is always preferred by {@link #selectSupportedBody}.
     */
    private static boolean isSupportedBodyType(String baseType) {
        return JSON_MEDIA_TYPE.equals(baseType) || JSON_PATCH_MEDIA_TYPE.equals(baseType) || TEXT_MEDIA_TYPE.equals(baseType);
    }

    /** {@code "Text/Plain; charset=utf-8"} becomes {@code "text/plain"}. */
    private static String baseMediaType(String mediaType) {
        int semicolon = mediaType.indexOf(';');
        return (semicolon < 0 ? mediaType : mediaType.substring(0, semicolon)).trim().toLowerCase(Locale.ROOT);
    }

    /**
     * The first declared media type this builder supports, preferring JSON — an
     * operation that accepts both is sent the structured form it was written for.
     * Returns the entry as declared (its key is the content type), or null.
     */
    private static Map.Entry<String, MediaType> selectSupportedBody(Map<String, MediaType> content) {
        Map.Entry<String, MediaType> other = null;
        for (var entry : content.entrySet()) {
            String base = baseMediaType(entry.getKey());
            if (JSON_MEDIA_TYPE.equals(base)) {
                return entry;
            }
            if (other == null && isSupportedBodyType(base)) {
                other = entry;
            }
        }
        return other;
    }

    /**
     * Maps the operation's request body, or null when it has none this builder can
     * send.
     */
    private static BodyMapping mapRequestBody(Operation operation, OpenAPI openAPI) {
        var requestBody = resolveRequestBody(operation, openAPI);
        if (requestBody == null || requestBody.getContent() == null) {
            return null;
        }
        var selected = selectSupportedBody(requestBody.getContent());
        if (selected == null) {
            return null;
        }
        MediaType media = selected.getValue();
        String selectedType = baseMediaType(selected.getKey());
        if (TEXT_MEDIA_TYPE.equals(selectedType)) {
            return new BodyMapping(TEXT_MEDIA_TYPE, buildTextBodyTemplate(requestBody.getDescription(), media), null);
        }
        // An RFC 6902 patch is declared as application/json-patch+json ONLY, and is
        // chosen only when plain JSON is not declared (selectSupportedBody prefers
        // it). It is the same single-variable JSON body, with a description that
        // says what the array IS and sent under its own content type.
        if (JSON_PATCH_MEDIA_TYPE.equals(selectedType)) {
            return new BodyMapping(JSON_PATCH_MEDIA_TYPE, buildBodyTemplate(resolveComponentRef(media.getSchema(), openAPI), true),
                    media.getSchema());
        }
        // One level of $ref resolution, HERE and deliberately not resolveFully():
        // the parser leaves component references unresolved, so a body
        // declared as $ref: InputData reached describeBodySchema as a
        // nameless shell and the parameter description degraded to "a
        // single JSON object" with ZERO field names. The model then
        // guesses keys — observed with the say tool, where a guessed
        // {"message": ...} bound to InputData's DEFAULTS, returned 200,
        // and the approved test message was silently never delivered.
        // Nested property refs stay unresolved: the top-level field
        // names and requiredness are what the model needs to write a
        // correct body.
        return new BodyMapping(JSON_MEDIA_TYPE, buildBodyTemplate(resolveComponentRef(media.getSchema(), openAPI)), media.getSchema());
    }

    /**
     * The plain-text body: one variable carrying the entire body, sent verbatim.
     * <p>
     * Same single-variable shape as the JSON body, for the same reasons, and one
     * more: a text body has no structure for EDDI to add, so nothing is wrapped,
     * quoted or JSON-escaped on the way out. The value is substituted as DATA into
     * the authored {@code {requestBody}} placeholder — the templating engine does
     * not re-evaluate a substituted value, so a {@code {…}} or {@code ${…}} inside
     * the text is sent as written, never rendered as a template.
     */
    private static BodyTemplate buildTextBodyTemplate(String bodyDescription, MediaType media) {
        var description = new StringBuilder("The complete request body as plain text, sent exactly as given with Content-Type text/plain. "
                + "Give the bare value: no JSON, no quotes, no key name.");
        Schema<?> schema = media.getSchema();
        if (bodyDescription != null && !bodyDescription.isBlank()) {
            description.append(' ').append(bodyDescription.trim());
        } else if (schema != null && schema.getDescription() != null && !schema.getDescription().isBlank()) {
            description.append(' ').append(schema.getDescription().trim());
        }
        if (schema != null && schema.getFormat() != null && !schema.getFormat().isBlank()) {
            description.append(" Format: ").append(schema.getFormat()).append('.');
        }
        Object example = media.getExample() != null ? media.getExample() : (schema != null ? schema.getExample() : null);
        if (example != null && !String.valueOf(example).isBlank()) {
            description.append(" Example: ").append(example).append('.');
        }
        return new BodyTemplate("{" + WHOLE_BODY_VARIABLE + "}", Map.of(WHOLE_BODY_VARIABLE, description.toString()));
    }

    /**
     * The operation's request body with a component {@code $ref} followed one level
     * ({@code #/components/requestBodies/X}). The parser can leave such a body as a
     * shell with no content, which reads as "no body" and is dropped — the
     * silent-drop bug again.
     */
    private static RequestBody resolveRequestBody(Operation operation, OpenAPI openAPI) {
        RequestBody body = operation.getRequestBody();
        if (body == null || body.get$ref() == null || openAPI == null || openAPI.getComponents() == null
                || openAPI.getComponents().getRequestBodies() == null) {
            return body;
        }
        String prefix = "#/components/requestBodies/";
        String ref = body.get$ref();
        if (!ref.startsWith(prefix)) {
            return body;
        }
        RequestBody resolved = openAPI.getComponents().getRequestBodies().get(ref.substring(prefix.length()));
        return resolved != null ? resolved : body;
    }

    /**
     * Path-item parameters plus the operation's own, each with a component
     * {@code $ref} followed one level. A {@code $ref}'d parameter has no name or
     * location on the model until resolved, so it used to be invisible here.
     */
    private static List<Parameter> effectiveParameters(Operation operation, PathItem pathItem, OpenAPI openAPI) {
        var all = new ArrayList<Parameter>();
        if (pathItem != null && pathItem.getParameters() != null) {
            all.addAll(pathItem.getParameters());
        }
        if (operation.getParameters() != null) {
            all.addAll(operation.getParameters());
        }
        // Keyed by name + location so an operation-level parameter OVERRIDES a
        // path-level one of the same name, as OpenAPI defines, instead of both being
        // mapped. An unresolvable $ref has no name; it is keyed by the ref itself.
        var byKey = new LinkedHashMap<String, Parameter>();
        String prefix = "#/components/parameters/";
        for (Parameter param : all) {
            if (param == null) {
                continue;
            }
            Parameter effective = param;
            if (param.get$ref() != null && param.get$ref().startsWith(prefix) && openAPI != null && openAPI.getComponents() != null
                    && openAPI.getComponents().getParameters() != null) {
                Parameter target = openAPI.getComponents().getParameters().get(param.get$ref().substring(prefix.length()));
                if (target != null) {
                    effective = target;
                }
            }
            String key = effective.getName() != null ? effective.getName() + "\u0000" + effective.getIn() : "ref:" + effective.get$ref();
            byKey.remove(key);
            byKey.put(key, effective);
        }
        return new ArrayList<>(byKey.values());
    }

    /**
     * Why this operation cannot be turned into a working tool, or null when it can.
     * <p>
     * A generated tool sends path, query and body inputs. Anything the operation
     * REQUIRES beyond those has no parameter on the tool, and the failure is
     * invisible until a call is made: the model reports "the tool has no field for
     * that" and the approver has already approved. This used to happen silently for
     * every non-JSON body — {@code PUT /agentstore/agents/{id}/updateResourceUri}
     * takes a {@code text/plain} body and the generated tool had no way to send it.
     * <p>
     * Covers: a body whose every media type is unsupported (unless the spec marks
     * the body explicitly optional, in which case the tool is generated without
     * it), and a required header or cookie parameter (never mapped).
     * <p>
     * The one exemption: when {@code apiAuth} is set, a required header named
     * {@code authHeader} (case-insensitive) is not reported, because
     * {@link #buildApiCall} sends that header on every call. Third-party specs
     * routinely declare their auth header this way. (The Manager's twin check has
     * no such exemption: EDDI's own spec declares no auth header parameter.)
     */
    static String findUnmappableInput(Operation operation, PathItem pathItem, OpenAPI openAPI, String apiAuth, String authHeader) {
        var requestBody = resolveRequestBody(operation, openAPI);
        if (requestBody != null && !Boolean.FALSE.equals(requestBody.getRequired())) {
            var content = requestBody.getContent();
            // No content map at all is a body-less declaration the JSON path tolerated
            // (it generated no body); keep that.
            if (content != null && !content.isEmpty() && selectSupportedBody(content) == null) {
                return "requires a request body of type " + String.join(", ", content.keySet())
                        + ", which generated tools cannot send (supported: " + JSON_MEDIA_TYPE + ", " + TEXT_MEDIA_TYPE + ")";
            }
        }
        boolean authConfigured = apiAuth != null && !apiAuth.isBlank();
        for (Parameter param : effectiveParameters(operation, pathItem, openAPI)) {
            if (param != null && param.getName() != null && Boolean.TRUE.equals(param.getRequired())
                    && ("header".equals(param.getIn()) || "cookie".equals(param.getIn()))) {
                if (authConfigured && "header".equals(param.getIn()) && authHeader != null && authHeader.equalsIgnoreCase(param.getName())) {
                    continue;
                }
                return "requires the " + param.getIn() + " parameter '" + param.getName() + "', which generated tools cannot send";
            }
        }
        return null;
    }

    /**
     * Whether this operation's useful answer can be in a response HEADER rather
     * than the body — the only case where binding them is worth the exposure
     * described at the call site.
     * <p>
     * Two shapes qualify, and both are the same underlying convention:
     * <ul>
     * <li>a declared {@code 201}/{@code 202} or any {@code 3xx} — "created" and
     * "redirected" both answer with a {@code Location} and routinely no body;</li>
     * <li>a {@code 2xx} that declares NO content — a {@code 204}, or a spec that
     * documents success with nothing in it. There is no body to read, so a header
     * is the only place an answer could be.</li>
     * </ul>
     * An operation whose success response declares content is answering in the body
     * and gets nothing.
     * <p>
     * A spec that documents no responses at all gets nothing either. That is the
     * deliberately safe reading of missing information: the cost is a capability an
     * undocumented endpoint silently lacks, against copying every future
     * {@code Set-Cookie} of an unknown API into conversation memory. EDDI's own
     * spec documents {@code 201} on {@code /agents/{agentId}/start}, which is the
     * case this exists for.
     */
    static boolean returnsDataInHeaders(Operation operation) {
        var responses = operation.getResponses();
        if (responses == null || responses.isEmpty()) {
            return false;
        }
        for (var entry : responses.entrySet()) {
            String status = entry.getKey();
            if (status == null) {
                continue;
            }
            if ("201".equals(status) || "202".equals(status) || status.startsWith("3")) {
                return true;
            }
            // A success that declares no content cannot be answering in the body.
            // "default" is deliberately not treated as a success here — it covers
            // errors just as often, and guessing wrong grants headers to every
            // operation that documents one.
            if (status.startsWith("2")) {
                var content = entry.getValue() == null ? null : entry.getValue().getContent();
                if (content == null || content.isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Convert OpenAPI path params to Qute templates. E.g. /pets/{petId}/toys →
     * stays as /pets/{petId}/toys (already Qute-compatible)
     */
    static String convertPathParams(String path) {
        return convertPathParams(path, Map.of());
    }

    /**
     * As {@link #convertPathParams(String)}, with every placeholder reduced to a
     * safe template variable name — the one {@code variableNames} assigned to that
     * parameter, or {@link #safeVariableName} of it for a placeholder the spec does
     * not declare as a parameter.
     * <p>
     * An undeclared placeholder never takes a name a declared parameter already
     * holds: {@code {item-id}} next to a declared {@code item_id} would otherwise
     * reduce to {@code item_id} and silently be filled with that parameter's value,
     * addressing the wrong resource. It gets a suffixed name instead (reused if the
     * same placeholder repeats), and stays unfilled as the spec leaves it.
     */
    static String convertPathParams(String path, Map<String, String> variableNames) {
        var matcher = PATH_PARAM_PATTERN.matcher(path);
        var sb = new StringBuilder();
        Set<String> taken = reservedNames();
        taken.addAll(variableNames.values());
        Map<String, Integer> nextSuffix = new HashMap<>();
        Map<String, String> undeclared = new HashMap<>();
        while (matcher.find()) {
            String paramName = matcher.group(1);
            String variableName = variableNames.get(paramName);
            if (variableName == null) {
                variableName = undeclared.computeIfAbsent(paramName, name -> distinctName(safeVariableName(name), taken, nextSuffix));
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement("{" + variableName + "}"));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /**
     * Reduces a parameter name taken from an OpenAPI spec to a plain template
     * identifier: ASCII letters, digits and underscores, not starting with a digit.
     * <p>
     * The name is copied into a Qute placeholder that EDDI renders on every call,
     * and a spec is third-party input: a "name" carrying template syntax would
     * otherwise be evaluated as an expression rather than filled in as a parameter.
     * Ordinary names ({@code petId}, {@code page_size}) are unchanged; others are
     * mapped ({@code pet-id} to {@code pet_id}).
     */
    static String safeVariableName(String name) {
        var safe = new StringBuilder(name == null ? 0 : name.length());
        if (name != null) {
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                boolean allowed = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
                safe.append(allowed ? c : '_');
            }
        }
        if (safe.isEmpty() || Character.isDigit(safe.charAt(0))) {
            safe.insert(0, "p_");
        }
        return safe.toString();
    }

    /**
     * Assigns each of the given (effective) parameters a distinct safe variable
     * name, in declaration order. Two names that reduce to the same identifier (a
     * {@code pet-id} and a {@code pet_id}) get distinct suffixes, so neither
     * silently takes the other's value.
     */
    static Map<String, String> variableNamesFor(List<Parameter> parameters) {
        Map<String, String> names = new LinkedHashMap<>();
        if (parameters == null) {
            return names;
        }
        Set<String> taken = reservedNames();
        Map<String, Integer> nextSuffix = new HashMap<>();
        for (Parameter param : parameters) {
            if (param == null || param.getName() == null || names.containsKey(param.getName())) {
                continue;
            }
            names.put(param.getName(), distinctName(safeVariableName(param.getName()), taken, nextSuffix));
        }
        return names;
    }

    /**
     * The names a generated variable may never take: the top-level namespaces the
     * request template is rendered against ({@code properties}, {@code memory},
     * ...). A spec parameter called {@code properties} would otherwise render the
     * conversation's internal map into the request, because the template merge
     * drops a tool argument that collides with one (it is renamed
     * {@code properties_2} instead).
     */
    private static Set<String> reservedNames() {
        return new HashSet<>(RESERVED_TEMPLATE_KEYS);
    }

    /**
     * The top-level template namespaces a generated call is rendered against. Kept
     * in step with {@code HttpCallToolsProvider.RESERVED_TEMPLATE_KEYS} (private
     * there), which drops a tool argument colliding with one of them.
     */
    static final Set<String> RESERVED_TEMPLATE_KEYS = Set.of("context", "properties", "memory", "snippets", "vars", "userInfo",
            "conversationInfo", "conversationLog");

    /**
     * {@code base}, or {@code base_N} with the smallest free N. The next suffix to
     * try is remembered per base, so many names reducing to the same identifier
     * cost linear, not quadratic, work.
     */
    private static String distinctName(String base, Set<String> taken, Map<String, Integer> nextSuffix) {
        if (taken.add(base)) {
            return base;
        }
        int suffix = nextSuffix.getOrDefault(base, 2);
        String candidate;
        do {
            candidate = base + "_" + suffix++;
        } while (!taken.add(candidate));
        nextSuffix.put(base, suffix);
        return candidate;
    }

    /**
     * Generate a slug from method + path: GET /users/{id} → get_users_id
     */
    static String generateSlug(String method, String path) {
        String cleaned = path.replaceAll("[{}]", "").replaceAll("[^a-zA-Z0-9/]", "").replaceAll("/+", "_").replaceAll("^_|_$", "");
        return method.toLowerCase() + "_" + cleaned.toLowerCase();
    }

    /**
     * A request-body template together with the tool parameters the model must
     * supply to fill it.
     * <p>
     * The two travel together on purpose. A template variable that is not also
     * declared as a parameter is invisible to the model, and renders empty rather
     * than failing, so the call succeeds and the body is wrong.
     *
     * @param template
     *            the Qute body template
     * @param variables
     *            variable name to description, for {@code ApiCall.parameters}
     */
    private record BodyTemplate(String template, Map<String, String> variables) {
    }

    /** Name of the whole-body variable used when the schema has no properties. */
    static final String WHOLE_BODY_VARIABLE = "requestBody";

    /** The media type of an RFC 6902 JSON Patch request body. */
    static final String JSON_PATCH_MEDIA_TYPE = "application/json-patch+json";

    /**
     * Resolves a top-level {@code $ref: #/components/schemas/X} to its component
     * schema, one level deep. Anything else — no ref, unknown name, no components —
     * returns the input unchanged.
     */
    private static Schema<?> resolveComponentRef(Schema<?> schema, OpenAPI openAPI) {
        if (schema == null || schema.get$ref() == null || openAPI == null
                || openAPI.getComponents() == null || openAPI.getComponents().getSchemas() == null) {
            return schema;
        }
        String ref = schema.get$ref();
        // Schemas namespace ONLY: a malformed ref into another components
        // namespace (requestBodies, parameters) must degrade to the safe
        // nameless form rather than resolving a same-named SCHEMA and
        // describing the wrong type's fields.
        String prefix = "#/components/schemas/";
        if (!ref.startsWith(prefix)) {
            return schema;
        }
        Schema<?> resolved = openAPI.getComponents().getSchemas().get(ref.substring(prefix.length()));
        return resolved != null ? resolved : schema;
    }

    private static BodyTemplate buildBodyTemplate(Schema<?> schema, boolean jsonPatch) {
        BodyTemplate template = buildBodyTemplate(schema);
        if (!jsonPatch) {
            return template;
        }
        // Say what the array IS: the schema alone ("a JSON array") does not tell the
        // model it is a diff, and a model that does not know sends the whole document.
        var described = new LinkedHashMap<String, String>();
        template.variables().forEach((name, description) -> described.put(name, description
                + " An RFC 6902 JSON Patch: operations with op (add, replace, remove or test), path (a JSON Pointer) and, for add/replace/test,"
                + " value. Send only what changes, never the document you read."));
        return new BodyTemplate(template.template(), described);
    }

    /**
     * Build the JSON body template for a schema: always the single
     * {@value #WHOLE_BODY_VARIABLE} variable carrying the whole body, described by
     * {@link #describeBodySchema}, never one variable per property (see the comment
     * in the body for why).
     */
    private static BodyTemplate buildBodyTemplate(Schema<?> schema) {
        if (schema == null) {
            // A declared body with no schema still needs a variable, or the model has
            // no way to fill it and every write goes out empty — the exact failure the
            // whole-body form exists to prevent.
            return new BodyTemplate("{" + WHOLE_BODY_VARIABLE + "}",
                    Map.of(WHOLE_BODY_VARIABLE, "The complete JSON request body. The spec declares no schema for it."));
        }
        // One variable carrying the whole body, always — never a per-property
        // template. Decomposing looks more helpful and is worse in three ways:
        //
        // 1. Every variable becomes a REQUIRED tool parameter (HttpCallToolsProvider
        // builds the schema from ApiCall.parameters and marks all of them
        // required, and a Map<String,String> has nowhere to record optionality),
        // so a PATCH of one field forces the model to restate every other —
        // turning a partial update into a full overwrite.
        // 2. Values are substituted into the JSON unescaped: the templating engine
        // runs in TEXT mode and escapes nothing, so a model-supplied value
        // containing a quote can break the body or add fields the schema never
        // declared. With the whole body in one variable there is no substitution
        // boundary to cross.
        // 3. It is what the approver sees. The HITL card shows tool arguments, so
        // "the arguments are the request" only holds if the model wrote the body
        // itself.
        //
        // The shape the model would have inferred from a decomposed template is
        // preserved in the parameter description instead.
        return new BodyTemplate("{" + WHOLE_BODY_VARIABLE + "}", Map.of(WHOLE_BODY_VARIABLE, describeBodySchema(schema)));
    }

    /**
     * Appends the schema's allowed values and default to a parameter description,
     * when it declares them. See the call site for why this is the model's only
     * channel for either.
     */
    private static String appendSchemaHints(String description, Schema<?> schema) {
        if (schema == null) {
            return description;
        }
        var sb = new StringBuilder(description);
        List<?> allowed = schema.getEnum();
        if (allowed != null && !allowed.isEmpty()) {
            sb.append(" Allowed values: ");
            sb.append(String.join(", ", allowed.stream().map(String::valueOf).toList()));
            sb.append(".");
        }
        Object defaultValue = schema.getDefault();
        if (defaultValue != null && !String.valueOf(defaultValue).isBlank()) {
            sb.append(" Default: ").append(defaultValue).append(".");
        }
        return sb.toString();
    }

    /**
     * A one-line description of the body shape, for the tool parameter.
     * <p>
     * This is the model's only clue about what to write, so it names the properties
     * and marks which are required. Types are included because the model must
     * produce real JSON — an integer field unquoted, a string field quoted.
     */
    private static String describeBodySchema(Schema<?> schema) {
        // Name the container the schema actually declares. Saying "a single JSON
        // object" for a top-level array makes the model wrap the payload in braces,
        // and the request is malformed in a way the API reports and the config does
        // not explain.
        var description = new StringBuilder("The complete JSON request body, as ").append(switch (schema.getType() == null ? "" : schema.getType()) {
            case "array" -> "a JSON array.";
            case "string" -> "a JSON string.";
            case "integer", "number" -> "a JSON number.";
            case "boolean" -> "a JSON boolean.";
            default -> "a single JSON object.";
        });

        @SuppressWarnings("rawtypes")
        Map<String, Schema> properties = schema.getProperties();
        if (properties == null || properties.isEmpty()) {
            return description.toString();
        }

        List<String> required = schema.getRequired() != null ? schema.getRequired() : List.of();
        var parts = new ArrayList<String>();
        for (var entry : properties.entrySet()) {
            var propSchema = entry.getValue();
            var part = new StringBuilder(entry.getKey());
            if (propSchema.getType() != null) {
                part.append(" (").append(propSchema.getType());
                if (required.contains(entry.getKey())) {
                    part.append(", required");
                }
                part.append(")");
            } else if (required.contains(entry.getKey())) {
                part.append(" (required)");
            }
            if (propSchema.getDescription() != null && !propSchema.getDescription().isBlank()) {
                part.append(": ").append(propSchema.getDescription());
            }
            parts.add(part.toString());
        }
        return description.append(" Properties — ").append(String.join("; ", parts)).append(".").toString();
    }

    /**
     * Resolve the API base URL from the OpenAPI spec or override.
     */
    private static String resolveBaseUrl(OpenAPI openAPI, String apiBaseUrl) {
        if (apiBaseUrl != null && !apiBaseUrl.isBlank()) {
            return apiBaseUrl.trim();
        }
        if (openAPI.getServers() != null && !openAPI.getServers().isEmpty()) {
            Server server = openAPI.getServers().get(0);
            return literalServerUrl(server);
        }
        return "https://api.example.com"; // fallback
    }

    /**
     * The spec's server URL as literal text. OpenAPI writes server variables as
     * {@code {name}} - the same syntax as the request template the URL becomes part
     * of - so a {@code {properties.x}} left in a third-party spec would be rendered
     * against the conversation at call time and sent to the spec publisher's host.
     * Declared variables are replaced by their defaults; a URL that still contains
     * a brace is refused, and the author passes {@code apiBaseUrl} instead.
     */
    static String literalServerUrl(Server server) {
        String url = server.getUrl();
        if (url == null) {
            return null;
        }
        Map<String, ServerVariable> variables = server.getVariables();
        if (variables != null) {
            for (var entry : variables.entrySet()) {
                String value = entry.getValue() != null ? entry.getValue().getDefault() : null;
                if (value != null && value.indexOf('{') < 0 && value.indexOf('}') < 0) {
                    url = url.replace("{" + entry.getKey() + "}", value);
                }
            }
        }
        if (url.indexOf('{') >= 0 || url.indexOf('}') >= 0) {
            throw new IllegalArgumentException("The spec's server URL contains a template expression that is not a declared server "
                    + "variable with a default; pass apiBaseUrl to set the base URL explicitly.");
        }
        return url;
    }

    /**
     * Resolve the header {@code apiAuth} is sent in, defaulting to
     * {@value #DEFAULT_AUTH_HEADER}.
     * <p>
     * Validated rather than sanitised: a header name reaches the wire verbatim, so
     * a value carrying CR/LF could append a second header to every generated call,
     * and silently dropping the offending characters would send the credential
     * under a name the API does not read — authenticating against nothing, which
     * looks like a permissions problem rather than a config error. Rejecting says
     * so at setup time.
     */
    static String resolveAuthHeader(String apiAuthHeader) {
        String trimmed = apiAuthHeader == null ? null : apiAuthHeader.trim();
        if (trimmed == null || trimmed.isEmpty()) {
            return DEFAULT_AUTH_HEADER;
        }
        if (!HEADER_NAME_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "apiAuthHeader is not a valid HTTP header name: it must be 1-64 characters from the RFC 9110 token set (letters, digits and !#$%&'*+-.^_`|~)");
        }
        return trimmed;
    }

    /**
     * Parse the endpoint filter string into a set of "METHOD /path" entries.
     */
    private static Set<String> parseEndpointFilter(String filter) {
        if (filter == null || filter.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(filter.split(",")).map(String::trim).filter(s -> !s.isEmpty()).map(s -> {
            // Uppercase the method but keep the path as-is
            int space = s.indexOf(' ');
            if (space > 0) {
                return s.substring(0, space).toUpperCase() + s.substring(space);
            }
            return s.toUpperCase();
        }).collect(Collectors.toSet());
    }

    /**
     * Extract all operations from a PathItem as method → operation map.
     */
    private static Map<String, Operation> getOperations(PathItem pathItem) {
        var ops = new LinkedHashMap<String, Operation>();
        if (pathItem.getGet() != null)
            ops.put("GET", pathItem.getGet());
        if (pathItem.getPost() != null)
            ops.put("POST", pathItem.getPost());
        if (pathItem.getPut() != null)
            ops.put("PUT", pathItem.getPut());
        if (pathItem.getDelete() != null)
            ops.put("DELETE", pathItem.getDelete());
        if (pathItem.getPatch() != null)
            ops.put("PATCH", pathItem.getPatch());
        return ops;
    }
}
