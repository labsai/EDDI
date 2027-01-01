/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceGrant;
import ai.labs.eddi.configs.descriptors.model.ResourceVisibility;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.ReservedPrincipals;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.util.LinkedHashSet;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Single source of truth for <em>who may do what with a configuration
 * resource</em> — agents, workflows, rule sets, LLM configs, output sets,
 * dictionaries, api calls, mcp calls, RAG configs, prompt snippets, channels,
 * connections and agent groups alike.
 * <p>
 * The direct sibling of
 * {@link ai.labs.eddi.engine.security.ConversationAccessGuard}: same
 * composition (delegate role and identity questions to
 * {@link OwnershipValidator}, resolve the owner through the resource's
 * descriptor), same pairing of a throwing check for single-resource operations
 * with a non-throwing one for listings.
 *
 * <h3>Where this is and is not applied</h3> It guards the <em>authoring</em>
 * surface: {@code RestVersionInfo} and the {@code IRest*Store} facades. MCP
 * tools that hold an injected facade — {@code McpConversationTools}'s agent
 * store, {@code McpGroupTools}'s group store, {@code McpAdminTools}'s
 * {@code IRestAgentAdministration} — call those beans in-process and inherit
 * it. MCP tools that resolve a store through {@code IRestInterfaceFactory}
 * instead do <em>not</em>: that builds a REST client and makes a loopback HTTP
 * call, so the endpoint's own checks apply to a request that carries no
 * credentials — which is a pre-existing problem with internal loopback calls,
 * not something this guard introduces or fixes.
 * <p>
 * It is deliberately absent from the engine's own resolution path —
 * {@code ResourceClientLibrary.getResource} reads through the stores directly,
 * because the identity on a conversation turn is whoever is chatting, who does
 * not own the agent they are talking to.
 *
 * @author ginccc
 */
@ApplicationScoped
public class ResourceAccessGuard {

    private static final Logger LOGGER = Logger.getLogger(ResourceAccessGuard.class);

    private final SecurityIdentity identity;
    private final OwnershipValidator ownershipValidator;
    private final SpaceContext spaceContext;
    private final WorkspaceSettings settings;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final UserDirectory directory;

    @Inject
    public ResourceAccessGuard(SecurityIdentity identity, OwnershipValidator ownershipValidator, SpaceContext spaceContext,
            WorkspaceSettings settings, IDocumentDescriptorStore documentDescriptorStore, UserDirectory directory) {
        this.identity = identity;
        this.ownershipValidator = ownershipValidator;
        this.spaceContext = spaceContext;
        this.settings = settings;
        this.documentDescriptorStore = documentDescriptorStore;
        this.directory = directory;
    }

    /** Without a user directory: owners are never labelled. Test seam. */
    public ResourceAccessGuard(SecurityIdentity identity, OwnershipValidator ownershipValidator, SpaceContext spaceContext,
            WorkspaceSettings settings, IDocumentDescriptorStore documentDescriptorStore) {
        this(identity, ownershipValidator, spaceContext, settings, documentDescriptorStore, null);
    }

    /**
     * Whether this caller sees every resource regardless of owner — an
     * administrator, or anybody at all when workspaces are not being enforced.
     * <p>
     * Lets a listing skip the access predicate entirely rather than building one
     * that would match everything anyway.
     */
    public boolean seesEverything() {
        return !settings.isEnforcing() || ownershipValidator.isAdmin(identity);
    }

    /**
     * The scope to hand to
     * {@link IDocumentDescriptorStore#readDescriptors(String, String, Integer, Integer, boolean, AccessScope)}.
     */
    public AccessScope listingScope() {
        if (seesEverything()) {
            return AccessScope.unrestricted();
        }
        return AccessScope.forCaller(spaceContext.current(), settings.admitsLegacy());
    }

    /**
     * {@link #listingScope()} narrowed to one space and by ownership — the two view
     * filters a listing endpoint accepts.
     *
     * @param space
     *            a space id, or blank for every space
     * @param ownership
     *            {@code mine}, {@code shared}, or blank
     * @throws BadRequestException
     *             for an unrecognised ownership value
     */
    public AccessScope listingScope(String space, String ownership) {
        Ownership parsed = Ownership.parseOrNull(ownership);
        if (parsed == null) {
            throw new BadRequestException("ownership must be 'mine', 'shared' or blank — was '" + sanitize(ownership) + "'");
        }
        return listingScope().withinSpace(space).withOwnership(parsed, spaceContext.currentPrincipal());
    }

    /**
     * What the caller may do with an already-loaded descriptor, or {@code null} for
     * nothing. Returns {@link AccessLevel#OWN} whenever {@link #seesEverything()}.
     */
    public AccessLevel effectiveLevel(DocumentDescriptor descriptor) {
        if (seesEverything()) {
            return AccessLevel.OWN;
        }
        return DescriptorAccess.effectiveLevel(descriptor, spaceContext.current(), settings.admitsLegacy());
    }

    /**
     * Non-throwing check for filtering an already-materialised list, mirroring
     * {@link #requireAccess} exactly so a caller never lists something they could
     * not read.
     */
    public boolean canAccess(DocumentDescriptor descriptor, AccessLevel required) {
        AccessLevel granted = effectiveLevel(descriptor);
        return granted != null && granted.includes(required);
    }

    /**
     * What the caller holds on a resource addressed by id, decided against its
     * <em>current</em> descriptor — the non-throwing twin of
     * {@link #requireAccess}, for listings that hold only ids (deployment statuses,
     * schedules, triggers) and must drop what the caller could not address
     * directly.
     * <p>
     * A resource with no descriptor answers exactly what {@link #requireAccess}'s
     * legacy fallback would admit: under the legacy-visibility policy it admits
     * every level below EDIT, so the answer is {@link AccessLevel#VIEW}, which
     * {@link AccessLevel#includes includes} USE as well. {@code hasAccess(id, USE)}
     * and {@code hasAccess(id, VIEW)} are therefore true exactly when
     * {@code requireUseAccess} / {@code requireAccess(VIEW)} would pass, and EDIT
     * or OWN stays refused. A descriptor that cannot be read answers {@code null}:
     * a listing omits what it cannot verify rather than failing wholesale.
     *
     * @return the caller's level, or {@code null} for none
     */
    public AccessLevel currentLevel(String resourceId) {
        if (seesEverything()) {
            return AccessLevel.OWN;
        }
        if (resourceId == null || resourceId.isBlank()) {
            return null;
        }
        try {
            DocumentDescriptor descriptor = documentDescriptorStore.readCurrentDescriptor(resourceId);
            return DescriptorAccess.effectiveLevel(descriptor, spaceContext.current(), settings.admitsLegacy());
        } catch (ResourceNotFoundException e) {
            return settings.admitsLegacy() ? AccessLevel.VIEW : null;
        } catch (ResourceStoreException e) {
            LOGGER.debugf("Could not load descriptor for access lookup on %s: %s", sanitize(resourceId), e.getMessage());
            return null;
        }
    }

    /**
     * Whether a current descriptor records this resource. Without one
     * {@link #requireAccess} falls back to the legacy-visibility policy, which is
     * meant for resources older than ownership; data that outlives a purged
     * resource must not be served on that fallback.
     *
     * @throws ForbiddenException
     *             if the descriptor store cannot answer
     */
    public boolean isRecorded(String resourceId) {
        try {
            return documentDescriptorStore.readCurrentDescriptor(resourceId) != null;
        } catch (ResourceNotFoundException e) {
            return false;
        } catch (ResourceStoreException e) {
            LOGGER.warnf("Could not load descriptor of %s: %s", sanitize(resourceId), e.getMessage());
            throw new ForbiddenException("Access denied: unable to verify ownership of this resource");
        }
    }

    /**
     * Non-throwing {@link #requireAccess}: whether the caller holds at least
     * {@code required} on the resource. See {@link #currentLevel(String)}.
     */
    public boolean hasAccess(String resourceId, AccessLevel required) {
        AccessLevel granted = currentLevel(resourceId);
        return granted != null && granted.includes(required);
    }

    /**
     * Asserts that the caller holds at least {@code required} on the resource.
     *
     * @param resourceId
     *            the resource's id (not its version — ownership belongs to the
     *            resource)
     * @param required
     *            the level the operation demands
     * @param resourceType
     *            human-readable type, for the error message
     * @return the level the caller actually holds, which may exceed
     *         {@code required}. Callers that also redact a response should pass
     *         this to {@link #redactUnlessOwner} rather than re-deciding against
     *         the descriptor they are about to return: that one may be an older
     *         version, whose recorded owner and grants can differ from the current
     *         ones this check used.
     *
     * @throws ForbiddenException
     *             if the caller's level is insufficient, or if the descriptor
     *             cannot be loaded at all — an unverifiable owner is not an absent
     *             owner
     */
    public AccessLevel requireAccess(String resourceId, AccessLevel required, String resourceType) {
        if (seesEverything()) {
            return AccessLevel.OWN;
        }
        if (resourceId == null || resourceId.isBlank()) {
            return null; // nothing addressed; the operation itself will fail on its own terms
        }

        DocumentDescriptor descriptor;
        try {
            descriptor = documentDescriptorStore.readCurrentDescriptor(resourceId);
        } catch (ResourceNotFoundException e) {
            return requireLegacyFallback(resourceId, required, resourceType);
        } catch (ResourceStoreException e) {
            LOGGER.warnf("Could not load descriptor for access check on %s: %s", sanitize(resourceId), e.getMessage());
            throw new ForbiddenException("Access denied: unable to verify ownership of this " + resourceType);
        }

        AccessLevel granted = DescriptorAccess.effectiveLevel(descriptor, spaceContext.current(), settings.admitsLegacy());
        if (granted == null || !granted.includes(required)) {
            LOGGER.warnf("Access check failed: caller denied %s access to %s", required, resourceType);
            LOGGER.debugf("Access detail: resourceId='%s', granted='%s', required='%s'", sanitize(resourceId), granted, required);
            throw new ForbiddenException("Access denied: you do not have " + required.name().toLowerCase() + " access to this " + resourceType);
        }
        return granted;
    }

    /**
     * Asserts the caller may <em>talk to</em> an agent — the
     * {@link AccessLevel#USE} gate on {@code POST /agents/{agentId}/start}.
     *
     * <h3>Separate from reading the configuration, on purpose</h3> Using an agent
     * and reading how it was built are different acts, and the common share is the
     * first one. A recipient with {@code USE} can hold a conversation and cannot
     * read the system prompt, the tool list, or the vault references behind them.
     *
     * <h3>What happens to public agents</h3> An anonymous caller — the production
     * chat endpoints are {@code permit} by HTTP policy — holds no subject and no
     * space, so only a {@code published} agent admits them. Agents that predate
     * ownership stay reachable under the legacy-visibility policy, so enabling
     * workspaces does not silently take an existing public bot offline; an agent
     * created <em>after</em> enforcement must be published deliberately, which the
     * refusal message says.
     */
    public void requireAgentUseAccess(String agentId) {
        requireUseAccess(agentId, "agent");
    }

    /**
     * As {@link #requireAgentUseAccess}, for a target that is not an agent.
     * <p>
     * Group discussions are reachable by the same routes agents are — a channel
     * target, a trigger — and a group is a guarded descriptor like any other, so
     * the same check applies. The label only shapes the refusal message; passing
     * the wrong one tells the caller to go ask the owner of the wrong thing.
     */
    public void requireUseAccess(String resourceId, String resourceTypeLabel) {
        if (seesEverything()) {
            return;
        }
        if (resourceId == null || resourceId.isBlank()) {
            return;
        }

        DocumentDescriptor descriptor;
        try {
            descriptor = documentDescriptorStore.readCurrentDescriptor(resourceId);
        } catch (ResourceNotFoundException e) {
            requireLegacyFallback(resourceId, AccessLevel.USE, resourceTypeLabel);
            return;
        } catch (ResourceStoreException e) {
            LOGGER.warnf("Could not load descriptor for use check on %s %s: %s", resourceTypeLabel, sanitize(resourceId),
                    e.getMessage());
            throw new ForbiddenException("Access denied: unable to verify access to this " + resourceTypeLabel);
        }

        AccessLevel granted = DescriptorAccess.effectiveLevel(descriptor, spaceContext.current(), settings.admitsLegacy());
        if (granted == null || !granted.includes(AccessLevel.USE)) {
            LOGGER.warnf("Use check failed: caller denied conversation access to a %s", resourceTypeLabel);
            LOGGER.debugf("Use detail: resourceId='%s', type='%s', granted='%s'", sanitize(resourceId), resourceTypeLabel, granted);
            throw new ForbiddenException("Access denied: you do not have access to this " + resourceTypeLabel
                    + ". Ask its owner to share it with you, or have them publish it if it is meant to be public.");
        }
    }

    /**
     * {@link #requireUseAccess} for every id in a caller-supplied list; blank
     * entries are skipped. For inputs that <em>scope</em> a read by naming
     * resources, such as the group ids of a memory recall, where naming one the
     * caller may not use must not widen what they see.
     */
    public void requireUseAccessToEach(Collection<String> resourceIds, String resourceTypeLabel) {
        if (resourceIds == null || seesEverything()) {
            return;
        }
        for (String resourceId : resourceIds) {
            if (resourceId != null && !resourceId.isBlank()) {
                requireUseAccess(resourceId.trim(), resourceTypeLabel);
            }
        }
    }

    /**
     * Whether the named principal — <em>not</em> the current request's caller — may
     * use a resource. For engine code that acts on behalf of a user with no request
     * around it: a group member's tool running on a coordinator thread holds no
     * {@link SecurityIdentity}, so {@link #requireUseAccess} cannot answer there.
     * <p>
     * Deliberately narrower than the request-scoped check. The principal's team
     * memberships are claims on a token nobody is presenting, so only the
     * principal's own resources, direct grants to them and published resources
     * count; a resource shared with one of their teams is refused. Never throws: an
     * unreadable descriptor is {@code false}, the same fail-closed answer
     * {@link #requireUseAccess} gives, and with enforcement off everything is
     * admitted, as everywhere else.
     * <p>
     * An administrator is admitted only through
     * {@link #principalMayUse(String, String, boolean)}: whether a principal holds
     * {@code eddi-admin} is a claim on their token, which this method cannot see.
     */
    public boolean principalMayUse(String resourceId, String principal) {
        return principalMayUse(resourceId, principal, false);
    }

    /**
     * The owner recorded on {@code resourceId}'s current descriptor, or
     * {@code null} when it has none or the descriptor cannot be read. For engine
     * work done on a resource's behalf rather than a caller's — an email turn's
     * delegation is checked against its integration's owner.
     */
    public String ownerOf(String resourceId) {
        if (resourceId == null || resourceId.isBlank()) {
            return null;
        }
        try {
            DocumentDescriptor descriptor = documentDescriptorStore.readCurrentDescriptor(resourceId);
            String owner = descriptor == null ? null : descriptor.getOwnerId();
            // An owner that is no person — erased (the GDPR pseudonym), anonymous, or
            // any other synthetic principal — lends no rights: the caller falls back to
            // a principal that holds none.
            return owner == null || owner.isBlank() || ReservedPrincipals.isReserved(owner) ? null : owner;
        } catch (ResourceNotFoundException e) {
            return null;
        } catch (ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("Could not load descriptor of %s to read its owner: %s", sanitize(resourceId), e.getMessage());
            return null;
        }
    }

    /**
     * {@link #principalMayUse(String, String)}, with the caller's word on whether
     * {@code principal} is an administrator — which admits everything, exactly as
     * {@link #seesEverything()} does on the request path. The flag must come from
     * the principal's own captured identity
     * ({@code CallerIdentity.isAdminActingAs}), never from anyone else's.
     */
    public boolean principalMayUse(String resourceId, String principal, boolean principalIsAdmin) {
        return principalHolds(resourceId, principal, principalIsAdmin, AccessLevel.USE);
    }

    /**
     * {@link #principalMayUse(String, String, boolean)} for
     * {@link AccessLevel#VIEW}: may the named principal read the resource. Same
     * narrow reading (own resources, direct grants, published; no team shares) and
     * the same fail-closed answer for an unreadable descriptor. For engine work
     * that shows a person data about a group they may not have been given, such as
     * a team's budget.
     */
    public boolean principalMayView(String resourceId, String principal, boolean principalIsAdmin) {
        return principalHolds(resourceId, principal, principalIsAdmin, AccessLevel.VIEW);
    }

    private boolean principalHolds(String resourceId, String principal, boolean principalIsAdmin, AccessLevel required) {
        if (!settings.isEnforcing() || principalIsAdmin) {
            return true;
        }
        if (resourceId == null || resourceId.isBlank()) {
            return false;
        }
        DocumentDescriptor descriptor;
        try {
            descriptor = documentDescriptorStore.readCurrentDescriptor(resourceId);
        } catch (ResourceNotFoundException e) {
            return settings.admitsLegacy();
        } catch (ResourceStoreException e) {
            LOGGER.warnf("Could not load descriptor for use check on %s: %s", sanitize(resourceId), e.getMessage());
            return false;
        }
        AccessLevel granted = DescriptorAccess.effectiveLevel(descriptor, CallerSpaces.of(principal, Set.of()), settings.admitsLegacy());
        return granted != null && granted.includes(required);
    }

    /**
     * {@link #principalMayUse(String, String, boolean)}, additionally honouring
     * shares with the teams in {@code teamSubjects} — a snapshot of the principal's
     * team subjects taken earlier from their own authenticated request
     * ({@link #currentTeamSubjects()}).
     * <p>
     * For engine work done later on a principal's behalf, a scheduled fire being
     * the case it exists for: the plain form refuses everything shared with a team,
     * so re-checking USE with it would disable every schedule on a team-shared
     * agent. The snapshot cannot notice the principal leaving a team — nothing
     * server-side knows that without their token — but it does notice the share
     * itself being withdrawn, which is the revocation that matters here.
     */
    public boolean principalMayUse(String resourceId, String principal, Collection<String> teamSubjects, boolean principalIsAdmin) {
        return checkPrincipalUse(resourceId, principal, teamSubjects, principalIsAdmin) == UseCheck.ALLOWED;
    }

    /**
     * The answer of {@link #checkPrincipalUse}: an unreadable descriptor is neither
     * yes nor no.
     */
    public enum UseCheck {
        ALLOWED, DENIED,
        /**
         * The descriptor store could not answer — retry later, do not act on it as a
         * denial.
         */
        UNKNOWN
    }

    /**
     * {@link #principalMayUse(String, String, Collection, boolean)}, telling a
     * denial apart from a store that could not answer. A caller that takes a
     * lasting action on a denial — disabling a schedule — must not take it on
     * {@link UseCheck#UNKNOWN}, which a transient database error produces.
     */
    public UseCheck checkPrincipalUse(String resourceId, String principal, Collection<String> teamSubjects, boolean principalIsAdmin) {
        return checkPrincipalLevel(resourceId, principal, teamSubjects, principalIsAdmin, AccessLevel.USE);
    }

    /**
     * {@link #checkPrincipalUse} for any level - may the named principal, with the
     * team snapshot taken from their own earlier request, still hold
     * {@code required} on the resource. For engine work that acts on a principal's
     * authority without their request: an owner report link re-checks its creator's
     * {@code EDIT} on every read.
     */
    public UseCheck checkPrincipalLevel(String resourceId, String principal, Collection<String> teamSubjects, boolean principalIsAdmin,
                                        AccessLevel required) {
        if (!settings.isEnforcing() || principalIsAdmin) {
            return UseCheck.ALLOWED;
        }
        if (resourceId == null || resourceId.isBlank() || principal == null || principal.isBlank()) {
            return UseCheck.DENIED;
        }
        DocumentDescriptor descriptor;
        try {
            descriptor = documentDescriptorStore.readCurrentDescriptor(resourceId);
        } catch (ResourceNotFoundException e) {
            return settings.admitsLegacy() ? UseCheck.ALLOWED : UseCheck.DENIED;
        } catch (ResourceStoreException e) {
            LOGGER.warnf("Could not load descriptor for use check on %s: %s", sanitize(resourceId), e.getMessage());
            return UseCheck.UNKNOWN;
        }
        String personal = Subjects.personalSpace(principal.trim());
        Set<String> subjects = new LinkedHashSet<>();
        subjects.add(personal);
        if (teamSubjects != null) {
            teamSubjects.stream().filter(t -> t != null && !t.isBlank()).forEach(subjects::add);
        }
        CallerSpaces caller = new CallerSpaces(Set.of(principal.trim()), subjects, subjects);
        AccessLevel granted = DescriptorAccess.effectiveLevel(descriptor, caller, settings.admitsLegacy());
        return granted != null && granted.includes(required) ? UseCheck.ALLOWED : UseCheck.DENIED;
    }

    /**
     * Whether {@code resourceId} may draw on {@code targetId} while it runs, with
     * no caller to ask: whether its <em>owner</em>, or the team space it lives in,
     * holds {@code required} on the target now. For a configuration that names
     * another one by id which the engine reads below this guard — the check when it
     * was saved does not notice a share withdrawn since, nor a document saved
     * before that check existed.
     * <p>
     * The owner's teams are the ones their most recent sign-in listed in the user
     * directory, the source a continuation's re-check uses too, so a share with one
     * of their teams counts. With the directory off nothing knows them, and only
     * the owner's own access and the space's count
     * ({@link #accessOutlastsRequest}).
     * <p>
     * Nothing records which roles an owner has, so an owner who is an administrator
     * is judged by what they own and were given, like anybody else. An unowned
     * resource is judged as nobody: only published and legacy targets admit it.
     */
    public UseCheck checkOwnerLevel(String resourceId, String targetId, AccessLevel required) {
        if (!settings.isEnforcing()) {
            return UseCheck.ALLOWED;
        }
        if (resourceId == null || resourceId.isBlank() || targetId == null || targetId.isBlank()) {
            return UseCheck.DENIED;
        }
        try {
            DocumentDescriptor running = currentDescriptorOrNull(resourceId);
            String owner = running == null ? null : running.getOwnerId();
            CallerSpaces self = CallerSpaces.of(owner == null || ReservedPrincipals.isReserved(owner) ? null : owner, Set.of());
            Set<String> subjects = new LinkedHashSet<>(self.subjects());
            if (running != null && running.getSpaceId() != null && running.getSpaceId().startsWith(Subjects.TEAM_PREFIX)) {
                subjects.add(running.getSpaceId());
            }
            if (directory != null && !self.isAnonymous()) {
                directory.findForAccessCheck(owner.trim()).ifPresent(user -> subjects.addAll(user.teams()));
            }
            DocumentDescriptor target = currentDescriptorOrNull(targetId);
            if (target == null) {
                return settings.admitsLegacy() && !required.includes(AccessLevel.EDIT) ? UseCheck.ALLOWED : UseCheck.DENIED;
            }
            AccessLevel granted = DescriptorAccess.effectiveLevel(target, new CallerSpaces(self.selfPrincipals(), subjects, subjects),
                    settings.admitsLegacy());
            return granted != null && granted.includes(required) ? UseCheck.ALLOWED : UseCheck.DENIED;
        } catch (ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("Could not check what %s may draw on: %s", sanitize(resourceId), e.getMessage());
            return UseCheck.UNKNOWN;
        }
    }

    /**
     * Whether the caller holds {@code required} on the resource in a way
     * {@link #checkOwnerLevel} can still see when their request is over: on their
     * own account, or through a team while the user directory records teams.
     */
    public boolean accessOutlastsRequest(String resourceId, AccessLevel required) {
        if (seesEverything()) {
            return true;
        }
        if (directory != null && directory.isActive()) {
            return hasAccess(resourceId, required);
        }
        return checkPrincipalLevel(resourceId, currentPrincipal(), List.of(), false, required) == UseCheck.ALLOWED;
    }

    private DocumentDescriptor currentDescriptorOrNull(String resourceId) throws ResourceStoreException {
        try {
            return documentDescriptorStore.readCurrentDescriptor(resourceId);
        } catch (ResourceNotFoundException e) {
            return null;
        }
    }

    /**
     * Whether some team could hold {@code USE} on the resource: it lives in a team
     * space, or a team subject was granted {@code USE} or more on it.
     * <p>
     * For engine work done later on a principal's behalf when nobody knows which
     * teams that principal is in (no user directory, or no record of them): a
     * {@link #checkPrincipalUse} denial asked without teams is then definitive only
     * when no team could have admitted them. Ignores the enforcement switch;
     * callers ask only after {@code checkPrincipalUse} denied.
     *
     * @throws IllegalStateException
     *             when the descriptor store cannot answer — a caller must not read
     *             an outage as "no team"
     */
    public boolean someTeamMayUse(String resourceId) {
        DocumentDescriptor descriptor;
        try {
            descriptor = documentDescriptorStore.readCurrentDescriptor(resourceId);
        } catch (ResourceNotFoundException e) {
            return false;
        } catch (ResourceStoreException e) {
            throw new IllegalStateException("Could not load the descriptor of " + sanitize(resourceId), e);
        }
        if (descriptor == null) {
            return false;
        }
        ResourceVisibility visibility = descriptor.resourceVisibility() != null ? descriptor.resourceVisibility() : ResourceVisibility.space;
        String spaceId = descriptor.getSpaceId();
        if (visibility == ResourceVisibility.space && spaceId != null && spaceId.startsWith(Subjects.TEAM_PREFIX)) {
            return true;
        }
        if (descriptor.getGrants() != null) {
            for (ResourceGrant grant : descriptor.getGrants()) {
                if (grant != null && grant.getSubject() != null && grant.getSubject().startsWith(Subjects.TEAM_PREFIX)
                        && grant.accessLevel() != null && grant.accessLevel().includes(AccessLevel.USE)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The current caller's team subjects (their personal space excluded), for
     * {@link #principalMayUse(String, String, Collection, boolean)} to be asked
     * later on their behalf. Empty for an anonymous caller. The derivation is
     * {@link CallerSpaces#teamSubjectsOf(CallerSpaces)}, shared with the snapshot a
     * conversation turn carries ({@code CallerIdentity.teamSubjects()}).
     */
    public List<String> currentTeamSubjects() {
        return CallerSpaces.teamSubjectsOf(spaceContext.current());
    }

    /**
     * What to do when a resource has no descriptor at all.
     *
     * <h3>Read-only, never write</h3> A missing descriptor is not the same as an
     * unowned one. Resources can predate the descriptor filter, and some creation
     * paths never produce one — {@code AgentSetupService} reaches the stores over
     * an unauthenticated loopback call, for instance. Treating that as
     * {@link AccessLevel#OWN} under the default {@code legacy-visibility=shared}
     * would hand every editor delete, undeploy and re-share on any such resource,
     * which is a fail-open answer to a question we could not answer at all.
     * <p>
     * So the fallback admits reading and using, and refuses anything above it
     * regardless of the legacy policy. That keeps an upgraded deployment working —
     * nothing disappears, nothing stops answering — without letting an absent
     * record grant authority.
     * <p>
     * Logged at WARN rather than DEBUG: a resource with no descriptor is a gap an
     * operator should be able to find and close, not something to discover from a
     * support ticket.
     */
    private AccessLevel requireLegacyFallback(String resourceId, AccessLevel required, String resourceType) {
        if (settings.admitsLegacy() && !required.includes(AccessLevel.EDIT)) {
            LOGGER.debugf("No descriptor for %s %s; admitting %s under legacy-visibility", resourceType, sanitize(resourceId), required);
            // Exactly what was asked for and no more. Reporting OWN here would let a
            // caller redact-check their way into a grant list on a resource whose owner
            // we could not establish in the first place.
            return required;
        }
        LOGGER.warnf("No descriptor recorded for %s '%s' — refusing %s access. A resource with no descriptor has no owner, "
                + "so it cannot be edited, deleted or re-shared until one is assigned.", resourceType, sanitize(resourceId), required);
        throw new ForbiddenException("Access denied: this " + resourceType + " has no recorded owner");
    }

    /**
     * Stamps ownership onto a descriptor being created, and materialises its access
     * index.
     * <p>
     * Runs whenever authentication is on, <em>not</em> only when enforcement is —
     * so an operator can deploy, let attribution accumulate and be verified, and
     * only then switch enforcement on. Flipping enforcement against unstamped data
     * is what would hide people's own work from them.
     *
     * @return the same descriptor, for chaining
     */
    public DocumentDescriptor stampNewDescriptor(DocumentDescriptor descriptor) {
        if (descriptor == null) {
            return null;
        }
        if (settings.isStampingOwnership()) {
            String principal = spaceContext.currentPrincipal();
            if (principal != null) {
                if (descriptor.getOwnerId() == null || descriptor.getOwnerId().isBlank()) {
                    // Trimmed, because CallerSpaces.of and defaultWriteSpace both trim: an owner
                    // stored with surrounding whitespace would never match its own principal
                    // again, and the owner would silently lose their own resource.
                    descriptor.setOwnerId(principal.trim());
                }
                if (descriptor.getSpaceId() == null || descriptor.getSpaceId().isBlank()) {
                    descriptor.setSpaceId(spaceContext.defaultWriteSpace());
                }
                if (descriptor.getVisibility() == null || descriptor.getVisibility().isBlank()) {
                    descriptor.setVisibility(ResourceVisibility.space.wireName());
                }
            }
        }
        return DescriptorAccess.rebuildIndex(descriptor);
    }

    /**
     * Records the caller as the last modifier and refreshes the access index.
     * <p>
     * The index refresh matters even when nothing about sharing changed: a
     * descriptor whose index predates this feature acquires one the first time it
     * is written, which is what lets an existing deployment converge without
     * waiting for the backfill migration.
     */
    public DocumentDescriptor stampModification(DocumentDescriptor descriptor) {
        if (descriptor == null) {
            return null;
        }
        descriptor.setLastModifiedOn(new Date(System.currentTimeMillis()));
        return DescriptorAccess.rebuildIndex(descriptor);
    }

    /**
     * Strips what a non-owner has no business reading from a descriptor about to be
     * serialised: the grant list and the access index.
     * <p>
     * {@code ResourceSharingService.describe} already discloses grants only at
     * {@link AccessLevel#OWN} — but descriptors also leave the building through
     * every listing and every direct descriptor read, and a {@code published}
     * resource is listable by everyone. Without this, the sharing endpoint's
     * restraint is theatre: the same subjects — real principal and team names —
     * ride out in the list JSON. Owner, space and visibility stay: the Manager's
     * owner column needs them, and "owned by alice, space-visible" is exactly what
     * a recipient needs to understand why they can see something.
     * <p>
     * Mutates the given instance, which is safe because descriptors are
     * deserialised fresh per read — but for that reason this must never be called
     * on a descriptor that will be written back.
     *
     * @return the same descriptor, for chaining
     */
    public DocumentDescriptor redactForCaller(DocumentDescriptor descriptor) {
        if (descriptor == null) {
            return null;
        }
        return applyCallerLevel(descriptor, effectiveLevel(descriptor));
    }

    /**
     * {@link #redactForCaller} for a whole page, looking every owner up in the user
     * directory with one query rather than one per row.
     *
     * @return the same list, for chaining
     */
    public List<DocumentDescriptor> redactAllForCaller(List<DocumentDescriptor> descriptors) {
        if (descriptors == null || descriptors.isEmpty()) {
            return descriptors;
        }
        if (directory != null && settings.isEnforcing()) {
            Set<String> owners = new HashSet<>();
            for (DocumentDescriptor descriptor : descriptors) {
                if (descriptor != null && descriptor.getOwnerId() != null) {
                    owners.add(descriptor.getOwnerId());
                }
            }
            // Warms the directory's cache, so the per-row lookups below are hits.
            directory.lookup(owners);
        }
        descriptors.forEach(this::redactForCaller);
        return descriptors;
    }

    /**
     * As {@link #redactForCaller}, but told what the caller holds instead of
     * working it out from the descriptor in hand.
     * <p>
     * For a versioned read the two are not the same question. Sharing writes land
     * on the <em>current</em> version, so an older version's descriptor can still
     * name a previous owner and carry that era's grant list — and deciding
     * redaction against it would disclose those to somebody who no longer owns the
     * resource. Pass the level {@link #requireAccess} returned, which was decided
     * against the current descriptor.
     *
     * @return the same descriptor, for chaining
     */
    public DocumentDescriptor redactUnlessOwner(DocumentDescriptor descriptor, AccessLevel callerLevel) {
        if (descriptor == null) {
            return null;
        }
        return applyCallerLevel(descriptor, seesEverything() ? AccessLevel.OWN : callerLevel);
    }

    /**
     * Stamps what the caller may do, and removes what they may not read.
     *
     * <h3>Why the level is reported at all</h3> Without it a listing gives a
     * recipient no way to tell an agent they may edit from one they may only talk
     * to — the grant list is disclosed at {@code OWN} only, and {@code ownerId}
     * alone does not answer it. A client would then have to offer every action and
     * let the server refuse, which reads as the product being broken rather than as
     * the resource not being theirs.
     *
     * <h3>Why it is null when nothing is enforced</h3> Everyone may do everything
     * in that state, so a level would be true and useless. Omitting it keeps a
     * listing byte-identical to a deployment that has never heard of workspaces,
     * which is the compatibility property this feature is built around — and a
     * client that wants to know asks {@code GET /workspaces} once instead of
     * inferring it per row.
     */
    private DocumentDescriptor applyCallerLevel(DocumentDescriptor descriptor, AccessLevel granted) {
        descriptor.setCallerLevel(settings.isEnforcing() && granted != null ? granted.name() : null);
        // Same rule as the level: present only under enforcement, so a listing stays
        // byte-identical to a deployment that has never heard of workspaces.
        descriptor.setOwnerName(settings.isEnforcing() ? ownerLabel(descriptor.getOwnerId()) : null);

        if (mayReadGrants(descriptor, granted)) {
            return descriptor;
        }
        descriptor.setGrants(null);
        descriptor.setAccessIndex(null);
        return descriptor;
    }

    /**
     * Whether this caller may see the grant list and the access index.
     *
     * <h3>Why enforcement-off is not "everyone owns everything" here</h3>
     * {@link #seesEverything()} is true for every caller while enforcement is off,
     * so keying disclosure on the granted level alone would hand every editor the
     * full grant audience — real principal and team names — of every resource. That
     * is not hypothetical: ownership and grants are recorded whenever
     * authentication is on, and the documented rollout is to let attribution
     * accumulate <em>before</em> switching enforcement on. A deployment part-way
     * through that, or one that switched enforcement back off, would be
     * broadcasting the audience lists it had built up.
     * <p>
     * So the question is asked structurally instead: does this caller actually own
     * the resource, or hold the administrator role? Neither answer depends on the
     * enforcement flag, which is what makes it safe in both states. The sharing
     * endpoint asks the same question through
     * {@link #mayReadGrants(DocumentDescriptor)}.
     */
    private boolean mayReadGrants(DocumentDescriptor descriptor, AccessLevel granted) {
        if (ownershipValidator.isAdmin(identity)) {
            return true;
        }
        if (!settings.isEnforcing()) {
            // Nothing is enforced, so `granted` says OWN for everyone. Fall back to
            // the structural question, which does not.
            AccessLevel structural = DescriptorAccess.effectiveLevel(descriptor, spaceContext.current(), settings.admitsLegacy());
            return structural != null && structural.includes(AccessLevel.OWN);
        }
        return granted != null && granted.includes(AccessLevel.OWN);
    }

    /**
     * Whether this caller may see the grant list of an already-loaded descriptor —
     * the rule of {@link #mayReadGrants(DocumentDescriptor, AccessLevel)}, for a
     * surface that shows grants without going through redaction.
     */
    public boolean mayReadGrants(DocumentDescriptor descriptor) {
        return mayReadGrants(descriptor, effectiveLevel(descriptor));
    }

    /**
     * Whether this caller may change who can reach {@code descriptor}: grant,
     * revoke, publish or move it. The same structural question as
     * {@link #mayReadGrants(DocumentDescriptor)} — the administrator role, or real
     * ownership — and for the same reason: the answer must not depend on the
     * enforcement flag.
     * <p>
     * While enforcement is off, {@link #requireAccess} answers OWN for everyone,
     * and the sharing state written then is recorded and becomes authoritative the
     * moment an operator switches enforcement on. Decided that way, any editor
     * could grant themselves OWN on, publish, or move somebody else's resource
     * during the documented "record attribution, check owners, then enable" window,
     * and keep it afterwards. An unowned (legacy) resource stays the
     * administrator's to share, as it is under enforcement.
     */
    public boolean mayManageSharing(DocumentDescriptor descriptor) {
        return descriptor != null && mayReadGrants(descriptor);
    }

    /**
     * {@link #mayManageSharing(DocumentDescriptor)} for a resource addressed by id,
     * throwing as {@link #requireAccess} does.
     *
     * @throws ForbiddenException
     *             when the caller neither owns the resource nor holds the
     *             administrator role, whatever the enforcement flag says, or when
     *             its descriptor cannot be read
     */
    public void requireMayManageSharing(String resourceId, String resourceType) {
        if (ownershipValidator.isAdmin(identity)) {
            return;
        }
        if (settings.isEnforcing()) {
            requireAccess(resourceId, AccessLevel.OWN, resourceType);
            return;
        }
        DocumentDescriptor descriptor;
        try {
            descriptor = resourceId == null || resourceId.isBlank() ? null : documentDescriptorStore.readCurrentDescriptor(resourceId);
        } catch (ResourceNotFoundException | ResourceStoreException e) {
            descriptor = null;
        }
        if (!mayManageSharing(descriptor)) {
            LOGGER.warnf("Sharing change refused: caller does not own the %s", resourceType);
            throw new ForbiddenException("Access denied: only the owner of this " + resourceType + " or an administrator may change who "
                    + "can reach it, also while workspaces are not enforced");
        }
    }

    private String ownerLabel(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return null;
        }
        return principalLabels(List.of(ownerId)).get(ownerId);
    }

    /**
     * How to show these principals by name, as {@code ownerName} does: the
     * directory's label for each one it knows. A principal it does not know is
     * absent from the answer, never answered with the raw principal.
     */
    public Map<String, String> principalLabels(Collection<String> principals) {
        Map<String, String> labels = new HashMap<>();
        if (directory == null || principals == null || principals.isEmpty()) {
            return labels;
        }
        directory.lookup(principals).forEach((principal, user) -> labels.put(principal, user.label()));
        return labels;
    }

    /** The caller's principal name, or {@code null} when unauthenticated. */
    public String currentPrincipal() {
        return spaceContext.currentPrincipal();
    }

    /** Whether the caller holds the admin role (or authorization is disabled). */
    public boolean isAdmin() {
        return ownershipValidator.isAdmin(identity);
    }

    /** The workspace settings this guard enforces. */
    public WorkspaceSettings settings() {
        return settings;
    }

    /** The caller's spaces and subjects. */
    public CallerSpaces callerSpaces() {
        return spaceContext.current();
    }
}
