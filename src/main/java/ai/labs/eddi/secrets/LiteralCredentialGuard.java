/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.modules.llm.impl.RestrictedProviderPointing;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.secrets.sanitize.CredentialDestinations;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps a plaintext credential in a configuration from following a global
 * variable to another host.
 * <p>
 * A non-administrator cannot read such a literal, and {@code ConfigJsonPatcher}
 * refuses a patch that changes the destination beside it. Both look at the text
 * of the configuration, where {@code "targetServerUrl": "${vars:base}"} stays
 * the same while an editor points the variable at a host of their own. So a
 * request or client that pairs a literal with such a destination is not built.
 * <p>
 * Decided when the request is built rather than when the variable is written:
 * the variable can be written first, by several endpoints, and every version of
 * every configuration would have to be searched for its use.
 * <p>
 * Only while an editor can write the variable
 * ({@link RestrictedProviderPointing#steeringReference}), and only with
 * {@code authorization.enabled}: without it nobody is an editor.
 */
@ApplicationScoped
public class LiteralCredentialGuard {

    private static final Logger LOGGER = Logger.getLogger(LiteralCredentialGuard.class);

    /**
     * What is written into a credential field of a server that wants none. Sent to
     * another host it gives nothing away.
     */
    private static final Set<String> PLACEHOLDERS = Set.of("none", "null", "dummy", "empty", "unused", "not-needed", "not_needed", "no-key",
            "no-key-required", "sk-no-key-required", "ollama", "lm-studio", "n/a", "na", "x", "xxx", "-");

    private final boolean authorizationEnabled;
    private final WorkspaceSettings workspaceSettings;

    @Inject
    public LiteralCredentialGuard(@ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authorizationEnabled,
            WorkspaceSettings workspaceSettings) {
        this.authorizationEnabled = authorizationEnabled;
        this.workspaceSettings = workspaceSettings;
    }

    /** The configuration is refused; the message names no variable and no value. */
    public static final class SteeredDestinationException extends IllegalArgumentException implements AgentConfigurationRefusal {
        private static final long serialVersionUID = 1L;

        SteeredDestinationException(String message) {
            super(message);
        }
    }

    public static String refusal(String what, String field) {
        return what + " was not built: its configuration holds a plaintext credential, and its destination \"" + field
                + "\" comes from a global variable that an editor can change, so the credential could be sent elsewhere. Move the credential "
                + "into the vault, or write the destination literally (docs/security.md).";
    }

    /**
     * For a request that carries a hidden literal.
     *
     * @param targetDestination
     *            the configured target URL, before templating
     * @throws SteeredDestinationException
     *             when a variable an editor can write decides its host
     */
    public void requireFixedTarget(String targetDestination, String what) {
        if (isSteered(targetDestination)) {
            LOGGER.warnf("%s not sent: it carries a plaintext credential and an editor can change a variable in its host (docs/security.md)",
                    sanitize(what));
            throw new SteeredDestinationException(refusal(what, "targetServerUrl"));
        }
    }

    /**
     * For a model or store built from a parameter map.
     *
     * @param configured
     *            the parameters as the configuration writes them, neither templated
     *            nor expanded
     * @throws SteeredDestinationException
     *             as {@link #steeredDestination} finds one
     */
    public void requireFixedDestination(String type, Map<String, String> configured, String what) {
        Optional<String> field = steeredDestination(type, configured);
        if (field.isPresent()) {
            throw new SteeredDestinationException(refusal(what, field.get()));
        }
    }

    /**
     * The destination parameter ({@code type} for the provider itself) an editor
     * can steer, when one of the parameters is a hidden literal.
     */
    public Optional<String> steeredDestination(String type, Map<String, String> configured) {
        if (!authorizationEnabled || configured == null || configured.entrySet().stream().noneMatch(LiteralCredentialGuard::holdsLiteral)) {
            return Optional.empty();
        }
        Optional<String> steered = isSteered(type)
                ? Optional.of("type")
                : configured.entrySet().stream()
                        .filter(field -> CredentialDestinations.isDestinationField(field.getKey(), field.getValue(), field.getValue())
                                && isSteered(field.getValue()))
                        .map(Map.Entry::getKey).sorted().findFirst();
        steered.ifPresent(field -> LOGGER.warnf("'%s' not built: it holds a plaintext credential and an editor can change a variable in its "
                + "destination '%s' (docs/security.md)", sanitize(type), sanitize(field)));
        return steered;
    }

    private static boolean holdsLiteral(Map.Entry<String, String> parameter) {
        String value = parameter.getValue();
        return value != null && !PLACEHOLDERS.contains(value.strip().toLowerCase(Locale.ROOT))
                && ConfigSecretRedactor.isHidden(parameter.getKey(), value);
    }

    private boolean isSteered(String destination) {
        return authorizationEnabled && destination != null
                && RestrictedProviderPointing.steeringReference(hostPart(destination), workspaceSettings.isEnforcing()).isPresent();
    }

    /**
     * What decides the host: an absolute URL up to the end of its authority, any
     * other text whole. A delimiter inside a reference or template is part of it.
     */
    private static String hostPart(String destination) {
        int scheme = destination.indexOf("://");
        if (scheme < 0) {
            return destination;
        }
        int depth = 0;
        for (int i = scheme + 3; i < destination.length(); i++) {
            char c = destination.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            } else if (depth <= 0 && (c == '/' || c == '?' || c == '#')) {
                return destination.substring(0, i);
            }
        }
        return destination;
    }
}
