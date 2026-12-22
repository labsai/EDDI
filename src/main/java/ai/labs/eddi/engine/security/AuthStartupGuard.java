/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.org.OrgJobs;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.interceptor.Interceptor;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import io.quarkus.scheduler.Scheduled;

import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Startup guard that prevents accidental unauthenticated production
 * deployments.
 * <p>
 * In production launch mode ({@link LaunchMode#NORMAL}), if OIDC is disabled
 * and the operator has not explicitly opted out via
 * {@code eddi.security.allow-unauthenticated=true}, startup fails with a clear
 * error message. This ensures operators consciously choose to run without
 * authentication.
 * <p>
 * {@link LaunchMode#DEVELOPMENT} and {@link LaunchMode#TEST} are exempt — OIDC
 * is typically disabled during development and in integration tests.
 * <p>
 * When the escape hatch IS used, one ERROR is logged at startup. A repeating
 * WARN reminder is opt-in via
 * {@code eddi.security.unauthenticated-reminder-interval} (off by default):
 * deployments that knowingly run unauthenticated inside a private network would
 * otherwise raise the same WARN every hour forever, which is noise for
 * alerting/SIEM and in the persisted WARN history.
 *
 * @since 6.0.2
 */
@ApplicationScoped
public class AuthStartupGuard {

    private static final Logger LOGGER = Logger.getLogger(AuthStartupGuard.class);

    /**
     * The claim quarkus-oidc reads roles from when
     * {@code quarkus.oidc.roles.role-claim-path} is unset (the MicroProfile JWT
     * {@code groups} claim), independent of any EDDI setting.
     */
    static final String QUARKUS_OIDC_DEFAULT_ROLES_CLAIM = "groups";

    /** Observer priority: before every other startup observer. */
    static final int STARTUP_PRIORITY = Interceptor.Priority.PLATFORM_BEFORE;

    @ConfigProperty(name = "quarkus.oidc.tenant-enabled", defaultValue = "false")
    boolean oidcEnabled;

    @ConfigProperty(name = "eddi.security.allow-unauthenticated", defaultValue = "false")
    boolean allowUnauthenticated;

    /**
     * Where quarkus-oidc reads roles from. Unset means Quarkus falls back to its
     * own default, the {@code groups} claim — see {@link #rolesClaimDiagnostic()}.
     */
    @ConfigProperty(name = "quarkus.oidc.roles.role-claim-path")
    Optional<String> rolesClaimPath;

    /** The claim EDDI resolves {@code team:<group>} workspaces from. */
    @ConfigProperty(name = "eddi.workspaces.groups-claim", defaultValue = "groups")
    String workspacesGroupsClaim;

    /**
     * Outbound SSRF protection for every configured target: httpcalls, LLM and
     * embedding endpoints, vector stores, MCP servers, A2A peers and OpenAPI specs.
     * Off by default; production gets a startup WARN when it is — see
     * {@link #ssrfDiagnostic()}.
     */
    @ConfigProperty(name = "eddi.security.ssrf-protection.enabled", defaultValue = "false")
    boolean ssrfProtectionEnabled;

    private volatile boolean warnMode = false;

    /**
     * Runs first among the startup observers ({@code PLATFORM_BEFORE}): a
     * misconfigured deployment must be refused on its configuration alone, before
     * any observer touches the datastore. At the default priority the vault,
     * migration and index-creating observers ran first, so a bare start with no
     * reachable database spent its whole server-selection timeout (30 s per
     * operation) failing on MongoDB and never printed this guard's message.
     *
     * @param event
     *            unused, but required: the {@code @Observes} parameter is how CDI
     *            discovers the observer and the priority it runs at
     */
    void onStart(@Observes
    @Priority(STARTUP_PRIORITY) StartupEvent event) {
        OrgJobs.run("startup:AuthStartupGuard.onStart", () -> onStartBound(event));
    }

    private void onStartBound(StartupEvent event) {
        LaunchMode mode = getLaunchMode();

        // Runs before the launch-mode branch below: this one matters in every mode
        // that authenticates, and the auth E2E tier runs in TEST.
        rolesClaimDiagnostic().ifPresent(LOGGER::error);

        if (mode == LaunchMode.DEVELOPMENT || mode == LaunchMode.TEST) {
            if (!oidcEnabled) {
                LOGGER.info("[SECURITY] " + mode.name().toLowerCase() + " mode — OIDC disabled. "
                        + "Set QUARKUS_OIDC_TENANT_ENABLED=true to test with authentication.");
            }
            return;
        }

        // Production mode (LaunchMode.NORMAL)
        ssrfDiagnostic().ifPresent(LOGGER::warn);

        if (!oidcEnabled) {
            if (!allowUnauthenticated) {
                throw new IllegalStateException(
                        "OIDC must be enabled in production. " + "Set QUARKUS_OIDC_TENANT_ENABLED=true and configure your Keycloak realm, "
                                + "or explicitly opt out with EDDI_SECURITY_ALLOW_UNAUTHENTICATED=true. "
                                + "Running without authentication in production is a security risk.");
            }

            // Escape hatch used — log loudly at startup
            warnMode = true;
            LOGGER.error("[SECURITY] ⚠️  OIDC is DISABLED in production mode! "
                    + "All API endpoints are accessible without authentication. "
                    + "This is a security risk. Set QUARKUS_OIDC_TENANT_ENABLED=true for production deployments.");
        }
    }

    /** Shortest gap between two reminders, whatever interval is configured. */
    static final long MIN_REMINDER_GAP_NANOS = TimeUnit.MINUTES.toNanos(5);

    private volatile long lastReminderNanos;
    private volatile boolean reminded;

    /**
     * Optional periodic reminder when running unauthenticated in production. Off by
     * default ({@code off} is Quarkus' disable value for {@code every}); set
     * {@code eddi.security.unauthenticated-reminder-interval} to a duration such as
     * {@code 1h} to repeat it. The startup ERROR already logged once; repeating it
     * by default produced 8,760 identical WARNs a year for operators who chose this
     * deliberately. Intervals under five minutes are throttled to five minutes.
     */
    @Scheduled(every = "${eddi.security.unauthenticated-reminder-interval:off}", identity = "auth-unauthenticated-reminder")
    void periodicAuthWarning() {
        OrgJobs.run("job:AuthStartupGuard.periodicAuthWarning", () -> periodicAuthWarningBound());
    }

    private void periodicAuthWarningBound() {
        if (!warnMode) {
            return;
        }
        long now = System.nanoTime();
        if (reminded && now - lastReminderNanos < MIN_REMINDER_GAP_NANOS) {
            return;
        }
        reminded = true;
        lastReminderNanos = now;
        LOGGER.warn("[SECURITY] ⚠️  REMINDER: OIDC is DISABLED in production. "
                + "All API endpoints are unauthenticated. Set QUARKUS_OIDC_TENANT_ENABLED=true.");
    }

    /**
     * The diagnostic that was missing when the 6.4.0 image shipped without
     * {@code quarkus.oidc.roles.role-claim-path}.
     * <p>
     * With it unset, quarkus-oidc reads roles from its default {@code groups} claim
     * — the same claim EDDI resolves {@code team:<group>} workspaces from. Any
     * account that belongs to a Keycloak group therefore had its EDDI roles
     * <em>replaced</em> by its group paths, and every {@code @RolesAllowed}
     * endpoint answered <b>403 with an empty body and not one log line</b>.
     * Accounts in no group fell through to {@code realm_access} and worked, so it
     * presented as "one broken account" rather than as a configuration gap — which
     * is what made it cost hours to find.
     * <p>
     * Returns the message to log, or empty when the configuration is sound.
     * Package-private and pure so the branch is assertable without a container.
     *
     * @return the ERROR text, or {@link Optional#empty()} when nothing is wrong
     */
    Optional<String> rolesClaimDiagnostic() {
        if (!oidcEnabled) {
            return Optional.empty();
        }
        String configured = rolesClaimPath == null ? null : rolesClaimPath.filter(p -> !p.isBlank()).orElse(null);
        String groupsClaim = workspacesGroupsClaim == null || workspacesGroupsClaim.isBlank()
                ? "groups"
                : workspacesGroupsClaim.trim();
        if (configured == null) {
            // quarkus-oidc's default is the MP-JWT 'groups' claim whatever EDDI's
            // workspaces claim is called. The message used to print the
            // workspaces claim as that default, so with eddi.workspaces.groups-claim
            // set to anything else it told the operator quarkus-oidc read a claim
            // it never reads.
            String collision = QUARKUS_OIDC_DEFAULT_ROLES_CLAIM.equals(groupsClaim)
                    ? ", which is also the claim EDDI resolves workspaces from (eddi.workspaces.groups-claim)"
                    : "";
            return Optional.of("[SECURITY] quarkus.oidc.roles.role-claim-path is NOT set. quarkus-oidc then reads roles from "
                    + "its default '" + QUARKUS_OIDC_DEFAULT_ROLES_CLAIM + "' claim whenever a token carries one" + collision
                    + " — so every user who belongs to a Keycloak group will have their roles replaced by their group paths "
                    + "and every @RolesAllowed endpoint will answer 403 with an empty body. Set "
                    + "QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH=realm_access/roles (Keycloak) or the equivalent path for your "
                    + "identity provider.");
        }
        // quarkus-oidc accepts a comma-separated list of paths and reads roles from
        // every one of them, so "realm_access/roles,groups" collides just as badly
        // as a bare "groups" -- and reads perfectly reassuring.
        if (Arrays.stream(configured.split(",")).map(String::trim).anyMatch(groupsClaim::equals)) {
            return Optional.of("[SECURITY] quarkus.oidc.roles.role-claim-path is '" + configured.trim() + "', which reads roles from '" + groupsClaim
                    + "', the claim eddi.workspaces.groups-claim names. Roles and workspace groups will be read from one list, so group membership "
                    + "will be interpreted as roles and @RolesAllowed endpoints will answer 403. Point one of the two elsewhere "
                    + "(QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH=realm_access/roles for Keycloak).");
        }
        return Optional.empty();
    }

    /**
     * The production warning for
     * {@code eddi.security.ssrf-protection.enabled=false}.
     * <p>
     * The default stays off because configured targets legitimately reach internal
     * hosts (the rule-based reference agent calls {@code http://localhost:7070}),
     * but with it off loopback and private addresses are reachable from every
     * httpcall, and EDDI's own admin API listens on loopback. An operator should
     * choose that, not inherit it. Templated hosts are refused while it is off
     * ({@code ApiCallExecutor#rejectTemplatedAuthority}), so the remaining exposure
     * is what agent editors write — which is why this warns rather than refuses.
     *
     * @return the WARN text, or {@link Optional#empty()} when protection is on
     */
    Optional<String> ssrfDiagnostic() {
        if (ssrfProtectionEnabled) {
            return Optional.empty();
        }
        return Optional.of("[SECURITY] eddi.security.ssrf-protection.enabled is false. Configured outbound targets (httpcalls, "
                + "LLM and embedding endpoints, vector stores, MCP servers, A2A peers, OpenAPI specs) may reach loopback and "
                + "private addresses, including EDDI's own admin API, so anyone who can edit an agent can reach internal services "
                + "from this host. Set EDDI_SECURITY_SSRF_PROTECTION_ENABLED=true and list the internal hosts your agents need in "
                + "EDDI_SECURITY_SSRF_PROTECTION_ALLOWED_HOSTS (host or host:port, comma-separated; MCP server and A2A peer URLs "
                + "are matched against it too).");
    }

    /**
     * Returns the current launch mode. Package-private to allow test overrides
     * (LaunchMode.current() is static and not mockable without a wrapper).
     */
    LaunchMode getLaunchMode() {
        return LaunchMode.current();
    }
}
