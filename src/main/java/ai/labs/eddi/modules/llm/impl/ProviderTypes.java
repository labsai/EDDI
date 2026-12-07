/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.util.Locale;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Resolves an LLM provider type for a model build — the run-time backstop of
 * {@code LlmProviderAuthorPolicy}.
 * <p>
 * A task's, cascade step's and judge's {@code type} may be a
 * {@code ${vars:...}} reference, expanded here. The authoring policy refuses a
 * non-literal type from a non-administrator, but a stored config predating it,
 * or a variable changed afterwards, could still steer such a type onto a
 * provider that authenticates with the server's own cloud identity. No
 * deployment needs a variable to select one, so a type that only reaches a
 * restricted provider ({@code eddi.llm.restricted-providers}) through a
 * variable is not resolved: the unresolved reference is returned, and the
 * registry refuses it as an unsupported type — the failure path every caller
 * already handles. A literal restricted type is unaffected.
 */
public final class ProviderTypes {

    private static final Logger LOGGER = Logger.getLogger(ProviderTypes.class);

    static final String RESTRICTED_PROVIDERS_PROPERTY = "eddi.llm.restricted-providers";
    static final String DEFAULT_RESTRICTED_PROVIDERS = "bedrock,gemini-vertex,oracle-genai,jlama";

    private ProviderTypes() {
    }

    /**
     * {@code raw} with global variables resolved, unless that selects a restricted
     * provider.
     */
    static String resolve(GlobalVariableResolver resolver, String raw) {
        return resolveChecked(resolver, raw).type();
    }

    /**
     * {@link #resolve}, also saying whether it refused {@code raw} — it reaches a
     * restricted provider only through a variable. For a caller that must tell this
     * refusal apart from an ordinary build failure: the cascade judge, which
     * otherwise degrades quietly. One read of the variable decides both, so a
     * variable written in between cannot make the decision and the build see
     * different values.
     */
    static Resolution resolveChecked(GlobalVariableResolver resolver, String raw) {
        String resolved = resolver.resolveValue(raw);
        if (refuses(raw, resolved)) {
            LOGGER.warnf("LLM provider type '%s' resolves through a variable to the restricted provider '%s' — refused; "
                    + "name the provider literally", sanitize(raw), sanitize(resolved));
            return new Resolution(raw, true);
        }
        return new Resolution(resolved, false);
    }

    /**
     * A resolved provider type: {@code type} is what to build with — the unresolved
     * reference when {@code refused}, which the registry rejects as an unsupported
     * type.
     */
    record Resolution(String type, boolean refused) {
    }

    private static boolean refuses(String raw, String resolved) {
        return raw != null && resolved != null && !raw.equals(resolved) && isRestricted(resolved);
    }

    /** Whether {@code type}, trimmed and lower-cased, is a restricted provider. */
    public static boolean isRestricted(String type) {
        return type != null && restricted().contains(type.trim().toLowerCase(Locale.ROOT));
    }

    static Set<String> restricted() {
        Config config;
        try {
            config = ConfigProvider.getConfig();
        } catch (RuntimeException e) {
            config = null;
        }
        return restricted(config);
    }

    /**
     * The restricted providers {@code config} names, read as the authoring policy
     * reads them: the default when unset, none when set empty.
     */
    static Set<String> restricted(Config config) {
        if (config == null) {
            return LlmProviderAuthorPolicy.configuredProviders(() -> null, DEFAULT_RESTRICTED_PROVIDERS);
        }
        return LlmProviderAuthorPolicy.configuredProviders(() -> config.getConfigValue(RESTRICTED_PROVIDERS_PROPERTY),
                DEFAULT_RESTRICTED_PROVIDERS);
    }
}
