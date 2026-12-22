/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.health.HealthPeriods.Window;
import ai.labs.eddi.engine.health.HealthReportService.Scope;
import ai.labs.eddi.engine.health.model.HealthReportLink;
import ai.labs.eddi.engine.health.report.HealthReports.AgentHealth;
import ai.labs.eddi.engine.health.report.HealthReports.CreatedReportLink;
import ai.labs.eddi.engine.health.report.HealthReports.ReportBrand;
import ai.labs.eddi.engine.health.report.HealthReports.ReportLinkInfo;
import ai.labs.eddi.engine.health.report.HealthReports.SharedHealthReport;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard.UseCheck;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Owner report links (H4b, plan decision 8): a read-only, branded view of one
 * agent's health for a business owner without Manager access.
 * <ul>
 * <li><b>Token</b>: {@value #TOKEN_BYTES} bytes from {@link SecureRandom} (256
 * bits), base64url without padding — shown once, in the creation response. Only
 * its SHA-256 is stored, and a public request is answered by looking the hash
 * up: no token is ever compared character by character, so there is no timing
 * side channel, and a database read leaks no usable token.</li>
 * <li><b>Expiry</b> 1 to {@value #MAX_EXPIRES_DAYS} days (default
 * {@value #DEFAULT_EXPIRES_DAYS}); <b>revocation</b> deletes the link. An
 * expired or revoked token answers exactly like one that never existed.</li>
 * <li><b>Sections</b> are chosen per link; {@code quality} only when the
 * creator may read the agent's ratings. The status and its reasons are judged
 * over the link's sections alone, and the view carries no free text (hints,
 * override reasons, marker ids). Never drill-down, conversation ids or user
 * data.</li>
 * <li><b>The creator's authority is re-checked on every read</b>: a link shows
 * only while the person who created it still holds {@code EDIT} on the agent —
 * ownership, grants and shares as they are now, with the team snapshot taken
 * when the link was created (see {@link #authorized}). A link whose creator
 * lost that answers 404 like a revoked one, and shows again if the access comes
 * back. What cannot be re-checked without the creator's token — their roles
 * (administrator, rating roles) and leaving a team — is the snapshot taken at
 * creation; revoke the links of a person who leaves.</li>
 * <li>At most {@value #MAX_LINKS_PER_AGENT} live links per agent, enforced
 * after the insert (see {@link #create}), so concurrent creations cannot exceed
 * it — at worst two racing for the last slot are both refused.</li>
 * </ul>
 */
@ApplicationScoped
public class HealthReportLinks {

    private static final Logger LOGGER = Logger.getLogger(HealthReportLinks.class);

    public static final int TOKEN_BYTES = 32;
    public static final int MAX_EXPIRES_DAYS = 90;
    public static final int DEFAULT_EXPIRES_DAYS = 30;
    public static final int MAX_LINKS_PER_AGENT = 20;
    /**
     * The Manager page that renders a report, {@code <base>/manage/health-report},
     * with the token in the URL fragment: {@code UI_PATH + "#" + token}. A browser
     * never sends a fragment to a server, so the page's own address carries no
     * credential, not to an access log, an identity provider or as a referrer. The
     * page is routed outside the Manager's sign-in and reads the report from
     * {@code GET /health/reports/{token}}, whose path does carry the token (see
     * {@code HealthReportSpanScrubber}).
     */
    public static final String UI_PATH = "/manage/health-report";
    /** The sections a link shows unless told otherwise — all but quality. */
    public static final List<String> DEFAULT_SECTIONS = List.of(HealthDefaults.RELIABILITY, HealthDefaults.EFFECTIVENESS, HealthDefaults.EFFICIENCY,
            HealthDefaults.ADOPTION, HealthDefaults.BUSINESS);

    /** A token's shape: 43 base64url characters (32 bytes, no padding). */
    static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private static final SecureRandom RANDOM = new SecureRandom();

    private final IHealthReportLinkStore store;
    private final HealthReportService reports;
    private final IDocumentDescriptorStore descriptorStore;
    private final Clock clock;
    /** {@code null} only in tests built without it: every creator is authorized. */
    private ResourceAccessGuard accessGuard;
    /** {@code null} only in tests built without it. */
    private HealthAdminAudit audit;
    /**
     * {@code authorization.enabled}: with it on, every link is created by a
     * signed-in caller, so a link without a creator is one whose creator was
     * erased.
     */
    private boolean authEnabled;

    @Inject
    public HealthReportLinks(IHealthReportLinkStore store, HealthReportService reports, IDocumentDescriptorStore descriptorStore,
            ResourceAccessGuard accessGuard, HealthAdminAudit audit,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled) {
        this(store, reports, descriptorStore, Clock.systemUTC());
        this.accessGuard = accessGuard;
        this.audit = audit;
        this.authEnabled = authEnabled;
    }

    HealthReportLinks(IHealthReportLinkStore store, HealthReportService reports, IDocumentDescriptorStore descriptorStore, Clock clock) {
        this.store = store;
        this.reports = reports;
        this.descriptorStore = descriptorStore;
        this.clock = clock;
    }

    /** With an access guard and an audit — for tests. */
    HealthReportLinks with(ResourceAccessGuard accessGuard, HealthAdminAudit audit) {
        this.accessGuard = accessGuard;
        this.audit = audit;
        return this;
    }

    /** With {@code authorization.enabled} set — for tests. */
    HealthReportLinks withAuth(boolean authEnabled) {
        this.authEnabled = authEnabled;
        return this;
    }

    /** Whether a token has the shape of one (checked before anything else). */
    public static boolean wellFormed(String token) {
        return token != null && TOKEN.matcher(token).matches();
    }

    /** A new random token. */
    static String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Hex SHA-256 of a token — what is stored and looked up. */
    public static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * The sections a request asked for, checked; the defaults when none.
     *
     * @throws jakarta.ws.rs.BadRequestException
     *             for an unknown or repeated section
     */
    public static List<String> sections(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return DEFAULT_SECTIONS;
        }
        List<String> out = new ArrayList<>();
        for (String section : requested) {
            if (section == null || !HealthDefaults.SECTIONS.contains(section)) {
                throw HealthPeriods.badRequest("sections must be some of " + String.join(", ", HealthDefaults.SECTIONS) + " — was '"
                        + sanitize(String.valueOf(section)) + "'");
            }
            if (!out.contains(section)) {
                out.add(section);
            }
        }
        // Display order, whatever the request's order.
        return HealthDefaults.SECTIONS.stream().filter(out::contains).toList();
    }

    /**
     * Creates a link. The caller has checked EDIT and, for {@code quality}, the
     * ratings rule; this records the creator's teams and administrator flag, so
     * every read can re-check their EDIT without their request.
     * <p>
     * The cap is enforced <em>after</em> the insert: the new link is kept only if
     * the agent then has at most {@value #MAX_LINKS_PER_AGENT} live links, itself
     * included, else it is deleted again and refused. That can never leave more
     * than the cap: of the links kept, the one checked last saw every other kept
     * link already inserted. Two creations racing for the last slot may both see
     * one too many and both be refused — the caller tries again. A check before the
     * insert let both through, and so did keeping the link when it ranked among the
     * first by creation time: a link created earlier but inserted later ranks ahead
     * of one that had already been kept.
     *
     * @param baseUrl
     *            the deployment's public base URL, without a trailing slash
     */
    public CreatedReportLink create(String agentId, Integer expiresInDays, List<String> sections, String period, String creator, String baseUrl) {
        int days = expiresInDays == null ? DEFAULT_EXPIRES_DAYS : expiresInDays;
        if (days < 1 || days > MAX_EXPIRES_DAYS) {
            throw HealthPeriods.badRequest("expiresInDays must be between 1 and " + MAX_EXPIRES_DAYS + " — was " + days);
        }
        String p = period == null || period.isBlank() ? "30d" : period.trim();
        if (!HealthPeriods.PERIODS.contains(p)) {
            throw HealthPeriods.badRequest("period must be one of " + String.join(", ", HealthPeriods.PERIODS) + " — was '" + sanitize(p) + "'");
        }
        Instant now = clock.instant();
        long live = store.listByAgent(agentId).stream().filter(l -> l.expiresAt().isAfter(now)).count();
        if (live >= MAX_LINKS_PER_AGENT) {
            throw HealthPeriods.badRequest("an agent may have at most " + MAX_LINKS_PER_AGENT + " live report links; revoke one first");
        }
        String token = newToken();
        List<String> teams = accessGuard == null ? List.of() : accessGuard.currentTeamSubjects();
        boolean admin = accessGuard != null && accessGuard.isAdmin();
        HealthReportLink link = new HealthReportLink("r-" + UUID.randomUUID(), agentId, hash(token), sections, p, now, creator,
                now.plus(Duration.ofDays(days)), teams, admin);
        store.create(link);
        if (!withinCap(agentId)) {
            store.delete(agentId, link.id());
            throw HealthPeriods.badRequest("an agent may have at most " + MAX_LINKS_PER_AGENT + " live report links; revoke one first");
        }
        if (audit != null) {
            audit.linkCreated(creator, agentId, link.id(), link.sections(), p, link.expiresAt());
        }
        LOGGER.infof("[HEALTH] '%s' created owner report link %s for agent %s (sections %s, expires %s)", sanitize(creator), link.id(),
                sanitize(agentId), link.sections(), link.expiresAt());
        String path = UI_PATH + "#" + token;
        return new CreatedReportLink(link.id(), (baseUrl == null ? "" : baseUrl) + path, path, link.expiresAt().toString(), link.sections(), p);
    }

    /**
     * Whether the agent has at most {@link #MAX_LINKS_PER_AGENT} live links, the
     * one just inserted included.
     */
    private boolean withinCap(String agentId) {
        Instant now = clock.instant();
        return store.listByAgent(agentId).stream().filter(l -> l.expiresAt().isAfter(now)).count() <= MAX_LINKS_PER_AGENT;
    }

    /** An agent's live links, newest first — never their tokens. */
    public List<ReportLinkInfo> list(String agentId) {
        Instant now = clock.instant();
        return store.listByAgent(agentId).stream().filter(l -> l.expiresAt().isAfter(now))
                .map(l -> new ReportLinkInfo(l.id(), l.expiresAt().toString(), l.sections(), l.period(),
                        l.createdAt() == null ? null : l.createdAt().toString(), l.createdBy()))
                .toList();
    }

    /** Revokes one link; whether it existed. */
    public boolean revoke(String agentId, String id, String caller) {
        boolean deleted = store.delete(agentId, id);
        if (deleted) {
            LOGGER.infof("[HEALTH] '%s' revoked owner report link %s of agent %s", sanitize(caller), sanitize(id), sanitize(agentId));
            if (audit != null) {
                audit.linkRevoked(caller, agentId, id, 1);
            }
        }
        return deleted;
    }

    /** Revokes every link of an agent; how many there were. */
    public long revokeAll(String agentId, String caller) {
        long deleted = store.deleteByAgent(agentId);
        LOGGER.infof("[HEALTH] '%s' revoked all %d owner report links of agent %s", sanitize(caller), deleted, sanitize(agentId));
        if (audit != null && deleted > 0) {
            audit.linkRevoked(caller, agentId, null, deleted);
        }
        return deleted;
    }

    /**
     * Whether the link may still be read on its creator's authority.
     * <ul>
     * <li>With authentication on, a link without a creator — its creator was erased
     * (GDPR) — is {@code DENIED}, whatever the workspace settings: the access guard
     * admits everything while workspaces are not enforced, so it cannot be what
     * ends such a link.</li>
     * <li>Otherwise the creator's {@code EDIT} on the agent is judged now from the
     * agent's current ownership, grants and shares (with the creator's team
     * snapshot) — only where workspaces are enforced; without enforcement the guard
     * allows every principal. {@link UseCheck#UNKNOWN} when the descriptor store
     * could not answer.</li>
     * <li>With authentication off there are no accounts to erase or to lose access:
     * every link is created as {@code anonymous} and is allowed.</li>
     * </ul>
     */
    public UseCheck authorized(HealthReportLink link) {
        boolean creatorless = link.createdBy() == null || link.createdBy().isBlank();
        if (authEnabled && creatorless) {
            return UseCheck.DENIED;
        }
        if (accessGuard == null) {
            return UseCheck.ALLOWED;
        }
        // The admin flag stands for its creator: with the creator erased it stands for
        // nobody, so it never authorises a creatorless link.
        boolean creatorAdmin = link.creatorAdmin() && !creatorless;
        // The creator is always judged as an ordinary principal first, from the agent's
        // current ownership, grants, shares and space. An administrator's flag is only
        // the fallback: the guard admits an admin before it reads the agent at all, so
        // trusting it outright would keep a link alive for an agent that was deleted.
        UseCheck asPrincipal = accessGuard.checkPrincipalLevel(link.agentId(), link.createdBy(), link.creatorTeams(), false, AccessLevel.EDIT);
        if (!creatorAdmin || asPrincipal == UseCheck.ALLOWED) {
            return asPrincipal;
        }
        return agentExists(link.agentId());
    }

    /**
     * Live check for an administrator-created link whose creator holds no EDIT in
     * their own right: the agent must still exist (an admin is admitted on every
     * agent that does). {@link UseCheck#UNKNOWN} when the store cannot answer.
     */
    private UseCheck agentExists(String agentId) {
        try {
            DocumentDescriptor descriptor = descriptorStore.readCurrentDescriptor(agentId);
            return descriptor == null || descriptor.isDeleted() ? UseCheck.DENIED : UseCheck.ALLOWED;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return UseCheck.DENIED;
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.warnf("Could not check that agent %s still exists for a report link: %s", sanitize(agentId), e.getMessage());
            return UseCheck.UNKNOWN;
        }
    }

    /**
     * The live link behind a token, or empty — for a malformed, unknown, expired or
     * revoked token alike.
     */
    public Optional<HealthReportLink> resolve(String token) {
        if (!wellFormed(token)) {
            return Optional.empty();
        }
        return resolveHash(hash(token));
    }

    /** The live link stored under a token hash, or empty. */
    public Optional<HealthReportLink> resolveHash(String tokenHash) {
        Optional<HealthReportLink> link = store.findByTokenHash(tokenHash);
        return link.filter(l -> l.expiresAt() != null && l.expiresAt().isAfter(clock.instant()));
    }

    /** GDPR export: the links a person created — ids and dates, never a token. */
    public List<HealthReportLink> createdBy(String userId) {
        return userId == null ? List.of() : store.listByCreator(userId);
    }

    /**
     * The report a link shows: the agent's health over the link's period, limited
     * to its sections, under the brand. Empty when the agent no longer exists.
     */
    public Optional<SharedHealthReport> render(HealthReportLink link, List<String> markerTenants, ReportBrand brand) {
        String name;
        try {
            DocumentDescriptor descriptor = descriptorStore.readCurrentDescriptor(link.agentId());
            name = descriptor == null ? null : descriptor.getName();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Optional.empty();
        } catch (IResourceStore.ResourceStoreException e) {
            throw new HealthStoreException("Could not read the agent of a health report", e);
        }
        Window window = HealthPeriods.window(link.period(), null, null, "30d", reports.today());
        // The status and its reasons are judged over the link's sections only, and
        // the view carries no free text (see HealthReportService.sharedReport).
        AgentHealth shared = reports.sharedReport(new Scope(link.agentId(), window, null, null, markerTenants), name, link.sections());
        return Optional.of(new SharedHealthReport(name, shared.period(), shared.baseline(), shared.status(), shared.reasons(), shared.preset(),
                shared.generatedAt(), shared.dataThrough(), shared.sections(), shared.checks(), link.expiresAt().toString(), brand));
    }

    /** Deletes the links that expired more than a day ago; never throws. */
    public long purgeExpired() {
        try {
            return store.deleteExpiredBefore(clock.instant().minus(Duration.ofDays(1)));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not delete expired health report links: %s", e.getMessage());
            return 0;
        }
    }
}
