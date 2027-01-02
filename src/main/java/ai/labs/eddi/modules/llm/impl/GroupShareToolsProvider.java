/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.groups.AttachmentConfigValidator;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.AttachmentConfig;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.SharePolicy;
import ai.labs.eddi.engine.documents.DocumentBounds;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.modules.llm.tools.AnswerReaders;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.llm.tools.impl.GroupShareTool;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Contributes {@code shareWithGroup} (WP 3.4) when, and only when, every gate
 * holds — otherwise the tool is not assembled at all (I8, gate by absence):
 * <ol>
 * <li>the turn belongs to a running group discussion and this conversation is
 * one of its members ({@link LiveDiscussionRegistry#registrationForMember} —
 * membership, not existence: the group conversation id is a caller-supplied
 * context variable);</li>
 * <li>the group's {@code attachmentConfig} is present with
 * {@code allowMemberSharing: true} (a null block or any other value: absent);
 * </li>
 * <li>the member agent's own effective {@code documents.sharing.delegation} is
 * on — the stricter of group and agent wins (I6);</li>
 * <li>the effective {@code maxSharedPerDiscussion} is above zero.</li>
 * </ol>
 * The gates read configuration and memory only; assembling never reaches the
 * attachment store. {@code enableBuiltInTools} and the built-in whitelist are
 * deliberately not consulted, like the document and library tools: the agent's
 * {@code documents.sharing.delegation} is its own explicit opt-in. Every
 * uncertainty — unreadable group, unresolvable documents block, absent
 * collaborator — means no tool.
 *
 * @since 6.7.0
 */
class GroupShareToolsProvider implements ToolSourceProvider {

    private static final Logger LOGGER = Logger.getLogger(GroupShareToolsProvider.class);

    private final LiveDiscussionRegistry liveDiscussionRegistry;
    private final IAgentGroupStore groupStore;
    private final AttachmentShareService shareService;
    private final IAttachmentStore attachmentStore;
    private final DocumentSettings settings;
    private final int maxAttachmentsPerTurn;
    private TeamLibraryEnvironment teamEnvironment;

    GroupShareToolsProvider(LiveDiscussionRegistry liveDiscussionRegistry, IAgentGroupStore groupStore, AttachmentShareService shareService,
            IAttachmentStore attachmentStore, DocumentSettings settings, int maxAttachmentsPerTurn) {
        this.liveDiscussionRegistry = liveDiscussionRegistry;
        this.groupStore = groupStore;
        this.shareService = shareService;
        this.attachmentStore = attachmentStore;
        this.settings = settings;
        this.maxAttachmentsPerTurn = maxAttachmentsPerTurn;
    }

    /**
     * Who takes part in the discussion this one was started from is read through
     * {@code teamEnvironment}. Without one, or with {@code null}, no library file
     * can be shared in such a discussion.
     */
    GroupShareToolsProvider withTeamEnvironment(TeamLibraryEnvironment teamEnvironment) {
        this.teamEnvironment = teamEnvironment;
        return this;
    }

    @Override
    public String source() {
        return "builtin";
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        GroupShareTool tool = buildTool(ctx);
        if (tool == null) {
            return ToolContribution.empty();
        }
        var reflected = ToolObjectReflector.reflect(List.<Object>of(tool));
        return new ToolContribution(reflected.specs(), reflected.executors(), reflected.toolSources(), Map.of(), List.of(),
                reflected.toolCanonicalNames());
    }

    /** The tool when every gate holds, else {@code null}. */
    GroupShareTool buildTool(ToolAssemblyContext ctx) {
        String groupConversationId = ctx.groupConversationId();
        var memory = ctx.memory();
        if (groupConversationId == null || memory == null || ctx.task() == null || liveDiscussionRegistry == null || groupStore == null
                || shareService == null || attachmentStore == null) {
            return null;
        }
        var live = liveDiscussionRegistry.registrationForMember(groupConversationId, memory.getConversationId());
        if (live.isEmpty()) {
            return null;
        }
        String groupId = live.get().groupConversation().getGroupId();
        AgentGroupConfiguration group = resolveGroup(groupId);
        AttachmentConfig config = group != null ? group.getAttachmentConfig() : null;
        if (config == null || !config.sharingAllowed()) {
            return null;
        }
        DocumentSettings effectiveSettings = settings != null ? settings : DocumentSettings.none();
        EffectiveDocumentsConfig effective;
        try {
            effective = EffectiveDocumentsConfig.resolve(ctx.task().getDocuments(), effectiveSettings);
        } catch (RuntimeException e) {
            LOGGER.warnf("The documents block of agent '%s' could not be resolved (%s); no shareWithGroup this turn", sanitize(ctx.agentId()),
                    e.getClass().getSimpleName());
            return null;
        }
        EffectiveDocumentsConfig.Sharing sharing = effective.sharing();
        if (!sharing.delegation()) {
            return null;
        }
        DocumentBounds bounds;
        try {
            bounds = effectiveSettings.bounds();
        } catch (RuntimeException e) {
            bounds = DocumentBounds.current();
        }
        int maxShared = AttachmentConfigValidator.effectiveMaxShared(config, bounds, groupId);
        if (maxShared <= 0) {
            return null;
        }
        // The same limits and turn counter as converseWithAgent's files, so one turn's
        // shares are counted once across both tools.
        int perTurn = maxAttachmentsPerTurn > 0 ? maxAttachmentsPerTurn : Integer.MAX_VALUE;
        int maxDepth = sharing.maxDepth();
        Integer inheritedCeiling = DynamicAgentToolsProvider.resolveAttachmentShareCeiling(memory);
        if (inheritedCeiling != null) {
            maxDepth = Math.min(maxDepth, inheritedCeiling);
        }
        var policy = new SharePolicy(Math.min(sharing.maxFilesPerShare(), perTurn), sharing.maxSharesPerTurn(), maxDepth,
                DynamicAgentToolsProvider.resolveAttachmentShareDepth(memory), Set.of(),
                TurnCounter.onStep(memory, DynamicAgentToolsProvider.KEY_SHARES), DocumentStructureService.splitConfig(effective.split()),
                ReadTime.of(memory));
        // The rule about people must see everyone the files can reach, those of nested
        // groups included; a group that cannot be read withholds the tool. A running
        // discussion follows the configuration it started with, so an edit since adds
        // people and takes none away.
        GroupConversation discussion = live.get().groupConversation();
        boolean membersTurn = discussion.runsAsMembersTurn();
        DiscussionPeople people = DiscussionPeople.of(group, groupId, this::resolveGroup, membersTurn);
        if (discussion.getGoverningConfig() != null) {
            people = people.and(DiscussionPeople.of(discussion.getGoverningConfig(), groupId, this::resolveGroup, membersTurn));
        }
        if (!people.complete()) {
            return null;
        }
        return new GroupShareTool(memory, shareService, attachmentStore, policy, liveDiscussionRegistry, groupConversationId, people,
                maxShared)
                .withAnswerReaders(() -> AnswerReaders.of(teamEnvironment, discussion.getOriginGroupConversationId()));
    }

    /**
     * The group config, or {@code null} if it cannot be read — the tool is then
     * withheld (fail-closed), logged so the operator sees why.
     */
    private AgentGroupConfiguration resolveGroup(String groupId) {
        if (groupId == null) {
            return null;
        }
        try {
            var resourceId = groupStore.getCurrentResourceId(groupId);
            if (resourceId == null) {
                return null;
            }
            return groupStore.read(groupId, resourceId.getVersion());
        } catch (Exception e) {
            LOGGER.warnf("Could not read the attachment policy of group '%s' — withholding shareWithGroup: %s", sanitize(groupId),
                    sanitize(e.getMessage()));
            return null;
        }
    }
}
