/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A continued conversation: one target of the owner's agent must admit both the
 * sender and the sender's role.
 */
@DisplayName("EmailInboundProcessor — owner admission under a role")
class EmailInboundProcessorOwnerRoleTest {

    private static ChannelTarget target(String name, String agentId, List<String> allowedSenders) {
        var target = new ChannelTarget();
        target.setName(name);
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId(agentId);
        target.setAllowedSenders(allowedSenders);
        return target;
    }

    private static ChannelIntegrationConfiguration integration(ChannelTarget... targets) {
        var integration = new ChannelIntegrationConfiguration();
        integration.setTargets(List.of(targets));
        return integration;
    }

    private static EmailSenderRoleResolver.Resolved roleReaching(String... targets) {
        return new EmailSenderRoleResolver.Resolved("staff", Set.of(targets), null, 0, null);
    }

    @Test
    @DisplayName("two targets of one agent, one admitting the sender and the other the role, admit neither")
    void splitAdmissionIsRefused() {
        // 'open' is outside the role; 'staff' is inside it but excludes this sender.
        var open = target("open", "agent-1", List.of("ann@customer-a.com"));
        var staff = target("staff", "agent-1", List.of("bob@customer-a.com"));
        var integration = integration(open, staff);
        var role = roleReaching("staff");

        assertTrue(EmailInboundProcessor.ownerAdmits(integration, "agent-1", open, "ann@customer-a.com", true));
        assertTrue(EmailInboundProcessor.roleAdmitsOwner(integration, "agent-1", role));
        assertFalse(EmailInboundProcessor.ownerAdmits(integration, "agent-1", open, "ann@customer-a.com", true, role));
    }

    @Test
    @DisplayName("one target that admits both the sender and the role admits the continuation")
    void oneTargetAdmittingBothIsEnough() {
        var open = target("open", "agent-1", List.of("ann@customer-a.com"));
        var staff = target("staff", "agent-1", List.of("ann@customer-a.com"));
        assertTrue(EmailInboundProcessor.ownerAdmits(integration(open, staff), "agent-1", open, "ann@customer-a.com", true,
                roleReaching("staff")));
    }
}
