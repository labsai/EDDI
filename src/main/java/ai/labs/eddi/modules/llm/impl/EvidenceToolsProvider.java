/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.EvidenceConfig;
import ai.labs.eddi.configs.groups.model.HandoffRunState;
import ai.labs.eddi.engine.groups.evidence.EvidenceService;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.modules.llm.tools.impl.EvidenceTools;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Contributes the evidence-sheet tools when, and only when, the turn belongs to
 * a live group discussion whose config sets
 * {@code evidenceConfig.allowEvidenceTools}. Gate discipline is that of
 * {@link ArtifactToolsProvider}: membership (not existence) of the
 * caller-supplied discussion id, the member's own built-in switch and whitelist
 * (slug {@value #WHITELIST_SLUG}), no tools for a member that requires peer
 * verification (sheet text is not signed), and every doubt resolves to
 * "contribute nothing".
 */
class EvidenceToolsProvider implements ToolSourceProvider {

    private static final Logger LOGGER = Logger.getLogger(EvidenceToolsProvider.class);

    public static final String WHITELIST_SLUG = "evidence";

    private final LiveDiscussionRegistry liveDiscussionRegistry;
    private final IAgentGroupStore groupStore;
    private final EvidenceService evidenceService;

    EvidenceToolsProvider(LiveDiscussionRegistry liveDiscussionRegistry, IAgentGroupStore groupStore, EvidenceService evidenceService) {
        this.liveDiscussionRegistry = liveDiscussionRegistry;
        this.groupStore = groupStore;
        this.evidenceService = evidenceService;
    }

    @Override
    public String source() {
        return "builtin";
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        String groupConversationId = ctx.groupConversationId();
        if (groupConversationId == null || liveDiscussionRegistry == null || groupStore == null || evidenceService == null) {
            return ToolContribution.empty();
        }
        Boolean enableBuiltInTools = ctx.task() != null ? ctx.task().getEnableBuiltInTools() : null;
        if (enableBuiltInTools == null || !enableBuiltInTools) {
            return ToolContribution.empty();
        }
        if (!ctx.hasNoWhitelist() && !ctx.isWhitelisted(WHITELIST_SLUG)) {
            LOGGER.debugf("Evidence tools withheld from agent '%s': its builtInToolsWhitelist does not name '%s'", sanitize(ctx.agentId()),
                    WHITELIST_SLUG);
            return ToolContribution.empty();
        }
        String callerConversationId = ctx.memory() != null ? ctx.memory().getConversationId() : null;
        var live = liveDiscussionRegistry.registrationForMember(groupConversationId, callerConversationId);
        if (live.isEmpty()) {
            return ToolContribution.empty();
        }
        var discussion = live.get().groupConversation();
        AgentGroupConfiguration group = resolveGroup(discussion.getGroupId());
        EvidenceConfig config = group != null ? group.getEvidenceConfig() : null;
        if (config == null || !config.allowEvidenceTools()) {
            return ToolContribution.empty();
        }
        var signingGuard = live.get().guard();
        if (signingGuard.isPresent() && signingGuard.get().requiresVerification(ctx.agentId())) {
            LOGGER.debugf("Evidence tools withheld from agent '%s': it requires peer verification and sheets are not signed",
                    sanitize(ctx.agentId()));
            return ToolContribution.empty();
        }
        // The discussion's handoff chain, so a correction filed from it cannot loop
        // back.
        HandoffRunState chain = discussion.handoffStateOrCreate();
        var tools = new EvidenceTools(liveDiscussionRegistry, evidenceService,
                new EvidenceTools.Context(discussion.getGroupId(), discussion.getUserId(), ctx.agentId(), groupConversationId, chain.getHop(),
                        chain.getLineage(), discussion.getCreated()),
                evidenceService.meterRegistry());
        var reflected = ToolObjectReflector.reflect(List.<Object>of(tools));
        return new ToolContribution(reflected.specs(), reflected.executors(), reflected.toolSources(), Map.of(), List.of(),
                reflected.toolCanonicalNames());
    }

    private AgentGroupConfiguration resolveGroup(String groupId) {
        if (groupId == null) {
            return null;
        }
        try {
            var resourceId = groupStore.getCurrentResourceId(groupId);
            return resourceId == null ? null : groupStore.read(groupId, resourceId.getVersion());
        } catch (Exception e) {
            LOGGER.warnf("Could not read evidence settings for group '%s' — withholding the evidence tools: %s", sanitize(groupId),
                    e.getMessage());
            return null;
        }
    }
}
