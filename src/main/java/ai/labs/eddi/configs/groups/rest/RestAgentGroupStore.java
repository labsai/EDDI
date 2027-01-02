/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.rest;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rest.StoredCredentials;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.engine.security.spaces.StoredCredentialGuard;
import ai.labs.eddi.integrations.slack.SlackNotifyAccess;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IEvidenceSheetStore;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.engine.groups.lessons.ILessonHistoryStore;
import ai.labs.eddi.engine.groups.outcomes.OutcomeEventService;
import ai.labs.eddi.configs.groups.IRestAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.model.TeamBudgetConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.DiscussionStylePresets;
import ai.labs.eddi.configs.rest.RedactionMarkerGuard;
import ai.labs.eddi.configs.rest.RestVersionInfo;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.net.URI;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;

/**
 * REST implementation for group configuration CRUD.
 *
 * @author ginccc
 */
@ApplicationScoped
@OrgBound
public class RestAgentGroupStore implements IRestAgentGroupStore {
    private static final Logger LOG = Logger.getLogger(RestAgentGroupStore.class);

    private final IAgentGroupStore groupStore;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final ResourceAccessGuard resourceAccessGuard;
    private final IJsonSchemaCreator jsonSchemaCreator;
    private final IGroupWorkspaceStore workspaceStore;
    private final IScheduleStore scheduleStore;
    private final RestVersionInfo<AgentGroupConfiguration> restVersionInfo;

    /** Field-injected; {@code null} in tests built with {@code new}. */
    @Inject
    OutcomeEventService outcomeEventService;

    /** Field-injected; {@code null} in tests built with {@code new}. */
    @Inject
    ILessonHistoryStore lessonHistoryStore;

    /** Field-injected; {@code null} in tests built with {@code new}. */
    @Inject
    IEvidenceSheetStore evidenceSheetStore;

    /**
     * Field-injected; {@code null} in tests built with {@code new}. A group runs
     * its SERVICE judge, lesson consolidation and approved-result actions with the
     * server's authority, resolving every {@code ${vault:<tenant>/…}} and
     * {@code ${vars:<tenant>/…}} the configuration names. A group is never
     * deployed, so the deploy-time space check agents get never saw it: the save is
     * where the caller is known, and where it is checked.
     */
    @Inject
    SpaceReferenceGuard spaceReferenceGuard;

    /** Field-injected so direct construction in tests keeps the secure default. */
    @ConfigProperty(name = "eddi.groups.team-budget.admin-only-edits", defaultValue = "true")
    boolean teamBudgetAdminOnlyEdits = true;

    /**
     * Refuses a new reference to a configuration whose stored plaintext credential
     * the caller may not use. Field-injected; null in tests built with {@code new},
     * which skips the check.
     */
    @Inject
    StoredCredentialGuard storedCredentialGuard;

    /**
     * USE on a Slack integration named by {@code hitlConfig.notify.slack}.
     * Field-injected so the constructor keeps its shape; null in hand-built tests.
     */
    @Inject
    SlackNotifyAccess slackNotifyAccess;

    @Inject
    public RestAgentGroupStore(IAgentGroupStore groupStore, IDocumentDescriptorStore documentDescriptorStore, IJsonSchemaCreator jsonSchemaCreator,
            IGroupWorkspaceStore workspaceStore, IScheduleStore scheduleStore,
            ResourceAccessGuard resourceAccessGuard) {
        this.resourceAccessGuard = resourceAccessGuard;
        restVersionInfo = new RestVersionInfo<>(resourceURI, groupStore, documentDescriptorStore, resourceAccessGuard);
        this.groupStore = groupStore;
        this.documentDescriptorStore = documentDescriptorStore;
        this.jsonSchemaCreator = jsonSchemaCreator;
        this.workspaceStore = workspaceStore;
        this.scheduleStore = scheduleStore;
    }

    @Override
    public Response readJsonSchema() {
        try {
            return Response.ok(jsonSchemaCreator.generateSchema(AgentGroupConfiguration.class)).build();
        } catch (Exception e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public Response readDiscussionStyles() {
        var styles = Arrays.stream(DiscussionStyle.values()).map(s -> {
            var phases = DiscussionStylePresets.expand(s, 2);
            var phaseNames = phases.stream().map(p -> p.name()).toList();
            return Map.of("style", s.name(), "phases", phaseNames, "description", describeStyle(s));
        }).toList();
        return Response.ok(styles).build();
    }

    private static String describeStyle(DiscussionStyle style) {
        return switch (style) {
            case ROUND_TABLE -> "Open discussion with multiple opinion rounds and moderator synthesis";
            case PEER_REVIEW -> "Each member gives an opinion, then critiques every peer, then revises";
            case DEVIL_ADVOCATE -> "One designated challenger argues against the group consensus";
            case DELPHI -> "Anonymous opinion rounds to reduce groupthink and achieve convergence";
            case DEBATE -> "Structured pro/con argumentation with rebuttal and judge";
            case TASK_FORCE -> "Collaborative task accomplishment: plan, execute in parallel, verify, synthesize";
            case NEGOTIATION -> "Trade, not win/lose: positions, opening proposals, bargaining with a concession "
                    + "ledger, arbitration only if no agreement, synthesis";
            case CUSTOM -> "User-defined phases for full control over the discussion flow";
        };
    }

    @Override
    public List<DocumentDescriptor> readGroupDescriptors(String filter, Integer index, Integer limit) {
        return restVersionInfo.readDescriptors(filter, index, limit);
    }

    /**
     * The group as stored for an {@code eddi-admin}, and with every plaintext
     * credential redacted for anyone else — a literal in
     * {@code lessonConfig.consolidation.parameters} or a SERVICE judge's
     * {@code parameters} stored before those were refused at save. The same rule
     * {@code RestLlmStore.readLlm} applies. The engine reads groups from
     * {@link IAgentGroupStore}, so a discussion or a consolidation run still gets
     * the stored value.
     */
    @Override
    public AgentGroupConfiguration readGroup(String id, Integer version) {
        AgentGroupConfiguration stored = restVersionInfo.read(id, version);
        return resourceAccessGuard != null && resourceAccessGuard.isAdmin()
                ? stored
                : ConfigSecretRedactor.redact(stored, AgentGroupConfiguration.class, NOT_CONFIGURATION);
    }

    /**
     * Maps in a group whose keys a designer names freely and whose values are
     * labels, not credentials: the review reason codes and phase categories. Judged
     * by key name, a reason code such as {@code LEAKED_SECRET} was read back to
     * non-admins as the redaction marker, and every editor save of the group was
     * then refused for carrying it.
     */
    public static final Set<String> NOT_CONFIGURATION = Set.of("hitlConfig.review.reasonCodes", "hitlConfig.review.phaseCategories");

    /**
     * Every agent the group will run must be one the caller may actually converse
     * with: each member, the moderator, and the facilitator.
     * <p>
     * A group's member turns run system-initiated, deliberately below the USE gate
     * — no interactive caller exists then. So recruiting an agent into a group is
     * the moment to check: without this, adding a colleague's private agent as a
     * member is a standing bypass of the gate on {@code /agents/{id}/start}, with
     * the group discussion as the read-out channel. The moderator and the
     * facilitator run through the same member-turn path (M3), so they are checked
     * the same way.
     * <p>
     * Nested groups are checked as agents here; an id that names a group rather
     * than an agent resolves against its own descriptor, which is the right subject
     * either way. A {@code HUMAN} member's id is a person's principal, not an
     * agent, so it is not checked.
     */
    private void requireUseOnMembers(AgentGroupConfiguration configuration) {
        if (configuration == null) {
            return;
        }
        if (configuration.getMembers() != null) {
            for (var member : configuration.getMembers()) {
                if (member != null && member.memberType() != MemberType.HUMAN) {
                    requireUse(member.agentId());
                }
            }
        }
        requireUse(configuration.getModeratorAgentId());
        if (configuration.getFacilitator() != null) {
            requireUse(configuration.getFacilitator().agentId());
        }
    }

    /**
     * F6: a change to {@code teamBudget} needs the admin role while
     * {@code eddi.groups.team-budget.admin-only-edits} is on (the default). The
     * stored block is read so an editor can neither raise nor remove a cap; an
     * unreadable one counts as changed, so the save needs the admin role (fail
     * closed) -- treating it as "had none" would let {@code teamBudget: null}
     * through as unchanged. A group that does not exist is the exception: it has no
     * cap to raise or remove, so it is checked as "had none" and the update itself
     * reports the missing resource.
     */
    private void requireTeamBudgetChangeAllowed(String id, Integer version, AgentGroupConfiguration neu) {
        TeamBudgetConfig after = neu == null ? null : neu.getTeamBudget();
        AgentGroupConfiguration old;
        try {
            old = groupStore.read(id, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            old = null;
        } catch (Exception e) {
            LOG.debugf("Could not read group %s v%s for the teamBudget edit check: %s", sanitize(id), version, e.getMessage());
            TeamBudgetEditPolicy.checkAgainstUnreadable(after, teamBudgetAdminOnlyEdits, resourceAccessGuard);
            return;
        }
        TeamBudgetEditPolicy.check(old != null ? old.getTeamBudget() : null, after, teamBudgetAdminOnlyEdits, resourceAccessGuard);
    }

    /**
     * The caller must belong to every space whose secrets or variables the group
     * names, because the group's judge, lesson consolidation and approved-result
     * action resolve them on the group's behalf. Workspace enforcement off, or an
     * administrator, admits everything, as for agents.
     */
    private void requireMayUseSpaceReferences(AgentGroupConfiguration groupConfiguration) {
        if (spaceReferenceGuard != null) {
            spaceReferenceGuard.requireMayUse(groupConfiguration, "group");
        }
    }

    /**
     * The group's own LLM settings (context-window summaries, stance summaries,
     * lesson consolidation, judges) name a provider too: a restricted one, or
     * content logging, needs an administrator unless the replaced version already
     * had it — see {@link LlmProviderAuthorPolicy}.
     */
    private void requireMayAuthorProvider(AgentGroupConfiguration candidate, AgentGroupConfiguration stored) {
        if (llmProviderAuthorPolicy != null) {
            llmProviderAuthorPolicy.requireMayAuthor(candidate, stored, "group");
        }
    }

    private AgentGroupConfiguration readQuietly(String id, Integer version) {
        try {
            return groupStore.read(id, version);
        } catch (Exception e) {
            return null;
        }
    }

    // Field-injected so the direct constructions in tests keep compiling; null
    // there, which skips the check.
    @Inject
    LlmProviderAuthorPolicy llmProviderAuthorPolicy;

    private void requireSlackNotifyUse(AgentGroupConfiguration configuration) {
        if (slackNotifyAccess != null && configuration != null && configuration.getHitlConfig() != null) {
            slackNotifyAccess.requireUseAtSave(configuration.getHitlConfig().getNotify());
        }
    }

    private void requireUse(String agentId) {
        if (agentId != null && !agentId.isBlank()) {
            resourceAccessGuard.requireAgentUseAccess(agentId.trim());
        }
    }
    @Override
    public Response updateGroup(String id, Integer version, AgentGroupConfiguration groupConfiguration) {
        // EDIT first: the team-budget and carry-over checks below read the stored
        // version, and their answers would otherwise tell a caller with no rights
        // here what it holds.
        restVersionInfo.requireEditAccess(id);
        // A document read through the redacted view must not be stored with the
        // marker in place of the credential.
        RedactionMarkerGuard.requireNone(groupConfiguration);
        requireUseOnMembers(groupConfiguration);
        requireMayUseSpaceReferences(groupConfiguration);
        // Resolved once: the version the checks read is the version updated.
        version = restVersionInfo.validateParameters(id, version);
        requireSlackNotifyUse(groupConfiguration);
        requireTeamBudgetChangeAllowed(id, version, groupConfiguration);
        AgentGroupConfiguration replaced = readQuietly(id, version);
        requireMayAuthorProvider(groupConfiguration, replaced);
        requireMayReference(groupConfiguration, replaced);
        Response response = restVersionInfo.update(id, version, groupConfiguration);
        advanceDescriptor(id, response);
        syncDescriptor(id, groupConfiguration);
        return response;
    }

    /**
     * Moves the descriptor to the version just written and records the update. Here
     * rather than left to {@code DocumentDescriptorFilter}, which runs only after
     * an HTTP request: the MCP group tools call this store in-process, and their
     * versions had neither a descriptor nor a change-log row. On an HTTP request
     * the filter finds the descriptor moved and leaves it. A failure is logged, not
     * thrown: the version is written.
     */
    private void advanceDescriptor(String id, Response response) {
        if (response == null || response.getLocation() == null) {
            return;
        }
        try {
            documentDescriptorStore.advanceDescriptor(id, response.getLocation(), ChangeKind.UPDATE);
        } catch (Exception e) {
            LOG.warnf(e, "Wrote group %s but could not move its descriptor to the new version", sanitize(id));
        }
    }

    @Override
    public Response createGroup(AgentGroupConfiguration groupConfiguration) {
        RedactionMarkerGuard.requireNone(groupConfiguration);
        requireUseOnMembers(groupConfiguration);
        requireMayUseSpaceReferences(groupConfiguration);
        requireMayAuthorProvider(groupConfiguration, null);
        requireMayReference(groupConfiguration, null);
        requireSlackNotifyUse(groupConfiguration);
        TeamBudgetEditPolicy.check(null, groupConfiguration == null ? null : groupConfiguration.getTeamBudget(), teamBudgetAdminOnlyEdits,
                resourceAccessGuard);
        Response response = restVersionInfo.create(groupConfiguration);
        // Sync name/description from config onto the descriptor
        URI location = response.getLocation();
        if (location != null) {
            try {
                var resourceId = RestUtilities.extractResourceId(location);
                syncDescriptor(resourceId.getId(), groupConfiguration);
            } catch (Exception e) {
                LOG.warn("Failed to sync group descriptor name/description on create", e);
            }
        }
        return response;
    }

    @Override
    public Response duplicateGroup(String id, Integer version) {
        restVersionInfo.validateParameters(id, version);
        // VIEW on the original does not carry a credential stored in it.
        var copy = StoredCredentials.copyFor(resourceAccessGuard, id, restVersionInfo.read(id, version), AgentGroupConfiguration.class);
        AgentGroupConfiguration config = copy.document();
        // The copy is the caller's group: VIEW on the source is not USE on the agents
        // it runs, so the copy is held to the same check a create is.
        requireUseOnMembers(config);
        requireMayUseSpaceReferences(config);
        requireMayAuthorProvider(config, null);
        requireMayReference(config, null);
        TeamBudgetEditPolicy.check(null, config == null ? null : config.getTeamBudget(), teamBudgetAdminOnlyEdits, resourceAccessGuard);
        Response response = restVersionInfo.create(config);
        // Sync descriptor for the duplicate too
        URI location = response.getLocation();
        if (location != null) {
            try {
                var resourceId = RestUtilities.extractResourceId(location);
                syncDescriptor(resourceId.getId(), config);
            } catch (Exception e) {
                LOG.warn("Failed to sync group descriptor name/description on duplicate", e);
            }
        }
        return copy.noted(response);
    }

    /**
     * Refuses an {@code onApproved} action that names an httpcalls configuration
     * whose stored plaintext credential the caller may not use: an approval would
     * send it. A configuration the replaced version already named is carried over
     * at the same version only: a group is never deployed, so nothing asks again.
     */
    private void requireMayReference(AgentGroupConfiguration configuration, AgentGroupConfiguration replaced) {
        if (storedCredentialGuard != null) {
            storedCredentialGuard.requireMayReference(configuration, replaced);
        }
    }

    @Override
    public Response deleteGroup(String id, Integer version, Boolean permanent) {
        Response response = restVersionInfo.delete(id, version, permanent);
        // I13: a permanently deleted group takes its standing workspace with it —
        // backlog, cadences and metrics are meaningless without the config they
        // belong to, and an orphaned cadence would keep firing into errors. A
        // soft (versioned) delete keeps the workspace: the group can come back.
        if (Boolean.TRUE.equals(permanent) && response.getStatus() < 300) {
            try {
                // Review finding: cadence ScheduleConfigurations outlive the
                // workspace — enabled and due, the fire executor keeps selecting
                // them and every fire errors with "No workspace exists". Retire
                // the schedules BEFORE the workspace so a crash between the two
                // leaves the recoverable order (schedules gone, workspace still
                // deletable), never the orphaned one.
                GroupWorkspace workspace = workspaceStore.find(id);
                if (workspace != null) {
                    for (GroupWorkspace.Cadence cadence : workspace.getCadences()) {
                        try {
                            scheduleStore.deleteSchedule(cadence.scheduleRef());
                        } catch (Exception e) {
                            LOG.warnf("Could not delete schedule %s of cadence %s while deleting group %s: %s",
                                    cadence.scheduleRef(), cadence.cadenceId(), sanitize(id), e.getMessage());
                        }
                    }
                }
                workspaceStore.deleteByGroupId(id);
            } catch (Exception e) {
                LOG.errorf(e, "Failed to cascade workspace deletion for group %s", sanitize(id));
            }
            if (outcomeEventService != null) {
                try {
                    outcomeEventService.deleteForGroup(id);
                } catch (Exception e) {
                    LOG.errorf(e, "Failed to cascade outcome deletion for group %s", sanitize(id));
                }
            }
            // The consolidation schedule names this group; left behind it would fire
            // on every tick, find no config and skip, forever.
            try {
                scheduleStore.deleteSchedulesByName(RestGroupLessons.SCHEDULE_NAME_PREFIX + id);
            } catch (Exception e) {
                LOG.errorf(e, "Failed to cascade lesson-consolidation schedule deletion for group %s", sanitize(id));
            }
            if (lessonHistoryStore != null) {
                try {
                    lessonHistoryStore.deleteByGroup(id);
                } catch (Exception e) {
                    LOG.errorf(e, "Failed to cascade lesson-history deletion for group %s", sanitize(id));
                }
            }
            // Only now that the group is gone: a delete that was refused or failed must
            // not cost a surviving group its sheets. Last, so that reporting a failure
            // does not skip another cleanup.
            deleteEvidenceSheets(id);
        }
        return response;
    }

    /**
     * Removes a permanently deleted group's evidence sheets. A failure is reported
     * to the caller, who can repeat the same permanent delete: it accepts a group
     * that no longer exists and runs the cleanup again.
     */
    private void deleteEvidenceSheets(String id) {
        if (evidenceSheetStore == null) {
            return;
        }
        try {
            evidenceSheetStore.deleteByOwnerGroupId(id);
        } catch (IResourceStore.ResourceStoreException e) {
            LOG.errorf(e, "The group %s was deleted, but its evidence sheets were not; repeating the same permanent delete removes them",
                    sanitize(id));
            String message = "The group was deleted, but its evidence sheets could not be deleted. "
                    + "Repeat the same permanent delete, with the same version number, to remove them.";
            // The message alone never reaches the caller: without an entity the answer
            // is an empty 500.
            throw new InternalServerErrorException(message, Response.serverError().type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", message)).build(), e);
        }
    }

    @Override
    public String getResourceURI() {
        return restVersionInfo.getResourceURI();
    }

    @Override
    public void requireCurrentVersionAccess(String id) {
        restVersionInfo.requireViewAccess(id);
    }

    @Override
    public IResourceStore.IResourceId getCurrentResourceId(String id) throws IResourceStore.ResourceNotFoundException {
        return groupStore.getCurrentResourceId(id);
    }

    /**
     * Sync the group config's name and description onto the DocumentDescriptor so
     * that the descriptors endpoint returns meaningful display information.
     */
    private void syncDescriptor(String resourceId, AgentGroupConfiguration config) {
        try {
            IResourceId currentResourceId = groupStore.getCurrentResourceId(resourceId);
            int version = currentResourceId.getVersion();

            // Try to read the descriptor at the current resource version.
            // On CREATE the descriptor may not exist yet (DocumentDescriptorFilter
            // creates it in a ContainerResponseFilter that runs AFTER this method).
            // On UPDATE the descriptor still lives at version-1 until the filter
            // promotes it — reading the new version would fail too.
            DocumentDescriptor descriptor = null;
            int descriptorVersion = version;
            try {
                descriptor = documentDescriptorStore.readDescriptor(resourceId, version);
            } catch (IResourceStore.ResourceNotFoundException ignored) {
                // Fall through — try the previous version (update path)
            }

            if (descriptor == null && version > 1) {
                try {
                    descriptor = documentDescriptorStore.readDescriptor(resourceId, version - 1);
                    descriptorVersion = version - 1;
                } catch (IResourceStore.ResourceNotFoundException ignored) {
                    // Fall through — create path
                }
            }

            if (descriptor == null) {
                // No descriptor at any version — brand-new resource (create path).
                descriptor = new DocumentDescriptor();
                descriptor.setResource(RestUtilities.createURI(resourceURI, resourceId,
                        versionQueryParam, version));
                Date now = new Date(System.currentTimeMillis());
                descriptor.setCreatedOn(now);
                descriptor.setLastModifiedOn(now);
                if (config.getName() != null) {
                    descriptor.setName(config.getName());
                }
                if (config.getDescription() != null) {
                    descriptor.setDescription(config.getDescription());
                }
                // Stamped like any other newly created resource: this path runs when the
                // descriptor filter has not (yet) produced one, and an unstamped descriptor
                // would leave the group unowned.
                resourceAccessGuard.stampNewDescriptor(descriptor);
                try {
                    documentDescriptorStore.createDescriptor(resourceId, version, descriptor, ChangeKind.CREATE);
                } catch (IResourceStore.ResourceStoreException ignored) {
                    // Another request/response filter may have created the descriptor
                    // after our lookup but before createDescriptor. Apply the same data
                    // to the existing descriptor instead of treating this as a failure.
                    // NONE: whoever created it first recorded the CREATE.
                    documentDescriptorStore.setDescriptor(resourceId, version, descriptor, ChangeKind.NONE);
                }
                return;
            }

            // Descriptor exists — update name/description if changed.
            boolean changed = false;
            if (config.getName() != null && !config.getName().equals(descriptor.getName())) {
                descriptor.setName(config.getName());
                changed = true;
            }
            if (config.getDescription() != null && !config.getDescription().equals(descriptor.getDescription())) {
                descriptor.setDescription(config.getDescription());
                changed = true;
            }

            if (changed) {
                descriptor.setLastModifiedOn(new Date(System.currentTimeMillis()));
                // NONE: mirrors the group's own name onto its descriptor; the save itself is
                // recorded as the version's UPDATE by advanceDescriptor.
                documentDescriptorStore.setDescriptor(resourceId, descriptorVersion, descriptor, ChangeKind.NONE);
            }
        } catch (Exception e) {
            LOG.warnf(e, "Failed to sync group descriptor name/description for id=%s", sanitize(resourceId));
        }
    }

}
