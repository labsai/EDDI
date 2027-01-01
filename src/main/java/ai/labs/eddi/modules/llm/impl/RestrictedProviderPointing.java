/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import java.util.regex.Pattern;
import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.variables.model.GlobalVariable;
import ai.labs.eddi.configs.variables.rest.RestGlobalVariableStore;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.modules.llm.impl.ChatModelRegistry.UnsupportedLlmTaskException;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The run-time half of {@link LlmProviderAuthorPolicy} for the parameters that
 * point a restricted provider somewhere: its model, region, endpoint, profile,
 * deployment or credential.
 * <p>
 * The authoring policy compares the text of a configuration, so
 * {@code "modelId": "${vars:m}"} on an administrator's Bedrock task stays
 * "exactly as stored" while an editor changes the variable behind it. As
 * {@link ProviderTypes} does for the {@code type}, such a model is therefore
 * not built when the variable is one an editor can write, whoever saved the
 * configuration and whether or not {@code authorization.enabled} is set
 * (#1621).
 * <p>
 * A short-form {@code ${vars:key}} is read in the {@code default} tenant on
 * every path that builds a model, so a space's variable never shadows it: under
 * workspace enforcement, where only an administrator writes that tenant, it is
 * administrator-controlled.
 */
public final class RestrictedProviderPointing {

    private static final Logger LOGGER = Logger.getLogger(RestrictedProviderPointing.class);

    private RestrictedProviderPointing() {
    }

    /**
     * The model was not built because an editor could steer it. A refusal of the
     * agent's configuration: a caller who may not read that configuration is told
     * only that it cannot run.
     */
    public static final class SteerableException extends UnsupportedLlmTaskException implements AgentConfigurationRefusal {
        public SteerableException(String message) {
            super(message);
        }
    }

    /**
     * Refuses {@code params} for a restricted {@code type} when a pointing
     * parameter reads a variable an editor can write.
     *
     * @param params
     *            the builder parameters with their {@code ${vars:…}} still in place
     * @param workspacesEnforced
     *            {@code WorkspaceSettings.isEnforcing()}; {@code false} when
     *            unknown
     * @throws SteerableException
     *             naming the parameter; the variable is named in the log only,
     *             since the message can reach an editor who may not read it
     */
    static void require(String type, Map<String, String> params, boolean workspacesEnforced) throws SteerableException {
        for (Map.Entry<String, String> parameter : params.entrySet()) {
            if (!GlobalVariableResolver.containsReference(parameter.getValue()) || !LlmProviderAuthorPolicy.isPointing(parameter.getKey())) {
                continue;
            }
            Optional<String> steerable = editorWritableReference(parameter.getValue(), workspacesEnforced);
            if (steerable.isPresent() && ProviderTypes.isRestricted(type)) {
                LOGGER.warnf("Restricted LLM provider '%s' not built: its parameter '%s' reads %s, which an editor can change. Write the "
                        + "value literally, or keep it in a variable only an administrator can write (docs/security.md).", sanitize(type),
                        sanitize(parameter.getKey()), sanitize(steerable.get()));
                throw new SteerableException("Provider \"" + type + "\" is restricted, and its parameter \"" + parameter.getKey()
                        + "\" " + LlmProviderAuthorPolicy.STEERED + ". Write the value literally.");
            }
        }
    }

    /**
     * As {@link #require}, for the parameters as the configuration writes them,
     * before templating: {@code {vars.key}} renders to the variable's value, so
     * afterwards nothing shows where it came from.
     *
     * @throws SteerableException
     *             naming the parameter
     */
    static void requireNoTemplatedVariable(String type, Map<String, String> configured, boolean workspacesEnforced) throws SteerableException {
        if (configured == null || !ProviderTypes.isRestricted(type)) {
            return;
        }
        for (Map.Entry<String, String> parameter : configured.entrySet()) {
            if (LlmProviderAuthorPolicy.isPointing(parameter.getKey())
                    && editorWritableTemplate(parameter.getValue(), workspacesEnforced).isPresent()) {
                LOGGER.warnf("Restricted LLM provider '%s' not built: its parameter '%s' is templated from a global variable an editor can "
                        + "change. Write the value literally (docs/security.md).", sanitize(type), sanitize(parameter.getKey()));
                throw new SteerableException("Provider \"" + type + "\" is restricted, and its parameter \"" + parameter.getKey()
                        + "\" " + LlmProviderAuthorPolicy.STEERED + ". Write the value literally.");
            }
        }
    }

    /** A template expression; {@code ${...}} is a reference, not one. */
    private static final Pattern EXPRESSION = Pattern.compile("(?<!\\$)\\{[^{}]*}");

    /**
     * The {@code vars} namespace read inside an expression, and the key if literal.
     */
    private static final Pattern VARS_READ = Pattern
            .compile("(?<![\\w.'\"])vars(?![\\w:])(?:\\s*(?:\\[|\\.get\\()\\s*['\"]([^'\"]+)['\"])?");

    /**
     * The first template expression in {@code value} that reads a global variable
     * somebody other than an administrator may write. The {@code vars} namespace
     * holds the {@code default} tenant, so while workspaces are enforced it is the
     * administrator's; otherwise only a reserved key spelled out is. Anything else,
     * a read whose key is not literal included, counts as editor-writable.
     */
    static Optional<String> editorWritableTemplate(String value, boolean workspacesEnforced) {
        if (value == null || workspacesEnforced) {
            return Optional.empty();
        }
        Matcher expression = EXPRESSION.matcher(value);
        while (expression.find()) {
            Matcher read = VARS_READ.matcher(expression.group());
            while (read.find()) {
                if (read.group(1) == null || !RestGlobalVariableStore.isReservedKey(read.group(1))) {
                    return Optional.of(expression.group());
                }
            }
        }
        return Optional.empty();
    }

    /**
     * What in a configured value an editor can steer: a {@code ${vars:…}} reference
     * or a template reading {@code vars}.
     */
    public static Optional<String> steeringReference(String value, boolean workspacesEnforced) {
        return editorWritableReference(value, workspacesEnforced).or(() -> editorWritableTemplate(value, workspacesEnforced));
    }

    /**
     * The first {@code ${vars:…}} in {@code value} that names a variable somebody
     * other than an administrator may write.
     * <p>
     * Administrator-only are the {@code default} tenant while workspaces are
     * enforced, and the {@code platform.*} keys outside the spaces' tenants, where
     * the space endpoint does not reserve them. Anything else, a variable that does
     * not exist yet included, counts as editor-writable.
     */
    public static Optional<String> editorWritableReference(String value, boolean workspacesEnforced) {
        if (!GlobalVariableResolver.containsReference(value)) {
            return Optional.empty();
        }
        Matcher reference = GlobalVariableResolver.VARS_PATTERN.matcher(value);
        while (reference.find()) {
            String tenant = reference.group(1) != null ? reference.group(1) : GlobalVariable.DEFAULT_TENANT;
            boolean reserved = RestGlobalVariableStore.isReservedKey(reference.group(2)) && !SpaceTenants.isSpaceTenant(tenant);
            boolean enforcedDefault = workspacesEnforced && GlobalVariable.DEFAULT_TENANT.equals(tenant);
            if (!reserved && !enforcedDefault) {
                return Optional.of(reference.group());
            }
        }
        return Optional.empty();
    }
}
