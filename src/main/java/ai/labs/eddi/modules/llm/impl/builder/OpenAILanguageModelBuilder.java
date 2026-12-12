/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.builder;

import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiResponsesChatModel;
import dev.langchain4j.model.openai.OpenAiResponsesChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static ai.labs.eddi.modules.llm.impl.builder.ModelParameterValues.booleanOrNull;
import static ai.labs.eddi.modules.llm.impl.builder.ModelParameterValues.booleanValue;
import static ai.labs.eddi.modules.llm.impl.builder.ModelParameterValues.doubleValue;
import static ai.labs.eddi.modules.llm.impl.builder.ModelParameterValues.intMap;
import static ai.labs.eddi.modules.llm.impl.builder.ModelParameterValues.intValue;
import static ai.labs.eddi.modules.llm.impl.builder.ModelParameterValues.longValue;
import static ai.labs.eddi.modules.llm.impl.builder.ModelParameterValues.objectMap;
import static ai.labs.eddi.modules.llm.impl.builder.ModelParameterValues.stringList;
import static ai.labs.eddi.modules.llm.impl.builder.ModelParameterValues.stringMap;
import static ai.labs.eddi.modules.llm.impl.builder.ModelParameterValues.stringValue;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

/**
 * OpenAI, over Chat Completions or the Responses API, and (through
 * {@link OpenAiCompatibleLanguageModelBuilder}) every OpenAI-compatible
 * provider.
 * <p>
 * <b>Which API.</b> The {@code api} parameter picks the endpoint:
 * {@code chat-completions}, {@code responses}, or {@code auto} (the default).
 * {@code auto} uses the Responses API for the models OpenAI documents as
 * calling tools only there ({@link #RESPONSES_ONLY_TOOL_MODELS}), and only when
 * the endpoint is OpenAI's own; everything else stays on Chat Completions. Both
 * APIs go through the same bounded, SSRF-checked HTTP client. The Responses API
 * has no field for some Chat Completions settings
 * ({@link #RESPONSES_UNSUPPORTED}); those are left out of the request, with a
 * warning.
 * <p>
 * Parameters are read once into a {@link Settings}. The request-level ones
 * reach both clients as one set of request parameters
 * ({@link #requestParameters}); the few client options are applied to each
 * client builder, and {@code ProviderChatStreamingParityTest} fails when the
 * two clients disagree. Which of them a given <em>model</em> accepts is not
 * decided here: the reasoning families reject {@code temperature},
 * {@code topP}, the penalties and {@code maxTokens}, and
 * {@link ModelParameterCatalog} (consulted by {@code ChatModelRegistry} before
 * a builder runs) removes what the configured model would reject.
 */
@ApplicationScoped
public class OpenAILanguageModelBuilder implements ILanguageModelBuilder {

    /**
     * Applies {@code eddi.security.ssrf-protection.enabled} to the configured
     * endpoint. Field-injected; null in tests built with {@code new}, which then
     * validate as with protection off (metadata check only).
     */
    @Inject
    OutboundTargetPolicy targetPolicy;
    private static final Logger LOGGER = Logger.getLogger(OpenAILanguageModelBuilder.class);
    private static final String KEY_API_KEY = "apiKey";
    private static final String KEY_TEMPERATURE = "temperature";
    private static final String KEY_MODEL_NAME = "modelName";
    private static final String KEY_TIMEOUT = "timeout";
    private static final String KEY_LOG_REQUESTS = "logRequests";
    private static final String KEY_LOG_RESPONSES = "logResponses";
    private static final String KEY_RESPONSE_FORMAT = "responseFormat";
    private static final String KEY_BASE_URL = "baseUrl";
    private static final String KEY_MAX_TOKENS = "maxTokens";
    private static final String KEY_RETURN_THINKING = "returnThinking";
    private static final String KEY_SEND_THINKING = "sendThinking";
    static final String KEY_TOP_P = "topP";
    static final String KEY_FREQUENCY_PENALTY = "frequencyPenalty";
    static final String KEY_PRESENCE_PENALTY = "presencePenalty";
    static final String KEY_STOP_SEQUENCES = "stopSequences";
    static final String KEY_SEED = "seed";
    static final String KEY_LOGIT_BIAS = "logitBias";
    static final String KEY_MAX_COMPLETION_TOKENS = "maxCompletionTokens";
    static final String KEY_REASONING_EFFORT = "reasoningEffort";
    static final String KEY_VERBOSITY = "verbosity";
    static final String KEY_SERVICE_TIER = "serviceTier";
    static final String KEY_PARALLEL_TOOL_CALLS = "parallelToolCalls";
    static final String KEY_STRICT_TOOLS = "strictTools";
    static final String KEY_STRICT_JSON_SCHEMA = "strictJsonSchema";
    static final String KEY_STORE = "store";
    static final String KEY_METADATA = "metadata";
    static final String KEY_USER = "user";
    static final String KEY_SAFETY_IDENTIFIER = "safetyIdentifier";
    static final String KEY_ORGANIZATION_ID = "organizationId";
    static final String KEY_PROJECT_ID = "projectId";
    static final String KEY_PROMPT_CACHE_KEY = "promptCacheKey";
    static final String KEY_PROMPT_CACHE_RETENTION = "promptCacheRetention";
    static final String KEY_CUSTOM_HEADERS = "customHeaders";
    static final String KEY_CUSTOM_QUERY_PARAMS = "customQueryParams";
    static final String KEY_CUSTOM_PARAMETERS = "customParameters";
    static final String KEY_API = "api";
    private static final String TYPE_JSON = "json";
    static final String API_AUTO = "auto";
    static final String API_CHAT_COMPLETIONS = "chat-completions";
    static final String API_RESPONSES = "responses";
    private static final String OPENAI_HOST = "api.openai.com";
    static final String HEADER_OPENAI_PROJECT = "OpenAI-Project";
    /** Chat Completions' client defaults, kept when the Responses API is used. */
    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(60);

    /**
     * The models {@code api: auto} sends to the Responses API: those OpenAI's model
     * pages and function-calling guide say call tools only there (gpt-6-astra,
     * gpt-6.1-sol, gpt-6.1-terra), call them on Chat Completions only with
     * {@code reasoning_effort: none} (gpt-6-luna), or are not served on Chat
     * Completions at all (o1-pro, o3-pro). Dated snapshots match too. gpt-6.2-astra
     * and gpt-6.2-sol are not here: their pages list both APIs and function
     * calling, and say nothing that limits function tools to Responses (the
     * gpt-6.2-sol page points to Responses for its built-in tools). Whether their
     * function tools work on Chat Completions is not confirmed either way, and
     * {@code api: responses} moves them.
     */
    static final Pattern RESPONSES_ONLY_TOOL_MODELS = Pattern
            .compile("^(gpt-6-(astra|luna)|gpt-6\\.1-(sol|terra)|o1-pro|o3-pro)(-\\d{4}-\\d{2}-\\d{2})?$");

    /** The OpenAI reasoning families, which return encrypted reasoning items. */
    private static final Pattern REASONING_MODELS = Pattern.compile("^(o\\d|gpt-5|gpt-6)");
    static final String INCLUDE_ENCRYPTED_REASONING = "reasoning.encrypted_content";

    /** Settings the Responses API has no field for; never sent there. */
    static final List<String> RESPONSES_UNSUPPORTED = List.of(KEY_FREQUENCY_PENALTY, KEY_PRESENCE_PENALTY,
            KEY_STOP_SEQUENCES, KEY_SEED, KEY_LOGIT_BIAS, KEY_METADATA, KEY_USER, KEY_SEND_THINKING, KEY_CUSTOM_QUERY_PARAMS,
            KEY_CUSTOM_PARAMETERS);

    /** The two OpenAI APIs a model can be built for. */
    enum Api {
        CHAT_COMPLETIONS, RESPONSES
    }

    @Override
    public Set<String> recognisedParameters() {
        return Set.of(KEY_API_KEY, KEY_TEMPERATURE, KEY_MODEL_NAME, KEY_TIMEOUT, KEY_LOG_REQUESTS, KEY_LOG_RESPONSES,
                KEY_RESPONSE_FORMAT, KEY_BASE_URL, KEY_MAX_TOKENS, KEY_RETURN_THINKING, KEY_SEND_THINKING, KEY_TOP_P,
                KEY_FREQUENCY_PENALTY, KEY_PRESENCE_PENALTY, KEY_STOP_SEQUENCES, KEY_SEED, KEY_LOGIT_BIAS,
                KEY_MAX_COMPLETION_TOKENS, KEY_REASONING_EFFORT, KEY_VERBOSITY, KEY_SERVICE_TIER,
                KEY_PARALLEL_TOOL_CALLS, KEY_STRICT_TOOLS, KEY_STRICT_JSON_SCHEMA, KEY_STORE, KEY_METADATA, KEY_USER,
                KEY_SAFETY_IDENTIFIER, KEY_ORGANIZATION_ID, KEY_PROJECT_ID, KEY_PROMPT_CACHE_KEY,
                KEY_PROMPT_CACHE_RETENTION, KEY_CUSTOM_HEADERS, KEY_CUSTOM_QUERY_PARAMS, KEY_CUSTOM_PARAMETERS, KEY_API);
    }

    /**
     * The API a model is built for. An explicit {@code chat-completions} or
     * {@code responses} wins; {@code auto}, unset or an unknown value picks the
     * Responses API only for {@link #RESPONSES_ONLY_TOOL_MODELS} on OpenAI's own
     * endpoint (no {@code baseUrl}, or one on {@code api.openai.com}), because an
     * OpenAI-compatible provider need not serve {@code /responses} at all.
     */
    static Api resolveApi(String configured, String modelName, String baseUrl) {
        String api = configured == null ? API_AUTO : configured.trim().toLowerCase(Locale.ROOT);
        switch (api) {
            case API_CHAT_COMPLETIONS :
                return Api.CHAT_COMPLETIONS;
            case API_RESPONSES :
                return Api.RESPONSES;
            case API_AUTO, "" :
                break;
            default :
                LOGGER.warnf("Unknown OpenAI api '%s'; expected auto, chat-completions or responses. Using auto.", configured);
        }
        if (modelName == null || !isOpenAiEndpoint(baseUrl)) {
            return Api.CHAT_COMPLETIONS;
        }
        return RESPONSES_ONLY_TOOL_MODELS.matcher(modelName.trim().toLowerCase(Locale.ROOT)).matches()
                ? Api.RESPONSES
                : Api.CHAT_COMPLETIONS;
    }

    private static boolean isOpenAiEndpoint(String baseUrl) {
        if (baseUrl == null) {
            return true;
        }
        try {
            String host = URI.create(baseUrl.trim()).getHost();
            return OPENAI_HOST.equalsIgnoreCase(host);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** langchain4j's endpoint when no {@code baseUrl} is configured. */
    static final String DEFAULT_ENDPOINT = "https://api.openai.com/v1";

    /**
     * {@code customQueryParams} included: some OpenAI-compatible gateways
     * authenticate with a query key ({@code ?api-key=…}), and refusing a reference
     * there would leave a plaintext key in the configuration as the only option. A
     * provider error that echoes it is scrubbed by value (see
     * {@code ResolvedCredentials}), and the task-error and fallback digests strip
     * URLs.
     */
    @Override
    public Set<String> secretParameters() {
        return Set.of(KEY_API_KEY, KEY_CUSTOM_HEADERS, KEY_CUSTOM_QUERY_PARAMS);
    }

    @Override
    public String defaultEndpoint(Map<String, String> parameters) {
        return ILanguageModelBuilder.unlessSet(parameters, KEY_BASE_URL, DEFAULT_ENDPOINT);
    }

    /**
     * Every setting the builders read. Absent or unusable values are {@code null}
     * so the provider's own default stays in place.
     */
    private record Settings(String baseUrl, String apiKey, String modelName, Long timeoutMs, Double temperature, Double topP,
            Double frequencyPenalty, Double presencePenalty, Integer maxTokens, Integer maxCompletionTokens, List<String> stop,
            Integer seed, Map<String, Integer> logitBias, String reasoningEffort, String serviceTier,
            Boolean parallelToolCalls, Boolean strictTools, Boolean strictJsonSchema, Boolean store, Map<String, String> metadata,
            String user, String organizationId, String projectId, String promptCacheKey, Boolean logRequests, Boolean logResponses,
            boolean jsonObject, boolean returnThinking, boolean sendThinking, Map<String, String> customHeaders,
            Map<String, String> customQueryParams, Map<String, Object> customParameters, Api api, String verbosity,
            String safetyIdentifier, String promptCacheRetention, List<String> responsesUnsupported) {
    }

    private static Settings read(Map<String, String> p, Map<String, Object> providerCustomParameters, OutboundTargetPolicy targetPolicy) {
        String baseUrl = null;
        if (!isNullOrEmpty(p.get(KEY_BASE_URL))) {
            // Never the cloud instance-metadata service; with
            // eddi.security.ssrf-protection.enabled no private address either.
            targetPolicy.validateUrl(p.get(KEY_BASE_URL));
            baseUrl = p.get(KEY_BASE_URL);
        }

        // Body fields langchain4j has no setter for travel as custom parameters:
        // the provider's own first, then these, then the user's customParameters,
        // which win.
        Map<String, Object> body = new LinkedHashMap<>();
        if (providerCustomParameters != null) {
            body.putAll(providerCustomParameters);
        }
        putIfPresent(body, "verbosity", stringValue(p, KEY_VERBOSITY));
        putIfPresent(body, "safety_identifier", stringValue(p, KEY_SAFETY_IDENTIFIER));
        putIfPresent(body, "prompt_cache_retention", stringValue(p, KEY_PROMPT_CACHE_RETENTION));
        Map<String, Object> userBody = objectMap(p, KEY_CUSTOM_PARAMETERS);
        if (userBody != null) {
            body = ModelParameterValues.deepMerge(body, userBody);
        }

        String modelName = isNullOrEmpty(p.get(KEY_MODEL_NAME)) ? null : p.get(KEY_MODEL_NAME);
        Api api = resolveApi(p.get(KEY_API), modelName, baseUrl);

        return new Settings(baseUrl, isNullOrEmpty(p.get(KEY_API_KEY)) ? null : p.get(KEY_API_KEY), modelName,
                longValue(p, KEY_TIMEOUT),
                doubleValue(p, KEY_TEMPERATURE), doubleValue(p, KEY_TOP_P), doubleValue(p, KEY_FREQUENCY_PENALTY),
                doubleValue(p, KEY_PRESENCE_PENALTY), intValue(p, KEY_MAX_TOKENS), intValue(p, KEY_MAX_COMPLETION_TOKENS),
                stringList(p, KEY_STOP_SEQUENCES), intValue(p, KEY_SEED), intMap(p, KEY_LOGIT_BIAS),
                stringValue(p, KEY_REASONING_EFFORT), stringValue(p, KEY_SERVICE_TIER),
                booleanOrNull(p, KEY_PARALLEL_TOOL_CALLS), booleanOrNull(p, KEY_STRICT_TOOLS), booleanOrNull(p, KEY_STRICT_JSON_SCHEMA),
                booleanOrNull(p, KEY_STORE), stringMap(p, KEY_METADATA), stringValue(p, KEY_USER), stringValue(p, KEY_ORGANIZATION_ID),
                stringValue(p, KEY_PROJECT_ID), stringValue(p, KEY_PROMPT_CACHE_KEY), booleanOrNull(p, KEY_LOG_REQUESTS),
                booleanOrNull(p, KEY_LOG_RESPONSES), TYPE_JSON.equalsIgnoreCase(p.get(KEY_RESPONSE_FORMAT)),
                booleanValue(p, KEY_RETURN_THINKING, false), booleanValue(p, KEY_SEND_THINKING, false),
                stringMap(p, KEY_CUSTOM_HEADERS), stringMap(p, KEY_CUSTOM_QUERY_PARAMS), body.isEmpty() ? null : body, api,
                stringValue(p, KEY_VERBOSITY), stringValue(p, KEY_SAFETY_IDENTIFIER), stringValue(p, KEY_PROMPT_CACHE_RETENTION),
                api == Api.RESPONSES ? responsesUnsupported(p, providerCustomParameters) : List.of());
    }

    /**
     * What a Responses request leaves out of the configured settings: those with no
     * Responses field, and any body field passed as a custom parameter (the
     * provider's own or the user's), since the Responses client takes no free-form
     * body.
     */
    static List<String> responsesUnsupported(Map<String, String> p, Map<String, Object> providerCustomParameters) {
        List<String> dropped = new ArrayList<>();
        for (String key : RESPONSES_UNSUPPORTED) {
            boolean set = KEY_SEND_THINKING.equals(key) ? booleanValue(p, key, false) : !isNullOrEmpty(p.get(key));
            if (set) {
                dropped.add(key);
            }
        }
        if (providerCustomParameters != null && !providerCustomParameters.isEmpty() && !dropped.contains(KEY_CUSTOM_PARAMETERS)) {
            dropped.add(KEY_CUSTOM_PARAMETERS);
        }
        return List.copyOf(dropped);
    }

    private static void putIfPresent(Map<String, Object> body, String field, String value) {
        if (value != null) {
            body.put(field, value);
        }
    }

    /**
     * The request-level settings as langchain4j's request parameters, handed to the
     * synchronous and the streaming client alike: every request starts from them. A
     * {@code null} leaves the provider default. What stays on the client builders
     * is not part of a request (endpoint, credentials, timeout, logging, headers,
     * the thinking switches), {@code strictTools} and {@code strictJsonSchema}, and
     * the {@code json_object} response format, whose OpenAI wire name the request
     * parameters do not carry.
     */
    private static OpenAiChatRequestParameters requestParameters(Settings s) {
        return OpenAiChatRequestParameters.builder().modelName(s.modelName()).temperature(s.temperature()).topP(s.topP())
                .frequencyPenalty(s.frequencyPenalty()).presencePenalty(s.presencePenalty()).maxOutputTokens(s.maxTokens())
                .maxCompletionTokens(s.maxCompletionTokens()).stopSequences(s.stop()).seed(s.seed()).logitBias(s.logitBias())
                .reasoningEffort(s.reasoningEffort()).serviceTier(s.serviceTier()).parallelToolCalls(s.parallelToolCalls())
                .store(s.store()).metadata(s.metadata()).user(s.user()).promptCacheKey(s.promptCacheKey())
                .customParameters(s.customParameters()).build();
    }

    @Override
    public ChatModel build(Map<String, String> parameters) {
        return build(parameters, Map.of());
    }

    public ChatModel build(Map<String, String> parameters, Map<String, Object> customParameters) {
        return build(parameters, customParameters, BoundedJdkHttpClient.builder(targetPolicy));
    }

    /**
     * Seam for the unit tests: a fake {@link HttpClientBuilder} runs langchain4j's
     * real request mapping and shows what reaches the wire. Production goes through
     * {@link #build(Map, Map)}.
     */
    ChatModel build(Map<String, String> parameters, Map<String, Object> customParameters, HttpClientBuilder httpClientBuilder) {
        Settings s = read(parameters, customParameters, OutboundTargetPolicy.orPermissive(targetPolicy));
        if (s.api() == Api.RESPONSES) {
            return buildResponses(s, httpClientBuilder);
        }
        var b = OpenAiChatModel.builder().httpClientBuilder(httpClientBuilder).defaultRequestParameters(requestParameters(s));
        if (s.baseUrl() != null)
            b.baseUrl(s.baseUrl());
        if (s.apiKey() != null)
            b.apiKey(s.apiKey());
        if (s.organizationId() != null)
            b.organizationId(s.organizationId());
        if (s.projectId() != null)
            b.projectId(s.projectId());
        if (s.timeoutMs() != null)
            b.timeout(Duration.ofMillis(s.timeoutMs()));
        if (s.strictTools() != null)
            b.strictTools(s.strictTools());
        if (s.strictJsonSchema() != null)
            b.strictJsonSchema(s.strictJsonSchema());
        if (s.jsonObject())
            b.responseFormat("json_object");
        if (s.logRequests() != null)
            b.logRequests(s.logRequests());
        if (s.logResponses() != null)
            b.logResponses(s.logResponses());
        if (s.customHeaders() != null)
            b.customHeaders(s.customHeaders());
        if (s.customQueryParams() != null)
            b.customQueryParams(s.customQueryParams());
        b.returnThinking(s.returnThinking());
        b.sendThinking(s.sendThinking());
        // executeWithRetry is the single retry owner; library retries multiply it.
        b.maxRetries(NO_LIBRARY_RETRIES);
        return b.build();
    }

    @Override
    public StreamingChatModel buildStreaming(Map<String, String> parameters) {
        return buildStreaming(parameters, Map.of());
    }

    public StreamingChatModel buildStreaming(Map<String, String> parameters, Map<String, Object> customParameters) {
        return buildStreaming(parameters, customParameters, BoundedJdkHttpClient.builder(targetPolicy));
    }

    /** Streaming counterpart of {@link #build(Map, Map, HttpClientBuilder)}. */
    StreamingChatModel buildStreaming(Map<String, String> parameters, Map<String, Object> customParameters,
                                      HttpClientBuilder httpClientBuilder) {
        Settings s = read(parameters, customParameters, OutboundTargetPolicy.orPermissive(targetPolicy));
        if (s.api() == Api.RESPONSES) {
            return buildResponsesStreaming(s, httpClientBuilder);
        }
        var b = OpenAiStreamingChatModel.builder().httpClientBuilder(httpClientBuilder)
                .defaultRequestParameters(requestParameters(s));
        if (s.baseUrl() != null)
            b.baseUrl(s.baseUrl());
        if (s.apiKey() != null)
            b.apiKey(s.apiKey());
        if (s.organizationId() != null)
            b.organizationId(s.organizationId());
        if (s.projectId() != null)
            b.projectId(s.projectId());
        if (s.timeoutMs() != null)
            b.timeout(Duration.ofMillis(s.timeoutMs()));
        if (s.strictTools() != null)
            b.strictTools(s.strictTools());
        if (s.strictJsonSchema() != null)
            b.strictJsonSchema(s.strictJsonSchema());
        if (s.jsonObject())
            b.responseFormat("json_object");
        if (s.logRequests() != null)
            b.logRequests(s.logRequests());
        if (s.logResponses() != null)
            b.logResponses(s.logResponses());
        if (s.customHeaders() != null)
            b.customHeaders(s.customHeaders());
        if (s.customQueryParams() != null)
            b.customQueryParams(s.customQueryParams());
        b.returnThinking(s.returnThinking());
        b.sendThinking(s.sendThinking());
        return b.build();
    }

    // ==================== Responses API ====================

    /**
     * The request-level settings for the Responses API. {@code maxCompletionTokens}
     * (or, without it, {@code maxTokens}) becomes {@code max_output_tokens},
     * {@code verbosity} becomes {@code text.verbosity}, and {@code returnThinking}
     * asks for a reasoning summary, which is the reasoning the Responses API
     * returns. Settings without a Responses field are not set at all: the client
     * validates its default parameters and refuses them.
     */
    private static OpenAiResponsesChatRequestParameters responsesParameters(Settings s) {
        return OpenAiResponsesChatRequestParameters.builder().modelName(s.modelName()).temperature(s.temperature()).topP(s.topP())
                .maxOutputTokens(s.maxCompletionTokens() != null ? s.maxCompletionTokens() : s.maxTokens())
                .responseFormat(s.jsonObject() ? ResponseFormat.JSON : null).reasoningEffort(s.reasoningEffort())
                .reasoningSummary(s.returnThinking() ? "auto" : null).textVerbosity(s.verbosity()).serviceTier(s.serviceTier())
                .parallelToolCalls(s.parallelToolCalls()).store(Boolean.TRUE.equals(s.store())).strictTools(s.strictTools())
                .strictJsonSchema(s.strictJsonSchema()).safetyIdentifier(s.safetyIdentifier()).promptCacheKey(s.promptCacheKey())
                .promptCacheRetention(s.promptCacheRetention()).include(reasoningInclude(s)).build();
    }

    /**
     * {@code reasoning.encrypted_content} for a reasoning model, whether or not the
     * response is stored. The tool loop sends the message history back without a
     * {@code previous_response_id}, so a stored response is never continued;
     * without the encrypted item the reasoning behind a tool call is lost before
     * the next tool round. langchain4j keeps the encrypted item on the
     * {@code AiMessage} and returns it with the following request.
     */
    static List<String> reasoningInclude(String modelName) {
        if (modelName == null || !REASONING_MODELS.matcher(modelName.trim().toLowerCase(Locale.ROOT)).find()) {
            return null;
        }
        return List.of(INCLUDE_ENCRYPTED_REASONING);
    }

    private static List<String> reasoningInclude(Settings s) {
        return reasoningInclude(s.modelName());
    }

    /**
     * {@code projectId} travels as the {@code OpenAI-Project} header, which is what
     * the Chat Completions client sends for it; the Responses client has no setter.
     * The user's {@code customHeaders} win.
     */
    private static Map<String, String> responsesHeaders(Settings s) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (s.projectId() != null) {
            headers.put(HEADER_OPENAI_PROJECT, s.projectId());
        }
        if (s.customHeaders() != null) {
            headers.putAll(s.customHeaders());
        }
        return headers;
    }

    /**
     * The Responses client sets no timeout, so the configured one (or the Chat
     * Completions client's defaults) goes on the HTTP client itself.
     */
    private static HttpClientBuilder withTimeouts(HttpClientBuilder http, Long timeoutMs) {
        Duration timeout = timeoutMs == null ? null : Duration.ofMillis(timeoutMs);
        Duration connect = timeout != null ? timeout : http.connectTimeout();
        Duration read = timeout != null ? timeout : http.readTimeout();
        return http.connectTimeout(connect != null ? connect : DEFAULT_CONNECT_TIMEOUT)
                .readTimeout(read != null ? read : DEFAULT_READ_TIMEOUT);
    }

    private static void warnUnsupported(Settings s) {
        if (!s.responsesUnsupported().isEmpty()) {
            LOGGER.warnf("OpenAI model '%s' is built for the Responses API, which has no field for %s; "
                    + "these settings are not sent. Set api to chat-completions to keep them.", s.modelName(),
                    s.responsesUnsupported());
        }
    }

    // The Responses clients have no retry loop of their own, so executeWithRetry
    // stays the single retry owner without a maxRetries setting.
    private static ChatModel buildResponses(Settings s, HttpClientBuilder httpClientBuilder) {
        warnUnsupported(s);
        var b = OpenAiResponsesChatModel.builder().httpClientBuilder(withTimeouts(httpClientBuilder, s.timeoutMs()))
                .defaultRequestParameters(responsesParameters(s));
        if (s.baseUrl() != null)
            b.baseUrl(s.baseUrl().trim().replaceAll("/+$", ""));
        if (s.apiKey() != null)
            b.apiKey(s.apiKey());
        if (s.organizationId() != null)
            b.organizationId(s.organizationId());
        if (s.logRequests() != null)
            b.logRequests(s.logRequests());
        if (s.logResponses() != null)
            b.logResponses(s.logResponses());
        Map<String, String> headers = responsesHeaders(s);
        if (!headers.isEmpty())
            b.customHeaders(headers);
        return b.build();
    }

    private static StreamingChatModel buildResponsesStreaming(Settings s, HttpClientBuilder httpClientBuilder) {
        warnUnsupported(s);
        var b = OpenAiResponsesStreamingChatModel.builder().httpClientBuilder(withTimeouts(httpClientBuilder, s.timeoutMs()))
                .defaultRequestParameters(responsesParameters(s));
        if (s.baseUrl() != null)
            b.baseUrl(s.baseUrl().trim().replaceAll("/+$", ""));
        if (s.apiKey() != null)
            b.apiKey(s.apiKey());
        if (s.organizationId() != null)
            b.organizationId(s.organizationId());
        if (s.logRequests() != null)
            b.logRequests(s.logRequests());
        if (s.logResponses() != null)
            b.logResponses(s.logResponses());
        Map<String, String> headers = responsesHeaders(s);
        if (!headers.isEmpty())
            b.customHeaders(headers);
        return b.build();
    }
}
