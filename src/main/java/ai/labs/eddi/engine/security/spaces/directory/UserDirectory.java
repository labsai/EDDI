/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces.directory;

import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.SpaceContext;
import ai.labs.eddi.engine.security.spaces.Subjects;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Who has signed in to this deployment, and what people mean when they type a
 * name into a share box.
 *
 * <h3>Why sharing needs this</h3> EDDI stores one identifier per person — the
 * principal, which with Keycloak is the username. People know each other by
 * name and email. Before this existed, a grant was accepted for whatever string
 * arrived, so sharing with {@code carol@example.com} when carol's principal is
 * {@code carol} stored a grant that matched nobody and answered 200. A typo did
 * the same. Every share now resolves to a principal the directory has actually
 * seen, or is refused with a message that says why.
 *
 * <h3>Emails resolve only when verified</h3> An identity provider that lets
 * people edit their own profile lets them claim any address. Resolving a share
 * through an unverified email would hand every grant made to
 * {@code ceo@example.com} to whoever typed that into their profile first. The
 * grant itself is always stored against the principal, never the email.
 *
 * <h3>A person must have signed in once</h3> EDDI has no other source of
 * accounts — it does not query the identity provider — so somebody who has
 * never opened EDDI cannot be found. The refusal says so, because "no such
 * user" for a colleague who plainly exists reads as a bug.
 *
 * <h3>Recording is cheap by construction</h3> The directory is written at most
 * once per principal per {@link #RECORD_INTERVAL} per instance, and only when
 * something about the person changed, on a worker thread — never on the request
 * path.
 */
@ApplicationScoped
public class UserDirectory {

    private static final Logger LOGGER = Logger.getLogger(UserDirectory.class);

    /** How often one instance re-records the same unchanged principal. */
    static final Duration RECORD_INTERVAL = Duration.ofMinutes(10);

    /** Upper bound on any directory listing, whatever a client asks for. */
    public static final int MAX_RESULTS = 25;

    /**
     * Shortest query that searches people at all. Three characters, not one: a
     * one-letter prefix, repeated for every letter, lists the whole directory.
     */
    public static final int MIN_USER_QUERY = 3;

    /**
     * Whether the directory is on. Unset, it follows workspace enforcement: a
     * deployment that does not enforce workspaces has nothing to share, so it keeps
     * no directory of its users either.
     */
    public static final String ENABLED_PROPERTY = "eddi.workspaces.directory.enabled";

    /**
     * How long after a person's last recorded sign-in the directory stops counting
     * them as a member of any team — a {@link Duration}; unset means never.
     * <p>
     * The directory learns a person's teams from their token and has no other
     * signal: somebody removed from a team who never signs in again would otherwise
     * stay suggested, with their email, to their former teammates indefinitely.
     * Past the window they are left out of team-scoped suggestions and their email
     * is no longer shown to teammates. The entry is hidden, not deleted — the next
     * sign-in re-records it from the then-current token — and it still resolves a
     * share typed by exact username or verified email, and still labels grants.
     * <p>
     * This is directory visibility only. Whether somebody's grants work is decided
     * against their live token on every request and is untouched by it.
     */
    public static final String STALE_AFTER_PROPERTY = "eddi.workspaces.directory.stale-after";

    /**
     * Shortest {@value #STALE_AFTER_PROPERTY} honoured. {@code lastSeen} is
     * refreshed only about every {@link #RECORD_INTERVAL} while somebody is active,
     * so a window near that would hide people who are signed in right now.
     */
    static final Duration MIN_STALE_AFTER = Duration.ofHours(1);

    /**
     * Longest {@value #STALE_AFTER_PROPERTY} honoured — a century. Longer values
     * would put the cutoff before what the stores can hold (PostgreSQL's
     * {@code timestamptz} starts in 4713 BC) or overflow {@link Instant} itself,
     * and mean "never" in practice anyway.
     */
    static final Duration MAX_STALE_AFTER = Duration.ofDays(36_500);

    private final IUserDirectoryStore store;
    private final SecurityIdentity identity;
    private final SpaceContext spaceContext;
    private final WorkspaceSettings settings;
    private final ManagedExecutor executor;
    private final boolean enabled;
    private final boolean exposeEmail;
    /** {@value #STALE_AFTER_PROPERTY}, or {@code null} for never. */
    private final Duration staleAfter;
    private final Clock clock;

    /** principal → fingerprint of what was last recorded. */
    private final Cache<String, Integer> recorded = Caffeine.newBuilder().expireAfterWrite(RECORD_INTERVAL).maximumSize(50_000).build();

    /** principal → entry, for labelling rows without a query per row. */
    private final Cache<String, Optional<DirectoryUser>> labels = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(2))
            .maximumSize(20_000).build();

    /**
     * @param enabled
     *            {@value #ENABLED_PROPERTY}; unset follows
     *            {@link WorkspaceSettings#isEnforcing()}
     * @param staleAfter
     *            {@value #STALE_AFTER_PROPERTY}; unset means never
     */
    @Inject
    public UserDirectory(IUserDirectoryStore store, SecurityIdentity identity, SpaceContext spaceContext, WorkspaceSettings settings,
            ManagedExecutor executor, @ConfigProperty(name = ENABLED_PROPERTY) Optional<Boolean> enabled,
            @ConfigProperty(name = "eddi.workspaces.directory.expose-email", defaultValue = "true") boolean exposeEmail,
            @ConfigProperty(name = STALE_AFTER_PROPERTY) Optional<Duration> staleAfter) {
        this(store, identity, spaceContext, settings, executor, enabled.orElseGet(settings::isEnforcing), exposeEmail,
                staleAfter.orElse(null), Clock.systemUTC());
    }

    /**
     * With the switch decided by the caller and no stale-after window. Test seam.
     */
    public UserDirectory(IUserDirectoryStore store, SecurityIdentity identity, SpaceContext spaceContext, WorkspaceSettings settings,
            ManagedExecutor executor, boolean enabled, boolean exposeEmail) {
        this(store, identity, spaceContext, settings, executor, enabled, exposeEmail, null, Clock.systemUTC());
    }

    /** Everything decided by the caller, clock included. Test seam. */
    public UserDirectory(IUserDirectoryStore store, SecurityIdentity identity, SpaceContext spaceContext, WorkspaceSettings settings,
            ManagedExecutor executor, boolean enabled, boolean exposeEmail, Duration staleAfter, Clock clock) {
        this.store = store;
        this.identity = identity;
        this.spaceContext = spaceContext;
        this.settings = settings;
        this.executor = executor;
        this.enabled = enabled;
        this.exposeEmail = exposeEmail;
        this.staleAfter = validStaleAfter(staleAfter);
        this.clock = clock;
    }

    /**
     * A * zero or negative window is read as "never", one shorter than
     * {@link #MIN_STALE_AFTER} is raised to it and one longer than
     * {@link #MAX_STALE_AFTER} lowered to it, each with a warning — rather than
     * failing, because this bean is created lazily and a refusal would surface as a
     * failed request, not a failed boot.
     */
    private static Duration validStaleAfter(Duration configured) {
        if (configured == null) {
            return null;
        }
        if (configured.isZero() || configured.isNegative()) {
            LOGGER.warnf("[WORKSPACES] %s=%s is not a positive duration; directory entries will never be treated as stale.",
                    STALE_AFTER_PROPERTY, configured);
            return null;
        }
        if (configured.compareTo(MIN_STALE_AFTER) < 0) {
            LOGGER.warnf("[WORKSPACES] %s=%s is shorter than the minimum %s and would hide people who are signed in right now "
                    + "(the directory refreshes a sign-in about every %s); using %s.", STALE_AFTER_PROPERTY, configured, MIN_STALE_AFTER,
                    RECORD_INTERVAL, MIN_STALE_AFTER);
            return MIN_STALE_AFTER;
        }
        if (configured.compareTo(MAX_STALE_AFTER) > 0) {
            LOGGER.warnf("[WORKSPACES] %s=%s is longer than the maximum %s; using %s.", STALE_AFTER_PROPERTY, configured, MAX_STALE_AFTER,
                    MAX_STALE_AFTER);
            return MAX_STALE_AFTER;
        }
        return configured;
    }

    /**
     * The earliest {@code lastSeen} that still counts as a current team member, or
     * {@code null} when no {@value #STALE_AFTER_PROPERTY} window is set. Truncated
     * to milliseconds, the precision MongoDB stores, so the store query and the
     * in-memory check draw the line at the same instant.
     */
    Instant visibleSince() {
        return staleAfter == null ? null : clock.instant().minus(staleAfter).truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * Whether {@code user} was seen at or after {@code since}; always, when
     * {@code since} is null. An entry with no {@code lastSeen} cannot show it is
     * current, so under a window it is not.
     */
    private static boolean seenSince(DirectoryUser user, Instant since) {
        return since == null || (user.lastSeen() != null && !user.lastSeen().isBefore(since));
    }

    /**
     * Whether the directory is in use: switched on, and authentication is on so
     * there is somebody to record.
     */
    public boolean isActive() {
        return enabled && settings.isStampingOwnership();
    }

    // --- Recording ----------------------------------------------------------

    /**
     * Records the current caller if anything about them changed since this instance
     * last did. Never blocks the caller and never throws.
     */
    public void recordCurrentCaller() {
        if (!isActive()) {
            return;
        }
        DirectoryUser observed;
        try {
            observed = observeCurrentCaller();
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "Could not read the caller's profile for the user directory");
            return;
        }
        if (observed == null) {
            return;
        }
        int fingerprint = Objects.hash(observed.subject(), observed.username(), observed.email(), observed.emailVerified(),
                observed.displayName(), observed.teams());
        Integer previous = recorded.getIfPresent(observed.principal());
        if (previous != null && previous == fingerprint) {
            return;
        }
        recorded.put(observed.principal(), fingerprint);
        try {
            // the write runs later on another thread: carry the caller's org binding there
            executor.execute(OrgPropagation.wrap(() -> write(observed)));
        } catch (RuntimeException e) {
            // A rejected task is not worth failing a request over; forget the
            // fingerprint so the next request tries again.
            recorded.invalidate(observed.principal());
            LOGGER.debugf(e, "Could not schedule a user directory update");
        }
    }

    private void write(DirectoryUser observed) {
        try {
            Optional<DirectoryUser> existing = store.find(observed.principal());
            existing.ifPresent(before -> warnOnReusedPrincipal(before, observed));
            store.upsert(observed);
            labels.invalidate(observed.principal());
        } catch (RuntimeException e) {
            recorded.invalidate(observed.principal());
            LOGGER.warnf("Could not record '%s' in the user directory: %s", sanitize(observed.principal()), e.getMessage());
        }
    }

    /**
     * A principal whose token {@code sub} changed belongs to a different account
     * than it used to — a deleted and re-created user, or a renamed one whose old
     * name was handed to somebody else. Every grant and every resource owned by
     * that principal now reaches the new account. EDDI cannot tell a rename from a
     * takeover, so it says so loudly and leaves the decision to an administrator.
     */
    private static void warnOnReusedPrincipal(DirectoryUser before, DirectoryUser now) {
        if (before.subject() != null && now.subject() != null && !before.subject().equals(now.subject())) {
            LOGGER.warnf("[WORKSPACES] Principal '%s' now signs in as a different account than before (token subject changed). "
                    + "Everything owned by or shared with '%s' is reachable by the new account. If that is not intended, "
                    + "transfer ownership and revoke its grants.", sanitize(now.principal()), sanitize(now.principal()));
        }
    }

    /** The caller as their token describes them, or {@code null} when anonymous. */
    DirectoryUser observeCurrentCaller() {
        String principal = spaceContext.currentPrincipal();
        if (principal == null) {
            return null;
        }
        String subject = null;
        String username = null;
        String email = null;
        boolean emailVerified = false;
        String name = null;
        if (identity.getPrincipal() instanceof JsonWebToken jwt) {
            subject = jwt.getSubject();
            username = claimString(jwt, "preferred_username");
            email = claimString(jwt, "email");
            emailVerified = "true".equalsIgnoreCase(claimString(jwt, "email_verified"));
            name = claimString(jwt, "name");
        }
        List<String> teams = new ArrayList<>();
        for (String group : spaceContext.currentGroupPaths()) {
            String team = Subjects.team(group);
            if (team != null) {
                teams.add(team);
            }
        }
        Instant now = Instant.now();
        return new DirectoryUser(principal.trim(), subject, username, email, emailVerified, name, teams, now, now);
    }

    private static String claimString(JsonWebToken jwt, String claim) {
        Object value = jwt.getClaim(claim);
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        // jakarta.json string values stringify with their quotes.
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            text = text.substring(1, text.length() - 1);
        }
        return text.isEmpty() ? null : text;
    }

    // --- Resolving what people type ------------------------------------------

    /**
     * Turns what a person typed into the subject a grant is stored under.
     * <p>
     * Accepts {@code team:<group>}, {@code user:<name>}, or a bare name or email. A
     * user is found by exact principal, then by username, then by verified email.
     * <p>
     * <b>An address is never guessed between two people.</b> A sign-in name is
     * chosen by its owner and can be spelled like somebody else's email address, so
     * a bare address that is one account's principal or sign-in name and another
     * account's <em>verified</em> email is refused, naming both. The explicit
     * {@code user:<principal>} form is the way to say which: it means exactly that
     * principal whenever one exists.
     *
     * @param input
     *            what was typed
     * @param caller
     *            who is sharing — their own teams are always valid targets, even
     *            before anybody else in them has signed in
     * @param callerIsAdmin
     *            an administrator may name any team the directory knows or not
     * @return the normalised subject
     * @throws BadRequestException
     *             naming what was wrong, when the input matches nobody or more than
     *             one person
     */
    public String resolveSubject(String input, CallerSpaces caller, boolean callerIsAdmin) {
        if (input == null || input.isBlank()) {
            throw new BadRequestException("Say who to share with: a name, an email address, or team:<group>.");
        }
        String trimmed = input.trim();
        if (trimmed.startsWith(Subjects.TEAM_PREFIX)) {
            return resolveTeam(trimmed.substring(Subjects.TEAM_PREFIX.length()), caller, callerIsAdmin);
        }
        String name = trimmed.startsWith(Subjects.USER_PREFIX) ? trimmed.substring(Subjects.USER_PREFIX.length()).trim() : trimmed;
        if (!trimmed.startsWith(Subjects.USER_PREFIX) && trimmed.contains(":")) {
            throw new BadRequestException("A subject must start with 'user:' or 'team:' — was '" + trimmed + "'.");
        }
        if (name.isEmpty()) {
            throw new BadRequestException("'user:' needs a name or email address after it.");
        }
        return Subjects.user(resolve(name, trimmed.startsWith(Subjects.USER_PREFIX)));
    }

    /**
     * The principal a name or email belongs to.
     *
     * @throws BadRequestException
     *             when nobody or more than one person matches
     */
    public String resolvePrincipal(String name) {
        // "user:bob" and "bob" name the same person; a caller that passes the
        // subject form must not end up with an owner literally called "user:bob".
        String trimmed = name.trim();
        boolean explicit = trimmed.startsWith(Subjects.USER_PREFIX);
        if (explicit) {
            trimmed = Subjects.decode(trimmed.substring(Subjects.USER_PREFIX.length()).trim());
        }
        return resolve(trimmed, explicit);
    }

    /**
     * @param explicit
     *            the input was written {@code user:<name>}: an exact principal then
     *            needs no second opinion
     */
    private String resolve(String name, boolean explicit) {
        String trimmed = name.trim();
        if (!isActive()) {
            // Nothing is recorded, so nothing can be checked. The caller gets exactly
            // what it asked for, which is the behaviour before the directory existed.
            return trimmed;
        }
        Optional<DirectoryUser> exact = store.find(trimmed);
        boolean address = trimmed.contains("@");
        if (exact.isPresent() && (explicit || !address)) {
            return exact.get().principal();
        }
        List<DirectoryUser> byUsername = store.findByUsername(trimmed);
        if (address) {
            return resolveAddress(trimmed, exact, byUsername, store.findByVerifiedEmail(trimmed));
        }
        if (byUsername.size() == 1) {
            return byUsername.get(0).principal();
        }
        if (byUsername.size() > 1) {
            throw ambiguous(trimmed, byUsername);
        }
        throw new BadRequestException("Nobody called '" + trimmed + "' has signed in to EDDI yet. A person has to sign in once before "
                + "anything can be shared with them — ask them to open EDDI, then try again. Check the spelling, too.");
    }

    /**
     * The one person an address means, looked at from all three sides at once: the
     * account whose principal it is, the accounts whose sign-in name it is, and the
     * accounts whose verified email it is.
     */
    private String resolveAddress(String address, Optional<DirectoryUser> exact, List<DirectoryUser> byUsername,
                                  List<DirectoryUser> byVerifiedEmail) {
        Map<String, DirectoryUser> named = new LinkedHashMap<>();
        exact.ifPresent(user -> named.put(user.principal(), user));
        byUsername.forEach(user -> named.putIfAbsent(user.principal(), user));
        Map<String, DirectoryUser> verified = new LinkedHashMap<>();
        byVerifiedEmail.forEach(user -> verified.putIfAbsent(user.principal(), user));

        Map<String, DirectoryUser> everyone = new LinkedHashMap<>(named);
        verified.forEach(everyone::putIfAbsent);
        if (everyone.size() == 1) {
            return everyone.keySet().iterator().next();
        }
        if (everyone.isEmpty()) {
            throw new BadRequestException("Nobody with the verified email address '" + address + "' has signed in to EDDI yet. A person "
                    + "has to sign in once before anything can be shared with them — and only an address their identity provider has "
                    + "verified can be used to find them. Ask them to open EDDI, or share using their username.");
        }
        if (verified.isEmpty() || named.keySet().equals(verified.keySet())) {
            throw ambiguous(address, List.copyOf(everyone.values()));
        }
        List<String> onlyNamed = named.keySet().stream().filter(principal -> !verified.containsKey(principal)).toList();
        if (onlyNamed.isEmpty()) {
            // Several accounts hold it as their verified address, and nobody merely
            // uses it as a name: there is no "the other one" to speak of.
            throw new BadRequestException("'" + address + "' is the verified email address of more than one account, so nothing was "
                    + "shared. Say which one you mean: "
                    + String.join(" or ", verified.keySet().stream().limit(5).map(principal -> "user:" + principal).toList()) + ".");
        }
        // Different people on the two sides. Guessing would hand the share to
        // whoever picked the address as a name.
        List<String> choices = new ArrayList<>();
        verified.keySet().stream().limit(3).forEach(principal -> choices.add("user:" + principal + " (verified email address)"));
        onlyNamed.stream().limit(3).forEach(principal -> choices.add("user:" + principal + " (uses it as a sign-in name)"));
        throw new BadRequestException("'" + address + "' is a verified email address and also the sign-in name of a different account, so "
                + "nothing was shared. Say which one you mean: " + String.join(" or ", choices) + ".");
    }

    private String resolveTeam(String group, CallerSpaces caller, boolean callerIsAdmin) {
        String team = Subjects.team(group);
        if (team == null) {
            throw new BadRequestException("'team:' needs a group name after it.");
        }
        if (!isActive() || callerIsAdmin || (caller != null && caller.spaces().contains(team)) || store.teamExists(team)) {
            return team;
        }
        throw new BadRequestException("No team called '" + Subjects.normalizeGroup(group) + "' is known here. Teams come from the groups "
                + "on people's sign-in, so a team appears once one of its members has signed in to EDDI. Check the spelling.");
    }

    private static BadRequestException ambiguous(String input, List<DirectoryUser> matches) {
        List<String> principals = matches.stream().map(DirectoryUser::principal).limit(5).toList();
        return new BadRequestException("'" + input + "' matches more than one person (" + String.join(", ", principals)
                + "). Share with the exact one, e.g. user:" + principals.get(0) + ".");
    }

    // --- Labels -------------------------------------------------------------

    /**
     * Directory entries for the given principals, for showing people by name.
     * Unknown principals are absent. Served from a short cache, so a listing costs
     * at most one query.
     */
    public Map<String, DirectoryUser> lookup(Collection<String> principals) {
        Map<String, DirectoryUser> result = new HashMap<>();
        if (!isActive() || principals == null || principals.isEmpty()) {
            return result;
        }
        Set<String> missing = new LinkedHashSet<>();
        for (String principal : principals) {
            if (principal == null || principal.isBlank()) {
                continue;
            }
            Optional<DirectoryUser> cached = labels.getIfPresent(principal);
            if (cached == null) {
                missing.add(principal);
            } else {
                cached.ifPresent(user -> result.put(principal, user));
            }
        }
        if (!missing.isEmpty()) {
            try {
                Map<String, DirectoryUser> loaded = store.findAll(missing);
                for (String principal : missing) {
                    DirectoryUser user = loaded.get(principal);
                    labels.put(principal, Optional.ofNullable(user));
                    if (user != null) {
                        result.put(principal, user);
                    }
                }
            } catch (RuntimeException e) {
                // Labels are cosmetic; a directory outage must not fail a listing.
                LOGGER.debugf(e, "Could not look up directory labels");
            }
        }
        return result;
    }

    /**
     * The display label for one principal, or the principal itself when unknown.
     */
    public String labelFor(String principal) {
        if (principal == null) {
            return null;
        }
        DirectoryUser user = lookup(List.of(principal)).get(principal);
        return user == null ? principal : user.label();
    }

    /**
     * {@link #detailFor(DirectoryUser)} as {@code caller} may see it: the email
     * only to an administrator or to somebody who shares a team with the person.
     * Anyone else gets the username at most — a share dialog must not become a way
     * to read the address of whoever one has heard the name of.
     */
    public String detailFor(DirectoryUser user, CallerSpaces caller, boolean callerIsAdmin) {
        return detailFor(user, caller, callerIsAdmin, callerIsAdmin ? null : visibleSince());
    }

    /**
     * {@link #detailFor(DirectoryUser, CallerSpaces, boolean)} at a given cutoff.
     */
    private String detailFor(DirectoryUser user, CallerSpaces caller, boolean callerIsAdmin, Instant since) {
        if (user == null) {
            return null;
        }
        if (callerIsAdmin || sharesTeam(user, caller, since)) {
            return detailFor(user);
        }
        return usernameDetail(user, false);
    }

    /**
     * Whether {@code user} belongs to any team {@code caller} belongs to, as far as
     * the directory knows. Somebody not seen within {@value #STALE_AFTER_PROPERTY}
     * belongs to no team here: their recorded teams are what an old token said.
     */
    boolean sharesTeam(DirectoryUser user, CallerSpaces caller) {
        return sharesTeam(user, caller, visibleSince());
    }

    private static boolean sharesTeam(DirectoryUser user, CallerSpaces caller, Instant since) {
        if (user == null || caller == null || user.teams().isEmpty() || !seenSince(user, since)) {
            return false;
        }
        Set<String> teams = teamsOf(caller);
        return user.teams().stream().anyMatch(teams::contains);
    }

    /** The caller's team subjects, their personal space left out. */
    private static Set<String> teamsOf(CallerSpaces caller) {
        Set<String> teams = new LinkedHashSet<>();
        if (caller != null) {
            for (String space : caller.spaces()) {
                if (space != null && space.startsWith(Subjects.TEAM_PREFIX)) {
                    teams.add(space);
                }
            }
        }
        return teams;
    }

    /** The secondary line shown under a person's name: their email, if exposed. */
    public String detailFor(DirectoryUser user) {
        if (user == null) {
            return null;
        }
        if (exposeEmail && user.email() != null) {
            return user.email();
        }
        return usernameDetail(user, exposeEmail);
    }

    /**
     * The username as a secondary line, when it adds to the label. A username that
     * is itself an email address is one, and is shown only where an address may be
     * ({@code emailAllowed}): an account whose username is its address would
     * otherwise be exactly as exposed as before.
     */
    private static String usernameDetail(DirectoryUser user, boolean emailAllowed) {
        String username = user.username();
        if (username == null || username.isBlank() || username.equals(user.label())) {
            return null;
        }
        return emailAllowed || !DirectoryUser.emailForm(username) ? username : null;
    }

    // --- Search -------------------------------------------------------------

    /**
     * One suggestion for a share box.
     *
     * @param subject
     *            what to send back as the share's {@code subject}
     * @param kind
     *            {@code user} or {@code team}
     * @param label
     *            the name to show
     * @param detail
     *            a secondary line — email for a person, when the deployment exposes
     *            it
     */
    public record Match(String subject, String kind, String label, String detail) {
    }

    /**
     * Suggestions for a share box: the caller's own teams and known teams whose
     * name starts with {@code query}, then people whose name, username or email
     * does.
     * <p>
     * The caller themselves is left out — sharing with yourself is never what
     * anybody means.
     *
     * <h3>What a non-administrator is shown</h3> The directory holds everybody who
     * ever signed in, chat-only customers included, so an open prefix search lists
     * every name and email address on the deployment. A non-administrator is
     * therefore offered only their own teams, and only people who share one of
     * those teams with them; people are searched from {@value #MIN_USER_QUERY}
     * characters on. Sharing with anybody else still works by typing their exact
     * username, verified email or {@code team:<name>} — {@link #resolveSubject} is
     * unchanged — they are only not suggested.
     *
     * @param callerIsAdmin
     *            an administrator is offered every known team and every person
     */
    public List<Match> search(String query, int limit, CallerSpaces caller, boolean callerIsAdmin) {
        int bounded = Math.max(1, Math.min(limit, MAX_RESULTS));
        String q = query == null ? "" : query.trim();
        String teamQuery = q.startsWith(Subjects.TEAM_PREFIX) ? q.substring(Subjects.TEAM_PREFIX.length()) : q;
        String userQuery = q.startsWith(Subjects.USER_PREFIX) ? q.substring(Subjects.USER_PREFIX.length()) : q;
        Map<String, Match> matches = new LinkedHashMap<>();

        if (!q.startsWith(Subjects.USER_PREFIX)) {
            String lowered = DirectoryUser.lower(teamQuery);
            if (caller != null) {
                for (String space : caller.spaces()) {
                    if (space.startsWith(Subjects.TEAM_PREFIX) && teamName(space).toLowerCase(Locale.ROOT).startsWith(lowered)) {
                        matches.put(space, teamMatch(space));
                    }
                }
            }
            if (isActive() && callerIsAdmin) {
                try {
                    for (String team : store.searchTeams(teamQuery, bounded)) {
                        matches.putIfAbsent(team, teamMatch(team));
                    }
                } catch (RuntimeException e) {
                    LOGGER.debugf(e, "Could not search directory teams");
                }
            }
        }

        if (isActive() && !q.startsWith(Subjects.TEAM_PREFIX) && userQuery.length() >= MIN_USER_QUERY) {
            Set<String> self = caller == null ? Set.of() : caller.selfPrincipals();
            Set<String> callerTeams = teamsOf(caller);
            // One cutoff for the query, the re-check and the detail, so all three draw
            // the same line. An administrator's search is not windowed and needs none.
            Instant since = callerIsAdmin ? null : visibleSince();
            try {
                List<DirectoryUser> found;
                if (callerIsAdmin) {
                    // An administrator is offered everybody recorded, stale or not —
                    // the directory is theirs to manage, and the window governs only
                    // what teammates are shown of each other.
                    found = store.search(userQuery, bounded + 1);
                } else if (callerTeams.isEmpty()) {
                    found = List.of();
                } else {
                    found = store.searchWithinTeams(userQuery, callerTeams, since, bounded + 1);
                }
                for (DirectoryUser user : found) {
                    if (self.contains(user.principal()) || !searchableBy(user, userQuery)
                            || (!callerIsAdmin && !sharesTeam(user, caller, since))) {
                        continue;
                    }
                    String subject = Subjects.user(user.principal());
                    matches.putIfAbsent(subject, new Match(subject, "user", user.label(), detailFor(user, caller, callerIsAdmin, since)));
                }
            } catch (RuntimeException e) {
                LOGGER.debugf(e, "Could not search the user directory");
            }
        }
        return matches.values().stream().limit(bounded).toList();
    }

    /**
     * Whether {@code user} may be suggested for {@code query}. A match on the name,
     * username or principal always may. A match on the email address alone only
     * when the deployment shows emails and the provider verified this one —
     * otherwise typing a prefix would answer "does anybody here have an address
     * starting with ceo@", which is exactly what hiding emails is meant to stop,
     * and an unverified address is not a way to find anybody (see
     * {@link #resolveSubject}).
     */
    private boolean searchableBy(DirectoryUser user, String query) {
        String q = DirectoryUser.lower(query);
        if (startsWith(user.displayName(), q) || startsWith(user.username(), q) || startsWith(user.principal(), q)) {
            return true;
        }
        return exposeEmail && user.emailVerified() && startsWith(user.email(), q);
    }

    private static boolean startsWith(String value, String loweredPrefix) {
        return value != null && loweredPrefix != null && value.toLowerCase(Locale.ROOT).startsWith(loweredPrefix);
    }

    /** Recorded members of a team, for notifying them. */
    public List<String> teamMembers(String teamSubject, int limit) {
        if (!isActive()) {
            return List.of();
        }
        try {
            return store.teamMembers(teamSubject, limit);
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "Could not list team members");
            return List.of();
        }
    }

    // --- GDPR ---------------------------------------------------------------

    /**
     * The stored entry for one principal, read through to the store — for a caller
     * that decides access on it. Unlike {@link #lookup}, which serves cosmetic
     * labels and treats a store failure as "unknown", a failure here propagates: an
     * access decision must not read an outage as "no record".
     */
    public Optional<DirectoryUser> findForAccessCheck(String principal) {
        if (!isActive() || principal == null || principal.isBlank()) {
            return Optional.empty();
        }
        return store.find(principal);
    }

    /**
     * The teams of {@code principal}, for an access decision made without their
     * token: those of their last recorded sign-in, or none when that is older than
     * the {@value #STALE_AFTER_PROPERTY} window. Without a window an entry of any
     * age counts. Reads through to the store and lets a failure propagate, like
     * {@link #findForAccessCheck}.
     */
    public List<String> teamsForAccessCheck(String principal) {
        Instant since = visibleSince();
        return findForAccessCheck(principal).filter(user -> seenSince(user, since)).map(DirectoryUser::teams).orElse(List.of());
    }

    /** The stored entry for a principal, for a data export. */
    public Optional<DirectoryUser> export(String principal) {
        return store.find(principal);
    }

    /**
     * Removes a principal from the directory — GDPR erasure. They reappear, with
     * whatever their token then says, the next time they sign in.
     */
    public boolean erase(String principal) {
        recorded.invalidate(principal);
        labels.invalidate(principal);
        return store.delete(principal);
    }

    private static Match teamMatch(String teamSubject) {
        return new Match(teamSubject, "team", Subjects.decode(teamName(teamSubject)), null);
    }

    private static String teamName(String teamSubject) {
        return teamSubject.substring(Subjects.TEAM_PREFIX.length());
    }
}
