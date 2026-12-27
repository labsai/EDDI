/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.openai;

import ai.labs.eddi.engine.org.OrgJobs;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.Optional;

/**
 * Refuses to start when the OpenAI-compatible surface would be exposed without
 * any authentication.
 * <p>
 * Mirrors {@code AuthStartupGuard}: a misconfiguration that silently opens a
 * conversation endpoint is far more costly than a failed boot, because nothing
 * about the running system looks wrong afterwards. The specific combination
 * guarded against is <em>enabled</em> + <em>{@code http-policy=permit}</em>
 * (Quarkus does not authenticate) + <em>no API key</em> (the adapter does not
 * either) + <em>authorization on</em> (the operator expects the deployment to
 * be secured).
 * <p>
 * It also warns when OIDC is on and the adapter is meant to check the shared
 * key itself, but {@link OpenAiPermitModeAuthMechanism} cannot keep OIDC off
 * {@code /v1} — inclusive authentication, a {@code /v1} permission policy
 * overridden to something other than {@code permit}, or an unknown
 * {@code http-policy}. Every shared-key request then fails OIDC token
 * verification with a {@code 401} before the adapter runs. Not a startup
 * failure: nothing is exposed, it just cannot work.
 * <p>
 * And it judges the shared key itself ({@link OpenAiApiKeyStrength}). In key
 * mode that value is the only credential of {@code /v1}, so on a deployment
 * that has authorization on, a production start is refused for a key that is a
 * published example or too easy to guess, unless
 * {@code eddi.openai-compat.allow-weak-api-key=true} — the same rule, and the
 * same way out, as for a weak vault master key. Where authorization is off the
 * key decides nothing (everything is open there by choice), so such a key is a
 * warning only, and the demo stack keeps starting with one command.
 *
 * @since 6.1.0
 */
@ApplicationScoped
public class OpenAiStartupGuard {

    private static final Logger LOGGER = Logger.getLogger(OpenAiStartupGuard.class);

    private final OpenAiCompatConfig config;
    private final boolean authorizationEnabled;
    private final boolean oidcEnabled;
    private final OpenAiPermitModeAuthMechanism permitModeMechanism;
    private final boolean allowWeakApiKey;

    @Inject
    public OpenAiStartupGuard(OpenAiCompatConfig config,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authorizationEnabled,
            @ConfigProperty(name = "quarkus.oidc.tenant-enabled", defaultValue = "true") boolean oidcEnabled,
            OpenAiPermitModeAuthMechanism permitModeMechanism,
            @ConfigProperty(name = "eddi.openai-compat.allow-weak-api-key", defaultValue = "false") boolean allowWeakApiKey) {
        this.config = config;
        this.authorizationEnabled = authorizationEnabled;
        this.oidcEnabled = oidcEnabled;
        this.permitModeMechanism = permitModeMechanism;
        this.allowWeakApiKey = allowWeakApiKey;
    }

    /** Test seam: a weak key is not excused. */
    OpenAiStartupGuard(OpenAiCompatConfig config, boolean authorizationEnabled, boolean oidcEnabled,
            OpenAiPermitModeAuthMechanism permitModeMechanism) {
        this(config, authorizationEnabled, oidcEnabled, permitModeMechanism, false);
    }

    /** The launch mode; a seam, because a unit test has no Quarkus to ask. */
    LaunchMode launchMode() {
        return LaunchMode.current();
    }

    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:OpenAiStartupGuard.onStart", () -> onStartBound(event));
    }

    private void onStartBound(StartupEvent event) {
        if (!config.isEnabled()) {
            return;
        }

        if (isUnprotected()) {
            throw new IllegalStateException("""
                    The OpenAI-compatible API (/v1) is enabled with no authentication, but this \
                    deployment has authorization enabled. Anyone who can reach the port could start \
                    conversations as any user. Fix by one of:
                      * set eddi.openai-compat.api-key=<shared secret>   (Open WebUI setup), or
                      * set eddi.openai-compat.http-policy=authenticated (validate OIDC tokens), or
                      * set eddi.openai-compat.enabled=false             (turn the surface off).""");
        }

        requireUsableApiKey();

        if (!config.isOidcMode() && config.isTrustUserHeaders()) {
            LOGGER.infof("OpenAI-compatible API enabled on /v1 (api-key auth). "
                    + "X-OpenWebUI-User-Id is trusted as the EDDI userId — a leaked api-key therefore "
                    + "permits impersonating any user. Set eddi.openai-compat.trust-user-headers=false to disable.");
        } else {
            LOGGER.infof("OpenAI-compatible API enabled on /v1 (policy=%s).", config.getHttpPolicy());
        }

        if (isSharedKeyBlockedByOidc()) {
            LOGGER.warnf("""
                    The OpenAI-compatible API (/v1) checks the shared api-key itself \
                    (eddi.openai-compat.http-policy=%s), but OIDC is on and cannot be kept off /v1: \
                    quarkus.http.auth.inclusive is true, quarkus.http.auth.permission.openai-compat.policy \
                    is not 'permit', or http-policy is neither 'permit' nor 'authenticated'. Every request \
                    carrying the api-key will fail OIDC token verification with 401 before the adapter runs. \
                    Restore http-policy=permit with the shipped openai-compat permission and inclusive \
                    authentication off, or switch to http-policy=authenticated.""", config.getHttpPolicy());
        }

        if (config.isAllowAnonymous()) {
            LOGGER.warnf("eddi.openai-compat.allow-anonymous=true — every caller without a resolvable "
                    + "identity shares one conversation (and its memory) per agent and chat. "
                    + "This is intended for single-user deployments only.");
        }
    }

    /**
     * Refuses, or warns about, a shared key that protects nothing. Only in key
     * mode: under {@code http-policy=authenticated} the key is not used at all.
     */
    private void requireUsableApiKey() {
        if (config.isOidcMode() || !config.hasApiKey()) {
            return;
        }
        Optional<String> weakness = OpenAiApiKeyStrength.weakness(config.getApiKey());
        if (weakness.isEmpty()) {
            return;
        }
        String fix = "Set eddi.openai-compat.api-key (EDDI_OPENAI_COMPAT_API_KEY) to a long random value, for example the output of "
                + "`openssl rand -hex 32`, and give the same value to the client.";
        boolean production = launchMode() == LaunchMode.NORMAL;
        if (authorizationEnabled && production && !allowWeakApiKey) {
            throw new IllegalStateException("The OpenAI-compatible API (/v1) cannot start: " + weakness.get() + ". That key is the only "
                    + "credential of /v1, and this deployment has authorization on, so whoever presents it starts conversations"
                    + (config.isTrustUserHeaders() ? " as any user they name" : "") + ". " + fix + " To start once on the current key in "
                    + "order to replace it, set eddi.openai-compat.allow-weak-api-key=true and remove it afterwards.");
        }
        if (authorizationEnabled) {
            LOGGER.warnf("[SECURITY] %s. %s%s", weakness.get(), fix, production
                    ? " Starting anyway because eddi.openai-compat.allow-weak-api-key=true; remove it once the key is replaced."
                    : " Tolerated outside production mode; a production start would be refused.");
        } else {
            LOGGER.warnf("[SECURITY] %s. This deployment runs without authorization, so the key decides nothing here; with "
                    + "authorization on, a production start is refused for it. %s", weakness.get(), fix);
        }
    }

    /** Neither Quarkus nor the adapter would authenticate a caller. */
    private boolean isUnprotected() {
        return authorizationEnabled && !config.isOidcMode() && !config.hasApiKey();
    }

    /**
     * OIDC would verify the shared key as a token: the adapter is in key mode, OIDC
     * is on, and the permit-mode mechanism is not active.
     */
    boolean isSharedKeyBlockedByOidc() {
        return config.isEnabled() && oidcEnabled && !config.isOidcMode()
                && (permitModeMechanism == null || !permitModeMechanism.isActive());
    }
}
