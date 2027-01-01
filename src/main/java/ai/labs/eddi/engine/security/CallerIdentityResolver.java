/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Resolves {@code ${caller:...}} references in outbound API call headers,
 * letting an agent call an API <em>as the user it is talking to</em> instead of
 * with a static credential.
 * <p>
 * Supported references:
 * <ul>
 * <li>{@code ${caller:token}} — the caller's raw bearer token</li>
 * <li>{@code ${caller:userId}} — the caller's principal name (not a
 * secret)</li>
 * </ul>
 * <p>
 * This exists because a static credential is the wrong shape for the job: an
 * OIDC token expires within the hour, cannot be least-privilege, and collapses
 * every action to one synthetic principal in the audit trail. Forwarding the
 * caller's own token means authorization stays EDDI's normal per-endpoint
 * enforcement, and the audit trail names a real person.
 *
 * <h2>Why this is safe</h2>
 * <ul>
 * <li><b>Same-origin only.</b> {@code ${caller:token}} resolves only when the
 * outbound request targets the exact origin the caller addressed, or the
 * address <em>this very process</em> can be reached at
 * ({@link SelfUrlResolver}). An agent config naming a third-party host cannot
 * exfiltrate the token.</li>
 * <li><b>Headers only.</b> A token in a query string ends up in access logs,
 * proxies and browser history, so a token reference outside a header is
 * rejected rather than resolved.</li>
 * <li><b>Never stored.</b> The value is injected while building the request;
 * {@code ApiCallExecutor} scrubs authorization headers before the request is
 * written to conversation memory.</li>
 * <li><b>Fails closed.</b> An unsatisfiable reference throws instead of
 * resolving to an empty string, which would silently send {@code "Bearer "} and
 * look like a puzzling 401 further downstream.</li>
 * <li><b>Only trusted authors may write it.</b> Same-origin does not say
 * <em>whose</em> authority is used: a config naming EDDI's own address spends
 * the token of whoever chats with the agent, so an editor-authored call would
 * run admin-only endpoints when an admin chats. Saving or importing a config
 * that contains {@code ${caller:token}} therefore needs one of
 * {@code eddi.caller-identity.author-roles} ({@link CallerTokenAuthorPolicy}).
 * {@code ${caller:userId}} is not a credential and stays open to editors.</li>
 * <li><b>Not in a discussion other people take part in.</b> There
 * {@code ${caller:token}} is refused, as a {@code PER_USER} connection is
 * ({@link TeamLibraryEnvironment#refusesPersonalCredentials}).</li>
 * </ul>
 *
 * @author ginccc
 * @since 6.2.0
 */
@ApplicationScoped
public class CallerIdentityResolver {

    private static final Logger LOGGER = Logger.getLogger(CallerIdentityResolver.class);

    /** Matches {@code ${caller:token}} and {@code ${caller:userId}}. */
    static final Pattern CALLER_PATTERN = Pattern.compile("\\$\\{caller:(token|userId)\\}");

    /**
     * Matches any caller reference, including ones we do not support.
     * {@code CallerNamespaceResolver} deliberately lets every reference in this
     * namespace survive Qute, so a typo reaches the API as a literal placeholder
     * unless something catches it.
     * <p>
     * The leading {@code $} is optional because {@code {caller:token}} is the
     * natural Qute namespace syntax and an easy thing to write by mistake. The
     * resolver returns that form unchanged (the {@code $} is literal template text
     * it never adds), so the bare form is never substituted — it would simply be
     * sent to the API as text. Matching it here turns that into a clear error.
     * <p>
     * The span is bounded rather than open-ended because that optional {@code $} is
     * what would make the open form quadratic: a bare <code>{caller:</code> also
     * starts a match, so a value built from repeated <code>{{caller:</code> gives
     * one scan of the whole remaining string per occurrence. A real reference is a
     * namespace and a short key, so 64 characters covers every plausible typo while
     * keeping each attempt constant work.
     * <p>
     * The second alternative is what stops that bound becoming a bypass. This
     * pattern exists only to REJECT, so a reference it cannot see is a reference
     * that ships to the API as a literal placeholder — which made an
     * over-64-character key a way to evade the very check performed here. Matching
     * a fixed 65 characters says "longer than any real key" in constant work and
     * without needing a closing brace, so an overlong reference is caught and then
     * fails {@link #CALLER_PATTERN} like any other malformed one.
     */
    private static final Pattern ANY_CALLER_PATTERN = Pattern.compile("\\$?\\{caller:(?:[^}]{0,64}\\}|[^}]{65})");

    /** {@code ${caller:token}} in either the documented or the bare Qute form. */
    private static final Pattern ANY_TOKEN_PATTERN = Pattern.compile("\\$?\\{caller:token\\}");

    private static final String SUPPORTED_REFERENCES = "${caller:token} (headers only) and ${caller:userId}";

    private static final String REF_TOKEN = "token";
    private static final String REF_USER_ID = "userId";
    /** Metric tag for a failure that happens before the reference is known. */
    private static final String REF_UNKNOWN = "unknown";

    /**
     * Field-injected rather than a constructor parameter so a directly constructed
     * instance (tests, non-CDI callers) keeps working without one.
     */
    @Inject
    MeterRegistry meterRegistry;

    /**
     * The address this process can reach itself at, for the "is this target me?"
     * half of the origin check.
     * <p>
     * Field-injected for the same reason as the registry above — and, like it,
     * {@code null} degrades to the behaviour that existed before: origin equality
     * with the caller alone.
     */
    @Inject
    SelfUrlResolver selfUrlResolver;

    /**
     * Whether {@code ${caller:token}} may be released to this deployment's own
     * address ({@link SelfUrlResolver}) as well as to the caller's origin.
     * <p>
     * On by default because the Platform Operator depends on it. Off is for a
     * deployment whose reverse proxy enforces path or network rules on EDDI's own
     * API that EDDI itself does not: the self address bypasses the proxy, so with
     * this on, an agent author can send a user's token to endpoints the proxy would
     * have refused from outside. EDDI's own per-endpoint authorization still
     * applies either way. Field-injected, like the two above, so a directly
     * constructed instance keeps the default.
     */
    @Inject
    @ConfigProperty(name = "eddi.caller-identity.self-release.enabled", defaultValue = "true")
    boolean selfReleaseEnabled = true;

    /**
     * Refuses the release unless an author assembled the running agent and
     * workflow. Field-injected like the beans above, so a directly constructed
     * instance (tests) runs without it.
     */
    @Inject
    CallerTokenChainPolicy callerTokenChainPolicy;

    /**
     * Reads who takes part in a group discussion. Field-injected like the beans
     * above; without it a turn in a discussion counts as read by other people.
     */
    @Inject
    Instance<TeamLibraryEnvironment> teamLibraryEnvironment;

    /**
     * Stateless over a static thread binding, so this instance sees every turn's.
     */
    private static final ResolutionPrincipalContext PRINCIPALS = new ResolutionPrincipalContext();

    private final CallerIdentityContext callerIdentityContext;
    private final boolean enabled;

    @Inject
    public CallerIdentityResolver(CallerIdentityContext callerIdentityContext,
            @ConfigProperty(name = "eddi.caller-identity.enabled", defaultValue = "true") boolean enabled) {
        this.callerIdentityContext = callerIdentityContext;
        this.enabled = enabled;
    }

    /**
     * Whether caller-identity forwarding is switched on for this deployment.
     * <p>
     * Exposed so a config that depends on it — an MCP server whose credential is a
     * caller reference, say — can be rejected while it is being validated, rather
     * than throwing once per request for the lifetime of the agent.
     */
    public boolean isEnabled() {
        return enabled;
    }

    /** Whether a value contains any {@code ${caller:...}} reference. */
    public static boolean containsReference(String value) {
        return value != null && CALLER_PATTERN.matcher(value).find();
    }

    /**
     * Whether a value contains a {@code ${caller:token}} reference, with or without
     * the {@code $} — the same broad match {@link #rejectTokenReference} refuses
     * on, so a near-miss spelling cannot slip past a check that relies on this.
     */
    public static boolean containsTokenReference(String value) {
        return value != null && ANY_TOKEN_PATTERN.matcher(value).find();
    }

    /**
     * Resolve {@code ${caller:...}} references in a header value.
     *
     * @param value
     *            the raw header value; may be {@code null} or contain no reference,
     *            in which case it is returned unchanged
     * @param target
     *            the URI the request will be sent to, used for the same-origin
     *            check
     * @return the resolved value
     * @throws CallerIdentityException
     *             if a reference cannot be satisfied — no authenticated caller, the
     *             feature is disabled, or the target is a different origin
     */
    public String resolveValue(String value, URI target) {
        rejectUnsupportedReference(value);
        if (!containsReference(value)) {
            return value;
        }
        if (!enabled) {
            record("disabled", REF_UNKNOWN);
            throw new CallerIdentityException(
                    "This API call references ${caller:...}, but caller-identity forwarding is disabled "
                            + "(eddi.caller-identity.enabled=false).");
        }

        var identity = callerIdentityContext.current();
        if (identity == null) {
            record("no_caller", REF_UNKNOWN);
            throw new CallerIdentityException("This API call references ${caller:...}, but the conversation turn has no authenticated "
                    + "caller. Caller identity is only available for turns driven by an authenticated request: not on a scheduled "
                    + "run, and not in a conversation started by a tool call that somebody other than the conversation's owner "
                    + "approved. There the owner can ask this agent directly, or approve the call themselves.");
        }

        Matcher matcher = CALLER_PATTERN.matcher(value);
        StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            String reference = matcher.group(1);
            String replacement = REF_TOKEN.equals(reference) ? resolveToken(identity, target) : resolveUserId(identity);
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(resolved);
        return resolved.toString();
    }

    /**
     * Reject a {@code ${caller:...}} reference that this resolver does not support.
     * <p>
     * Without this a typo such as {@code ${caller:tokn}} is not an error anywhere:
     * Qute leaves the whole namespace alone, {@link #CALLER_PATTERN} does not match
     * it, and the placeholder is sent to the API verbatim. The config author then
     * debugs a puzzling downstream failure rather than reading a message naming
     * their typo.
     */
    public void rejectUnsupportedReference(String value) {
        if (value == null) {
            return;
        }
        Matcher any = ANY_CALLER_PATTERN.matcher(value);
        while (any.find()) {
            String reference = any.group();
            if (!CALLER_PATTERN.matcher(reference).matches()) {
                throw new CallerIdentityException(
                        reference + " is not a supported caller reference. Supported: " + SUPPORTED_REFERENCES + ".");
            }
        }
    }

    /**
     * Reject <em>any</em> caller reference, for places where none is ever
     * substituted.
     * <p>
     * Stricter than {@link #rejectTokenReference} on purpose: a request body is not
     * caller-resolved at all, so {@code ${caller:userId}} there is just as broken
     * as a token reference — it would be shipped as a literal placeholder.
     */
    public void rejectAnyReference(String value, String location) {
        if (value == null) {
            return;
        }
        Matcher any = ANY_CALLER_PATTERN.matcher(value);
        if (any.find()) {
            throw new CallerIdentityException(any.group() + " was found in " + location
                    + ", which is never caller-resolved — it would be sent to the API as a literal placeholder. "
                    + "${caller:token} may be used in a request header only; ${caller:userId} in a header or a query parameter.");
        }
    }

    /**
     * Reject a {@code ${caller:token}} reference where a token must not go, while
     * still allowing {@code ${caller:userId}}.
     * <p>
     * Called for query parameters, which are logged, cached and proxied far more
     * freely than headers. Request bodies use {@link #rejectAnyReference} instead,
     * since nothing is substituted there at all.
     *
     * @param location
     *            human-readable place the reference was found, for the message
     */
    public void rejectTokenReference(String value, String location) {
        if (value != null && ANY_TOKEN_PATTERN.matcher(value).find()) {
            throw new CallerIdentityException("${caller:token} may only be used in a request header, but was found in " + location
                    + ". Outside a header it is never substituted, and a token in a URL additionally leaks through "
                    + "access logs and proxies.");
        }
    }

    /**
     * Redact the caller's token wherever it appears in an already-resolved value.
     *
     * The header-name patterns used elsewhere only catch conventional names, so a
     * token placed in an arbitrarily named header would otherwise be persisted to
     * conversation memory. This closes that gap by matching on the token itself.
     *
     * @return the value with any occurrence of the caller's token replaced
     */
    public String redactCallerToken(String value, String redaction) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        var identity = callerIdentityContext.current();
        if (identity == null || !identity.hasToken()) {
            return value;
        }
        return value.contains(identity.token()) ? value.replace(identity.token(), redaction) : value;
    }

    /**
     * The current caller's raw token, or {@code null} when there is none — for
     * redacting an echo of it from a response, never for sending anywhere.
     */
    public String currentCallerToken() {
        var identity = callerIdentityContext.current();
        return identity != null && identity.hasToken() ? identity.token() : null;
    }

    /**
     * Count a resolution outcome.
     * <p>
     * Tags are a fixed, low-cardinality vocabulary — never the token, the user id
     * or the origin. A refusal is the interesting signal here: a rising
     * {@code cross_origin} count means a config is pointing a caller token at a
     * third party, which is worth an alert rather than a log line nobody reads.
     * <p>
     * Null-safe because the registry is field-injected: a directly constructed
     * instance (tests, non-CDI callers) simply does not record.
     */
    private void record(String outcome, String reference) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("eddi.caller.identity.resolution", "outcome", outcome, "reference", reference).increment();
    }

    private String resolveToken(CallerIdentity identity, URI target) {
        if (!identity.hasToken() && identity.credentialsWithheld()) {
            record("withheld", REF_TOKEN);
            throw new CallerIdentityException("This API call references ${caller:token}, but " + CallerTokenChainPolicy.WITHHELD_EXPLANATION);
        }
        if (!identity.hasToken()) {
            record("no_token", REF_TOKEN);
            throw new CallerIdentityException(
                    "This API call references ${caller:token}, but the caller's request carried no bearer token.");
        }
        if (TeamLibraryEnvironment.refusesPersonalCredentials(teamLibraryEnvironment, PRINCIPALS.current())) {
            record("shared_discussion", REF_TOKEN);
            throw new CallerIdentityException("This API call references ${caller:token}, a person's own sign-in, and other people take part in "
                    + "this discussion: that sign-in is not used on what others wrote, nor is what it opens shown to them. That person can "
                    + "ask for this in a private chat with the agent; an administrator can configure the call with a service account if the "
                    + "whole team should use it.");
        }
        if (callerTokenChainPolicy != null) {
            // Who assembled what runs around the call, before where it goes: a token
            // the chain may not release must not go anywhere, the caller's own origin
            // included. Checked here, the one place every release passes — httpcalls
            // headers and MCP apiKeys alike — against the chain bound to THIS thread,
            // so a nested agent is judged by its own agent and workflow.
            try {
                callerTokenChainPolicy.requireAuthorAssembled(CallerIdentityContext.currentExecutingChain());
            } catch (CallerIdentityException refused) {
                record("unauthored_chain", REF_TOKEN);
                throw refused;
            }
        }
        if (!OriginMatcher.sameOrigin(identity.origin(), target)) {
            // Not the caller's origin — but it may still be THIS process, addressed by
            // the loopback (or operator-configured) URL rather than by whatever the
            // browser typed. That is the Platform Operator's normal shape: its tools
            // must target an address EDDI can reach itself at, which is not the address
            // a browser behind a tunnel, a port mapping or a reverse proxy used. The
            // token is handed back to the very process that issued the request it came
            // from — the same argument LoopbackCallerAuthFilter makes for the internal
            // hop. SelfUrlResolver's value comes from deployment configuration only,
            // never from an agent config or a request, so no config can nominate itself.
            //
            // What this is NOT: narrower than same-origin. The self address bypasses
            // whatever sits in front of EDDI — a proxy's path rules, an IP allow-list —
            // so the endpoints reachable with the user's token are those EDDI itself
            // authorizes, not those the proxy also permits. EDDI's own authorization is
            // what protects them either way; eddi.caller-identity.self-release.enabled
            // turns this off for a deployment that relies on the proxy as well.
            //
            // An identity whose origin could not be captured stays fail-closed: it could
            // never forward its token before this branch existed, and "we do not know
            // where this caller came from" is not a reason to start.
            if (identity.origin() == null || !selfReleaseEnabled || !isSelf(target)) {
                // Do not log the target's full URI at INFO — it may embed identifiers.
                LOGGER.warnf("Refusing to forward the caller token to a different origin (caller=%s, target=%s)",
                        sanitize(identity.origin()), sanitize(OriginMatcher.normalize(target)));
                record("cross_origin", REF_TOKEN);
                throw new CallerIdentityException("${caller:token} may only be sent back to the origin the caller came from ("
                        + identity.origin() + ") or to this deployment's own address, but this call targets "
                        + OriginMatcher.normalize(target) + ".");
            }
            // Counted apart from a plain same-origin resolution: a deployment where
            // every operator call lands here is working as designed, while a sudden
            // shift between the two tags means an address changed under someone.
            record("resolved_self", REF_TOKEN);
            return identity.token();
        }
        record("resolved", REF_TOKEN);
        return identity.token();
    }

    /**
     * The caller's principal name.
     * <p>
     * Fails closed like the token does: emitting an empty string would send a
     * header the receiving API cannot attribute, and the failure would surface far
     * from its cause.
     */
    private String resolveUserId(CallerIdentity identity) {
        if (identity.userId() == null || identity.userId().isBlank()) {
            record("no_principal", REF_USER_ID);
            throw new CallerIdentityException(
                    "This API call references ${caller:userId}, but the authenticated caller has no principal name.");
        }
        record("resolved", REF_USER_ID);
        return identity.userId();
    }

    /**
     * Whether the target is this deployment's own address.
     * <p>
     * Null-safe because {@link #selfUrlResolver} is field-injected: a directly
     * constructed instance answers {@code false}, i.e. the strict same-origin
     * behaviour.
     */
    private boolean isSelf(URI target) {
        return selfUrlResolver != null && selfUrlResolver.isSelf(target);
    }

    /** Raised when a {@code ${caller:...}} reference cannot be safely resolved. */
    public static class CallerIdentityException extends RuntimeException {

        public CallerIdentityException(String message) {
            super(message);
        }
    }
}
