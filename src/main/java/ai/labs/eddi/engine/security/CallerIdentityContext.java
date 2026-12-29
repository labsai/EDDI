/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.SpaceContext;
import io.quarkus.security.credential.TokenCredential;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * Carries the authenticated caller from the request thread to the pipeline
 * worker thread that runs their conversation turn.
 * <p>
 * A conversation turn is built on the request thread but executed later on a
 * pool thread (see {@code IConversationCoordinator#submitInOrder}), where
 * request-scoped beans such as {@link SecurityIdentity} are no longer
 * resolvable. {@link #capture()} therefore reads the identity while the request
 * context is still active, and {@link #bind(CallerIdentity)} re-establishes it
 * around the execution.
 * <p>
 * The binding is a {@link ThreadLocal}, so it must always be cleared in a
 * {@code finally} block — pool threads are reused across conversations and a
 * leaked token would be readable by the next caller's turn.
 *
 * @author ginccc
 */
@ApplicationScoped
public class CallerIdentityContext {

    private static final Logger LOGGER = Logger.getLogger(CallerIdentityContext.class);

    private static final ThreadLocal<CallerIdentity> CURRENT = new ThreadLocal<>();

    /**
     * Header a caller supplies a {@code CALLER_SUPPLIED} connection's credential
     * in, once per connection: {@code <connectionName> <credential value>}.
     * <p>
     * Named for the existing {@code X-EDDI-Conversation-Id} convention.
     */
    public static final String CONNECTION_CREDENTIAL_HEADER = "X-EDDI-Connection-Credential";

    /**
     * The role {@code OwnershipValidator.isAdmin} checks, recorded on the identity.
     */
    private static final String ADMIN_ROLE = "eddi-admin";

    /**
     * How many such headers are read. An agent referencing more than a handful of
     * caller-supplied connections in one turn is a config mistake, and the cap
     * keeps a hostile client from making header parsing the expensive part of a
     * request.
     */
    private static final int MAX_CONNECTION_CREDENTIALS = 16;

    /** Longest credential value read. Generous for a JWT, bounded against abuse. */
    private static final int MAX_CREDENTIAL_CHARS = 8192;

    private final SecurityIdentity securityIdentity;
    private final CurrentVertxRequest currentVertxRequest;
    private final SpaceContext spaceContext;

    @Inject
    public CallerIdentityContext(SecurityIdentity securityIdentity, CurrentVertxRequest currentVertxRequest, SpaceContext spaceContext) {
        this.securityIdentity = securityIdentity;
        this.currentVertxRequest = currentVertxRequest;
        this.spaceContext = spaceContext;
    }

    /**
     * Without a {@link SpaceContext}: every captured identity belongs to no team.
     * Test seam.
     */
    public CallerIdentityContext(SecurityIdentity securityIdentity, CurrentVertxRequest currentVertxRequest) {
        this(securityIdentity, currentVertxRequest, null);
    }

    /**
     * Read the caller from the active request.
     * <p>
     * Must be called on the request thread. Returns {@code null} when there is no
     * active request (scheduled jobs, triggers, tests) or when the caller is
     * anonymous — normal, and simply means a {@code ${caller:...}} reference cannot
     * be satisfied for this turn.
     * <p>
     * A token is not required: an authenticated request with a principal but no
     * bearer credential yields an identity whose {@link CallerIdentity#hasToken()}
     * is false, so {@code ${caller:userId}} resolves while {@code ${caller:token}}
     * still fails closed.
     *
     * @return the captured identity, or {@code null}
     */
    public CallerIdentity capture() {
        try {
            if (securityIdentity == null || securityIdentity.isAnonymous()) {
                // An anonymous request gets no identity, so any connection credential it
                // carried is dropped — deliberately: a caller that has not authenticated
                // must not be able to make EDDI spend a credential on its behalf. Said out
                // loud, because the symptom otherwise is a CALLER_SUPPLIED connection
                // failing closed while the operator can see the header going out, and
                // nothing anywhere connects the two.
                warnIfConnectionCredentialsDropped();
                return null;
            }
            // Token and principal are captured independently: an authenticated
            // request without a bearer credential still has a usable userId, and
            // requiring both would make ${caller:userId} unavailable there for no
            // reason. ${caller:token} still fails closed via hasToken().
            var credential = securityIdentity.getCredential(TokenCredential.class);
            String token = credential != null && credential.getToken() != null && !credential.getToken().isBlank()
                    ? credential.getToken()
                    : null;
            var principal = securityIdentity.getPrincipal();
            String userId = principal != null ? principal.getName() : null;
            if (token == null && (userId == null || userId.isBlank())) {
                return null;
            }
            return new CallerIdentity(token, userId, currentRequestOrigin(), captureConnectionCredentials(),
                    securityIdentity.hasRole(ADMIN_ROLE), captureTeamSubjects());
        } catch (Exception e) {
            // No active request context — nothing to capture. Not an error.
            LOGGER.debugf("No caller identity to capture: %s", e.getMessage());
            return null;
        }
    }

    /**
     * The team subjects on the request's token, by the one shared derivation
     * ({@link CallerSpaces#teamSubjectsOf(CallerSpaces)} over
     * {@link SpaceContext#current()}) that {@code ResourceAccessGuard} also uses.
     * <p>
     * Taken here, at the request boundary, because nowhere later can: a tool runs
     * on a worker or virtual thread with no request context, where
     * {@code SpaceContext} has no token to read. The snapshot is never refreshed
     * during the turn, and nothing falls back to the user directory's last-seen
     * memberships when it is empty — empty means "no team" and team features fail
     * closed.
     * <p>
     * Its own boundary, for the same reason as
     * {@link #captureConnectionCredentials()}: a groups claim that cannot be read
     * must cost the caller their teams, not their token.
     */
    private List<String> captureTeamSubjects() {
        if (spaceContext == null) {
            return List.of();
        }
        try {
            return CallerSpaces.teamSubjectsOf(spaceContext.current());
        } catch (Exception e) {
            LOGGER.debugf("Could not read the caller's team subjects: %s", e.getMessage());
            return List.of();
        }
    }

    /**
     * Credentials the caller supplied for {@code CALLER_SUPPLIED} connections, read
     * from repeated {@value #CONNECTION_CREDENTIAL_HEADER} headers.
     * <p>
     * Each header line is {@code <connectionName> <credential value>} — the
     * connection name up to the first space, everything after it the whole header
     * value to send. Splitting on the first space rather than parsing a delimiter
     * keeps values containing spaces ({@code "Bearer abc"}) intact without an
     * escaping scheme.
     * <p>
     * A header rather than a body field because the carrier must be one the
     * conversation store never sees: the request body becomes conversation input.
     * <p>
     * Malformed and duplicate entries are <em>dropped</em>, not guessed at. A
     * duplicate name silently resolving to whichever line iterated last would
     * decide by ordering which of two credentials a call is made with, so both are
     * dropped and the connection fails closed with a message the operator can act
     * on — louder than sending one of them and hoping it was the right one.
     */
    private Map<String, String> captureConnectionCredentials() {
        try {
            return readConnectionCredentials();
        } catch (Exception e) {
            // Its own boundary, not the caller's. capture() answers a failure by
            // returning no identity at all, and letting a header-parsing problem take
            // that path would drop the caller's TOKEN too — turning a bad credential
            // header into a broken ${caller:token} somewhere unrelated.
            LOGGER.warnf("Could not read %s headers: %s", CONNECTION_CREDENTIAL_HEADER, e.getMessage());
            return Map.of();
        }
    }

    /**
     * Say so when an unauthenticated request carried connection credentials. Never
     * logs the values, and never the connection names either — the header is
     * attacker-controllable on an anonymous path, so its content does not belong in
     * a log line.
     */
    private void warnIfConnectionCredentialsDropped() {
        try {
            var current = currentVertxRequest.getCurrent();
            if (current == null) {
                return;
            }
            var lines = current.request().headers().getAll(CONNECTION_CREDENTIAL_HEADER);
            if (lines != null && !lines.isEmpty()) {
                LOGGER.warnf("Ignoring %d %s header(s): the request is not authenticated, and a connection credential is only accepted "
                        + "from an authenticated caller.", lines.size(), CONNECTION_CREDENTIAL_HEADER);
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not inspect %s headers on an anonymous request: %s", CONNECTION_CREDENTIAL_HEADER, e.getMessage());
        }
    }

    private Map<String, String> readConnectionCredentials() {
        var current = currentVertxRequest.getCurrent();
        if (current == null) {
            return Map.of();
        }
        List<String> lines = current.request().headers().getAll(CONNECTION_CREDENTIAL_HEADER);
        if (lines == null || lines.isEmpty()) {
            return Map.of();
        }
        if (lines.size() > MAX_CONNECTION_CREDENTIALS) {
            LOGGER.warnf("Ignoring %s headers: %d supplied, at most %d are read.", CONNECTION_CREDENTIAL_HEADER, lines.size(),
                    MAX_CONNECTION_CREDENTIALS);
            return Map.of();
        }
        var credentials = new HashMap<String, String>();
        var duplicated = new HashSet<String>();
        for (String line : lines) {
            if (line == null) {
                continue;
            }
            int split = line.indexOf(' ');
            if (split <= 0 || split == line.length() - 1) {
                LOGGER.warnf("Ignoring a malformed %s header: expected '<connectionName> <value>'.", CONNECTION_CREDENTIAL_HEADER);
                continue;
            }
            String name = line.substring(0, split).trim();
            String value = line.substring(split + 1).trim();
            if (name.isEmpty() || value.isEmpty() || value.length() > MAX_CREDENTIAL_CHARS) {
                LOGGER.warnf("Ignoring a %s header with an empty name, an empty value, or a value over %d characters.",
                        CONNECTION_CREDENTIAL_HEADER, MAX_CREDENTIAL_CHARS);
                continue;
            }
            if (credentials.put(name, value) != null) {
                duplicated.add(name);
            }
        }
        for (String name : duplicated) {
            // Never resolve a duplicate by ordering — see the note above.
            credentials.remove(name);
            LOGGER.warnf("Ignoring the credentials for connection '%s': it was supplied more than once and only one can be sent.", name);
        }
        return credentials;
    }

    /**
     * The normalized {@code scheme://host:port} the caller addressed
     * ({@link OriginMatcher#normalize(String, String, int)}).
     * <p>
     * Taken from the inbound request rather than configuration so the token is only
     * ever sent back to the exact origin the caller already trusted it to.
     */
    private String currentRequestOrigin() {
        try {
            var current = currentVertxRequest.getCurrent();
            if (current == null) {
                return null;
            }
            var request = current.request();
            return OriginMatcher.normalize(request.scheme(), request.authority() != null ? request.authority().host() : null,
                    request.authority() != null ? request.authority().port() : -1);
        } catch (Exception e) {
            LOGGER.debugf("Could not determine request origin: %s", e.getMessage());
            return null;
        }
    }

    /** Bind an identity to the current thread for the duration of a turn. */
    public void bind(CallerIdentity identity) {
        if (identity == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(identity);
        }
    }

    /**
     * Clear the binding.
     * <p>
     * Always call this in a {@code finally} — the thread goes back to a pool that
     * serves other users.
     */
    public void clear() {
        CURRENT.remove();
        APPROVER.remove();
    }

    /** The identity bound to this thread, or {@code null}. */
    public CallerIdentity current() {
        return CURRENT.get();
    }

    /**
     * The turn's other binding, carried alongside the caller by {@link #propagate}.
     * <p>
     * Stateless over a static {@link ThreadLocal}, so a private instance is the
     * same context CDI injects everywhere else. Held here rather than injected so
     * that a {@code CallerIdentityContext} built by hand in a test still carries
     * both.
     */
    private static final ResolutionPrincipalContext PRINCIPALS = new ResolutionPrincipalContext();

    /**
     * Wrap work that will run on another thread so it keeps <em>everything</em>
     * this thread's turn has bound: the current caller, the current
     * {@link ResolutionPrincipal}, the approver and the {@link ExecutingChain}
     * (without which a tool call on another thread could never release
     * {@code ${caller:token}}).
     * <p>
     * Used where the pipeline hands work to a further executor — a model cascade
     * step, a fire-and-forget batch — which would otherwise lose the bindings and
     * make a {@code ${caller:token}} reference or a {@code PER_USER} connection
     * fail closed for no reason the config author could see. Both travel together
     * deliberately: they used to be propagated one at a time, and the one that was
     * forgotten refused every per-user credential inside a cascade with advice
     * about scheduled runs. A wrapper that carries only one of the two is the drift
     * this method exists to prevent — add the next binding here, not at the call
     * sites.
     * <p>
     * The explicit {@link #withIdentity} overloads carry only the caller, on
     * purpose: their callers either dispatch from a request thread, where the
     * member conversation binds its own principal from stored memory, or compose
     * with {@code ResolutionPrincipalContext#withPrincipal} themselves (the HITL
     * resume, where the two identities are different people).
     */
    public <T> Callable<T> propagate(Callable<T> work) {
        return withIdentity(currentForDispatch(), withApprover(approver(), withExecutingChain(currentExecutingChain(), PRINCIPALS.propagate(work))));
    }

    /** {@link #propagate(Callable)} for work dispatched as a {@link Runnable}. */
    public Runnable propagate(Runnable work) {
        return withIdentity(currentForDispatch(), withApprover(approver(), withExecutingChain(currentExecutingChain(), PRINCIPALS.propagate(work))));
    }

    // ─── The agent and workflow whose tasks are running ────────────────────────

    /**
     * The {@link ExecutingChain} of this thread's turn — what
     * {@code ${caller:token}} would be released from. See
     * {@link CallerTokenChainPolicy}.
     */
    private static final ThreadLocal<ExecutingChain> EXECUTING = new ThreadLocal<>();

    /** The chain bound to this thread, or {@code null}. */
    public static ExecutingChain currentExecutingChain() {
        return EXECUTING.get();
    }

    /**
     * Binds {@code chain} (or nothing, for {@code null}) and returns what was bound
     * before, for the caller to restore in a {@code finally}.
     */
    public static ExecutingChain bindExecutingChain(ExecutingChain chain) {
        ExecutingChain previous = EXECUTING.get();
        if (chain == null) {
            EXECUTING.remove();
        } else {
            EXECUTING.set(chain);
        }
        return previous;
    }

    /**
     * Bind {@code chain} around {@code work}, restoring the previous binding
     * afterwards.
     */
    public static <T> Callable<T> withExecutingChain(ExecutingChain chain, Callable<T> work) {
        return () -> {
            ExecutingChain previous = bindExecutingChain(chain);
            try {
                return work.call();
            } finally {
                bindExecutingChain(previous);
            }
        };
    }

    /**
     * {@link #withExecutingChain(ExecutingChain, Callable)} for a {@link Runnable}.
     */
    public static Runnable withExecutingChain(ExecutingChain chain, Runnable work) {
        return () -> {
            ExecutingChain previous = bindExecutingChain(chain);
            try {
                work.run();
            } finally {
                bindExecutingChain(previous);
            }
        };
    }

    // ─── The approver of a HITL resume ─────────────────────────────────────────

    /**
     * The person who approved the tool calls a resumed turn is about to replay,
     * when that person is NOT the conversation's owner.
     * <p>
     * A separate binding from {@link #CURRENT} on purpose. A resumed turn runs with
     * no caller when somebody other than the owner approved it — see
     * {@code ConversationHitlService#resumeConversation} — because the approver saw
     * the gated calls and nothing else: every other call the turn makes, including
     * everything after a RULE pause, was never shown to them. Only the resume loop
     * promotes this to the caller, and only around the execution of a call the
     * approver explicitly approved ({@link #callAsApprover}).
     */
    private static final ThreadLocal<CallerIdentity> APPROVER = new ThreadLocal<>();

    /** The approver bound to this thread, or {@code null}. */
    public CallerIdentity approver() {
        return APPROVER.get();
    }

    /**
     * Bind {@code approver} (or nothing, for {@code null}) around {@code work},
     * restoring the previous binding afterwards — the same contract as
     * {@link #withIdentity(CallerIdentity, Callable)}.
     */
    public <T> Callable<T> withApprover(CallerIdentity approver, Callable<T> work) {
        return () -> {
            final CallerIdentity previous = APPROVER.get();
            bindApprover(approver);
            try {
                return work.call();
            } finally {
                bindApprover(previous);
            }
        };
    }

    /** {@link #withApprover(CallerIdentity, Callable)} for a {@link Runnable}. */
    public Runnable withApprover(CallerIdentity approver, Runnable work) {
        return () -> {
            final CallerIdentity previous = APPROVER.get();
            bindApprover(approver);
            try {
                work.run();
            } finally {
                bindApprover(previous);
            }
        };
    }

    /**
     * Run {@code work} — the execution of ONE human-approved tool call — as the
     * approver, when an approver is bound; otherwise under whatever caller the turn
     * already has (which is the approver themselves when they own the
     * conversation).
     */
    public <T> T callAsApprover(Supplier<T> work) {
        CallerIdentity approver = APPROVER.get();
        if (approver == null) {
            return work.get();
        }
        return withIdentitySupplying(approver, work).get();
    }

    /**
     * Whether {@code identity} is the user {@code userId} — the test for "the
     * approver owns the conversation they are deciding". Anonymous identities and
     * ownerless conversations never match.
     */
    public static boolean isSameUser(CallerIdentity identity, String userId) {
        return identity != null && identity.userId() != null && !identity.userId().isBlank()
                && identity.userId().equals(userId);
    }

    /**
     * Binds the approver <em>without their teams</em>
     * ({@link CallerIdentity#withoutTeamSubjects()}). The approver acts with their
     * own token on the calls they approved, but the turn is the owner's: a team the
     * approver belongs to must not admit the owner's turn to anything, so their
     * memberships never reach {@link #callAsApprover} — the one place this binding
     * becomes the caller.
     */
    private static void bindApprover(CallerIdentity approver) {
        if (approver == null) {
            APPROVER.remove();
        } else {
            APPROVER.set(approver.withoutTeamSubjects());
        }
    }

    /**
     * The caller for work about to be dispatched, wherever we happen to be.
     * <p>
     * Prefers the active request (the dispatch happens on the REST thread, as when
     * a group discussion is kicked off) and falls back to the binding already on
     * this thread (the dispatch happens mid-pipeline, as in a model cascade).
     */
    public CallerIdentity captureOrCurrent() {
        var captured = capture();
        CallerIdentity identity = captured != null ? captured : current();
        // Applied to whatever was found, the request's own identity included: a group
        // run synchronously on a request thread captures the request, and a binding
        // made underneath would never be seen.
        return identity != null && isCredentialsWithheld() ? identity.withoutCredentials() : identity;
    }

    // ─── Turns started by a call somebody else approved ────────────────────────

    /**
     * Request header EDDI adds to every outbound request it makes while an approver
     * is bound ({@link #approver()}): the request is, or runs next to, a tool call
     * that somebody other than the conversation's owner approved. An EDDI that
     * receives it starts turns with no caller ({@link #callerForStartedTurn()}),
     * whatever token the request authenticates with — the approver saw this one
     * call, not what a conversation it starts goes on to do. Sent to every target,
     * like {@code TurnOrigin#HEADER}, because EDDI cannot reliably recognise itself
     * behind another host name. Its presence counts, not its value, and it only
     * ever takes the caller away, so forging it gains nothing.
     */
    public static final String STARTED_TURNS_CALLERLESS_HEADER = "X-Eddi-Started-Turns-Callerless";

    /**
     * Whether an approver is bound to this thread; see
     * {@link #STARTED_TURNS_CALLERLESS_HEADER}.
     */
    public static boolean approverBoundHere() {
        return APPROVER.get() != null;
    }

    /**
     * The caller a conversation turn or group discussion <em>started</em> now runs
     * as: {@link #captureOrCurrent()}, except that there is none when the start
     * comes from inside a turn somebody other than its owner approved (an approver
     * is bound), or from a request that says so
     * ({@link #STARTED_TURNS_CALLERLESS_HEADER}). The approver's identity covers
     * the call they were shown; a turn that call starts works on input they never
     * saw. {@code null} rather than an identity without credentials, so
     * {@code ${caller:userId}} is not the approver either.
     */
    public CallerIdentity callerForStartedTurn() {
        if (startsTurnsCallerless()) {
            return null;
        }
        return captureOrCurrent();
    }

    /**
     * Whether whatever is started <em>or resumed</em> from here runs with no
     * caller: an approver is bound to this thread, or the request served on it
     * carries {@link #STARTED_TURNS_CALLERLESS_HEADER}. A decision on a paused
     * conversation or discussion made from here stays a valid decision; the turn it
     * resumes carries nobody's credentials, not even for the calls it approves.
     */
    public boolean startsTurnsCallerless() {
        return APPROVER.get() != null || requestStartsTurnsCallerless();
    }

    /**
     * Whether the request served on this thread carries
     * {@link #STARTED_TURNS_CALLERLESS_HEADER}. No request (a pool thread, a
     * scheduler, a unit test) carries none.
     */
    boolean requestStartsTurnsCallerless() {
        try {
            var current = currentVertxRequest == null ? null : currentVertxRequest.getCurrent();
            return current != null && current.request() != null && current.request().headers().contains(STARTED_TURNS_CALLERLESS_HEADER);
        } catch (Exception e) {
            // No active request context: nothing was received on this thread.
            return false;
        }
    }

    /**
     * Wrap a group discussion that a tool call starts on a thread of its own. As
     * {@link #propagate(Callable)}, except that where started turns are callerless
     * ({@link #startsTurnsCallerless()}: a bound approver, or a request that says
     * so) the discussion carries neither the caller nor the approver: its member
     * turns run with no caller, like any other turn started from there.
     */
    public <T> Callable<T> propagateToStartedDiscussion(Callable<T> work) {
        if (!startsTurnsCallerless()) {
            return propagate(work);
        }
        return propagate(withIdentity(null, withApprover(null, work)));
    }

    // ─── Credentials withheld for work no author vouched for ───────────────────

    /**
     * Set while this thread runs work whose assembly no
     * {@code eddi.caller-identity.author-roles} holder vouched for — a member turn
     * of a group an editor saved ({@code CallerTokenChainPolicy}). Every identity
     * {@link #captureOrCurrent} hands out meanwhile carries no token and no
     * connection credentials, and so does every turn and thread dispatched from
     * here, because they all capture through it (or {@link #propagate} it).
     */
    private static final ThreadLocal<Boolean> CREDENTIALS_WITHHELD = new ThreadLocal<>();

    /**
     * The bound identity as work dispatched from here should carry it: without
     * credentials while they are withheld on this thread.
     */
    private CallerIdentity currentForDispatch() {
        CallerIdentity identity = current();
        return identity != null && isCredentialsWithheld() ? identity.withoutCredentials() : identity;
    }

    /** Whether credentials are withheld on this thread; see above. */
    public static boolean isCredentialsWithheld() {
        return Boolean.TRUE.equals(CREDENTIALS_WITHHELD.get());
    }

    /** Work that may throw what its caller declares. */
    @FunctionalInterface
    public interface WithheldWork<T, E extends Exception> {
        T run() throws E;
    }

    /**
     * Runs {@code work} with credentials withheld when {@code withhold} is true,
     * restoring the previous state afterwards; just runs it otherwise. Never lifts
     * a withholding an enclosing caller set.
     */
    public static <T, E extends Exception> T withCredentialsWithheldIf(boolean withhold, WithheldWork<T, E> work) throws E {
        try (WithheldBinding binding = withholdIf(withhold)) {
            return work.run();
        }
    }

    /** Ends what {@link #withholdIf} began. */
    public interface WithheldBinding extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * {@link #withCredentialsWithheldIf} for a try-with-resources around inline
     * work.
     */
    public static WithheldBinding withholdIf(boolean withhold) {
        if (!withhold || isCredentialsWithheld()) {
            return () -> {
            };
        }
        CREDENTIALS_WITHHELD.set(Boolean.TRUE);
        return CREDENTIALS_WITHHELD::remove;
    }

    /**
     * Bind an explicit identity around work that will run on another thread.
     * <p>
     * A {@code null} identity is <em>not</em> a no-op: it binds null, so work that
     * is deliberately unauthenticated cannot observe a caller left on a pooled
     * thread by whatever ran there before. The previous binding is restored rather
     * than cleared, so a nested wrapper does not wipe the outer one.
     * <p>
     * The org binding travels with the identity (plan §6.3): the wrapper captures
     * the creating thread's org and restores it where the work runs, through
     * {@link OrgPropagation}. Run inline on the creating thread, that is a no-op.
     * Every identity wrapper carries it, for the reason {@link #propagate} gives.
     * So does the {@linkplain #isCredentialsWithheld() withholding} of the creating
     * thread, which work without a caller has no identity to carry.
     */
    public <T> Callable<T> withIdentity(CallerIdentity identity, Callable<T> work) {
        final boolean withheld = isCredentialsWithheld();
        return OrgPropagation.wrap(() -> withCredentialsWithheldIf(withheld, () -> {
            final CallerIdentity previous = current();
            bind(identity);
            try {
                return work.call();
            } finally {
                bind(previous);
            }
        }));
    }

    /** {@link #withIdentity(CallerIdentity, Callable)} for a {@link Runnable}. */
    public Runnable withIdentity(CallerIdentity identity, Runnable work) {
        return withIdentitySupplying(identity, () -> {
            work.run();
            return null;
        })::get;
    }

    /**
     * {@link #withIdentity(CallerIdentity, Callable)} for a {@link Supplier}, as
     * used by {@code CompletableFuture.supplyAsync}.
     * <p>
     * Named apart from the {@code withIdentity} overloads deliberately: a
     * value-returning lambda satisfies both {@link Callable} and {@link Supplier},
     * so same-named overloads are ambiguous at every call site.
     */
    public <T> Supplier<T> withIdentitySupplying(CallerIdentity identity, Supplier<T> work) {
        final boolean withheld = isCredentialsWithheld();
        return OrgPropagation.wrapSupplier(() -> withCredentialsWithheldIf(withheld, () -> {
            final CallerIdentity previous = current();
            bind(identity);
            try {
                return work.get();
            } finally {
                bind(previous);
            }
        }));
    }
}
