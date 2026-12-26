/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.engine.lifecycle.ResourceUris;
import ai.labs.eddi.configs.apicalls.model.*;
import ai.labs.eddi.configs.workflows.model.ExtensionDescriptor;
import ai.labs.eddi.configs.workflows.model.ExtensionDescriptor.ConfigValue;
import ai.labs.eddi.configs.workflows.model.ExtensionDescriptor.FieldType;
import ai.labs.eddi.engine.lifecycle.ILifecycleTask;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.exceptions.WorkflowConfigurationException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.modules.llm.impl.HttpCallToolsProvider;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;
import static java.lang.String.format;

@ApplicationScoped
public class ApiCallsTask implements ILifecycleTask {
    public static final String ID = "ai.labs.httpcalls";
    public static final TaskId TASK_ID = new TaskId(ID);

    private static final String KEY_HTTP_CALLS = "httpCalls";

    /**
     * Action value that makes an api call match every action of a conversation
     * step.
     */
    static final String WILDCARD_ACTION = "*";

    private final IResourceClientLibrary resourceClientLibrary;
    private final IMemoryItemConverter memoryItemConverter;
    private final IApiCallExecutor httpCallExecutor;

    private static final Logger LOGGER = Logger.getLogger(ApiCallsTask.class);

    @Inject
    public ApiCallsTask(IResourceClientLibrary resourceClientLibrary, IMemoryItemConverter memoryItemConverter, IApiCallExecutor httpCallExecutor) {
        this.resourceClientLibrary = resourceClientLibrary;
        this.memoryItemConverter = memoryItemConverter;
        this.httpCallExecutor = httpCallExecutor;
    }

    @Override
    public TaskId getId() {
        return TASK_ID;
    }

    @Override
    public String getType() {
        return KEY_HTTP_CALLS;
    }

    @Override
    public void execute(IConversationMemory memory, Object component) throws LifecycleException {
        final var httpCallsConfig = (ApiCallsConfiguration) component;

        IWritableConversationStep currentStep = memory.getCurrentStep();
        IData<List<String>> latestData = currentStep.getLatestData(ACTIONS);
        if (latestData == null) {
            return;
        }

        Map<String, Object> templateDataObjects = memoryItemConverter.convert(memory);
        List<String> actions = latestData.getResult();

        // The tool ceiling of an email sender role (email plan v3 §9): a rule-driven
        // call is a tool call too, so a call the role does not name is not sent. Read
        // from the turn's bound principal, which carries the conversation's stored
        // ceiling, as ToolExecutionService reads it.
        Set<String> ceiling = TurnToolCeiling.current();
        for (var call : collectMatchingApiCalls(httpCallsConfig.getHttpCalls(), actions)) {
            if (!TurnToolCeiling.permits(ceiling, call.getName())) {
                LOGGER.warnf("Refused http call '%s' in conversation %s: the email sender role does not allow it",
                        sanitize(call.getName()), sanitize(memory.getConversationId()));
                continue;
            }
            if (refusedByEmailGate(memory, currentStep, call)) {
                continue;
            }
            var httpCallResult = httpCallExecutor.execute(call, memory, templateDataObjects, httpCallsConfig.getTargetServerUrl());
            // ApiCallExecutor stores response in conversation memory via prePostUtils.
            // We also merge into templateDataObjects so subsequent calls in this loop can
            // reference previous results.
            //
            // SUCCESSFUL results only. The result map doubles as the LLM tool
            // contract, which now populates "body"/"httpCode" on FAILURES too (the
            // model must be able to see a call failed) — but this pipeline's
            // cross-call template contract predates that and never included error
            // text: a failed call used to merge nothing. Without this guard, a
            // failed call's error body would overwrite a previous successful
            // call's {body} and a later call templating it would silently send
            // error text as its payload. Failure details remain available to
            // templates under the scoped keys the executor has always written
            // ({responseObjectName}Error / {responseObjectName}HttpCode).
            if (httpCallResult != null && !httpCallResult.isEmpty() && !isFailureResult(httpCallResult)) {
                templateDataObjects.putAll(httpCallResult);
            }
        }
    }

    /** Step datum listing the rule-driven calls the email approval gate refused. */
    static final String EMAIL_GATE_REFUSED_KEY = "httpCalls:emailGateRefused";

    /**
     * The email approval gate (email plan v3 §8.1) for a rule-driven call: a mail
     * turn whose target has an approval policy cannot pause here — there is no tool
     * loop to resume into — so a call its {@code readOnlyTools} do not name is
     * refused, never sent. Recorded on the step for the trace.
     */
    private static boolean refusedByEmailGate(IConversationMemory memory, IWritableConversationStep currentStep, ApiCall call) {
        var request = call.getRequest();
        // The path as the LLM loop addresses its http tools, so one readOnlyTools
        // pattern means the same endpoint for a rule-driven call and a tool call.
        var addresses = EmailApprovalGate.httpCallAddresses(call.getName(), request != null ? request.getMethod() : null,
                request != null && request.getPath() != null ? HttpCallToolsProvider.normalizeEndpointPath(request.getPath()) : null);
        if (!EmailApprovalGate.refusesRuleCall(memory, addresses)) {
            return false;
        }
        LOGGER.warnf("httpCall '%s' not executed: this turn was started by a mail and its target's approvalPolicy refuses rule-driven "
                + "calls that readOnlyTools does not name (conversation %s)", call.getName(), memory.getConversationId());
        List<String> refused = new ArrayList<>();
        IData<Object> previous = currentStep.getData(EMAIL_GATE_REFUSED_KEY);
        if (previous != null && previous.getResult() instanceof List<?> list) {
            list.forEach(entry -> refused.add(String.valueOf(entry)));
        }
        refused.add(call.getName() == null ? "httpcall" : call.getName());
        currentStep.storeData(new Data<>(EMAIL_GATE_REFUSED_KEY, refused));
        return true;
    }

    /**
     * Whether the executor's result map describes a FAILED call — a non-2xx
     * {@code httpCode}. A missing code is not failure: fire-and-forget returns an
     * empty map, and pre-contract results carried no code at all.
     */
    // Package-private for unit testing.
    static boolean isFailureResult(Map<String, Object> result) {
        return result.get("httpCode") instanceof Integer code && (code < 200 || code >= 300);
    }

    /**
     * Collect every configured api call that matches at least one action of the
     * current conversation step.
     * <p>
     * The result is the <b>union</b> across all actions, deduplicated: a call that
     * matches several actions — in particular a {@value #WILDCARD_ACTION} call,
     * which matches all of them — is executed exactly <b>once per conversation
     * step</b>. Executing it once per action would repeat non-idempotent requests
     * (POSTs) as often as the step happens to carry actions.
     * <p>
     * Order follows the actions of the step and, within one action, the
     * configuration order — the order in which the calls would first have been
     * triggered.
     */
    // Package-private for unit testing.
    static Collection<ApiCall> collectMatchingApiCalls(List<ApiCall> httpCalls, List<String> actions) {
        if (isNullOrEmpty(httpCalls) || isNullOrEmpty(actions)) {
            return List.of();
        }

        // Insertion-ordered and identity-based (ApiCall does not override equals).
        Collection<ApiCall> matchingCalls = new LinkedHashSet<>();
        for (String action : actions) {
            for (ApiCall httpCall : httpCalls) {
                List<String> httpCallActions = httpCall.getActions();
                if (httpCallActions != null && (httpCallActions.contains(action) || httpCallActions.contains(WILDCARD_ACTION))) {
                    matchingCalls.add(httpCall);
                }
            }
        }

        return matchingCalls;
    }

    @Override
    public Object configure(Map<String, Object> configuration, Map<String, Object> extensions) throws WorkflowConfigurationException {

        Object uriObj = configuration.get("uri");
        if (!isNullOrEmpty(uriObj)) {
            URI uri = ResourceUris.require(uriObj, ID);

            try {
                ApiCallsConfiguration httpCallsConfig = resourceClientLibrary.getResource(uri, ApiCallsConfiguration.class);

                String targetServerUrl = httpCallsConfig.getTargetServerUrl();
                if (isNullOrEmpty(targetServerUrl)) {
                    String message = format("Property \"targetServerUrl\" in ApiCalls cannot be null or empty! (uri:%s)", uriObj);
                    throw new ServiceException(message);
                }
                if (targetServerUrl.endsWith("/")) {
                    targetServerUrl = targetServerUrl.substring(0, targetServerUrl.length() - 1);
                }
                httpCallsConfig.setTargetServerUrl(targetServerUrl);
                rejectRefusedTargets(httpCallsConfig, uriObj);
                warnAboutUnescapedJsonValues(httpCallsConfig, uriObj);
                return httpCallsConfig;
            } catch (ServiceException e) {
                LOGGER.error(e.getLocalizedMessage(), e);
                throw new WorkflowConfigurationException(e.getMessage(), e);
            }
        }

        throw new WorkflowConfigurationException("No resource URI has been defined! [ApiCallsConfiguration]");
    }

    /**
     * Fails the deployment when a target would be refused on every call, instead of
     * letting the first turn that reaches it fail: a host that is a template the
     * deployment would not validate
     * ({@link IApiCallExecutor#rejectTemplatedAuthority}), or a literal host the
     * SSRF check refuses ({@link IApiCallExecutor#rejectRefusedLiteralTarget}).
     * Both the {@code targetServerUrl} and every absolute {@code request.path} are
     * checked; a relative path inherits the server URL's host.
     */
    private void rejectRefusedTargets(ApiCallsConfiguration httpCallsConfig, Object uriObj) throws WorkflowConfigurationException {
        try {
            rejectRefusedTarget(httpCallsConfig.getTargetServerUrl());
            if (httpCallsConfig.getHttpCalls() != null) {
                for (ApiCall call : httpCallsConfig.getHttpCalls()) {
                    String path = call.getRequest() != null ? call.getRequest().getPath() : null;
                    if (path != null && path.trim().startsWith("http")) {
                        rejectRefusedTarget(path.trim());
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            throw new WorkflowConfigurationException(e.getMessage() + " (uri:" + uriObj + ")", e);
        }
    }

    private void rejectRefusedTarget(String target) {
        httpCallExecutor.rejectTemplatedAuthority(target);
        httpCallExecutor.rejectRefusedLiteralTarget(target);
    }

    /**
     * Warns, once per deployment, about a JSON body that splices a template
     * expression into a string literal ({@code "text": "{memory.current.input}"}).
     * A request body is a template whose values are substituted as they are: a
     * runtime value containing {@code ","admin":true,"x":"} rewrites the JSON
     * around it (security review 2026-10-17, L16). The safe form is {@code "text":
     * {json:serialize(memory.current.input)}} — no quotes of its own, because
     * {@code json:serialize} adds them. Only a warning: plenty of values spliced
     * this way are numbers or ids that cannot carry a quote, and refusing every
     * such config would break working agents.
     */
    static void warnAboutUnescapedJsonValues(ApiCallsConfiguration httpCallsConfig, Object uriObj) {
        if (httpCallsConfig.getHttpCalls() == null) {
            return;
        }
        for (ApiCall call : httpCallsConfig.getHttpCalls()) {
            Request request = call.getRequest();
            if (request == null || request.getBody() == null) {
                continue;
            }
            // By the header as well: a Content-Type among the headers is what the wire
            // carries, whatever contentType says (or leaves empty).
            boolean jsonByContentType = request.getContentType() != null
                    && request.getContentType().toLowerCase(Locale.ROOT).contains("json");
            if (!jsonByContentType && !ToolArgumentBodyEscaper.sendsJsonBody(request)) {
                List<String> unguarded = unguardedArguments(call);
                if (!unguarded.isEmpty()) {
                    LOGGER.warnf("httpCall '%s' (uri:%s), called as an LLM tool: the body has content type '%s', for which EDDI knows no "
                            + "escaping, so %s goes out exactly as the model wrote it and can change the text around it. Use a JSON, form or "
                            + "XML content type if the receiver accepts one, or limit the argument with an argumentSchema (see "
                            + "docs/httpcalls.md).", call.getName(), uriObj, request.getContentType(), String.join(", ", unguarded));
                }
                warnAboutEncodedArguments(call, uriObj);
                continue;
            }
            List<String> spliced = unescapedSplices(call);
            if (!spliced.isEmpty()) {
                String rulePath = escapesArguments(call) && runsOnRuleActions(call)
                        ? " The call also runs on rule actions, where tool-argument escaping does not apply."
                        : "";
                LOGGER.warnf("httpCall '%s' (uri:%s) splices %s into a JSON string literal of its body without escaping. A value "
                        + "containing a quote changes the JSON structure; write {json:serialize(...)} in place of the quoted "
                        + "expression instead (see docs/httpcalls.md).%s", call.getName(), uriObj, String.join(", ", spliced), rulePath);
            }
            List<String> rawAliases = rawAliasFindings(call);
            if (!rawAliases.isEmpty()) {
                LOGGER.warnf("httpCall '%s' (uri:%s), called as an LLM tool: %s serialise a tool argument through a section variable "
                        + "(an alias, a loop item, a {#with} scope or this), which holds the escaped copy and would send it escaped "
                        + "twice. Every tool call of it is refused (reason raw_alias). Read the argument by its own name inside "
                        + "json: — {json:serialize(name)}, or {json:serialize(data:name)} inside a {#with} or under an alias (see "
                        + "docs/httpcalls.md).", call.getName(), uriObj, String.join(", ", rawAliases));
            }
            List<String> checkedPerCall = toolArgumentFindings(call);
            if (!checkedPerCall.isEmpty()) {
                LOGGER.warnf("httpCall '%s' (uri:%s), called as an LLM tool: %s. Such a value is sent only when it renders as a single "
                        + "JSON token (a number, true, false or null); anything else refuses the call. Write the argument as a plain "
                        + "{name} (typed by argumentSchema) or inside a JSON string (see docs/httpcalls.md).", call.getName(), uriObj,
                        String.join("; ", checkedPerCall));
            }
        }
    }

    /**
     * Warns about a form or XML body that was written for raw argument text: EDDI
     * encodes a tool argument there before the template reads it. And about a
     * multipart header line whose reads cannot be told apart.
     */
    private static void warnAboutEncodedArguments(ApiCall call, Object uriObj) {
        Set<String> inHeaders = unfollowedHeaderReads(call);
        if (!inHeaders.isEmpty()) {
            LOGGER.warnf("httpCall '%s' (uri:%s), called as an LLM tool: EDDI cannot tell which part of an argument %s prints in a header line "
                    + "of this multipart body, so a line break or a quote anywhere in that argument refuses the call. Read the value by its "
                    + "path, for example filename=\"{file.name}\" (see docs/httpcalls.md).", call.getName(), uriObj,
                    String.join(", ", inHeaders));
        }
        ToolArgumentBodyEscaper.EncodedReads reads = encodedArgumentReads(call);
        if (!reads.transformed().isEmpty()) {
            LOGGER.warnf("httpCall '%s' (uri:%s), called as an LLM tool: EDDI now encodes the arguments for this form or XML body before the "
                    + "template reads them, so %s works on the encoded text and may send or compare something else than before. Remove the "
                    + "template's own encoding and write the argument as a plain {name}, or set \"escapeToolArguments\": false on this call "
                    + "to get the raw text (see docs/httpcalls.md).", call.getName(), uriObj, String.join(", ", reads.transformed()));
        }
        if (!reads.asFields().isEmpty()) {
            LOGGER.warnf("httpCall '%s' (uri:%s), called as an LLM tool: %s stands where this form body expects a field name. EDDI now "
                    + "encodes the argument, so it no longer adds key=value fields of its own. Write each field as key={name}, or set "
                    + "\"escapeToolArguments\": false on this call to get the raw text (see docs/httpcalls.md).", call.getName(), uriObj,
                    String.join(", ", reads.asFields()));
        }
        if (!reads.inCdata().isEmpty()) {
            LOGGER.warnf("httpCall '%s' (uri:%s), called as an LLM tool: %s stands in a CDATA section of this XML body. EDDI now writes the "
                    + "argument with XML entities, which a receiver does not decode there, so \"Tom & Jerry\" arrives as \"Tom &amp; Jerry\". "
                    + "Remove the CDATA section around it, or set \"escapeToolArguments\": false on this call to get the raw text (see "
                    + "docs/httpcalls.md).", call.getName(), uriObj, String.join(", ", reads.inCdata()));
        }
    }

    private static Set<String> unfollowedHeaderReads(ApiCall call) {
        Request request = call.getRequest();
        if (request == null || request.getBody() == null || !call.escapesToolArguments()
                || ToolArgumentBodyEscaper.bodyKind(request) != ToolArgumentBodyEscaper.BodyKind.MULTIPART) {
            return Set.of();
        }
        return new EncodedBodyTemplate(request.getBody(), encodedArgumentNames(call), ToolArgumentBodyEscaper.multipartBoundary(request))
                .unfollowedHeaderReads();
    }

    /**
     * The constructs of a form or XML body that behave differently because its tool
     * arguments are encoded. Empty when they are not: another content type, a body
     * that is one variable, or a call that opted out.
     */
    static ToolArgumentBodyEscaper.EncodedReads encodedArgumentReads(ApiCall call) {
        Request request = call.getRequest();
        ToolArgumentBodyEscaper.BodyKind kind = ToolArgumentBodyEscaper.bodyKind(request);
        boolean form = kind == ToolArgumentBodyEscaper.BodyKind.FORM;
        Set<String> names = encodedArgumentNames(call);
        if (request == null || request.getBody() == null || !call.escapesToolArguments() || names.isEmpty()
                || !form && kind != ToolArgumentBodyEscaper.BodyKind.XML || ToolArgumentBodyEscaper.isWholeBodyVariable(request.getBody())) {
            return new ToolArgumentBodyEscaper.EncodedReads(List.of(), List.of(), List.of());
        }
        return ToolArgumentBodyEscaper.encodedReads(request.getBody(), names, form);
    }

    /**
     * The declared arguments whose text encoding can change — not one the schema
     * limits to a number or a boolean — and the item name of a {@code forEach} over
     * one of them.
     */
    private static Set<String> encodedArgumentNames(ApiCall call) {
        Set<String> names = declaredArgumentNames(call);
        names.removeIf(String::isBlank);
        if (call.getArgumentSchema() != null && call.getArgumentSchema().get("properties") instanceof Map<?, ?> properties) {
            properties.forEach((name, schema) -> {
                if (schema instanceof Map<?, ?> typed && typed.get("type") instanceof String type
                        && Set.of("integer", "number", "boolean").contains(type)) {
                    names.remove(String.valueOf(name));
                }
            });
        }
        ForEachInstruction forEach = call.getForEach();
        if (forEach != null && forEach.getPathToTargetArray() != null
                && names.contains(ToolArgumentBodyEscaper.rootKey(forEach.getPathToTargetArray()))) {
            names.add(ForEachItems.iterationName(forEach));
        }
        return names;
    }

    /**
     * The declared tool arguments a body of an unknown content type splices in as
     * they are. Empty when the whole body is one variable (the model writes the
     * document there by design) or the call opted out of escaping.
     */
    static List<String> unguardedArguments(ApiCall call) {
        Request request = call.getRequest();
        if (request == null || request.getBody() == null || !call.escapesToolArguments()
                || ToolArgumentBodyEscaper.bodyKind(request) != ToolArgumentBodyEscaper.BodyKind.OTHER
                || ToolArgumentBodyEscaper.isWholeBodyVariable(request.getBody())) {
            return List.of();
        }
        List<String> found = new ArrayList<>();
        for (String name : declaredArgumentNames(call)) {
            if (Pattern.compile("(?<!\\$)\\{[^{}]*\\b" + Pattern.quote(name) + "\\b[^{}]*}").matcher(request.getBody()).find()) {
                found.add("{" + name + "}");
            }
        }
        return found;
    }

    /**
     * Whether the tool path escapes this call's arguments: not opted out, and a
     * JSON content type by the escaper's own predicate.
     */
    private static boolean escapesArguments(ApiCall call) {
        return call.escapesToolArguments() && ToolArgumentBodyEscaper.sendsJsonBody(call.getRequest());
    }

    /**
     * The expressions spliced unescaped into a JSON string literal of the call's
     * body. A declared tool argument is JSON-escaped when the model supplies it
     * (ToolArgumentBodyEscaper), so it does not count where the escaper runs; every
     * other expression (memory, properties, context) still does. A call that also
     * runs on rule actions is executed there without the escaper, with whatever the
     * template data holds under the argument's name — so there every expression
     * counts. So does an argument's name read where an enclosing section may give
     * it another meaning (a {@code {#with}} scope, a same-named alias): it may
     * resolve to author data, which is not escaped.
     */
    static List<String> unescapedSplices(ApiCall call) {
        List<Splice> spliced = splicesInsideJsonStrings(call.getRequest().getBody());
        if (!escapesArguments(call) || runsOnRuleActions(call)) {
            return spliced.stream().map(Splice::expression).toList();
        }
        Set<String> declared = declaredArgumentNames(call);
        // An LLM task's httpCallRag runs a call by name with the user's input bound
        // as `userInput`, without the escaper and whatever the call declares. Whether
        // a task names this call is not known here, so that one name keeps its
        // warning even when it is a declared argument.
        declared.remove(RAG_INPUT_NAME);
        return spliced.stream()
                .filter(splice -> splice.scoped() || !ToolArgumentBodyEscaper.isArgumentExpression(splice.expression(), declared))
                .map(Splice::expression)
                .toList();
    }

    /** The template-data key {@code LlmTask}'s httpCallRag binds the input as. */
    static final String RAG_INPUT_NAME = "userInput";

    /**
     * The constructs of the call's body that read a tool argument outside a JSON
     * string other than as a plain {@code {name}} — judged per call, and refused
     * when the value is more than one JSON token.
     */
    static List<String> toolArgumentFindings(ApiCall call) {
        return escapesArguments(call)
                ? ToolArgumentBodyEscaper.deployTimeFindings(call.getRequest().getBody(), declaredArgumentNames(call))
                : List.of();
    }

    /**
     * The {@code json:} expressions of the call's body that read a tool argument
     * through a section variable: every tool call of it is refused.
     */
    static List<String> rawAliasFindings(ApiCall call) {
        return escapesArguments(call)
                ? ToolArgumentBodyEscaper.rawAliasFindings(call.getRequest().getBody(), declaredArgumentNames(call))
                : List.of();
    }

    /**
     * The Qute expressions ({@code {name...}}) that sit inside a JSON string
     * literal of {@code body}, other than {@code json:} ones. A linear scan: string
     * literals are tracked by their unescaped quotes.
     */
    static List<String> expressionsInsideJsonStrings(String body) {
        return splicesInsideJsonStrings(body).stream().map(Splice::expression).toList();
    }

    /**
     * An expression inside a JSON string literal, and whether an enclosing section
     * may resolve its root name to something other than the template data: a
     * {@code {#with}} scope, or an alias of that name.
     */
    record Splice(String expression, boolean scoped) {
    }

    static List<Splice> splicesInsideJsonStrings(String body) {
        var found = new ArrayList<Splice>();
        // the locals of each open section, innermost last; null for a {#with}
        List<Set<String>> scopes = new ArrayList<>();
        boolean inString = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (inString && c == '\\') {
                i++;
                continue;
            }
            if (c == '{' && i + 1 < body.length() && body.charAt(i + 1) == '!') {
                // A Qute comment renders nothing: a section tag inside it opens or closes
                // nothing either.
                int close = body.indexOf("!}", i + 2);
                if (close < 0) {
                    break;
                }
                i = close + 1;
                continue;
            }
            if (c == '{' && i + 1 < body.length() && (body.charAt(i + 1) == '#' || body.charAt(i + 1) == '/')) {
                int end = body.indexOf('}', i);
                if (end > i) {
                    trackSection(body.substring(i + 1, end), scopes);
                    i = end;
                    continue;
                }
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString && c == '{' && i + 1 < body.length() && isExpressionStart(body.charAt(i + 1)) && (i == 0 || body.charAt(i - 1) != '$')) {
                int end = body.indexOf('}', i);
                int quote = body.indexOf('"', i);
                if (end > i && (quote < 0 || end < quote)) {
                    String expression = body.substring(i, end + 1);
                    if (!expression.startsWith("{json:")) {
                        found.add(new Splice(expression, scoped(expression, scopes)));
                    }
                    i = end;
                }
            }
        }
        return found;
    }

    /** Opens or closes a section scope for a {@code #...} or {@code /...} tag. */
    private static void trackSection(String tag, List<Set<String>> scopes) {
        if (tag.startsWith("/")) {
            if (!scopes.isEmpty()) {
                scopes.remove(scopes.size() - 1);
            }
            return;
        }
        String content = tag.substring(1).trim();
        String sectionName = content.split("\\s", 2)[0];
        if (content.endsWith("/") || BLOCK_LABELS.contains(sectionName)) {
            return;
        }
        scopes.add(ToolArgumentBodyEscaper.sectionLocals(content));
    }

    /**
     * Whether an enclosing section may give the expression's root name another
     * meaning. A {@code data:} read is the template data itself.
     */
    private static boolean scoped(String expression, List<Set<String>> scopes) {
        String inner = expression.substring(1, expression.length() - 1);
        if (inner.startsWith("data:")) {
            return false;
        }
        for (Set<String> locals : scopes) {
            if (locals == null) {
                return true;
            }
            for (String local : locals) {
                if (inner.startsWith(local) && (inner.length() == local.length() || !isNamePart(inner.charAt(local.length())))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isNamePart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /** Whether a behavior rule's action can run the call ({@code actions} set). */
    private static boolean runsOnRuleActions(ApiCall call) {
        return call.getActions() != null && !call.getActions().isEmpty();
    }

    private static Set<String> declaredArgumentNames(ApiCall call) {
        Set<String> names = new HashSet<>();
        if (call.getParameters() != null) {
            names.addAll(call.getParameters().keySet());
        }
        if (call.getArgumentSchema() != null && call.getArgumentSchema().get("properties") instanceof Map<?, ?> properties) {
            properties.keySet().forEach(key -> names.add(String.valueOf(key)));
        }
        return names;
    }

    private static final Set<String> BLOCK_LABELS = Set.of("else", "is", "case");

    private static boolean isExpressionStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    @Override
    public ExtensionDescriptor getExtensionDescriptor() {
        ExtensionDescriptor extensionDescriptor = new ExtensionDescriptor(new TaskId(ID));
        extensionDescriptor.setDisplayName("Http Calls");
        ConfigValue configValue = new ConfigValue("Resource URI", FieldType.URI, false, null);
        extensionDescriptor.getConfigs().put("uri", configValue);
        return extensionDescriptor;
    }
}
